package transcript;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import db.Database;
import db.PanelDao;
import db.TicketDao;

/**
 * Erkennt das Archiv, dass ihm etwas fehlt?
 *
 * Der Anlass ist eine Luecke, die erst beim Loeschen sichtbar geworden waere:
 * Beim Schliessen verliert der Eroeffner das Schreibrecht, das Team aber nicht,
 * und der Mitschnitt laeuft weiter. Ein Archiv vom Schliesszeitpunkt kennt
 * diese spaeteren Nachrichten nicht. Solange der Kanal steht, faellt das nicht
 * auf — wird er geloescht, waeren sie nur noch in der Datenbank, und die ist in
 * diesem System ausdruecklich der wegwerfbare Teil.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArchivAktualitaetTest {

	private static final String GUILD = "test-guild-archiv";
	private boolean verfuegbar;
	private long panelId;
	private long ticketId;

	@BeforeAll
	void setUp() {
		final String url = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = url != null && !url.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_DB_URL nicht gesetzt — uebersprungen");

		Database.init(url, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();
		aufraeumen();

		panelId = PanelDao.create(GUILD, "archiv");
		ticketId = TicketDao.create(GUILD, panelId, 1, "kanal-archiv", "archiv-0001", "111");
	}

	@AfterAll
	void tearDown() {
		if (verfuegbar) {
			aufraeumen();
			Database.shutdown();
		}
	}

	private void aufraeumen() {
		Database.update("DELETE FROM transcript_archives WHERE ticket_id IN "
				+ "(SELECT id FROM tickets WHERE guild_id = ?)", GUILD);
		Database.update("DELETE FROM ticket_attachments WHERE ticket_id IN "
				+ "(SELECT id FROM tickets WHERE guild_id = ?)", GUILD);
		Database.update("DELETE FROM ticket_messages WHERE ticket_id IN "
				+ "(SELECT id FROM tickets WHERE guild_id = ?)", GUILD);
		Database.update("DELETE FROM tickets WHERE guild_id = ?", GUILD);
		Database.update("DELETE FROM panels WHERE guild_id = ?", GUILD);
	}

	/** Eine Nachricht mit ausdruecklichem Zeitpunkt. */
	private void nachricht(String id, String versatz) {
		Database.update(
				"INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, "
						+ "author_bot, content, sent_at, erfasst_at) VALUES (?, ?, '222', 'tester', false, 'text', "
						+ "CURRENT_TIMESTAMP + INTERVAL '" + versatz + "', CURRENT_TIMESTAMP + INTERVAL '" + versatz + "')",
				ticketId, id);
	}

	/** Eine Bot-Nachricht, wie sie der Mitschnitt speichert. */
	private long botNachricht(String id, String inhalt, String versatz) {
		Database.update(
				"INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, "
						+ "author_bot, content, sent_at, erfasst_at) VALUES (?, ?, '333', 'bot', true, ?, "
						+ "CURRENT_TIMESTAMP + INTERVAL '" + versatz + "', CURRENT_TIMESTAMP + INTERVAL '" + versatz + "')",
				ticketId, id, inhalt);
		return Database.queryOne("SELECT id FROM ticket_messages WHERE ticket_id = ? AND message_id = ?",
				rs -> rs.getLong(1), ticketId, id).orElseThrow();
	}

	private void archivieren(String versatz) {
		Database.update(
				"INSERT INTO transcript_archives (ticket_id, storage_channel_id, storage_message_id, "
						+ "archived_at) VALUES (?, '1', '2', CURRENT_TIMESTAMP + INTERVAL '" + versatz + "') "
						+ "ON CONFLICT (ticket_id) DO UPDATE SET archived_at = EXCLUDED.archived_at",
				ticketId);
	}

	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Ohne Archiv ist nichts aktuell")
	void ohneArchiv() {
		Database.update("DELETE FROM transcript_archives WHERE ticket_id = ?", ticketId);
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId));
		assertFalse(TranscriptArchiver.istArchiviert(ticketId));
	}

	@Test
	@DisplayName("Archiv nach der letzten Nachricht: aktuell")
	void archivIstJuenger() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		nachricht("m2", "-5 minutes");
		archivieren("-1 minute");

		assertTrue(TranscriptArchiver.istArchiviert(ticketId));
		assertTrue(TranscriptArchiver.archivIstAktuell(ticketId),
				"Nach der letzten Nachricht archiviert — da fehlt nichts");
	}

	@Test
	@DisplayName("Nachricht nach dem Archivieren: nicht mehr aktuell")
	void nachrichtNachArchiv() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		archivieren("-5 minutes");
		// Genau der Fall: nach dem Schliessen schreibt das Team noch etwas.
		nachricht("m2", "-1 minute");

		assertTrue(TranscriptArchiver.istArchiviert(ticketId),
				"Ein Archiv gibt es — es ist nur unvollstaendig");
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId),
				"Die spätere Nachricht steht in keinem Archiv");
	}

	@Test
	@DisplayName("Ticket ohne jede Nachricht gilt als vollständig archiviert")
	void leeresTicket() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		archivieren("-1 minute");
		assertTrue(TranscriptArchiver.archivIstAktuell(ticketId),
				"Nichts aufgezeichnet heißt: nichts fehlt");
	}

	@Test
	@DisplayName("Leeres Bot-Embed nach dem Schließen macht das Archiv nicht lückenhaft")
	void leeresBotEmbedNachArchiv() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		archivieren("-5 minutes");
		// Das Knopf-Embed, das der Bot gleich nach dem Archivieren postet.
		botNachricht("b1", "", "-299 seconds");
		botNachricht("b2", null, "-298 seconds");

		assertTrue(TranscriptArchiver.archivIstAktuell(ticketId),
				"Im Archiv stuende davon nur eine leere Zeile — kein Grund, neu zu schreiben");
	}

	@Test
	@DisplayName("Die Schließnachricht mit Embed zählt nicht, das Embed eines anderen Bots nach dem Schließen schon")
	void embedNachArchiv() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		archivieren("-5 minutes");
		final long schliess = botNachricht("b1", "", "-299 seconds");
		Database.update("UPDATE ticket_messages SET embeds_json = CAST(? AS jsonb) WHERE id = ?",
				"[{\"title\":\"" + TranscriptArchiver.SCHLIESSNACHRICHT_TITEL
						+ "\",\"description\":\"Geschlossen von <@1>.\"}]",
				schliess);
		assertTrue(TranscriptArchiver.archivIstAktuell(ticketId),
				"Die eigene Schließnachricht darf kein zweites Archiv auslösen");

		final long auskunft = botNachricht("b2", "", "-1 minute");
		Database.update("UPDATE ticket_messages SET embeds_json = CAST(? AS jsonb) WHERE id = ?",
				"[{\"title\":\"Spielerauskunft\",\"description\":\"Rathaus 16\"}]", auskunft);
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId),
				"Die Auskunft eines Bots nach dem Schließen steht in keinem Archiv");
	}

	@Test
	@DisplayName("Bot-Nachricht mit Text oder Anhang nach dem Archivieren zählt weiter")
	void botMitInhaltNachArchiv() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		archivieren("-5 minutes");
		botNachricht("b1", "Formularantwort", "-1 minute");
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId), "Bot-Text gehoert ins Archiv");

		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		final long mit = botNachricht("b2", "", "-1 minute");
		Database.update(
				"INSERT INTO ticket_attachments (ticket_id, ticket_message_id, filename, "
						+ "storage_channel_id, storage_message_id, storage_attach_id) "
						+ "VALUES (?, ?, 'bild.png', '1', '2', '3')",
				ticketId, mit);
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId),
				"Ein Anhang ohne Text gehoert ins Archiv");
	}

	// -----------------------------------------------------------------------
	// Nachgetragenes zaehlt (Lauf archiv, 10.12.2026)
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Nach dem Archiv nachgetragene Nachricht mit altem Zeitstempel: nicht mehr aktuell")
	void nachgetrageneNachricht() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		archivieren("-5 minutes");
		// Geschrieben vor dem Archiv, aber erst jetzt erfasst (verpasstes Event,
		// nachgeholt beim Start oder vor dem Loeschen).
		Database.update(
				"INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, "
						+ "author_bot, content, sent_at) VALUES (?, 'm0', '222', 'tester', false, 'verpasst', "
						+ "CURRENT_TIMESTAMP - INTERVAL '8 minutes')",
				ticketId);
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId),
				"Die nachgetragene Nachricht steht in keinem Archiv — nur ihr sent_at ist alt");
	}

	@Test
	@DisplayName("Nach dem Archiv nachgespiegelter Anhang einer alten Nachricht: nicht mehr aktuell")
	void nachgespiegelterAnhang() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		archivieren("-5 minutes");
		assertTrue(TranscriptArchiver.archivIstAktuell(ticketId));
		final long zeile = Database.queryOne("SELECT id FROM ticket_messages WHERE ticket_id = ? AND message_id = 'm1'",
				rs -> rs.getLong(1), ticketId).orElseThrow();
		Database.update(
				"INSERT INTO ticket_attachments (ticket_id, ticket_message_id, filename, "
						+ "storage_channel_id, storage_message_id, storage_attach_id) "
						+ "VALUES (?, ?, 'spaet.png', '1', '2', '3')",
				ticketId, zeile);
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId),
				"Der Zeiger auf den nachgespiegelten Anhang fehlt im Archiv");
	}

	@Test
	@DisplayName("Nach dem Archiv vermerkte zu große Datei: nicht mehr aktuell")
	void vermerkNachArchiv() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		archivieren("-5 minutes");
		Database.update("INSERT INTO ticket_anhang_luecken (ticket_id, attachment_id, filename, size_bytes, grund) "
				+ "VALUES (?, 'a1', 'video.mp4', 300000000, 'zu groß')", ticketId);
		try {
			assertFalse(TranscriptArchiver.archivIstAktuell(ticketId),
					"Das Archiv sagt noch nicht, dass es die Datei gab");
		} finally {
			Database.update("DELETE FROM ticket_anhang_luecken WHERE ticket_id = ?", ticketId);
		}
	}

	@Test
	@DisplayName("Alte Zeilen ohne Erfassungszeit (vor 10.12.2026) machen kein Archiv veraltet")
	void alteZeilenOhneErfassungszeit() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		Database.update("UPDATE ticket_messages SET erfasst_at = NULL WHERE ticket_id = ?", ticketId);
		archivieren("-5 minutes");
		assertTrue(TranscriptArchiver.archivIstAktuell(ticketId),
				"Sonst schriebe jedes Löschen eines alten Tickets ein Doppel-Archiv");
	}

	@Test
	@DisplayName("Kanal von Hand gelöscht, Anhang noch in der Spiegelung: kein Archiv ohne ihn, das Ticket bleibt für den nächsten Durchgang")
	void vonHandGeloeschtWartetAufSpiegel() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		Database.update("DELETE FROM transcript_archives WHERE ticket_id = ?", ticketId);
		// Nur Bot-Verlauf: ohne die Wartepflicht ginge es als "nichts
		// aufgezeichnet" glatt durch und meldete Erfolg.
		botNachricht("b1", "Formular", "-1 minute");
		final model.Ticket ticket = db.TicketDao.byId(ticketId).orElseThrow();
		final long vorher = TranscriptArchiver.spiegelWartenMs;
		TranscriptArchiver.spiegelWartenMs = 200;
		TranscriptRecorder.spiegelBeginnt(ticketId);
		try {
			assertFalse(TranscriptArchiver.archiviereNachKanalLoeschung(null, ticket, null, null),
					"Solange ein Anhang noch gespiegelt wird, darf der Wächter das Ticket nicht abschließen");
		} finally {
			TranscriptRecorder.spiegelEndet(ticketId);
			TranscriptArchiver.spiegelWartenMs = vorher;
		}
		assertTrue(TranscriptArchiver.archiviereNachKanalLoeschung(null, ticket, null, null),
				"Ist die Spiegelung durch, geht es weiter");
	}

	@Test
	@DisplayName("Nach dem Archiv bearbeitete Nachricht eines Menschen macht es veraltet, die Knopf-Bearbeitung des Bots nicht")
	void bearbeitungNachArchiv() {
		Database.update("DELETE FROM ticket_messages WHERE ticket_id = ?", ticketId);
		nachricht("m1", "-10 minutes");
		botNachricht("b1", "Willkommen", "-10 minutes");
		archivieren("-5 minutes");
		// Der Bot nimmt nach dem Schliessen die Knoepfe heraus — Discord fuehrt das als Bearbeitung.
		Database.update("UPDATE ticket_messages SET edited_at = CURRENT_TIMESTAMP WHERE ticket_id = ? AND message_id = 'b1'",
				ticketId);
		assertTrue(TranscriptArchiver.archivIstAktuell(ticketId), "Knöpfe weg ist kein neuer Inhalt");
		Database.update("UPDATE ticket_messages SET edited_at = CURRENT_TIMESTAMP WHERE ticket_id = ? AND message_id = 'm1'",
				ticketId);
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId), "Der neue Text steht in keinem Archiv");
		Database.update("UPDATE ticket_messages SET edited_at = NULL, deleted_at = CURRENT_TIMESTAMP "
				+ "WHERE ticket_id = ? AND message_id = 'm1'", ticketId);
		assertFalse(TranscriptArchiver.archivIstAktuell(ticketId), "Die Löschmarke steht in keinem Archiv");
	}

	@Test
	@DisplayName("Vor dem Löschen wirft ein Schreibfehler beim Nachtragen, im Betrieb wird er nur geloggt")
	void strengesErfassen() {
		final java.util.Map<String, java.util.function.Function<Object[], Object>> autor = java.util.Map.of(
				"getId", a -> "444", "getName", a -> "tester", "isBot", a -> false);
		final ticket.Attrappen.Protokoll p = new ticket.Attrappen.Protokoll();
		final net.dv8tion.jda.api.entities.User nutzer = ticket.Attrappen.attrappe(
				net.dv8tion.jda.api.entities.User.class, "nutzer", p, autor);
		// Postgres nimmt kein Nullzeichen in TEXT an — ein dauerhafter Schreibfehler.
		final net.dv8tion.jda.api.entities.Message kaputt = ticket.Attrappen.attrappe(
				net.dv8tion.jda.api.entities.Message.class, "nachricht", p, java.util.Map.of(
						"getId", a -> "999000111",
						"getAuthor", a -> nutzer,
						"getContentRaw", a -> "a\u0000b",
						"getEmbeds", a -> java.util.List.of(),
						"getAttachments", a -> java.util.List.of(),
						"getTimeCreated", a -> java.time.OffsetDateTime.now()));
		final TranscriptRecorder recorder = new TranscriptRecorder();
		assertFalse(recorder.erfasse(ticketId, kaputt, false), "Im Betrieb: loggen, weiter");
		org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
				() -> recorder.erfasse(ticketId, kaputt, true),
				"Vor dem Löschen darf der Fehler nicht verschluckt werden — sonst fiele der Kanal ohne die Nachricht");
	}
}
