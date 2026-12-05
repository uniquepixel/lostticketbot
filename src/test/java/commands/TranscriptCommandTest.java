package commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import model.Ticket;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import ticket.Attrappen;

/**
 * {@link TranscriptCommand}: {@code /transcript hier|holen|suchen}.
 *
 * Der Befehl ist für alle freigegeben; wer was lesen darf, entscheidet
 * {@code Visibility}: der Eröffner sein Ticket, Support-Rolle des Panels dessen
 * Tickets, Server-Verwalter alles. Wer nicht darf, bekommt dieselbe Antwort wie
 * bei einer unbekannten ID.
 */
class TranscriptCommandTest extends SlashBasis {

	private static final String NICHT_GEFUNDEN = "Kein Ticket mit dieser ID gefunden.";

	private final TranscriptCommand befehl = new TranscriptCommand();

	private void ausfuehren(SlashCommandInteractionEvent e) {
		befehl.onSlashCommandInteraction(e);
	}

	private SlashCommandInteractionEvent holen(String wer, long id) {
		return slash("transcript", "holen", m(wer), Attrappen.option("id", OptionType.INTEGER, id));
	}

	@Test
	@DisplayName("Quittung (ephemer) zuerst — vorher wird weder gelesen noch geantwortet; danach läuft die Arbeit im Thread")
	void erstQuittieren() {
		final Ticket t = ticket(true);
		p.quittungenHalten = true;
		ausfuehren(holen(EROEFFNER, t.id()));
		p.beruhigen();
		assertTrue(p.enthaelt("ereignis.deferReply.setEphemeral(true)"), "Transcripts nur für den Aufrufenden sichtbar: " + p);
		assertFalse(p.enthaelt("hook."), "vor der Quittung darf nichts geantwortet werden: " + p);

		p.freigeben();
		assertTrue(p.warteAuf("hook.editOriginalEmbeds"), p.toString());
		assertTrue(p.enthaelt("setFiles"), p.toString());
	}

	@Test
	@DisplayName("holen: Eröffner, Support-Rolle und Server-Verwalter bekommen die Datei; Fremde dieselbe Meldung wie bei unbekannter ID")
	void holenRechte() {
		final Ticket t = ticket(false);
		for (final String wer : new String[] { EROEFFNER, TEAMLER, VERWALTER, ADMIN }) {
			p.leeren();
			ausfuehren(holen(wer, t.id()));
			assertTrue(p.warteAuf("hook.editOriginalEmbeds"), wer + ": " + p);
			assertTrue(p.enthaelt("setFiles"), wer + ": " + p);
			assertTrue(p.enthaelt("Transcript ticket-closed-0001"), wer + ": " + p);
		}
		p.leeren();
		ausfuehren(holen(FREMD, t.id()));
		assertTrue(p.warteAuf(NICHT_GEFUNDEN), p.toString());
		assertFalse(p.enthaelt("setFiles"), p.toString());

		final String unbekannt = capture(FREMD, 9_999_999_999L);
		p.leeren();
		ausfuehren(holen(FREMD, t.id()));
		p.warteAuf(NICHT_GEFUNDEN);
		assertEquals(unbekannt, p.alle().stream().filter(s -> s.contains("Embed[")).findFirst().orElse("?"),
				"unbekannte ID und fehlendes Recht müssen gleich aussehen");
	}

	private String capture(String wer, long id) {
		p.leeren();
		ausfuehren(holen(wer, id));
		p.warteAuf(NICHT_GEFUNDEN);
		return p.alle().stream().filter(s -> s.contains("Embed[")).findFirst().orElse("!");
	}

	@Test
	@DisplayName("holen: Ticket eines anderen Servers ist nicht abrufbar, selbst für Administratoren dieses Servers")
	void holenFremderServer() {
		final String anderer = guildId + "-b";
		final long pid = PanelDao.create(anderer, "fremd");
		final long tid = TicketDao.create(anderer, pid, 1, neueId(), "ticket-0001", ADMIN);
		try {
			ausfuehren(holen(ADMIN, tid));
			assertTrue(p.warteAuf(NICHT_GEFUNDEN), p.toString());
			assertFalse(p.enthaelt("setFiles"), p.toString());
		} finally {
			Database.update("DELETE FROM tickets WHERE guild_id = ?", anderer);
			Database.update("DELETE FROM panels WHERE guild_id = ?", anderer);
		}
	}

	@Test
	@DisplayName("hier: im Ticketkanal die Datei (für den Eröffner), Fremde bekommen sie nicht; außerhalb eines Ticketkanals ein Hinweis")
	void hier() {
		ticket(true);
		ausfuehren(slash("transcript", "hier", m(EROEFFNER)));
		assertTrue(p.warteAuf("setFiles"), p.toString());

		p.leeren();
		ausfuehren(slash("transcript", "hier", m(FREMD)));
		assertTrue(p.warteAuf(NICHT_GEFUNDEN), p.toString());
		assertFalse(p.enthaelt("setFiles"), p.toString());

		p.leeren();
		ausfuehren(slashIn(Attrappen.kanalUnion(p, "anderer", neueId(), "allgemein"), "transcript", "hier", m(TEAMLER)));
		assertTrue(p.warteAuf("Das hier ist kein Ticketkanal."), p.toString());
		assertFalse(p.enthaelt("setFiles"), p.toString());
	}

	@Test
	@DisplayName("suchen: zu kurze Suche und Nutzer ohne Zugriff auf irgendein Panel werden abgewiesen")
	void suchenAbgewiesen() {
		ticket(true);
		ausfuehren(slash("transcript", "suchen", m(VERWALTER), Attrappen.option("suche", OptionType.STRING, " a ")));
		assertTrue(p.warteAuf("mindestens zwei Zeichen"), p.toString());

		p.leeren();
		ausfuehren(slash("transcript", "suchen", m(FREMD), Attrappen.option("suche", OptionType.STRING, "ticket")));
		assertTrue(p.warteAuf("keinen Zugriff auf Tickets"), p.toString());
		assertFalse(p.enthaelt("ticket-0001"), "keine Treffer an Unberechtigte: " + p);
	}

	@Test
	@DisplayName("suchen: Team sieht nur Tickets seiner Panels, Verwalter alle des Servers, nie die eines anderen Servers; auch Suche nach Nutzer-ID")
	void suchenSichtbarkeit() {
		final long anderesPanel = PanelDao.create(guildId, "anderes-panel");
		PanelDao.addRole(anderesPanel, "910000000000000002", "support");
		ticket(true); // slashpanel, ticket-0001
		TicketDao.create(guildId, anderesPanel, 1, neueId(), "ticket-geheim", FREMD);
		final String anderer = guildId + "-b";
		final long pid = PanelDao.create(anderer, "fremd");
		TicketDao.create(anderer, pid, 1, neueId(), "ticket-woanders", EROEFFNER);
		try {
			ausfuehren(slash("transcript", "suchen", m(TEAMLER), Attrappen.option("suche", OptionType.STRING, "ticket")));
			assertTrue(p.warteAuf("1 Treffer") && p.enthaelt("ticket-0001"), p.toString());
			assertFalse(p.enthaelt("ticket-geheim") || p.enthaelt("ticket-woanders"), p.toString());

			p.leeren();
			ausfuehren(slash("transcript", "suchen", m(VERWALTER), Attrappen.option("suche", OptionType.STRING, "ticket")));
			assertTrue(p.warteAuf("2 Treffer"), p.toString());
			assertTrue(p.enthaelt("ticket-0001") && p.enthaelt("ticket-geheim"), p.toString());
			assertFalse(p.enthaelt("ticket-woanders"), "Ticket eines anderen Servers: " + p);

			p.leeren();
			ausfuehren(slash("transcript", "suchen", m(VERWALTER), Attrappen.option("suche", OptionType.STRING, FREMD)));
			assertTrue(p.warteAuf("1 Treffer") && p.enthaelt("ticket-geheim"), p.toString());

			p.leeren();
			ausfuehren(slash("transcript", "suchen", m(VERWALTER), Attrappen.option("suche", OptionType.STRING, "zzzz")));
			assertTrue(p.warteAuf("Nichts gefunden"), p.toString());
		} finally {
			Database.update("DELETE FROM tickets WHERE guild_id = ?", anderer);
			Database.update("DELETE FROM panels WHERE guild_id = ?", anderer);
		}
	}

	@Test
	@DisplayName("Unbekannter Unterbefehl: Hinweis über den Hook")
	void unbekannt() {
		ausfuehren(slash("transcript", "gibtesnicht", m(TEAMLER)));
		assertTrue(p.warteAuf("Unbekannter Unterbefehl."), p.toString());
	}
}
