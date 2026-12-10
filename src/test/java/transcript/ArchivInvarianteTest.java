package transcript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.utils.FileUpload;
import ticket.TestAufraeumen;
import ticket.TicketService;

/**
 * Die wichtigste Regel des Ticket-Bots, gegen echtes Discord: bevor ein
 * Ticketkanal verschwindet, liegt sein Verlauf im Storage-Kanal — auch das,
 * was die Datenbank bis dahin NICHT kannte.
 *
 * Lauf archiv, 10.12.2026. Bis dahin wurde das Archiv beim Loeschen allein
 * aus der Datenbank gebaut. Mit dem Kanal fielen deshalb: Nachrichten in
 * Threads des Ticketkanals (nie mitgeschrieben), verpasste Nachrichten (Event
 * verloren, DB-Aussetzer beim Mitschreiben), Anhaenge, deren Spiegelung
 * gescheitert war — obwohl Discord all das bis zur letzten Sekunde hatte.
 *
 * Nur gegen den Testserver (TICKETBOT_TEST_GUILD), mit eigenem Wegwerf-
 * Storage-Kanal. Der laufende Produktivbot sitzt dort mit und schreibt in
 * dieselbe Datenbank: deshalb steht hier nur Bot-Verlauf, und jede Nachricht
 * MIT ANHANG wird gepostet, BEVOR es die Ticketzeile gibt — sonst spiegelte
 * der Produktivbot sie in den echten Storage-Kanal auf LOST Family.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArchivInvarianteTest {

	private static final ObjectMapper JSON = new ObjectMapper();

	private JDA jda;
	private Guild guild;
	private Category kategorie;
	private TextChannel logKanal;
	private TextChannel storageKanal;
	private long panelId;
	private Panel panel;
	private boolean verfuegbar;
	private int zaehler;
	private final List<String> angelegteKanaele = new ArrayList<>();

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

		kategorie = guild.createCategory("archiv-test").complete();
		logKanal = guild.createTextChannel("archiv-log").setParent(kategorie).complete();
		storageKanal = guild.createTextChannel("archiv-storage").setParent(kategorie).complete();
		TranscriptArchiver.setzeStorageFuerTests(storageKanal);

		panelId = PanelDao.create(guild.getId(), "archiv-" + System.currentTimeMillis());
		PanelDao.set(panelId, "category_opened", kategorie.getId());
		PanelDao.set(panelId, "name_pattern_open", "archiv-{count}");
		PanelDao.set(panelId, "name_pattern_closed", "archiv-closed-{count}");
		PanelDao.set(panelId, "log_channel_id", logKanal.getId());
		panel = PanelDao.byId(panelId).orElseThrow();
	}

	@AfterEach
	void zuruecksetzen() {
		TranscriptRecorder.grenzeFuerTests = 0;
		TranscriptRecorder.WIEDERHOLUNG_PAUSEN_MS[0] = 5_000;
		TranscriptRecorder.WIEDERHOLUNG_PAUSEN_MS[1] = 30_000;
		if (storageKanal != null) {
			TranscriptArchiver.setzeStorageFuerTests(storageKanal);
		}
	}

	@AfterAll
	void tearDown() {
		if (!verfuegbar) {
			return;
		}
		Database.update("DELETE FROM tickets WHERE panel_id = ?", panelId);
		for (final String id : angelegteKanaele) {
			TestAufraeumen.ticketKanal(guild, id);
		}
		Database.update("DELETE FROM panels WHERE id = ?", panelId);
		TranscriptArchiver.setzeStorageFuerTests(null);
		for (final TextChannel k : new TextChannel[] { logKanal, storageKanal }) {
			if (k != null) {
				k.delete().complete();
			}
		}
		if (kategorie != null) {
			kategorie.delete().complete();
		}
		Database.shutdown();
		jda.shutdownNow();
	}

	// -----------------------------------------------------------------------

	private TextChannel kanal() {
		final TextChannel k = guild.createTextChannel("archiv-" + String.format("%04d", ++zaehler))
				.setParent(kategorie).complete();
		angelegteKanaele.add(k.getId());
		return k;
	}

	private Ticket ticketZu(TextChannel k) {
		final long id = TicketDao.create(guild.getId(), panelId, zaehler, k.getId(), k.getName(),
				guild.getSelfMember().getId());
		return TicketDao.byId(id).orElseThrow();
	}

	/** Das JSON des aktuellen Archiv-Posts, aus dem Storage-Kanal zurueckgelesen. */
	private JsonNode archivJson(long ticketId) throws Exception {
		final String postId = Database.queryOne(
				"SELECT storage_message_id FROM transcript_archives WHERE ticket_id = ?",
				rs -> rs.getString(1), ticketId).orElseThrow(() -> new AssertionError("kein Archiv-Zeiger"));
		final Message post = storageKanal.retrieveMessageById(postId).complete();
		final Message.Attachment datei = post.getAttachments().stream()
				.filter(a -> a.getFileName().endsWith(".json")).findFirst()
				.orElseThrow(() -> new AssertionError("Archiv-Post ohne JSON"));
		try (InputStream in = datei.getProxy().download().join()) {
			return JSON.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	private static List<String> inhalte(JsonNode archiv) {
		final List<String> l = new ArrayList<>();
		archiv.get("messages").forEach(m -> l.add(m.path("content").asText()));
		return l;
	}

	private static FileUpload datei(String name, int bytes) {
		final byte[] daten = new byte[bytes];
		java.util.Arrays.fill(daten, (byte) 'x');
		return FileUpload.fromData(daten, name);
	}

	private Ticket.Status status(long ticketId) {
		return TicketDao.byId(ticketId).orElseThrow().status();
	}

	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Nachrichten in Threads des Ticketkanals – offen wie archiviert – landen vor dem Löschen im Archiv")
	void threadsImArchiv() throws Exception {
		final TextChannel k = kanal();
		final Ticket ticket = ticketZu(k);
		k.sendMessage("im Kanal").complete();

		final ThreadChannel offen = k.createThreadChannel("rückfrage").complete();
		offen.sendMessage("im offenen Thread").complete();
		final ThreadChannel zu = k.createThreadChannel("erledigt").complete();
		zu.sendMessage("im archivierten Thread").complete();
		zu.getManager().setArchived(true).complete();

		assertEquals(ticket.id(), TranscriptRecorder.ticketZu(offen).orElseThrow().id(),
				"Ein Thread im Ticketkanal gehört zum Ticket");

		assertTrue(TicketService.delete(guild, ticket, panel, guild.getSelfMember().getId()));

		assertNull(guild.getTextChannelById(k.getId()), "Der Kanal ist gelöscht");
		assertEquals(Ticket.Status.DELETED, status(ticket.id()));
		final JsonNode archiv = archivJson(ticket.id());
		final List<String> texte = inhalte(archiv);
		assertTrue(texte.contains("im Kanal"), texte.toString());
		assertTrue(texte.contains("im offenen Thread"), "Thread-Nachricht fehlt im Archiv: " + texte);
		assertTrue(texte.contains("im archivierten Thread"), "Nachricht aus archiviertem Thread fehlt: " + texte);
		boolean markiert = false;
		for (final JsonNode m : archiv.get("messages")) {
			if ("im offenen Thread".equals(m.path("content").asText())) {
				assertEquals(offen.getId(), m.path("thread_id").asText());
				assertEquals("rückfrage", m.path("thread_name").asText());
				markiert = true;
			}
		}
		assertTrue(markiert);
	}

	@Test
	@DisplayName("Eine Nachricht, die die Datenbank verpasst hat, steht nach dem Löschen im Archiv – auch wenn beim Schließen schon archiviert wurde")
	void verpassteNachrichtImArchiv() throws Exception {
		final TextChannel k = kanal();
		final Message a = k.sendMessage("erfasst").complete();
		k.sendMessage("verpasst").complete();
		final Ticket ticket = ticketZu(k);
		final TranscriptRecorder recorder = new TranscriptRecorder();
		recorder.erfasse(ticket.id(), a);

		// Archiv beim Schliessen: kennt nur, was in der Datenbank steht.
		TranscriptArchiver.archive(guild, ticket, panel, null);
		final JsonNode erstes = archivJson(ticket.id());
		assertFalse(inhalte(erstes).contains("verpasst"), "Vorbedingung: die DB kannte sie nicht");
		final String ersterPost = Database.queryOne(
				"SELECT storage_message_id FROM transcript_archives WHERE ticket_id = ?",
				rs -> rs.getString(1), ticket.id()).orElseThrow();
		Thread.sleep(1100);   // archived_at und erfasst_at sicher getrennt

		assertTrue(TicketService.delete(guild, ticket, panel, guild.getSelfMember().getId()));

		final String zweiterPost = Database.queryOne(
				"SELECT storage_message_id FROM transcript_archives WHERE ticket_id = ?",
				rs -> rs.getString(1), ticket.id()).orElseThrow();
		assertNotEquals(ersterPost, zweiterPost,
				"Die nachgetragene Nachricht hat ein altes sent_at — trotzdem muss neu archiviert werden");
		assertTrue(inhalte(archivJson(ticket.id())).contains("verpasst"));
		assertNull(guild.getTextChannelById(k.getId()));
	}

	@Test
	@DisplayName("Ein Anhang, dessen Spiegelung gescheitert war, wird vor dem Löschen nachgespiegelt")
	void gescheiterteSpiegelungNachgeholt() throws Exception {
		final TextChannel k = kanal();
		final Message mitBild = k.sendMessage("mit Datei").addFiles(datei("beleg.txt", 64)).complete();
		final Ticket ticket = ticketZu(k);
		// Die Nachricht steht in der DB, ihr Anhang nicht — so sieht ein
		// endgültig gescheiterter Spiegelversuch aus.
		Database.update("INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, author_bot, "
				+ "content, sent_at) VALUES (?, ?, ?, 'bot', true, 'mit Datei', CURRENT_TIMESTAMP)",
				ticket.id(), mitBild.getId(), guild.getSelfMember().getId());

		assertTrue(TicketService.delete(guild, ticket, panel, guild.getSelfMember().getId()));

		final JsonNode archiv = archivJson(ticket.id());
		assertEquals(1, archiv.get("attachments").size(), "Der Anhang fehlt im Archiv: " + archiv.get("attachments"));
		final JsonNode a = archiv.get("attachments").get(0);
		assertEquals("beleg.txt", a.path("filename").asText());
		final Message gespiegelt = storageKanal.retrieveMessageById(a.path("storage_message_id").asText()).complete();
		assertEquals("beleg.txt", gespiegelt.getAttachments().get(0).getFileName(),
				"Die Datei liegt im Storage-Kanal");
	}

	@Test
	@DisplayName("Eine Datei über der Uploadgrenze des Storage wird vermerkt statt ewig versucht – Löschen geht, das Archiv nennt sie")
	void zuGrosseDateiVermerkt() throws Exception {
		final TextChannel k = kanal();
		k.sendMessage("großes Video").addFiles(datei("video.mp4", 2048)).complete();
		final Ticket ticket = ticketZu(k);
		TranscriptRecorder.grenzeFuerTests = 1024;

		assertTrue(TicketService.delete(guild, ticket, panel, guild.getSelfMember().getId()));

		final JsonNode archiv = archivJson(ticket.id());
		assertEquals(0, archiv.get("attachments").size());
		assertNotNull(archiv.get("nicht_gesichert"), "Das Archiv muss die nicht gesicherte Datei nennen");
		assertEquals("video.mp4", archiv.get("nicht_gesichert").get(0).path("filename").asText());
		assertEquals(2048, archiv.get("nicht_gesichert").get(0).path("size_bytes").asLong());
		assertTrue(archiv.get("nicht_gesichert").get(0).path("grund").asText().contains("zu groß"));
	}

	@Test
	@DisplayName("Scheitert das Spiegeln vor dem Löschen, bleibt der Kanal stehen – der nächste Versuch klappt")
	void spiegelScheitertKanalBleibt() throws Exception {
		final TextChannel k = kanal();
		k.sendMessage("mit Datei").addFiles(datei("wichtig.txt", 64)).complete();
		final Ticket ticket = ticketZu(k);

		// Ein Storage-Kanal, den es nicht mehr gibt: jeder Upload scheitert.
		final TextChannel tot = guild.createTextChannel("archiv-tot").setParent(kategorie).complete();
		tot.delete().complete();
		TranscriptArchiver.setzeStorageFuerTests(tot);
		TranscriptRecorder.WIEDERHOLUNG_PAUSEN_MS[0] = 0;
		TranscriptRecorder.WIEDERHOLUNG_PAUSEN_MS[1] = 0;

		final TicketService.VerlaufNichtGesichert fehler = assertThrows(TicketService.VerlaufNichtGesichert.class,
				() -> TicketService.delete(guild, ticket, panel, guild.getSelfMember().getId()));
		assertTrue(fehler.getMessage().contains("Anhang"), fehler.getMessage());
		assertNotNull(guild.getTextChannelById(k.getId()), "Der Kanal muss stehen bleiben");
		assertNotEquals(Ticket.Status.DELETED, status(ticket.id()));
		assertFalse(TranscriptArchiver.istArchiviert(ticket.id()));
		assertEquals(1, Database.count("SELECT COUNT(*) FROM ticket_anhang_luecken WHERE ticket_id = ? "
				+ "AND filename = 'wichtig.txt' AND grund LIKE 'Spiegeln gescheitert%'", ticket.id()),
				"Der Fehlschlag muss vermerkt sein – fiele der Kanal jetzt von Hand, nennte das Archiv die Datei");

		// Storage wieder da: derselbe Knopf, diesmal mit Erfolg.
		TranscriptArchiver.setzeStorageFuerTests(storageKanal);
		assertTrue(TicketService.delete(guild, ticket, panel, guild.getSelfMember().getId()));
		final JsonNode archiv = archivJson(ticket.id());
		assertEquals("wichtig.txt", archiv.get("attachments").get(0).path("filename").asText());
		assertNull(archiv.get("nicht_gesichert"), "Nach dem Erfolg ist der Vermerk erledigt");
		assertNull(guild.getTextChannelById(k.getId()));
	}
}
