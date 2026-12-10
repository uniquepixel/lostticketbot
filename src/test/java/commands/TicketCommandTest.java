package commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import db.Database;
import db.TicketDao;
import model.Ticket;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import ticket.Attrappen;
import ticket.TicketInteractions;

/**
 * {@link TicketCommand}: die Befehle {@code /ticket …} innerhalb eines
 * Ticketkanals. Discord ist Attrappe, die Datenbank echt (erfundene Server-ID).
 *
 * Zu {@code beanspruchen}, {@code freigeben}, {@code hinzufuegen},
 * {@code entfernen} und {@code umbenennen} steht hier absichtlich nichts über
 * „wer darf das“: dazu liegt ein Entwurf (Zweig {@code entwurf/ticket-rechte}),
 * der die Rechte ändern soll. Getestet wird dort nur, was von den Rechten
 * unabhängig ist (Fehlerpfade, Wirkung, Reihenfolge).
 */
class TicketCommandTest extends SlashBasis {

	private final TicketCommand befehl = new TicketCommand();

	private void ausfuehren(SlashCommandInteractionEvent e) {
		befehl.onSlashCommandInteraction(e);
	}

	private Ticket neu(long id) {
		return TicketDao.byId(id).orElseThrow();
	}

	// -----------------------------------------------------------------------
	// Außerhalb eines Ticketkanals
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("Außerhalb eines Ticketkanals: jeder Unterbefehl antwortet nur ephemer „kein Ticketkanal“ und ändert nichts")
	void keinTicketKanal() {
		final Ticket t = ticket(true);
		final TextChannel anderer = Attrappen.kanalUnion(p, "anderer", neueId(), "allgemein");
		for (final String unter : List.of("beanspruchen", "freigeben", "hinzufuegen", "entfernen", "umbenennen",
				"wiedereroeffnen", "loeschen", "info")) {
			p.leeren();
			final Member team = m(TEAMLER);
			ausfuehren(Attrappen.slash(p, "ticket", unter,
					List.of(Attrappen.option("user", OptionType.USER, m(FREMD).getUser()),
							Attrappen.option("name", OptionType.STRING, "neu")),
					guild, team, anderer));
			assertTrue(p.enthaelt("Das hier ist kein Ticketkanal."), unter + ": " + p);
			assertTrue(p.enthaelt("setEphemeral(true)"), unter + ": " + p);
			assertFalse(p.enthaelt("anderer.") || p.enthaelt("ticketkanal."), unter + ": kein Kanalzugriff\n" + p);
			assertFalse(p.enthaelt("guild.retrieveMember"), unter + ": " + p);
		}
		final Ticket danach = neu(t.id());
		assertNull(danach.claimedBy());
		assertEquals(Ticket.Status.OPEN, danach.status());
		assertEquals("ticket-0001", danach.channelName());
		assertTrue(TicketDao.members(t.id()).isEmpty());
	}

	@Test
	@DisplayName("Aus einer DM oder mit fremdem Befehlsnamen: Handler bleibt stumm, es wird nichts berührt")
	void dmUndFremderBefehl() {
		ticket(true);
		ausfuehren(Attrappen.slash(p, "ticket", "info", List.of(), null, m(TEAMLER), ticketKanal));
		ausfuehren(slash("panel", "info", m(TEAMLER)));
		assertTrue(p.alle().isEmpty(), "weder Antwort noch Kanalzugriff erwartet: " + p);
	}

	@Test
	@DisplayName("Unbekannter Unterbefehl in einem Ticketkanal: Hinweis, ephemer, nichts verändert")
	void unbekannterUnterbefehl() {
		final Ticket t = ticket(true);
		ausfuehren(slash("ticket", "gibtesnicht", m(TEAMLER)));
		assertTrue(p.enthaelt("Unbekannter Unterbefehl."), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertEquals(Ticket.Status.OPEN, neu(t.id()).status());
	}

	// -----------------------------------------------------------------------
	// info
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("info: nur ephemer, zeigt Panel, Nummer, Eröffner, Betreuer, Status — schreibt nichts")
	void info() {
		final Ticket t = ticket(true);
		TicketDao.setClaim(t.id(), TEAMLER);
		TicketDao.addMember(t.id(), FREMD, TEAMLER);
		ausfuehren(slash("ticket", "info", m(FREMD)));
		final String z = p.alle().stream().filter(s -> s.contains("Embed[")).findFirst().orElse("");
		assertTrue(z.contains("Ticket ticket-0001"), z);
		assertTrue(z.contains("**Panel:** slashpanel"), z);
		assertTrue(z.contains("**Nummer:** 1"), z);
		assertTrue(z.contains("<@" + EROEFFNER + ">"), z);
		assertTrue(z.contains("**Betreut von:** <@" + TEAMLER + ">"), z);
		assertTrue(z.contains("**Status:** open"), z);
		assertTrue(z.contains("<@" + FREMD + ">"), z);
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
		assertEquals(TEAMLER, neu(t.id()).claimedBy());
	}

	@Test
	@DisplayName("info: Ticket ohne Panel (Panel gelöscht, panel_id leer) und ohne Betreuer — „—“/„niemand“ statt Fehler")
	void infoOhnePanel() {
		final Ticket t = ticket(true);
		Database.update("DELETE FROM panels WHERE id = ?", panelId);
		ausfuehren(slash("ticket", "info", m(TEAMLER)));
		final String z = p.alle().stream().filter(s -> s.contains("Embed[")).findFirst().orElse("");
		assertTrue(z.contains("**Panel:** —"), z);
		assertTrue(z.contains("**Betreut von:** niemand"), z);
		assertEquals(t.id(), neu(t.id()).id());
	}

	// -----------------------------------------------------------------------
	// beanspruchen / freigeben (nur Wirkung und Fehlerpfade)
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("beanspruchen: trägt den Betreuer ein und antwortet sichtbar für alle im Ticket (nicht ephemer)")
	void beanspruchenWirkung() {
		final Ticket t = ticket(true);
		ausfuehren(slash("ticket", "beanspruchen", m(TEAMLER)));
		assertEquals(TEAMLER, neu(t.id()).claimedBy());
		assertTrue(p.enthaelt("kümmert sich um dieses Ticket"), p.toString());
		assertFalse(p.enthaelt("setEphemeral"), "die Übernahme soll für alle sichtbar sein: " + p);
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}

	@Test
	@DisplayName("beanspruchen bei schon betreutem Ticket: Fehler, der erste Betreuer bleibt")
	void beanspruchenDoppelt() {
		final Ticket t = ticket(true);
		TicketDao.setClaim(t.id(), TEAMLER);
		ausfuehren(slash("ticket", "beanspruchen", m(ADMIN)));
		assertTrue(p.enthaelt("betreut bereits <@" + TEAMLER + ">"), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertEquals(TEAMLER, neu(t.id()).claimedBy());
	}

	@Test
	@DisplayName("freigeben: ohne Betreuer Fehler; mit Betreuer wird die Betreuung gelöscht")
	void freigeben() {
		final Ticket t = ticket(true);
		ausfuehren(slash("ticket", "freigeben", m(TEAMLER)));
		assertTrue(p.enthaelt("betreut niemand"), p.toString());

		TicketDao.setClaim(t.id(), TEAMLER);
		p.leeren();
		ausfuehren(slash("ticket", "freigeben", m(TEAMLER)));
		assertNull(neu(t.id()).claimedBy());
		assertTrue(p.enthaelt("wieder frei"), p.toString());
	}

	// -----------------------------------------------------------------------
	// hinzufuegen / entfernen (nur Reihenfolge, Wirkung und Fehlerpfade)
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("hinzufuegen: vor der Quittung wird weder Mitglied geholt noch der Kanal angefasst; danach Rechte gesetzt und Datenbank geschrieben")
	void hinzufuegenReihenfolge() {
		final Ticket t = ticket(true);
		final Member gast = m(FREMD);
		p.ergebnisse.put("guild.retrieveMember", gast);
		p.ergebnisse.put("ticketkanal.upsertPermissionOverride", Attrappen.OHNE_WERT);
		p.quittungenHalten = true;

		ausfuehren(slash("ticket", "hinzufuegen", m(TEAMLER),
				Attrappen.option("user", OptionType.USER, gast.getUser())));

		assertTrue(p.enthaelt("ereignis.deferReply.queue"), p.toString());
		assertFalse(p.enthaelt("guild.retrieveMember"), "vor der Quittung nichts Langsames: " + p);
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
		assertTrue(TicketDao.members(t.id()).isEmpty());

		p.freigeben();
		assertTrue(p.enthaelt("guild.retrieveMember"), p.toString());
		assertTrue(p.enthaelt("ticketkanal.upsertPermissionOverride"), p.toString());
		assertTrue(p.enthaelt("hook.editOriginalEmbeds([Embed[null | <@" + FREMD + "> wurde hinzugefügt."), p.toString());
		assertEquals(List.of(FREMD), TicketDao.members(t.id()));
	}

	@Test
	@DisplayName("hinzufuegen: Person nicht auf dem Server — Hinweis, Kanal unberührt, kein Datenbankeintrag")
	void hinzufuegenNichtAufServer() {
		final Ticket t = ticket(true);
		p.scheitern.add("guild.retrieveMember");
		ausfuehren(slash("ticket", "hinzufuegen", m(TEAMLER),
				Attrappen.option("user", OptionType.USER, m(FREMD).getUser())));
		assertTrue(p.enthaelt("Diese Person ist nicht auf dem Server.]#FEHLER"), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
		assertTrue(TicketDao.members(t.id()).isEmpty());
	}

	@Test
	@DisplayName("hinzufuegen: Discord lehnt die Rechte ab — Fehlertext, kein Datenbankeintrag (kein halber Zustand)")
	void hinzufuegenDiscordFehler() {
		final Ticket t = ticket(true);
		p.ergebnisse.put("guild.retrieveMember", m(FREMD));
		p.scheitern.add("ticketkanal.upsertPermissionOverride");
		ausfuehren(slash("ticket", "hinzufuegen", m(TEAMLER),
				Attrappen.option("user", OptionType.USER, m(FREMD).getUser())));
		assertTrue(p.enthaelt("Zugriff konnte nicht gesetzt werden"), p.toString());
		assertTrue(TicketDao.members(t.id()).isEmpty(), "kein Eintrag ohne echtes Recht im Kanal");
	}

	@Test
	@DisplayName("entfernen: den Eröffner kann niemand aus seinem Ticket nehmen — sofort ephemer abgewiesen, ohne Discord-Zugriff")
	void entfernenEroeffner() {
		ticket(true);
		ausfuehren(slash("ticket", "entfernen", m(ADMIN),
				Attrappen.option("user", OptionType.USER, m(EROEFFNER).getUser())));
		assertTrue(p.enthaelt("Den Eröffner kann man nicht aus seinem eigenen Ticket entfernen."), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertFalse(p.enthaelt("ereignis.deferReply.queue(c"), "keine Quittung mit Folgearbeit: " + p);
		assertFalse(p.enthaelt("ticketkanal.") || p.enthaelt("guild.retrieveMember"), p.toString());
	}

	@Test
	@DisplayName("entfernen: Wirkung — Zugriff entzogen, Datenbankeintrag weg; bei Discord-Fehler bleibt der Eintrag")
	void entfernenWirkung() {
		final Ticket t = ticket(true);
		TicketDao.addMember(t.id(), FREMD, TEAMLER);
		p.ergebnisse.put("guild.retrieveMember", m(FREMD));
		p.ergebnisse.put("ticketkanal.getManager", Attrappen.OHNE_WERT);
		p.scheitern.add("ticketkanal.getManager");
		ausfuehren(slash("ticket", "entfernen", m(TEAMLER),
				Attrappen.option("user", OptionType.USER, m(FREMD).getUser())));
		assertTrue(p.enthaelt("Zugriff konnte nicht entzogen werden"), p.toString());
		assertEquals(List.of(FREMD), TicketDao.members(t.id()), "Datenbank darf nicht „weg“ sagen, wenn der Kanal es nicht ist");

		p.leeren();
		p.ergebnisse.put("guild.retrieveMember", m(FREMD));
		p.ergebnisse.put("ticketkanal.getManager", Attrappen.OHNE_WERT);
		ausfuehren(slash("ticket", "entfernen", m(TEAMLER),
				Attrappen.option("user", OptionType.USER, m(FREMD).getUser())));
		assertTrue(p.enthaelt("ticketkanal.getManager.removePermissionOverride"), p.toString());
		assertTrue(p.enthaelt("wurde entfernt."), p.toString());
		assertTrue(TicketDao.members(t.id()).isEmpty());
	}

	// -----------------------------------------------------------------------
	// umbenennen
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("umbenennen: Name wird nach Discords Regeln bereinigt, erst nach der Quittung geändert, Datenbank folgt dem Kanal")
	void umbenennen() {
		final Ticket t = ticket(true);
		p.ergebnisse.put("ticketkanal.getManager", Attrappen.OHNE_WERT);
		p.quittungenHalten = true;
		ausfuehren(slash("ticket", "umbenennen", m(TEAMLER),
				Attrappen.option("name", OptionType.STRING, "Mein Neuer_Name")));
		assertFalse(p.enthaelt("ticketkanal."), "vor der Quittung nichts am Kanal: " + p);
		assertEquals("ticket-0001", neu(t.id()).channelName());

		p.freigeben();
		// Seit tbrobust im eigenen Faden (mit Frist gegen Discords Namens-Ratenlimit).
		assertTrue(p.warteAuf("Discord erlaubt keine Großbuchstaben"), p.toString());
		assertTrue(p.enthaelt("ticketkanal.getManager.setName(mein-neuer-name)"), p.toString());
		assertEquals("mein-neuer-name", neu(t.id()).channelName());
		assertTrue(p.enthaelt("Discord erlaubt keine Großbuchstaben"), p.toString());
	}

	@Test
	@DisplayName("umbenennen: Discord-Fehler — alter Name bleibt in der Datenbank, Fehlertext")
	void umbenennenDiscordFehler() {
		final Ticket t = ticket(true);
		p.ergebnisse.put("ticketkanal.getManager", Attrappen.OHNE_WERT);
		p.scheitern.add("ticketkanal.getManager");
		ausfuehren(slash("ticket", "umbenennen", m(TEAMLER),
				Attrappen.option("name", OptionType.STRING, "neu")));
		assertTrue(p.warteAuf("Umbenennen fehlgeschlagen"), p.toString());
		assertEquals("ticket-0001", neu(t.id()).channelName());
	}

	// -----------------------------------------------------------------------
	// löschen: Rechte
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("loeschen: Eröffner, Fremde und Aufrufe ohne Mitglied werden abgewiesen — keine Rückfrage, nichts geändert, kein Kanalzugriff")
	void loeschenAbgewiesen() {
		final Ticket t = ticket(false);
		final Member[] abgewiesene = { m(EROEFFNER), m(FREMD), null };
		for (final Member wer : abgewiesene) {
			p.leeren();
			ausfuehren(slash("ticket", "loeschen", wer));
			final String name = wer == null ? "ohne Mitglied" : wer.getId();
			assertTrue(p.enthaelt("Tickets löschen darf nur das Team dieses Bereichs."), name + ": " + p);
			assertTrue(p.enthaelt("setEphemeral(true)"), name + ": " + p);
			assertFalse(p.enthaelt(TicketInteractions.DELETE_CONFIRM_PREFIX), name + ": keine Bestätigung anbieten\n" + p);
			assertFalse(p.enthaelt("ticketkanal."), name + ": " + p);
			assertEquals(Ticket.Status.CLOSED, neu(t.id()).status(), name);
		}
	}

	@Test
	@DisplayName("loeschen: Team der Panels, Server-Verwalter und Administrator bekommen die ephemere Rückfrage mit Ja/Abbrechen — gelöscht wird hier noch nichts")
	void loeschenRueckfrage() {
		final Ticket t = ticket(false);
		for (final String id : List.of(TEAMLER, VERWALTER, ADMIN)) {
			p.leeren();
			ausfuehren(slash("ticket", "loeschen", m(id)));
			assertTrue(p.enthaelt("wirklich löschen?"), id + ": " + p);
			assertTrue(p.enthaelt("setEphemeral(true)"), id + ": " + p);
			assertTrue(p.enthaelt(TicketInteractions.DELETE_CONFIRM_PREFIX + t.id()), id + ": " + p);
			assertTrue(p.enthaelt(TicketInteractions.CLOSE_ABORT), id + ": " + p);
			assertFalse(p.enthaelt("ticketkanal.") || p.enthaelt("logkanal."), id + ": " + p);
			assertEquals(Ticket.Status.CLOSED, neu(t.id()).status(), id);
		}
	}

	@Test
	@DisplayName("loeschen: Team eines anderen Panels darf nicht (Support-Rolle gilt je Panel)")
	void loeschenAndereSupportRolle() {
		final Ticket t = ticket(false);
		final String andereRolle = "910000000000000099";
		mitglieder.put("fremdteam", Attrappen.mitglied(p, "910000000000000077", List.of(andereRolle), java.util.Set.of()));
		ausfuehren(slash("ticket", "loeschen", m("fremdteam")));
		assertTrue(p.enthaelt("Tickets löschen darf nur das Team"), p.toString());
		assertEquals(Ticket.Status.CLOSED, neu(t.id()).status());
	}

	@Test
	@DisplayName("loeschen: Ticket ohne Panel — nur Verwalter/Admin dürfen, Support-Rolle zählt nicht mehr")
	void loeschenOhnePanel() {
		final Ticket t = ticket(false);
		Database.update("UPDATE tickets SET panel_id = NULL WHERE id = ?", t.id());
		ausfuehren(slash("ticket", "loeschen", m(TEAMLER)));
		assertTrue(p.enthaelt("Tickets löschen darf nur das Team"), p.toString());

		p.leeren();
		ausfuehren(slash("ticket", "loeschen", m(ADMIN)));
		assertTrue(p.enthaelt("wirklich löschen?"), p.toString());
	}

	// -----------------------------------------------------------------------
	// wiedereröffnen
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("wiedereroeffnen: Eröffner und Fremde werden abgewiesen — Ticket bleibt geschlossen, Kanal unberührt")
	void wiedereroeffnenAbgewiesen() {
		final Ticket t = ticket(false);
		for (final Member wer : new Member[] { m(EROEFFNER), m(FREMD), null }) {
			p.leeren();
			ausfuehren(slash("ticket", "wiedereroeffnen", wer));
			assertTrue(p.enthaelt("Tickets wieder öffnen darf nur das Team dieses Bereichs."), p.toString());
			assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
			assertFalse(p.enthaelt("ticketkanal."), p.toString());
			assertEquals(Ticket.Status.CLOSED, neu(t.id()).status());
		}
	}

	@Test
	@DisplayName("wiedereroeffnen: schon offenes Ticket und Panel gelöscht werden sauber gemeldet, nichts geändert")
	void wiedereroeffnenFehlerpfade() {
		final Ticket offen = ticket(true);
		ausfuehren(slash("ticket", "wiedereroeffnen", m(TEAMLER)));
		assertTrue(p.enthaelt("Dieses Ticket ist bereits offen."), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
		TicketDao.close(offen.id(), TEAMLER, null, "ticket-closed-0001");

		Database.update("UPDATE tickets SET panel_id = NULL WHERE id = ?", offen.id());
		p.leeren();
		ausfuehren(slash("ticket", "wiedereroeffnen", m(ADMIN)));
		assertTrue(p.enthaelt("Das zugehörige Panel gibt es nicht mehr."), p.toString());
		assertEquals(Ticket.Status.CLOSED, neu(offen.id()).status());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}

	@Test
	@DisplayName("wiedereroeffnen durch das Team: erst Quittung, dann Kanal umbenannt und Datenbank offen, Antwort „wieder geöffnet“")
	void wiedereroeffnenWirkung() {
		final Ticket t = ticket(false);
		p.quittungenHalten = true;
		ausfuehren(slash("ticket", "wiedereroeffnen", m(TEAMLER)));
		p.beruhigen();
		assertTrue(p.enthaelt("ereignis.deferReply.queue"), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), "vor der Quittung darf der Kanal nicht angefasst werden: " + p);
		assertEquals(Ticket.Status.CLOSED, neu(t.id()).status());

		p.freigeben();
		assertTrue(p.warteAuf("Ticket wieder geöffnet."), p.toString());
		assertEquals(Ticket.Status.OPEN, neu(t.id()).status());
		// Die Attrappe traegt schon den offenen Namen "ticket-0001" — seit
		// tbrobust wird dann nicht sinnlos umbenannt (Discord erlaubt nur zwei
		// Namensaenderungen je 10 min); die Rechte des Eroeffners kommen zuerst.
		assertTrue(p.enthaelt("ticketkanal.upsertPermissionOverride.grant("), p.toString());
		assertFalse(p.enthaelt("ticketkanal.getManager.setName("), p.toString());
		assertTrue(p.index("ereignis.deferReply.queue") < p.index("ticketkanal."), p.toString());
	}

	@Test
	@DisplayName("wiedereroeffnen: Discord-Fehler — Ticket bleibt geschlossen, Fehlertext statt Hänger")
	void wiedereroeffnenDiscordFehler() {
		final Ticket t = ticket(false);
		p.scheitern.add("ticketkanal.upsertPermissionOverride");
		ausfuehren(slash("ticket", "wiedereroeffnen", m(TEAMLER)));
		assertTrue(p.warteAuf("Wiedereröffnen fehlgeschlagen"), p.toString());
		assertEquals(Ticket.Status.CLOSED, neu(t.id()).status(),
				"Datenbank darf nicht „offen“ sagen, wenn der Kanal es nicht ist");
	}
}
