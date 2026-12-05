package api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import lostticketbot.Bot;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import ticket.Visibility;

/**
 * Wer sieht im Dashboard der Website welche Tickets — Ende zu Ende gegen den
 * TESTSERVER.
 *
 * Die lesenden Endpunkte ({@code /api/guilds}, {@code /api/panels},
 * {@code /api/tickets}, {@code /api/tickets/{id}}, {@code /api/legacy},
 * {@code /api/stats}) waren bis zum 05.12.2026 nur zu 7 % von Tests berührt,
 * obwohl an ihnen hängt, dass ein Anführer die Orga-Beschwerde über sich selbst
 * nicht nachlesen kann. Hier fragen vier verschiedene Leute dieselbe API:
 * <ul>
 * <li>der Bot selbst (Administrator, sieht alles),</li>
 * <li>ein echtes Mitglied des Testservers ohne Verwaltungsrecht, dessen
 * vorhandene Rolle hier als Support-Rolle von Panel A eingetragen wird,</li>
 * <li>ein echtes Mitglied ohne diese Rolle (ihm gehört ein Ticket in Panel B),</li>
 * <li>eine ID, die es auf dem Server nicht gibt.</li>
 * </ul>
 * An Discord geändert wird nur, was jeder Test hier tut: eine Kategorie und
 * zwei Kanäle anlegen und wieder löschen. Niemand bekommt eine Rolle, niemand
 * wird angeschrieben. Die Tickets stehen nur in der Datenbank; sie werden
 * gelöscht, BEVOR die Kanäle verschwinden, damit der laufende Bot (er ist auch
 * auf dem Testserver) im Löschen der Kanäle kein verwaistes Ticket sieht.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SichtbarkeitEndToEndTest {

	private static final String TOKEN = "st-geheim";
	private static final String NIEMAND = "100000000000000002";
	private static final String FREMDER_EROEFFNER = "100000000000000003";
	private static final Duration GEDULD = Duration.ofSeconds(20);
	private static final List<String> PRODUKTIV = List.of("733857906117574717", "1108449987827876022");

	private final ObjectMapper json = new ObjectMapper();
	private final List<Long> tickets = new ArrayList<>();
	private final List<String> altNachrichten = new ArrayList<>();
	private boolean verfuegbar;
	private JDA jda;
	private Guild guild;
	private Category kategorie;
	private TextChannel kanalA;
	private TextChannel kanalB;
	private TicketApiServer server;
	private HttpClient client;
	private int port;

	private String admin;
	private String support;
	private String ohneRolle;
	private String marke;
	private long panelA;
	private long panelB;
	private long ticketAOffen;
	private long ticketAGeloescht;
	private long ticketBEigen;
	private long ticketOhnePanel;

	@BeforeAll
	void setUp() throws Exception {
		final String token = System.getenv("TICKETBOT_TOKEN");
		final String guildId = System.getenv("TICKETBOT_TEST_GUILD");
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = token != null && !token.isBlank() && guildId != null && !guildId.isBlank()
				&& dbUrl != null && !dbUrl.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_TOKEN/TEST_GUILD/DB_URL fehlen — Sichtbarkeits-E2E übersprungen");
		assumeTrue(!PRODUKTIV.contains(guildId), "Nie gegen einen Produktivserver");

		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();

		// Wie im Betrieb: alle Mitglieder im Cache, sonst fehlen die Namen.
		jda = JDABuilder.createDefault(token).enableIntents(GatewayIntent.GUILD_MEMBERS)
				.setMemberCachePolicy(MemberCachePolicy.ALL).setChunkingFilter(ChunkingFilter.ALL)
				.build().awaitReady();
		Bot.setJdaFuerTests(jda);
		guild = jda.getGuildById(guildId);
		assertNotNull(guild, "Der Bot ist nicht auf dem Testserver");
		admin = jda.getSelfUser().getId();

		// Zwei echte Mitglieder ohne Verwaltungsrecht suchen: eines mit Rolle
		// (dessen Rolle wird Support-Rolle von Panel A), eines ohne diese Rolle.
		final List<Member> einfache = new ArrayList<>();
		for (final Member m : guild.loadMembers().get()) {
			if (!Visibility.darfAllesSehen(m)) {
				einfache.add(m);
			}
		}
		final Member mitRolle = einfache.stream().filter(m -> !m.getRoles().isEmpty()).findFirst().orElse(null);
		assumeTrue(mitRolle != null, "Kein Mitglied mit Rolle, aber ohne Verwaltungsrecht auf dem Testserver");
		final String supportRolle = mitRolle.getRoles().get(0).getId();
		// Am liebsten jemand ganz ohne Rollen: dann hängt er sicher an keinem Panel,
		// das schon auf dem Testserver liegt.
		final Member ohne = einfache.stream()
				.filter(m -> m.getRoles().stream().noneMatch(r -> r.getId().equals(supportRolle)))
				.min(java.util.Comparator.comparingInt(m -> m.getRoles().size())).orElse(null);
		assumeTrue(ohne != null, "Kein zweites Mitglied ohne die Support-Rolle auf dem Testserver");
		support = mitRolle.getId();
		ohneRolle = ohne.getId();

		marke = "st" + System.currentTimeMillis();
		panelA = PanelDao.create(guildId, marke + "-a");
		panelB = PanelDao.create(guildId, marke + "-b");
		PanelDao.addRole(panelA, supportRolle, "support");

		kategorie = guild.createCategory(marke).complete();
		kanalA = guild.createTextChannel(marke + "-a-0001").setParent(kategorie).complete();
		kanalB = guild.createTextChannel(marke + "-b-0001").setParent(kategorie).complete();

		ticketAOffen = ticket(panelA, 1, kanalA.getId(), marke + "-a-0001", FREMDER_EROEFFNER);
		ticketBEigen = ticket(panelB, 1, kanalB.getId(), marke + "-b-0001", ohneRolle);
		// Gelöschte Tickets haben keinen Kanal mehr; die ID ist erfunden.
		ticketAGeloescht = ticket(panelA, 2, marke + "-weg-a", marke + "-a-0002", FREMDER_EROEFFNER);
		TicketDao.markDeleted(ticketAGeloescht);
		ticketOhnePanel = ticket(panelB, 2, marke + "-weg-n", marke + "-n-0001", FREMDER_EROEFFNER);
		TicketDao.markDeleted(ticketOhnePanel);
		Database.update("UPDATE tickets SET panel_id = NULL WHERE id = ?", ticketOhnePanel);

		Database.update("INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, author_bot, "
				+ "content, sent_at) VALUES (?, ?, ?, 'Bewerber', FALSE, ?, now() - interval '2 minutes')",
				ticketAOffen, marke + "-m1", FREMDER_EROEFFNER, "Hallo <@" + admin + ">, ich möchte in den Clan.");
		Database.update("INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, author_bot, "
				+ "content, sent_at, edited_at) VALUES (?, ?, ?, 'Team', FALSE, 'Welches Rathaus?', "
				+ "now() - interval '1 minute', now())",
				ticketAOffen, marke + "-m2", support);

		alt(marke + "-a", "alt-a");
		alt(marke + "-b", "alt-b");
		alt(marke + "-gibt-es-nicht", "alt-x");

		try (ServerSocket s = new ServerSocket(0)) {
			port = s.getLocalPort();
		}
		server = new TicketApiServer(port, TOKEN);
		server.start();
		client = HttpClient.newBuilder().connectTimeout(GEDULD).build();
	}

	private long ticket(long panel, int nummer, String kanalId, String name, String eroeffner) {
		final long id = TicketDao.create(guild.getId(), panel, nummer, kanalId, name, eroeffner);
		tickets.add(id);
		return id;
	}

	private void alt(String panelName, String ticketName) {
		final String nachricht = marke + "-" + ticketName;
		Database.update("INSERT INTO legacy_transcripts (guild_id, log_channel_id, log_message_id, attachment_id, "
				+ "filename, size_bytes, ticket_name, panel_name, owner_id, closed_at) "
				+ "VALUES (?, 'st-log', ?, 'st-anhang', 'transcript.html', 10, ?, ?, ?, now())",
				guild.getId(), nachricht, marke + "-" + ticketName, panelName, FREMDER_EROEFFNER);
		altNachrichten.add(nachricht);
	}

	@AfterAll
	void tearDown() {
		if (!verfuegbar) {
			return;
		}
		if (server != null) {
			server.stop();
		}
		// Erst die Datenbank, dann die Kanäle (siehe Klassenkommentar).
		for (final long id : tickets) {
			Database.update("DELETE FROM tickets WHERE id = ?", id);
		}
		for (final String nachricht : altNachrichten) {
			Database.update("DELETE FROM legacy_transcripts WHERE log_message_id = ?", nachricht);
		}
		for (final long panel : new long[] { panelA, panelB }) {
			if (panel > 0) {
				Database.update("DELETE FROM panel_roles WHERE panel_id = ?", panel);
				Database.update("DELETE FROM panels WHERE id = ?", panel);
			}
		}
		for (final TextChannel k : new TextChannel[] { kanalA, kanalB }) {
			if (k != null) {
				k.delete().complete();
			}
		}
		if (kategorie != null) {
			kategorie.delete().complete();
		}
		Bot.setJdaFuerTests(null);
		if (jda != null) {
			jda.shutdown();
		}
	}

	// -----------------------------------------------------------------------

	private HttpResponse<String> get(String pfad, String wer) throws Exception {
		return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pfad))
				.timeout(GEDULD).header("Authorization", "Bearer " + TOKEN).header("X-Discord-User", wer).GET()
				.build(), HttpResponse.BodyHandlers.ofString());
	}

	private JsonNode ok(String pfad, String wer) throws Exception {
		final HttpResponse<String> r = get(pfad, wer);
		assertEquals(200, r.statusCode(), pfad + " als " + wer + ": " + r.body());
		return json.readTree(r.body());
	}

	private String g() {
		return "guild=" + guild.getId();
	}

	private Set<Long> ids(JsonNode liste) {
		final Set<Long> aus = new HashSet<>();
		liste.path("items").forEach(n -> aus.add(n.path("id").asLong()));
		return aus;
	}

	private Set<String> texte(JsonNode liste, String feld) {
		final Set<String> aus = new HashSet<>();
		liste.path("items").forEach(n -> aus.add(n.path(feld).asText()));
		return aus;
	}

	// -----------------------------------------------------------------------

	@Test
	@DisplayName("/api/guilds: der Testserver erscheint nur bei dem, der dort ein Panel sehen darf")
	void guilds() throws Exception {
		assertTrue(texte(ok("/api/guilds", admin), "id").contains(guild.getId()));
		final JsonNode beimSupport = ok("/api/guilds", support);
		assertTrue(texte(beimSupport, "id").contains(guild.getId()));
		for (final JsonNode n : beimSupport.path("items")) {
			if (n.path("id").asText().equals(guild.getId())) {
				assertEquals(guild.getName(), n.path("name").asText());
				assertTrue(n.path("panels").asInt() >= 1);
			}
		}
		assertFalse(texte(ok("/api/guilds", ohneRolle), "id").contains(guild.getId()));
		assertEquals(0, ok("/api/guilds", NIEMAND).path("total").asInt());
	}

	@Test
	@DisplayName("/api/panels: Support-Rolle sieht ihr Panel, nicht das fremde; mit Zählern")
	void panels() throws Exception {
		final JsonNode alle = ok("/api/panels?" + g(), admin);
		assertTrue(ids(alle).contains(panelA));
		assertTrue(ids(alle).contains(panelB));

		final JsonNode meine = ok("/api/panels?" + g(), support);
		assertTrue(ids(meine).contains(panelA));
		assertFalse(ids(meine).contains(panelB), "Panel B hat keine Support-Rolle");
		for (final JsonNode n : meine.path("items")) {
			if (n.path("id").asLong() == panelA) {
				assertEquals(marke + "-a", n.path("name").asText());
				assertEquals(1, n.path("open").asInt());
				assertEquals(2, n.path("total").asInt());
			}
		}

		assertEquals(0, ok("/api/panels?" + g(), ohneRolle).path("total").asInt());
		assertEquals(0, ok("/api/panels?" + g(), NIEMAND).path("total").asInt());
	}

	@Test
	@DisplayName("/api/tickets: Liste nur aus sichtbaren Panels; Status, Suche, Blättern")
	void ticketListe() throws Exception {
		final String suche = "/api/tickets?" + g() + "&q=" + marke;

		final JsonNode beimSupport = ok(suche, support);
		assertEquals(Set.of(ticketAOffen, ticketAGeloescht), ids(beimSupport));
		assertEquals(2, beimSupport.path("total").asInt());
		for (final JsonNode n : beimSupport.path("items")) {
			assertEquals(marke + "-a", n.path("panel").asText());
		}

		// Der Administrator sieht beide Panels. Das Ticket ohne Panel steht in
		// keiner Liste (es hängt an keinem Panel mehr), ist aber einzeln abrufbar.
		assertEquals(Set.of(ticketAOffen, ticketAGeloescht, ticketBEigen), ids(ok(suche, admin)));

		assertEquals(Set.of(ticketAOffen), ids(ok(suche + "&status=open", support)));
		assertEquals(Set.of(ticketAGeloescht), ids(ok(suche + "&status=deleted", support)));

		// Blättern: eine Zeile je Seite, die Gesamtzahl bleibt.
		final JsonNode seite1 = ok(suche + "&limit=1", support);
		final JsonNode seite2 = ok(suche + "&limit=1&offset=1", support);
		assertEquals(1, seite1.path("items").size());
		assertEquals(1, seite2.path("items").size());
		assertEquals(2, seite1.path("total").asInt());
		final Set<Long> beide = new HashSet<>(ids(seite1));
		beide.addAll(ids(seite2));
		assertEquals(Set.of(ticketAOffen, ticketAGeloescht), beide);

		// Suche nach der ID des Eröffners; als Admin ist auch Panel B dabei.
		assertEquals(Set.of(ticketBEigen), ids(ok("/api/tickets?" + g() + "&q=" + ohneRolle + "&status=open", admin))
				.stream().filter(tickets::contains).collect(java.util.stream.Collectors.toSet()));

		// Namen kommen aus dem Mitglieder-Cache.
		for (final JsonNode n : ok(suche, admin).path("items")) {
			if (n.path("id").asLong() == ticketBEigen) {
				assertEquals(guild.getMemberById(ohneRolle).getEffectiveName(), n.path("owner_name").asText());
			}
		}

		// Wer nichts sehen darf, bekommt eine leere Liste — keine Fehlermeldung.
		assertEquals(0, ok(suche, ohneRolle).path("total").asInt());
		assertEquals(0, ok(suche, NIEMAND).path("total").asInt());
	}

	@Test
	@DisplayName("/api/tickets: ohne oder mit unbekanntem Server 400, nie 500")
	void ticketListeFalscherServer() throws Exception {
		assertEquals(400, get("/api/tickets", admin).statusCode());
		assertEquals(400, get("/api/tickets?guild=1", admin).statusCode());
		assertEquals(400, get("/api/panels", admin).statusCode());
		assertEquals(400, get("/api/stats?guild=", admin).statusCode());
		assertEquals(400, get("/api/tickets/abc", admin).statusCode());
	}

	@Test
	@DisplayName("/api/tickets/{id}: Verlauf für Support und Eröffner, 404 für alle anderen")
	void ticketDetail() throws Exception {
		final JsonNode d = ok("/api/tickets/" + ticketAOffen, support);
		assertEquals(marke + "-a", d.path("ticket").path("panel").asText());
		assertEquals("open", d.path("ticket").path("status").asText());
		assertEquals(FREMDER_EROEFFNER, d.path("ticket").path("owner_id").asText());
		assertEquals(2, d.path("messages").size());
		assertTrue(d.path("messages").get(0).path("content").asText().startsWith("Hallo"), "nach Zeit sortiert");
		assertFalse(d.path("messages").get(0).path("edited").asBoolean());
		assertTrue(d.path("messages").get(1).path("edited").asBoolean());
		assertFalse(d.path("messages").get(1).path("deleted").asBoolean());
		assertEquals(0, d.path("messages").get(0).path("attachments").size());
		// Die Erwähnung im Text bekommt einen Namen, damit die Website keine Nummer zeigt.
		assertTrue(d.path("names").toString().contains(guild.getSelfMember().getEffectiveName()), d.path("names").toString());

		// Das fremde Panel: für die Support-Rolle von A unsichtbar.
		assertEquals(404, get("/api/tickets/" + ticketBEigen, support).statusCode());
		// Das eigene Ticket liest der Eröffner auch ohne jede Rolle ...
		assertEquals(ohneRolle, ok("/api/tickets/" + ticketBEigen, ohneRolle).path("ticket").path("owner_id").asText());
		// ... ein fremdes nicht.
		assertEquals(404, get("/api/tickets/" + ticketAOffen, ohneRolle).statusCode());
		assertEquals(404, get("/api/tickets/" + ticketAOffen, NIEMAND).statusCode());

		// Ohne Panel entscheidet allein die Serververwaltung.
		assertEquals(200, get("/api/tickets/" + ticketOhnePanel, admin).statusCode());
		assertEquals(404, get("/api/tickets/" + ticketOhnePanel, support).statusCode());
	}

	@Test
	@DisplayName("/api/tickets/{id}: unsichtbar und unbekannt sind von außen nicht zu unterscheiden")
	void unsichtbarWieUnbekannt() throws Exception {
		final HttpResponse<String> unsichtbar = get("/api/tickets/" + ticketBEigen, support);
		final HttpResponse<String> unbekannt = get("/api/tickets/999999999999", support);
		assertEquals(404, unbekannt.statusCode());
		assertEquals(unbekannt.statusCode(), unsichtbar.statusCode());
		assertEquals(unbekannt.body(), unsichtbar.body());
	}

	@Test
	@DisplayName("/api/legacy: Alt-Transcripts nach Panel-Namen; nicht Zuordenbares nur für die Verwaltung")
	void legacy() throws Exception {
		final Set<String> beimSupport = texte(ok("/api/legacy?" + g() + "&limit=200", support), "ticket_name");
		assertTrue(beimSupport.contains(marke + "-alt-a"));
		assertFalse(beimSupport.contains(marke + "-alt-b"));
		assertFalse(beimSupport.contains(marke + "-alt-x"));

		// closed_at = jetzt, also stehen die drei beim Administrator ganz oben.
		final Set<String> beimAdmin = texte(ok("/api/legacy?" + g() + "&limit=200", admin), "ticket_name");
		assertTrue(beimAdmin.containsAll(Set.of(marke + "-alt-a", marke + "-alt-b", marke + "-alt-x")));

		assertEquals(0, ok("/api/legacy?" + g(), ohneRolle).path("total").asInt());
		assertEquals(0, ok("/api/legacy?" + g(), NIEMAND).path("total").asInt());
	}

	@Test
	@DisplayName("/api/stats: Zahlen nur über sichtbare Panels; wer nichts sieht, bekommt visible=false")
	void stats() throws Exception {
		final JsonNode nichts = ok("/api/stats?" + g(), ohneRolle);
		assertFalse(nichts.path("visible").asBoolean());
		assertFalse(nichts.has("open"), "keine Zahlen für jemanden ohne Sicht");

		final JsonNode s = ok("/api/stats?" + g(), support);
		assertTrue(s.path("visible").asBoolean());
		// Gegenrechnung über genau die Panels, die /api/panels demselben Nutzer zeigt.
		final JsonNode meine = ok("/api/panels?" + g(), support);
		int offen = 0;
		for (final JsonNode n : meine.path("items")) {
			offen += n.path("open").asInt();
		}
		assertEquals(meine.path("total").asInt(), s.path("panels").asInt());
		assertEquals(offen, s.path("open").asInt());
		assertTrue(s.path("unclaimed").asInt() >= 1 && s.path("unclaimed").asInt() <= offen);
		int heute = 0;
		for (final JsonNode tag : s.path("per_day")) {
			heute += tag.path("count").asInt();
		}
		assertTrue(heute >= 2, "die zwei Tickets aus Panel A von eben: " + s.path("per_day"));

		// Beansprucht zählt nicht mehr als „unbeansprucht“.
		TicketDao.setClaim(ticketAOffen, support);
		try {
			assertEquals(s.path("unclaimed").asInt() - 1, ok("/api/stats?" + g(), support).path("unclaimed").asInt());
			for (final JsonNode n : ok("/api/tickets?" + g() + "&q=" + marke + "&status=open", support).path("items")) {
				assertEquals(support, n.path("claimed_by").asText());
				assertEquals(guild.getMemberById(support).getEffectiveName(), n.path("claimed_by_name").asText());
			}
		} finally {
			Database.update("UPDATE tickets SET claimed_by = NULL WHERE id = ?", ticketAOffen);
		}

		// Der Administrator zählt mindestens so viel wie die Support-Rolle.
		assertTrue(ok("/api/stats?" + g(), admin).path("open").asInt() >= s.path("open").asInt() + 1);
	}
}
