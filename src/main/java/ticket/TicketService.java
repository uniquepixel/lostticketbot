package ticket;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import db.Database;
import db.GuildConfigDao;
import db.PanelDao;
import db.TicketDao;
import model.GuildConfig;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.managers.channel.concrete.TextChannelManager;
import net.dv8tion.jda.api.requests.restaction.ChannelAction;
import transcript.TranscriptArchiver;

/**
 * Lebenszyklus eines Tickets: öffnen, schließen, wieder öffnen.
 *
 * ACHTUNG: Die Methoden hier blockieren ({@code complete()}) und dürfen nicht
 * auf dem JDA-Event-Thread laufen. Aufrufer defern die Interaktion und arbeiten
 * in einem eigenen Thread — dasselbe Muster wie in den anderen LOST-Bots.
 */
public final class TicketService {

	/** Discords hartes Limit an Kanälen je Kategorie. */
	private static final int CHANNELS_PER_CATEGORY = 50;

	private static final EnumSet<Permission> TICKET_ACCESS = EnumSet.of(
			Permission.VIEW_CHANNEL,
			Permission.MESSAGE_SEND,
			Permission.MESSAGE_HISTORY,
			Permission.MESSAGE_ATTACH_FILES,
			Permission.MESSAGE_EMBED_LINKS,
			Permission.MESSAGE_ADD_REACTION);

	private TicketService() {
	}

	/**
	 * Sperren gegen den Doppelklick.
	 *
	 * Öffnen prüft erst das Limit und legt dann an; Schließen prüft erst den
	 * Status und archiviert dann. Zwei Klicks im selben Augenblick liefen beide
	 * durch die Prüfung — zwei Tickets bzw. zwei Archive und zwei
	 * Schließnachrichten. Bis zum 20.11.2026 kam das in den Daten nicht vor,
	 * die engsten Paare lagen 36 s auseinander; ausgeschlossen war es nicht.
	 *
	 * Gestreift statt je Schlüssel ein eigenes Objekt: die Menge bleibt fest,
	 * und dass zwei fremde Nutzer sich selten kurz gegenseitig warten lassen,
	 * kostet nichts. Gilt nur innerhalb dieses Prozesses — es gibt nur einen.
	 */
	private static final Object[] SPERREN = new Object[64];
	static {
		for (int i = 0; i < SPERREN.length; i++) {
			SPERREN[i] = new Object();
		}
	}

	static Object sperre(String schluessel) {
		return SPERREN[Math.floorMod(schluessel.hashCode(), SPERREN.length)];
	}

	/** Ergebnis eines Öffnungsversuchs — entweder ein Ticket oder ein Grund, warum nicht. */
	public record OpenResult(Ticket ticket, TextChannel channel, String error) {
		public boolean ok() {
			return error == null;
		}

		static OpenResult fail(String reason) {
			return new OpenResult(null, null, reason);
		}
	}

	// -----------------------------------------------------------------------
	// Öffnen
	// -----------------------------------------------------------------------

	public static OpenResult open(Guild guild, Panel panel, Member opener) {
		// Prüfung und Anlegen am Stück je Nutzer und Server — siehe SPERREN.
		// Der zweite Klick wartet, bis die Datenbankzeile des ersten steht, und
		// scheitert dann am Limit wie jeder spätere Versuch.
		synchronized (sperre("oeffnen:" + guild.getId() + ":" + opener.getId())) {
			return openGesperrt(guild, panel, opener);
		}
	}

	private static OpenResult openGesperrt(Guild guild, Panel panel, Member opener) {
		final String guildId = guild.getId();
		final String userId = opener.getId();

		final Optional<String> blocked = checkAllowed(guild, panel, opener);
		if (blocked.isPresent()) {
			return OpenResult.fail(blocked.get());
		}

		// Zähler erst hier hochsetzen: ab hier legen wir wirklich an, und der
		// Schritt ist atomar, damit zwei gleichzeitige Klicks nicht dieselbe
		// Nummer bekommen.
		final int number = PanelDao.nextNumber(panel.id());
		final String channelName = panel.renderName(false, number, opener.getUser().getName());

		final TextChannel channel;
		try {
			channel = createChannel(guild, panel, opener, channelName);
		} catch (final RuntimeException e) {
			// Der Zähler bleibt verbraucht. Das ist Absicht: eine Lücke in der
			// Nummernfolge ist harmlos, eine doppelt vergebene Nummer nicht.
			//
			// Bis zum 16.11.2026 sah diesen Fehler nur der Klickende. Im Oktober
			// stand LOST Family an Discords Grenze von 500 Kanälen, drei
			// Aufstiegstickets (Lost 5, Nummern 92–94) scheiterten, und davon
			// blieb nichts übrig als die Lücke in der Nummernfolge. Die Zeile
			// trifft jetzt Journal, Log-Kanal und damit die Wache.
			System.err.println("Ticket konnte nicht angelegt werden (" + panel.name() + " #" + number
					+ ", " + opener.getUser().getName() + "): " + e);
			return OpenResult.fail(fehlertextAnlegen(e));
		}

		final long ticketId = TicketDao.create(guildId, panel.id(), number,
				channel.getId(), channel.getName(), userId);
		final Ticket ticket = TicketDao.byId(ticketId).orElseThrow(
				() -> new Database.DatabaseException("Ticket " + ticketId + " direkt nach dem Anlegen weg", null));

		return new OpenResult(ticket, channel, null);
	}

	/** Was der Klickende liest, wenn Discord den Kanal verweigert. */
	static String fehlertextAnlegen(RuntimeException e) {
		if (e instanceof final ErrorResponseException ere
				&& ere.getErrorResponse() == ErrorResponse.MAX_CHANNELS) {
			return "Der Server hat Discords Höchstzahl von 500 Kanälen erreicht, deshalb kann gerade "
					+ "kein Ticket angelegt werden. Bitte gib der Orga Bescheid.";
		}
		return "Der Kanal konnte nicht angelegt werden: " + e.getMessage();
	}

	/**
	 * Dieselbe Prüfung, die {@link #open} macht — vorab, damit niemand ein
	 * Formular ausfüllt, nur um danach zu erfahren, dass er gar nicht darf.
	 */
	public static Optional<String> pruefeOeffnen(Guild guild, Panel panel, Member opener) {
		return checkAllowed(guild, panel, opener);
	}

	/** Prüft Blacklist, Limits und Cooldown. Leeres Optional heißt: darf öffnen. */
	private static Optional<String> checkAllowed(Guild guild, Panel panel, Member opener) {
		final String guildId = guild.getId();
		final String userId = opener.getId();

		if (isBlacklisted(guildId, opener)) {
			return Optional.of("Du kannst derzeit keine Tickets öffnen.");
		}

		if (!panel.active()) {
			return Optional.of("Dieser Ticket-Typ ist derzeit nicht verfügbar.");
		}

		// Serverweites Limit zuerst: auf dem Bewerbungsserver steht es auf 1 und
		// ist damit strenger als jedes Panel-Limit.
		final GuildConfig config = GuildConfigDao.get(guildId);
		if (config.hasGlobalLimit()) {
			final int openTotal = TicketDao.countOpenByOwner(guildId, userId);
			if (openTotal >= config.globalMaxOpenTickets()) {
				return Optional.of(config.globalMaxOpenTickets() == 1
						? "Du hast bereits ein offenes Ticket. Bitte nutze es weiter, statt ein neues zu öffnen."
						: "Du hast bereits " + openTotal + " offene Tickets. Mehr sind auf diesem Server nicht möglich.");
			}
		}

		if (panel.maxOpenPerUser() > 0
				&& TicketDao.countOpenByOwnerAndPanel(panel.id(), userId) >= panel.maxOpenPerUser()) {
			return Optional.of("Du hast für diesen Bereich bereits ein offenes Ticket.");
		}

		if (panel.cooldownSeconds() > 0) {
			final Optional<LocalDateTime> last = TicketDao.lastOpenedAt(panel.id(), userId);
			if (last.isPresent()) {
				final long waited = Duration.between(last.get(), LocalDateTime.now()).getSeconds();
				if (waited < panel.cooldownSeconds()) {
					final long remaining = panel.cooldownSeconds() - waited;
					return Optional.of("Bitte warte noch " + formatDuration(remaining)
							+ ", bevor du hier ein neues Ticket öffnest.");
				}
			}
		}

		return Optional.empty();
	}

	private static boolean isBlacklisted(String guildId, Member member) {
		final List<String> subjects = new ArrayList<>();
		subjects.add(member.getId());
		member.getRoles().forEach(r -> subjects.add(r.getId()));
		for (final String subject : subjects) {
			final int hit = Database.count(
					"SELECT COUNT(*) FROM blacklist WHERE guild_id = ? AND subject_id = ?", guildId, subject);
			if (hit > 0) {
				return true;
			}
		}
		return false;
	}

	private static TextChannel createChannel(Guild guild, Panel panel, Member opener, String name) {
		final Category category = resolveCategory(guild, panel.categoryOpened());

		ChannelAction<TextChannel> action = guild.createTextChannel(name);
		if (category != null) {
			action = action.setParent(category);
		}

		// Sichtbarkeit explizit aufbauen statt sich auf die Kategorie zu
		// verlassen: ein Ticket, das versehentlich öffentlich ist, ist bei
		// Orga-Beschwerden ein echter Schaden.
		action = action.addRolePermissionOverride(guild.getPublicRole().getIdLong(),
				null, EnumSet.of(Permission.VIEW_CHANNEL));
		action = action.addMemberPermissionOverride(opener.getIdLong(), TICKET_ACCESS, null);
		action = action.addMemberPermissionOverride(guild.getSelfMember().getIdLong(),
				EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY,
						Permission.MESSAGE_MANAGE, Permission.MANAGE_CHANNEL),
				null);

		for (final String roleId : PanelDao.supportRoles(panel.id())) {
			final var role = guild.getRoleById(roleId);
			if (role != null) {
				action = action.addRolePermissionOverride(role.getIdLong(), TICKET_ACCESS, null);
			}
		}

		return action.reason("Ticket für " + opener.getUser().getName()).complete();
	}

	/**
	 * Sucht die Zielkategorie und weicht aus, wenn sie voll ist.
	 *
	 * Discord lässt nur 50 Kanäle je Kategorie zu. Der Bestand löst das mit
	 * durchnummerierten Kategorien ("ANGENOMMEN 1" … "ANGENOMMEN 5"), die
	 * offenbar von Hand gepflegt werden. Wir suchen deshalb bei voller
	 * Kategorie automatisch nach einer gleichnamigen mit laufender Nummer.
	 *
	 * Findet sich keine, wird der Kanal ohne Kategorie angelegt statt das
	 * Ticket scheitern zu lassen — ein falsch einsortiertes Ticket ist ein
	 * Ärgernis, ein nicht existierendes ein verlorener Bewerber.
	 */
	private static Category resolveCategory(Guild guild, String categoryId) {
		if (categoryId == null || categoryId.isBlank()) {
			return null;
		}
		final Category configured = guild.getCategoryById(categoryId);
		if (configured == null) {
			System.err.println("Kategorie " + categoryId + " existiert nicht mehr — Ticket landet ohne Kategorie.");
			return null;
		}
		if (configured.getChannels().size() < CHANNELS_PER_CATEGORY) {
			return configured;
		}

		final String base = stripTrailingNumber(configured.getName());
		for (final Category candidate : guild.getCategories()) {
			if (candidate.getIdLong() == configured.getIdLong()) {
				continue;
			}
			if (stripTrailingNumber(candidate.getName()).equalsIgnoreCase(base)
					&& candidate.getChannels().size() < CHANNELS_PER_CATEGORY) {
				System.out.println("Kategorie '" + configured.getName() + "' ist voll, weiche aus auf '"
						+ candidate.getName() + "'.");
				return candidate;
			}
		}

		System.err.println("Kategorie '" + configured.getName()
				+ "' ist voll und es gibt keine freie Folgekategorie — Ticket landet ohne Kategorie.");
		return null;
	}

	/** "ANGENOMMEN 3" -> "ANGENOMMEN", damit Folgekategorien erkannt werden. */
	static String stripTrailingNumber(String name) {
		return name == null ? "" : name.replaceAll("\\s*\\d+\\s*$", "").trim();
	}

	// -----------------------------------------------------------------------
	// Schließen und wieder öffnen
	// -----------------------------------------------------------------------

	/**
	 * Schließt das Ticket, sofern es noch offen ist.
	 *
	 * @return {@code false}, wenn es inzwischen schon geschlossen (oder
	 *         gelöscht) war — dann ist nichts geschehen, und der Aufrufer darf
	 *         weder archivieren noch eine Schließnachricht posten.
	 */
	public static boolean close(Guild guild, Ticket ticket, Panel panel, String closedBy, String reason) {
		synchronized (sperre("ticket:" + ticket.id())) {
			// Erst unter der Sperre nachsehen: der Stand des Aufrufers kann
			// von vor dem anderen Klick sein.
			final Optional<Ticket> aktuell = TicketDao.byId(ticket.id());
			if (aktuell.isEmpty() || !aktuell.get().isOpen()) {
				return false;
			}
			closeGesperrt(guild, ticket, panel, closedBy, reason);
			return true;
		}
	}

	private static void closeGesperrt(Guild guild, Ticket ticket, Panel panel, String closedBy, String reason) {
		final TextChannel channel = guild.getTextChannelById(ticket.channelId());
		final String newName = panel.renderName(true, ticket.number(), null);

		if (channel != null) {
			TextChannelManager manager = channel.getManager().setName(newName);

			final Category closedCategory = resolveCategory(guild, panel.categoryClosed());
			if (closedCategory != null) {
				manager = manager.setParent(closedCategory);
			}
			manager.reason("Ticket geschlossen").complete();

			// Der Eröffner verliert das Schreibrecht, behält aber Lesezugriff —
			// er soll nachlesen können, was besprochen wurde.
			//
			// Ist er nicht mehr auf dem Server, entfällt der Schritt: eine
			// Berechtigung für jemanden, der weg ist, hat keine Wirkung. Vorher
			// scheiterte hier das ganze Schließen mit "10007 Unknown Member" —
			// und ausgerechnet beim automatischen Schließen wegen Weggangs war
			// das der Normalfall.
			final Member eroeffner = mitgliedOderNull(guild, ticket.ownerId());
			if (eroeffner != null) {
				channel.upsertPermissionOverride(eroeffner)
						.grant(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)
						.deny(Permission.MESSAGE_SEND)
						.reason("Ticket geschlossen")
						.complete();
			}
		}

		TicketDao.close(ticket.id(), closedBy, reason, newName);
	}

	public static void reopen(Guild guild, Ticket ticket, Panel panel) {
		final TextChannel channel = guild.getTextChannelById(ticket.channelId());
		final String newName = panel.renderName(false, ticket.number(), null);

		if (channel != null) {
			TextChannelManager manager = channel.getManager().setName(newName);
			final Category openCategory = resolveCategory(guild, panel.categoryOpened());
			if (openCategory != null) {
				manager = manager.setParent(openCategory);
			}
			manager.reason("Ticket wieder geöffnet").complete();

			final Member eroeffner = mitgliedOderNull(guild, ticket.ownerId());
			if (eroeffner != null) {
				channel.upsertPermissionOverride(eroeffner)
						.grant(TICKET_ACCESS)
						.reason("Ticket wieder geöffnet")
						.complete();
			}
		}

		TicketDao.reopen(ticket.id(), newName);
	}

	// -----------------------------------------------------------------------
	// Loeschen
	// -----------------------------------------------------------------------

	/**
	 * Loescht den Ticketkanal — nachdem der Verlauf gesichert ist.
	 *
	 * Die Reihenfolge ist die ganze Vorsicht dieser Methode:
	 *
	 * <ol>
	 * <li>archivieren, solange der Kanal noch da ist,</li>
	 * <li>den Kanal loeschen,</li>
	 * <li>und erst danach die Datenbank umstellen.</li>
	 * </ol>
	 *
	 * Bricht Schritt 2 ab, steht in der Datenbank weiterhin, was es auf dem
	 * Server wirklich gibt. Umgekehrt waere schlimmer: ein Ticket, das als
	 * geloescht gilt, aber offen im Server steht und weiter mitschreibt.
	 *
	 * Ein noch offenes Ticket wird hier nur in der Datenbank geschlossen. Den
	 * Kanal umzubenennen und in die Abgelegt-Kategorie zu schieben, um ihn eine
	 * Sekunde spaeter zu loeschen, waeren zwei Discord-Aufrufe fuer nichts.
	 *
	 * @return {@code false}, wenn das Ticket schon geloescht war (nichts getan)
	 * @throws VerlaufNichtGesichert wenn der Verlauf nicht im Storage-Kanal
	 *         liegt — dann ist nichts geloescht und nichts umgestellt
	 */
	public static boolean delete(Guild guild, Ticket ticket, Panel panel, String byUserId) {
		// Laufende Anhang-Spiegelungen vor der Sperre abwarten: die Sperren
		// sind gestreift, und wer zufaellig denselben Streifen trifft (etwa
		// beim Oeffnen), soll nicht bis zu anderthalb Minuten mitwarten.
		// Laeuft die Spiegelung nach der Frist immer noch, gleich abbrechen:
		// archive() wartete sonst ein zweites Mal — dann unter der Sperre
		// (Zweitpruefung 09.12.2026).
		//
		// Davor: den noch stehenden Kanal samt Threads gegen die Datenbank
		// abgleichen und gescheiterte Anhaenge nachspiegeln. Das Archiv entsteht
		// allein aus der Datenbank — was dort fehlte, fiel bis 10.12.2026 mit
		// dem Kanal, obwohl Discord es noch hatte (Lauf archiv).
		final TextChannel kanal = guild.getTextChannelById(ticket.channelId());
		if (kanal != null && ticket.status() != Ticket.Status.DELETED) {
			try {
				transcript.TranscriptRecorder.sichereVorDemLoeschen(kanal, ticket,
						TranscriptArchiver.SPIEGEL_WARTEN_MS);
			} catch (final RuntimeException e) {
				System.err.println("Ticket " + ticket.channelName() + " (id " + ticket.id()
						+ "): Verlauf vor dem Löschen nicht vollständig lesbar: " + e);
				throw new VerlaufNichtGesichert("Der Verlauf des Kanals konnte nicht vollständig gelesen "
						+ "werden, deshalb bleibt der Kanal stehen. Bitte in ein paar Minuten noch einmal versuchen.");
			}
		}
		if (!transcript.TranscriptRecorder.warteAufSpiegel(ticket.id(), TranscriptArchiver.SPIEGEL_WARTEN_MS)) {
			throw new VerlaufNichtGesichert("Die Anhänge dieses Tickets werden noch gesichert, "
					+ "deshalb bleibt der Kanal vorerst stehen. Bitte in ein paar Minuten noch einmal versuchen.");
		}
		final int gescheitert = transcript.TranscriptRecorder.spiegelFehler(ticket.id());
		if (kanal != null && gescheitert > 0) {
			throw new VerlaufNichtGesichert(gescheitert + (gescheitert == 1 ? " Anhang konnte" : " Anhänge konnten")
					+ " nicht ins Archiv gespiegelt werden, deshalb bleibt der Kanal stehen. "
					+ "Bitte in ein paar Minuten noch einmal versuchen.");
		}
		// Unter derselben Sperre wie close(): zwei Klicks auf "Ja, löschen"
		// archivierten sonst beide, schrieben zwei Log-Einträge, und der
		// zweite scheiterte am schon gelöschten Kanal (Review 09.12.2026).
		synchronized (sperre("ticket:" + ticket.id())) {
			final Optional<Ticket> aktuell = TicketDao.byId(ticket.id());
			if (aktuell.isEmpty() || aktuell.get().status() == Ticket.Status.DELETED) {
				return false;
			}
			loescheGesperrt(guild, aktuell.get(), panel, byUserId);
			return true;
		}
	}

	/** Der Verlauf liegt nicht im Storage-Kanal — deshalb bleibt der Kanal stehen. */
	public static final class VerlaufNichtGesichert extends RuntimeException {
		private static final long serialVersionUID = 1L;

		VerlaufNichtGesichert(String nachricht) {
			super(nachricht);
		}
	}

	private static void loescheGesperrt(Guild guild, Ticket ticket, Panel panel, String byUserId) {
		// Erst sichern, dann (bei einem offenen Ticket) in der Datenbank
		// schliessen: scheitert das Sichern, soll sich am Ticket nichts
		// geaendert haben. Auch dann archivieren, wenn beim Schliessen schon
		// archiviert wurde: nach dem Schliessen schreibt der Mitschnitt weiter,
		// und was das Team danach noch besprochen hat, stuende sonst nur in der
		// Datenbank — dem Teil, den dieses System ausdruecklich als wegwerfbar
		// behandelt.
		//
		// Liegt der Verlauf danach NICHT im Storage-Kanal (Upload gescheitert,
		// Storage-Kanal nicht erreichbar, Anhaenge noch in der Spiegelung),
		// faellt der Kanal nicht. Bis 09.12.2026 wurde der Fehlschlag nur
		// geloggt und trotzdem geloescht.
		if (!TranscriptArchiver.archiviereVorDemLoeschen(guild, ticket, panel, byUserId)) {
			throw new VerlaufNichtGesichert("Der Verlauf konnte nicht im Archiv gesichert werden, "
					+ "deshalb bleibt der Kanal stehen. Bitte in ein paar Minuten noch einmal versuchen.");
		}
		if (ticket.isOpen()) {
			TicketDao.close(ticket.id(), byUserId, "vor dem Löschen geschlossen",
					ticket.channelName());
		}

		final TextChannel channel = guild.getTextChannelById(ticket.channelId());
		if (channel != null) {
			vermerkeEigeneLoeschung(ticket.channelId());
			channel.delete().reason("Ticket gelöscht").complete();
		}

		TicketDao.markDeleted(ticket.id());
	}

	// -----------------------------------------------------------------------
	// Eigene Loeschungen
	// -----------------------------------------------------------------------

	/**
	 * Kanaele, die der Bot selbst geloescht hat, mit Zeitpunkt.
	 *
	 * Discord meldet die eigene Loeschung als ganz gewoehnliches
	 * ChannelDeleteEvent zurueck. Ohne diesen Vermerk wuerde
	 * {@link TicketKanalWaechter} jedes ueber den Loeschknopf entfernte Ticket
	 * ein zweites Mal archivieren und einen zweiten Log-Eintrag schreiben.
	 *
	 * Der Vermerk verfaellt: er soll das Event ueberdauern, das Sekunden spaeter
	 * eintrifft, aber nicht den naechsten Kanal derselben ID — die es zwar nicht
	 * gibt, doch eine Menge, die nur waechst, waere trotzdem ein Leck.
	 */
	private static final java.util.Map<String, Long> EIGENE_LOESCHUNGEN =
			new java.util.concurrent.ConcurrentHashMap<>();

	private static final long VERMERK_HAELT_MS = 300_000L;

	private static void vermerkeEigeneLoeschung(String channelId) {
		final long jetzt = System.currentTimeMillis();
		EIGENE_LOESCHUNGEN.entrySet().removeIf(e -> jetzt - e.getValue() > VERMERK_HAELT_MS);
		EIGENE_LOESCHUNGEN.put(channelId, jetzt);
	}

	/** Hat der Bot diesen Kanal gerade selbst geloescht? */
	static boolean warEigeneLoeschung(String channelId) {
		final Long zeitpunkt = EIGENE_LOESCHUNGEN.get(channelId);
		return zeitpunkt != null && System.currentTimeMillis() - zeitpunkt <= VERMERK_HAELT_MS;
	}

	/**
	 * Das Mitglied zur ID, oder {@code null}, wenn es den Server verlassen hat.
	 *
	 * Ein Weggang darf keine Ticketaktion scheitern lassen. Genau dafuer gibt
	 * es das automatische Schliessen bei Weggang — es waere absurd, wenn
	 * ausgerechnet das daran zerbricht.
	 */
	static Member mitgliedOderNull(Guild guild, String userId) {
		if (userId == null) {
			return null;
		}
		final Member ausCache = guild.getMemberById(userId);
		if (ausCache != null) {
			return ausCache;
		}
		try {
			return guild.retrieveMemberById(userId).complete();
		} catch (final RuntimeException e) {
			return null;
		}
	}

	private static String formatDuration(long seconds) {
		if (seconds < 60) {
			return seconds + " Sekunden";
		}
		final long minutes = seconds / 60;
		if (minutes < 60) {
			return minutes + " Minuten";
		}
		return (minutes / 60) + " Stunden";
	}
}
