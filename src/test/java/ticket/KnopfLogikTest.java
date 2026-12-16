package ticket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import model.Ticket;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import ticket.Attrappen.Protokoll;
import transcript.TranscriptArchiver;
import transcript.TranscriptRecorder;

/**
 * Die Knöpfe unter und in einem Ticket ({@link TicketInteractions}):
 * Schließen, Wieder öffnen, Löschen, Transcript.
 *
 * Discord ist Attrappe ({@link Attrappen}), die Datenbank echt: Panel, Ticket
 * und Support-Rolle liegen unter einer erfundenen Server-ID und werden nach
 * jedem Test entfernt. Festgehalten wird, was sich aus dem Code ablesen lässt:
 * wer welchen Knopf drücken darf, die Reihenfolge Verlauf sichern → Kanal
 * löschen → Datenbank, dass langsame Arbeit erst nach der Quittung läuft, und
 * die Fehlerpfade.
 *
 * Nicht erfasst (bewusst): das Schreiben des Archiv-Posts in den Storage-Kanal
 * (braucht {@code Bot.jda()}, also echtes Discord – das deckt
 * {@code DiscordEndToEndTest}) und das Öffnen eines Tickets
 * ({@code TicketService.open} legt echte Kanäle an).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KnopfLogikTest {

	private static final String SUPPORT = "910000000000000001";
	private static final String EROEFFNER = "910000000000000010";
	private static final String TEAMLER = "910000000000000020";
	private static final String FREMD = "910000000000000030";
	private static final String ADMIN = "910000000000000040";

	private String guildId;
	private long panelId;
	private final TicketInteractions knoepfe = new TicketInteractions();

	private Protokoll p;
	private TextChannel kanal;
	private Guild guild;
	private int zaehler;

	@BeforeAll
	void datenbank() {
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		assumeTrue(dbUrl != null && !dbUrl.isBlank(), "TICKETBOT_DB_URL fehlt — uebersprungen");
		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();
	}

	@AfterAll
	void ende() {
		if (guildId != null) {
			aufraeumen();
		}
		TranscriptArchiver.setzeStorageFuerTests(null);
		Database.shutdown();
	}

	@BeforeEach
	void neuerServer() {
		ticket.TicketServiceTestZugang.umbenennungenAlleVergessen();
		guildId = "test-knoepfe-" + System.nanoTime();
		ticketZaehler = 0;
		panelId = PanelDao.create(guildId, "knoepfe");
		PanelDao.addRole(panelId, SUPPORT, "support");
		PanelDao.set(panelId, "log_channel_id", "log-" + guildId);
		p = new Protokoll();
		zaehler++;
		kanal = Attrappen.kanal(p, "ticketkanal", "kanal-" + guildId, "ticket-" + zaehler);
		guild = serverMit(kanal);
		// Ein Storage-Kanal als Attrappe: ohne ihn darf seit dem Review vom
		// 09.12.2026 kein Ticketkanal mehr fallen.
		storageAn();
	}

	private void storageAn() {
		final TextChannel storage = Attrappen.kanal(p, "storage", "storage-" + guildId, "ticket-storage");
		p.ergebnisse.put("storage.sendMessage", Attrappen.attrappe(net.dv8tion.jda.api.entities.Message.class,
				"archivpost", p, Map.of("getId", a -> "archivpost-" + guildId)));
		TranscriptArchiver.setzeStorageFuerTests(storage);
	}

	/** Eine Nachricht eines Menschen im Verlauf — sonst gäbe es nichts zu sichern. */
	private void menschSchrieb(long ticketId) {
		Database.update("INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, author_bot, "
				+ "content, sent_at) VALUES (?, ?, ?, 'mensch', false, 'Ich beschwere mich.', CURRENT_TIMESTAMP)",
				ticketId, "msg-" + ticketId, EROEFFNER);
	}

	@AfterEach
	void aufraeumen() {
		Database.update("DELETE FROM tickets WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM panel_roles WHERE panel_id IN (SELECT id FROM panels WHERE guild_id = ?)", guildId);
		Database.update("DELETE FROM panels WHERE guild_id = ?", guildId);
		// GuildConfigDao.get legt die Zeile beim ersten Lesen an; ohne dieses DELETE blieb
		// je Test eine "test-knoepfe-…"-Zeile in der echten Datenbank liegen (41 bis 16.12.2026).
		Database.update("DELETE FROM guild_config WHERE guild_id = ?", guildId);
	}

	private Guild serverMit(TextChannel ticketKanal) {
		final Map<String, TextChannel> kanaele = new HashMap<>();
		kanaele.put("log-" + guildId, Attrappen.kanal(p, "logkanal", "log-" + guildId, "log"));
		if (ticketKanal != null) {
			kanaele.put("kanal-" + guildId, ticketKanal);
		}
		return Attrappen.guild(p, guildId, kanaele);
	}

	private int ticketZaehler;

	private Ticket ticket(boolean offen) {
		// Das erste Ticket liegt im Kanal der Attrappe, weitere (nur in Fehlerpfad-Tests) in unbekannten.
		final String kanalId = "kanal-" + guildId + (ticketZaehler++ == 0 ? "" : "-" + ticketZaehler);
		final long id = TicketDao.create(guildId, panelId, 1, kanalId, "ticket-0001", EROEFFNER);
		if (!offen) {
			TicketDao.close(id, TEAMLER, null, "ticket-closed-0001");
		}
		return TicketDao.byId(id).orElseThrow();
	}

	private Member eroeffner() {
		return Attrappen.mitglied(p, EROEFFNER, List.of(), Set.of());
	}

	private Member fremder() {
		return Attrappen.mitglied(p, FREMD, List.of("irgendeine-rolle"), Set.of());
	}

	private Member team() {
		return Attrappen.mitglied(p, TEAMLER, List.of(SUPPORT), Set.of());
	}

	private Member admin() {
		return Attrappen.mitglied(p, ADMIN, List.of(), Set.of(Permission.ADMINISTRATOR));
	}

	private void druecke(String id, Member m) {
		knoepfe.onButtonInteraction(Attrappen.knopf(p, id, guild, m));
	}

	private Ticket.Status status(long id) {
		return TicketDao.byId(id).orElseThrow().status();
	}

	private void ausgabe() {
		// Bei Fehlschlag steht der Ablauf im Protokoll — hilft beim Lesen des Surefire-Berichts.
		System.out.println("--- Protokoll ---\n" + p);
	}

	// -----------------------------------------------------------------------
	// Schließen
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Schließen-Knopf fragt nur nach (ephemer, mit Ja/Abbrechen) und ändert nichts")
	void schliessenFragtNur() {
		final Ticket t = ticket(true);
		druecke(TicketInteractions.CLOSE_PREFIX + t.id(), eroeffner());

		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertTrue(p.enthaelt(TicketInteractions.CLOSE_CONFIRM_PREFIX + t.id()), p.toString());
		assertTrue(p.enthaelt(TicketInteractions.CLOSE_ABORT), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), "an Kanal darf noch nichts passieren");
		assertEquals(Ticket.Status.OPEN, status(t.id()));
	}

	@Test
	@DisplayName("Schließen bestätigt: erst Quittung, dann Arbeit; Kanal umbenannt, Datenbank zu, Log, Schließnachricht mit drei Knöpfen")
	void schliessenBestaetigt() {
		final Ticket t = ticket(true);
		p.quittungenHalten = true;
		druecke(TicketInteractions.CLOSE_CONFIRM_PREFIX + t.id(), eroeffner());

		// Vor der Quittung darf nichts Langsames laufen.
		p.beruhigen();
		assertTrue(p.enthaelt("ereignis.deferEdit.queue"), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), "vor der Quittung darf der Kanal nicht angefasst werden: " + p);
		assertEquals(Ticket.Status.OPEN, status(t.id()));

		p.freigeben();
		assertTrue(p.warteAuf("hook.editOriginal.queue"), p.toString());

		assertEquals(Ticket.Status.CLOSED, status(t.id()));
		assertEquals("ticket-closed-0001", TicketDao.byId(t.id()).orElseThrow().channelName());
		assertEquals(EROEFFNER, TicketDao.byId(t.id()).orElseThrow().closedBy());
		assertTrue(p.enthaelt("ticketkanal.getManager.setName([ticket-closed-0001])")
				|| p.enthaelt("ticketkanal.getManager.setName(ticket-closed-0001)"), p.toString());
		// Verlauf gesichert (Log-Eintrag im Panel-Log) vor der Schließnachricht im Kanal.
		final int log = p.index("logkanal.sendMessageEmbeds");
		final int notiz = p.index("ticketkanal.sendMessageEmbeds");
		assertTrue(log >= 0, p.toString());
		assertTrue(notiz > log, "Archiv/Log muss vor der Schließnachricht stehen: " + p);
		final String knoepfe = p.alle().stream().filter(z -> z.contains("ticketkanal.sendMessageEmbeds.setComponents"))
				.findFirst().orElse("");
		assertTrue(knoepfe.contains(TicketInteractions.TRANSCRIPT_PREFIX + t.id()), knoepfe);
		assertTrue(knoepfe.contains(TicketInteractions.REOPEN_PREFIX + t.id()), knoepfe);
		assertTrue(knoepfe.contains(TicketInteractions.DELETE_PREFIX + t.id()), knoepfe);
		assertTrue(p.index("ereignis.deferEdit.queue") < p.index("ticketkanal.getManager"), p.toString());
	}

	@Test
	@DisplayName("Schließen bei bereits geschlossenem oder unbekanntem Ticket: Hinweis, Kanal bleibt unberührt")
	void schliessenSchonZu() {
		final Ticket zu = ticket(false);
		druecke(TicketInteractions.CLOSE_CONFIRM_PREFIX + zu.id(), team());
		assertTrue(p.warteAuf("hook.editOriginal(Dieses Ticket ist bereits geschlossen."), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
		assertFalse(p.enthaelt("logkanal."), p.toString());

		final Protokoll vorher = p;
		p = new Protokoll();
		druecke(TicketInteractions.CLOSE_CONFIRM_PREFIX + "999999999999", team());
		assertTrue(p.warteAuf("Dieses Ticket ist bereits geschlossen."), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
		assertTrue(vorher != p);
	}

	@Test
	@DisplayName("Schließen: Panel gelöscht (panel_id leer) bricht ab, Ticket bleibt offen")
	void schliessenOhnePanel() {
		final Ticket t = ticket(true);
		Database.update("UPDATE tickets SET panel_id = NULL WHERE id = ?", t.id());
		druecke(TicketInteractions.CLOSE_CONFIRM_PREFIX + t.id(), team());
		assertTrue(p.warteAuf("Panel existiert nicht mehr"), p.toString());
		assertEquals(Ticket.Status.OPEN, status(t.id()));
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}

	@Test
	@DisplayName("Schließen: Discord-Fehler beim Umbenennen — Ticket bleibt offen, Fehlertext statt Hänger")
	void schliessenDiscordFehler() {
		final Ticket t = ticket(true);
		p.scheitern.add("ticketkanal.getManager");
		druecke(TicketInteractions.CLOSE_CONFIRM_PREFIX + t.id(), team());
		assertTrue(p.warteAuf("Das Schliessen ist fehlgeschlagen"), p.toString());
		assertEquals(Ticket.Status.OPEN, status(t.id()), "Datenbank darf nicht 'geschlossen' sagen, wenn der Kanal es nicht ist");
		assertFalse(p.enthaelt("logkanal."), "ohne Schließen kein Log-Eintrag");
	}

	@Test
	@DisplayName("Schließen: Kanal existiert nicht mehr — Ticket wird trotzdem geschlossen, keine Schließnachricht")
	void schliessenKanalWeg() {
		final Ticket t = ticket(true);
		guild = serverMit(null);
		druecke(TicketInteractions.CLOSE_CONFIRM_PREFIX + t.id(), team());
		assertTrue(p.warteAuf("Ticket geschlossen."), p.toString());
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}

	// -----------------------------------------------------------------------
	// Löschen: Rechte
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Löschen-Knopf: Eröffner und Fremde bekommen die Rückfrage nicht, nur das Team")
	void loeschenFrageRechte() {
		final Ticket t = ticket(false);
		for (final Member m : List.of(eroeffner(), fremder())) {
			p = new Protokoll();
			druecke(TicketInteractions.DELETE_PREFIX + t.id(), m);
			assertTrue(p.enthaelt("darf nur das Team"), p.toString());
			assertFalse(p.enthaelt(TicketInteractions.DELETE_CONFIRM_PREFIX), p.toString());
			assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		}
		for (final Member m : List.of(team(), admin(),
				Attrappen.mitglied(p, ADMIN, List.of(), Set.of(Permission.MANAGE_CHANNEL)))) {
			p = new Protokoll();
			druecke(TicketInteractions.DELETE_PREFIX + t.id(), m);
			assertTrue(p.enthaelt(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id()), p.toString());
			assertTrue(p.enthaelt("wirklich löschen?"), p.toString());
			assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		}
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
		assertFalse(p.enthaelt("ticketkanal."), "die Rückfrage darf nichts löschen");
	}

	@Test
	@DisplayName("Löschen-Knopf: unbekanntes oder unlesbares Ticket — 'gibt es nicht mehr'")
	void loeschenFrageUnbekannt() {
		druecke(TicketInteractions.DELETE_PREFIX + "999999999999", team());
		assertTrue(p.enthaelt("Dieses Ticket gibt es nicht mehr."), p.toString());
		p = new Protokoll();
		druecke(TicketInteractions.DELETE_PREFIX + "keine-zahl", team());
		assertTrue(p.enthaelt("Dieses Ticket gibt es nicht mehr."), p.toString());
	}

	@Test
	@DisplayName("Löschen bestätigt von Nicht-Team: zweite Prüfung greift, nichts wird gelöscht")
	void loeschenBestaetigtOhneRecht() {
		final Ticket t = ticket(false);
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), eroeffner());
		assertTrue(p.warteAuf("Dafür fehlt dir die Berechtigung."), p.toString());
		p.beruhigen();
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
		assertFalse(p.enthaelt("logkanal."), p.toString());
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
	}

	// -----------------------------------------------------------------------
	// Löschen: Ablauf
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Löschen: Quittung → Antwort → Verlauf gesichert (Log) → Kanal löschen → erst dann Datenbank 'deleted'")
	void loeschenReihenfolge() {
		final Ticket t = ticket(false);
		p.quittungenHalten = true;
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), team());
		p.beruhigen();
		assertFalse(p.enthaelt("ticketkanal."), "vor der Quittung nichts anfassen: " + p);
		assertEquals(Ticket.Status.CLOSED, status(t.id()));

		p.freigeben();
		assertTrue(p.warteBis(() -> status(t.id()) == Ticket.Status.DELETED), p.toString());

		final int antwort = p.index("hook.editOriginal(Verlauf wird gesichert");
		final int log = p.index("logkanal.sendMessageEmbeds");
		final int loeschen = p.index("ticketkanal.delete");
		assertTrue(antwort >= 0 && log >= 0 && loeschen >= 0, p.toString());
		assertTrue(antwort < log, "Antwort geht raus, bevor der Kanal fällt: " + p);
		assertTrue(log < loeschen, "Verlauf (Log-Eintrag) muss VOR dem Löschen des Kanals stehen: " + p);
		assertTrue(p.index("ereignis.deferEdit.queue") < log, p.toString());
		assertTrue(p.enthaelt("Ticket gelöscht"), "Log-Eintrag des Löschens: " + p);
	}

	@Test
	@DisplayName("Löschen eines noch offenen Tickets: erst geschlossen, Verlauf gesichert, dann Kanal weg")
	void loeschenOffenesTicket() {
		final Ticket t = ticket(true);
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), admin());
		assertTrue(p.warteBis(() -> status(t.id()) == Ticket.Status.DELETED), p.toString());
		assertTrue(p.index("logkanal.sendMessageEmbeds") < p.index("ticketkanal.delete"), p.toString());
		assertEquals("vor dem Löschen geschlossen", TicketDao.byId(t.id()).orElseThrow().closeReason());
		// Ein offenes Ticket wird nur in der DB geschlossen, nicht umbenannt/verschoben.
		assertFalse(p.enthaelt("ticketkanal.getManager"), p.toString());
	}

	@Test
	@DisplayName("Löschen: scheitert Discord beim Kanal-Löschen, bleibt die Datenbank bei 'geschlossen' (nicht 'deleted')")
	void loeschenDiscordFehler() {
		final Ticket t = ticket(false);
		p.scheitern.add("ticketkanal.delete");
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), team());
		assertTrue(p.warteAuf("Das Löschen ist fehlgeschlagen"), p.toString());
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
		assertTrue(p.enthaelt("logkanal.sendMessageEmbeds"), "Verlauf wurde vorher gesichert: " + p);
	}

	@Test
	@DisplayName("Löschen: Kanal schon weg — Verlauf wird gesichert, Ticket als gelöscht vermerkt, kein Löschaufruf")
	void loeschenKanalSchonWeg() {
		final Ticket t = ticket(false);
		guild = serverMit(null);
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), team());
		assertTrue(p.warteBis(() -> status(t.id()) == Ticket.Status.DELETED), p.toString());
		assertTrue(p.enthaelt("logkanal.sendMessageEmbeds"), p.toString());
		assertFalse(p.enthaelt("ticketkanal.delete"), p.toString());
	}

	// -----------------------------------------------------------------------
	// Review 09.12.2026: kein Kanal fällt ohne Archiv im Storage
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Review: Löschen schreibt den Archiv-Post in den Storage, BEVOR der Kanal fällt")
	void loeschenArchivVorKanal() {
		final Ticket t = ticket(false);
		menschSchrieb(t.id());
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), team());
		assertTrue(p.warteBis(() -> status(t.id()) == Ticket.Status.DELETED), p.toString());
		final int archiv = p.index("storage.sendMessage.complete");
		assertTrue(archiv >= 0, "kein Archiv-Post im Storage: " + p);
		assertTrue(archiv < p.index("ticketkanal.delete"), p.toString());
		assertTrue(TranscriptArchiver.istArchiviert(t.id()));
	}

	@Test
	@DisplayName("Review: scheitert der Archiv-Upload, bleibt der Kanal stehen und das Ticket unverändert")
	void loeschenArchivScheitert() {
		final Ticket t = ticket(false);
		menschSchrieb(t.id());
		p.scheitern.add("storage.sendMessage");
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), team());
		ausgabe();
		assertTrue(p.warteAuf("Das Löschen ist fehlgeschlagen"), p.toString());
		assertFalse(p.enthaelt("ticketkanal.delete"), "Kanal fiel ohne Archiv: " + p);
		assertFalse(p.enthaelt("Ticket gelöscht"), "Log behauptet ein Löschen, das nicht stattfand: " + p);
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
	}

	@Test
	@DisplayName("Review: ohne erreichbaren Storage-Kanal fällt kein Kanal, ein offenes Ticket bleibt offen")
	void loeschenOhneStorage() {
		final Ticket t = ticket(true);
		menschSchrieb(t.id());
		TranscriptArchiver.setzeStorageFuerTests(null);
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), admin());
		assertTrue(p.warteAuf("Das Löschen ist fehlgeschlagen"), p.toString());
		assertFalse(p.enthaelt("ticketkanal.delete"), "Kanal fiel ohne Archiv: " + p);
		assertEquals(Ticket.Status.OPEN, status(t.id()), "Gescheitertes Löschen darf nichts umstellen");
	}

	@Test
	@DisplayName("Review: Löschen wartet, bis laufende Anhang-Spiegelungen fertig sind")
	void loeschenWartetAufSpiegel() {
		final Ticket t = ticket(false);
		menschSchrieb(t.id());
		TranscriptRecorder.spiegelBeginnt(t.id());
		try {
			druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), team());
			p.beruhigen();
			p.beruhigen();
			assertFalse(p.enthaelt("storage.sendMessage"), "Archiv vor dem Anhang: " + p);
			assertFalse(p.enthaelt("ticketkanal.delete"), "Kanal fiel, während der Anhang noch lief: " + p);
		} finally {
			TranscriptRecorder.spiegelEndet(t.id());
		}
		assertTrue(p.warteBis(() -> status(t.id()) == Ticket.Status.DELETED), p.toString());
		assertTrue(p.index("storage.sendMessage") < p.index("ticketkanal.delete"), p.toString());
	}

	@Test
	@DisplayName("Review: Doppelklick auf „Ja, löschen“ archiviert und löscht nur einmal")
	void loeschenDoppelklick() {
		final Ticket t = ticket(false);
		menschSchrieb(t.id());
		final Member wer = team();
		final Thread zweiter = new Thread(() -> druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), wer));
		zweiter.start();
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), wer);
		assertTrue(p.warteBis(() -> status(t.id()) == Ticket.Status.DELETED), p.toString());
		assertTrue(p.warteAuf("bereits gelöscht"), p.toString());
		assertEquals(1, p.alle().stream().filter(z -> z.startsWith("ticketkanal.delete(")).count(), p.toString());
		assertEquals(1, p.alle().stream().filter(z -> z.startsWith("storage.sendMessage(")).count(), p.toString());
		assertEquals(1, p.alle().stream().filter(z -> z.startsWith("logkanal.sendMessageEmbeds(")).count(),
				p.toString());
	}

	@Test
	@DisplayName("Review: ein Error im Arbeitsthread (vor dem eigentlichen try) bekommt trotzdem eine Antwort")
	void errorImThreadAntwortetTrotzdem() {
		final Ticket t = ticket(false);
		// Ein Mitglied, dessen Rechteabfrage mit einem Error scheitert — so wie
		// ein NoClassDefFoundError nach einem Jar-Tausch.
		final Member kaputt = Attrappen.attrappe(Member.class, "mitglied", p, Map.of(
				"getId", a -> TEAMLER,
				"isOwner", a -> {
					throw new NoClassDefFoundError("simuliert");
				}));
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id(), kaputt);
		assertTrue(p.warteAuf("hook.editOriginal(" + util.Hintergrund.FEHLERTEXT), p.toString());
		assertFalse(p.enthaelt("ticketkanal.delete"), p.toString());
	}

	@Test
	@DisplayName("Löschen bestätigt für unbekanntes Ticket: Hinweis, nichts passiert")
	void loeschenBestaetigtUnbekannt() {
		druecke(TicketInteractions.DELETE_CONFIRM_PREFIX + "999999999999", team());
		assertTrue(p.warteAuf("Dieses Ticket gibt es nicht mehr."), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}

	// -----------------------------------------------------------------------
	// Wieder öffnen
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Wieder öffnen: Eröffner und Fremde abgewiesen, Ticket bleibt geschlossen")
	void wiederOeffnenOhneRecht() {
		final Ticket t = ticket(false);
		for (final Member m : List.of(eroeffner(), fremder())) {
			p = new Protokoll();
			druecke(TicketInteractions.REOPEN_PREFIX + t.id(), m);
			assertTrue(p.warteAuf("darf nur das Team"), p.toString());
			assertFalse(p.enthaelt("ticketkanal."), p.toString());
			assertEquals(Ticket.Status.CLOSED, status(t.id()));
		}
	}

	@Test
	@DisplayName("Wieder öffnen durch das Team: Kanal umbenannt, Datenbank offen, Knöpfe der Schließnachricht entfernt, nach der Quittung")
	void wiederOeffnenTeam() {
		final Ticket t = ticket(false);
		p.quittungenHalten = true;
		druecke(TicketInteractions.REOPEN_PREFIX + t.id(), team());
		p.beruhigen();
		assertFalse(p.enthaelt("ticketkanal."), "vor der Quittung nichts anfassen: " + p);
		assertEquals(Ticket.Status.CLOSED, status(t.id()));

		p.freigeben();
		assertTrue(p.warteAuf("Ticket wieder geöffnet."), p.toString());
		assertEquals(Ticket.Status.OPEN, status(t.id()));
		assertEquals("ticket-0001", TicketDao.byId(t.id()).orElseThrow().channelName());
		assertTrue(p.enthaelt("ticketkanal.getManager.setName"), p.toString());
		assertTrue(p.enthaelt("nachricht.editMessageComponents([])"), "Löschknopf muss verschwinden: " + p);
	}

	@Test
	@DisplayName("Wieder öffnen: bereits offen, unbekannt, ohne Panel, Discord-Fehler")
	void wiederOeffnenFehlerpfade() {
		final Ticket offen = ticket(true);
		druecke(TicketInteractions.REOPEN_PREFIX + offen.id(), team());
		assertTrue(p.warteAuf("bereits offen"), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());

		p = new Protokoll();
		druecke(TicketInteractions.REOPEN_PREFIX + "999999999999", team());
		assertTrue(p.warteAuf("Dieses Ticket gibt es nicht mehr."), p.toString());

		final Ticket zu = ticket(false);
		Database.update("UPDATE tickets SET panel_id = NULL WHERE id = ?", zu.id());
		p = new Protokoll();
		druecke(TicketInteractions.REOPEN_PREFIX + zu.id(), admin());
		assertTrue(p.warteAuf("Panel gibt es nicht mehr"), p.toString());
		assertEquals(Ticket.Status.CLOSED, status(zu.id()));
	}

	@Test
	@DisplayName("Wieder öffnen: Discord-Fehler lässt das Ticket geschlossen und meldet es")
	void wiederOeffnenDiscordFehler() {
		final Ticket t = ticket(false);
		p.scheitern.add("ticketkanal.getManager");
		druecke(TicketInteractions.REOPEN_PREFIX + t.id(), team());
		assertTrue(p.warteAuf("Wiedereröffnen fehlgeschlagen"), p.toString());
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
	}

	// -----------------------------------------------------------------------
	// Transcript
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Transcript-Knopf: Eröffner bekommt die Datei, ein Fremder nur 'kein Ticket gefunden', unbekannte ID 'gibt es nicht mehr'")
	void transcript() {
		final Ticket t = ticket(false);
		druecke(TicketInteractions.TRANSCRIPT_PREFIX + t.id(), eroeffner());
		assertTrue(p.warteAuf("hook.editOriginalEmbeds.queue"), p.toString());
		assertTrue(p.enthaelt("hook.editOriginalEmbeds([Embed[Transcript " + t.channelName()), p.toString());
		assertTrue(p.enthaelt("setFiles"), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), "Transcript nur für den Klickenden: " + p);

		p = new Protokoll();
		druecke(TicketInteractions.TRANSCRIPT_PREFIX + t.id(), fremder());
		assertTrue(p.warteAuf("Kein Ticket mit dieser ID gefunden."), p.toString());
		assertFalse(p.enthaelt("setFiles"), p.toString());

		p = new Protokoll();
		druecke(TicketInteractions.TRANSCRIPT_PREFIX + "999999999999", eroeffner());
		assertTrue(p.warteAuf("Dieses Ticket gibt es nicht mehr."), p.toString());
	}

	// -----------------------------------------------------------------------
	// Allgemein
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Knopf ohne Server oder Mitglied (aus einer DM): keine Antwort, keine Arbeit")
	void ohneServer() {
		final Ticket t = ticket(false);
		for (final String prefix : List.of(TicketInteractions.CLOSE_CONFIRM_PREFIX, TicketInteractions.DELETE_PREFIX,
				TicketInteractions.DELETE_CONFIRM_PREFIX, TicketInteractions.REOPEN_PREFIX,
				TicketInteractions.TRANSCRIPT_PREFIX)) {
			knoepfe.onButtonInteraction(Attrappen.knopf(p, prefix + t.id(), null, null));
		}
		p.beruhigen();
		assertEquals("", p.toString(), "ohne Server darf nichts protokolliert werden: " + p);
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
	}

	@Test
	@DisplayName("Fremde Komponenten-ID wird ignoriert")
	void fremdeId() {
		druecke("irgendwas:anderes", team());
		assertEquals("", p.toString());
	}

	@Test
	@DisplayName("Öffnen-Knopf für ein gelöschtes Panel: Quittung, dann 'existiert nicht mehr'")
	void oeffnenUnbekanntesPanel() {
		druecke(panel.MenuRenderer.OPEN_PREFIX + "999999999999", fremder());
		assertTrue(p.warteAuf("Dieser Ticket-Typ existiert nicht mehr."), p.toString());
	}

	// -----------------------------------------------------------------------
	// Lauf tbrobust (10.12.2026): Umbenennen-Grenze, Nachziehen, Doppelklick
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Wieder öffnen eines schon offenen Tickets (Doppelklick): kein Discord-Aufruf, nichts geändert")
	void wiederOeffnenDoppelt() {
		final Ticket t = ticket(true);
		TicketService.reopen(guild, t, PanelDao.byId(panelId).orElseThrow());
		assertFalse(p.enthaelt("ticketkanal.getManager"), p.toString());
		assertFalse(p.enthaelt("ticketkanal.upsertPermissionOverride"), p.toString());
		assertEquals(Ticket.Status.OPEN, status(t.id()));
	}

	@Test
	@DisplayName("Schon zwei Namensänderungen in 10 min: Schließen benennt nicht um, Status und Name in der DB stimmen")
	void schliessenOhneUmbenennenImLimit() {
		final Ticket t = ticket(true);
		TicketService.umbenennungVermerken(kanal.getId());
		TicketService.umbenennungVermerken(kanal.getId());
		assertTrue(TicketService.umbenennenMoeglichIn(kanal.getId()) > 590_000);
		assertTrue(TicketService.close(guild, t, PanelDao.byId(panelId).orElseThrow(), TEAMLER, null));
		assertFalse(p.enthaelt("ticketkanal.getManager.setName"), p.toString());
		assertEquals(Ticket.Status.CLOSED, status(t.id()));
		assertEquals("ticket-closed-0001", TicketDao.byId(t.id()).orElseThrow().channelName());
	}

	@Test
	@DisplayName("Nachziehen liest den Stand erst jetzt: Name und Kategorie folgen dem aktuellen Status")
	void nachziehenNachAktuellemStand() {
		final Ticket t = ticket(false);   // DB: geschlossen, "ticket-closed-0001"; Attrappe heißt noch anders
		assertTrue(TicketService.nachziehen(guild, t.id(), TicketService.NACHZIEHEN_HOECHSTENS));
		assertTrue(p.enthaelt("ticketkanal.getManager.setName(ticket-closed-0001)"), p.toString());
		// Und fuer ein geloeschtes Ticket gar nichts mehr.
		p.leeren();
		TicketDao.markDeleted(t.id());
		assertTrue(TicketService.nachziehen(guild, t.id(), TicketService.NACHZIEHEN_HOECHSTENS));
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}
}
