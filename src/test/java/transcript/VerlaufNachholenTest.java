package transcript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;

/**
 * Was in einem Ticket geschrieben wird, waehrend der Bot nicht zuhoert, muss
 * nach dem Start trotzdem im Verlauf stehen.
 *
 * Der Fall aus dem Betrieb: in der Nacht zum 19.11.2026 stand der Server elf
 * Stunden; zwei Nachrichten aus offenen Tickets fehlten danach in der
 * Datenbank und waeren damit auch nie im Archiv gelandet.
 *
 * Der Recorder haengt hier bewusst NICHT im Gateway, damit der Abgleich beim
 * Start nicht ueber alle Server laeuft; die Luecke wird nachgestellt, indem
 * die Zeilen aus der Datenbank genommen werden.
 *
 * Laeuft nur mit TICKETBOT_TOKEN, TICKETBOT_TEST_GUILD und Datenbankzugang;
 * sonst uebersprungen. Alles Angelegte wird wieder entfernt.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VerlaufNachholenTest {

	private JDA jda;
	private Guild guild;
	private Category kategorie;
	private TextChannel kanal;
	private long panelId;
	private boolean verfuegbar;

	@BeforeAll
	void setUp() throws Exception {
		final String token = System.getenv("TICKETBOT_TOKEN");
		final String guildId = System.getenv("TICKETBOT_TEST_GUILD");
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = token != null && !token.isBlank()
				&& guildId != null && !guildId.isBlank()
				&& dbUrl != null && !dbUrl.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_TOKEN/TEST_GUILD/DB_URL fehlen — uebersprungen");

		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();

		jda = JDABuilder.createDefault(token).build().awaitReady();
		guild = jda.getGuildById(guildId);
		assertNotNull(guild, "Der Bot ist nicht auf dem Testserver");

		kategorie = guild.createCategory("nachhol-test").complete();
		kanal = guild.createTextChannel("nachhol-0001").setParent(kategorie).complete();
		panelId = PanelDao.create(guild.getId(), "nachhol-" + System.currentTimeMillis());
	}

	@AfterAll
	void tearDown() {
		if (!verfuegbar) {
			return;
		}
		Database.update("DELETE FROM tickets WHERE panel_id = ?", panelId);
		Database.update("DELETE FROM panels WHERE id = ?", panelId);
		if (kanal != null) {
			kanal.delete().complete();
		}
		if (kategorie != null) {
			kategorie.delete().complete();
		}
		Database.shutdown();
		jda.shutdownNow();
	}

	@Test
	@DisplayName("Nachrichten aus einer Ausfallzeit stehen nach dem Abgleich im Verlauf, in der richtigen Reihenfolge und nur einmal")
	void verpassteNachrichtenWerdenNachgetragen() {
		final long ticketId = TicketDao.create(guild.getId(), panelId, 1, kanal.getId(),
				kanal.getName(), guild.getSelfMember().getId());
		final TranscriptRecorder recorder = new TranscriptRecorder();

		final Message erste = kanal.sendMessage("Hallo, ich habe eine Frage.").complete();
		final Message zweite = kanal.sendMessage("Ist noch jemand da?").complete();
		final Message dritte = kanal.sendMessage("Dann bis morgen.").complete();

		// Der laufende Bot sitzt mit auf dem Testserver und schreibt in dieselbe
		// Datenbank mit. Erst abwarten, bis er fertig ist (laeuft er nicht,
		// kommt nichts), dann den Ausfall nachstellen: die erste Nachricht hat
		// der Bot noch mitbekommen, die beiden anderen nicht.
		for (int versuch = 0; versuch < 10 && verlauf(ticketId).size() < 3; versuch++) {
			schlafe(500);
		}
		schlafe(500);
		recorder.erfasse(ticketId, erste);
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ? AND message_id IN (?, ?)",
				ticketId, zweite.getId(), dritte.getId());
		assertEquals(List.of(erste.getId()), verlauf(ticketId));

		recorder.nachholen(guild);

		assertEquals(List.of(erste.getId(), zweite.getId(), dritte.getId()), verlauf(ticketId),
				"Die verpassten Nachrichten fehlen im Verlauf oder stehen in falscher Reihenfolge");
		assertEquals("Dann bis morgen.", Database.query(
				"SELECT content FROM ticket_messages WHERE ticket_id = ? AND message_id = ?",
				rs -> rs.getString(1), ticketId, dritte.getId()).get(0));

		// Ein zweiter Abgleich (naechster Neustart) darf nichts verdoppeln.
		recorder.nachholen(guild);
		assertEquals(3, verlauf(ticketId).size(), "Der zweite Abgleich hat Nachrichten doppelt eingetragen");
	}

	@Test
	@DisplayName("Embeds stehen im Verlauf, werden bei alten Zeilen nachgetragen, und eine falsche Bearbeitet-Marke fällt weg")
	void embedsWerdenErfasstUndNachgetragen() {
		final TextChannel eigener = guild.createTextChannel("nachhol-0002").setParent(kategorie).complete();
		try {
			final long ticketId = TicketDao.create(guild.getId(), panelId, 2, eigener.getId(),
					eigener.getName(), guild.getSelfMember().getId());
			final TranscriptRecorder recorder = new TranscriptRecorder();

			final Message embed = eigener.sendMessageEmbeds(new net.dv8tion.jda.api.EmbedBuilder()
					.setTitle("Spielerauskunft")
					.setDescription("Rathaus 16")
					.addField("Clan", "LOST 4", false)
					.setFooter("Stand heute")
					.build()).complete();
			final Message text = eigener.sendMessage("nur Text").complete();

			// Der laufende Bot schreibt mit; erst abwarten, dann die Zeilen
			// selbst anlegen, damit der Stand hier nicht von seiner Fassung
			// abhaengt.
			schlafe(2500);
			Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
			recorder.erfasse(ticketId, embed);
			recorder.erfasse(ticketId, text);

			final String erfasst = embedsJson(ticketId, embed.getId());
			assertNotNull(erfasst, "Das Embed wurde nicht mitgeschrieben");
			final List<Einbettungen.Einbettung> gelesen = Einbettungen.lesen(erfasst);
			assertEquals(1, gelesen.size());
			assertEquals("Spielerauskunft", gelesen.get(0).titel());
			assertEquals("Rathaus 16", gelesen.get(0).text());
			assertEquals("LOST 4", gelesen.get(0).felder().get(0).wert());
			assertEquals("Stand heute", gelesen.get(0).fusszeile());
			assertEquals(null, embedsJson(ticketId, text.getId()), "Eine Nachricht ohne Embed bekommt keins");

			// Der Altbestand: Zeile ohne Embeds, dazu faelschlich "bearbeitet".
			// Dazu ein Archiv, das das Embed nicht kennt.
			Database.update("UPDATE ticket_messages SET embeds_json = NULL, edited_at = CURRENT_TIMESTAMP, "
					+ "erfasst_at = NULL WHERE ticket_id = ?", ticketId);
			Database.update("INSERT INTO transcript_archives (ticket_id, storage_channel_id, storage_message_id, archived_at) "
					+ "VALUES (?, ?, ?, LOCALTIMESTAMP)", ticketId, eigener.getId(), "1");
			org.junit.jupiter.api.Assertions.assertTrue(TranscriptArchiver.archivIstAktuell(ticketId));
			schlafe(50);
			recorder.nachholen(guild);
			assertNotNull(embedsJson(ticketId, embed.getId()), "Der Abgleich hat das Embed nicht nachgetragen");
			org.junit.jupiter.api.Assertions.assertFalse(TranscriptArchiver.archivIstAktuell(ticketId),
					"Das Archiv ohne das nachgetragene Embed gilt noch als aktuell — beim Löschen fehlte es");
			assertEquals(0, Database.count(
					"SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ? AND edited_at IS NOT NULL", ticketId),
					"Die falsche Bearbeitet-Marke steht noch");
			assertEquals(2, verlauf(ticketId).size(), "Der Abgleich hat Zeilen verdoppelt oder verloren");

			// Ein Update ohne echte Bearbeitung (so kommt die Linkvorschau an)
			// aendert die Marke nicht, eine echte Bearbeitung setzt sie und
			// zieht Text und Embed nach.
			recorder.aktualisiere(text);
			assertEquals(0, Database.count(
					"SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ? AND edited_at IS NOT NULL", ticketId));
			final Message geaendert = embed.editMessageEmbeds(new net.dv8tion.jda.api.EmbedBuilder()
					.setTitle("Spielerauskunft").setDescription("Rathaus 17").build()).complete();
			recorder.aktualisiere(geaendert);
			assertEquals("Rathaus 17", Einbettungen.lesen(embedsJson(ticketId, embed.getId())).get(0).text());
			assertEquals(1, Database.count(
					"SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ? AND edited_at IS NOT NULL", ticketId));

			// Und es kommt im Transcript an.
			final String html = HtmlRenderer.embedHtml(Einbettungen.lesen(embedsJson(ticketId, embed.getId())).get(0));
			org.junit.jupiter.api.Assertions.assertTrue(html.contains("Rathaus 17"));
		} finally {
			// Erst die Zeile, dann der Kanal (TestAufraeumen).
			ticket.TestAufraeumen.ticketKanal(eigener);
		}
	}

	@Test
	@DisplayName("Eine weitergeleitete Nachricht steht mit Text und Anhang im Verlauf — neu erfasst und im Altbestand nachgetragen")
	void weitergeleiteteNachrichtWirdErfasst() {
		final TextChannel quelle = guild.createTextChannel("nachhol-quelle").setParent(kategorie).complete();
		final TextChannel lager = guild.createTextChannel("nachhol-lager").setParent(kategorie).complete();
		final TextChannel eigener = guild.createTextChannel("nachhol-0003").setParent(kategorie).complete();
		try {
			final long ticketId = TicketDao.create(guild.getId(), panelId, 3, eigener.getId(),
					eigener.getName(), guild.getSelfMember().getId());
			final TranscriptRecorder recorder = new TranscriptRecorder();

			final Message original = quelle.sendMessage("Beweis aus dem Clanchat")
					.addFiles(net.dv8tion.jda.api.utils.FileUpload.fromData("bildinhalt".getBytes(), "beweis.txt"))
					.complete();
			final String weiterId = original.forwardTo(eigener).complete().getId();
			final Message weiter = eigener.retrieveMessageById(weiterId).complete();
			assertEquals("", weiter.getContentRaw(), "Discord liefert bei einer Weiterleitung keinen eigenen Text");
			assertEquals(1, weiter.getMessageSnapshots().size(), "Die Weiterleitung trägt keinen Schnappschuss");

			// Der laufende Bot schreibt mit (und spiegelt, sobald er diese
			// Fassung faehrt): abwarten, dann den Stand selbst herstellen.
			schlafe(2500);
			for (int i = 0; i < 12 && Database.count(
					"SELECT COUNT(*) FROM ticket_messages WHERE ticket_id = ?", ticketId) > 0
					&& Database.count("SELECT COUNT(*) FROM ticket_attachments WHERE ticket_id = ?", ticketId) == 0; i++) {
				schlafe(500);
			}
			Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);

			TranscriptArchiver.setzeStorageFuerTests(lager);
			recorder.erfasse(ticketId, weiter);
			org.junit.jupiter.api.Assertions.assertTrue(TranscriptRecorder.warteAufSpiegel(ticketId, 60_000));
			assertEquals(TranscriptRecorder.WEITERGELEITET + ":\nBeweis aus dem Clanchat", inhalt(ticketId, weiterId));
			assertEquals(List.of("beweis.txt"), Database.query(
					"SELECT filename FROM ticket_attachments WHERE ticket_id = ?", rs -> rs.getString(1), ticketId),
					"Der weitergeleitete Anhang wurde nicht gespiegelt");

			// Der Altbestand: Zeile leer, Anhang nie gespiegelt — und ein
			// Archiv, das davon nichts weiss.
			Database.update("DELETE FROM ticket_attachments WHERE ticket_id = ?", ticketId);
			Database.update("UPDATE ticket_messages SET content = '', erfasst_at = NULL WHERE ticket_id = ?", ticketId);
			Database.update("INSERT INTO transcript_archives (ticket_id, storage_channel_id, storage_message_id, archived_at) "
					+ "VALUES (?, ?, ?, LOCALTIMESTAMP)", ticketId, lager.getId(), "1");
			assertEquals(true, TranscriptArchiver.archivIstAktuell(ticketId));
			schlafe(50);
			recorder.nachholen(guild);
			org.junit.jupiter.api.Assertions.assertTrue(TranscriptRecorder.warteAufSpiegel(ticketId, 60_000));
			assertEquals(TranscriptRecorder.WEITERGELEITET + ":\nBeweis aus dem Clanchat", inhalt(ticketId, weiterId),
					"Der Abgleich hat den weitergeleiteten Text nicht nachgetragen");
			assertEquals(1, Database.count("SELECT COUNT(*) FROM ticket_attachments WHERE ticket_id = ?", ticketId),
					"Der Abgleich hat den weitergeleiteten Anhang nicht nachgespiegelt");
			Database.update("DELETE FROM ticket_attachments WHERE ticket_id = ?", ticketId);
			assertEquals(false, TranscriptArchiver.archivIstAktuell(ticketId),
					"Das Archiv ohne den nachgetragenen Text gilt noch als aktuell — beim Löschen fehlte er");

			// Ein zweiter Abgleich aendert nichts mehr am Text.
			recorder.nachholen(guild);
			TranscriptRecorder.warteAufSpiegel(ticketId, 60_000);
			assertEquals(1, verlauf(ticketId).size());
			assertEquals(TranscriptRecorder.WEITERGELEITET + ":\nBeweis aus dem Clanchat", inhalt(ticketId, weiterId));

			// Eine Bearbeitung (auch die blosse Linkvorschau) darf den Text
			// nicht wieder leeren.
			recorder.aktualisiere(weiter);
			assertEquals(TranscriptRecorder.WEITERGELEITET + ":\nBeweis aus dem Clanchat", inhalt(ticketId, weiterId));
		} finally {
			TranscriptArchiver.setzeStorageFuerTests(null);
			ticket.TestAufraeumen.ticketKanal(eigener);
			quelle.delete().complete();
			lager.delete().complete();
		}
	}

	private static String inhalt(long ticketId, String messageId) {
		return Database.query(
				"SELECT content FROM ticket_messages WHERE ticket_id = ? AND message_id = ?",
				rs -> rs.getString(1), ticketId, messageId).get(0);
	}

	private static String embedsJson(long ticketId, String messageId) {
		return Database.query(
				"SELECT embeds_json FROM ticket_messages WHERE ticket_id = ? AND message_id = ?",
				rs -> rs.getString(1), ticketId, messageId).get(0);
	}

	private static void schlafe(long ms) {
		try {
			Thread.sleep(ms);
		} catch (final InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static List<String> verlauf(long ticketId) {
		return Database.query(
				"SELECT message_id FROM ticket_messages WHERE ticket_id = ? ORDER BY sent_at, id",
				rs -> rs.getString(1), ticketId);
	}
}
