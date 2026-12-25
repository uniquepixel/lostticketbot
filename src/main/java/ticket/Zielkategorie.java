package ticket;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import db.GuildConfigDao;
import db.PanelDao;
import model.Panel;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.restaction.ChannelAction;
import util.DiscordLog;

/**
 * In welche Kategorie ein Ticketkanal kommt — und was passiert, wenn sie voll ist.
 *
 * Discord lässt 50 Kanäle je Kategorie zu. Ist die eingestellte voll, geht es in
 * ihrer Folgekategorie weiter ("F2P 2027" -> "F2P 2027 2" -> "F2P 2027 3"); gibt
 * es keine freie, legt der Bot sie an (seit 25.12.2026, Anlass: Bewerbungswelle).
 *
 * <b>Welche Kategorien zusammengehören.</b> Eine Zahl am Ende heißt auf den
 * LOST-Servern dreierlei: Jahr ("F2P 2027"), Clan ("LOST 5", "LOST F2P 2") oder
 * laufende Nummer ("ANGENOMMEN 3"). Deshalb gilt:
 *
 * <ol>
 * <li>Der volle Name der Zielkategorie ist der Stamm, Folgen heißen "Stamm n"
 * mit n von 2 bis 99. "LOST 5" läuft also nach "LOST 5 2" über, nie nach
 * "LOST 6"; "F2P 2026" und "F2P 2027" haben nichts miteinander zu tun.</li>
 * <li>Endet der Name auf zwei Zahlen ("F2P 2027 2", "LOST 5 2"), ist die letzte
 * die laufende Nummer — die Reihe wird fortgesetzt statt verschachtelt.</li>
 * <li>Von Hand gepflegte Reihen beginnen bei 1 ("ANGENOMMEN 1" … "5"): gibt es
 * "Stamm 1", gehören alle "Stamm n" zusammen — außer eine davon ist das Ziel
 * eines anderen Panels, dann sind es eigenständige Bereiche.</li>
 * <li>Was selbst Ziel eines anderen Panels ist, dient nie als Ausweiche.</li>
 * </ol>
 */
final class Zielkategorie {

	/** Discords hartes Limit an Kanälen je Kategorie. Veränderlich nur für Tests. */
	static volatile int jeKategorie = 50;

	/** Discords hartes Limit je Server; Kategorien zählen mit, Threads nicht. */
	static final int JE_SERVER = 500;
	/** Ab hier keine neue Kategorie mehr: die letzten Plätze gehören den Tickets selbst. */
	static volatile int neueKategorieBis = 490;
	/** Ab hier einmal warnen ... */
	static volatile int warnenAb = 450;
	/** ... und erst wieder, wenn der Stand dazwischen hierunter lag. */
	static volatile int entwarnenUnter = 430;

	/** Länger als der Gateway je nachhinkt: so lange zählt ein frisch belegter Platz auch ohne Cache. */
	private static final long PLATZ_GILT_MS = 60_000L;
	/** Für einen Kanal, der noch entsteht: bei Ratenlimit kann das dauern. Normal gibt der Aufrufer vorher frei. */
	private static final long PLATZ_FUER_NEUEN_MS = 600_000L;
	/** Nach einem gescheiterten Anlegen so lange nicht erneut versuchen (sonst wartet jeder Bewerber die Frist ab). */
	private static final long PAUSE_NACH_FEHLER_MS = 30_000L;

	private Zielkategorie() {
	}

	/** Nur für Tests: vergisst belegte Plätze, "voll"-Vermerke und Pausen. */
	static void allesVergessen() {
		BELEGT.clear();
		VOLL_BIS.clear();
		ANLEGEN_PAUSE_BIS.clear();
	}

	// -----------------------------------------------------------------------
	// Namenslogik (ohne Discord, damit prüfbar)
	// -----------------------------------------------------------------------

	private static final Pattern MIT_NUMMER = Pattern.compile("^(.*\\S)\\s+([1-9]\\d?)$");
	private static final Pattern ZAHL_AM_ENDE = Pattern.compile("(^|\\s)\\d+$");

	record Kat(long id, String name) {
	}

	/**
	 * @param stamm    Name ohne laufende Nummer
	 * @param glieder  benutzbare Kategorien, aufsteigend nach Nummer (das Ziel ist immer dabei)
	 * @param letzte   die mit der höchsten Nummer — dahinter kommt die nächste
	 * @param naechste Nummer der nächsten Folgekategorie
	 */
	record Reihe(String stamm, List<Kat> glieder, Kat letzte, int naechste) {
		String naechsterName() {
			return stamm + " " + naechste;
		}

		boolean enthaelt(long id) {
			return glieder.stream().anyMatch(k -> k.id() == id);
		}
	}

	static Reihe reihe(Kat ziel, List<Kat> alle, Set<Long> andereZiele) {
		final String stamm = stamm(ziel, alle, andereZiele);
		final List<Kat> alleGlieder = new ArrayList<>();
		for (final Kat k : alle) {
			if (k.id() == ziel.id() || nummer(k.name(), stamm) > 0) {
				alleGlieder.add(k);
			}
		}
		if (alleGlieder.isEmpty()) {
			alleGlieder.add(ziel);
		}
		alleGlieder.sort(Comparator.comparingInt(k -> nummer(k.name(), stamm)));
		final Kat letzte = alleGlieder.get(alleGlieder.size() - 1);
		return new Reihe(stamm,
				alleGlieder.stream().filter(k -> k.id() == ziel.id() || !andereZiele.contains(k.id())).toList(),
				letzte, nummer(letzte.name(), stamm) + 1);
	}

	private static String stamm(Kat ziel, List<Kat> alle, Set<Long> andereZiele) {
		final String name = ziel.name().trim();
		final Matcher m = MIT_NUMMER.matcher(name);
		if (!m.matches()) {
			return name;
		}
		final String ohne = m.group(1);
		if (ZAHL_AM_ENDE.matcher(ohne).find()) {
			return ohne;
		}
		final boolean beginntBeiEins = alle.stream().anyMatch(k -> k.name().trim().equalsIgnoreCase(ohne + " 1"));
		final boolean eigenstaendig = alle.stream().anyMatch(k -> k.id() != ziel.id()
				&& andereZiele.contains(k.id()) && nummer(k.name(), ohne) > 0);
		return beginntBeiEins && !eigenstaendig ? ohne : name;
	}

	/** Laufende Nummer innerhalb der Reihe: der Stamm selbst ist 1, "Stamm n" ist n, alles andere 0. */
	private static int nummer(String name, String stamm) {
		final String n = name.trim();
		if (n.equalsIgnoreCase(stamm)) {
			return 1;
		}
		final Matcher m = MIT_NUMMER.matcher(n);
		return m.matches() && m.group(1).equalsIgnoreCase(stamm) ? Integer.parseInt(m.group(2)) : 0;
	}

	// -----------------------------------------------------------------------
	// Plätze
	// -----------------------------------------------------------------------

	/*
	 * Zwischen "da ist noch Platz" und dem fertigen Kanal liegt ein
	 * Discord-Aufruf. Öffnen in dieser Zeit zehn andere, sehen alle denselben
	 * freien Platz. Deshalb wird er unter der Sperre belegt und zählt sofort mit;
	 * der Aufruf selbst läuft ohne Sperre.
	 */
	private static final Map<Long, Map<String, Long>> BELEGT = new ConcurrentHashMap<>();
	/** Kategorien, die Discord entgegen dem Cache für voll erklärt hat, und bis wann das gilt. */
	private static final Map<Long, Long> VOLL_BIS = new ConcurrentHashMap<>();
	private static final Map<String, Long> ANLEGEN_PAUSE_BIS = new ConcurrentHashMap<>();

	/**
	 * Eine Sperre je Server, bewusst nicht aus {@link TicketService#sperre}: die
	 * sind gestreift und werden vom Aufrufer schon gehalten — zwei Streifen in
	 * wechselnder Reihenfolge wären ein Deadlock.
	 */
	private static final Map<String, Object> SPERREN = new ConcurrentHashMap<>();

	/** Ein belegter Platz; {@code kategorie == null} heißt: ohne Kategorie anlegen. */
	record Platz(Category kategorie, String schluessel) {

		/** Der Kanal steht: ab jetzt zählt seine ID, bis der Cache ihn kennt. */
		void vergeben(TextChannel kanal) {
			if (kategorie != null) {
				belegen(kategorie.getIdLong(), kanal.getId(), PLATZ_GILT_MS);
				freigeben();
			}
		}

		void freigeben() {
			if (kategorie != null) {
				final Map<String, Long> plaetze = BELEGT.get(kategorie.getIdLong());
				if (plaetze != null) {
					plaetze.remove(schluessel);
				}
			}
		}

		void discordSagtVoll() {
			freigeben();
			if (kategorie != null) {
				VOLL_BIS.put(kategorie.getIdLong(), System.currentTimeMillis() + PLATZ_GILT_MS);
			}
		}
	}

	private static void belegen(long kategorieId, String schluessel, long dauerMs) {
		BELEGT.computeIfAbsent(kategorieId, k -> new ConcurrentHashMap<>())
				.put(schluessel, System.currentTimeMillis() + dauerMs);
	}

	private static boolean hatPlatz(Category k) {
		final long jetzt = System.currentTimeMillis();
		final Long voll = VOLL_BIS.get(k.getIdLong());
		if (voll != null && voll > jetzt) {
			return false;
		}
		// Als Menge: ein Kanal, den der Cache schon kennt, zählt nicht doppelt.
		final Set<String> kanaele = new HashSet<>();
		k.getChannels().forEach(c -> kanaele.add(c.getId()));
		final Map<String, Long> plaetze = BELEGT.get(k.getIdLong());
		if (plaetze != null) {
			plaetze.values().removeIf(bis -> bis <= jetzt);
			kanaele.addAll(plaetze.keySet());
		}
		return kanaele.size() < jeKategorie;
	}

	/** Belegt einen Platz für einen Kanal, den es noch nicht gibt. */
	static Platz fuerNeuenKanal(Guild guild, String kategorieId) {
		return belegePlatz(guild, kategorieId, null);
	}

	/**
	 * Belegt einen Platz für einen Kanal, der verschoben werden soll. Liegt er
	 * schon in einer Kategorie der Reihe, bleibt er dort — sonst wanderte jedes
	 * Ticket beim Schließen und Öffnen zwischen den Folgekategorien.
	 */
	static Platz fuerVorhandenen(Guild guild, String kategorieId, TextChannel kanal) {
		return belegePlatz(guild, kategorieId, kanal);
	}

	private static Platz belegePlatz(Guild guild, String kategorieId, TextChannel kanal) {
		final String schluessel = kanal != null ? kanal.getId() : "neu-" + UUID.randomUUID();
		if (kategorieId == null || kategorieId.isBlank()) {
			return new Platz(null, schluessel);
		}
		final Category ziel = guild.getCategoryById(kategorieId);
		if (ziel == null) {
			System.err.println("Kategorie " + kategorieId + " existiert nicht mehr — Ticket landet ohne Kategorie.");
			return new Platz(null, schluessel);
		}
		final Category jetzt = kanal == null ? null : kanal.getParentCategory();
		if (jetzt != null && jetzt.getIdLong() == ziel.getIdLong()) {
			return new Platz(ziel, schluessel);
		}
		synchronized (SPERREN.computeIfAbsent(guild.getId(), g -> new Object())) {
			Category wahl = null;
			if (jetzt == null && hatPlatz(ziel)) {
				wahl = ziel;   // der Normalfall, ohne Datenbankabfrage
			} else {
				try {
					wahl = ausDerReihe(guild, ziel, jetzt);
				} catch (final RuntimeException e) {
					System.err.println("Folgekategorie für '" + ziel.getName() + "' konnte nicht bestimmt werden: " + e
							+ " — Ticket landet ohne Kategorie.");
				}
			}
			if (wahl != null && (jetzt == null || wahl.getIdLong() != jetzt.getIdLong())) {
				belegen(wahl.getIdLong(), schluessel, kanal == null ? PLATZ_FUER_NEUEN_MS : PLATZ_GILT_MS);
			}
			return new Platz(wahl, schluessel);
		}
	}

	private static Category ausDerReihe(Guild guild, Category ziel, Category jetzt) {
		final Set<Long> andereZiele = new HashSet<>();
		for (final Panel p : PanelDao.byGuild(guild.getId())) {
			merkeZiel(andereZiele, p.categoryOpened());
			merkeZiel(andereZiele, p.categoryClosed());
		}
		andereZiele.remove(ziel.getIdLong());

		final Reihe reihe = reihe(new Kat(ziel.getIdLong(), ziel.getName()),
				guild.getCategories().stream().map(k -> new Kat(k.getIdLong(), k.getName())).toList(), andereZiele);
		if (jetzt != null && reihe.enthaelt(jetzt.getIdLong())) {
			return jetzt;
		}
		if (hatPlatz(ziel)) {
			return ziel;
		}
		for (final Kat k : reihe.glieder()) {
			final Category kandidat = guild.getCategoryById(k.id());
			if (kandidat != null && hatPlatz(kandidat)) {
				System.out.println("Kategorie '" + ziel.getName() + "' ist voll, weiche aus auf '"
						+ kandidat.getName() + "'.");
				return kandidat;
			}
		}
		return anlegen(guild, reihe);
	}

	private static void merkeZiel(Set<Long> ziele, String id) {
		if (id != null && id.matches("\\d{1,19}")) {
			ziele.add(Long.parseLong(id));
		}
	}

	/** Legt die nächste Folgekategorie an; {@code null}, wenn das nicht geht. Läuft unter der Server-Sperre. */
	private static Category anlegen(Guild guild, Reihe reihe) {
		final String name = reihe.naechsterName();
		final int kanaele = kanalzahl(guild);
		if (kanaele >= neueKategorieBis) {
			System.err.println("Kategorie '" + name + "' wird nicht mehr angelegt: der Server hat schon " + kanaele
					+ " von " + JE_SERVER + " Kanälen — Ticket landet ohne Kategorie.");
			return null;
		}
		final String pausenSchluessel = guild.getId() + ":" + name;
		if (ANLEGEN_PAUSE_BIS.getOrDefault(pausenSchluessel, 0L) > System.currentTimeMillis()) {
			System.err.println("Kategorie '" + name + "' ließ sich eben nicht anlegen — Ticket landet ohne Kategorie.");
			return null;
		}
		try {
			ChannelAction<Category> aktion = guild.createCategory(name);
			final Category erste = guild.getCategoryById(reihe.glieder().get(0).id());
			if (erste != null) {
				for (final PermissionOverride o : erste.getPermissionOverrides()) {
					aktion = o.isRoleOverride()
							? aktion.addRolePermissionOverride(o.getIdLong(), o.getAllowedRaw(), o.getDeniedRaw())
							: aktion.addMemberPermissionOverride(o.getIdLong(), o.getAllowedRaw(), o.getDeniedRaw());
				}
			}
			// Dieselbe Position wie die Vorgängerin: bei Gleichstand ordnet
			// Discord nach ID, die neue steht also direkt dahinter — ohne dass
			// eine bestehende Kategorie angefasst wird. Nie per
			// modifyCategoryPositions(): das schickt die Positionen aller.
			final Category letzte = guild.getCategoryById(reihe.letzte().id());
			if (letzte != null) {
				aktion = aktion.setPosition(letzte.getPositionRaw());
			}
			final Category neu = TicketService.mitFrist(aktion.reason("Vorgängerin ist voll (" + jeKategorie
					+ " Kanäle)"));
			DiscordLog.zeile(guild.getId(), "Kategorie '" + reihe.letzte().name() + "' ist voll — Folgekategorie '"
					+ name + "' angelegt (" + (kanaele + 1) + " von " + JE_SERVER + " Kanälen auf dem Server).");
			return neu;
		} catch (final RuntimeException e) {
			ANLEGEN_PAUSE_BIS.put(pausenSchluessel, System.currentTimeMillis() + PAUSE_NACH_FEHLER_MS);
			System.err.println("Folgekategorie '" + name + "' konnte nicht angelegt werden: " + e
					+ " — Ticket landet ohne Kategorie.");
			return null;
		}
	}

	/**
	 * Hat Discord abgelehnt, weil die Kategorie voll ist? Es meldet das nicht mit
	 * eigenem Fehlercode, sondern als Formularfehler am Feld {@code parent_id}.
	 */
	static boolean kategorieVoll(Throwable e) {
		return e instanceof final ErrorResponseException ere
				&& ere.getErrorResponse() == ErrorResponse.INVALID_FORM_BODY
				&& ere.getSchemaErrors().stream().flatMap(s -> s.getErrors().stream())
						.anyMatch(c -> "CHANNEL_PARENT_MAX_CHANNELS".equals(c.getCode()));
	}

	// -----------------------------------------------------------------------
	// Kanäle auf dem ganzen Server
	// -----------------------------------------------------------------------

	static int kanalzahl(Guild guild) {
		return (int) guild.getChannels().stream().filter(c -> !c.getType().isThread()).count();
	}

	static boolean serverVoll(Guild guild) {
		return kanalzahl(guild) >= JE_SERVER;
	}

	/**
	 * Warnt einmal im Log, wenn der Server auf Discords Grenze zuläuft. Gemerkt
	 * in der Datenbank, damit nicht jeder Neustart die Warnung wiederholt.
	 */
	static void warneVorServergrenze(Guild guild) {
		try {
			final int kanaele = kanalzahl(guild);
			if (kanaele >= warnenAb) {
				if (GuildConfigDao.kanalwarnungVermerken(guild.getId())) {
					DiscordLog.zeile(guild.getId(), "ACHTUNG: " + guild.getName() + " hat " + kanaele + " von "
							+ JE_SERVER + " möglichen Kanälen (Kategorien zählen mit). Ab " + neueKategorieBis
							+ " legt der Bot keine Folgekategorien mehr an, bei " + JE_SERVER
							+ " gehen keine Tickets mehr auf — bitte alte Tickets oder Kanäle löschen.");
				}
			} else if (kanaele < entwarnenUnter) {
				GuildConfigDao.kanalwarnungZuruecknehmen(guild.getId());
			}
		} catch (final RuntimeException e) {
			// Nur ein Hinweis: das Ticket steht schon und darf daran nicht scheitern.
			System.err.println("Prüfung der Kanalzahl gescheitert: " + e);
		}
	}
}
