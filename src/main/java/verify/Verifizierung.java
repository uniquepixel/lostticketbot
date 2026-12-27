package verify;

import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.annotation.Nonnull;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import ticket.TicketService;
import transcript.TranscriptRecorder;
import util.DiscordLog;
import util.Hintergrund;
import util.MessageUtil;
import verwaltung.Verwaltung;

/**
 * Verifizierung im Ticket (Auftrag ticket-verify, 26.12.2026): Bewerber verknüpfen ihren
 * Clash-of-Clans-Account per Knopf „Account verifizieren“ und Formular (Tag, API-Token),
 * statt dafür in {@code #verifizierung} auf LOST Family zu gehen.
 *
 * <ul>
 * <li><b>Wann:</b> je Panel schaltbar ({@code VERIFIZIERUNG}, Vorgabe aus). Die Anleitung kommt
 * von selbst genau einmal: sobald der Ersteller zwei Bilder geschickt hat (Dorf und Profil), sonst
 * {@value #WARTEZEIT_S} Sekunden nach dem ersten – Vermerk und Fälligkeit stehen in der Datenbank
 * ({@code ticket_verify_hint}, {@code ticket_verify_wartet}), überstehen also einen Neustart. Die
 * Anleitung pingt den Ersteller (einzige Ausnahme, siehe {@link #anleitung}). Das Team schickt sie mit
 * {@code /ticket verifizierung} jederzeit.</li>
 * <li><b>Wer:</b> nur der Eröffner, nur im offenen Ticket; mehrere Accounts nacheinander gehen.
 * Höchstens {@link Versuchsbremse#MAX} Versuche in zehn Minuten.</li>
 * <li><b>Knopf ohne Zustand:</b> die ID trägt nur die Ticket-ID; alles andere wird beim Klick
 * aus der Datenbank gelesen.</li>
 * <li><b>Prüfen und Verknüpfen</b> macht der LOST Manager ({@link LostManagerKlient}).</li>
 * <li><b>Der API-Token</b> steht nur im Formular und in der einen Anfrage an den LOST Manager –
 * nie im Kanal, Log, in der Datenbank oder einer Fehlermeldung. Formulare sind keine Nachrichten,
 * der Mitschnitt sieht sie nicht.</li>
 * <li><b>Erfolg:</b> Rolle {@code VERIFIZIERT_ROLLE} des Panels (falls gesetzt) und eine sichtbare
 * Zeile im Ticket (Name, Tag, Rathaus). Der Spitzname bleibt. Die Zeile pingt niemanden.</li>
 * </ul>
 */
public class Verifizierung extends ListenerAdapter {

	public static final String KNOPF_PREFIX = "tb:verify:";
	public static final String FORM_PREFIX = "tb:verify-form:";
	static final String FELD_TAG = "tag";
	static final String FELD_TOKEN = "token";
	static final int FARBE = 0x1ec45c;
	static final int FARBE_HINWEIS = 0xE67E22;

	static final Versuchsbremse BREMSE = new Versuchsbremse();

	private static final ExecutorService ARBEIT = Executors.newSingleThreadExecutor(r -> {
		final Thread t = new Thread(r, "verify-anleitung");
		t.setDaemon(true);
		return t;
	});

	// -----------------------------------------------------------------------
	// Die Anleitung
	// -----------------------------------------------------------------------

	static final String ANLEITUNG = """
			Damit wir deinen Clash-of-Clans-Account zuordnen können, verifiziere ihn bitte direkt hier im Ticket:

			**1.** Im Spiel: **Einstellungen › Mehr Einstellungen**, ganz nach unten zu **API-Token** und ihn kopieren.
			**2.** Unten auf **Account verifizieren** tippen und deinen **Spielertag** (im Profil oben links, unter deinem Namen) und den Token eintragen.

			Der Token gilt nur kurz – kopier ihn direkt vorher. Bitte **nicht in den Chat** schreiben, nur ins Fenster.
			Mehrere Accounts? Einfach nacheinander verifizieren.""";

	/** Wartezeit nach dem ersten Bild, bis die Anleitung auch ohne zweites kommt (Orga, Nachtrag 2). */
	static final int WARTEZEIT_S = 180;

	/**
	 * Die Anleitung samt Knopf. <b>Bewusste, enge Ausnahme von „der Bot pingt nie“</b> (Orga-Wunsch,
	 * 26.12.2026): sie erwähnt den Ticket-Ersteller mit {@code <@id>} und pingt ihn wirklich. Erlaubt
	 * ist ausschließlich diese eine User-ID – keine Rollen, kein everyone/here, keine anderen Nutzer.
	 */
	public static MessageCreateData anleitung(long ticketId, String erstellerId) {
		final MessageCreateBuilder b = new MessageCreateBuilder()
				.setEmbeds(MessageUtil.embed("Account verifizieren", ANLEITUNG, FARBE))
				.setComponents(ActionRow.of(Button.success(KNOPF_PREFIX + ticketId, "Account verifizieren")))
				.setAllowedMentions(java.util.EnumSet.noneOf(Message.MentionType.class));
		if (erstellerId != null && erstellerId.matches("\\d{15,20}")) {
			b.setContent("<@" + erstellerId + ">").mentionUsers(erstellerId);
		}
		return b.build();
	}

	/** Schickt die Anleitung und vermerkt sie (Team-Befehl: auch bei Panel aus, auch ein zweites Mal). */
	public static void anleitungSenden(TextChannel kanal, Ticket ticket) {
		Database.update("INSERT INTO ticket_verify_hint (ticket_id) VALUES (?) ON CONFLICT (ticket_id) DO NOTHING",
				ticket.id());
		Database.update("DELETE FROM ticket_verify_wartet WHERE ticket_id = ?", ticket.id());
		kanal.sendMessage(anleitung(ticket.id(), ticket.ownerId())).queue(
				m -> vermerkeNachricht(ticket.id(), m.getId()),
				e -> System.err.println("Verifizierung: Anleitung in " + kanal.getName() + " nicht gesendet: "
						+ e.getMessage()));
	}

	/** Gilt die Anleitung von selbst für dieses Ticket und diesen Autor? */
	static boolean betrifft(Ticket t, Panel p, String autorId) {
		return t != null && p != null && t.status() == Ticket.Status.OPEN && p.verifyEnabled()
				&& autorId != null && autorId.equals(t.ownerId());
	}

	/**
	 * Vermerkt die Anleitung als gesendet – genau eine Zeile je Ticket ({@code ON CONFLICT}). Nur wer
	 * diesen Vermerk bekommt, sendet; so gibt es auch dann nur eine, wenn Zeitablauf und zweites Bild
	 * zusammenfallen.
	 */
	static boolean anleitungBeanspruchen(long ticketId) {
		return Database.update("INSERT INTO ticket_verify_hint (ticket_id) VALUES (?) ON CONFLICT (ticket_id) DO NOTHING",
				ticketId) == 1;
	}

	/**
	 * Zählt {@code anzahl} Bilder des Autors. Ab insgesamt zwei Bildern (Dorf und Profil, auch in
	 * getrennten Nachrichten) wird die Anleitung sofort beansprucht ({@code true} = jetzt senden). Beim
	 * ersten Bild steht in {@code ticket_verify_wartet} eine Fälligkeit in {@link #WARTEZEIT_S}
	 * Sekunden – in der Datenbank, damit sie einen Neustart übersteht.
	 */
	static boolean bilderZaehlen(Ticket t, Panel p, String autorId, int anzahl) {
		if (anzahl <= 0 || !betrifft(t, p, autorId)
				|| Database.count("SELECT COUNT(*) FROM ticket_verify_hint WHERE ticket_id = ?", t.id()) > 0) {
			return false;
		}
		final int bilder = Database.queryOne("INSERT INTO ticket_verify_wartet (ticket_id, bilder, faellig_at) "
				+ "VALUES (?, ?, CURRENT_TIMESTAMP + make_interval(secs => ?)) ON CONFLICT (ticket_id) "
				+ "DO UPDATE SET bilder = ticket_verify_wartet.bilder + EXCLUDED.bilder RETURNING bilder",
				rs -> rs.getInt(1), t.id(), anzahl, WARTEZEIT_S).orElse(0);
		if (bilder < 2) {
			return false;
		}
		Database.update("DELETE FROM ticket_verify_wartet WHERE ticket_id = ?", t.id());
		return anleitungBeanspruchen(t.id());
	}

	static void vormerkungZuruecknehmen(long ticketId) {
		Database.update("DELETE FROM ticket_verify_hint WHERE ticket_id = ? AND message_id IS NULL", ticketId);
	}

	static void vermerkeNachricht(long ticketId, String messageId) {
		Database.update("UPDATE ticket_verify_hint SET message_id = ? WHERE ticket_id = ?", messageId, ticketId);
	}

	/** Bild im Sinne der Anleitung: Bilddateien nach Typ oder Endung. */
	static boolean istBild(String dateiname, String typ) {
		if (typ != null && typ.toLowerCase(Locale.ROOT).startsWith("image/")) {
			return true;
		}
		final String n = dateiname == null ? "" : dateiname.toLowerCase(Locale.ROOT);
		return n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".webp")
				|| n.endsWith(".gif") || n.endsWith(".heic") || n.endsWith(".heif");
	}

	@Override
	public void onMessageReceived(@Nonnull MessageReceivedEvent event) {
		if (!event.isFromGuild() || event.getAuthor().isBot() || event.isWebhookMessage()) {
			return;
		}
		if (!(event.getChannel() instanceof TextChannel kanal)) {
			return; // Threads im Ticket: die Anleitung gehört in den Ticketkanal selbst
		}
		final Message m = event.getMessage();
		final int bilder = (int) TranscriptRecorder.anhaengeVon(m).stream()
				.filter(a -> istBild(a.getFileName(), a.getContentType())).count();
		if (bilder == 0) {
			return;
		}
		final String autor = event.getAuthor().getId();
		ARBEIT.execute(() -> bearbeiteBilder(kanal, autor, bilder));
	}

	/** Nach {@code anzahl} Bildern des Autors im Kanal: zählen, ab dem zweiten die Anleitung schicken. */
	void bearbeiteBilder(TextChannel kanal, String autorId, int anzahl) {
		try {
			final Optional<Ticket> t = TicketDao.byChannel(kanal.getId());
			if (t.isEmpty() || t.get().panelId() == null) {
				return;
			}
			final Optional<Panel> p = PanelDao.byId(t.get().panelId());
			if (p.isEmpty() || !bilderZaehlen(t.get(), p.get(), autorId, anzahl)) {
				return;
			}
			senden(kanal, t.get(), "zwei Bilder des Erstellers");
		} catch (final Throwable e) {
			System.err.println("Verifizierung: Anleitung nicht geprüft (" + e.getClass().getSimpleName() + ": "
					+ e.getMessage() + ")");
		}
	}

	/** Sendet die schon beanspruchte Anleitung; scheitert das, wird der Vermerk zurückgenommen. */
	private static void senden(TextChannel kanal, Ticket t, String anlass) {
		final long id = t.id();
		kanal.sendMessage(anleitung(id, t.ownerId())).queue(
				m -> vermerkeNachricht(id, m.getId()),
				e -> {
					System.err.println("Verifizierung: Anleitung in " + kanal.getName() + " nicht gesendet: "
							+ e.getMessage());
					vormerkungZuruecknehmen(id);
				});
		DiscordLog.zeile(t.guildId(), "Verifizierung: Anleitung in " + kanal.getName()
				+ " geschickt (" + anlass + ")");
	}

	/**
	 * Arbeitet fällige Wartezeiten der gegebenen Server ab (nur deren Tickets – die Tests teilen sich
	 * die Datenbank mit fremden Server-IDs). Jede Fälligkeit wird beim Nehmen gelöscht, gesendet wird
	 * nur, wenn das Ticket noch offen ist, das Panel die Verifizierung noch an hat, der Ersteller noch
	 * auf dem Server ist und es noch keine Anleitung gab.
	 *
	 * @return Zahl der gesendeten Anleitungen
	 */
	static int faelligeAbarbeiten(java.util.Collection<Guild> gilden) {
		int gesendet = 0;
		for (final Guild g : gilden) {
			final java.util.List<Long> faellig = Database.query("DELETE FROM ticket_verify_wartet w USING tickets t "
					+ "WHERE t.id = w.ticket_id AND t.guild_id = ? AND w.faellig_at <= CURRENT_TIMESTAMP "
					+ "RETURNING w.ticket_id", rs -> rs.getLong(1), g.getId());
			for (final long id : faellig) {
				try {
					final Ticket t = TicketDao.byId(id).orElse(null);
					final Panel p = t == null || t.panelId() == null ? null : PanelDao.byId(t.panelId()).orElse(null);
					if (!betrifft(t, p, t == null ? null : t.ownerId()) || g.getMemberById(t.ownerId()) == null) {
						continue;
					}
					final TextChannel kanal = t.channelId() == null ? null : g.getTextChannelById(t.channelId());
					if (kanal == null || !anleitungBeanspruchen(id)) {
						continue;
					}
					senden(kanal, t, "ein Bild, " + (WARTEZEIT_S / 60) + " Minuten ohne zweites");
					gesendet++;
				} catch (final Throwable e) {
					System.err.println("Verifizierung: fällige Anleitung für Ticket " + id + " nicht geprüft ("
							+ e.getClass().getSimpleName() + ")");
				}
			}
		}
		return gesendet;
	}

	private static final java.util.concurrent.atomic.AtomicBoolean UHR_LAEUFT = new java.util.concurrent.atomic.AtomicBoolean();

	@Override
	public void onReady(@Nonnull net.dv8tion.jda.api.events.session.ReadyEvent event) {
		if (!UHR_LAEUFT.compareAndSet(false, true)) {
			return;
		}
		final net.dv8tion.jda.api.JDA jda = event.getJDA();
		final java.util.concurrent.ScheduledExecutorService uhr = Executors.newSingleThreadScheduledExecutor(r -> {
			final Thread t = new Thread(r, "verify-wartezeit");
			t.setDaemon(true);
			return t;
		});
		uhr.scheduleWithFixedDelay(() -> {
			try {
				faelligeAbarbeiten(jda.getGuilds());
			} catch (final Throwable e) {
				System.err.println("Verifizierung: Wartezeiten nicht geprüft (" + e.getClass().getSimpleName() + ")");
			}
		}, 20, 15, java.util.concurrent.TimeUnit.SECONDS);
	}

	// -----------------------------------------------------------------------
	// Knopf und Formular
	// -----------------------------------------------------------------------

	/** Darf {@code userId} im Kanal {@code kanalId} über diesen Knopf verifizieren? Leer = ja. */
	static Optional<String> darfVerifizieren(Optional<Ticket> ticket, String kanalId, String userId) {
		if (ticket.isEmpty()) {
			return Optional.of("Dieses Ticket gibt es nicht mehr.");
		}
		final Ticket t = ticket.get();
		if (kanalId == null || !kanalId.equals(t.channelId())) {
			return Optional.of("Dieser Knopf gehört zu einem anderen Ticket.");
		}
		if (t.status() != Ticket.Status.OPEN) {
			return Optional.of("Das Ticket ist geschlossen.");
		}
		if (userId == null || !userId.equals(t.ownerId())) {
			return Optional.of("Verifizieren kann sich hier nur, wer das Ticket eröffnet hat.");
		}
		return Optional.empty();
	}

	static String bremsText(long sekunden) {
		final long min = (sekunden + 59) / 60;
		return "Zu viele Versuche. Bitte warte noch " + (min <= 1 ? "etwa eine Minute" : "etwa " + min + " Minuten")
				+ " und versuch es dann nochmal.";
	}

	public static Modal formular(long ticketId) {
		return Modal.create(FORM_PREFIX + ticketId, "Account verifizieren")
				.addComponents(
						ActionRow.of(TextInput.create(FELD_TAG, "Spielertag", TextInputStyle.SHORT)
								.setPlaceholder("#2PQ8LYJUV").setRequiredRange(3, 20).build()),
						ActionRow.of(TextInput.create(FELD_TOKEN, "API-Token", TextInputStyle.SHORT).setPlaceholder("Einstellungen › Mehr Einstellungen › API-Token").setRequiredRange(1, 64).build()))
				.build();
	}

	@Override
	public void onButtonInteraction(@Nonnull ButtonInteractionEvent event) {
		if (!event.getComponentId().startsWith(KNOPF_PREFIX)) {
			return;
		}
		final long ticketId = parseId(event.getComponentId(), KNOPF_PREFIX);
		// Das Formular muss die erste Antwort sein – also ohne Aufschub, nur schnelle Abfragen.
		final Optional<String> nein = darfVerifizieren(ticketId < 0 ? Optional.empty() : TicketDao.byId(ticketId),
				event.getChannel().getId(), event.getUser().getId());
		if (nein.isPresent()) {
			event.replyEmbeds(MessageUtil.error(nein.get())).setEphemeral(true).queue();
			return;
		}
		final long warten = BREMSE.wartezeit(event.getUser().getId());
		if (warten > 0) {
			event.replyEmbeds(MessageUtil.error(bremsText(warten))).setEphemeral(true).queue();
			return;
		}
		event.replyModal(formular(ticketId)).queue();
	}

	@Override
	public void onModalInteraction(@Nonnull ModalInteractionEvent event) {
		if (!event.getModalId().startsWith(FORM_PREFIX)) {
			return;
		}
		final long ticketId = parseId(event.getModalId(), FORM_PREFIX);
		final Optional<Ticket> ticket = ticketId < 0 ? Optional.empty() : TicketDao.byId(ticketId);
		final String userId = event.getUser().getId();
		final Optional<String> nein = darfVerifizieren(ticket, event.getChannel().getId(), userId);
		if (nein.isPresent()) {
			event.replyEmbeds(MessageUtil.error(nein.get())).setEphemeral(true).queue();
			return;
		}
		final long warten = BREMSE.versuch(userId);
		if (warten > 0) {
			event.replyEmbeds(MessageUtil.error(bremsText(warten))).setEphemeral(true).queue();
			return;
		}
		final ModalMapping tagFeld = event.getValue(FELD_TAG);
		final ModalMapping tokenFeld = event.getValue(FELD_TOKEN);
		final String tag = tagFeld == null ? "" : tagFeld.getAsString();
		final String token = tokenFeld == null ? "" : tokenFeld.getAsString();
		final Guild guild = event.getGuild();
		final TextChannel kanal = guild == null ? null : guild.getTextChannelById(ticket.get().channelId());
		event.deferReply(true).queue(hook -> Hintergrund.starte("verify-" + userId,
				text -> hook.editOriginalEmbeds(MessageUtil.error(text)).queue(),
				() -> {
					final Ausgang a = ausfuehren(ticket.get(), userId, tag, token);
					anwenden(guild, kanal, userId, a);
					hook.editOriginalEmbeds(a.erfolg()
							? MessageUtil.embed("Verifiziert", a.antwort(), FARBE)
							: MessageUtil.error(a.antwort())).queue();
					if (a.erfolg() && guild != null) {
						nameErgaenzen(guild, ticketId);
					}
				}), e -> System.err.println("Verifizierung: Formular von " + userId + " nicht quittiert ("
						+ e.getClass().getSimpleName() + ") – nichts geprüft"));
	}

	// -----------------------------------------------------------------------
	// Auswertung – ohne Discord, damit sie sich prüfen lässt
	// -----------------------------------------------------------------------

	/**
	 * @param antwort  ephemere Antwort an den Bewerber
	 * @param sichtbar Zeile im Ticket für alle (Team), sonst null
	 * @param rolle    zu vergebende Rolle, sonst null
	 * @param journal  Zeile fürs Journal/Log (nie mit Token)
	 */
	public record Ausgang(boolean erfolg, String antwort, MessageEmbed sichtbar, String rolle, String journal) {
	}

	/** Fragt den LOST Manager und wertet aus. Langsam – nur nach der Quittung aufrufen. */
	static Ausgang ausfuehren(Ticket ticket, String userId, String tag, String token) {
		final Panel panel = ticket.panelId() == null ? null : PanelDao.byId(ticket.panelId()).orElse(null);
		LostManagerKlient.Antwort a;
		try {
			a = LostManagerKlient.verknuepfen(tag, token, userId);
		} catch (final RuntimeException e) {
			System.err.println("Verifizierung: Aufruf gescheitert (" + e.getClass().getSimpleName() + ")");
			a = LostManagerKlient.Antwort.nur(LostManagerKlient.Ergebnis.NICHT_ERREICHBAR);
		}
		return auswerten(ticket, panel, userId, tag, a);
	}

	static Ausgang auswerten(Ticket ticket, Panel panel, String userId, String eingabeTag, LostManagerKlient.Antwort a) {
		final String tag = a.tag() != null ? a.tag() : kurz(eingabeTag == null ? "" : eingabeTag.strip(), 20);
		final String tagMd = "`" + tag.replace("`", "") + "`";
		final String name = a.name() == null ? null : MarkdownSanitizer.escape(a.name());
		final String account = name == null ? tagMd
				: "**" + name + "** (" + tagMd + (a.rathaus() == null ? "" : ", Rathaus " + a.rathaus()) + ")";
		// Den Tag nur loggen, wenn er nachweislich ein Account ist: wer Tag und Token vertauscht, hätte den
		// Token sonst im Journal und im Log-Kanal (Fremdprüfung 26.12.2026).
		final boolean echterTag = a.ergebnis() == LostManagerKlient.Ergebnis.VERKNUEPFT
				|| a.ergebnis() == LostManagerKlient.Ergebnis.SCHON_DEINER || a.ergebnis() == LostManagerKlient.Ergebnis.ANDERER;
		final String journal = "Verifizierung in " + ticket.channelName() + ": " + userId + " "
				+ (echterTag ? tag : "<Tag nicht geprüft>") + " → " + a.ergebnis();
		return switch (a.ergebnis()) {
			case VERKNUEPFT, SCHON_DEINER -> new Ausgang(true,
					"Dein Account " + account + " ist verifiziert"
							+ (a.ergebnis() == LostManagerKlient.Ergebnis.SCHON_DEINER ? " (war schon mit dir verknüpft)" : "")
							+ ". Weitere Accounts kannst du genauso nacheinander verifizieren.",
					MessageUtil.embed(null, "✅ <@" + userId + "> hat " + account + " verifiziert.", FARBE),
					panel == null ? null : panel.verifyRoleId(), journal);
			case ANDERER -> new Ausgang(false,
					"Der Account " + account + " ist schon mit einem anderen Discord-Konto verknüpft. "
							+ "Das Team sieht sich das an.",
					MessageUtil.embed(null, "⚠️ <@" + userId + "> wollte " + account + " verifizieren – der Account ist im "
							+ "LOST Manager schon mit einem **anderen Discord-Konto** verknüpft. Bitte prüfen.", FARBE_HINWEIS),
					null, journal);
			case TOKEN_FALSCH -> new Ausgang(false,
					"Der API-Token passt nicht zu " + account + ". Er gilt nur kurz – hol dir im Spiel einen frischen "
							+ "(Einstellungen › Mehr Einstellungen › API-Token) und versuch es nochmal.",
					null, null, journal);
			case TAG_UNBEKANNT -> new Ausgang(false,
					"Einen Account mit dem Tag " + tagMd + " gibt es nicht. Den Tag findest du im Profil oben links, "
							+ "unter deinem Namen.",
					null, null, journal);
			case API_GESTOERT -> new Ausgang(false,
					"Clash of Clans antwortet gerade nicht (vielleicht Wartung). Bitte versuch es in ein paar Minuten nochmal.",
					null, null, journal);
			case GEBREMST -> new Ausgang(false, bremsText(Versuchsbremse.FENSTER_MS / 1000), null, null, journal);
			case UNGUELTIG -> new Ausgang(false, "Bitte gib deinen Spielertag und den API-Token ein.", null, null, journal);
			case INTERN, NICHT_ERREICHBAR -> new Ausgang(false,
					"Die Verifizierung ist gerade nicht erreichbar. Bitte versuch es gleich nochmal.", null, null, journal);
		};
	}

	/** Setzt einen Ausgang um: Rolle, sichtbare Zeile, Journal. */
	static void anwenden(Guild guild, TextChannel kanal, String userId, Ausgang a) {
		DiscordLog.zeile(guild == null ? null : guild.getId(), a.journal());
		if (a.rolle() != null && guild != null) {
			rolleVergeben(guild, userId, a.rolle());
		}
		if (a.sichtbar() != null && kanal != null) {
			kanal.sendMessageEmbeds(a.sichtbar()).queue(null,
					e -> System.err.println("Verifizierung: Zeile in " + kanal.getName() + " nicht gesendet: "
							+ e.getMessage()));
		}
	}

	/** Hängt „verifiziert“ an den Kanalnamen. Reine Anzeige: ein Fehler hier ändert nichts am Ergebnis. */
	static void nameErgaenzen(Guild guild, long ticketId) {
		try {
			TicketService.verifiziertAnhaengen(guild, ticketId);
		} catch (final RuntimeException e) {
			System.err.println("Verifizierung: Kanalname von Ticket " + ticketId + " nicht ergänzt: " + e.getMessage());
		}
	}

	static void rolleVergeben(Guild guild, String userId, String rolleId) {
		try {
			// Bei jedem Vergeben neu prüfen: die Rechte einer Rolle können sich seit dem Eintragen geändert haben.
			Verwaltung.pruefeVerifiziertRolle(guild, rolleId);
		} catch (final Verwaltung.Fehler f) {
			System.err.println("Verifizierung: Rolle " + rolleId + " nicht vergeben – " + f.getMessage());
			return;
		}
		final Role r = guild.getRoleById(rolleId);
		final Member m = guild.getMemberById(userId);
		if (r == null || (m != null && m.getRoles().contains(r))) {
			return;
		}
		guild.addRoleToMember(UserSnowflake.fromId(userId), r).queue(null,
				e -> System.err.println("Verifizierung: Rolle " + r.getName() + " für " + userId + " nicht vergeben: "
						+ e.getMessage()));
	}

	private static String kurz(String s, int max) {
		return s.length() > max ? s.substring(0, max) : s;
	}

	static long parseId(String componentId, String prefix) {
		try {
			return Long.parseLong(componentId.substring(prefix.length()));
		} catch (final RuntimeException e) {
			return -1;
		}
	}
}
