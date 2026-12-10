package api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import db.Database;
import db.FrageDao;
import db.GuildConfigDao;
import db.MenuDao;
import db.PanelDao;
import lostticketbot.Bot;
import model.Frage;
import model.Menu;
import model.MenuEntry;
import model.Panel;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.utils.MiscUtil;
import ticket.Attrappen;
import ticket.Attrappen.Protokoll;

/**
 * Die Website-Verwaltung über die echte Dashboard-API — mit echter Datenbank
 * und echtem HTTP, aber Discord als Attrappe.
 *
 * Ergänzt {@link VerwaltungEndToEndTest}: der prüft die Wege gegen echtes
 * Discord, kann aber nur einen Server und nur den Bot (Administrator) als
 * Befugten spielen. Hier gibt es zwei Server und Mitglieder mit genau den
 * Rechten, um die es geht — so lassen sich die Fragen stellen, die dort offen
 * bleiben: Darf jemand, der auf Server A verwalten darf, an Server B etwas
 * ändern? Greift eine Panel-, Menü-, Kanal- oder Rollen-ID von Server B, wenn
 * man sie in eine Anfrage für Server A schreibt? Und weist jede Aktion Unfug
 * ab, ohne halb zu schreiben?
 *
 * Die Server-IDs sind erfunden (wie bei den Slash-Tests); alles, was unter
 * ihnen in der Datenbank entsteht, wird am Ende weggeräumt. Die Attrappen
 * lösen IDs wie JDA über {@link MiscUtil#parseSnowflake} auf — eine
 * Erwähnung wie {@code <@&123…>} wirft dort also genau wie im Betrieb.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VerwaltungApiTest {

	private static final String TOKEN = "va-geheim";
	private static final Duration GEDULD = Duration.ofSeconds(20);
	private static final AtomicLong IDS = new AtomicLong(
			960_000_000_000_000_000L + (System.nanoTime() % 1_000_000_000L) * 10);

	private static String neueId() {
		return String.valueOf(IDS.incrementAndGet());
	}

	// Wer handelt
	private final String verwalter = neueId();      // „Server verwalten“ auf A, auf B nur Mitglied
	private final String kanalverwalter = neueId(); // nur „Kanäle verwalten“ auf A
	private final String adminB = neueId();         // Administrator auf B
	private final String fremder = neueId();        // auf keinem Server

	private final String guildA = neueId();
	private final String guildB = neueId();
	private final String kanalA = neueId();
	private final String kanalA2 = neueId();
	private final String kanalB = neueId();
	private final String kategorieA = neueId();
	private final String kategorieB = neueId();
	private final String rolleA = neueId();
	private final String rolleB = neueId();
	private final String everyoneA = guildA; // @everyone hat die ID des Servers

	private final ObjectMapper json = new ObjectMapper();
	private Protokoll p;
	private Guild a;
	private Guild b;
	private TicketApiServer server;
	private HttpClient client;
	private int port;
	private boolean verfuegbar;

	@BeforeAll
	void setUp() throws Exception {
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = dbUrl != null && !dbUrl.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_DB_URL fehlt — uebersprungen");
		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();

		p = new Protokoll();
		a = server(guildA, "Server A",
				Map.of(kanalA, Attrappen.kanal(p, "kanalA", kanalA, "tickets-a"),
						kanalA2, Attrappen.kanal(p, "kanalA2", kanalA2, "tickets-a2")),
				Map.of(kategorieA, kategorie(kategorieA, "OFFEN A")),
				Map.of(rolleA, Attrappen.rolle(p, rolleA, "support-a", false),
						everyoneA, Attrappen.rolle(p, everyoneA, "@everyone", true)),
				Map.of(verwalter, Attrappen.mitglied(p, verwalter, List.of(), Set.of(Permission.MANAGE_SERVER)),
						kanalverwalter, Attrappen.mitglied(p, kanalverwalter, List.of(),
								Set.of(Permission.MANAGE_CHANNEL))));
		b = server(guildB, "Server B",
				Map.of(kanalB, Attrappen.kanal(p, "kanalB", kanalB, "tickets-b")),
				Map.of(kategorieB, kategorie(kategorieB, "OFFEN B")),
				Map.of(rolleB, Attrappen.rolle(p, rolleB, "support-b", false)),
				Map.of(verwalter, Attrappen.mitglied(p, verwalter, List.of(), Set.of()),
						adminB, Attrappen.mitglied(p, adminB, List.of(), Set.of(Permission.ADMINISTRATOR))));
		final Map<String, Guild> server = Map.of(guildA, a, guildB, b);
		Bot.setJdaFuerTests(Attrappen.attrappe(JDA.class, "jda", p, Map.of(
				"getGuildById", x -> server.get(String.valueOf(MiscUtil.parseSnowflake(String.valueOf(x[0])))),
				"getGuilds", x -> List.of(a, b))));

		try (ServerSocket s = new ServerSocket(0)) {
			port = s.getLocalPort();
		}
		this.server = new TicketApiServer(port, TOKEN);
		this.server.start();
		client = HttpClient.newBuilder().connectTimeout(GEDULD).build();
	}

	@AfterAll
	void tearDown() {
		if (!verfuegbar) {
			return;
		}
		if (server != null) {
			server.stop();
		}
		Bot.setJdaFuerTests(null);
		for (final String g : List.of(guildA, guildB)) {
			Database.update("DELETE FROM blacklist WHERE guild_id = ?", g);
			Database.update("DELETE FROM menus WHERE guild_id = ?", g);
			Database.update("DELETE FROM panels WHERE guild_id = ?", g);
			Database.update("DELETE FROM guild_config WHERE guild_id = ?", g);
		}
	}

	@BeforeEach
	void leeren() {
		p.leeren();
	}

	// -----------------------------------------------------------------------
	// Attrappen
	// -----------------------------------------------------------------------

	/** Wie JDA: eine ID, die keine Zahl ist, wirft — eine Erwähnung „<@&…>“ also auch. */
	private static <T> Function<Object[], Object> nachId(Map<String, T> was) {
		return x -> was.get(String.valueOf(MiscUtil.parseSnowflake(String.valueOf(x[0]))));
	}

	private Category kategorie(String id, String name) {
		return Attrappen.attrappe(Category.class, "kategorie-" + name, p, Map.of(
				"getId", x -> id, "getName", x -> name));
	}

	private Guild server(String id, String name, Map<String, TextChannel> kanaele, Map<String, Category> kategorien,
			Map<String, Role> rollen, Map<String, Member> mitglieder) {
		final Map<String, Function<Object[], Object>> fest = new HashMap<>();
		fest.put("getId", x -> id);
		fest.put("getName", x -> name);
		fest.put("getTextChannelById", nachId(kanaele));
		fest.put("getCategoryById", nachId(kategorien));
		fest.put("getRoleById", nachId(rollen));
		fest.put("getMemberById", nachId(mitglieder));
		fest.put("getRoles", x -> List.copyOf(rollen.values()));
		fest.put("getCategories", x -> List.copyOf(kategorien.values()));
		fest.put("getTextChannels", x -> List.copyOf(kanaele.values()));
		return Attrappen.attrappe(Guild.class, "guild-" + name, p, fest);
	}

	// -----------------------------------------------------------------------
	// HTTP
	// -----------------------------------------------------------------------

	private HttpResponse<String> get(String pfad, String wer, String adminKopf) throws Exception {
		final HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pfad))
				.timeout(GEDULD).header("Authorization", "Bearer " + TOKEN).header("X-Discord-User", wer).GET();
		if (adminKopf != null) {
			r.header("X-Website-Admin", adminKopf);
		}
		return client.send(r.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String aktion, String wer, String adminKopf, String guild,
			Map<String, Object> koerper) throws Exception {
		final Map<String, Object> k = new LinkedHashMap<>(koerper);
		if (guild != null) {
			k.put("guild", guild);
		}
		final HttpRequest.Builder r = HttpRequest
				.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/verwaltung/" + aktion))
				.timeout(GEDULD).header("Authorization", "Bearer " + TOKEN).header("X-Discord-User", wer)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(k)));
		if (adminKopf != null) {
			r.header("X-Website-Admin", adminKopf);
		}
		return client.send(r.build(), HttpResponse.BodyHandlers.ofString());
	}

	/** Der Verwalter auf Server A. */
	private HttpResponse<String> aufA(String aktion, Map<String, Object> koerper) throws Exception {
		return post(aktion, verwalter, null, guildA, koerper);
	}

	private JsonNode ok(HttpResponse<String> r) throws Exception {
		assertEquals(200, r.statusCode(), r.body());
		return json.readTree(r.body());
	}

	private void abgelehnt(int code, HttpResponse<String> r, String imText) throws Exception {
		assertEquals(code, r.statusCode(), r.body());
		final String fehler = json.readTree(r.body()).path("error").asText();
		assertFalse(fehler.isBlank(), "Ablehnung ohne Satz: " + r.body());
		if (imText != null) {
			assertTrue(fehler.contains(imText), "erwartet „" + imText + "“ in: " + r.body());
		}
	}

	/** Fängt die Konsole mit, solange {@code arbeit} läuft — dort steht das Verwaltungsprotokoll. */
	private String konsole(Arbeit arbeit) throws Exception {
		final PrintStream alt = System.out;
		final ByteArrayOutputStream puffer = new ByteArrayOutputStream();
		System.setOut(new PrintStream(puffer, true, StandardCharsets.UTF_8));
		try {
			arbeit.tun();
		} finally {
			System.setOut(alt);
		}
		return puffer.toString(StandardCharsets.UTF_8);
	}

	@FunctionalInterface
	private interface Arbeit {
		void tun() throws Exception;
	}

	private long panelIn(String guild) {
		return PanelDao.create(guild, "va-" + System.nanoTime());
	}

	private long menuIn(String guild, String kanal) {
		return MenuDao.create(guild, kanal, Menu.Style.BUTTONS);
	}

	// -----------------------------------------------------------------------
	// Rechte
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Serverliste: nur Server mit „Server verwalten“/Administrator; Website-Admin sieht alle; Unbekannte keinen")
	void serverliste() throws Exception {
		assertEquals(List.of(guildA), ids(ok(get("/api/verwaltung/guilds", verwalter, null))));
		assertEquals(List.of(guildB), ids(ok(get("/api/verwaltung/guilds", adminB, null))));
		assertEquals(List.of(), ids(ok(get("/api/verwaltung/guilds", kanalverwalter, null))));
		assertEquals(List.of(), ids(ok(get("/api/verwaltung/guilds", fremder, null))));
		assertEquals(List.of(guildA, guildB), ids(ok(get("/api/verwaltung/guilds", fremder, "1"))));
		// Keine Zahl als Nutzer-ID (kommt von der Website nie vor): leer, nicht 500.
		assertEquals(List.of(), ids(ok(get("/api/verwaltung/guilds", "kein-nutzer", null))));
	}

	private static List<String> ids(JsonNode liste) {
		final List<String> aus = new ArrayList<>();
		liste.path("items").forEach(g -> aus.add(g.path("id").asText()));
		return aus;
	}

	@Test
	@DisplayName("Wer auf Server A verwalten darf, darf an Server B nichts lesen und nichts ändern")
	void fremderServer() throws Exception {
		GuildConfigDao.setGlobalLimit(guildB, 7);
		abgelehnt(403, get("/api/verwaltung?guild=" + guildB, verwalter, null), "Server verwalten");
		abgelehnt(403, post("panel/erstellen", verwalter, null, guildB, Map.of("name", "va-fremd")), null);
		abgelehnt(403, post("config/limit", verwalter, null, guildB, Map.of("anzahl", 0)), null);
		abgelehnt(403, post("sperre/hinzufuegen", verwalter, null, guildB, Map.of("wer", verwalter)), null);
		assertTrue(PanelDao.byName(guildB, "va-fremd").isEmpty());
		assertEquals(7, GuildConfigDao.get(guildB).globalMaxOpenTickets());
		assertEquals(0, Database.count("SELECT COUNT(*) FROM blacklist WHERE guild_id = ? AND subject_id = ?", guildB,
				verwalter));

		// Der Administrator von B darf dort sehr wohl — die Schwelle ist je Server.
		ok(get("/api/verwaltung?guild=" + guildB, adminB, null));
		ok(post("config/limit", adminB, null, guildB, Map.of("anzahl", 8)));
		assertEquals(8, GuildConfigDao.get(guildB).globalMaxOpenTickets());
		abgelehnt(403, post("config/limit", adminB, null, guildA, Map.of("anzahl", 0)), null);
	}

	@Test
	@DisplayName("„Kanäle verwalten“ reicht für Tickets, nicht für die Konfiguration")
	void kanaeleVerwaltenReichtNicht() throws Exception {
		abgelehnt(403, get("/api/verwaltung?guild=" + guildA, kanalverwalter, null), "Server verwalten");
		abgelehnt(403, post("panel/erstellen", kanalverwalter, null, guildA, Map.of("name", "va-kv")), null);
		assertTrue(PanelDao.byName(guildA, "va-kv").isEmpty());
	}

	@Test
	@DisplayName("Website-Admin nur bei X-Website-Admin: 1 — „true“, „0“ oder „ja“ zählen nicht")
	void adminKopfNurGenauEins() throws Exception {
		for (final String kopf : List.of("true", "0", "ja", "yes", "11")) {
			abgelehnt(403, get("/api/verwaltung?guild=" + guildA, fremder, kopf), null);
			abgelehnt(403, post("panel/erstellen", fremder, kopf, guildA, Map.of("name", "va-kopf")), null);
		}
		assertTrue(PanelDao.byName(guildA, "va-kopf").isEmpty());
		ok(get("/api/verwaltung?guild=" + guildA, fremder, "1"));
	}

	@Test
	@DisplayName("Ohne Recht 403 vor jeder Eingabeprüfung — ein Unbefugter erfährt nicht, welche Eingabe falsch wäre")
	void rechtVorEingabe() throws Exception {
		abgelehnt(403, post("gibt/es-nicht", fremder, null, guildA, Map.of()), "Server verwalten");
		abgelehnt(403, post("panel/setzen", fremder, null, guildA, Map.of("panel", "abc")), "Server verwalten");
		abgelehnt(403, post("menu/posten", fremder, null, guildA, Map.of()), "Server verwalten");
		// Der Befugte bekommt dagegen den sachlichen Fehler.
		abgelehnt(400, aufA("gibt/es-nicht", Map.of()), "Unbekannte Aktion");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", "abc")), "muss eine Zahl sein");
	}

	@Test
	@DisplayName("Server fehlt oder ist unbekannt: 400 mit Satz, kein 500")
	void serverFehlt() throws Exception {
		abgelehnt(400, post("panel/erstellen", verwalter, null, null, Map.of("name", "x")), "'guild' fehlt");
		abgelehnt(400, post("panel/erstellen", verwalter, null, "123456789012345678", Map.of("name", "x")),
				"Unbekannter Server");
		abgelehnt(400, post("panel/erstellen", verwalter, null, "kein-server", Map.of("name", "x")), null);
		abgelehnt(400, get("/api/verwaltung", verwalter, null), "'guild' fehlt");
		abgelehnt(400, get("/api/verwaltung?guild=kein-server", verwalter, null), null);
	}

	@Test
	@DisplayName("Protokoll: jede Änderung genau eine Zeile mit Quelle und Handelndem, Abgewiesenes keine")
	void protokoll() throws Exception {
		final String name = "va-proto-" + System.nanoTime();
		final String befugt = konsole(() -> ok(aufA("panel/erstellen", Map.of("name", name))));
		final List<String> zeilen = befugt.lines().filter(z -> z.contains("Ticket-Verwaltung")).toList();
		assertEquals(1, zeilen.size(), befugt);
		assertTrue(zeilen.get(0).contains("[Website] Server A · nutzer-" + verwalter + " (" + verwalter + ")"),
				zeilen.get(0));
		assertTrue(zeilen.get(0).contains("„" + name + "“ angelegt"), zeilen.get(0));

		final String admin = konsole(() -> ok(post("config/limit", fremder, "1", guildA, Map.of("anzahl", 0))));
		assertTrue(admin.contains("[Website, Website-Admin] Server A · ? (" + fremder + ")"), admin);

		// Auch eine Nutzer-ID, die keine Zahl ist, darf eine durchgeführte Änderung nicht als Fehler melden.
		final String seltsam = konsole(() -> ok(post("config/limit", "kein-nutzer", "1", guildA, Map.of("anzahl", 0))));
		assertTrue(seltsam.contains("? (kein-nutzer)"), seltsam);

		final String abgewiesen = konsole(() -> {
			abgelehnt(403, post("config/limit", fremder, null, guildA, Map.of("anzahl", 3)), null);
			abgelehnt(400, aufA("config/limit", Map.of("anzahl", 101)), null);
		});
		assertFalse(abgewiesen.contains("Ticket-Verwaltung"), abgewiesen);
	}

	// -----------------------------------------------------------------------
	// IDs eines anderen Servers
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Ein Panel von Server B lässt sich über eine Anfrage für Server A nicht ändern")
	void panelEinesAnderenServers() throws Exception {
		final long fremd = panelIn(guildB);
		PanelDao.addRole(fremd, rolleB, "support");

		abgelehnt(400, aufA("panel/setzen", Map.of("panel", fremd, "felder", Map.of("ZAEHLER", 42))), "Kein Panel");
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", fremd, "rolle", rolleB, "entfernen", true)), "Kein Panel");
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", fremd, "rolle", rolleA)), "Kein Panel");
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", fremd, "fragen",
				List.of(Map.of("label", "Untergeschoben")))), "Kein Panel");

		final Panel danach = PanelDao.byId(fremd).orElseThrow();
		assertEquals(0, danach.counter());
		assertEquals(List.of(rolleB), PanelDao.supportRoles(fremd));
		assertTrue(FrageDao.vonPanel(fremd).isEmpty());
	}

	@Test
	@DisplayName("Ein Menü von Server B lässt sich über Server A weder ändern noch posten noch löschen")
	void menuEinesAnderenServers() throws Exception {
		final long panelB = panelIn(guildB);
		final long panelB2 = panelIn(guildB);
		final long fremd = menuIn(guildB, kanalB);
		MenuDao.setEmbed(fremd, "Original", "Text", null, null);
		MenuDao.addEntry(fremd, panelB, "Eins", null, null, 2, 0);
		MenuDao.addEntry(fremd, panelB2, "Zwei", null, null, 2, 1);

		final List<Map<String, Object>> versuche = List.of(
				Map.of("aktion", "menu/text", "menu", fremd, "titel", "Gekapert"),
				Map.of("aktion", "menu/stil", "menu", fremd, "stil", "dropdown"),
				Map.of("aktion", "menu/kanal", "menu", fremd, "kanal", kanalA),
				Map.of("aktion", "menu/eintrag-entfernen", "menu", fremd, "panel", panelB),
				Map.of("aktion", "menu/reihenfolge", "menu", fremd, "panels", List.of(panelB2, panelB)),
				Map.of("aktion", "menu/posten", "menu", fremd),
				Map.of("aktion", "menu/loeschen", "menu", fremd));
		for (final Map<String, Object> v : versuche) {
			final Map<String, Object> k = new HashMap<>(v);
			final String aktion = (String) k.remove("aktion");
			abgelehnt(400, aufA(aktion, k), "Kein Menü");
		}

		final Menu danach = MenuDao.byId(fremd).orElseThrow();
		assertEquals("Original", danach.embedTitle());
		assertEquals(Menu.Style.BUTTONS, danach.style());
		assertEquals(kanalB, danach.channelId());
		assertFalse(danach.isPosted());
		assertEquals(List.of(panelB, panelB2), MenuDao.entries(fremd).stream().map(MenuEntry::panelId).toList());
		assertFalse(p.enthaelt("sendMessage"), "Es wurde etwas gepostet: " + p);
	}

	@Test
	@DisplayName("Ein Panel von Server B lässt sich nicht in ein Menü von Server A hängen")
	void fremdesPanelInsEigeneMenu() throws Exception {
		final long eigenes = menuIn(guildA, kanalA);
		final long fremd = panelIn(guildB);
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", eigenes, "panel", fremd)), "Kein Panel");
		assertTrue(MenuDao.entries(eigenes).isEmpty());
	}

	@Test
	@DisplayName("Kanal, Kategorie und Rolle von Server B werden auf Server A abgewiesen")
	void entitaetenEinesAnderenServers() throws Exception {
		final long panel = panelIn(guildA);
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("LOG_KANAL", kanalB))),
				"keinen Textkanal");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("KATEGORIE_OFFEN", kategorieB))),
				"keine Kategorie");
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", panel, "rolle", rolleB)), "keine Rolle");
		abgelehnt(400, aufA("menu/erstellen", Map.of("kanal", kanalB)), "keinen Textkanal");
		final long menu = menuIn(guildA, kanalA);
		abgelehnt(400, aufA("menu/kanal", Map.of("menu", menu, "kanal", kanalB)), "keinen Textkanal");

		final Panel danach = PanelDao.byId(panel).orElseThrow();
		assertNull(danach.logChannelId());
		assertNull(danach.categoryOpened());
		assertTrue(PanelDao.supportRoles(panel).isEmpty());
		assertEquals(kanalA, MenuDao.byId(menu).orElseThrow().channelId());
		assertTrue(MenuDao.byGuild(guildA).stream().noneMatch(m -> m.channelId().equals(kanalB)));
	}

	@Test
	@DisplayName("Die Übersicht von Server A zeigt nichts von Server B")
	void uebersichtNurEigenerServer() throws Exception {
		final long eigenes = panelIn(guildA);
		final long fremd = panelIn(guildB);
		final long fremdesMenu = menuIn(guildB, kanalB);
		Verwaltung_sperren(guildB, fremder);

		final JsonNode u = ok(get("/api/verwaltung?guild=" + guildA, verwalter, null));
		final List<Long> panels = new ArrayList<>();
		u.path("panels").forEach(x -> panels.add(x.path("id").asLong()));
		assertTrue(panels.contains(eigenes));
		assertFalse(panels.contains(fremd));
		u.path("menus").forEach(m -> assertFalse(m.path("id").asLong() == fremdesMenu));
		u.path("sperrliste").forEach(s -> assertFalse(fremder.equals(s.path("subject_id").asText())));
		assertFalse(u.toString().contains(kanalB));
		assertFalse(u.toString().contains(rolleB));
		assertFalse(u.path("rollen").toString().contains("\"" + everyoneA + "\""), "@everyone gehört nicht in die Auswahl");
	}

	private static void Verwaltung_sperren(String guild, String wer) {
		verwaltung.Verwaltung.sperren(guild, wer, false, "va", "va");
	}

	// -----------------------------------------------------------------------
	// Eingabeprüfung
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("panel/setzen: fehlende, leere, falsch geformte und unpassende Felder — 400, Panel unverändert")
	void panelSetzenEingaben() throws Exception {
		final long panel = panelIn(guildA);
		final Panel vorher = PanelDao.byId(panel).orElseThrow();
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel)), "Keine Felder");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of())), "Keine Felder");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", List.of("ZAEHLER"))), "Keine Felder");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("GUILD_ID", "1"))), "Unbekanntes Feld");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("ZAEHLER", "abc"))), "passt nicht");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("ZAEHLER", 99_999_999_999L))),
				"passt nicht");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("ZAEHLER", 1.5))), "passt nicht");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("AKTIV", "vielleicht"))),
				"passt nicht");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("MAX_OFFEN", 101))), "Limit");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("COOLDOWN", -1))), "Cooldown");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("NAME_OFFEN", "x".repeat(91)))),
				"Namensmuster");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("WILLKOMMENSTEXT", "x".repeat(1801)))),
				"Willkommenstext");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of("LOG_KANAL", "#tickets"))),
				"keine Discord-ID");
		abgelehnt(400, aufA("panel/setzen", Map.of("panel", 999_999_999_999L, "felder", Map.of("ZAEHLER", 1))),
				"Kein Panel");
		assertEquals(vorher, PanelDao.byId(panel).orElseThrow());

		// Erwähnungen und JSON-Wahrheitswerte kommen richtig an.
		ok(aufA("panel/setzen", Map.of("panel", panel, "felder", Map.of(
				"LOG_KANAL", "<#" + kanalA + ">", "KATEGORIE_OFFEN", kategorieA, "AKTIV", false, "ZAEHLER", "12"))));
		final Panel danach = PanelDao.byId(panel).orElseThrow();
		assertEquals(kanalA, danach.logChannelId());
		assertEquals(kategorieA, danach.categoryOpened());
		assertFalse(danach.active());
		assertEquals(12, danach.counter());
	}

	@Test
	@DisplayName("panel/erstellen: leerer, zu langer und doppelter Name — 400; gleicher Name auf Server B erlaubt")
	void panelErstellenEingaben() throws Exception {
		final String name = "va-name-" + System.nanoTime();
		abgelehnt(400, aufA("panel/erstellen", Map.of()), "'name' fehlt");
		abgelehnt(400, aufA("panel/erstellen", Map.of("name", "   ")), "'name' fehlt");
		abgelehnt(400, aufA("panel/erstellen", Map.of("name", "x".repeat(81))), "zu lang");
		ok(aufA("panel/erstellen", Map.of("name", "  " + name + "  ")));
		assertTrue(PanelDao.byName(guildA, name).isPresent(), "Leerzeichen am Rand gehören nicht zum Namen");
		abgelehnt(400, aufA("panel/erstellen", Map.of("name", name)), "gibt es schon");
		ok(post("panel/erstellen", adminB, null, guildB, Map.of("name", name)));
	}

	@Test
	@DisplayName("panel/rolle: unbekannte Art, keine ID, @everyone — 400; Entfernen geht auch für gelöschte Rollen")
	void panelRolleEingaben() throws Exception {
		final long panel = panelIn(guildA);
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", panel, "rolle", rolleA, "art", "admin")), "support");
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", panel, "rolle", "support-a")), "keine Discord-ID");
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", panel)), "'rolle' fehlt");
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", panel, "rolle", everyoneA)), "@everyone");
		abgelehnt(400, aufA("panel/rolle", Map.of("panel", panel, "rolle", everyoneA, "art", "ping")), "@everyone");
		assertTrue(PanelDao.supportRoles(panel).isEmpty());
		assertTrue(PanelDao.pingRoles(panel).isEmpty());

		final String geloescht = neueId();
		PanelDao.addRole(panel, geloescht, "support");
		ok(aufA("panel/rolle", Map.of("panel", panel, "rolle", geloescht, "entfernen", true)));
		assertTrue(PanelDao.supportRoles(panel).isEmpty());
	}

	@Test
	@DisplayName("panel/rolle: eine eingefügte Erwähnung <@&…> wird gespeichert UND mit 200 bestätigt")
	void panelRolleAlsErwaehnung() throws Exception {
		final long panel = panelIn(guildA);
		final String ausgabe = konsole(() -> {
			final JsonNode r = ok(aufA("panel/rolle", Map.of("panel", panel, "rolle", "<@&" + rolleA + ">", "art", "ping")));
			assertTrue(r.path("meldung").asText().contains("support-a"), r.toString());
		});
		assertEquals(List.of(rolleA), PanelDao.pingRoles(panel));
		assertTrue(ausgabe.contains("Ticket-Verwaltung"), "Die Änderung fehlt im Protokoll: " + ausgabe);

		ok(aufA("panel/rolle", Map.of("panel", panel, "rolle", "<@&" + rolleA + ">", "art", "ping", "entfernen", true)));
		assertTrue(PanelDao.pingRoles(panel).isEmpty());
	}

	@Test
	@DisplayName("panel/fragen: Nicht-Objekte, sechs Fragen, kaputte Höchstlänge — 400; fehlende Liste löscht das Formular nicht")
	void fragenEingaben() throws Exception {
		final long panel = panelIn(guildA);
		ok(aufA("panel/fragen", Map.of("panel", panel, "fragen", List.of(Map.of("label", "Spielername")))));
		final List<Frage> vorher = FrageDao.vonPanel(panel);
		assertEquals(1, vorher.size());
		assertTrue(vorher.get(0).pflicht(), "Pflicht ist der Standard");

		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel, "fragen", List.of("Spielername"))), "Objekte");
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel, "fragen",
				List.of(Map.of("label", "a"), Map.of("label", "b"), Map.of("label", "c"), Map.of("label", "d"),
						Map.of("label", "e"), Map.of("label", "f")))), "Höchstens 5");
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel, "fragen", List.of(Map.of("label", "a", "max", "viel")))),
				"Zahl");
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel, "fragen", List.of(Map.of("label", "a", "max", 0)))),
				"Höchstlänge");
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel, "fragen",
				List.of(Map.of("label", "a", "placeholder", "x".repeat(101))))), "Platzhalter");
		// Ein Tippfehler im Schlüssel oder ein vergessenes Feld darf das Formular nicht still entfernen.
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel)), "fragen");
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel, "frage", List.of())), "fragen");
		abgelehnt(400, aufA("panel/fragen", Map.of("panel", panel, "fragen", "keine Liste")), "fragen");
		assertEquals(vorher, FrageDao.vonPanel(panel));

		// Eine leere Liste ist dagegen der ausdrückliche Wunsch, das Formular zu entfernen.
		final JsonNode r = ok(aufA("panel/fragen", Map.of("panel", panel, "fragen", List.of())));
		assertTrue(r.path("meldung").asText().contains("Formular entfernt"));
		assertTrue(FrageDao.vonPanel(panel).isEmpty());
	}

	@Test
	@DisplayName("menu/text: kaputte, zu große und gebrochene Farben, leerer Inhalt, zu lange Texte — 400, Menü unverändert")
	void menuTextEingaben() throws Exception {
		final long menu = menuIn(guildA, kanalA);
		ok(aufA("menu/text", Map.of("menu", menu, "titel", "Vorher", "farbe", "#1ec45c")));
		assertEquals(0x1ec45c, MenuDao.byId(menu).orElseThrow().embedColor());

		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", "x", "farbe", "grün")), "keine Farbe");
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", "x", "farbe", "#1000000")), "Farbe");
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", "x", "farbe", -1)), "Farbe");
		// 2^32 + 0x1ec45c: als int wäre das wieder eine gültige Farbe — darf nicht still umbrechen.
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", "x", "farbe", 4_296_983_644L)), "Farbe");
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", "x", "farbe", 1.5)), "Farbe");
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", " ", "text", "")), "Titel oder einen Text");
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", "x".repeat(257))), "Titel");
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "text", "x".repeat(4001))), "Text");
		abgelehnt(400, aufA("menu/text", Map.of("menu", menu, "titel", "x", "platzhalter", "x".repeat(151))),
				"Platzhalter");
		final Menu danach = MenuDao.byId(menu).orElseThrow();
		assertEquals("Vorher", danach.embedTitle());
		assertEquals(0x1ec45c, danach.embedColor());

		ok(aufA("menu/text", Map.of("menu", menu, "titel", "Zahl", "farbe", 0xff0000)));
		assertEquals(0xff0000, MenuDao.byId(menu).orElseThrow().embedColor());
	}

	@Test
	@DisplayName("menu/erstellen und menu/stil: unbekannter Stil, Kanal fehlt oder ist keine ID — 400")
	void menuErstellenEingaben() throws Exception {
		final int vorher = MenuDao.byGuild(guildA).size();
		abgelehnt(400, aufA("menu/erstellen", Map.of("kanal", kanalA, "stil", "liste")), "Stil");
		abgelehnt(400, aufA("menu/erstellen", Map.of()), "'kanal' fehlt");
		abgelehnt(400, aufA("menu/erstellen", Map.of("kanal", "tickets-a")), "keine Discord-ID");
		abgelehnt(400, aufA("menu/erstellen", Map.of("kanal", kategorieA)), "keinen Textkanal");
		assertEquals(vorher, MenuDao.byGuild(guildA).size());

		ok(aufA("menu/erstellen", Map.of("kanal", "<#" + kanalA2 + ">", "stil", "dropdown")));
		final Menu neu = MenuDao.byGuild(guildA).stream().filter(m -> m.channelId().equals(kanalA2)).findFirst()
				.orElseThrow();
		assertEquals(Menu.Style.SELECT, neu.style());
		assertFalse(neu.isPosted(), "Anlegen postet nie");
		abgelehnt(400, aufA("menu/stil", Map.of("menu", neu.id(), "stil", "liste")), "Stil");
		abgelehnt(400, aufA("menu/stil", Map.of("menu", neu.id())), "'stil' fehlt");
		assertEquals(Menu.Style.SELECT, MenuDao.byId(neu.id()).orElseThrow().style());
		assertFalse(p.enthaelt("sendMessage"), "Es wurde etwas gepostet: " + p);
	}

	@Test
	@DisplayName("menu/eintrag: Knopfstil, Position, Emoji, Beschriftung geprüft; höchstens 25 Einträge")
	void eintragEingaben() throws Exception {
		final long menu = menuIn(guildA, kanalA);
		final long panel = panelIn(guildA);
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "knopfstil", 0)), "Knopfstil");
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "knopfstil", 5)), "Knopfstil");
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "position", -1)), "Position");
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "position", 1000)), "Position");
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "emoji", ":ticket:")), "Emoji");
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "label", "x".repeat(81))),
				"Beschriftung");
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "beschreibung", "x".repeat(101))),
				"Beschreibung");
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "knopfstil", "blau")), "Zahl");
		assertTrue(MenuDao.entries(menu).isEmpty());

		// Ohne Beschriftung gilt der Panelname; ein zweiter Aufruf ändert, statt zu doppeln.
		ok(aufA("menu/eintrag", Map.of("menu", menu, "panel", panel)));
		ok(aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "emoji", "🎫", "knopfstil", 3)));
		final List<MenuEntry> e = MenuDao.entries(menu);
		assertEquals(1, e.size());
		assertEquals(PanelDao.byId(panel).orElseThrow().name(), e.get(0).label());
		assertEquals(3, e.get(0).buttonStyle());

		for (int i = 1; i < 25; i++) {
			MenuDao.addEntry(menu, panelIn(guildA), "e" + i, null, null, 2, i);
		}
		abgelehnt(400, aufA("menu/eintrag", Map.of("menu", menu, "panel", panelIn(guildA))), "höchstens 25");
		assertEquals(25, MenuDao.entries(menu).size());
		// Einen vorhandenen Eintrag zu ändern geht auch im vollen Menü.
		ok(aufA("menu/eintrag", Map.of("menu", menu, "panel", panel, "label", "Geändert")));
	}

	@Test
	@DisplayName("menu/reihenfolge: nur eine vollständige Liste ohne Doppelte setzt die Reihenfolge")
	void reihenfolge() throws Exception {
		final long menu = menuIn(guildA, kanalA);
		final long eins = panelIn(guildA);
		final long zwei = panelIn(guildA);
		final long drei = panelIn(guildA);
		MenuDao.addEntry(menu, eins, "A", null, null, 2, 0);
		MenuDao.addEntry(menu, zwei, "B", null, null, 2, 1);
		MenuDao.addEntry(menu, drei, "C", null, null, 2, 2);

		ok(aufA("menu/reihenfolge", Map.of("menu", menu, "panels", List.of(drei, eins, zwei))));
		assertEquals(List.of(drei, eins, zwei), reihe(menu));

		abgelehnt(400, aufA("menu/reihenfolge", Map.of("menu", menu, "panels", List.of(drei, eins, 999_999_999L))),
				"steht nicht");
		// Unvollständig: „zwei“ behielte Position 2, „eins“ bekäme 1 — scheinbar
		// harmlos, aber [zwei] allein ergäbe zwei Einträge auf Position 0, deren
		// Reihenfolge dann am Zufall der Beschriftung hängt.
		abgelehnt(400, aufA("menu/reihenfolge", Map.of("menu", menu, "panels", List.of(zwei))), "alle");
		abgelehnt(400, aufA("menu/reihenfolge", Map.of("menu", menu, "panels", List.of(zwei, zwei, eins))), "doppelt");
		abgelehnt(400, aufA("menu/reihenfolge", Map.of("menu", menu, "panels", List.of(drei, eins, zwei, zwei))),
				"doppelt");
		abgelehnt(400, aufA("menu/reihenfolge", Map.of("menu", menu, "panels", List.of("drei", "eins"))),
				"keine Panel-ID");
		abgelehnt(400, aufA("menu/reihenfolge", Map.of("menu", menu)), "panels");
		assertEquals(List.of(drei, eins, zwei), reihe(menu));
		final List<Integer> positionen = MenuDao.entries(menu).stream().map(MenuEntry::position).toList();
		assertEquals(List.of(0, 1, 2), positionen);
	}

	private static List<Long> reihe(long menu) {
		return MenuDao.entries(menu).stream().map(MenuEntry::panelId).toList();
	}

	@Test
	@DisplayName("menu/posten und menus/abgleichen: unfertige Menüs werden nicht gepostet, nie gepostete nicht abgeglichen")
	void postenUnfertig() throws Exception {
		final long menu = menuIn(guildA, kanalA);
		abgelehnt(400, aufA("menu/posten", Map.of("menu", menu)), "kein Panel");
		MenuDao.addEntry(menu, panelIn(guildA), "Hilfe", null, null, 2, 0);
		abgelehnt(400, aufA("menu/posten", Map.of("menu", menu)), "weder Titel noch Text");
		final long verschwunden = menuIn(guildA, neueId());
		MenuDao.setEmbed(verschwunden, "T", null, null, null);
		MenuDao.addEntry(verschwunden, panelIn(guildA), "Hilfe", null, null, 2, 0);
		abgelehnt(400, aufA("menu/posten", Map.of("menu", verschwunden)), "existiert nicht mehr");
		abgelehnt(400, aufA("menu/posten", Map.of()), "'menu' fehlt");

		MenuDao.setEmbed(menu, "Fertig", null, null, null);
		final JsonNode r = ok(aufA("menus/abgleichen", Map.of()));
		assertTrue(r.path("meldung").asText().startsWith("0 "), r.toString());
		assertFalse(p.enthaelt("sendMessage"), "Abgleichen hat ein nie gepostetes Menü gepostet: " + p);
	}

	@Test
	@DisplayName("config/limit: negativ, über 100, keine Zahl, fehlt — 400, altes Limit bleibt; 0 heißt unbegrenzt")
	void limitEingaben() throws Exception {
		ok(aufA("config/limit", Map.of("anzahl", 5)));
		for (final Object falsch : List.of(-1, 101, "fünf", 3_000_000_000L)) {
			abgelehnt(400, aufA("config/limit", Map.of("anzahl", falsch)), null);
		}
		abgelehnt(400, aufA("config/limit", Map.of()), "'anzahl' fehlt");
		assertEquals(5, GuildConfigDao.get(guildA).globalMaxOpenTickets());
		final JsonNode r = ok(aufA("config/limit", Map.of("anzahl", 0)));
		assertTrue(r.path("meldung").asText().contains("unbegrenzt"));
	}

	@Test
	@DisplayName("Sperrliste: ID statt Name abgewiesen, Grund begrenzt, Erwähnung wird zur ID, „gesperrt von“ kommt aus der Anmeldung")
	void sperrliste() throws Exception {
		final String person = neueId();
		abgelehnt(400, aufA("sperre/hinzufuegen", Map.of("wer", "Simon")), "keine Discord-ID");
		abgelehnt(400, aufA("sperre/hinzufuegen", Map.of()), "'wer' fehlt");
		abgelehnt(400, aufA("sperre/hinzufuegen", Map.of("wer", person, "grund", "x".repeat(501))), "Grund");
		assertEquals(0, Database.count("SELECT COUNT(*) FROM blacklist WHERE guild_id = ?", guildA));

		// Ein „added_by“ im Körper darf nichts bewirken — wer sperrt, setzt die API aus X-Discord-User.
		ok(aufA("sperre/hinzufuegen", Map.of("wer", "<@" + person + ">", "grund", "Spam", "added_by", fremder)));
		ok(aufA("sperre/hinzufuegen", Map.of("wer", rolleA, "rolle", true)));
		final JsonNode u = ok(get("/api/verwaltung?guild=" + guildA, verwalter, null));
		final Map<String, JsonNode> eintraege = new HashMap<>();
		u.path("sperrliste").forEach(s -> eintraege.put(s.path("subject_id").asText(), s));
		assertEquals(Set.of(person, rolleA), eintraege.keySet());
		assertEquals(verwalter, eintraege.get(person).path("added_by").asText());
		assertEquals("Spam", eintraege.get(person).path("reason").asText());
		assertFalse(eintraege.get(person).path("is_role").asBoolean());
		assertTrue(eintraege.get(rolleA).path("is_role").asBoolean());
		assertEquals("support-a", eintraege.get(rolleA).path("name").asText());

		abgelehnt(400, aufA("sperre/entfernen", Map.of("wer", "Simon")), "keine Discord-ID");
		ok(aufA("sperre/entfernen", Map.of("wer", "<@" + person + ">")));
		ok(aufA("sperre/entfernen", Map.of("wer", rolleA)));
		assertEquals(0, Database.count("SELECT COUNT(*) FROM blacklist WHERE guild_id = ?", guildA));
	}
}
