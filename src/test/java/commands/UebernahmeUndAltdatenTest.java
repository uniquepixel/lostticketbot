package commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import db.Database;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.restaction.pagination.MessagePaginationAction;
import net.dv8tion.jda.api.requests.restaction.pagination.PaginationAction;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import ticket.Attrappen;

/**
 * {@link AdoptCommand} ({@code /uebernehmen}) und {@link LegacyCommand}
 * ({@code /altdaten}).
 *
 * Beide sind Verwaltungsbefehle: das Recht sitzt in der Anmeldung
 * ({@code CommandRegistryTest}). Die Übernahme echter Ticket-Tool-Kanäle
 * braucht Kanalverläufe und Rechte-Overrides aus Discord und ist hier nicht
 * erfasst (nur der Weg „nichts gefunden“ und der Fehlerweg).
 */
class UebernahmeUndAltdatenTest extends SlashBasis {

	private final AdoptCommand uebernehmen = new AdoptCommand();
	private final LegacyCommand altdaten = new LegacyCommand();

	// -----------------------------------------------------------------------
	// /uebernehmen
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("uebernehmen vorschau/ausfuehren: erst Quittung (ephemer), vorher wird kein Kanal gelesen; ohne Kandidaten nur Hinweis, keine Tickets angelegt")
	void keineKandidaten() {
		for (final String unter : List.of("vorschau", "ausfuehren")) {
			p.leeren();
			p.quittungenHalten = true;
			uebernehmen.onSlashCommandInteraction(slash("uebernehmen", unter, m(VERWALTER)));
			p.beruhigen();
			assertTrue(p.enthaelt("ereignis.deferReply.setEphemeral(true)"), unter + ": " + p);
			assertFalse(p.enthaelt("guild.") || p.enthaelt("hook."), unter + ": vor der Quittung nichts: " + p);

			p.freigeben();
			assertTrue(p.warteAuf("Keine Ticketkanäle gefunden"), unter + ": " + p);
			assertEquals(0, zaehle("tickets"), unter);
			assertFalse(p.enthaelt("sendMessage"), unter + ": " + p);
		}
	}

	@Test
	@DisplayName("uebernehmen: Fehler beim Einlesen des Servers — Meldung „Abgebrochen“, nichts angelegt")
	void fehlerWeg() {
		final Guild kaputt = Attrappen.attrappe(Guild.class, "guild", p, Map.of(
				"getId", a -> guildId,
				"getName", a -> "Testserver",
				"getTextChannels", a -> {
					throw new IllegalStateException("Cache kaputt");
				}));
		uebernehmen.onSlashCommandInteraction(
				Attrappen.slash(p, "uebernehmen", "ausfuehren", List.of(), kaputt, m(VERWALTER), ticketKanal));
		assertTrue(p.warteAuf("Abgebrochen: Cache kaputt"), p.toString());
		assertEquals(0, zaehle("tickets"));
	}

	@Test
	@DisplayName("uebernehmen: fremder Befehlsname und DM werden ignoriert")
	void ignoriert() {
		uebernehmen.onSlashCommandInteraction(slash("panel", "vorschau", m(VERWALTER)));
		uebernehmen.onSlashCommandInteraction(
				Attrappen.slash(p, "uebernehmen", "vorschau", List.of(), null, m(VERWALTER), ticketKanal));
		assertTrue(p.alle().isEmpty(), p.toString());
	}

	// -----------------------------------------------------------------------
	// /altdaten
	// -----------------------------------------------------------------------

	private void legacyZeile(String guild, String panel) {
		Database.update("INSERT INTO legacy_transcripts (guild_id, log_channel_id, log_message_id, attachment_id, "
				+ "filename, size_bytes, ticket_name, panel_name) VALUES (?, 'k', ?, 'a', 'f.html', 1048576, 't', ?)",
				guild, neueId(), panel);
	}

	@Test
	@DisplayName("stand: ohne Daten Hinweis; mit Daten Summe und Aufschlüsselung je Panel, nur für diesen Server")
	void stand() {
		altdaten.onSlashCommandInteraction(slash("altdaten", "stand", m(VERWALTER)));
		assertTrue(p.enthaelt("noch keine Alt-Transcripts übernommen"), p.toString());

		legacyZeile(guildId, "Bewerbung");
		legacyZeile(guildId, "Bewerbung");
		legacyZeile(guildId, null);
		legacyZeile(guildId + "-b", "Fremd");
		try {
			p.leeren();
			altdaten.onSlashCommandInteraction(slash("altdaten", "stand", m(VERWALTER)));
			assertTrue(p.enthaelt("**3 Transcripts**"), p.toString());
			assertTrue(p.enthaelt("2 · Bewerbung (2,0 MB)") || p.enthaelt("2 · Bewerbung (2.0 MB)"), p.toString());
			assertTrue(p.enthaelt("(ohne Panel)"), p.toString());
			assertFalse(p.enthaelt("Fremd"), p.toString());
			assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		} finally {
			Database.update("DELETE FROM legacy_transcripts WHERE guild_id = ?", guildId + "-b");
		}
	}

	@Test
	@DisplayName("importieren: kein Textkanal (Ankündigungskanal) wird abgewiesen, ohne Quittung und ohne Zugriff")
	void importierenKeinTextkanal() {
		final String id = neueId();
		final Object news = Attrappen.attrappeMehrfach(new Class<?>[] { NewsChannel.class, GuildChannelUnion.class },
				"news", p, Map.of("getId", a -> id, "getName", a -> "news", "getType", a -> ChannelType.NEWS));
		altdaten.onSlashCommandInteraction(slash("altdaten", "importieren", m(VERWALTER),
				Attrappen.option("kanal", OptionType.CHANNEL, news)));
		assertTrue(p.enthaelt("Das muss ein Textkanal sein.]#FEHLER"), p.toString());
		assertFalse(p.enthaelt("news.") || p.enthaelt("hook."), p.toString());
	}

	@Test
	@DisplayName("importieren: erst Quittung, dann „Import läuft“, dann Ergebnis; ein leerer Kanal ergibt 0 gelesen")
	void importierenLeer() {
		final String id = neueId();
		final MessagePaginationAction verlauf = Attrappen.attrappe(MessagePaginationAction.class, "verlauf", p,
				Map.of("iterator", a -> new PaginationAction.PaginationIterator<Message>(List.of(), List::of)));
		final Object leerer = Attrappen.attrappeMehrfach(new Class<?>[] { TextChannel.class, GuildChannelUnion.class },
				"logkanal", p, Map.of("getId", a -> id, "getName", a -> "log", "getAsMention", a -> "<#" + id + ">",
						"getIterableHistory", a -> verlauf));
		p.quittungenHalten = true;
		altdaten.onSlashCommandInteraction(slash("altdaten", "importieren", m(VERWALTER),
				Attrappen.option("kanal", OptionType.CHANNEL, leerer)));
		p.beruhigen();
		assertTrue(p.enthaelt("ereignis.deferReply.setEphemeral(true)"), p.toString());
		assertFalse(p.enthaelt("logkanal.") || p.enthaelt("hook."), "vor der Quittung nichts: " + p);

		p.freigeben();
		assertTrue(p.warteAuf("Import fertig"), p.toString());
		assertTrue(p.index("Import läuft") < p.index("Import fertig"), p.toString());
		assertTrue(p.enthaelt("**Gelesen:** 0 Nachrichten"), p.toString());
		assertEquals(0, zaehle("legacy_transcripts"));
	}

	@Test
	@DisplayName("importieren: Fehler beim Lesen — Meldung „Import ist abgebrochen“, nichts übernommen")
	void importierenFehler() {
		final String id = neueId();
		final Object kaputt = Attrappen.attrappeMehrfach(
				new Class<?>[] { net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class, GuildChannelUnion.class },
				"kaputterkanal", p, Map.of("getId", a -> id, "getName", a -> "log", "getAsMention", a -> "<#" + id + ">",
						"getIterableHistory", a -> {
							throw new IllegalStateException("kein Zugriff");
						}));
		altdaten.onSlashCommandInteraction(slash("altdaten", "importieren", m(VERWALTER),
				Attrappen.option("kanal", OptionType.CHANNEL, kaputt)));
		assertTrue(p.warteAuf("Der Import ist abgebrochen: kein Zugriff"), p.toString());
		assertEquals(0, zaehle("legacy_transcripts"));
	}

	@Test
	@DisplayName("altdaten: unbekannter Unterbefehl, fremder Befehl und DM")
	void unbekannt() {
		altdaten.onSlashCommandInteraction(slash("altdaten", "gibtesnicht", m(VERWALTER)));
		assertTrue(p.enthaelt("Unbekannter Unterbefehl."), p.toString());
		p.leeren();
		altdaten.onSlashCommandInteraction(slash("ticket", "stand", m(VERWALTER)));
		altdaten.onSlashCommandInteraction(Attrappen.slash(p, "altdaten", "stand", List.of(), null, m(VERWALTER), ticketKanal));
		assertTrue(p.alle().isEmpty(), p.toString());
	}
}
