package verify;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Der Weg zum LOST Manager: {@code POST http://127.0.0.1:8070/api/verknuepfen}.
 *
 * Geprüft und gespeichert wird dort ({@code lostmanager.verwaltung.Verknuepfung}, dieselbe
 * Logik wie {@code /verify}); der Ticket-Bot schreibt nie selbst in die Datenbank des LOST
 * Managers.
 *
 * Das Geheimnis liegt in einer Datei (Vorgabe {@code ~/.config/lost-verknuepfen/geheimnis},
 * 0600), die beide Bots lesen; es geht nur als Kopfzeile der Anfrage hinaus, nie in eine
 * Kommandozeile oder Ausgabe. Der Spieler-Token steht nur im Rumpf dieser einen Anfrage.
 */
public final class LostManagerKlient {

	/** Antworten des LOST Managers plus die beiden, die nur hier entstehen. */
	public enum Ergebnis {
		VERKNUEPFT, SCHON_DEINER, ANDERER, TOKEN_FALSCH, TAG_UNBEKANNT, API_GESTOERT, UNGUELTIG, INTERN,
		/** Der LOST Manager hat gebremst (429). */
		GEBREMST,
		/** Dienst aus, Zeitüberschreitung, Geheimnis fehlt – „gleich nochmal versuchen“. */
		NICHT_ERREICHBAR;

		public boolean erfolg() {
			return this == VERKNUEPFT || this == SCHON_DEINER;
		}
	}

	public record Antwort(Ergebnis ergebnis, String tag, String name, Integer rathaus) {
		static Antwort nur(Ergebnis e) {
			return new Antwort(e, null, null, null);
		}
	}

	/** Austauschbar für Tests. */
	public interface Weg {
		Antwort verknuepfen(String tag, String token, String discordId);
	}

	private static volatile Weg weg = new Http(adresse(), geheimnisDatei());

	private LostManagerKlient() {
	}

	public static Antwort verknuepfen(String tag, String token, String discordId) {
		return weg.verknuepfen(tag, token, discordId);
	}

	/** Nur für Tests (null = wieder der echte Weg). */
	public static void setzeWegFuerTests(Weg w) {
		weg = w == null ? new Http(adresse(), geheimnisDatei()) : w;
	}

	static URI adresse() {
		final String env = System.getenv("TICKETBOT_LM_VERKNUEPFEN_URL");
		return URI.create(env == null || env.isBlank() ? "http://127.0.0.1:8070/api/verknuepfen" : env.strip());
	}

	static Path geheimnisDatei() {
		final String env = System.getenv("TICKETBOT_LM_GEHEIMNIS_DATEI");
		if (env != null && !env.isBlank()) {
			return Path.of(env.strip());
		}
		return Path.of(System.getProperty("user.home"), ".config", "lost-verknuepfen", "geheimnis");
	}

	/** Echtes HTTP mit Frist. Antworten und Fehler werden nur als Ergebnis/Klasse geloggt. */
	public static final class Http implements Weg {
		private static final ObjectMapper JSON = new ObjectMapper();
		/** Der LOST Manager fragt Supercell bis zu zweimal mit je 15 s Frist. */
		private static final Duration FRIST = Duration.ofSeconds(40);
		private final URI ziel;
		private final Path datei;
		private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

		public Http(URI ziel, Path datei) {
			this.ziel = ziel;
			this.datei = datei;
		}

		@Override
		public Antwort verknuepfen(String tag, String token, String discordId) {
			final String geheim;
			try {
				geheim = Files.readString(datei, StandardCharsets.UTF_8).strip();
			} catch (final Exception e) {
				System.err.println("Verifizierung: Geheimnis für den LOST Manager nicht lesbar (" + datei + ", "
						+ e.getClass().getSimpleName() + ")");
				return Antwort.nur(Ergebnis.NICHT_ERREICHBAR);
			}
			try {
				final ObjectNode rumpf = JSON.createObjectNode();
				rumpf.put("tag", tag == null ? "" : tag);
				rumpf.put("token", token == null ? "" : token);
				rumpf.put("discord_id", discordId);
				final HttpResponse<String> r = client.send(HttpRequest.newBuilder(ziel).timeout(FRIST)
						.header("Authorization", "Bearer " + geheim)
						.header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(rumpf))).build(),
						HttpResponse.BodyHandlers.ofString());
				if (r.statusCode() == 429) {
					return Antwort.nur(Ergebnis.GEBREMST);
				}
				if (r.statusCode() != 200) {
					System.err.println("Verifizierung: LOST Manager antwortet mit HTTP " + r.statusCode());
					return Antwort.nur(Ergebnis.NICHT_ERREICHBAR);
				}
				final JsonNode j = JSON.readTree(r.body());
				Ergebnis e;
				try {
					e = Ergebnis.valueOf(j.path("ergebnis").asText(""));
				} catch (final IllegalArgumentException unbekannt) {
					e = Ergebnis.INTERN;
				}
				return new Antwort(e, j.hasNonNull("tag") ? j.get("tag").asText() : null,
						j.hasNonNull("name") ? j.get("name").asText() : null,
						j.hasNonNull("rathaus") ? j.get("rathaus").asInt() : null);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
				return Antwort.nur(Ergebnis.NICHT_ERREICHBAR);
			} catch (final Exception e) {
				// Nur die Klasse: eine Meldung könnte Teile der Anfrage enthalten.
				System.err.println("Verifizierung: LOST Manager nicht erreichbar (" + e.getClass().getSimpleName() + ")");
				return Antwort.nur(Ergebnis.NICHT_ERREICHBAR);
			}
		}
	}
}
