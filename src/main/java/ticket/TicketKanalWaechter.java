package ticket;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.annotation.Nonnull;

import db.PanelDao;
import db.TicketDao;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.audit.ActionType;
import net.dv8tion.jda.api.audit.AuditLogEntry;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.channel.ChannelDeleteEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import transcript.TranscriptArchiver;
import util.DiscordLog;

/**
 * Merkt, wenn ein Ticketkanal in Discord von Hand geloescht wird.
 *
 * Der wiederkehrende Fall aus dem Betrieb: jemand raeumt auf und entfernt den
 * Kanal ueber Discord statt ueber den Loeschknopf. Der Bot bekam davon bisher
 * nichts mit — in der Datenbank stand das Ticket weiter als "offen", der
 * Lagebericht zeigte wartende Bewerber, die es nicht mehr gab, und der Verlauf
 * lag nur noch in der Datenbank, also ausgerechnet in dem Teil, den dieses
 * System ausdruecklich als wegwerfbar behandelt. Viermal von Hand berichtigt.
 *
 * Der Waechter macht daraus denselben Ablauf wie beim Loeschknopf, nur
 * rueckwaerts: der Kanal ist schon weg, also wird gerettet was in der
 * Datenbank steht — Archiv-Post in den Storage-Kanal, Log-Eintrag am Panel,
 * Status auf {@code deleted}.
 *
 * Zwei Quellen, weil eine nicht reicht:
 * <ul>
 * <li>das {@link ChannelDeleteEvent}, solange der Bot laeuft,</li>
 * <li>ein Abgleich beim Start, denn wer waehrend eines Neustarts loescht,
 * loest kein Event aus, das noch jemand hoert.</li>
 * </ul>
 */
public class TicketKanalWaechter extends ListenerAdapter {

	static final String GRUND = "Kanal in Discord gelöscht";

	/**
	 * Mehr verwaiste Tickets als das beim Start, und der Waechter fasst nichts
	 * an.
	 *
	 * Denn dann ist die wahrscheinlichere Erklaerung nicht, dass jemand zwanzig
	 * Kanaele geloescht hat, sondern dass der Kanalcache unvollstaendig ist.
	 * Aus dieser Annahme heraus reihenweise Tickets auf "deleted" zu setzen
	 * waere schlimmer als der Zustand, den es zu beheben gilt — die Meldung
	 * bleibt, das Aufraeumen macht dann ein Mensch.
	 */
	static final int HOECHSTENS_BEIM_START = 5;

	/**
	 * Ein einziger Thread.
	 *
	 * Loeschungen sind selten, kommen aber gebuendelt: wer aufraeumt, entfernt
	 * mehrere Kanaele hintereinander. Nacheinander abzuarbeiten haelt die
	 * Archiv-Posts in Reihenfolge und laeuft nicht in Discords Rate-Limit. Und
	 * der Gateway-Thread darf hier ohnehin nicht warten — archivieren heisst
	 * hochladen.
	 */
	private static final ExecutorService ARBEIT = Executors.newSingleThreadExecutor(r -> {
		final Thread t = new Thread(r, "kanal-geloescht");
		t.setDaemon(true);
		return t;
	});

	/** Wer den Kanal entfernt hat — aus dem Audit-Log, sofern es das hergibt. */
	private record Loescher(String id, String name) {
	}

	// -----------------------------------------------------------------------
	// Im Betrieb
	// -----------------------------------------------------------------------

	@Override
	public void onChannelDelete(@Nonnull ChannelDeleteEvent event) {
		if (!event.isFromGuild()) {
			return;
		}
		final Guild guild = event.getGuild();
		final String kanalId = event.getChannel().getId();

		// Auch der Blick in die Datenbank gehoert nicht in den Gateway-Thread:
		// hier laufen alle Events aller Server durch.
		ARBEIT.execute(() -> {
			final Optional<Ticket> ticket = TicketDao.byChannel(kanalId);
			if (ticket.isEmpty()) {
				return;   // irgendein anderer Kanal, davon gibt es viele
			}
			if (TicketService.warEigeneLoeschung(kanalId)) {
				// Der Bot hat gerade selbst geloescht. Archiv, Log-Eintrag und
				// Status macht TicketService.delete; hier waere alles doppelt.
				return;
			}
			rette(guild, ticket.get(), werHatGeloescht(guild, kanalId, 3));
		});
	}

	// -----------------------------------------------------------------------
	// Beim Start
	// -----------------------------------------------------------------------

	/**
	 * Holt nach, was waehrend eines Neustarts passiert ist.
	 *
	 * Ein Deploy dauert ein paar Sekunden, und genau in dieser Luecke geloescht
	 * zu bekommen ist kein exotischer Fall — sondern der, den man ohne diesen
	 * Abgleich nie bemerkt, weil das Event ins Leere lief.
	 */
	@Override
	public void onReady(@Nonnull ReadyEvent event) {
		final net.dv8tion.jda.api.JDA jda = event.getJDA();
		ARBEIT.execute(() -> abgleichAllerServer(jda));
		// Und danach regelmaessig (Lauf archiv, 10.12.2026): scheitert das
		// Retten (Storage-Upload, Ratenlimit, Anhaenge noch in der Spiegelung),
		// blieb das Ticket bis zum naechsten Neustart liegen — der Verlauf
		// solange nur in der Datenbank, und Neustarts sind selten.
		if (WIEDERHOLUNG_GEPLANT.compareAndSet(false, true)) {
			WIEDERHOLUNG.scheduleWithFixedDelay(() -> ARBEIT.execute(() -> abgleichAllerServer(jda)),
					WIEDERHOLEN_MIN, WIEDERHOLEN_MIN, java.util.concurrent.TimeUnit.MINUTES);
		}
	}

	/** Abstand der Wiederholung; der Abgleich liest nur den Cache, kostet also nichts. */
	static final long WIEDERHOLEN_MIN = 15;

	private static final java.util.concurrent.atomic.AtomicBoolean WIEDERHOLUNG_GEPLANT =
			new java.util.concurrent.atomic.AtomicBoolean();

	private static final java.util.concurrent.ScheduledExecutorService WIEDERHOLUNG =
			Executors.newSingleThreadScheduledExecutor(r -> {
				final Thread t = new Thread(r, "kanal-geloescht-wiederholung");
				t.setDaemon(true);
				return t;
			});

	private static void abgleichAllerServer(net.dv8tion.jda.api.JDA jda) {
		// Waehrend eines Neuaufbaus der Sitzung kann der Kanalcache luecken-
		// haft sein — dann lieber eine Runde auslassen.
		if (jda.getStatus() != net.dv8tion.jda.api.JDA.Status.CONNECTED) {
			return;
		}
		for (final Guild guild : jda.getGuilds()) {
			try {
				nachholen(guild);
			} catch (final Throwable e) {
				// Ein Fehler auf einem Server darf weder die anderen noch die
				// naechste Wiederholung kosten.
				System.err.println("Kanalabgleich auf " + guild.getName() + " gescheitert: " + e);
				if (e instanceof VirtualMachineError v) {
					throw v;
				}
			}
		}
	}

	/**
	 * Gilt je Server, nicht fuer alle auf einmal — sonst koennte ein Test den
	 * Abgleich nicht ueber einen einzelnen Server laufen lassen, ohne dabei die
	 * Produktivserver mitzunehmen.
	 */
	private static final java.util.Map<String, Integer> ZU_VIELE_GEMELDET =
			new java.util.concurrent.ConcurrentHashMap<>();

	private static final java.util.Set<Long> BEMERKT = java.util.concurrent.ConcurrentHashMap.newKeySet();

	static void nachholen(Guild guild) {
		final List<Ticket> verwaist = new ArrayList<>();
		for (final Ticket ticket : TicketDao.nichtGeloescht(guild.getId())) {
			// Den hat der Bot gerade selbst geloescht; TicketService.delete
			// stellt gleich den Status um. Sonst kaeme bei der Wiederholung
			// alle 15 min ein zweiter Log-Eintrag "von Hand gelöscht".
			if (guild.getGuildChannelById(ticket.channelId()) == null
					&& !TicketService.warEigeneLoeschung(ticket.channelId())) {
				verwaist.add(ticket);
			}
		}
		if (verwaist.isEmpty()) {
			ZU_VIELE_GEMELDET.remove(guild.getId());
			return;
		}
		if (verwaist.size() > HOECHSTENS_BEIM_START) {
			// Seit der Abgleich alle 15 Minuten laeuft: nur melden, wenn sich
			// die Zahl aendert — stdout/stderr gehen auch in den Discord-Log.
			final Integer vorher = ZU_VIELE_GEMELDET.put(guild.getId(), verwaist.size());
			if (vorher != null && vorher == verwaist.size()) {
				return;
			}
			System.err.println("Auf " + guild.getName() + " fehlen " + verwaist.size()
					+ " Ticketkanäle. Das sind zu viele für einen Zufall — der Bot fasst sie"
					+ " nicht an. Bitte mit ./check.sh nachsehen.");
			return;
		}
		ZU_VIELE_GEMELDET.remove(guild.getId());
		for (final Ticket ticket : verwaist) {
			if (!BEMERKT.add(ticket.id())) {
				// Schon einmal gemeldet und noch nicht gerettet: still erneut versuchen.
				rette(guild, ticket, werHatGeloescht(guild, ticket.channelId(), 1));
				continue;
			}
			DiscordLog.zeile(guild.getId(), "Abgleich: Kanal zu Ticket " + ticket.channelName()
					+ " (id " + ticket.id() + ") gibt es nicht mehr.");
			rette(guild, ticket, werHatGeloescht(guild, ticket.channelId(), 1));
		}
	}

	// -----------------------------------------------------------------------

	/**
	 * Sichert den Verlauf eines Tickets, dessen Kanal es nicht mehr gibt.
	 *
	 * Reihenfolge wie in {@link TicketService#delete}: erst archivieren, dann
	 * den Status umstellen. Bricht das Archivieren ab, bleibt das Ticket in der
	 * Datenbank stehen und faellt beim naechsten Start wieder auf — verloren
	 * ist der Verlauf erst, wenn beides zusammen schiefgeht.
	 */
	private static void rette(Guild guild, Ticket ticket, Loescher von) {
		if (ticket.status() == Ticket.Status.DELETED) {
			return;
		}
		final String vonId = von == null ? null : von.id();

		try {
			// Ein offenes Ticket wird nur noch in der Datenbank geschlossen.
			// Umbenennen und verschieben faellt aus, es gibt ja nichts mehr,
			// was man umbenennen koennte.
			if (ticket.isOpen()) {
				TicketDao.close(ticket.id(), vonId, GRUND, ticket.channelName());
			}

			final Panel panel = ticket.panelId() == null
					? null
					: PanelDao.byId(ticket.panelId()).orElse(null);

			final Optional<Ticket> aktuell = TicketDao.byId(ticket.id());
			if (aktuell.isEmpty()) {
				return;
			}
			// Liegt der Verlauf danach nicht im Storage-Kanal, bleibt das Ticket
			// stehen und faellt beim naechsten Start wieder auf — so verspricht
			// es der Kommentar oben. Bis 09.12.2026 wurde ein gescheiterter
			// Upload nur geloggt und das Ticket trotzdem auf 'deleted' gesetzt;
			// dann versuchte es nie wieder jemand.
			if (!TranscriptArchiver.archiviereNachKanalLoeschung(guild, aktuell.get(), panel, vonId)) {
				System.err.println("Ticket " + ticket.channelName() + " (id " + ticket.id()
						+ "): Kanal ist weg, der Verlauf liegt noch nicht im Archiv — Ticket bleibt"
						+ " stehen, der nächste Start versucht es erneut.");
				return;
			}

			TicketDao.markDeleted(ticket.id());

			DiscordLog.zeile(guild.getId(), "Ticketkanal " + ticket.channelName() + " (id " + ticket.id()
					+ ") wurde in Discord gelöscht"
					+ (von == null ? "" : " von " + von.name())
					+ " — Verlauf gesichert, Status steht auf 'deleted'.");
		} catch (final RuntimeException e) {
			System.err.println("Ticket " + ticket.channelName() + " (id " + ticket.id()
					+ "): Kanal ist weg, der Verlauf konnte aber nicht gesichert werden: " + e);
		}
	}

	/**
	 * Fragt das Audit-Log, wer den Kanal entfernt hat.
	 *
	 * Nur fuer den Nachweis im Log-Eintrag — scheitert es, wird trotzdem
	 * gerettet. Der Eintrag steht nicht immer sofort im Audit-Log, deshalb im
	 * Betrieb mehrere Anlaeufe; beim Abgleich nach dem Start ist die Loeschung
	 * lange her, da lohnt kein Warten.
	 */
	private static Loescher werHatGeloescht(Guild guild, String kanalId, int versuche) {
		if (!guild.getSelfMember().hasPermission(Permission.VIEW_AUDIT_LOGS)) {
			return null;
		}
		for (int versuch = 0; versuch < versuche; versuch++) {
			try {
				for (final AuditLogEntry eintrag : guild.retrieveAuditLogs()
						.type(ActionType.CHANNEL_DELETE).limit(25).complete()) {
					if (kanalId.equals(eintrag.getTargetId())) {
						final User nutzer = eintrag.getUser();
						return new Loescher(eintrag.getUserId(),
								nutzer == null ? eintrag.getUserId() : nutzer.getName());
					}
				}
			} catch (final RuntimeException e) {
				System.err.println("Audit-Log von " + guild.getName() + " nicht lesbar: "
						+ e.getMessage());
				return null;
			}
			if (versuch + 1 < versuche) {
				kurzWarten();
			}
		}
		return null;
	}

	private static void kurzWarten() {
		try {
			Thread.sleep(700);
		} catch (final InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
