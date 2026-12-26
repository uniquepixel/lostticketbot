package commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import db.MenuDao;
import db.TicketDao;
import model.Menu;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.requests.restaction.CommandListUpdateAction;
import ticket.Attrappen;
import ticket.Attrappen.Protokoll;

/**
 * {@link CommandRegistry}: was beim Start bei Discord angemeldet wird — und ob
 * die Handler genau das auch verstehen.
 *
 * Das Recht, einen Verwaltungsbefehl überhaupt zu sehen und auszuführen, hängt
 * allein an der hier gesetzten Standardberechtigung (Server verwalten); die
 * Handler prüfen es nicht noch einmal. Deshalb ist sie hier fest verdrahtet.
 */
class CommandRegistryTest extends SlashBasis {

	private List<SlashCommandData> angemeldet;
	private boolean abgeschickt;

	@BeforeEach
	void anmelden() {
		angemeldet = new ArrayList<>();
		abgeschickt = false;
		final Object[] aktion = new Object[1];
		final Protokoll eigenes = new Protokoll();
		aktion[0] = Attrappen.attrappe(CommandListUpdateAction.class, "aktion", eigenes, Map.<String, Function<Object[], Object>>of(
				"addCommands", a -> {
					if (a[0] instanceof Collection<?> c) {
						c.forEach(x -> angemeldet.add((SlashCommandData) x));
					} else {
						Arrays.stream((CommandData[]) a[0]).forEach(x -> angemeldet.add((SlashCommandData) x));
					}
					return aktion[0];
				},
				"queue", a -> {
					abgeschickt = true;
					return null;
				}));
		final Guild server = Attrappen.attrappe(Guild.class, "server", eigenes, Map.of(
				"getName", x -> "Testserver",
				"updateCommands", x -> aktion[0]));
		CommandRegistry.register(server);
	}

	private SlashCommandData befehl(String name) {
		return angemeldet.stream().filter(c -> c.getName().equals(name)).findFirst().orElseThrow();
	}

	@Test
	@DisplayName("Angemeldet wird genau die Menge der sieben Befehle, ihre Namen kommen aus den Handler-Konstanten, alles in einem Schwung")
	void befehlsnamen() {
		assertTrue(abgeschickt, "updateCommands muss abgeschickt werden");
		assertEquals(Set.of(PanelCommand.NAME, MenuCommand.NAME, LegacyCommand.NAME, TicketCommand.NAME,
				ConfigCommand.NAME, AdoptCommand.NAME, TranscriptCommand.NAME),
				angemeldet.stream().map(CommandData::getName).collect(Collectors.toSet()));
		assertEquals(7, angemeldet.size(), "kein Befehl doppelt");
		assertEquals(Set.of("panel", "menu", "altdaten", "ticket", "ticketconfig", "uebernehmen", "transcript"),
				angemeldet.stream().map(CommandData::getName).collect(Collectors.toSet()));
	}

	@Test
	@DisplayName("Verwaltungsbefehle (panel, menu, altdaten, ticketconfig, uebernehmen) sind nur mit „Server verwalten“ freigegeben")
	void verwaltungNurMitServerVerwalten() {
		final DefaultMemberPermissions erwartet = DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER);
		for (final String name : List.of("panel", "menu", "altdaten", "ticketconfig", "uebernehmen")) {
			assertEquals(erwartet.getPermissionsRaw(), befehl(name).getDefaultPermissions().getPermissionsRaw(), name);
		}
	}

	@Test
	@DisplayName("ticket und transcript sind für alle freigegeben (das Recht entscheidet der Bot nach Rollen)")
	void ticketUndTranscriptFuerAlle() {
		assertEquals(DefaultMemberPermissions.ENABLED.getPermissionsRaw(), befehl("ticket").getDefaultPermissions().getPermissionsRaw());
		assertEquals(DefaultMemberPermissions.ENABLED.getPermissionsRaw(), befehl("transcript").getDefaultPermissions().getPermissionsRaw());
	}

	/** „befehl/unter: name:TYP[!=Pflicht]“ — in Reihenfolge der Anmeldung. */
	private Map<String, List<String>> ist() {
		final Map<String, List<String>> aus = new TreeMap<>();
		for (final SlashCommandData c : angemeldet) {
			for (final SubcommandData s : c.getSubcommands()) {
				aus.put(c.getName() + "/" + s.getName(), s.getOptions().stream()
						.map(o -> o.getName() + ":" + o.getType() + (o.isRequired() ? "!" : ""))
						.collect(Collectors.toList()));
			}
		}
		return aus;
	}

	@Test
	@DisplayName("Unterbefehle und Optionen (Name, Typ, Pflicht) entsprechen dem, was die Handler auslesen")
	void unterbefehleUndOptionen() {
		final Map<String, List<String>> soll = new TreeMap<>();
		soll.put("panel/erstellen", List.of("name:STRING!"));
		soll.put("panel/liste", List.of());
		soll.put("panel/zeigen", List.of("panel:STRING!"));
		soll.put("panel/setzen", List.of("panel:STRING!", "feld:STRING!", "wert:STRING!"));
		soll.put("panel/rolle", List.of("panel:STRING!", "rolle:ROLE!", "art:STRING", "entfernen:BOOLEAN"));
		soll.put("menu/erstellen", List.of("kanal:CHANNEL!", "stil:STRING"));
		soll.put("menu/text", List.of("menu:INTEGER!", "text:STRING!", "titel:STRING", "platzhalter:STRING"));
		soll.put("menu/hinzufuegen", List.of("menu:INTEGER!", "panel:STRING!", "label:STRING", "emoji:STRING", "beschreibung:STRING"));
		soll.put("menu/entfernen", List.of("menu:INTEGER!", "panel:STRING!"));
		soll.put("menu/posten", List.of("menu:INTEGER!"));
		soll.put("menu/liste", List.of());
		soll.put("altdaten/importieren", List.of("kanal:CHANNEL!"));
		soll.put("altdaten/stand", List.of());
		soll.put("ticket/beanspruchen", List.of());
		soll.put("ticket/freigeben", List.of());
		soll.put("ticket/hinzufuegen", List.of("user:USER!"));
		soll.put("ticket/entfernen", List.of("user:USER!"));
		soll.put("ticket/umbenennen", List.of("name:STRING!"));
		soll.put("ticket/verifizierung", List.of());
		soll.put("ticket/wiedereroeffnen", List.of());
		soll.put("ticket/loeschen", List.of());
		soll.put("ticket/info", List.of());
		soll.put("ticketconfig/zeigen", List.of());
		soll.put("ticketconfig/limit", List.of("anzahl:INTEGER!"));
		soll.put("ticketconfig/sperren", List.of("wen:MENTIONABLE!", "grund:STRING"));
		soll.put("ticketconfig/entsperren", List.of("wen:MENTIONABLE!"));
		soll.put("ticketconfig/sperrliste", List.of());
		soll.put("uebernehmen/vorschau", List.of());
		soll.put("uebernehmen/ausfuehren", List.of());
		soll.put("transcript/hier", List.of());
		soll.put("transcript/holen", List.of("id:INTEGER!"));
		soll.put("transcript/suchen", List.of("suche:STRING!"));
		assertEquals(soll, ist());
	}

	@Test
	@DisplayName("Autovervollständigung hängt nur an Optionen „panel“ der Befehle panel und menu — dort, wo die Handler antworten")
	void autovervollstaendigungNurPanel() {
		for (final SlashCommandData c : angemeldet) {
			for (final SubcommandData s : c.getSubcommands()) {
				for (final OptionData o : s.getOptions()) {
					if (o.isAutoComplete()) {
						assertEquals("panel", o.getName(), c.getName() + "/" + s.getName());
						assertTrue(Set.of("panel", "menu").contains(c.getName()), c.getName());
					}
					if (o.getName().equals("panel") && (c.getName().equals("panel") || c.getName().equals("menu"))) {
						assertTrue(o.isAutoComplete(), c.getName() + "/" + s.getName() + ": panel ohne Vorschläge");
					}
				}
			}
		}
	}

	@Test
	@DisplayName("Auswahl „feld“ von /panel setzen deckt alle Felder ab, und jeder Wert wird von der Verwaltung erkannt")
	void feldAuswahl() {
		final OptionData feld = befehl("panel").getSubcommands().stream().filter(s -> s.getName().equals("setzen"))
				.findFirst().orElseThrow().getOptions().stream().filter(o -> o.getName().equals("feld")).findFirst().orElseThrow();
		final Set<String> werte = feld.getChoices().stream().map(c -> c.getAsString()).collect(Collectors.toCollection(TreeSet::new));
		final Set<String> felder = Arrays.stream(PanelCommand.Field.values()).map(Enum::name).collect(Collectors.toCollection(TreeSet::new));
		assertEquals(felder, werte);
		for (final String w : werte) {
			assertEquals(w, verwaltung.Verwaltung.feld(w).name());
		}
		assertTrue(feld.getChoices().size() <= 25, "Discord erlaubt höchstens 25 Auswahlwerte");
	}

	@Test
	@DisplayName("Auswahlwerte stil (knoepfe/dropdown) und art (support/ping) werden von den Handlern akzeptiert")
	void auswahlWerte() {
		final OptionData stil = befehl("menu").getSubcommands().get(0).getOptions().stream()
				.filter(o -> o.getName().equals("stil")).findFirst().orElseThrow();
		assertEquals(Set.of("knoepfe", "dropdown"), stil.getChoices().stream().map(c -> c.getAsString()).collect(Collectors.toSet()));
		stil.getChoices().forEach(c -> assertNotNull(verwaltung.Verwaltung.stil(c.getAsString())));
		final OptionData art = befehl("panel").getSubcommands().stream().filter(s -> s.getName().equals("rolle"))
				.findFirst().orElseThrow().getOptions().stream().filter(o -> o.getName().equals("art")).findFirst().orElseThrow();
		assertEquals(Set.of("support", "ping"), art.getChoices().stream().map(c -> c.getAsString()).collect(Collectors.toSet()));
	}

	// -----------------------------------------------------------------------
	// Gegenprobe Anmeldung ↔ Handler: jeder angemeldete Unterbefehl wird gehört
	// -----------------------------------------------------------------------

	private Object wertFuer(OptionData o, Menu menu, long ticketId) {
		return switch (o.getType()) {
			case STRING -> switch (o.getName()) {
				case "panel" -> "slashpanel";
				case "name" -> "neues-panel";
				case "feld" -> "AKTIV";
				case "wert" -> "ja";
				case "text" -> "Beschreibung";
				case "suche" -> "ticket";
				default -> "x";
			};
			case INTEGER -> switch (o.getName()) {
				case "menu" -> menu.id();
				case "id" -> ticketId;
				default -> 3L;
			};
			case BOOLEAN -> Boolean.TRUE;
			case USER, MENTIONABLE -> m(FREMD).getUser();
			case ROLE -> rollen.values().iterator().next();
			case CHANNEL -> ticketKanal;
			default -> throw new IllegalStateException(o.getType().name());
		};
	}

	@Test
	@DisplayName("Jeder angemeldete Unterbefehl mit nur seinen Pflichtoptionen: der Handler erkennt ihn, antwortet und meldet keinen Fehler (Quittungen zurückgehalten)")
	void jederUnterbefehlWirdBedient() {
		final String roleId = neueId();
		final Role rolle = Attrappen.rolle(p, roleId, "Rolle", false);
		rollen.put(roleId, rolle);
		final Menu menu = MenuDao.byId(MenuDao.create(guildId, ticketKanalId, Menu.Style.BUTTONS)).orElseThrow();
		MenuDao.setEmbed(menu.id(), "T", "Text", null, null);
		final long ticketId = TicketDao.create(guildId, panelId, 1, ticketKanalId, "ticket-0001", EROEFFNER);
		TicketDao.close(ticketId, TEAMLER, null, "ticket-closed-0001");

		final Map<String, net.dv8tion.jda.api.hooks.ListenerAdapter> handler = Map.of(
				"panel", new PanelCommand(), "menu", new MenuCommand(), "altdaten", new LegacyCommand(),
				"ticket", new TicketCommand(), "ticketconfig", new ConfigCommand(), "uebernehmen", new AdoptCommand(),
				"transcript", new TranscriptCommand());

		int geprueft = 0;
		for (final SlashCommandData c : angemeldet) {
			for (final SubcommandData s : c.getSubcommands()) {
				p.leeren();
				p.quittungenHalten = true;
				final List<OptionMapping> optionen = new ArrayList<>();
				for (final OptionData o : s.getOptions()) {
					if (o.isRequired()) {
						optionen.add(Attrappen.option(o.getName(), o.getType(), wertFuer(o, menu, ticketId)));
					}
				}
				// (loeschen fragt absichtlich in Fehlerrot nach; verifizierung lehnt das hier geschlossene
				// Ticket ab – den offenen Fall prüft verify.VerifizierungTest.)
				// Rahmen je Befehl: freigeben braucht eine bestehende Betreuung, beanspruchen keine
				TicketDao.setClaim(ticketId, s.getName().equals("freigeben") ? TEAMLER : null);
				final SlashCommandInteractionEvent e = Attrappen.slash(p, c.getName(), s.getName(), optionen, guild,
						m(VERWALTER), ticketKanal);
				handler.get(c.getName()).onEvent(e);
				final String wo = c.getName() + "/" + s.getName() + ":\n" + p;
				assertFalse(p.enthaelt("Unbekannter Unterbefehl"), wo);
				assertTrue(p.enthaelt("ereignis.deferReply"), "der Handler muss antworten oder quittieren — " + wo);
				assertFalse(p.enthaelt("#FEHLER") && !s.getName().equals("loeschen")
						&& !s.getName().equals("verifizierung"), "mit gültigen Pflichtoptionen darf kein Fehler kommen — " + wo);
				geprueft++;
			}
		}
		assertEquals(ist().size(), geprueft);
		// Die Befehle haben nur auf der Datenbank dieses Test-Servers gewirkt; hier nichts mehr am Kanal.
		assertFalse(p.enthaelt("sendMessage"), p.toString());
	}
}
