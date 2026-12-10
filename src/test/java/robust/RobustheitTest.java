package robust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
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
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.GatewayIntent;
import ticket.TicketService;
import transcript.TranscriptArchiver;
import transcript.TranscriptRecorder;

/**
 * Last und Stoerungen gegen echtes Discord (nur Testserver) und eine
 * Wegwerf-Datenbank (eigenes Schema hinter einem Stoer-Proxy).
 *
 * Lauf tbrobust, 10.12.2026. Prueft:
 * <ul>
 * <li>viele Tickets gleichzeitig oeffnen, schliessen, loeschen (Ratenlimits),</li>
 * <li>Datenbank weg, waehrend in Tickets geschrieben wird: das Gateway bleibt
 * verbunden, nichts geht verloren,</li>
 * <li>Datenbank weg zwischen Kanal anlegen und Ticketzeile: keine Waise,</li>
 * <li>Discords Grenze von zwei Umbenennungen je zehn Minuten: Schliessen
 * haengt nicht zehn Minuten.</li>
 * </ul>
 * Laeuft nur mit TICKETBOT_TOKEN, TICKETBOT_TEST_GUILD und Datenbankzugang;
 * sonst uebersprungen. Kanaele, Kategorie und Schema werden wieder entfernt.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RobustheitTest {

	private boolean verfuegbar;
	private WegwerfSchema schema;
	private StoerProxy proxy;
	private JDA jda;
	private Guild guild;
	private Category kategorie;
	private TextChannel logKanal;
	private TextChannel storageKanal;
	private long panelId;
	private final List<MessageReceivedEvent> gesehen = new CopyOnWriteArrayList<>();

	@BeforeAll
	void setUp() throws Exception {
		final String token = System.getenv("TICKETBOT_TOKEN");
		final String guildId = System.getenv("TICKETBOT_TEST_GUILD");
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = token != null && !token.isBlank() && guildId != null && !guildId.isBlank()
				&& dbUrl != null && !dbUrl.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_TOKEN/TEST_GUILD/DB_URL fehlen — uebersprungen");

		final String user = System.getenv("TICKETBOT_DB_USER");
		final String pw = System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", "");
		schema = new WegwerfSchema(dbUrl, user, pw);
		final String[] hp = WegwerfSchema.hostUndPort(dbUrl);
		proxy = new StoerProxy(hp[0], Integer.parseInt(hp[1]));
		Database.init(schema.urlUeber(proxy.port()), user, pw);
		Database.applySchema();

		// Wie im Bot: eigener Ereignis-Faden, Mitschnitt angeschlossen. Der
		// Abgleich beim Start laeuft ueber alle Server, findet im leeren
		// Wegwerf-Schema aber nur die Tickets dieses Tests.
		jda = lostticketbot.Bot.ereignisseEinrichten(JDABuilder.createDefault(token))
				.enableIntents(GatewayIntent.GUILD_MEMBERS, GatewayIntent.MESSAGE_CONTENT)
				.addEventListeners(new TranscriptRecorder(), new ListenerAdapter() {
					@Override
					public void onMessageReceived(MessageReceivedEvent e) {
						if (kategorie != null && e.isFromGuild() && e.getGuildChannel().asStandardGuildChannel()
								.getParentCategoryIdLong() == kategorie.getIdLong()) {
							gesehen.add(e);
						}
					}
				})
				.build().awaitReady();
		guild = jda.getGuildById(guildId);
		assertNotNull(guild, "Der Bot ist nicht auf dem Testserver");
		lostticketbot.Bot.setJdaFuerTests(jda);

		GuildConfigDao.ensure(guild.getId());
		GuildConfigDao.setGlobalLimit(guild.getId(), 0);
		kategorie = guild.createCategory("robust-test").complete();
		logKanal = guild.createTextChannel("robust-log").setParent(kategorie).complete();
		storageKanal = guild.createTextChannel("robust-storage").setParent(kategorie).complete();
		TranscriptArchiver.setzeStorageFuerTests(storageKanal);

		panelId = PanelDao.create(guild.getId(), "robust-" + System.currentTimeMillis());
		PanelDao.set(panelId, "category_opened", kategorie.getId());
		PanelDao.set(panelId, "category_closed", kategorie.getId());
		PanelDao.set(panelId, "name_pattern_open", "robust-{count}");
		PanelDao.set(panelId, "name_pattern_closed", "robust-zu-{count}");
		PanelDao.set(panelId, "counter_padding", 3);
		PanelDao.set(panelId, "max_open_per_user", 0);
		PanelDao.set(panelId, "log_channel_id", logKanal.getId());
	}

	@org.junit.jupiter.api.BeforeEach
	void vorJedemTest() throws InterruptedException {
		if (verfuegbar) {
			proxy.wiederherstellen();
			warteAufDatenbank();
		}
	}

	@AfterAll
	void tearDown() throws Exception {
		if (!verfuegbar) {
			return;
		}
		proxy.wiederherstellen();
		TranscriptArchiver.setzeStorageFuerTests(null);
		// Die Tickets liegen nur im Wegwerf-Schema; der Produktivbot kennt
		// sie nicht und laesst die Kanaele in Ruhe.
		if (kategorie != null) {
			for (final TextChannel k : guild.getTextChannels()) {
				if (k.getParentCategoryIdLong() == kategorie.getIdLong()) {
					k.delete().complete();
				}
			}
			kategorie.delete().complete();
		}
		lostticketbot.Bot.setJdaFuerTests(null);
		jda.shutdownNow();
		jda.awaitShutdown(10, TimeUnit.SECONDS);
		Database.shutdown();
		proxy.close();
		schema.close();
	}

	/** Nach einer gespielten Stoerung: warten, bis der Stoerungsschalter wieder durchlaesst. */
	private static void warteAufDatenbank() throws InterruptedException {
		final long ende = System.currentTimeMillis() + 20_000;
		while (System.currentTimeMillis() < ende) {
			try {
				Database.count("SELECT 1");
				return;
			} catch (final RuntimeException noch) {
				Thread.sleep(250);
			}
		}
		throw new AssertionError("Datenbank kam nach der Störung nicht wieder");
	}

	private Panel panel() {
		return PanelDao.byId(panelId).orElseThrow();
	}

	/** Der Bot selbst und die anderen Bots des Testservers — Menschen bekommen keine Testkanaele. */
	private List<Member> eroeffner() throws Exception {
		final List<Member> alle = guild.loadMembers().get();
		final List<Member> bots = new ArrayList<>();
		bots.add(guild.getSelfMember());
		for (final Member m : alle) {
			if (m.getUser().isBot() && !m.equals(guild.getSelfMember())) {
				bots.add(m);
			}
		}
		return bots;
	}

	/** Wie viele "waehrend DB weg"-Nachrichten dieses Kanals hat der Beobachter gesehen? */
	private int waehrendWeg(TextChannel kanal) {
		int n = 0;
		for (final MessageReceivedEvent e : gesehen) {
			if (e.getChannel().getId().equals(kanal.getId())
					&& e.getMessage().getContentRaw().startsWith("waehrend DB weg")) {
				n++;
			}
		}
		return n;
	}

	private static <T> List<T> parallel(List<Callable<T>> aufgaben) throws Exception {
		final ExecutorService pool = Executors.newFixedThreadPool(aufgaben.size());
		try {
			final List<Future<T>> f = pool.invokeAll(aufgaben, 5, TimeUnit.MINUTES);
			final List<T> aus = new ArrayList<>();
			for (final Future<T> x : f) {
				aus.add(x.get());
			}
			return aus;
		} finally {
			pool.shutdownNow();
		}
	}

	// -----------------------------------------------------------------------

	@Test
	@Order(1)
	@DisplayName("Last: 12 Tickets gleichzeitig oeffnen, schliessen, loeschen — alle kommen durch")
	void vieleGleichzeitig() throws Exception {
		final List<Member> leute = eroeffner();
		assertTrue(leute.size() >= 2, "zu wenige Bots auf dem Testserver");
		final Panel panel = panel();

		long t0 = System.currentTimeMillis();
		final List<Callable<TicketService.OpenResult>> oeffnen = new ArrayList<>();
		for (int i = 0; i < 12; i++) {
			final Member m = leute.get(i % leute.size());
			oeffnen.add(() -> TicketService.open(guild, panel, m));
		}
		final List<TicketService.OpenResult> geoeffnet = parallel(oeffnen);
		final long dauerOeffnen = System.currentTimeMillis() - t0;
		final Set<Integer> nummern = new HashSet<>();
		for (final TicketService.OpenResult r : geoeffnet) {
			assertTrue(r.ok(), "Öffnen gescheitert: " + r.error());
			assertTrue(nummern.add(r.ticket().number()), "Nummer doppelt: " + r.ticket().number());
			assertNotNull(guild.getTextChannelById(r.channel().getId()));
		}
		assertEquals(12, TicketDao.allOpen(guild.getId()).size());

		// Jedes bekommt eine Nachricht, damit Schliessen und Loeschen etwas zu
		// archivieren haben.
		for (final TicketService.OpenResult r : geoeffnet) {
			r.channel().sendMessage("Last " + r.ticket().number()).complete();
		}
		final long bis = System.currentTimeMillis() + 30_000;
		while (System.currentTimeMillis() < bis && Database.count(
				"SELECT COUNT(*) FROM ticket_messages m JOIN tickets t ON t.id = m.ticket_id WHERE t.panel_id = ?",
				panelId) < 12) {
			Thread.sleep(200);
		}

		t0 = System.currentTimeMillis();
		final List<Callable<Boolean>> schliessen = new ArrayList<>();
		for (final TicketService.OpenResult r : geoeffnet) {
			schliessen.add(() -> {
				final boolean zu = TicketService.close(guild, r.ticket(), panel, null, "Lasttest");
				TranscriptArchiver.archive(guild, TicketDao.byId(r.ticket().id()).orElseThrow(), panel, null);
				return zu;
			});
		}
		assertTrue(parallel(schliessen).stream().allMatch(b -> b));
		final long dauerSchliessen = System.currentTimeMillis() - t0;
		for (final TicketService.OpenResult r : geoeffnet) {
			final Ticket t = TicketDao.byId(r.ticket().id()).orElseThrow();
			assertFalse(t.isOpen());
			assertTrue(TranscriptArchiver.istArchiviert(t.id()), "kein Archiv für " + t.channelName());
			assertTrue(guild.getTextChannelById(t.channelId()).getName().startsWith("robust-zu-"));
		}

		t0 = System.currentTimeMillis();
		final List<Callable<Boolean>> loeschen = new ArrayList<>();
		for (final TicketService.OpenResult r : geoeffnet) {
			loeschen.add(() -> TicketService.delete(guild, TicketDao.byId(r.ticket().id()).orElseThrow(), panel,
					guild.getSelfMember().getId()));
		}
		assertTrue(parallel(loeschen).stream().allMatch(b -> b));
		final long dauerLoeschen = System.currentTimeMillis() - t0;
		for (final TicketService.OpenResult r : geoeffnet) {
			assertEquals(Ticket.Status.DELETED, TicketDao.byId(r.ticket().id()).orElseThrow().status());
			assertNull(guild.getTextChannelById(r.channel().getId()));
			assertEquals(1, Database.count("SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ? AND content LIKE 'Last %'",
					r.ticket().id()), "Nachricht fehlt im Verlauf von " + r.ticket().number());
		}
		System.out.println("[robust] 12 Tickets: öffnen " + dauerOeffnen + " ms, schließen+archivieren "
				+ dauerSchliessen + " ms, löschen " + dauerLoeschen + " ms");
		assertTrue(dauerOeffnen + dauerSchliessen + dauerLoeschen < 180_000, "zu langsam");
	}

	@Test
	@Order(2)
	@DisplayName("Datenbank weg, waehrend geschrieben wird: Gateway bleibt verbunden, Verlauf wird nachgeholt")
	void datenbankWegBeimMitschreiben() throws Exception {
		final TicketService.OpenResult r = TicketService.open(guild, panel(), guild.getSelfMember());
		assertTrue(r.ok(), r.error());
		final TextChannel kanal = r.channel();

		proxy.trennen();
		try {
			// Der erste Versuch bemerkt die Stoerung (bis 10 s), danach
			// scheitert alles sofort statt je 10 s zu warten.
			// Die erste Abfrage kann noch an einer gekappten Verbindung aus dem
			// Pool scheitern (SQLSTATE 08006); erst der naechste Verbindungs-
			// aufbau bemerkt die Stoerung.
			for (int i = 0; i < 5 && !Database.gestoert(); i++) {
				try {
					Database.count("SELECT 1");
				} catch (final RuntimeException erwartet) {
					// so soll es sein
				}
			}
			assertTrue(Database.gestoert());
			final long a = System.currentTimeMillis();
			try {
				Database.count("SELECT 1");
			} catch (final RuntimeException erwartet) {
				// so soll es sein
			}
			assertTrue(System.currentTimeMillis() - a < 500, "Abfrage bei gestörter DB wartete trotzdem");

			final long gesendet = System.currentTimeMillis();
			for (int i = 0; i < 12; i++) {
				kanal.sendMessage("waehrend DB weg " + i).complete();
			}
			// Ohne eigenen Faden fuer Ereignisse und Mitschnitt kam die letzte
			// erst nach zwei Minuten an, und das Gateway brach ab.
			final long ende = System.currentTimeMillis() + 15_000;
			while (waehrendWeg(kanal) < 12 && System.currentTimeMillis() < ende) {
				Thread.sleep(100);
			}
			assertEquals(12, waehrendWeg(kanal), "Ereignisse stauen sich hinter der Datenbank");
			assertTrue(System.currentTimeMillis() - gesendet < 15_000);
			assertEquals(JDA.Status.CONNECTED, jda.getStatus());
		} finally {
			proxy.wiederherstellen();
		}

		// Eine weitere Nachricht nach der Stoerung: der Mitschnitt merkt die
		// Wiederkehr und holt die Luecke aus dem Kanal nach.
		Thread.sleep(3_500);   // Database.STOERUNG_PAUSE_MS + Reserve
		kanal.sendMessage("nach der Stoerung").complete();
		final long ende = System.currentTimeMillis() + 60_000;
		int imVerlauf = 0;
		while (System.currentTimeMillis() < ende) {
			try {
				imVerlauf = Database.count("SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ?", r.ticket().id());
			} catch (final RuntimeException noch) {
				imVerlauf = 0;
			}
			if (imVerlauf >= 13) {
				break;
			}
			Thread.sleep(500);
		}
		assertEquals(13, imVerlauf, "Nachrichten aus der Störung fehlen im Verlauf");
		assertFalse(Database.gestoert());
	}

	@Test
	@Order(3)
	@DisplayName("Datenbank kurz weg nach dem Kanal anlegen: Ticket kommt trotzdem zustande")
	void datenbankKurzWegBeimOeffnen() throws Exception {
		// Wie bei einem Postgres-Neustart, den andere Threads schon bemerkt
		// haben: der Stoerungsschalter steht, die Datenbank kommt eine Sekunde
		// spaeter wieder. Ohne Wiederholung scheiterte das Anlegen sofort.
		ticket.TicketServiceTestZugang.nachKanalAnlegen(() -> {
			proxy.trennen();
			for (int i = 0; i < 5 && !Database.gestoert(); i++) {
				try {
					Database.count("SELECT 1");
				} catch (final RuntimeException erwartet) {
					// so soll es sein
				}
			}
			assertTrue(Database.gestoert());
			new Thread(() -> {
				try {
					Thread.sleep(1_000);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				proxy.wiederherstellen();
			}).start();
		});
		try {
			final TicketService.OpenResult r = TicketService.open(guild, panel(), guild.getSelfMember());
			assertTrue(r.ok(), r.error());
			assertNotNull(guild.getTextChannelById(r.channel().getId()));
			assertEquals(r.channel().getId(), TicketDao.byId(r.ticket().id()).orElseThrow().channelId());
		} finally {
			ticket.TicketServiceTestZugang.nachKanalAnlegen(null);
			proxy.wiederherstellen();
			warteAufDatenbank();
		}
	}

	@Test
	@Order(4)
	@DisplayName("Datenbank laenger weg nach dem Kanal anlegen: keine Waise, verstaendliche Antwort")
	void datenbankLangWegBeimOeffnen() throws Exception {
		final Set<String> vorher = new HashSet<>();
		guild.getTextChannels().forEach(k -> vorher.add(k.getId()));
		ticket.TicketServiceTestZugang.nachKanalAnlegen(proxy::trennen);
		final long[] alt = ticket.TicketServiceTestZugang.dbPausen(new long[] { 200, 200 });
		try {
			final TicketService.OpenResult r = TicketService.open(guild, panel(), guild.getSelfMember());
			assertFalse(r.ok());
			assertTrue(r.error().contains("Datenbank"), r.error());
		} finally {
			ticket.TicketServiceTestZugang.nachKanalAnlegen(null);
			ticket.TicketServiceTestZugang.dbPausen(alt);
			proxy.wiederherstellen();
			warteAufDatenbank();
		}
		Thread.sleep(1500);
		final List<String> neu = new ArrayList<>();
		for (final TextChannel k : guild.getTextChannels()) {
			if (!vorher.contains(k.getId()) && k.getParentCategoryIdLong() == kategorie.getIdLong()) {
				neu.add(k.getName());
			}
		}
		assertTrue(neu.isEmpty(), "verwaiste Kanäle: " + neu);
	}

	@Test
	@Order(5)
	@DisplayName("Drittes Umbenennen in 10 min: Schliessen haengt nicht, Ticket ist zu, Name folgt spaeter")
	void umbenennenGedrosselt() throws Exception {
		final Panel panel = panel();
		final Member owner = eroeffner().get(1);
		final TicketService.OpenResult r = TicketService.open(guild, panel, owner);
		assertTrue(r.ok(), r.error());
		final long id = r.ticket().id();

		assertTrue(TicketService.close(guild, TicketDao.byId(id).orElseThrow(), panel, null, "1"));   // Name 1
		TicketService.reopen(guild, TicketDao.byId(id).orElseThrow(), panel);                         // Name 2
		final long t0 = System.currentTimeMillis();
		final Thread haupt = Thread.currentThread();
		final Thread wache = new Thread(() -> {
			try {
				Thread.sleep(40_000);
			} catch (final InterruptedException e) {
				return;
			}
			// Haengt es doch: wo? (Diagnose fuer den naechsten, der hier sucht.)
			final StringBuilder sb = new StringBuilder("[robust] Schließen hängt seit 40 s:\n");
			for (final StackTraceElement el : haupt.getStackTrace()) {
				sb.append("    at ").append(el).append('\n');
			}
			System.out.println(sb);
		});
		wache.setDaemon(true);
		wache.start();
		assertTrue(TicketService.close(guild, TicketDao.byId(id).orElseThrow(), panel, null, "2"));   // Name 3: 429
		wache.interrupt();
		final long dauer = System.currentTimeMillis() - t0;
		System.out.println("[robust] drittes Schließen in 10 min: " + dauer + " ms");
		assertTrue(dauer < 5_000, "Schließen wartete " + dauer + " ms auf Discord");

		final Ticket zu = TicketDao.byId(id).orElseThrow();
		assertFalse(zu.isOpen());
		assertEquals("robust-zu-" + String.format("%03d", zu.number()), zu.channelName());
		// Die Schreibsperre fuer den Eroeffner ist gesetzt (sie geht vor dem Namen).
		final TextChannel kanal = guild.getTextChannelById(zu.channelId());
		final long bis = System.currentTimeMillis() + 10_000;
		PermissionOverride po = kanal.getPermissionOverride(owner);
		while ((po == null || !po.getDenied().contains(Permission.MESSAGE_SEND)) && System.currentTimeMillis() < bis) {
			Thread.sleep(200);
			po = kanal.getPermissionOverride(owner);
		}
		assertNotNull(po);
		assertTrue(po.getDenied().contains(Permission.MESSAGE_SEND), "Eröffner kann noch schreiben");
		// Der Name kommt erst, wenn Discord wieder umbenennen laesst — vorher
		// versucht der Bot es gar nicht erst.
		assertTrue(kanal.getName().startsWith("robust-0"), kanal.getName());
		long a = System.currentTimeMillis();
		assertFalse(ticket.TicketServiceTestZugang.nachziehen(guild, id));
		assertTrue(System.currentTimeMillis() - a < 2_000, "Nachziehen fragte Discord trotz Grenze");

		// Und wenn die eigene Buchfuehrung es nicht wusste (etwa: jemand hat
		// in Discord von Hand umbenannt): Discord antwortet 429 mit 10 min —
		// das Nachziehen gibt nach der Frist auf, statt zu haengen.
		ticket.TicketServiceTestZugang.umbenennungenVergessen(kanal.getId());
		a = System.currentTimeMillis();
		assertFalse(ticket.TicketServiceTestZugang.nachziehen(guild, id));
		final long gewartet = System.currentTimeMillis() - a;
		System.out.println("[robust] Nachziehen gegen Discords 429: " + gewartet + " ms");
		assertTrue(gewartet < 20_000, "Nachziehen wartete " + gewartet + " ms");
	}

	@Test
	@Order(6)
	@DisplayName("Haengt ein Listener, laeuft der Herzschlag des Gateways weiter")
	void herzschlagTrotzHaengendemListener() throws Exception {
		final java.util.concurrent.CountDownLatch los = new java.util.concurrent.CountDownLatch(1);
		final ListenerAdapter haenger = new ListenerAdapter() {
			@Override
			public void onMessageReceived(MessageReceivedEvent e) {
				if (e.getMessage().getContentRaw().equals("robust: jetzt haengen")) {
					los.countDown();
					try {
						// Laenger als ein Herzschlag-Abstand (Discord: ~41 s).
						Thread.sleep(50_000);
					} catch (final InterruptedException ie) {
						Thread.currentThread().interrupt();
					}
				}
			}
		};
		jda.addEventListener(haenger);
		try {
			logKanal.sendMessage("robust: jetzt haengen").complete();
			assertTrue(los.await(15, TimeUnit.SECONDS));
			Thread.sleep(52_000);
			// Im Lesethread haette die Bestaetigung des Herzschlags hinter dem
			// Listener gewartet: Ping von zig Sekunden, nach dem zweiten
			// verpassten Herzschlag ein Neuaufbau der Sitzung.
			System.out.println("[robust] Ping nach 50 s hängendem Listener: " + jda.getGatewayPing() + " ms");
			assertTrue(jda.getGatewayPing() < 5_000, "Herzschlag stand: Ping " + jda.getGatewayPing() + " ms");
			assertEquals(JDA.Status.CONNECTED, jda.getStatus());
		} finally {
			jda.removeEventListener(haenger);
		}
	}

	@Test
	@Order(7)
	@DisplayName("Gateway bricht ab (fortgesetzt und neu aufgebaut): keine Nachricht geht verloren, kein zweites READY")
	void gatewayAbbruch() throws Exception {
		final TicketService.OpenResult r = TicketService.open(guild, panel(), guild.getSelfMember());
		assertTrue(r.ok(), r.error());
		final List<String> sitzung = new CopyOnWriteArrayList<>();
		final ListenerAdapter zaehler = new ListenerAdapter() {
			@Override
			public void onReady(net.dv8tion.jda.api.events.session.ReadyEvent e) {
				sitzung.add("ready");
			}

			@Override
			public void onSessionResume(net.dv8tion.jda.api.events.session.SessionResumeEvent e) {
				sitzung.add("fortgesetzt");
			}

			@Override
			public void onSessionRecreate(net.dv8tion.jda.api.events.session.SessionRecreateEvent e) {
				sitzung.add("neu aufgebaut");
			}
		};
		jda.addEventListener(zaehler);
		try {
			int erwartet = 0;
			// 4000: JDA setzt die Sitzung fort (Discord spielt die Luecke nach);
			// 1000: Sitzung ungueltig, neu aufgebaut — die Luecke muss der
			// Abgleich aus dem Kanal holen.
			for (final int code : new int[] { 4000, 1000 }) {
				((net.dv8tion.jda.internal.JDAImpl) jda).getClient().close(code, "robust-test");
				final long abbruch = System.currentTimeMillis();
				while (jda.getStatus() == JDA.Status.CONNECTED && System.currentTimeMillis() - abbruch < 5_000) {
					Thread.sleep(20);
				}
				r.channel().sendMessage("waehrend Abbruch " + code).complete();
				erwartet++;
				final long ende = System.currentTimeMillis() + 90_000;
				while (System.currentTimeMillis() < ende && (jda.getStatus() != JDA.Status.CONNECTED || Database.count(
						"SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ? AND content LIKE 'waehrend Abbruch%'",
						r.ticket().id()) < erwartet)) {
					Thread.sleep(250);
				}
				System.out.println("[robust] Gateway-Abbruch " + code + ": wieder verbunden und erfasst nach "
						+ (System.currentTimeMillis() - abbruch) + " ms, Sitzung: " + sitzung);
				assertEquals(JDA.Status.CONNECTED, jda.getStatus());
				assertEquals(erwartet, Database.count(
						"SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ? AND content LIKE 'waehrend Abbruch%'",
						r.ticket().id()), "Nachricht aus dem Abbruch fehlt im Verlauf (" + code + ")");
			}
			assertFalse(sitzung.contains("ready"), "READY kam erneut — Bot.onReady würde Befehle neu registrieren");
		} finally {
			jda.removeEventListener(zaehler);
		}
	}
}
