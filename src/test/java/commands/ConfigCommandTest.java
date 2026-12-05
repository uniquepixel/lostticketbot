package commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import db.Database;
import db.GuildConfigDao;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import ticket.Attrappen;

/**
 * {@link ConfigCommand}: {@code /ticketconfig …} (Serverlimit und Sperrliste).
 *
 * Das Recht sitzt in der Anmeldung ({@code CommandRegistryTest}), nicht im
 * Handler. Wichtig hier: alles ist je Server getrennt, Fehler schreiben nichts.
 */
class ConfigCommandTest extends SlashBasis {

	private final ConfigCommand befehl = new ConfigCommand();

	private void ausfuehren(SlashCommandInteractionEvent e) {
		befehl.onSlashCommandInteraction(e);
	}

	private int limit() {
		return GuildConfigDao.get(guildId).globalMaxOpenTickets();
	}

	private int gesperrt(String guild, String subject) {
		return Database.count("SELECT COUNT(*) FROM blacklist WHERE guild_id = ? AND subject_id = ?", guild, subject);
	}

	@Test
	@DisplayName("zeigen: Limit, Panels, offene Tickets und Sperren dieses Servers, ephemer")
	void zeigen() {
		ticket(true);
		ausfuehren(slash("ticketconfig", "zeigen", m(VERWALTER)));
		assertTrue(p.enthaelt("**Globales Ticketlimit:** unbegrenzt"), p.toString());
		assertTrue(p.enthaelt("**Panels:** 1"), p.toString());
		assertTrue(p.enthaelt("**Offene Tickets:** 1"), p.toString());
		assertTrue(p.enthaelt("**Gesperrt:** 0 Einträge"), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
	}

	@Test
	@DisplayName("limit: gültiger Wert wird gespeichert, 0 hebt die Obergrenze auf")
	void limitSetzen() {
		ausfuehren(slash("ticketconfig", "limit", m(VERWALTER), Attrappen.option("anzahl", OptionType.INTEGER, 5L)));
		assertEquals(5, limit());
		assertTrue(p.enthaelt("höchstens **5** offene Tickets") || p.enthaelt("hoechstens **5** offene Tickets"), p.toString());

		p.leeren();
		ausfuehren(slash("ticketconfig", "limit", m(VERWALTER), Attrappen.option("anzahl", OptionType.INTEGER, 0L)));
		assertEquals(0, limit());
		assertTrue(p.enthaelt("keine Obergrenze"), p.toString());
	}

	@Test
	@DisplayName("limit: negativ und über 100 werden abgelehnt, das alte Limit bleibt")
	void limitAusserhalb() {
		ausfuehren(slash("ticketconfig", "limit", m(VERWALTER), Attrappen.option("anzahl", OptionType.INTEGER, 5L)));
		for (final long wert : new long[] { -1L, 101L, 4294967296L, 4294967297L, Long.MIN_VALUE }) {
			p.leeren();
			ausfuehren(slash("ticketconfig", "limit", m(VERWALTER), Attrappen.option("anzahl", OptionType.INTEGER, wert)));
			assertTrue(p.enthaelt("zwischen 0 und 100"), p.toString());
			assertTrue(p.enthaelt("]#FEHLER"), p.toString());
			assertEquals(5, limit(), "Wert " + wert);
		}
	}

	@Test
	@DisplayName("sperren/entsperren einer Person: Eintrag mit Grund, erneutes Sperren überschreibt statt zu doppeln, Entsperren löscht")
	void sperrenPerson() {
		final var user = m(FREMD).getUser();
		ausfuehren(slash("ticketconfig", "sperren", m(VERWALTER), Attrappen.option("wen", OptionType.MENTIONABLE, user),
				Attrappen.option("grund", OptionType.STRING, "Spam")));
		assertEquals(1, gesperrt(guildId, FREMD));
		assertEquals(Boolean.FALSE, Database.queryOne("SELECT is_role FROM blacklist WHERE guild_id = ?",
				rs -> rs.getBoolean(1), guildId).orElseThrow());
		assertTrue(p.enthaelt("kann keine Tickets mehr oeffnen"), p.toString());
		assertTrue(p.enthaelt("Grund: Spam"), p.toString());

		ausfuehren(slash("ticketconfig", "sperren", m(VERWALTER), Attrappen.option("wen", OptionType.MENTIONABLE, user),
				Attrappen.option("grund", OptionType.STRING, "Anderer Grund")));
		assertEquals(1, gesperrt(guildId, FREMD));
		assertEquals("Anderer Grund", Database.queryOne("SELECT reason FROM blacklist WHERE guild_id = ?",
				rs -> rs.getString(1), guildId).orElseThrow());

		p.leeren();
		ausfuehren(slash("ticketconfig", "entsperren", m(VERWALTER), Attrappen.option("wen", OptionType.MENTIONABLE, user)));
		assertEquals(0, gesperrt(guildId, FREMD));
		assertTrue(p.enthaelt("darf wieder Tickets oeffnen"), p.toString());
	}

	@Test
	@DisplayName("sperren einer Rolle wird als Rolle gespeichert; zu langer Grund wird abgelehnt und nichts gespeichert")
	void sperrenRolleUndGrund() {
		final String id = neueId();
		final Role r = Attrappen.rolle(p, id, "Trolle", false);
		ausfuehren(slash("ticketconfig", "sperren", m(VERWALTER), Attrappen.option("wen", OptionType.MENTIONABLE, r)));
		assertEquals(Boolean.TRUE, Database.queryOne("SELECT is_role FROM blacklist WHERE guild_id = ? AND subject_id = ?",
				rs -> rs.getBoolean(1), guildId, id).orElseThrow());

		p.leeren();
		ausfuehren(slash("ticketconfig", "sperren", m(VERWALTER),
				Attrappen.option("wen", OptionType.MENTIONABLE, m(FREMD).getUser()),
				Attrappen.option("grund", OptionType.STRING, "x".repeat(501))));
		assertTrue(p.enthaelt("]#FEHLER"), p.toString());
		assertEquals(0, gesperrt(guildId, FREMD));
	}

	@Test
	@DisplayName("Sperren sind je Server: Entsperren hier lässt die Sperre derselben Person auf einem anderen Server stehen")
	void sperrenJeServer() {
		final String anderer = guildId + "-b";
		Database.update("INSERT INTO blacklist (guild_id, subject_id, is_role, reason, added_by) VALUES (?, ?, false, 'dort', 'x')",
				anderer, FREMD);
		try {
			ausfuehren(slash("ticketconfig", "sperren", m(VERWALTER),
					Attrappen.option("wen", OptionType.MENTIONABLE, m(FREMD).getUser())));
			ausfuehren(slash("ticketconfig", "entsperren", m(VERWALTER),
					Attrappen.option("wen", OptionType.MENTIONABLE, m(FREMD).getUser())));
			assertEquals(0, gesperrt(guildId, FREMD));
			assertEquals(1, gesperrt(anderer, FREMD));

			p.leeren();
			ausfuehren(slash("ticketconfig", "sperrliste", m(VERWALTER)));
			assertTrue(p.enthaelt("Niemand gesperrt."), "Sperren fremder Server dürfen nicht auftauchen: " + p);
		} finally {
			Database.update("DELETE FROM blacklist WHERE guild_id = ?", anderer);
		}
	}

	@Test
	@DisplayName("sperrliste: zeigt Person und Rolle mit Grund, ephemer")
	void sperrliste() {
		final Role r = Attrappen.rolle(p, neueId(), "Trolle", false);
		ausfuehren(slash("ticketconfig", "sperren", m(VERWALTER), Attrappen.option("wen", OptionType.MENTIONABLE, r)));
		ausfuehren(slash("ticketconfig", "sperren", m(VERWALTER),
				Attrappen.option("wen", OptionType.MENTIONABLE, m(FREMD).getUser()),
				Attrappen.option("grund", OptionType.STRING, "Spam")));
		p.leeren();
		ausfuehren(slash("ticketconfig", "sperrliste", m(VERWALTER)));
		assertTrue(p.enthaelt("<@&" + r.getId() + ">"), p.toString());
		assertTrue(p.enthaelt("<@" + FREMD + "> — Spam"), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertFalse(p.enthaelt("Niemand gesperrt."), p.toString());
	}

	@Test
	@DisplayName("Unbekannter Unterbefehl: Hinweis, nichts verändert")
	void unbekannt() {
		ausfuehren(slash("ticketconfig", "gibtesnicht", m(VERWALTER)));
		assertTrue(p.enthaelt("Unbekannter Unterbefehl."), p.toString());
		assertEquals(0, zaehle("blacklist"));
	}
}
