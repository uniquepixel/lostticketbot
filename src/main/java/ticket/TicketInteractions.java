package ticket;

import db.FrageDao;
import model.Frage;
import java.util.HashMap;
import java.util.Map;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.interactions.callbacks.IModalCallback;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import javax.annotation.Nonnull;

import db.GuildConfigDao;
import db.PanelDao;
import db.TicketDao;
import model.GuildConfig;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import panel.MenuRenderer;
import transcript.TranscriptArchiver;
import transcript.TranscriptAusgabe;
import util.Dm;
import util.MessageUtil;

/**
 * Verarbeitet Klicks auf Menues und auf die Knoepfe im Ticket.
 *
 * Alles, was Discord-Aufrufe blockierend absetzt, laeuft in einem eigenen
 * Thread — die Interaktion wird vorher mit {@code deferReply} quittiert, weil
 * Discord sonst nach drei Sekunden abbricht. Kanaele anzulegen dauert
 * regelmaessig laenger.
 */
public class TicketInteractions extends ListenerAdapter {

	public static final String CLOSE_PREFIX = "tb:close:";
	public static final String CLOSE_CONFIRM_PREFIX = "tb:close-confirm:";
	public static final String CLOSE_ABORT = "tb:close-abort";
	public static final String DELETE_CONFIRM_PREFIX = "tb:delete-confirm:";
	public static final String DELETE_PREFIX = "tb:delete:";
	public static final String REOPEN_PREFIX = "tb:reopen:";
	public static final String TRANSCRIPT_PREFIX = "tb:transcript:";

	@Override
	public void onButtonInteraction(@Nonnull ButtonInteractionEvent event) {
		final String id = event.getComponentId();

		if (id.startsWith(MenuRenderer.OPEN_PREFIX)) {
			oeffnenOderFormular(event, parseId(id, MenuRenderer.OPEN_PREFIX));
		} else if (id.startsWith(DELETE_CONFIRM_PREFIX)) {
			handleDeleteConfirmed(event, parseId(id, DELETE_CONFIRM_PREFIX));
		} else if (id.startsWith(DELETE_PREFIX)) {
			askDeleteConfirmation(event, parseId(id, DELETE_PREFIX));
		} else if (id.startsWith(REOPEN_PREFIX)) {
			handleReopen(event, parseId(id, REOPEN_PREFIX));
		} else if (id.startsWith(TRANSCRIPT_PREFIX)) {
			handleTranscript(event, parseId(id, TRANSCRIPT_PREFIX));
		} else if (id.startsWith(CLOSE_CONFIRM_PREFIX)) {
			handleCloseConfirmed(event, parseId(id, CLOSE_CONFIRM_PREFIX));
		} else if (id.startsWith(CLOSE_PREFIX)) {
			askCloseConfirmation(event, parseId(id, CLOSE_PREFIX));
		} else if (id.equals(CLOSE_ABORT)) {
			event.editMessage(new net.dv8tion.jda.api.utils.messages.MessageEditBuilder()
					.setContent("Abgebrochen.").setComponents(List.of()).build()).queue();
		}
	}

	@Override
	public void onStringSelectInteraction(@Nonnull StringSelectInteractionEvent event) {
		if (!event.getComponentId().startsWith(MenuRenderer.SELECT_PREFIX)) {
			return;
		}
		final String value = event.getValues().isEmpty() ? null : event.getValues().get(0);
		if (value == null) {
			return;
		}
		// Das Dropdown behaelt sonst die getroffene Auswahl sichtbar stehen.
		event.getMessage().editMessageComponents(event.getMessage().getComponents()).queue();
		oeffnenOderFormular(event, Long.parseLong(value));
	}

	/**
	 * Hat das Panel Fragen, kommt zuerst das Formular; sonst sofort das Ticket.
	 *
	 * Ein Formular muss die ERSTE Antwort auf die Interaktion sein — nach einem
	 * deferReply geht es nicht mehr. Deshalb wird hier vorab und ohne Thread
	 * geprüft (ein paar schnelle Datenbankabfragen, weit unter drei Sekunden),
	 * ob der Klickende überhaupt öffnen darf.
	 */
	private <T extends IReplyCallback & IModalCallback> void oeffnenOderFormular(T event, long panelId) {
		final List<Frage> fragen = FrageDao.vonPanel(panelId);
		if (fragen.isEmpty()) {
			handleOpen(event, panelId, List.of());
			return;
		}
		final Guild guild = event.getGuild();
		final Member member = event.getMember();
		final Optional<Panel> panel = PanelDao.byId(panelId);
		if (guild == null || member == null || panel.isEmpty()) {
			event.replyEmbeds(MessageUtil.error("Dieser Ticket-Typ existiert nicht mehr.")).setEphemeral(true).queue();
			return;
		}
		final Optional<String> nein = TicketService.pruefeOeffnen(guild, panel.get(), member);
		if (nein.isPresent()) {
			System.out.println("Ticket-Öffnung abgelehnt (" + panel.get().name() + ", "
					+ member.getUser().getName() + ", vor dem Formular): " + nein.get());
			event.replyEmbeds(MessageUtil.error(nein.get())).setEphemeral(true).queue();
			return;
		}
		event.replyModal(Formular.bauen(panel.get(), fragen)).queue();
	}

	@Override
	public void onModalInteraction(@Nonnull ModalInteractionEvent event) {
		if (!event.getModalId().startsWith(Formular.PREFIX)) {
			return;
		}
		final long panelId = parseId(event.getModalId(), Formular.PREFIX);
		final List<Frage> fragen = FrageDao.vonPanel(panelId);
		final Map<String, String> antworten = new HashMap<>();
		for (int i = 0; i < fragen.size(); i++) {
			final ModalMapping wert = event.getValue(Formular.feldId(i));
			if (wert != null) {
				antworten.put(Formular.feldId(i), wert.getAsString());
			}
		}
		handleOpen(event, panelId, Formular.antwortNachrichten(fragen, antworten));
	}

	// -----------------------------------------------------------------------
	// Oeffnen
	// -----------------------------------------------------------------------

	private void handleOpen(IReplyCallback event, long panelId, List<String> formularAntworten) {
		final Guild guild = event.getGuild();
		final Member member = event.getMember();
		if (guild == null || member == null) {
			return;
		}

		// Nur der Klickende sieht die Antwort - eine Fehlermeldung wie "du hast
		// schon ein Ticket" geht niemanden sonst etwas an.
		//
		// Die Arbeit startet erst im Callback der Quittung. Vorher loszulaufen
		// ist ein Rennen: queue() bestaetigt asynchron, und wenn der Hook
		// benutzt wird, bevor die Bestaetigung bei Discord angekommen ist,
		// antwortet Discord mit 10062 "Unknown interaction".
		event.deferReply(true).queue(hook -> util.Hintergrund.starte("ticket-open-" + member.getId(),
				text -> hook.editOriginalEmbeds(MessageUtil.error(text)).queue(),
				() -> {
			final Optional<Panel> maybePanel = PanelDao.byId(panelId);
			if (maybePanel.isEmpty()) {
				event.getHook().editOriginalEmbeds(
						MessageUtil.error("Dieser Ticket-Typ existiert nicht mehr.")).queue();
				return;
			}
			final Panel panel = maybePanel.get();

			final TicketService.OpenResult result;
			try {
				result = TicketService.open(guild, panel, member);
			} catch (final RuntimeException e) {
				System.err.println("Ticket konnte nicht geoeffnet werden: " + e);
				event.getHook().editOriginalEmbeds(
						MessageUtil.error("Beim Anlegen ist etwas schiefgegangen. Bitte melde dich bei der Orga."))
						.queue();
				return;
			}

			if (!result.ok()) {
				// Auch Ablehnungen (Limit, Sperrliste) gehören ins Protokoll — sonst
				// lässt sich später nicht beantworten, warum jemand kein Ticket bekam.
				// Bewusst ohne die Wörter, auf die die Wache ruft.
				System.out.println("Ticket-Öffnung abgelehnt (" + panel.name() + ", "
						+ member.getUser().getName() + "): " + result.error());
				event.getHook().editOriginalEmbeds(MessageUtil.error(result.error())).queue();
				return;
			}

			try {
				postWelcome(result.channel(), panel, member);
			} catch (final RuntimeException e) {
				// Das Ticket steht; ohne diesen Fang hinge nur die Antwort an
				// den Klickenden für immer auf "denkt nach".
				System.err.println("Begrüßung in " + result.channel().getName() + " fehlgeschlagen: " + e);
			}
			// Dieselbe Warteschlange wie die Begrüßung — JDA schickt sie danach.
			for (final String text : formularAntworten) {
				result.channel().sendMessage(text).queue();
			}

			if (panel.dmOnOpen()) {
				Dm.send(member.getUser(), MessageUtil.embed("Ticket geöffnet",
						"Dein Ticket **" + result.channel().getName() + "** auf **"
								+ guild.getName() + "** ist offen. Wir melden uns dort.",
						GuildConfigDao.get(guild.getId()).ticketEmbedColor()));
			}
			event.getHook().editOriginalEmbeds(MessageUtil.embed(null,
					"Dein Ticket wurde geoeffnet: " + result.channel().getAsMention(),
					GuildConfigDao.get(guild.getId()).ticketEmbedColor())).queue();
		}));
	}

	/**
	 * Die erste Nachricht im frisch angelegten Ticket.
	 *
	 * Paketsichtbar statt privat, damit der Ende-zu-Ende-Test sie gegen echtes
	 * Discord pruefen kann. Ausgeloest wird sie sonst nur durch einen
	 * Knopfdruck, und genau den kann ein Bot nicht simulieren — die Nachricht
	 * waere damit ausgerechnet an der Stelle ungetestet, die jeder Bewerber als
	 * erstes sieht.
	 */
	void postWelcome(TextChannel channel, Panel panel, Member owner) {
		final GuildConfig config = GuildConfigDao.get(panel.guildId());

		final List<String> mentions = new ArrayList<>();
		// Den Eroeffner nur dann separat anpingen, wenn der Willkommenstext ihn
		// nicht ohnehin schon erwaehnt. Sonst steht er zweimal in derselben
		// Nachricht — "@Simon\nHey @Simon, danke fuer deine Bewerbung" — und
		// bekommt zwei Benachrichtigungen fuer ein Ticket.
		if (!erwaehntEroeffner(panel.welcomeText())) {
			mentions.add(owner.getAsMention());
		}
		for (final String roleId : PanelDao.pingRoles(panel.id())) {
			final var role = channel.getGuild().getRoleById(roleId);
			if (role != null) {
				mentions.add(role.getAsMention());
			}
		}

		final String body = MessageUtil.fill(panel.welcomeText(), owner.getAsMention(), panel.name());
		final StringBuilder content = new StringBuilder(String.join(" ", mentions));
		if (!body.isBlank()) {
			if (content.length() > 0) {
				content.append('\n');
			}
			content.append(body);
		}

		final String title = panel.welcomeEmbedTitle() != null && !panel.welcomeEmbedTitle().isBlank()
				? panel.welcomeEmbedTitle()
				: panel.name();

		// Der einzige Ort, an dem ein Ping gewollt ist: der Eroeffner und die
		// zustaendigen Rollen sollen mitbekommen, dass es losgeht. Ueberall
		// sonst gilt die stille Voreinstellung aus Bot.main.
		channel.sendMessage(new MessageCreateBuilder()
				.setAllowedMentions(java.util.EnumSet.of(
						net.dv8tion.jda.api.entities.Message.MentionType.USER,
						net.dv8tion.jda.api.entities.Message.MentionType.ROLE))
				.setContent(content.toString())
				.setEmbeds(MessageUtil.embed(title,
						MessageUtil.fill(panel.welcomeEmbedText(), owner.getAsMention(), panel.name()),
						config.ticketEmbedColor()))
				.setComponents(ActionRow.of(closeButton(channel)))
				.build())
				.queue();
	}

	/**
	 * Erwaehnt der Willkommenstext den Eroeffner selbst?
	 *
	 * Sowohl {@code {user}} als Platzhalter als auch eine bereits eingesetzte
	 * Erwaehnung zaehlen — letzteres kommt vor, wenn ein Text aus einer
	 * bestehenden Nachricht uebernommen wurde.
	 */
	static boolean erwaehntEroeffner(String willkommenstext) {
		if (willkommenstext == null || willkommenstext.isBlank()) {
			return false;
		}
		return willkommenstext.contains("{user}") || willkommenstext.matches("(?s).*<@!?\\d+>.*");
	}

	private Button closeButton(TextChannel channel) {
		final long ticketId = TicketDao.byChannel(channel.getId()).map(Ticket::id).orElse(0L);
		return Button.secondary(CLOSE_PREFIX + ticketId, "Schließen").withEmoji(Emoji.fromUnicode("🔒"));
	}

	// -----------------------------------------------------------------------
	// Schliessen
	// -----------------------------------------------------------------------

	/**
	 * Schliessen ist nicht umkehrbar ohne Aufwand, deshalb erst nachfragen.
	 * Ticket Tool macht das genauso.
	 */
	private void askCloseConfirmation(ButtonInteractionEvent event, long ticketId) {
		event.reply("Soll dieses Ticket wirklich geschlossen werden?")
				.setEphemeral(true)
				.setComponents(ActionRow.of(
						Button.danger(CLOSE_CONFIRM_PREFIX + ticketId, "Ja, schließen"),
						Button.secondary(CLOSE_ABORT, "Abbrechen")))
				.queue();
	}

	private void handleCloseConfirmed(ButtonInteractionEvent event, long ticketId) {
		final Guild guild = event.getGuild();
		final Member closer = event.getMember();
		if (guild == null || closer == null) {
			return;
		}
		// Siehe handleOpen: erst die Quittung abwarten, dann arbeiten.
		event.deferEdit().queue(hook -> util.Hintergrund.starte("ticket-close-" + ticketId,
				text -> hook.editOriginal(text).setComponents(List.of()).queue(),
				() -> {
			final Optional<Ticket> maybeTicket = TicketDao.byId(ticketId);
			if (maybeTicket.isEmpty() || !maybeTicket.get().isOpen()) {
				event.getHook().editOriginal("Dieses Ticket ist bereits geschlossen.")
						.setComponents(List.of()).queue();
				return;
			}
			final Ticket ticket = maybeTicket.get();
			final Optional<Panel> panel = ticket.panelId() == null
					? Optional.empty()
					: PanelDao.byId(ticket.panelId());
			if (panel.isEmpty()) {
				event.getHook().editOriginal("Das zugehoerige Panel existiert nicht mehr — bitte manuell schliessen.")
						.setComponents(List.of()).queue();
				return;
			}

			try {
				if (!TicketService.close(guild, ticket, panel.get(), closer.getId(), null)) {
					// Ein zweiter Klick auf "Ja, schließen", während der erste lief.
					event.getHook().editOriginal("Dieses Ticket ist bereits geschlossen.")
							.setComponents(List.of()).queue();
					return;
				}
				// Nach dem Schliessen neu laden: der Kanalname hat sich geaendert,
				// und genau der soll im Archiv und im Log stehen.
				TicketDao.byId(ticketId).ifPresent(closed -> {
					TranscriptArchiver.archive(guild, closed, panel.get(), closer.getId());
					final TextChannel kanal = guild.getTextChannelById(closed.channelId());
					if (kanal != null) {
						postCloseNotice(kanal, closed, closer.getId());
					}
				});
				event.getHook().editOriginal("Ticket geschlossen.").setComponents(List.of()).queue();
			} catch (final RuntimeException e) {
				System.err.println("Ticket " + ticketId + " konnte nicht geschlossen werden: " + e);
				event.getHook().editOriginal("Das Schliessen ist fehlgeschlagen: " + e.getMessage())
						.setComponents(List.of()).queue();
			}
		}));
	}

	/**
	 * Die Nachricht, die im geschlossenen Ticket stehen bleibt.
	 *
	 * Bewusst eine gewoehnliche Kanalnachricht und keine fluechtige Antwort:
	 * sie gilt allen im Ticket und steht morgen noch da. Daran haengen die
	 * Knoepfe — Transcript holen, wieder oeffnen, loeschen. Ticket Tool macht
	 * es genauso, und niemand soll sich dafuer einen Befehl merken muessen.
	 *
	 * Der Loeschknopf ist fuer alle sichtbar, wirkt aber nur beim Team. Ihn zu
	 * verstecken hiesse, ihn an die Rolle des Betrachters zu binden — dieselbe
	 * Nachricht kann Discord aber nicht zwei Leuten verschieden zeigen.
	 */
	public static void postCloseNotice(TextChannel channel, Ticket ticket, String closerId) {
		final GuildConfig config = GuildConfigDao.get(ticket.guildId());
		final String von = closerId == null
				? "Automatisch geschlossen"
				: "Geschlossen von <@" + closerId + ">";

		channel.sendMessageEmbeds(MessageUtil.embed(TranscriptArchiver.SCHLIESSNACHRICHT_TITEL,
				von + ".\n\nDer Verlauf ist gesichert. **Löschen** entfernt den Kanal endgültig — "
						+ "das Transcript bleibt auch danach abrufbar.",
				config.ticketEmbedColor()))
				.setComponents(ActionRow.of(
						Button.secondary(TRANSCRIPT_PREFIX + ticket.id(), "Transcript")
								.withEmoji(Emoji.fromUnicode("\uD83D\uDCC4")),
						Button.success(REOPEN_PREFIX + ticket.id(), "Wieder öffnen")
								.withEmoji(Emoji.fromUnicode("\uD83D\uDD13")),
						Button.danger(DELETE_PREFIX + ticket.id(), "Löschen")
								.withEmoji(Emoji.fromUnicode("\uD83D\uDDD1"))))
				.queue(ok -> {
				}, err -> System.err.println("Schliessnachricht in " + ticket.channelName()
						+ " fehlgeschlagen: " + err.getMessage()));
	}

	// -----------------------------------------------------------------------
	// Transcript und Wiedereroeffnen ueber die Knoepfe
	// -----------------------------------------------------------------------

	private void handleTranscript(ButtonInteractionEvent event, long ticketId) {
		final Guild guild = event.getGuild();
		if (guild == null) {
			return;
		}
		// Nur fuer den Klickenden: die Datei enthaelt den ganzen Verlauf.
		event.deferReply(true).queue(hook -> util.Hintergrund.starte("transcript-" + ticketId,
				text -> hook.editOriginalEmbeds(MessageUtil.error(text)).queue(),
				() -> {
			final Optional<Ticket> ticket = TicketDao.byId(ticketId);
			if (ticket.isEmpty()) {
				hook.editOriginalEmbeds(MessageUtil.error("Dieses Ticket gibt es nicht mehr.")).queue();
				return;
			}
			try {
				TranscriptAusgabe.senden(hook, guild, ticket.get(), event.getUser().getId());
			} catch (final RuntimeException e) {
				System.err.println("Transcript fuer " + ticketId + " fehlgeschlagen: " + e);
				hook.editOriginalEmbeds(MessageUtil.error(
						"Das Transcript konnte nicht erzeugt werden.")).queue();
			}
		}));
	}

	private void handleReopen(ButtonInteractionEvent event, long ticketId) {
		final Guild guild = event.getGuild();
		final Member member = event.getMember();
		if (guild == null || member == null) {
			return;
		}

		event.deferReply(true).queue(hook -> util.Hintergrund.starte("ticket-reopen-" + ticketId,
				text -> hook.editOriginalEmbeds(MessageUtil.error(text)).queue(),
				() -> {
			final Optional<Ticket> maybeTicket = TicketDao.byId(ticketId);
			if (maybeTicket.isEmpty()) {
				hook.editOriginalEmbeds(MessageUtil.error("Dieses Ticket gibt es nicht mehr.")).queue();
				return;
			}
			final Ticket ticket = maybeTicket.get();

			if (!Visibility.darfVerwalten(guild, ticket, member)) {
				hook.editOriginalEmbeds(MessageUtil.error(
						"Tickets wieder öffnen darf nur das Team dieses Bereichs.")).queue();
				return;
			}
			if (ticket.isOpen()) {
				hook.editOriginalEmbeds(MessageUtil.error("Dieses Ticket ist bereits offen.")).queue();
				return;
			}
			final Optional<Panel> panel = ticket.panelId() == null
					? Optional.empty()
					: PanelDao.byId(ticket.panelId());
			if (panel.isEmpty()) {
				hook.editOriginalEmbeds(MessageUtil.error(
						"Das zugehörige Panel gibt es nicht mehr.")).queue();
				return;
			}

			try {
				TicketService.reopen(guild, ticket, panel.get());
				// Die Knoepfe an dieser Nachricht passen jetzt nicht mehr: das
				// Ticket ist offen, und ein Loeschknopf mitten im laufenden
				// Gespraech ist eine Falle.
				event.getMessage().editMessageComponents(List.of()).queue(ok -> {
				}, err -> {
				});
				hook.editOriginalEmbeds(MessageUtil.embed(null,
						"Ticket wieder geöffnet.", 0x1ec45c)).queue();
			} catch (final RuntimeException e) {
				System.err.println("Wiedereroeffnen von " + ticketId + " fehlgeschlagen: " + e);
				hook.editOriginalEmbeds(MessageUtil.error(
						"Wiedereröffnen fehlgeschlagen: " + e.getMessage())).queue();
			}
		}));
	}

	// -----------------------------------------------------------------------
	// Loeschen
	// -----------------------------------------------------------------------

	/**
	 * Fragt nach, bevor geloescht wird — dieselbe Rueckfrage wie bei
	 * {@code /ticket loeschen}, nur ueber den Knopf ausgeloest.
	 *
	 * Die Rueckfrage sieht nur der Klickende; die Schliessnachricht bleibt fuer
	 * alle stehen.
	 */
	private void askDeleteConfirmation(ButtonInteractionEvent event, long ticketId) {
		final Guild guild = event.getGuild();
		final Member member = event.getMember();
		if (guild == null || member == null) {
			return;
		}
		final Optional<Ticket> ticket = TicketDao.byId(ticketId);
		if (ticket.isEmpty()) {
			event.replyEmbeds(MessageUtil.error("Dieses Ticket gibt es nicht mehr."))
					.setEphemeral(true).queue();
			return;
		}
		if (!Visibility.darfVerwalten(guild, ticket.get(), member)) {
			event.replyEmbeds(MessageUtil.error(
					"Tickets löschen darf nur das Team dieses Bereichs."))
					.setEphemeral(true).queue();
			return;
		}

		event.replyEmbeds(MessageUtil.error(
				"**" + ticket.get().channelName() + "** wirklich löschen?\n\n"
						+ "Der Verlauf wird vorher gesichert und bleibt über "
						+ "`/transcript holen id:" + ticketId + "` abrufbar.\n\n"
						+ "Der Kanal selbst ist danach weg — das lässt sich nicht rückgängig machen."))
				.setEphemeral(true)
				.setComponents(ActionRow.of(
						Button.danger(DELETE_CONFIRM_PREFIX + ticketId, "Ja, löschen"),
						Button.secondary(CLOSE_ABORT, "Abbrechen")))
				.queue();
	}

	/**
	 * Fuehrt das Loeschen aus, nachdem im Befehl nachgefragt wurde.
	 *
	 * Die Antwort geht raus, BEVOR der Kanal faellt: sie haengt an genau diesem
	 * Kanal und laesst sich danach nicht mehr bearbeiten.
	 */
	private void handleDeleteConfirmed(ButtonInteractionEvent event, long ticketId) {
		final Guild guild = event.getGuild();
		final Member member = event.getMember();
		if (guild == null || member == null) {
			return;
		}

		event.deferEdit().queue(hook -> util.Hintergrund.starte("ticket-delete-" + ticketId,
				text -> hook.editOriginal(text).setComponents(List.of()).queue(),
				() -> {
			final Optional<Ticket> maybeTicket = TicketDao.byId(ticketId);
			if (maybeTicket.isEmpty()) {
				event.getHook().editOriginal("Dieses Ticket gibt es nicht mehr.")
						.setComponents(List.of()).queue();
				return;
			}
			final Ticket ticket = maybeTicket.get();

			// Zweite Pruefung: die Frage sah nur der Aufrufer, aber zwischen
			// Frage und Klick kann sich seine Rolle geaendert haben.
			if (!Visibility.darfVerwalten(guild, ticket, member)) {
				event.getHook().editOriginal("Dafür fehlt dir die Berechtigung.")
						.setComponents(List.of()).queue();
				return;
			}

			final Panel panel = ticket.panelId() == null
					? null
					: PanelDao.byId(ticket.panelId()).orElse(null);

			try {
				event.getHook().editOriginal("Verlauf wird gesichert, dann fällt der Kanal.")
						.setComponents(List.of()).complete();
				if (!TicketService.delete(guild, ticket, panel, member.getId())) {
					// Ein zweiter Klick auf "Ja, löschen", während der erste lief.
					event.getHook().editOriginal("Dieses Ticket ist bereits gelöscht.")
							.setComponents(List.of()).queue(ok -> {
							}, err -> {
							});
					return;
				}
				System.out.println("Ticket " + ticket.channelName() + " gelöscht von "
						+ member.getUser().getName());
			} catch (final RuntimeException e) {
				System.err.println("Ticket " + ticketId + " konnte nicht gelöscht werden: " + e);
				event.getHook().editOriginal("Das Löschen ist fehlgeschlagen: " + e.getMessage())
						.setComponents(List.of()).queue(ok -> {
						}, err -> {
						});
			}
		}));
	}

	private static long parseId(String componentId, String prefix) {
		try {
			return Long.parseLong(componentId.substring(prefix.length()));
		} catch (final NumberFormatException e) {
			return -1;
		}
	}
}
