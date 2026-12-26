package commands;

import java.util.List;
import java.util.Optional;

import javax.annotation.Nonnull;

import db.PanelDao;
import model.Panel;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import util.MessageUtil;
import verwaltung.Verwaltung;

/**
 * Verwaltung der Panels — also der Ticket-Typen.
 *
 * Ein Panel traegt seine gesamte Konfiguration und einen eigenen Zaehler. Ueber
 * ein {@code /menu} wird es den Nutzern angeboten; ohne Menue existiert es
 * weiter, ist aber nicht erreichbar. Genau so legt man ein Panel still, ohne
 * seine Alt-Tickets zu verwaisen.
 */
public class PanelCommand extends ListenerAdapter {

	public static final String NAME = "panel";

	/** Felder, die {@code /panel set} aendern darf, mit ihrer Spalte und ihrem Typ. */
	public enum Field {
		KATEGORIE_OFFEN("category_opened", Kind.TEXT),
		KATEGORIE_GESCHLOSSEN("category_closed", Kind.TEXT),
		NAME_OFFEN("name_pattern_open", Kind.TEXT),
		NAME_GESCHLOSSEN("name_pattern_closed", Kind.TEXT),
		ZAEHLER("counter", Kind.NUMBER),
		STELLEN("counter_padding", Kind.NUMBER),
		WILLKOMMENSTEXT("welcome_text", Kind.TEXT),
		EMBED_TITEL("welcome_embed_title", Kind.TEXT),
		EMBED_TEXT("welcome_embed_text", Kind.TEXT),
		LOG_KANAL("log_channel_id", Kind.TEXT),
		MAX_OFFEN("max_open_per_user", Kind.NUMBER),
		COOLDOWN("cooldown_seconds", Kind.NUMBER),
		SCHLIESSEN_WENN_WEG("close_on_owner_leave", Kind.BOOL),
		WEGGEGANGEN_TEXT("owner_leave_message", Kind.TEXT),
		DM_BEIM_OEFFNEN("dm_on_open", Kind.BOOL),
		DM_BEIM_SCHLIESSEN("dm_on_close", Kind.BOOL),
		/** Knopf „Account verifizieren“ im Ticket (seit 26.12.2026, Vorgabe aus). */
		VERIFIZIERUNG("verify_enabled", Kind.BOOL),
		/** Rolle, die der Bot nach erfolgreicher Verifizierung vergibt (leer = keine). */
		VERIFIZIERT_ROLLE("verify_role_id", Kind.TEXT),
		AKTIV("active", Kind.BOOL);

		public enum Kind {
			TEXT, NUMBER, BOOL
		}

		public final String column;
		public final Kind kind;

		Field(String column, Kind kind) {
			this.column = column;
			this.kind = kind;
		}

		static Optional<Field> of(String raw) {
			for (final Field f : values()) {
				if (f.name().equalsIgnoreCase(raw)) {
					return Optional.of(f);
				}
			}
			return Optional.empty();
		}
	}

	@Override
	public void onSlashCommandInteraction(@Nonnull SlashCommandInteractionEvent event) {
		if (!NAME.equals(event.getName()) || event.getGuild() == null) {
			return;
		}
		final String guildId = event.getGuild().getId();

		switch (String.valueOf(event.getSubcommandName())) {
			case "erstellen" -> create(event, guildId);
			case "liste" -> list(event, guildId);
			case "zeigen" -> show(event, guildId);
			case "setzen" -> set(event, guildId);
			case "rolle" -> role(event, guildId);
			default -> event.reply("Unbekannter Unterbefehl.").setEphemeral(true).queue();
		}
	}

	private void create(SlashCommandInteractionEvent event, String guildId) {
		final Panel panel;
		try {
			panel = Verwaltung.panelErstellen(guildId, event.getOption("name", "", OptionMapping::getAsString));
		} catch (final Verwaltung.Fehler f) {
			event.replyEmbeds(MessageUtil.error(f.getMessage())).setEphemeral(true).queue();
			return;
		}
		Verwaltung.protokoll(event.getGuild(), event.getUser().getId(), "Slash",
				"Panel „" + panel.name() + "“ angelegt (ID " + panel.id() + ")");
		event.replyEmbeds(MessageUtil.embed("Panel angelegt",
				"`" + panel.name() + "` (ID " + panel.id() + ")\n\nJetzt mit `/panel setzen` konfigurieren und mit "
						+ "`/menu hinzufuegen` in ein Menü hängen.",
				0x1ec45c)).setEphemeral(true).queue();
	}

	private void list(SlashCommandInteractionEvent event, String guildId) {
		final List<Panel> panels = PanelDao.byGuild(guildId);
		if (panels.isEmpty()) {
			event.replyEmbeds(MessageUtil.embed("Panels", "Noch keine angelegt.", 0x1ec45c))
					.setEphemeral(true).queue();
			return;
		}
		final StringBuilder sb = new StringBuilder();
		for (final Panel p : panels) {
			sb.append(p.active() ? "🟢 " : "⚪ ")
					.append("`").append(p.name()).append("`")
					.append(" · Zähler ").append(p.counter())
					.append(" · `").append(p.renderName(false, p.counter() + 1, "name")).append("`")
					.append('\n');
		}
		event.replyEmbeds(MessageUtil.embed("Panels (" + panels.size() + ")", sb.toString(), 0x1ec45c))
				.setEphemeral(true).queue();
	}

	private void show(SlashCommandInteractionEvent event, String guildId) {
		final Optional<Panel> maybe = resolve(event, guildId);
		if (maybe.isEmpty()) {
			return;
		}
		final Panel p = maybe.get();
		final String text = """
				**Aktiv:** %s
				**Kategorie offen:** %s
				**Kategorie geschlossen:** %s
				**Namensmuster:** `%s` / `%s`
				**Zähler:** %d (%d Stellen) → nächstes: `%s`
				**Log-Kanal:** %s
				**Limit pro Nutzer:** %d · **Cooldown:** %ds
				**Schließen wenn Eröffner geht:** %s
				**Support-Rollen:** %s
				**Ping-Rollen:** %s
				**Verifizierung im Ticket:** %s"""
				.formatted(
						p.active() ? "ja" : "nein",
						orDash(p.categoryOpened()), orDash(p.categoryClosed()),
						p.namePatternOpen(), p.namePatternClosed(),
						p.counter(), p.counterPadding(), p.renderName(false, p.counter() + 1, "name"),
						p.logChannelId() == null ? "—" : "<#" + p.logChannelId() + ">",
						p.maxOpenPerUser(), p.cooldownSeconds(),
						p.closeOnOwnerLeave() ? "ja" : "nein",
						mentionRoles(PanelDao.supportRoles(p.id())),
						mentionRoles(PanelDao.pingRoles(p.id())),
						p.verifyEnabled()
								? "an" + (p.verifyRoleId() == null ? " (ohne Rolle)" : " → <@&" + p.verifyRoleId() + ">")
								: "aus");
		event.replyEmbeds(MessageUtil.embed("Panel " + p.name(), text, 0x1ec45c)).setEphemeral(true).queue();
	}

	private void set(SlashCommandInteractionEvent event, String guildId) {
		final Optional<Panel> maybe = resolve(event, guildId);
		if (maybe.isEmpty()) {
			return;
		}
		final Panel panel = maybe.get();
		final Object value;
		final Field field;
		try {
			field = Verwaltung.feld(event.getOption("feld", "", OptionMapping::getAsString));
			value = Verwaltung.panelFeldSetzen(event.getGuild(), panel, field,
					event.getOption("wert", "", OptionMapping::getAsString));
		} catch (final Verwaltung.Fehler f) {
			event.replyEmbeds(MessageUtil.error(f.getMessage())).setEphemeral(true).queue();
			return;
		}
		Verwaltung.protokoll(event.getGuild(), event.getUser().getId(), "Slash",
				"Panel „" + panel.name() + "“: " + field.name().toLowerCase() + " = " + (value == null ? "—" : value));
		event.replyEmbeds(MessageUtil.embed("Gespeichert",
				"`" + panel.name() + "` · " + field.name().toLowerCase() + " = `"
						+ (value == null ? "—" : value) + "`",
				0x1ec45c)).setEphemeral(true).queue();
	}

	private void role(SlashCommandInteractionEvent event, String guildId) {
		final Optional<Panel> maybe = resolve(event, guildId);
		if (maybe.isEmpty()) {
			return;
		}
		final Panel panel = maybe.get();
		final var role = event.getOption("rolle").getAsRole();
		final String kind = event.getOption("art", "support", OptionMapping::getAsString);
		final boolean remove = event.getOption("entfernen", false, OptionMapping::getAsBoolean);

		try {
			Verwaltung.panelRolle(event.getGuild(), panel, role.getId(), kind, remove);
		} catch (final Verwaltung.Fehler f) {
			event.replyEmbeds(MessageUtil.error(f.getMessage())).setEphemeral(true).queue();
			return;
		}
		Verwaltung.protokoll(event.getGuild(), event.getUser().getId(), "Slash",
				"Panel „" + panel.name() + "“: Rolle " + role.getName() + " (" + kind + ") "
						+ (remove ? "entfernt" : "hinzugefügt"));
		event.replyEmbeds(MessageUtil.embed("Gespeichert",
				role.getAsMention() + (remove ? " entfernt von " : " hinzugefügt zu ") + "`" + panel.name()
						+ "` (" + kind + ")",
				0x1ec45c)).setEphemeral(true).queue();
	}

	// -----------------------------------------------------------------------

	private Optional<Panel> resolve(SlashCommandInteractionEvent event, String guildId) {
		final String name = event.getOption("panel", "", OptionMapping::getAsString);
		final Optional<Panel> panel = PanelDao.byName(guildId, name);
		if (panel.isEmpty()) {
			event.replyEmbeds(MessageUtil.error("Kein Panel namens `" + name + "`."))
					.setEphemeral(true).queue();
		}
		return panel;
	}

	private static String orDash(String value) {
		return value == null || value.isBlank() ? "—" : "<#" + value + ">";
	}

	private static String mentionRoles(List<String> ids) {
		return ids.isEmpty() ? "—" : String.join(", ", ids.stream().map(i -> "<@&" + i + ">").toList());
	}

	@Override
	public void onCommandAutoCompleteInteraction(@Nonnull CommandAutoCompleteInteractionEvent event) {
		if (!NAME.equals(event.getName()) || event.getGuild() == null) {
			return;
		}
		final String typed = event.getFocusedOption().getValue().toLowerCase();
		if ("panel".equals(event.getFocusedOption().getName())) {
			event.replyChoices(PanelDao.byGuild(event.getGuild().getId()).stream()
					.map(Panel::name)
					.filter(n -> n.toLowerCase().contains(typed))
					.limit(25)
					.map(n -> new Command.Choice(n, n))
					.toList()).queue();
		}
	}
}
