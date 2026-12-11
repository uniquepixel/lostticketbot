package ticket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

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
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;

/**
 * Ende-zu-Ende gegen echtes Discord.
 *
 * Ein Bot kann seine eigenen Knoepfe nicht druecken — deshalb wird hier nicht
 * die Interaktion nachgestellt, sondern {@link TicketService} direkt
 * aufgerufen, mit dem Bot selbst als Eroeffner. Damit laeuft alles, was hinter
 * dem Knopf haengt: Kanal anlegen, Kategorie waehlen, Berechtigungen setzen,
 * Datenbank schreiben, umbenennen, schliessen.
 *
 * Laeuft nur mit TICKETBOT_TOKEN, TICKETBOT_TEST_GUILD und Datenbankzugang;
 * sonst uebersprungen. Alle angelegten Kanaele werden wieder entfernt.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DiscordEndToEndTest {

	private JDA jda;
	private Guild guild;
	private Category kategorie;
	private TextChannel logKanal;
	private TextChannel storageKanal;
	private long panelId;
	private String kanalId;
	private boolean verfuegbar;

	@BeforeAll
	void setUp() throws Exception {
		final String token = System.getenv("TICKETBOT_TOKEN");
		final String guildId = System.getenv("TICKETBOT_TEST_GUILD");
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = token != null && !token.isBlank()
				&& guildId != null && !guildId.isBlank()
				&& dbUrl != null && !dbUrl.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_TOKEN/TEST_GUILD/DB_URL fehlen — Ende-zu-Ende uebersprungen");

		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();

		jda = JDABuilder.createDefault(token)
				.enableIntents(GatewayIntent.GUILD_MEMBERS)
				.build()
				.awaitReady();
		guild = jda.getGuildById(guildId);
		assertNotNull(guild, "Der Bot ist nicht auf dem Testserver");

		// Globales Limit ausschalten, damit dieser Test nicht an einem
		// Ueberbleibsel aus frueheren Laeufen scheitert.
		GuildConfigDao.setGlobalLimit(guild.getId(), 0);

		kategorie = guild.createCategory("e2e-test").complete();
		logKanal = guild.createTextChannel("e2e-log").setParent(kategorie).complete();
		storageKanal = guild.createTextChannel("e2e-storage").setParent(kategorie).complete();
		transcript.TranscriptArchiver.setzeStorageFuerTests(storageKanal);

		panelId = PanelDao.create(guild.getId(), "e2e-" + System.currentTimeMillis());
		PanelDao.set(panelId, "category_opened", kategorie.getId());
		PanelDao.set(panelId, "name_pattern_open", "e2e-{count}");
		PanelDao.set(panelId, "name_pattern_closed", "e2e-closed-{count}");
		PanelDao.set(panelId, "counter", 40);
		PanelDao.set(panelId, "counter_padding", 4);
		PanelDao.set(panelId, "max_open_per_user", 1);
		PanelDao.set(panelId, "log_channel_id", logKanal.getId());
	}

	@AfterAll
	void tearDown() {
		if (!verfuegbar) {
			return;
		}
		// Erst die Zeile, dann der Kanal — sonst archiviert der laufende Bot
		// das Test-Ticket als "von Hand geloescht" (TestAufraeumen).
		TestAufraeumen.ticketKanal(guild, kanalId);
		transcript.TranscriptArchiver.setzeStorageFuerTests(null);
		if (logKanal != null) {
			logKanal.delete().complete();
		}
		if (storageKanal != null) {
			storageKanal.delete().complete();
		}
		if (kategorie != null) {
			kategorie.delete().complete();
		}
		// Die Zeile des Loesch-Tests (Status 'deleted', Kanal laengst weg) blieb
		// bisher stehen und verlor mit dem Panel ihre panel_id — je Lauf eine
		// Leiche mehr auf dem Testserver. Kein Kanal mehr dazu, also gefahrlos.
		Database.update("DELETE FROM tickets WHERE panel_id = ?", panelId);
		Database.update("DELETE FROM panel_roles WHERE panel_id = ?", panelId);
		Database.update("DELETE FROM panels WHERE id = ?", panelId);
		Database.shutdown();
		jda.shutdownNow();
	}

	// -----------------------------------------------------------------------

	@Test
	@Order(1)
	@DisplayName("Ticket oeffnen legt Kanal, Kategorie, Rechte und Datenbankzeile korrekt an")
	void oeffnen() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Member bot = guild.getSelfMember();

		final TicketService.OpenResult result = TicketService.open(guild, panel, bot);
		assertTrue(result.ok(), () -> "Oeffnen fehlgeschlagen: " + result.error());
		kanalId = result.channel().getId();

		final TextChannel kanal = result.channel();
		assertEquals("e2e-0041", kanal.getName(), "Zaehler stand auf 40, Auffuellung auf 4 Stellen");
		assertNotNull(kanal.getParentCategory());
		assertEquals(kategorie.getId(), kanal.getParentCategory().getId());

		// Der entscheidende Punkt: niemand ausser den Beteiligten darf hinein.
		final PermissionOverride everyone = kanal.getPermissionOverride(guild.getPublicRole());
		assertNotNull(everyone, "Fuer @everyone muss eine Ueberschreibung gesetzt sein");
		assertTrue(everyone.getDenied().contains(Permission.VIEW_CHANNEL),
				"@everyone darf das Ticket nicht sehen");

		final PermissionOverride eroeffner = kanal.getPermissionOverride(bot);
		assertNotNull(eroeffner);
		assertTrue(eroeffner.getAllowed().containsAll(
				EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY)),
				"Der Eroeffner muss lesen und schreiben duerfen");

		final Ticket ticket = TicketDao.byChannel(kanal.getId()).orElseThrow();
		assertEquals(41, ticket.number());
		assertEquals(bot.getId(), ticket.ownerId());
		assertTrue(ticket.isOpen());
		assertEquals("e2e-0041", ticket.channelName());
	}

	@Test
	@Order(2)
	@DisplayName("Das Panel-Limit greift beim zweiten Versuch")
	void limitGreift() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final TicketService.OpenResult zweiter = TicketService.open(guild, panel, guild.getSelfMember());

		assertFalse(zweiter.ok(), "Ein zweites Ticket darf nicht entstehen");
		assertNotNull(zweiter.error());
		// Der Zaehler darf dabei nicht weiterlaufen: abgewiesen heisst, es wurde
		// gar nichts angelegt.
		assertEquals(41, PanelDao.byId(panelId).orElseThrow().counter(),
				"Ein abgewiesener Versuch darf keine Nummer verbrauchen");
	}

	@Test
	@Order(3)
	@DisplayName("Schliessen benennt um und entzieht das Schreibrecht, laesst aber Lesezugriff")
	void schliessen() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Ticket ticket = TicketDao.byChannel(kanalId).orElseThrow();

		TicketService.close(guild, ticket, panel, guild.getSelfMember().getId(), "Test");

		// close() wartet per complete() auf Discords REST-Antwort, der JDA-Cache
		// zieht aber erst mit dem Gateway-Ereignis nach. Ohne dieses Warten las
		// der Test gelegentlich den alten Stand (11.09. und 17.11.2026 rot).
		for (int versuch = 0; versuch < 40; versuch++) {
			final TextChannel k = guild.getTextChannelById(kanalId);
			final PermissionOverride o = k == null ? null : k.getPermissionOverride(guild.getSelfMember());
			if (k != null && "e2e-closed-0041".equals(k.getName()) && o != null
					&& o.getDenied().contains(Permission.MESSAGE_SEND)) {
				break;
			}
			try {
				Thread.sleep(250);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}

		final TextChannel kanal = guild.getTextChannelById(kanalId);
		assertNotNull(kanal);
		assertEquals("e2e-closed-0041", kanal.getName());

		final PermissionOverride eroeffner = kanal.getPermissionOverride(guild.getSelfMember());
		assertNotNull(eroeffner);
		assertTrue(eroeffner.getAllowed().contains(Permission.VIEW_CHANNEL),
				"Der Eroeffner soll nachlesen koennen, was besprochen wurde");
		assertTrue(eroeffner.getDenied().contains(Permission.MESSAGE_SEND),
				"Aber nicht mehr schreiben");

		final Ticket zu = TicketDao.byChannel(kanalId).orElseThrow();
		assertFalse(zu.isOpen());
		assertEquals("e2e-closed-0041", zu.channelName());

		// Die Schliessnachricht bleibt im Kanal stehen und traegt die Knoepfe.
		TicketInteractions.postCloseNotice(kanal, zu, guild.getSelfMember().getId());

		net.dv8tion.jda.api.entities.Message notiz = null;
		for (int versuch = 0; versuch < 20 && notiz == null; versuch++) {
			notiz = kanal.getHistory().retrievePast(5).complete().stream()
					.filter(m -> m.getEmbeds().stream()
							.anyMatch(e -> "Ticket geschlossen".equals(e.getTitle())))
					.findFirst().orElse(null);
			if (notiz == null) {
				try {
					Thread.sleep(500);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		}
		assertNotNull(notiz, "Im geschlossenen Ticket steht keine Schliessnachricht");

		// Entscheidend: eine gewoehnliche Kanalnachricht, keine fluechtige
		// Antwort — sie muss fuer alle im Ticket sichtbar bleiben.
		assertFalse(notiz.isEphemeral(), "Die Schliessnachricht darf nicht nur der Klickende sehen");

		final List<String> knoepfe = notiz.getButtons().stream()
				.map(net.dv8tion.jda.api.interactions.components.buttons.Button::getId)
				.toList();
		assertEquals(3, knoepfe.size(), "Erwartet: Transcript, Wieder öffnen, Löschen");
		assertTrue(knoepfe.contains(TicketInteractions.TRANSCRIPT_PREFIX + zu.id()));
		assertTrue(knoepfe.contains(TicketInteractions.REOPEN_PREFIX + zu.id()));
		assertTrue(knoepfe.contains(TicketInteractions.DELETE_PREFIX + zu.id()),
				"Der Löschknopf fehlt — genau der soll den Befehl ersetzen");
	}

	@Test
	@Order(4)
	@DisplayName("Der Log-Eintrag traegt den lesbaren Verlauf als Datei — wie bei Ticket Tool")
	void logEintragMitDatei() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Ticket ticket = TicketDao.byId(TicketDao.byChannel(kanalId).orElseThrow().id()).orElseThrow();

		transcript.TranscriptArchiver.archive(guild, ticket, panel, guild.getSelfMember().getId());

		// postLog schickt asynchron; auf die Nachricht warten statt zu raten.
		net.dv8tion.jda.api.entities.Message eintrag = null;
		for (int versuch = 0; versuch < 20 && eintrag == null; versuch++) {
			final var neueste = logKanal.getHistory().retrievePast(5).complete();
			eintrag = neueste.stream()
					.filter(m -> !m.getEmbeds().isEmpty())
					.findFirst().orElse(null);
			if (eintrag == null) {
				try {
					Thread.sleep(500);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		}

		assertNotNull(eintrag, "Im Log-Kanal steht kein Eintrag");
		assertEquals(1, eintrag.getAttachments().size(), "Die Transcript-Datei fehlt am Log-Eintrag");
		final var datei = eintrag.getAttachments().get(0);
		assertTrue(datei.getFileName().endsWith(".html"),
				"Erwartet wird eine HTML-Datei, nicht " + datei.getFileName());
		assertTrue(datei.getFileName().contains(ticket.channelName()),
				"Der Dateiname soll das Ticket benennen: " + datei.getFileName());
		assertTrue(datei.getSize() > 500, "Verdaechtig kleine Datei: " + datei.getSize() + " Bytes");
	}

	@Test
	@Order(5)
	@DisplayName("Loeschen entfernt den Kanal, das Ticket bleibt als Datensatz erhalten")
	void loeschen() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Ticket ticket = TicketDao.byChannel(kanalId).orElseThrow();

		TicketService.delete(guild, ticket, panel, guild.getSelfMember().getId());

		assertTrue(kanalIstWeg(kanalId), "Der Kanal steht noch auf dem Server");

		// Review 09.12.2026: der Verlauf liegt im Storage-Kanal, und zwar als Archiv-Post dieses Tickets.
		final String archivPost = Database.queryOne(
				"SELECT storage_message_id FROM transcript_archives WHERE ticket_id = ?",
				rs -> rs.getString(1), ticket.id()).orElseThrow(
						() -> new AssertionError("Kein Archiv-Zeiger — der Kanal fiel ohne Archiv"));
		final var post = storageKanal.retrieveMessageById(archivPost).complete();
		assertTrue(post.getContentRaw().contains("Ticket-ID " + ticket.id()), post.getContentRaw());
		assertEquals(1, post.getAttachments().size(), "Der Volltext (JSON) fehlt am Archiv-Post");

		// Der Kanal ist weg — der Nachweis, dass es ihn gab, muss bleiben.
		final var loeschEintrag = logEintragMitTitel("Ticket gelöscht");
		assertNotNull(loeschEintrag, "Im Log-Kanal fehlt der Lösch-Eintrag");
		assertEquals(1, loeschEintrag.getAttachments().size(),
				"Auch beim Löschen muss der Verlauf als Datei mitgehen");
		assertTrue(loeschEintrag.getAttachments().get(0).getFileName().endsWith(".html"));

		// Entscheidend: die Zeile bleibt. Ein geloeschtes Ticket ist nicht
		// vergessen — Nummer, Eroeffner und Verlauf sind weiter abrufbar,
		// gerade weil der Kanal weg ist.
		final Ticket nachher = TicketDao.byId(ticket.id()).orElseThrow(
				() -> new AssertionError("Der Datensatz wurde mitgeloescht"));
		assertEquals(Ticket.Status.DELETED, nachher.status());
		assertEquals(ticket.number(), nachher.number());
		assertEquals(ticket.ownerId(), nachher.ownerId());

		kanalId = null;   // tearDown muss ihn nicht mehr aufraeumen
	}

	/** Wartet auf einen Log-Eintrag mit diesem Titel. postLog schickt asynchron. */
	private net.dv8tion.jda.api.entities.Message logEintragMitTitel(String titel) {
		for (int versuch = 0; versuch < 20; versuch++) {
			final var treffer = logKanal.getHistory().retrievePast(10).complete().stream()
					.filter(m -> m.getEmbeds().stream()
							.anyMatch(e -> titel.equals(e.getTitle())))
					.findFirst();
			if (treffer.isPresent()) {
				return treffer.get();
			}
			try {
				Thread.sleep(500);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
				return null;
			}
		}
		return null;
	}

	/** Wartet bis zu 5 s, bis der Cache den erwarteten Kanalnamen zeigt; gibt den letzten gelesenen zurueck. */
	private String kanalNameNachCache(String id, String erwartet) {
		String name = null;
		for (int versuch = 0; versuch < 20; versuch++) {
			final TextChannel k = guild.getTextChannelById(id);
			name = k == null ? null : k.getName();
			if (erwartet.equals(name)) {
				return name;
			}
			try {
				Thread.sleep(250);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
				return name;
			}
		}
		return name;
	}

	/** Discord bestaetigt das Loeschen, der Cache zieht ueber das Gateway nach. */
	private boolean kanalIstWeg(String id) {
		for (int versuch = 0; versuch < 20; versuch++) {
			if (guild.getTextChannelById(id) == null) {
				return true;
			}
			try {
				Thread.sleep(250);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return false;
	}

	@Test
	@Order(7)
	@DisplayName("Ein Ticket laesst sich schliessen, auch wenn der Eroeffner weg ist")
	void eroeffnerWeg() {
		// Der Fall aus dem Betrieb (10.09.2026): "10007 Unknown Member" liess
		// das Schliessen scheitern — und zwar genau dann, wenn ein Bewerber den
		// Server verlassen hatte. Also ausgerechnet in dem Fall, fuer den es
		// das automatische Schliessen gibt.
		final Panel panel = PanelDao.byId(panelId).orElseThrow();

		final TextChannel kanal = guild.createTextChannel("e2e-weg")
				.setParent(kategorie).complete();
		// Eine ID, hinter der garantiert niemand auf diesem Server steht.
		final long id = TicketDao.create(guild.getId(), panelId, 999, kanal.getId(),
				kanal.getName(), "1");
		final Ticket verwaist = TicketDao.byId(id).orElseThrow();

		try {
			TicketService.close(guild, verwaist, panel, null, "Eröffner hat den Server verlassen");

			final Ticket zu = TicketDao.byId(id).orElseThrow();
			assertFalse(zu.isOpen(), "Das Ticket muss trotzdem geschlossen sein");
			assertEquals("e2e-closed-0999", zu.channelName());
			// Discord bestaetigt die Umbenennung, der Cache zieht ueber das
			// Gateway nach (Ausliefern 11.12.2026: einmal noch "e2e-weg" gelesen).
			assertEquals("e2e-closed-0999", kanalNameNachCache(kanal.getId(), "e2e-closed-0999"),
					"Auch der Kanal muss umbenannt worden sein");
		} finally {
			Database.update("DELETE FROM tickets WHERE id = ?", id);
			TestAufraeumen.ticketKanal(guild, kanal.getId());
		}
	}

	@Test
	@Order(6)
	@DisplayName("Nach dem Schliessen ist wieder ein Ticket moeglich")
	void nachSchliessenWiederMoeglich() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final TicketService.OpenResult result = TicketService.open(guild, panel, guild.getSelfMember());
		assertTrue(result.ok(), () -> "Das Limit haengt: " + result.error());

		// Aufraeumen: dieser Kanal gehoert nicht zum Rest des Tests.
		TestAufraeumen.ticketKanal(result.channel());
	}

	@Test
	@Order(8)
	@DisplayName("Doppelklick: zwei gleichzeitige Oeffnungen ergeben ein Ticket, zwei Schliessungen ein Schliessen")
	void doppelklick() throws Exception {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Member ich = guild.getSelfMember();
		assertEquals(0, TicketDao.countOpenByOwnerAndPanel(panelId, ich.getId()),
				"Vorbedingung: kein offenes Ticket dieses Panels");

		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
		final java.util.List<TextChannel> angelegt = new java.util.ArrayList<>();
		try {
			final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
			final java.util.concurrent.Callable<TicketService.OpenResult> klick = () -> {
				start.await();
				return TicketService.open(guild, panel, ich);
			};
			final var a = pool.submit(klick);
			final var b = pool.submit(klick);
			start.countDown();
			final TicketService.OpenResult ra = a.get(60, java.util.concurrent.TimeUnit.SECONDS);
			final TicketService.OpenResult rb = b.get(60, java.util.concurrent.TimeUnit.SECONDS);
			for (final TicketService.OpenResult r : List.of(ra, rb)) {
				if (r.ok()) {
					angelegt.add(r.channel());
				}
			}
			assertEquals(1, angelegt.size(), "Genau ein Klick darf ein Ticket anlegen");
			assertEquals(1, TicketDao.countOpenByOwnerAndPanel(panelId, ich.getId()));

			final Ticket ticket = TicketDao.byChannel(angelegt.get(0).getId()).orElseThrow();
			final java.util.concurrent.CountDownLatch start2 = new java.util.concurrent.CountDownLatch(1);
			final java.util.concurrent.Callable<Boolean> zu = () -> {
				start2.await();
				// Beide mit dem Stand von vor dem Klick, wie in handleCloseConfirmed.
				return TicketService.close(guild, ticket, panel, ich.getId(), "Doppelklick-Test");
			};
			final var c = pool.submit(zu);
			final var d = pool.submit(zu);
			start2.countDown();
			final boolean rc = c.get(60, java.util.concurrent.TimeUnit.SECONDS);
			final boolean rd = d.get(60, java.util.concurrent.TimeUnit.SECONDS);
			assertTrue(rc ^ rd, "Genau ein Klick darf schliessen (war " + rc + "/" + rd + ")");
			assertFalse(TicketDao.byId(ticket.id()).orElseThrow().isOpen());
		} finally {
			pool.shutdownNow();
			for (final TextChannel k : angelegt) {
				TestAufraeumen.ticketKanal(guild, k.getId());
			}
		}
	}

	@Test
	@Order(99)
	@DisplayName("Die Willkommensnachricht traegt die Anweisung an den Eroeffner")
	void willkommensnachricht() {
		// Am 14.09.2026 gemeldet: in den Aufstiegstickets stand nach der
		// Umstellung nicht mehr, was der Eroeffner mitschicken soll. Der Text
		// ist eine Datenzeile, der Aufbau drumherum aber Code — und der war
		// ungetestet, weil die Nachricht nur auf Knopfdruck entsteht.
		//
		// Besonders geprueft wird der Rueckfall des Embed-Titels auf den
		// Panelnamen. Genau darauf beruht die Korrektur: die Beschreibung darf
		// mit der Anweisung belegt werden, ohne dass der Clanname verlorengeht.
		//
		// Eigener Kanal, eigenes Aufraeumen, Order ganz hinten: beim ersten
		// Anlauf hing dieser Test am Kanal des Oeffnen-Tests und hat mit seinem
		// Abfrage-Verkehr das Rate-Limit so weit aufgebraucht, dass die
		// Rechteaenderung im Schliessen-Test noch nicht durch war. Ein Test
		// darf einem anderen nicht in die Quere kommen.
		// Mehrzeilig und mit {user} in der ersten Zeile — genau so stehen die
		// Texte seit dem 14.09.2026 in der Datenbank. Die Umbrueche waren bei
		// der Umstellung von Ticket Tool verlorengegangen und sind wieder drin;
		// dass sie die Nachricht heil ueberstehen, gehoert damit geprueft.
		final String willkommenstext = "Hey {user},\nBitte warte, bis sich ein zustaendiger"
				+ " Vize-Anfuehrer bei dir meldet.\nIn der Zwischenzeit sende uns bitte"
				+ " Screenshots deines Profils.\nWir melden uns schnellstmoeglich!";
		final String anweisung = "Teile uns bitte deine Ambitionen mit.";
		PanelDao.set(panelId, "welcome_text", willkommenstext);
		PanelDao.set(panelId, "welcome_embed_text", anweisung);
		PanelDao.set(panelId, "welcome_embed_title", "");

		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final TextChannel kanal = guild.createTextChannel("e2e-willkommen").setParent(kategorie).complete();
		try {
			new TicketInteractions().postWelcome(kanal, panel, guild.getSelfMember());

			// postWelcome schickt ueber queue(), die Nachricht ist also nicht
			// sofort da. Wenige, grosszuegige Versuche statt vieler schneller —
			// jeder Abruf kostet Rate-Limit-Budget.
			Message willkommen = null;
			for (int versuch = 0; versuch < 6 && willkommen == null; versuch++) {
				try {
					Thread.sleep(1000);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				willkommen = kanal.getHistory().retrievePast(5).complete().stream()
						.filter(m -> !m.getEmbeds().isEmpty())
						.findFirst().orElse(null);
			}
			assertNotNull(willkommen, "Die Willkommensnachricht kam nicht an");

			final MessageEmbed embed = willkommen.getEmbeds().get(0);
			assertEquals(anweisung, embed.getDescription(),
					"Die Anweisung an den Eroeffner muss in der Beschreibung stehen");
			assertEquals(panel.name(), embed.getTitle(),
					"Ohne eigenen Titel faellt der Embed auf den Panelnamen zurueck");

			// Der Eroeffner darf nicht doppelt drinstehen: der Text erwaehnt ihn
			// ueber {user}, also stellt der Bot keine zweite Erwaehnung voran.
			final String inhalt = willkommen.getContentRaw();
			assertEquals(1, zaehleErwaehnungen(inhalt, guild.getSelfMember().getId()),
					() -> "Eroeffner genau einmal erwartet, Nachricht war: " + inhalt);
			assertTrue(inhalt.contains("Wir melden uns schnellstmoeglich!"),
					() -> "Der Willkommenstext fehlt: " + inhalt);
			assertEquals(3, inhalt.chars().filter(c -> c == '\n').count(),
					() -> "Die drei Zeilenumbrueche muessen erhalten bleiben: " + inhalt);
		} finally {
			kanal.delete().complete();
		}
	}

	/** Wie oft taucht diese Benutzer-ID als Erwaehnung auf? {@code <@id>} und {@code <@!id>}. */
	private static int zaehleErwaehnungen(String text, String userId) {
		int n = 0;
		for (final String form : List.of("<@" + userId + ">", "<@!" + userId + ">")) {
			int ab = 0;
			while ((ab = text.indexOf(form, ab)) >= 0) {
				n++;
				ab += form.length();
			}
		}
		return n;
	}
}
