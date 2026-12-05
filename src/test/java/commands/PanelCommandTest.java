package commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import db.Database;
import db.PanelDao;
import model.Panel;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import ticket.Attrappen;

/**
 * {@link PanelCommand}: {@code /panel …}.
 *
 * Wer den Befehl benutzen darf, entscheidet nicht der Handler, sondern Discord
 * über die Standardberechtigung bei der Anmeldung (siehe
 * {@code CommandRegistryTest}). Der Handler selbst prüft kein Recht — deshalb
 * gibt es hier keinen „abgewiesen“-Test. Festgehalten wird: jede Änderung
 * wirkt nur auf Panels des eigenen Servers, Fehler lassen alles unverändert,
 * und kein Panel-Befehl fasst je einen Kanal an.
 */
class PanelCommandTest extends SlashBasis {

	private final PanelCommand befehl = new PanelCommand();

	private void ausfuehren(SlashCommandInteractionEvent e) {
		befehl.onSlashCommandInteraction(e);
	}

	private Panel panel() {
		return PanelDao.byId(panelId).orElseThrow();
	}

	private SlashCommandInteractionEvent setzen(String feld, String wert) {
		return slash("panel", "setzen", m(VERWALTER),
				Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("feld", OptionType.STRING, feld),
				Attrappen.option("wert", OptionType.STRING, wert));
	}

	@Test
	@DisplayName("erstellen: legt das Panel an, antwortet ephemer; nichts am Kanal")
	void erstellen() {
		ausfuehren(slash("panel", "erstellen", m(VERWALTER), Attrappen.option("name", OptionType.STRING, "  Neues  ")));
		assertTrue(PanelDao.byName(guildId, "Neues").isPresent(), p.toString());
		assertTrue(p.enthaelt("Panel angelegt"), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertFalse(p.enthaelt("kanal."), p.toString());
	}

	@Test
	@DisplayName("erstellen: doppelter, leerer und zu langer Name — Fehlermeldung, kein neues Panel")
	void erstellenFehler() {
		final int vorher = zaehle("panels");
		for (final String name : List.of("slashpanel", "   ", "x".repeat(81))) {
			p.leeren();
			ausfuehren(slash("panel", "erstellen", m(VERWALTER), Attrappen.option("name", OptionType.STRING, name)));
			assertTrue(p.enthaelt("]#FEHLER"), name.length() + ": " + p);
			assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		}
		assertEquals(vorher, zaehle("panels"));
	}

	@Test
	@DisplayName("erstellen: gleicher Name auf einem anderen Server ist erlaubt und berührt dessen Panel nicht")
	void erstellenNameJeServer() {
		final String anderer = guildId + "-b";
		final long fremd = PanelDao.create(anderer, "Doppelt");
		try {
			ausfuehren(slash("panel", "erstellen", m(VERWALTER), Attrappen.option("name", OptionType.STRING, "Doppelt")));
			assertTrue(PanelDao.byName(guildId, "Doppelt").isPresent(), p.toString());
			assertEquals(1, PanelDao.byGuild(anderer).size());
			assertEquals(fremd, PanelDao.byGuild(anderer).get(0).id());
		} finally {
			Database.update("DELETE FROM panels WHERE guild_id = ?", anderer);
		}
	}

	@Test
	@DisplayName("liste: zeigt nur die Panels dieses Servers")
	void liste() {
		final String anderer = guildId + "-b";
		PanelDao.create(anderer, "geheim-woanders");
		try {
			ausfuehren(slash("panel", "liste", m(VERWALTER)));
			assertTrue(p.enthaelt("`slashpanel`"), p.toString());
			assertFalse(p.enthaelt("geheim-woanders"), p.toString());
			assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		} finally {
			Database.update("DELETE FROM panels WHERE guild_id = ?", anderer);
		}
	}

	@Test
	@DisplayName("liste ohne Panels: „Noch keine angelegt.“")
	void listeLeer() {
		Database.update("DELETE FROM panels WHERE guild_id = ?", guildId);
		ausfuehren(slash("panel", "liste", m(VERWALTER)));
		assertTrue(p.enthaelt("Noch keine angelegt."), p.toString());
	}

	@Test
	@DisplayName("zeigen: Konfiguration inklusive Support-Rolle; unbekanntes Panel und Panel eines anderen Servers → Fehler")
	void zeigen() {
		ausfuehren(slash("panel", "zeigen", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, "slashpanel")));
		assertTrue(p.enthaelt("Panel slashpanel"), p.toString());
		assertTrue(p.enthaelt("<@&" + SUPPORT + ">"), p.toString());
		assertTrue(p.enthaelt("<#" + logKanalId + ">"), p.toString());

		final String anderer = guildId + "-b";
		PanelDao.create(anderer, "nur-woanders");
		try {
			for (final String name : List.of("gibtesnicht", "nur-woanders")) {
				p.leeren();
				ausfuehren(slash("panel", "zeigen", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, name)));
				assertTrue(p.enthaelt("Kein Panel namens `" + name + "`.]#FEHLER"), p.toString());
			}
		} finally {
			Database.update("DELETE FROM panels WHERE guild_id = ?", anderer);
		}
	}

	@Test
	@DisplayName("setzen: Zahl wird gespeichert, Antwort nennt Wert; Protokollzeile ohne Kanalzugriff")
	void setzenZahl() {
		ausfuehren(setzen("MAX_OFFEN", "7"));
		assertEquals(7, panel().maxOpenPerUser());
		assertTrue(p.enthaelt("max_offen = `7`"), p.toString());
		assertFalse(p.enthaelt("kanal."), p.toString());
	}

	@Test
	@DisplayName("setzen: ungültige Eingaben (Text statt Zahl, Zahl außer Bereich, unbekanntes Feld, leeres Namensmuster) ändern nichts")
	void setzenUngueltig() {
		final Panel vorher = panel();
		for (final String[] fall : new String[][] { { "ZAEHLER", "abc" }, { "STELLEN", "99" }, { "MAX_OFFEN", "-1" },
				{ "GIBTESNICHT", "1" }, { "NAME_OFFEN", "-" }, { "AKTIV", "vielleicht" } }) {
			p.leeren();
			ausfuehren(setzen(fall[0], fall[1]));
			assertTrue(p.enthaelt("]#FEHLER"), fall[0] + "=" + fall[1] + ": " + p);
			assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
			assertEquals(vorher, panel(), fall[0] + "=" + fall[1] + " darf nichts ändern");
		}
	}

	@Test
	@DisplayName("setzen: Log-Kanal muss auf diesem Server existieren — unbekannte ID wird abgelehnt, bekannte gespeichert")
	void setzenLogKanal() {
		ausfuehren(setzen("LOG_KANAL", "123456789"));
		assertTrue(p.enthaelt("keine Discord-ID"), p.toString());
		p.leeren();
		ausfuehren(setzen("LOG_KANAL", "999999999999999999"));
		assertTrue(p.enthaelt("keinen Textkanal"), p.toString());
		assertEquals(logKanalId, panel().logChannelId());

		p.leeren();
		ausfuehren(setzen("LOG_KANAL", ticketKanalId));
		assertEquals(ticketKanalId, panel().logChannelId());
	}

	@Test
	@DisplayName("setzen: „-“ löscht ein Textfeld; Wahrheitswert ja/nein")
	void setzenLoeschenUndBool() {
		ausfuehren(setzen("LOG_KANAL", "-"));
		assertEquals(null, panel().logChannelId());
		ausfuehren(setzen("AKTIV", "nein"));
		assertFalse(panel().active());
	}

	@Test
	@DisplayName("setzen auf unbekanntes Panel: Fehler, bestehendes Panel unverändert")
	void setzenUnbekanntesPanel() {
		final Panel vorher = panel();
		ausfuehren(slash("panel", "setzen", m(VERWALTER),
				Attrappen.option("panel", OptionType.STRING, "nope"),
				Attrappen.option("feld", OptionType.STRING, "ZAEHLER"),
				Attrappen.option("wert", OptionType.STRING, "5")));
		assertTrue(p.enthaelt("Kein Panel namens `nope`."), p.toString());
		assertEquals(vorher, panel());
	}

	@Test
	@DisplayName("rolle: Support- und Ping-Rolle hinzufügen und wieder entfernen")
	void rolle() {
		final String id = neueId();
		final Role r = Attrappen.rolle(p, id, "Mods", false);
		rollen.put(id, r);
		ausfuehren(slash("panel", "rolle", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("rolle", OptionType.ROLE, r)));
		assertTrue(PanelDao.supportRoles(panelId).contains(id), p.toString());
		assertTrue(p.enthaelt("hinzugefügt zu `slashpanel` (support)"), p.toString());

		p.leeren();
		ausfuehren(slash("panel", "rolle", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("rolle", OptionType.ROLE, r), Attrappen.option("art", OptionType.STRING, "ping")));
		assertTrue(PanelDao.pingRoles(panelId).contains(id), p.toString());

		p.leeren();
		ausfuehren(slash("panel", "rolle", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("rolle", OptionType.ROLE, r), Attrappen.option("entfernen", OptionType.BOOLEAN, true)));
		assertFalse(PanelDao.supportRoles(panelId).contains(id), p.toString());
		assertTrue(PanelDao.pingRoles(panelId).contains(id), "nur die Art „support“ wird entfernt: " + p);
	}

	@Test
	@DisplayName("rolle: @everyone, unbekannte Rolle und ungültige Art werden abgelehnt — Rollenliste unverändert")
	void rolleAbgelehnt() {
		final String alle = neueId();
		final Role everyone = Attrappen.rolle(p, alle, "@everyone", true);
		final String fremdeId = neueId();
		final Role unbekannt = Attrappen.rolle(p, fremdeId, "Ghost", false); // nicht im Server-Cache
		final String echteId = neueId();
		final Role echt = Attrappen.rolle(p, echteId, "Echt", false);
		rollen.put(alle, everyone);
		rollen.put(echteId, echt);
		final List<String> vorher = PanelDao.supportRoles(panelId);

		ausfuehren(slash("panel", "rolle", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("rolle", OptionType.ROLE, everyone)));
		assertTrue(p.enthaelt("@everyone geht hier nicht."), p.toString());

		p.leeren();
		ausfuehren(slash("panel", "rolle", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("rolle", OptionType.ROLE, unbekannt)));
		assertTrue(p.enthaelt("keine Rolle mit der ID"), p.toString());

		p.leeren();
		ausfuehren(slash("panel", "rolle", m(VERWALTER), Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("rolle", OptionType.ROLE, echt), Attrappen.option("art", OptionType.STRING, "admin")));
		assertTrue(p.enthaelt("Art muss „support“ oder „ping“ sein."), p.toString());

		assertEquals(vorher, PanelDao.supportRoles(panelId));
		assertTrue(PanelDao.pingRoles(panelId).isEmpty());
	}

	@Test
	@DisplayName("Autovervollständigung: nur Panels dieses Servers, gefiltert nach Eingabe; andere Befehle und andere Optionen bleiben stumm")
	void autovervollstaendigung() {
		final String anderer = guildId + "-b";
		PanelDao.create(anderer, "slash-woanders");
		PanelDao.create(guildId, "bewerbung");
		try {
			befehl.onCommandAutoCompleteInteraction(Attrappen.autovervollstaendigen(p, "panel", "panel", "SLASH", guild));
			assertTrue(p.enthaelt("ereignis.replyChoices"), p.toString());
			assertTrue(p.enthaelt("slashpanel"), p.toString());
			assertFalse(p.enthaelt("bewerbung") || p.enthaelt("slash-woanders"), p.toString());

			p.leeren();
			befehl.onCommandAutoCompleteInteraction(Attrappen.autovervollstaendigen(p, "menu", "panel", "", guild));
			befehl.onCommandAutoCompleteInteraction(Attrappen.autovervollstaendigen(p, "panel", "name", "", guild));
			assertTrue(p.alle().isEmpty(), p.toString());
		} finally {
			Database.update("DELETE FROM panels WHERE guild_id = ?", anderer);
		}
	}
}
