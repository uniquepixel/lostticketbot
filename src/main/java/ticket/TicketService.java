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
import net.dv8tion.jda.api.JDA;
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

		if (nachKanalAnlegenFuerTests != null) {
			nachKanalAnlegenFuerTests.run();
		}
		final long ticketId;
		try {
			// Erst nachsehen, dann anlegen: riss die Verbindung nach dem
			// Schreiben, aber vor der Antwort, steht die Zeile schon (channel_id
			// ist eindeutig) — die Wiederholung findet sie dann.
			ticketId = mitDbWiederholung(() -> TicketDao.byChannel(channel.getId()).map(Ticket::id)
					.orElseGet(() -> TicketDao.create(guildId, panel.id(), number,
							channel.getId(), channel.getName(), userId)));
		} catch (final RuntimeException e) {
			// Der Kanal steht, die Datenbank kennt ihn nicht (Lauf tbrobust,
			// 10.12.2026): bisher blieb er als Waise stehen — sichtbar fuer den
			// Eroeffner, aber ohne Mitschnitt, ohne Knoepfe, in keiner Liste.
			System.err.println("Ticket " + channelName + " (" + panel.name() + ", " + opener.getUser().getName()
					+ "): Kanal angelegt, aber die Datenbank nahm das Ticket nicht an: " + e);
			waiseEntfernen(channel);
			return OpenResult.fail("Die Datenbank ist gerade nicht erreichbar, deshalb konnte kein Ticket "
					+ "angelegt werden. Bitte versuch es in ein paar Minuten noch einmal.");
		}
		final Ticket ticket = mitDbWiederholung(() -> TicketDao.byId(ticketId)).orElseThrow(
				() -> new Database.DatabaseException("Ticket " + ticketId + " direkt nach dem Anlegen weg", null));

		Zielkategorie.warneVorServergrenze(guild);
		return new OpenResult(ticket, channel, null);
	}

	/** Nur fuer Tests: laeuft zwischen Kanal anlegen und Datenbankzeile schreiben. */
	static volatile Runnable nachKanalAnlegenFuerTests;

	/** Pausen, bevor ein Datenbankschritt nach dem Anlegen erneut versucht wird. */
	static long[] dbPausenMs = { 1_000, 2_000, 4_000, 8_000 };

	/**
	 * Ein Datenbankschritt, nachdem in Discord schon etwas passiert ist: ein
	 * kurzer Aussetzer (Postgres-Neustart, ein paar Sekunden) soll das nicht
	 * zunichtemachen. Nur Verbindungsfehler werden wiederholt — auch der
	 * erste Zugriff ueber eine Verbindung, die ein Postgres-Neustart
	 * gekappt hat (SQLSTATE 08006, im Test so gemessen).
	 */
	static <T> T mitDbWiederholung(java.util.function.Supplier<T> schritt) {
		for (int versuch = 0;; versuch++) {
			try {
				return schritt.get();
			} catch (final Database.DatabaseException e) {
				if (versuch >= dbPausenMs.length || !Database.verbindungsfehler(e)) {
					throw e;
				}
				System.err.println("Datenbankschritt gescheitert (" + e.getMessage() + "), neuer Versuch in "
						+ dbPausenMs[versuch] + " ms.");
				try {
					Thread.sleep(dbPausenMs[versuch]);
				} catch (final InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw e;
				}
			}
		}
	}

	/**
	 * Entfernt einen frisch angelegten Kanal, zu dem es keine Ticketzeile gibt —
	 * aber nur, solange niemand darin geschrieben hat. Steht schon etwas darin,
	 * bleibt er stehen (kein Kanal faellt ohne gesicherten Verlauf), und die
	 * Zeile im Log sagt, welcher es ist.
	 */
	static void waiseEntfernen(TextChannel channel) {
		try {
			if (!channel.getHistory().retrievePast(1).complete().isEmpty()) {
				System.err.println("Kanal " + channel.getName() + " (" + channel.getId()
						+ ") hat schon Nachrichten und bleibt stehen — bitte mit /uebernehmen oder von Hand prüfen.");
				return;
			}
			// Steht doch eine Zeile (Commit durch, Antwort verloren), haelt der
			// Kanalwaechter das sonst fuer eine Loeschung von Hand.
			vermerkeEigeneLoeschung(channel.getId());
			channel.delete().reason("Ticket konnte nicht angelegt werden (Datenbank)").complete();
			System.err.println("Leeren Kanal " + channel.getName() + " wieder entfernt.");
		} catch (final RuntimeException e) {
			System.err.println("Kanal " + channel.getName() + " (" + channel.getId()
					+ ") steht ohne Ticket und ließ sich nicht entfernen: " + e);
		}
	}

	private static final String SERVER_VOLL = "Der Server hat Discords Höchstzahl von 500 Kanälen erreicht, "
			+ "deshalb kann gerade kein Ticket angelegt werden. Bitte versuch es später noch einmal oder gib der "
			+ "Orga Bescheid.";

	/** Was der Klickende liest, wenn Discord den Kanal verweigert. */
	static String fehlertextAnlegen(RuntimeException e) {
		if (e instanceof final ErrorResponseException ere
				&& ere.getErrorResponse() == ErrorResponse.MAX_CHANNELS) {
			return SERVER_VOLL;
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

		// Vorab, damit niemand umsonst ein Formular ausfüllt oder eine Nummer
		// verbraucht. Die Zeile braucht es trotzdem — das Team muss es erfahren.
		if (Zielkategorie.serverVoll(guild)) {
			System.err.println("Ticket konnte nicht angelegt werden (" + panel.name() + ", "
					+ opener.getUser().getName() + "): der Server hat 500 Kanäle.");
			return Optional.of(SERVER_VOLL);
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
		// Sagt Discord "Kategorie voll", obwohl der Cache noch Platz sah (jemand
		// hat gerade von Hand etwas hineingeschoben), einmal neu wählen. Klappt
		// auch das nicht, ohne Kategorie: ein falsch einsortiertes Ticket ist ein
		// Ärgernis, ein nicht existierendes ein verlorener Bewerber.
		for (int versuch = 0; versuch < 2; versuch++) {
			final Zielkategorie.Platz platz = Zielkategorie.fuerNeuenKanal(guild, panel.categoryOpened());
			try {
				final TextChannel kanal = createChannel(guild, panel, opener, name, platz.kategorie());
				platz.vergeben(kanal);
				return kanal;
			} catch (final RuntimeException e) {
				if (!Zielkategorie.kategorieVoll(e)) {
					platz.freigeben();
					throw e;
				}
				platz.discordSagtVoll();
				System.out.println("Discord meldet Kategorie '" + platz.kategorie().getName()
						+ "' als voll — neuer Versuch für " + name + ".");
			}
		}
		System.err.println("Ticket " + name + " landet ohne Kategorie: Discord meldete zweimal eine volle Kategorie.");
		return createChannel(guild, panel, opener, name, null);
	}

	private static TextChannel createChannel(Guild guild, Panel panel, Member opener, String name,
			Category category) {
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

		// Der Eröffner verliert das Schreibrecht, behält aber Lesezugriff —
		// er soll nachlesen können, was besprochen wurde. Ist er nicht mehr
		// auf dem Server, entfällt der Schritt (vorher scheiterte hier das
		// ganze Schließen mit "10007 Unknown Member" — ausgerechnet beim
		// automatischen Schließen wegen Weggangs). Name und Kategorie folgen;
		// was Discords Ratenlimit gerade nicht zulässt, wird nachgezogen.
		if (channel != null) {
			kanalAngleichen(guild, ticket.id(), channel, ticket.ownerId(), false, newName,
					Zielkategorie.fuerVorhandenen(guild, panel.categoryClosed(), channel), "Ticket geschlossen");
		}

		// Discord hat schon umgestellt; ein kurzer Datenbank-Aussetzer soll
		// nicht ein geschlossen aussehendes, aber offen gefuehrtes Ticket
		// hinterlassen (Lauf tbrobust).
		mitDbWiederholung(() -> {
			TicketDao.close(ticket.id(), closedBy, reason, newName);
			return null;
		});
	}

	public static void reopen(Guild guild, Ticket ticket, Panel panel) {
		// Unter derselben Sperre wie close() und das Nachziehen
		// (Zweitpruefung tbrobust): ein paralleles Nachziehen setzte sonst die
		// Schreibsperre ueber das frisch gewaehrte Schreibrecht.
		synchronized (sperre("ticket:" + ticket.id())) {
			final Optional<Ticket> aktuell = TicketDao.byId(ticket.id());
			if (aktuell.isEmpty() || aktuell.get().isOpen() || aktuell.get().status() == Ticket.Status.DELETED) {
				return;   // schon offen (Doppelklick) oder weg
			}
			final TextChannel channel = guild.getTextChannelById(ticket.channelId());
			final String newName = panel.renderName(false, ticket.number(), null);

			if (channel != null) {
				kanalAngleichen(guild, ticket.id(), channel, ticket.ownerId(), true, newName,
						Zielkategorie.fuerVorhandenen(guild, panel.categoryOpened(), channel), "Ticket wieder geöffnet");
			}

			mitDbWiederholung(() -> {
				TicketDao.reopen(ticket.id(), newName);
				return null;
			});
		}
	}

	// -----------------------------------------------------------------------
	// Umbenennen, verschieben, Rechte — mit Frist und Buchfuehrung
	// -----------------------------------------------------------------------

	/*
	 * Anlass (Lauf tbrobust, 10.12.2026, gegen den Testserver gemessen):
	 *
	 * - Discord erlaubt je Kanal nur zwei Namensaenderungen in zehn Minuten.
	 *   Die dritte (schliessen, wieder oeffnen, wieder schliessen) beantwortet
	 *   es mit 429 und "Retry-After: 600000 ms", und JDA wartet mit complete()
	 *   brav zehn Minuten.
	 * - Schlimmer: Umbenennen/Verschieben (PATCH) und Rechte (PUT permissions)
	 *   teilen sich bei Discord denselben Bucket je Kanal (beide melden
	 *   X-RateLimit-Bucket 6e836da6…). Nach dem 429 sperrt JDA deshalb fuer
	 *   diesen Kanal zehn Minuten lang auch jede Rechteaenderung: das Schliessen
	 *   hing an der Schreibsperre fuer den Eroeffner, /ticket hinzufuegen ebenso.
	 *   Alles unter der gestreiften Sperre des Tickets, die auch das Oeffnen
	 *   fremder Tickets aufhielt, waehrend der Klickende "denkt nach …" sah.
	 *
	 * Deshalb: Rechte zuerst, Namen nur, solange Discord sie erlaubt (eigene
	 * Buchfuehrung, damit der 429 gar nicht erst kommt), alles mit Frist; was
	 * nicht ging, zieht nachziehen() nach, sobald es wieder geht.
	 */

	/** So lange darf ein einzelner Schritt auf Discord warten. Normal sind 0,2 s. */
	static long umbenennenFristMs = 15_000L;

	/** Discords Grenze: so viele Namensaenderungen je Kanal ... */
	static final int UMBENENNUNGEN_JE_FENSTER = 2;
	/** ... in diesem Zeitraum (plus etwas Reserve). */
	static final long UMBENENNEN_FENSTER_MS = 600_000L + 5_000L;

	/** Eigene Namensaenderungen je Kanal (Zeitpunkte), fuer die Grenze oben. */
	private static final java.util.Map<String, java.util.Deque<Long>> UMBENENNUNGEN =
			new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Wann darf dieser Kanal wieder umbenannt werden?
	 *
	 * @return 0, wenn jetzt; sonst die Wartezeit in ms
	 */
	public static long umbenennenMoeglichIn(String channelId) {
		final java.util.Deque<Long> zeiten = channelId == null ? null : UMBENENNUNGEN.get(channelId);
		if (zeiten == null) {
			return 0L;
		}
		synchronized (zeiten) {
			final long jetzt = System.currentTimeMillis();
			while (!zeiten.isEmpty() && jetzt - zeiten.peekFirst() > UMBENENNEN_FENSTER_MS) {
				zeiten.pollFirst();
			}
			if (zeiten.size() < UMBENENNUNGEN_JE_FENSTER) {
				return 0L;
			}
			return zeiten.peekFirst() + UMBENENNEN_FENSTER_MS - jetzt;
		}
	}

	/** Eine erfolgreiche Namensaenderung vermerken (auch fuer /ticket umbenennen). */
	public static void umbenennungVermerken(String channelId) {
		if (channelId == null) {
			return;
		}
		final java.util.Deque<Long> zeiten = UMBENENNUNGEN.computeIfAbsent(channelId,
				k -> new java.util.ArrayDeque<>());
		synchronized (zeiten) {
			zeiten.addLast(System.currentTimeMillis());
			while (zeiten.size() > UMBENENNUNGEN_JE_FENSTER) {
				zeiten.pollFirst();
			}
		}
	}

	/**
	 * Discord hat eine Namensaenderung abgewiesen, die die eigene Buchfuehrung
	 * fuer erlaubt hielt (Neustart, Umbenennung von Hand in Discord): dann gilt
	 * der Kanal ab jetzt zehn Minuten als voll — sonst hinge jeder weitere
	 * Versuch wieder 15 s an der Frist.
	 */
	public static void umbenennenGesperrtVermerken(String channelId) {
		for (int i = 0; i < UMBENENNUNGEN_JE_FENSTER; i++) {
			umbenennungVermerken(channelId);
		}
	}

	/**
	 * Umbenennen von Hand ({@code /ticket umbenennen}) — mit Frist und
	 * Buchfuehrung wie beim Schliessen.
	 *
	 * @return {@code false}, wenn Discord den Kanal gerade nicht umbenennen
	 *         laesst (dann ist er fuer zehn Minuten als voll vermerkt)
	 */
	public static boolean umbenennenMitFrist(TextChannel channel, String name, String grund) {
		try {
			mitFrist(channel.getManager().setName(name).reason(grund));
			umbenennungVermerken(channel.getId());
			return true;
		} catch (final RuntimeException e) {
			if (!fristAbgelaufen(e)) {
				throw e;
			}
			umbenennenGesperrtVermerken(channel.getId());
			return false;
		}
	}

	/** Anhang am Kanalnamen, sobald sich der Eroeffner verifiziert hat (Wunsch der Orga, 27.12.2026). */
	static final String VERIFIZIERT_ANHANG = "-verifiziert";

	/** Der bisherige Name mit Anhang; hat er ihn schon, bleibt er, wie er ist. */
	static String mitVerifiziertAnhang(String name) {
		if (name.endsWith(VERIFIZIERT_ANHANG)) {
			return name;
		}
		final int platz = 100 - VERIFIZIERT_ANHANG.length();
		return (name.length() > platz ? name.substring(0, platz) : name) + VERIFIZIERT_ANHANG;
	}

	/**
	 * Haengt "-verifiziert" an den Namen des offenen Ticketkanals. Laesst Discord
	 * gerade nicht umbenennen, wird es spaeter nachgeholt — bewusst nicht ueber
	 * {@link #nachziehen}, das auch Kategorie und Rechte anfasst.
	 */
	public static void verifiziertAnhaengen(Guild guild, long ticketId) {
		verifiziertAnhaengen(guild, ticketId, 0);
	}

	private static void verifiziertAnhaengen(Guild guild, long ticketId, int versuch) {
		final JDA.Status status = guild.getJDA() == null ? null : guild.getJDA().getStatus();
		if (status == JDA.Status.SHUTTING_DOWN || status == JDA.Status.SHUTDOWN) {
			return;
		}
		final long warten;
		synchronized (sperre("ticket:" + ticketId)) {
			final Optional<Ticket> ticket = TicketDao.byId(ticketId);
			if (ticket.isEmpty() || !ticket.get().isOpen()) {
				return;
			}
			final TextChannel channel = guild.getTextChannelById(ticket.get().channelId());
			if (channel == null) {
				return;
			}
			final String name = mitVerifiziertAnhang(channel.getName());
			if (name.equals(channel.getName())) {
				return;
			}
			if (umbenennenMoeglichIn(channel.getId()) == 0L && umbenennenMitFrist(channel, name, "Account verifiziert")) {
				TicketDao.setChannelName(ticketId, name);
				return;
			}
			warten = umbenennenMoeglichIn(channel.getId()) + 1_000L;
		}
		if (versuch + 1 >= NACHZIEHEN_HOECHSTENS) {
			System.err.println("Ticket " + ticketId + ": „verifiziert“ ließ sich nicht an den Kanalnamen anhängen.");
			return;
		}
		NACHZIEHEN.schedule(() -> {
			try {
				verifiziertAnhaengen(guild, ticketId, versuch + 1);
			} catch (final RuntimeException e) {
				System.err.println("Ticket " + ticketId + ": Kanalname nicht ergänzt: " + e);
			}
		}, warten, java.util.concurrent.TimeUnit.MILLISECONDS);
	}

	/** Nur fuer Tests: vergisst die Buchfuehrung eines Kanals. */
	static void umbenennungenVergessen(String channelId) {
		UMBENENNUNGEN.remove(channelId);
	}

	/** Nur fuer Tests mit Attrappen, die alle dieselbe Kanal-ID tragen. */
	static void umbenennungenAlleVergessen() {
		UMBENENNUNGEN.clear();
	}

	/**
	 * Bringt einen Ticketkanal auf den Stand seines Status: Rechte des
	 * Eroeffners, Name, Kategorie.
	 *
	 * Wirft nur bei echten Fehlern. Was an Discords Grenzen scheitert, wird
	 * geloggt und per {@link #nachziehenPlanen} spaeter nachgeholt — das Ticket
	 * selbst (Status, Archiv) geht weiter.
	 *
	 * @return {@code true}, wenn alles erledigt ist
	 */
	static boolean kanalAngleichen(Guild guild, long ticketId, TextChannel channel, String ownerId, boolean offen,
			String name, Zielkategorie.Platz platz, String grund) {
		boolean fertig = true;

		// 1. Rechte zuerst: sie sind das, was zaehlt (wer darf schreiben), und
		//    gehen nach einem Namens-429 fuer zehn Minuten nicht mehr durch.
		final Member eroeffner = mitgliedOderNull(guild, ownerId);
		if (eroeffner != null && !rechteStimmen(channel, eroeffner, offen)) {
			try {
				final var aktion = channel.upsertPermissionOverride(eroeffner);
				mitFrist((offen
						? aktion.grant(TICKET_ACCESS)
						: aktion.grant(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY).deny(Permission.MESSAGE_SEND))
						.reason(grund));
			} catch (final RuntimeException e) {
				if (!fristAbgelaufen(e)) {
					throw e;
				}
				System.err.println("Kanal " + channel.getName() + " (Ticket " + ticketId + "): Discord nimmt gerade "
						+ "keine Rechteänderung an (Ratenlimit) — " + (offen ? "Schreibrecht" : "Schreibsperre")
						+ " für den Eröffner wird nachgezogen.");
				fertig = false;
			}
		}

		// 2. Name und Kategorie in einem Aufruf — der Name nur, solange Discord
		//    ihn erlaubt; die Kategorie geht auch ohne.
		final boolean nameAendern = name != null && !name.equals(channel.getName());
		final long warten = nameAendern ? umbenennenMoeglichIn(channel.getId()) : 0L;
		final Category jetzt = channel.getParentCategory();
		final Category kategorie = platz.kategorie();
		final boolean verschieben = kategorie != null
				&& (jetzt == null || jetzt.getIdLong() != kategorie.getIdLong());
		final boolean nameJetzt = nameAendern && warten == 0L;
		if (nameJetzt || verschieben) {
			TextChannelManager manager = channel.getManager();
			if (nameJetzt) {
				manager = manager.setName(name);
			}
			if (verschieben) {
				manager = manager.setParent(kategorie);
			}
			try {
				mitFrist(manager.reason(grund));
				if (nameJetzt) {
					umbenennungVermerken(channel.getId());
				}
			} catch (final RuntimeException e) {
				if (Zielkategorie.kategorieVoll(e)) {
					// Das Schließen selbst darf daran nicht scheitern; das
					// Nachziehen sucht sich dann einen anderen Platz.
					platz.discordSagtVoll();
					System.out.println("Kanal " + channel.getName() + " (Ticket " + ticketId + "): Kategorie '"
							+ kategorie.getName() + "' ist voll — wird nachgezogen.");
				} else if (fristAbgelaufen(e)) {
					System.err.println("Kanal " + channel.getName() + " (Ticket " + ticketId + "): Discord lässt ihn "
							+ "gerade nicht umbenennen/verschieben (Ratenlimit) — wird nachgezogen.");
					if (nameJetzt) {
						umbenennenGesperrtVermerken(channel.getId());
					}
				} else {
					throw e;
				}
				fertig = false;
			}
		}
		if (nameAendern && !nameJetzt) {
			System.out.println("Kanal " + channel.getName() + " (Ticket " + ticketId + "): schon zwei Namensänderungen "
					+ "in 10 Minuten (Discords Grenze) — „" + name + "“ folgt in " + ((warten + 59_999) / 60_000)
					+ " min.");
			fertig = false;
		}
		if (!fertig && NUR_PRUEFEN.get() == null) {
			nachziehenPlanen(guild, ticketId, 0);
		}
		return fertig;
	}

	/** Hat der Eroeffner schon die Rechte, die zum Status passen? */
	private static boolean rechteStimmen(TextChannel channel, Member eroeffner, boolean offen) {
		final net.dv8tion.jda.api.entities.PermissionOverride po = channel.getPermissionOverride(eroeffner);
		if (po == null || po.getAllowed() == null || po.getDenied() == null) {
			return false;
		}
		return offen
				? po.getAllowed().containsAll(TICKET_ACCESS) && !po.getDenied().contains(Permission.MESSAGE_SEND)
				: po.getAllowed().contains(Permission.VIEW_CHANNEL) && po.getDenied().contains(Permission.MESSAGE_SEND);
	}

	/**
	 * Wie {@code complete()}, aber hoechstens {@link #umbenennenFristMs}.
	 *
	 * Nicht ueber JDAs {@code timeout()}: gemessen kam das bei 5 s Frist erst
	 * nach 26–30 s zurueck — JDA prueft die Frist nur, wenn es die gedrosselte
	 * Anfrage ohnehin wieder anfasst. Hier wird nach der Frist abgebrochen und
	 * die Anfrage aus der Warteschlange genommen.
	 */
	static <T> T mitFrist(net.dv8tion.jda.api.requests.RestAction<T> aktion) {
		final java.util.concurrent.CompletableFuture<T> zukunft = aktion.submit();
		try {
			return zukunft.get(umbenennenFristMs, java.util.concurrent.TimeUnit.MILLISECONDS);
		} catch (final java.util.concurrent.TimeoutException e) {
			zukunft.cancel(true);
			throw new java.util.concurrent.CompletionException(e);
		} catch (final InterruptedException e) {
			zukunft.cancel(true);
			Thread.currentThread().interrupt();
			throw new java.util.concurrent.CompletionException(e);
		} catch (final java.util.concurrent.ExecutionException e) {
			if (e.getCause() instanceof RuntimeException r) {
				throw r;
			}
			throw new java.util.concurrent.CompletionException(e.getCause());
		}
	}

	/** War es die Frist (Ratenlimit), nicht ein echter Fehler? */
	static boolean fristAbgelaufen(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof java.util.concurrent.TimeoutException) {
				return true;
			}
		}
		return false;
	}

	/** Mindestabstand bis zum naechsten Nachziehen. */
	static long nachziehenAbstandMs = 60_000L;

	/** So oft wird es versucht; mit der Wartezeit aus der Buchfuehrung deckt das Discords 10 min sicher ab. */
	static final int NACHZIEHEN_HOECHSTENS = 6;

	private static final java.util.concurrent.ScheduledExecutorService NACHZIEHEN =
			java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
				final Thread t = new Thread(r, "kanal-nachziehen");
				t.setDaemon(true);
				return t;
			});

	static void nachziehenPlanen(Guild guild, long ticketId, int versuch) {
		// Darf nie werfen: es laeuft mitten im Schliessen, nach den
		// Discord-Schritten und vor dem Statuswechsel in der Datenbank.
		long warten = nachziehenAbstandMs;
		try {
			final String kanalId = TicketDao.byId(ticketId).map(Ticket::channelId).orElse("");
			warten = Math.max(nachziehenAbstandMs, umbenennenMoeglichIn(kanalId) + 1_000L);
		} catch (final RuntimeException e) {
			warten = UMBENENNEN_FENSTER_MS;
		}
		NACHZIEHEN.schedule(() -> {
			try {
				nachziehen(guild, ticketId, versuch);
			} catch (final Throwable e) {
				System.err.println("Kanal von Ticket " + ticketId + " nicht nachgezogen: " + e);
				if (e instanceof VirtualMachineError v) {
					throw v;
				}
			}
		}, warten, java.util.concurrent.TimeUnit.MILLISECONDS);
	}

	/**
	 * Bringt Rechte, Name und Kategorie auf den Stand, den die Datenbank fuer
	 * den Status des Tickets vorsieht — falls es inzwischen wieder geoeffnet,
	 * geschlossen oder geloescht wurde, eben auf diesen.
	 *
	 * @return {@code true}, wenn nichts (mehr) zu tun ist
	 */
	static boolean nachziehen(Guild guild, long ticketId, int versuch) {
		final JDA.Status status = guild.getJDA().getStatus();
		if (status == JDA.Status.SHUTTING_DOWN || status == JDA.Status.SHUTDOWN) {
			return true;
		}
		// Alles erst unter der Sperre lesen (Zweitpruefung tbrobust): sonst
		// wendet ein Nachziehen, das vor einem Schliessen "offen" gelesen hat
		// und dann auf die Sperre wartet, danach den alten Stand an — Eroeffner
		// darf wieder schreiben, obwohl das Ticket zu ist.
		synchronized (sperre("ticket:" + ticketId)) {
			final Optional<Ticket> ticket = TicketDao.byId(ticketId);
			if (ticket.isEmpty() || ticket.get().status() == Ticket.Status.DELETED) {
				return true;
			}
			final TextChannel channel = guild.getTextChannelById(ticket.get().channelId());
			final Panel panel = ticket.get().panelId() == null ? null
					: PanelDao.byId(ticket.get().panelId()).orElse(null);
			if (channel == null || panel == null) {
				return true;
			}
			final boolean offen = ticket.get().isOpen();
			final boolean fertig = kanalAngleichenOhnePlanen(guild, ticketId, channel, ticket.get().ownerId(), offen,
					ticket.get().channelName(),
					Zielkategorie.fuerVorhandenen(guild, offen ? panel.categoryOpened() : panel.categoryClosed(),
							channel));
			if (fertig) {
				System.out.println("Kanal von Ticket " + ticketId + " nachgezogen („" + ticket.get().channelName()
						+ "“).");
				return true;
			}
		}
		if (versuch + 1 < NACHZIEHEN_HOECHSTENS) {
			nachziehenPlanen(guild, ticketId, versuch + 1);
		} else {
			System.err.println("Kanal von Ticket " + ticketId + ": ließ sich auch nach " + NACHZIEHEN_HOECHSTENS
					+ " Versuchen nicht angleichen — bitte von Hand prüfen.");
		}
		return false;
	}

	/** {@link #kanalAngleichen} ohne neues Planen — das macht {@link #nachziehen} selbst. */
	private static boolean kanalAngleichenOhnePlanen(Guild guild, long ticketId, TextChannel channel, String ownerId,
			boolean offen, String name, Zielkategorie.Platz platz) {
		NUR_PRUEFEN.set(Boolean.TRUE);
		try {
			return kanalAngleichen(guild, ticketId, channel, ownerId, offen, name, platz, "Nachgezogen");
		} finally {
			NUR_PRUEFEN.remove();
		}
	}

	private static final ThreadLocal<Boolean> NUR_PRUEFEN = new ThreadLocal<>();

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
			UMBENENNUNGEN.remove(ticket.channelId());
		}

		// Der Kanal ist weg: der Status muss nachkommen. Scheitert es doch,
		// rettet der Kanalwaechter das Ticket (zweiter Log-Eintrag).
		mitDbWiederholung(() -> {
			TicketDao.markDeleted(ticket.id());
			return null;
		});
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
