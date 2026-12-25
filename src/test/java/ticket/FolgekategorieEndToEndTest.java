package ticket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import db.Database;
import db.GuildConfigDao;
import db.PanelDao;
import db.TicketDao;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;
import robust.WegwerfSchema;

/**
 * Folgekategorien gegen echtes Discord (Testserver) und ein Wegwerf-Schema.
 *
 * Kein einziges Ticket steht in der echten Datenbank — der mitlaufende
 * Produktivbot hält die gelöschten Kanäle deshalb nie für Tickets.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FolgekategorieEndToEndTest {

	/** Wie "F2P 2027": die Zahl gehört zum Namen. Eindeutig, damit Reste alter Läufe nicht stören. */
	private final String stamm = "folge-test " + System.currentTimeMillis();

	private WegwerfSchema schema;
	private JDA jda;
	private Guild guild;
	private Category erste;
	private Category dahinter;
	private long panelId;
	private boolean verfuegbar;
	private Map<String, Integer> positionenVorher;

	@BeforeAll
	void setUp() throws Exception {
		final String token = System.getenv("TICKETBOT_TOKEN");
		final String guildId = System.getenv("TICKETBOT_TEST_GUILD");
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = token != null && !token.isBlank() && guildId != null && !guildId.isBlank()
				&& dbUrl != null && !dbUrl.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_TOKEN/TEST_GUILD/DB_URL fehlen — uebersprungen");
		// Dieser Test legt Dutzende Kanäle an: Gürtel und Hosenträger.
		assertFalse(List.of("733857906117574717", "1108449987827876022").contains(guildId), "Produktivserver!");

		final String user = System.getenv("TICKETBOT_DB_USER");
		final String pw = System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", "");
		schema = new WegwerfSchema(dbUrl, user, pw);
		Database.init(schema.urlUeber(Integer.parseInt(WegwerfSchema.hostUndPort(dbUrl)[1])), user, pw);
		Database.applySchema();

		jda = JDABuilder.createDefault(token).enableIntents(GatewayIntent.GUILD_MEMBERS).build().awaitReady();
		guild = jda.getGuildById(guildId);
		assertNotNull(guild, "Der Bot ist nicht auf dem Testserver");
		GuildConfigDao.setGlobalLimit(guildId, 0);

		erste = guild.createCategory(stamm)
				.addRolePermissionOverride(guild.getPublicRole().getIdLong(), null, EnumSet.of(Permission.VIEW_CHANNEL))
				.addMemberPermissionOverride(guild.getSelfMember().getIdLong(),
						EnumSet.of(Permission.VIEW_CHANNEL, Permission.MANAGE_CHANNEL), null)
				.complete();
		dahinter = guild.createCategory("folge-dahinter").complete();
		positionenVorher = positionen();

		panelId = PanelDao.create(guildId, "folge");
		PanelDao.set(panelId, "category_opened", erste.getId());
		PanelDao.set(panelId, "category_closed", erste.getId());
		PanelDao.set(panelId, "name_pattern_open", "folge-{count}");
		PanelDao.set(panelId, "name_pattern_closed", "folge-zu-{count}");
		PanelDao.set(panelId, "max_open_per_user", 0);
	}

	@AfterEach
	void zuruecksetzen() {
		Zielkategorie.jeKategorie = 50;
		Zielkategorie.neueKategorieBis = 490;
		Zielkategorie.warnenAb = 450;
		Zielkategorie.entwarnenUnter = 430;
		Zielkategorie.allesVergessen();
	}

	@AfterAll
	void tearDown() throws Exception {
		if (!verfuegbar) {
			return;
		}
		try {
			if (guild != null) {
				Thread.sleep(1_500);
				for (final TextChannel k : guild.getTextChannels()) {
					if (k.getName().startsWith("folge-")) {
						k.delete().complete();
					}
				}
				for (final Category k : guild.getCategories()) {
					if (k.getName().startsWith(stamm) || k.getName().equals("folge-dahinter")) {
						k.delete().complete();
					}
				}
			}
		} finally {
			Database.shutdown();
			if (schema != null) {
				schema.close();
			}
			if (jda != null) {
				jda.shutdownNow();
			}
		}
	}

	// -----------------------------------------------------------------------

	@Test
	@Order(1)
	@DisplayName("48 von 50 belegt, 8 öffnen gleichzeitig: genau eine Folgekategorie, keine über 50")
	void ueberlaufGleichzeitig() throws Exception {
		for (int i = 0; i < 48; i++) {
			erste.createTextChannel("folge-voll-" + i).complete();
		}
		final List<TicketService.OpenResult> r = oeffneGleichzeitig(8);

		assertEquals(1, folgen().size(), "Folgekategorien: " + folgen());
		final Category zweite = folgen().get(0);
		assertEquals(stamm + " 2", zweite.getName());
		final long inErster = r.stream().filter(x -> elternId(x).equals(erste.getId())).count();
		final long inZweiter = r.stream().filter(x -> elternId(x).equals(zweite.getId())).count();
		assertEquals(8, inErster + inZweiter, "Alle Tickets liegen in einer der beiden Kategorien");
		assertTrue(inErster <= 2, "Die erste darf nicht über 50 laufen, bekam " + inErster);

		// Frisch bei Discord nachfragen, nicht im Cache.
		final Map<String, Integer> nachher = positionen();
		assertTrue(nachher.containsKey(erste.getId()) && nachher.containsKey(dahinter.getId()));
		positionenVorher.forEach((id, pos) -> {
			// Auf dem Testserver proben auch andere Läufe: verschwindet deren
			// Kanal mittendrin (25.12.2026), ist er weg, nicht verschoben.
			if (nachher.containsKey(id)) {
				assertEquals(pos, nachher.get(id), "Bestehender Kanal " + id + " wurde verschoben");
			}
		});
		final List<String> folge = guild.getCategories().stream().map(Category::getName).toList();
		assertEquals(folge.indexOf(stamm) + 1, folge.indexOf(stamm + " 2"), "Direkt hinter der Vorgängerin: " + folge);
		assertTrue(folge.indexOf("folge-dahinter") > folge.indexOf(stamm + " 2"), folge.toString());

		assertEquals(erste.getPermissionOverrides().size(), zweite.getPermissionOverrides().size());
		for (final PermissionOverride o : erste.getPermissionOverrides()) {
			final PermissionOverride n = zweite.getPermissionOverrides().stream()
					.filter(x -> x.getIdLong() == o.getIdLong()).findFirst().orElseThrow();
			assertEquals(o.getAllowedRaw(), n.getAllowedRaw());
			assertEquals(o.getDeniedRaw(), n.getDeniedRaw());
		}
	}

	@Test
	@Order(2)
	@DisplayName("Glaubt der Bot an Platz, den Discord nicht hat, landet das Ticket trotzdem in der Folgekategorie")
	void discordSagtVoll() throws Exception {
		while (erste.getChannels().size() < 50) {
			erste.createTextChannel("folge-voll-nach").complete();
		}
		Zielkategorie.jeKategorie = 60;
		final TicketService.OpenResult r = TicketService.open(guild, panel(), opener(100));
		assertTrue(r.ok(), r.error());
		assertEquals(folgen().get(0).getId(), elternId(r), "Kategorie nach Discords Absage");
	}

	@Test
	@Order(3)
	@DisplayName("Ist auch die zweite voll, entsteht die dritte — hinter der zweiten")
	void dritte() throws Exception {
		Zielkategorie.jeKategorie = folgen().get(0).getChannels().size();
		final List<TicketService.OpenResult> r = oeffneGleichzeitig(4);
		assertEquals(List.of(stamm + " 2", stamm + " 3"), folgen().stream().map(Category::getName).toList());
		r.forEach(x -> assertEquals(folgen().get(1).getId(), elternId(x)));
		final List<String> folge = guild.getCategories().stream().map(Category::getName).toList();
		assertEquals(folge.indexOf(stamm) + 2, folge.indexOf(stamm + " 3"), folge.toString());
	}

	@Test
	@Order(4)
	@DisplayName("Schließen und Wiederöffnen lässt das Ticket in seiner Folgekategorie und legt nichts an")
	void bleibtInDerReihe() throws Exception {
		final TicketService.OpenResult r = TicketService.open(guild, panel(), opener(200));
		assertTrue(r.ok(), r.error());
		final String eltern = elternId(r);
		assertFalse(eltern.equals(erste.getId()));
		Zielkategorie.jeKategorie = 1;   // alles gilt als voll
		final Ticket t = TicketDao.byChannel(r.channel().getId()).orElseThrow();
		assertTrue(TicketService.close(guild, t, panel(), "1", "Test"));
		TicketService.reopen(guild, t, panel());
		Thread.sleep(1_500);
		assertEquals(eltern, guild.getTextChannelById(r.channel().getId()).getParentCategoryId());
		assertEquals(2, folgen().size());
	}

	@Test
	@Order(5)
	@DisplayName("Nahe der Servergrenze: keine neue Kategorie, Ticket ohne Kategorie, genau eine Warnung")
	void nahDerGrenze() {
		Zielkategorie.jeKategorie = 1;
		Zielkategorie.neueKategorieBis = 10;
		Zielkategorie.warnenAb = 10;
		Zielkategorie.entwarnenUnter = 5;
		final TicketService.OpenResult r = TicketService.open(guild, panel(), opener(300));
		assertTrue(r.ok(), r.error());
		assertNull(r.channel().getParentCategory());
		assertEquals(2, folgen().size());
		assertFalse(GuildConfigDao.kanalwarnungVermerken(guild.getId()), "Die Warnung muss vermerkt sein");

		Zielkategorie.warnenAb = 450;
		Zielkategorie.entwarnenUnter = 430;
		Zielkategorie.warneVorServergrenze(guild);
		assertTrue(GuildConfigDao.kanalwarnungVermerken(guild.getId()), "Deutlich darunter wird wieder scharf");
	}

	// -----------------------------------------------------------------------

	private Panel panel() {
		return PanelDao.byId(panelId).orElseThrow();
	}

	private List<Category> folgen() {
		return guild.getCategories().stream().filter(k -> k.getName().startsWith(stamm + " ")).toList();
	}

	private static String elternId(TicketService.OpenResult r) {
		return String.valueOf(r.channel().getParentCategoryId());
	}

	/** Positionen aller Kanäle, frisch per REST. */
	private Map<String, Integer> positionen() {
		final Map<String, Integer> m = new TreeMap<>();
		final var weg = net.dv8tion.jda.api.requests.Route.Guilds.GET_CHANNELS.compile(guild.getId());
		final var kanaele = new net.dv8tion.jda.internal.requests.RestActionImpl<net.dv8tion.jda.api.utils.data.DataArray>(
				jda, weg, (antwort, anfrage) -> antwort.getArray()).complete();
		for (int i = 0; i < kanaele.length(); i++) {
			m.put(kanaele.getObject(i).getString("id"), kanaele.getObject(i).getInt("position"));
		}
		return m;
	}

	/**
	 * Der Bot selbst unter wechselnder Nutzer-ID: {@code open} reiht Klicks
	 * desselben Nutzers hintereinander, der Wettlauf braucht verschiedene.
	 */
	private Member opener(int nr) {
		final Member ich = guild.getSelfMember();
		return (Member) Proxy.newProxyInstance(Member.class.getClassLoader(), new Class<?>[] { Member.class },
				(proxy, m, args) -> {
					if (m.getName().equals("getId")) {
						return String.valueOf(1000 + nr);
					}
					try {
						return m.invoke(ich, args);
					} catch (final InvocationTargetException e) {
						throw e.getCause();
					}
				});
	}

	private List<TicketService.OpenResult> oeffneGleichzeitig(int n) throws Exception {
		final Panel panel = panel();
		final CountDownLatch los = new CountDownLatch(1);
		final ExecutorService pool = Executors.newFixedThreadPool(n);
		try {
			final List<Future<TicketService.OpenResult>> laeufe = new ArrayList<>();
			for (int i = 0; i < n; i++) {
				final Member m = opener(i);
				laeufe.add(pool.submit(() -> {
					los.await();
					return TicketService.open(guild, panel, m);
				}));
			}
			los.countDown();
			final List<TicketService.OpenResult> aus = new ArrayList<>();
			for (final Future<TicketService.OpenResult> f : laeufe) {
				final TicketService.OpenResult r = f.get();
				assertTrue(r.ok(), r.error());
				aus.add(r);
			}
			return aus;
		} finally {
			pool.shutdownNow();
		}
	}
}
