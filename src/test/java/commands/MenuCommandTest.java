package commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import db.Database;
import db.MenuDao;
import db.PanelDao;
import model.Menu;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import ticket.Attrappen;

/**
 * {@link MenuCommand}: {@code /menu …}.
 *
 * Wie bei {@code /panel} sitzt das Recht in der Anmeldung
 * ({@code CommandRegistryTest}), nicht im Handler. Hier steht vor allem die
 * Regel „Menüs werden nie nebenbei gepostet“: außer {@code posten} fasst kein
 * Unterbefehl den Kanal an, und {@code posten} quittiert erst und arbeitet
 * dann.
 */
class MenuCommandTest extends SlashBasis {

	private final MenuCommand befehl = new MenuCommand();

	private void ausfuehren(SlashCommandInteractionEvent e) {
		befehl.onSlashCommandInteraction(e);
	}

	private Menu menu(boolean mitPanelUndText) {
		final long id = MenuDao.create(guildId, ticketKanalId, Menu.Style.BUTTONS);
		if (mitPanelUndText) {
			MenuDao.setEmbed(id, "Hilfe", "Wähle", null, null);
			MenuDao.addEntry(id, panelId, "Support", null, null, 2, 0);
		}
		return MenuDao.byId(id).orElseThrow();
	}

	private Message nachricht(String id) {
		return Attrappen.attrappe(Message.class, "nachricht", p, Map.of("getId", a -> id));
	}

	@Test
	@DisplayName("erstellen: Menü wird nur angelegt (nicht gepostet), Stil „dropdown“ wird übernommen, Standard sind Knöpfe")
	void erstellen() {
		ausfuehren(slash("menu", "erstellen", m(VERWALTER), Attrappen.option("kanal", OptionType.CHANNEL, ticketKanal)));
		ausfuehren(slash("menu", "erstellen", m(VERWALTER), Attrappen.option("kanal", OptionType.CHANNEL, ticketKanal),
				Attrappen.option("stil", OptionType.STRING, "dropdown")));
		final List<Menu> alle = MenuDao.byGuild(guildId);
		assertEquals(2, alle.size());
		assertEquals(Menu.Style.BUTTONS, alle.get(0).style());
		assertEquals(Menu.Style.SELECT, alle.get(1).style());
		assertFalse(alle.get(0).isPosted() || alle.get(1).isPosted());
		assertEquals(ticketKanalId, alle.get(0).channelId());
		assertFalse(p.enthaelt("ticketkanal."), "Anlegen darf nichts in den Kanal schreiben: " + p);
		assertTrue(p.enthaelt("Menü angelegt"), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
	}

	@Test
	@DisplayName("erstellen: kein Textkanal (Sprachkanal) — Fehlermeldung, kein Menü")
	void erstellenKeinTextkanal() {
		final String id = neueId();
		final Object voice = Attrappen.attrappeMehrfach(new Class<?>[] { VoiceChannel.class, GuildChannelUnion.class },
				"sprachkanal", p, Map.of("getId", a -> id, "getName", a -> "sprache", "getType", a -> ChannelType.VOICE));
		ausfuehren(slash("menu", "erstellen", m(VERWALTER),
				Attrappen.option("kanal", OptionType.CHANNEL, voice)));
		assertTrue(p.enthaelt("Das muss ein Textkanal sein.]#FEHLER"), p.toString());
		assertEquals(0, zaehle("menus"));
	}

	@Test
	@DisplayName("erstellen: Textkanal, den der Server nicht (mehr) kennt — Fehlermeldung statt hängender Interaktion, kein Menü")
	void erstellenKanalNichtImCache() {
		final String id = neueId();
		final Object fremd = Attrappen.attrappeMehrfach(new Class<?>[] { TextChannel.class, GuildChannelUnion.class },
				"fremdkanal", p, Map.of("getId", a -> id, "getName", a -> "weg", "getType", a -> ChannelType.TEXT));
		ausfuehren(slash("menu", "erstellen", m(VERWALTER), Attrappen.option("kanal", OptionType.CHANNEL, fremd)));
		assertTrue(p.enthaelt("]#FEHLER"), p.toString());
		assertTrue(p.enthaelt("setEphemeral(true)"), p.toString());
		assertEquals(0, zaehle("menus"));
	}

	@Test
	@DisplayName("text: setzt Titel/Text (\\n wird Zeilenumbruch), ändert nichts am Kanal")
	void text() {
		final Menu mn = menu(false);
		ausfuehren(slash("menu", "text", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("text", OptionType.STRING, "Zeile 1\\nZeile 2"),
				Attrappen.option("titel", OptionType.STRING, "Titel")));
		final Menu danach = MenuDao.byId(mn.id()).orElseThrow();
		assertEquals("Titel", danach.embedTitle());
		assertEquals("Zeile 1\nZeile 2", danach.embedText());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}

	@Test
	@DisplayName("text: leerer Text ohne Titel, zu langer Titel und fremde/unbekannte Menü-ID — Fehler, Menü unverändert")
	void textFehler() {
		final Menu mn = menu(true);
		ausfuehren(slash("menu", "text", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("text", OptionType.STRING, " "), Attrappen.option("titel", OptionType.STRING, " ")));
		assertTrue(p.enthaelt("Titel oder einen Text"), p.toString());

		p.leeren();
		ausfuehren(slash("menu", "text", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("text", OptionType.STRING, "ok"),
				Attrappen.option("titel", OptionType.STRING, "x".repeat(257))));
		assertTrue(p.enthaelt("]#FEHLER"), p.toString());

		final String anderer = guildId + "-b";
		final long fremd = MenuDao.create(anderer, ticketKanalId, Menu.Style.BUTTONS);
		try {
			for (final long id : new long[] { fremd, 987654321L }) {
				p.leeren();
				ausfuehren(slash("menu", "text", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, id),
						Attrappen.option("text", OptionType.STRING, "gekapert")));
				assertTrue(p.enthaelt("Kein Menü mit der ID " + id + " auf diesem Server."), p.toString());
			}
			assertNull(MenuDao.byId(fremd).orElseThrow().embedText(), "Menü eines anderen Servers bleibt unberührt");
		} finally {
			Database.update("DELETE FROM menus WHERE guild_id = ?", anderer);
		}
		final Menu danach = MenuDao.byId(mn.id()).orElseThrow();
		assertEquals("Hilfe", danach.embedTitle());
		assertEquals("Wähle", danach.embedText());
	}

	@Test
	@DisplayName("hinzufuegen/entfernen: Eintrag erscheint und verschwindet; Panel und Ticket bleiben; Kanal wird nicht angefasst")
	void hinzufuegenUndEntfernen() {
		final Menu mn = menu(false);
		final long ticketId = db.TicketDao.create(guildId, panelId, 1, neueId(), "ticket-0001", EROEFFNER);
		ausfuehren(slash("menu", "hinzufuegen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("panel", OptionType.STRING, "slashpanel")));
		assertEquals(1, MenuDao.entries(mn.id()).size());
		assertEquals("slashpanel", MenuDao.entries(mn.id()).get(0).label(), "ohne Label gilt der Panelname");

		p.leeren();
		ausfuehren(slash("menu", "hinzufuegen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("label", OptionType.STRING, "Neu")));
		assertEquals(1, MenuDao.entries(mn.id()).size(), "erneutes Hinzufügen ändert den Eintrag, doppelt ihn nicht");
		assertEquals("Neu", MenuDao.entries(mn.id()).get(0).label());

		p.leeren();
		ausfuehren(slash("menu", "entfernen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("panel", OptionType.STRING, "slashpanel")));
		assertTrue(MenuDao.entries(mn.id()).isEmpty());
		assertTrue(PanelDao.byId(panelId).isPresent());
		assertTrue(db.TicketDao.byId(ticketId).isPresent());
		assertFalse(p.enthaelt("ticketkanal."), p.toString());
	}

	@Test
	@DisplayName("hinzufuegen: unbekanntes Panel, falsches Emoji und Menü-ID fremd — Fehler, keine Einträge")
	void hinzufuegenFehler() {
		final Menu mn = menu(false);
		ausfuehren(slash("menu", "hinzufuegen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("panel", OptionType.STRING, "gibtesnicht")));
		assertTrue(p.enthaelt("Kein Panel namens `gibtesnicht`."), p.toString());

		p.leeren();
		ausfuehren(slash("menu", "hinzufuegen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("panel", OptionType.STRING, "slashpanel"),
				Attrappen.option("emoji", OptionType.STRING, "kein emoji")));
		assertTrue(p.enthaelt("ist kein Emoji"), p.toString());

		p.leeren();
		ausfuehren(slash("menu", "hinzufuegen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, 1L),
				Attrappen.option("panel", OptionType.STRING, "slashpanel")));
		assertTrue(p.enthaelt("Kein Menü mit der ID 1 auf diesem Server."), p.toString());
		assertTrue(MenuDao.entries(mn.id()).isEmpty());
	}

	@Test
	@DisplayName("entfernen: Panel nicht vorhanden → Fehler und Einträge bleiben")
	void entfernenUnbekannt() {
		final Menu mn = menu(true);
		ausfuehren(slash("menu", "entfernen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id()),
				Attrappen.option("panel", OptionType.STRING, "gibtesnicht")));
		assertTrue(p.enthaelt("Kein Panel namens `gibtesnicht`."), p.toString());
		assertEquals(1, MenuDao.entries(mn.id()).size());
	}

	@Test
	@DisplayName("liste: zeigt Menüs mit Einträgen und Gepostet-Status, nur dieses Servers; leer → „Noch keine angelegt.“")
	void liste() {
		ausfuehren(slash("menu", "liste", m(VERWALTER)));
		assertTrue(p.enthaelt("Noch keine angelegt."), p.toString());

		final Menu mn = menu(true);
		final String anderer = guildId + "-b";
		MenuDao.create(anderer, "999", Menu.Style.BUTTONS);
		try {
			p.leeren();
			ausfuehren(slash("menu", "liste", m(VERWALTER)));
			assertTrue(p.enthaelt("**" + mn.id() + "**"), p.toString());
			assertTrue(p.enthaelt("noch nicht gepostet"), p.toString());
			assertTrue(p.enthaelt("Support → slashpanel"), p.toString());
			assertTrue(p.enthaelt("Menüs (1)"), p.toString());
		} finally {
			Database.update("DELETE FROM menus WHERE guild_id = ?", anderer);
		}
	}

	// -----------------------------------------------------------------------
	// posten
	// -----------------------------------------------------------------------

	@Test
	@DisplayName("posten: erst Quittung, dann im eigenen Thread gepostet; Nachrichten-ID wird gemerkt")
	void postenReihenfolge() {
		final Menu mn = menu(true);
		p.ergebnisse.put("ticketkanal.sendMessage", nachricht("4711"));
		p.quittungenHalten = true;
		ausfuehren(slash("menu", "posten", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id())));
		p.beruhigen();
		assertTrue(p.enthaelt("ereignis.deferReply"), p.toString());
		assertFalse(p.enthaelt("ticketkanal."), "vor der Quittung nichts am Kanal: " + p);
		assertFalse(MenuDao.byId(mn.id()).orElseThrow().isPosted());

		p.freigeben();
		assertTrue(p.warteAuf("hook.editOriginalEmbeds"), p.toString());
		assertTrue(p.enthaelt("ticketkanal.sendMessage"), p.toString());
		assertEquals("4711", MenuDao.byId(mn.id()).orElseThrow().messageId());
		assertTrue(p.enthaelt("Menü " + mn.id() + " steht in <#" + ticketKanalId + ">."), p.toString());
	}

	@Test
	@DisplayName("posten eines schon gepostetes Menüs: bestehende Nachricht wird bearbeitet, keine zweite gepostet")
	void postenAktualisiertStattNeuPosten() {
		final Menu mn = menu(true);
		MenuDao.setMessageId(mn.id(), "4711");
		p.ergebnisse.put("ticketkanal.retrieveMessageById", nachricht("4711"));
		ausfuehren(slash("menu", "posten", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id())));
		assertTrue(p.warteAuf("hook.editOriginalEmbeds"), p.toString());
		assertTrue(p.enthaelt("nachricht.editMessage"), p.toString());
		assertFalse(p.enthaelt("ticketkanal.sendMessage"), p.toString());
	}

	@Test
	@DisplayName("posten: Menü ohne Panel, ohne Text, mit verschwundenem Kanal oder fremder ID — Fehlermeldung, nichts gepostet")
	void postenFehler() {
		final Menu leer = menu(false);
		ausfuehren(slash("menu", "posten", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, leer.id())));
		assertTrue(p.warteAuf("Das Menü hat noch kein Panel."), p.toString());

		p.leeren();
		MenuDao.addEntry(leer.id(), panelId, "Support", null, null, 2, 0);
		ausfuehren(slash("menu", "posten", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, leer.id())));
		assertTrue(p.warteAuf("weder Titel noch Text"), p.toString());

		p.leeren();
		MenuDao.setEmbed(leer.id(), "T", "x", null, null);
		MenuDao.setChannel(leer.id(), neueId());
		ausfuehren(slash("menu", "posten", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, leer.id())));
		assertTrue(p.warteAuf("Der Kanal des Menüs existiert nicht mehr."), p.toString());

		p.leeren();
		ausfuehren(slash("menu", "posten", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, 1L)));
		assertTrue(p.enthaelt("Kein Menü mit der ID 1 auf diesem Server."), p.toString());

		assertFalse(p.enthaelt("sendMessage"), p.toString());
		assertFalse(MenuDao.byId(leer.id()).orElseThrow().isPosted());
	}

	@Test
	@DisplayName("posten: Discord-Fehler beim Senden — Fehlertext, Menü bleibt „nicht gepostet“")
	void postenDiscordFehler() {
		final Menu mn = menu(true);
		p.scheitern.add("ticketkanal.sendMessage");
		ausfuehren(slash("menu", "posten", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, mn.id())));
		assertTrue(p.warteAuf("Posten fehlgeschlagen"), p.toString());
		assertFalse(MenuDao.byId(mn.id()).orElseThrow().isPosted());
	}

	@Test
	@DisplayName("Nur „posten“ schreibt je in einen Kanal: alle anderen Unterbefehle samt Fehlerpfaden lassen den Kanal in Ruhe")
	void nurPostenPostet() {
		final Menu mn = menu(true);
		final long menuId = mn.id();
		for (final SlashCommandInteractionEvent e : List.of(
				slash("menu", "erstellen", m(VERWALTER), Attrappen.option("kanal", OptionType.CHANNEL, ticketKanal)),
				slash("menu", "text", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, menuId),
						Attrappen.option("text", OptionType.STRING, "neu")),
				slash("menu", "hinzufuegen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, menuId),
						Attrappen.option("panel", OptionType.STRING, "slashpanel")),
				slash("menu", "entfernen", m(VERWALTER), Attrappen.option("menu", OptionType.INTEGER, menuId),
						Attrappen.option("panel", OptionType.STRING, "slashpanel")),
				slash("menu", "liste", m(VERWALTER)),
				slash("menu", "gibtesnicht", m(VERWALTER)))) {
			ausfuehren(e);
		}
		assertFalse(p.enthaelt("ticketkanal.") || p.enthaelt("logkanal."), p.toString());
		assertTrue(MenuDao.byGuild(guildId).stream().noneMatch(Menu::isPosted));
	}

	@Test
	@DisplayName("Autovervollständigung: Panels dieses Servers, gefiltert; andere Befehle/Optionen stumm")
	void autovervollstaendigung() {
		befehl.onCommandAutoCompleteInteraction(Attrappen.autovervollstaendigen(p, "menu", "panel", "slash", guild));
		assertTrue(p.enthaelt("ereignis.replyChoices") && p.enthaelt("slashpanel"), p.toString());
		p.leeren();
		befehl.onCommandAutoCompleteInteraction(Attrappen.autovervollstaendigen(p, "panel", "panel", "", guild));
		befehl.onCommandAutoCompleteInteraction(Attrappen.autovervollstaendigen(p, "menu", "menu", "", guild));
		assertTrue(p.alle().isEmpty(), p.toString());
	}
}
