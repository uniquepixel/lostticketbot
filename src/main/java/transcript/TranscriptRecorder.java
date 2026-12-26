package transcript;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.annotation.Nonnull;

import db.Database;
import lostticketbot.Bot;
import model.Ticket;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Message.Attachment;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionRecreateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.utils.FileUpload;
import db.TicketDao;

/**
 * Schreibt den Verlauf offener Tickets laufend mit.
 *
 * Warum laufend und nicht erst beim Schliessen, wie Ticket Tool es macht:
 * Discords Anhang-URLs sind signiert und laufen nach etwa einem Tag ab. Wer den
 * Verlauf erst beim Schliessen aus der Kanalhistorie holt, hat bei einem zwei
 * Wochen alten Ticket tote Bilder. Wir spiegeln Anhaenge deshalb sofort in
 * einen eigenen Storage-Kanal und merken uns nur, wo sie liegen.
 *
 * Nebeneffekt: geloeschte und bearbeitete Nachrichten bleiben nachvollziehbar.
 * In einem Beschwerde-Ticket ist das eher Feature als Problem.
 */
public class TranscriptRecorder extends ListenerAdapter {

	/**
	 * Anhaenge werden ausserhalb des Event-Threads gespiegelt - Herunterladen
	 * und wieder Hochladen dauert, und der Gateway-Thread darf dabei nicht
	 * warten. Klein gehalten, damit ein Bilderschwall die Maschine nicht
	 * belegt; die Warteschlange laeuft dann eben etwas hinterher.
	 */
	private static final ExecutorService MIRROR = Executors.newFixedThreadPool(2, r -> {
		final Thread t = new Thread(r, "attachment-mirror");
		t.setDaemon(true);
		return t;
	});

	/**
	 * Eigener Faden fuer das Nachholen: es liest je Ticketkanal den ganzen
	 * Verlauf und hat im Gateway-Thread nichts verloren.
	 */
	private static final ExecutorService NACHHOLEN = Executors.newSingleThreadExecutor(r -> {
		final Thread t = new Thread(r, "verlauf-nachholen");
		t.setDaemon(true);
		return t;
	});

	/**
	 * Der Mitschnitt laeuft in einem eigenen Faden, nicht im Event-Thread.
	 *
	 * Anlass (Lauf tbrobust, 10.12.2026): jede Nachricht auf beiden Servern
	 * fragt hier die Datenbank, ob ihr Kanal ein Ticket ist. Mit getrennter
	 * Datenbank wartete jede davon zehn Sekunden auf eine Verbindung — im
	 * Lesethread des Gateways. Zwoelf Nachrichten hielten ihn zwei Minuten
	 * fest, Discord kappte die Sitzung, und jede Interaktion dahinter lief ab.
	 *
	 * Ein einziger Faden: Anlegen, Bearbeiten und Loeschen derselben Nachricht
	 * muessen in dieser Reihenfolge ankommen.
	 */
	/** So viele Ereignisse duerfen auf den Mitschnitt warten. */
	static final int MITSCHNITT_PLAETZE = 5_000;

	private static final ExecutorService MITSCHNITT = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
			java.util.concurrent.TimeUnit.MILLISECONDS,
			// Begrenzt (Zweitpruefung tbrobust): haengt die Datenbank, ohne
			// abzulehnen, wartet jede Nachricht beider Server bis zu zehn
			// Sekunden — ohne Grenze wuchse die Schlange bis zum Speicherende.
			// Was nicht mehr hineinpasst, holt der Abgleich nach.
			new java.util.concurrent.LinkedBlockingQueue<>(MITSCHNITT_PLAETZE), r -> {
				final Thread t = new Thread(r, "mitschnitt");
				t.setDaemon(true);
				return t;
			}, (aufgabe, pool) -> lueckeVermerken("Warteschlange voll",
					new IllegalStateException(MITSCHNITT_PLAETZE + " Ereignisse warten schon")));

	/** Die Verbindung, fuer das Nachholen nach einer Datenbank-Stoerung. */
	private static volatile JDA jdaFuerNachholen;

	/**
	 * Ist beim Mitschreiben die Datenbank ausgefallen? Dann fehlt etwas, und
	 * zwar unbekannt wo — schon die Frage "ist das ein Ticketkanal?" ging
	 * nicht. Sobald die Datenbank wieder antwortet, wird jeder Ticketkanal
	 * abgeglichen.
	 */
	private static final java.util.concurrent.atomic.AtomicBoolean LUECKE =
			new java.util.concurrent.atomic.AtomicBoolean();

	static {
		Database.beiWiederkehr(TranscriptRecorder::lueckeSchliessen);
	}

	/** Fuer Tests: wartet, bis alles bis jetzt Eingegangene mitgeschrieben ist. */
	public static boolean mitschnittAbwarten(long maxMs) {
		try {
			final java.util.concurrent.Future<?> f = MITSCHNITT.submit(() -> {
			});
			return f.get(maxMs, java.util.concurrent.TimeUnit.MILLISECONDS) == null;
		} catch (final Exception e) {
			return false;
		}
	}

	private static void imMitschnitt(JDA jda, String was, Runnable arbeit) {
		jdaFuerNachholen = jda;
		MITSCHNITT.execute(() -> {
			final long fehlerVorher = FEHLSCHLAEGE.get();
			try {
				arbeit.run();
				// Eine Luecke ohne Stoerungsvermerk (eine einzelne abgerissene
				// Verbindung nach einem schnellen Postgres-Neustart) meldet
				// keine Wiederkehr — dann hier schliessen, sobald ein Schritt
				// wieder ohne Fehler durchging.
				if (LUECKE.get() && FEHLSCHLAEGE.get() == fehlerVorher && !Database.gestoert()) {
					lueckeSchliessen();
				}
			} catch (final Database.DatabaseException e) {
				lueckeVermerken(was, e);
			} catch (final RuntimeException e) {
				System.err.println("Mitschnitt (" + was + ") gescheitert: " + e);
			}
		});
	}

	private static final java.util.concurrent.atomic.AtomicLong FEHLSCHLAEGE =
			new java.util.concurrent.atomic.AtomicLong();

	private static void lueckeVermerken(String was, RuntimeException e) {
		FEHLSCHLAEGE.incrementAndGet();
		if (LUECKE.compareAndSet(false, true)) {
			System.err.println("Mitschnitt: Datenbank nicht erreichbar (" + was + ": " + e.getMessage()
					+ "). Was jetzt in Tickets geschrieben wird, holt der Bot nach, sobald sie wieder antwortet.");
		}
	}

	/**
	 * Nach einer Datenbank-Stoerung: alle Ticketkanaele abgleichen. Laeuft im
	 * Nachhol-Faden; der Aufrufer (oft der, der die Wiederkehr bemerkt hat)
	 * wartet nicht.
	 */
	static void lueckeSchliessen() {
		final JDA jda = jdaFuerNachholen;
		if (jda == null || !LUECKE.compareAndSet(true, false)) {
			return;
		}
		System.out.println("Mitschnitt: Datenbank antwortet wieder — Ticketverläufe werden abgeglichen.");
		nachholenAnstossen(jda);
	}

	@Override
	public void onMessageReceived(@Nonnull MessageReceivedEvent event) {
		if (!event.isFromGuild()) {
			return;
		}
		final Message message = event.getMessage();
		imMitschnitt(event.getJDA(), "neue Nachricht", () -> {
			final Optional<Ticket> ticket = ticketZu(message.getChannel());
			if (ticket.isEmpty()) {
				return;
			}
			erfasse(ticket.get().id(), message);
		});
	}

	/**
	 * Das Ticket zu einem Kanal — auch fuer einen Thread im Ticketkanal.
	 *
	 * Bis 10.12.2026 zaehlte nur der Ticketkanal selbst. Ein Thread darin hat
	 * eine eigene Kanal-ID; seine Nachrichten kamen nie in die Datenbank und
	 * verschwanden mit dem Kanal, ohne je im Archiv zu liegen. Discord laesst
	 * jeden Threads anlegen, der im Kanal schreiben darf, sofern der Server es
	 * nicht ausdruecklich verbietet.
	 */
	static Optional<Ticket> ticketZu(MessageChannel kanal) {
		if (kanal instanceof ThreadChannel thread) {
			return TicketDao.byChannel(thread.getParentChannel().getId());
		}
		return TicketDao.byChannel(kanal.getId());
	}

	/**
	 * Schreibt eine Nachricht in den Verlauf und spiegelt ihre Anhaenge.
	 *
	 * @return true, wenn die Nachricht neu war
	 */
	boolean erfasse(long ticketId, Message message) {
		return erfasse(ticketId, message, false);
	}

	/**
	 * @param streng vor dem Loeschen: ein Schreibfehler wirft, statt nur
	 *               geloggt zu werden — sonst fiele der Kanal ohne die Nachricht
	 */
	boolean erfasse(long ticketId, Message message, boolean streng) {
		final long rowId;
		try {
			rowId = Database.insertIgnoringConflict(
					"INSERT INTO ticket_messages "
							+ "(ticket_id, message_id, author_id, author_name, author_bot, content, embeds_json, sent_at, "
							+ "thread_id, thread_name) "
							+ "VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?) "
							+ "ON CONFLICT (ticket_id, message_id) DO NOTHING",
					ticketId,
					message.getId(),
					message.getAuthor().getId(),
					message.getAuthor().getName(),
					message.getAuthor().isBot(),
					textVon(message),
					embedsVon(message),
					java.sql.Timestamp.from(message.getTimeCreated().toInstant()),
					message.getChannel() instanceof ThreadChannel t ? t.getId() : null,
					message.getChannel() instanceof ThreadChannel t ? t.getName() : null);
		} catch (final RuntimeException e) {
			System.err.println("Transcript-Zeile konnte nicht geschrieben werden: " + e.getMessage());
			if (streng) {
				throw e;
			}
			// Nicht nur loggen: sobald die Datenbank wieder antwortet, holt
			// der Abgleich die Zeile aus dem Kanal nach (Lauf tbrobust).
			lueckeVermerken("Nachricht " + message.getId(), e);
			return false;
		}

		// 0 heisst: die Nachricht war schon erfasst (Wiederverbindung des
		// Gateways kann eine Nachricht erneut liefern, und das Nachholen laeuft
		// neben dem Betrieb). Dann auch die Anhaenge nicht ein zweites Mal
		// spiegeln.
		if (rowId == 0L) {
			return false;
		}

		spiegelnAnstossen(ticketId, rowId, anhaengeVon(message));
		return true;
	}

	private void spiegelnAnstossen(long ticketId, long rowId, List<Attachment> anhaenge) {
		if (anhaenge.isEmpty()) {
			return;
		}
		System.out.println("Ticket " + ticketId + ": " + anhaenge.size()
				+ " Anhang/Anhaenge werden gespiegelt.");
		// execute() statt submit(): submit() faengt jede Ausnahme im Future
		// ab, und wenn niemand den abfragt, verschwindet der Fehler spurlos.
		// Genau das hat den ersten fehlgeschlagenen Spiegelversuch verborgen.
		spiegelBeginnt(ticketId);
		try {
			MIRROR.execute(() -> {
				try {
					mirrorAttachments(ticketId, rowId, anhaenge);
				} finally {
					spiegelEndet(ticketId);
				}
			});
		} catch (final RuntimeException e) {
			spiegelEndet(ticketId);
			throw e;
		}
	}

	// -----------------------------------------------------------------------
	// Nachholen, was geschrieben wurde, waehrend der Bot nicht zuhoerte
	// -----------------------------------------------------------------------

	/**
	 * Beim Start: jeden Ticketkanal gegen die Datenbank abgleichen.
	 *
	 * Anlass: in der Nacht zum 19.11.2026 stand der Server elf Stunden. Was in
	 * dieser Zeit in Tickets geschrieben wurde, kam nie als Event an und fehlte
	 * danach im Verlauf - und damit spaeter im Archiv, das nur aus der
	 * Datenbank gebaut wird. Dasselbe gilt im Kleinen fuer jeden Neustart und
	 * fuer uebernommene Tickets, deren Verlauf vor der Uebernahme liegt.
	 */
	@Override
	public void onReady(@Nonnull ReadyEvent event) {
		jdaFuerNachholen = event.getJDA();
		nachholenAnstossen(event.getJDA());
	}

	/**
	 * Baut das Gateway die Sitzung neu auf (statt sie fortzusetzen), liefert
	 * Discord die Events der Luecke nicht nach.
	 */
	@Override
	public void onSessionRecreate(@Nonnull SessionRecreateEvent event) {
		nachholenAnstossen(event.getJDA());
	}

	private static void nachholenAnstossen(JDA jda) {
		NACHHOLEN.execute(() -> {
			for (final Guild guild : jda.getGuilds()) {
				try {
					FUER_LOESCHEN.nachholen(guild);
				} catch (final RuntimeException e) {
					// Flattert die Datenbank noch, beim naechsten Mal erneut
					// (Zweitpruefung tbrobust) — sonst galt die Luecke als zu.
					if (Database.verbindungsfehler(e)) {
						LUECKE.set(true);
					}
					System.err.println("Verlauf nachholen auf " + guild.getName() + " gescheitert: " + e);
				}
			}
		});
	}

	/**
	 * Traegt fuer jedes nicht geloeschte Ticket des Servers nach, was im Kanal
	 * steht und in der Datenbank fehlt. Je Server, damit ein Test nur den
	 * Testserver durchgehen kann.
	 *
	 * Nur Fehlendes: Bearbeitungen und Loeschungen aus der Luecke bleiben
	 * unbemerkt, der bereits erfasste Text wird nie ueberschrieben. Ergaenzt
	 * werden allein fehlende Embeds, und eine falsche "bearbeitet"-Marke
	 * faellt weg.
	 *
	 * @return Zahl der nachgetragenen Nachrichten
	 */
	int nachholen(Guild guild) {
		int gesamt = 0;
		for (final Ticket ticket : TicketDao.nichtGeloescht(guild.getId())) {
			final TextChannel kanal = guild.getTextChannelById(ticket.channelId());
			if (kanal == null) {
				// Kanal weg: das ist Sache des TicketKanalWaechters.
				continue;
			}
			try {
				gesamt += nachholenTicket(ticket, kanal, false);
			} catch (final RuntimeException e) {
				if (Database.verbindungsfehler(e)) {
					LUECKE.set(true);
				}
				System.err.println("Verlauf von Ticket " + ticket.id() + " nicht nachholbar: " + e);
			}
		}
		return gesamt;
	}

	/**
	 * Gleicht ein Ticket gegen seinen Kanal ab, solange es ihn noch gibt —
	 * samt aller Threads darin, offener wie archivierter.
	 *
	 * Neben fehlenden Nachrichten werden auch Anhaenge nachgespiegelt, deren
	 * Spiegelung damals gescheitert ist: im noch stehenden Kanal liefert
	 * Discord eine frische signierte Adresse, nach dem Loeschen gibt es keine
	 * mehr.
	 *
	 * Wirft, wenn der Kanal oder einer seiner Threads nicht lesbar ist — wer
	 * vor dem Loeschen abgleicht, muss das wissen.
	 *
	 * @return Zahl der nachgetragenen Nachrichten
	 */
	int nachholenTicket(Ticket ticket, TextChannel kanal, boolean streng) {
		final Set<String> bekannt = new HashSet<>(Database.query(
				"SELECT message_id FROM ticket_messages WHERE ticket_id = ?",
				rs -> rs.getString(1), ticket.id()));
		// Erfasste Zeilen, an denen noch etwas nachzuziehen sein koennte:
		// ohne Embeds (vor dem 20.11.2026 wurden keine mitgeschrieben)
		// oder als bearbeitet gefuehrt (bis dahin auch nach einer blossen
		// Linkvorschau).
		final Set<String> ohneEmbeds = new HashSet<>(Database.query(
				"SELECT message_id FROM ticket_messages WHERE ticket_id = ? AND embeds_json IS NULL",
				rs -> rs.getString(1), ticket.id()));
		// Und Zeilen ohne Text: bis 12.12.2026 stand eine weitergeleitete
		// Nachricht, ein Sticker oder eine Umfrage leer im Verlauf.
		final Set<String> ohneText = new HashSet<>(Database.query(
				"SELECT message_id FROM ticket_messages WHERE ticket_id = ? AND COALESCE(content, '') = ''",
				rs -> rs.getString(1), ticket.id()));
		final Set<String> alsBearbeitet = new HashSet<>(Database.query(
				"SELECT message_id FROM ticket_messages WHERE ticket_id = ? AND edited_at IS NOT NULL",
				rs -> rs.getString(1), ticket.id()));

		final List<MessageChannel> quellen = new ArrayList<>();
		quellen.add(kanal);
		quellen.addAll(threadsVon(kanal));

		final List<Message> fehlend = new ArrayList<>();
		final List<Message> mitAnhang = new ArrayList<>();
		int ergaenzt = 0;
		int textErgaenzt = 0;
		for (final MessageChannel quelle : quellen) {
			final List<Message> fehlendHier = new ArrayList<>();
			// forEachRemaining statt for-each: liest seitenweise synchron und
			// wirft, wenn Discord eine Seite verweigert — ein stiller Abbruch
			// waere vor dem Loeschen genau der Fehler, den es zu verhindern gilt.
			final List<Message> verlauf = new ArrayList<>();
			quelle.getIterableHistory().forEachRemaining(m -> {
				verlauf.add(m);
				return true;
			});
			for (final Message message : verlauf) {
				if (!bekannt.contains(message.getId())) {
					fehlendHier.add(message);
					continue;
				}
				if (!anhaengeVon(message).isEmpty()) {
					mitAnhang.add(message);
				}
				if (ohneText.contains(message.getId())) {
					final String text = textVon(message);
					if (!text.isEmpty()) {
						// erfasst_at neu: ein schon geschriebenes Archiv kennt den
						// Text nicht und gilt damit als veraltet (archivIstAktuell).
						textErgaenzt += Database.update(
								"UPDATE ticket_messages SET content = ?, erfasst_at = CURRENT_TIMESTAMP "
										+ "WHERE ticket_id = ? AND message_id = ? AND COALESCE(content, '') = ''",
								text, ticket.id(), message.getId());
					}
				}
				if (ohneEmbeds.contains(message.getId())) {
					final String embeds = embedsVon(message);
					if (embeds != null) {
						// erfasst_at neu wie beim Text (Eigeninitiative 12.12.2026):
						// sonst kaeme ein nach dem Archiv nachgetragenes Embed beim
						// Loeschen nicht mehr ins Archiv.
						ergaenzt += Database.update(
								"UPDATE ticket_messages SET embeds_json = CAST(? AS jsonb), erfasst_at = CURRENT_TIMESTAMP "
										+ "WHERE ticket_id = ? AND message_id = ? AND embeds_json IS NULL",
								embeds, ticket.id(), message.getId());
					}
				}
				if (alsBearbeitet.contains(message.getId()) && !message.isEdited()) {
					Database.update(
							"UPDATE ticket_messages SET edited_at = NULL WHERE ticket_id = ? AND message_id = ?",
							ticket.id(), message.getId());
				}
			}
			// Der Verlauf kommt neueste zuerst; eingetragen wird in der
			// Reihenfolge, in der geschrieben wurde.
			Collections.reverse(fehlendHier);
			fehlend.addAll(fehlendHier);
		}
		if (ergaenzt > 0) {
			System.out.println("Ticket " + ticket.id() + " (" + ticket.channelName() + "): bei "
					+ ergaenzt + " Nachricht(en) die Embeds ergänzt.");
		}
		if (textErgaenzt > 0) {
			System.out.println("Ticket " + ticket.id() + " (" + ticket.channelName() + "): bei "
					+ textErgaenzt + " Nachricht(en) den Text ergänzt (Weiterleitung, Sticker, Umfrage).");
		}
		int neu = 0;
		for (final Message message : fehlend) {
			if (erfasse(ticket.id(), message, streng)) {
				neu++;
			}
		}
		if (neu > 0) {
			System.out.println("Ticket " + ticket.id() + " (" + ticket.channelName() + "): "
					+ neu + " Nachricht(en) nachgetragen, die der Bot nicht mitbekommen hatte.");
		}
		final int nachgespiegelt = anhaengeNachspiegeln(ticket.id(), mitAnhang);
		if (nachgespiegelt > 0) {
			System.out.println("Ticket " + ticket.id() + " (" + ticket.channelName() + "): "
					+ nachgespiegelt + " Anhang/Anhänge erneut zum Spiegeln angestoßen.");
		}
		return neu;
	}

	/**
	 * Alle Threads eines Ticketkanals: offene aus dem Cache, archivierte per
	 * Abfrage (oeffentliche und private — der Bot hat Administrator).
	 */
	static List<ThreadChannel> threadsVon(TextChannel kanal) {
		final java.util.Map<String, ThreadChannel> threads = new java.util.LinkedHashMap<>();
		for (final ThreadChannel t : kanal.getThreadChannels()) {
			threads.put(t.getId(), t);
		}
		kanal.retrieveArchivedPublicThreadChannels().forEachRemaining(t -> {
			threads.putIfAbsent(t.getId(), t);
			return true;
		});
		kanal.retrieveArchivedPrivateThreadChannels().forEachRemaining(t -> {
			threads.putIfAbsent(t.getId(), t);
			return true;
		});
		return new ArrayList<>(threads.values());
	}

	/**
	 * Stoesst die Spiegelung fuer Anhaenge erfasster Nachrichten an, die weder
	 * im Storage liegen noch als zu gross vermerkt sind.
	 *
	 * Zugeordnet wird ueber den Dateinamen je Nachricht (die Storage-Zeile
	 * kennt die Original-ID nicht): zwei gleichnamige Dateien zaehlen doppelt.
	 */
	private int anhaengeNachspiegeln(long ticketId, List<Message> nachrichten) {
		int angestossen = 0;
		for (final Message message : nachrichten) {
			final Optional<Long> rowId = Database.queryOne(
					"SELECT id FROM ticket_messages WHERE ticket_id = ? AND message_id = ?",
					rs -> rs.getLong(1), ticketId, message.getId());
			if (rowId.isEmpty()) {
				continue;
			}
			final List<String> gespiegelt = new ArrayList<>(Database.query(
					"SELECT filename FROM ticket_attachments WHERE ticket_message_id = ?",
					rs -> rs.getString(1), rowId.get()));
			final Set<String> zuGross = new HashSet<>(Database.query(
					"SELECT attachment_id FROM ticket_anhang_luecken WHERE ticket_message_id = ? "
							+ "AND grund LIKE 'zu groß%'",
					rs -> rs.getString(1), rowId.get()));
			final List<Attachment> offen = new ArrayList<>();
			for (final Attachment a : anhaengeVon(message)) {
				if (zuGross.contains(a.getId())) {
					continue;
				}
				if (!gespiegelt.remove(a.getFileName())) {
					offen.add(a);
				}
			}
			if (!offen.isEmpty()) {
				spiegelnAnstossen(ticketId, rowId.get(), offen);
				angestossen += offen.size();
			}
		}
		return angestossen;
	}

	// -----------------------------------------------------------------------
	// Vor dem Loeschen
	// -----------------------------------------------------------------------

	/** Der Recorder haelt keinen Zustand je Instanz; eine eigene reicht. */
	private static final TranscriptRecorder FUER_LOESCHEN = new TranscriptRecorder();

	/**
	 * Zieht vor dem Loeschen alles aus dem Kanal nach, was die Datenbank nicht
	 * kennt, und spiegelt fehlende Anhaenge — solange die Quelle noch steht.
	 *
	 * Anlass (Lauf archiv, 10.12.2026): das Archiv wird allein aus der
	 * Datenbank gebaut. Was dort fehlte — ein verpasstes Event, ein
	 * DB-Aussetzer beim Mitschreiben ("Transcript-Zeile konnte nicht
	 * geschrieben werden"), eine gescheiterte Spiegelung, jede Nachricht in
	 * einem Thread —, fiel bisher mit dem Kanal, obwohl Discord es bis zur
	 * letzten Sekunde noch hatte.
	 *
	 * Danach wartet der Aufrufer auf die Spiegelungen und fragt
	 * {@link #spiegelFehler(long)}.
	 *
	 * @throws RuntimeException wenn der Kanal nicht vollstaendig lesbar ist
	 */
	public static void sichereVorDemLoeschen(TextChannel kanal, Ticket ticket, long maxWartenMs) {
		// Je Ticket nur ein Abgleich zugleich (Doppelklick): zwei parallele
		// haetten dieselben offenen Anhaenge doppelt gespiegelt, und der
		// zweite setzte den Fehlerzaehler des ersten zurueck (Zweitpruefung
		// 10.12.2026).
		synchronized (ABGLEICH_SPERREN.computeIfAbsent(ticket.id(), k -> new Object())) {
			// Erst laufende Spiegelungen abwarten: deren Zeile steht noch
			// nicht in ticket_attachments, der Abgleich hielte sie sonst fuer
			// offen und stiesse sie ein zweites Mal an.
			if (!warteAufSpiegel(ticket.id(), maxWartenMs)) {
				throw new IllegalStateException("Anhänge werden noch gespiegelt");
			}
			SPIEGEL_FEHLER.remove(ticket.id());
			FUER_LOESCHEN.nachholenTicket(ticket, kanal, true);
			if (!warteAufSpiegel(ticket.id(), maxWartenMs)) {
				throw new IllegalStateException("Anhänge werden noch gespiegelt");
			}
		}
	}

	private static final java.util.Map<Long, Object> ABGLEICH_SPERREN =
			new java.util.concurrent.ConcurrentHashMap<>();

	@Override
	public void onMessageUpdate(@Nonnull MessageUpdateEvent event) {
		if (!event.isFromGuild()) {
			return;
		}
		final Message message = event.getMessage();
		imMitschnitt(event.getJDA(), "Bearbeitung", () -> {
			if (ticketZu(message.getChannel()).isPresent()) {
				aktualisiere(message);
			}
		});
	}

	/**
	 * Zieht Text und Embeds einer geaenderten Nachricht nach.
	 *
	 * "Bearbeitet" wird sie nur, wenn Discord sie selbst so fuehrt. Ein
	 * Update-Event kommt naemlich auch, wenn Discord einer Nachricht mit Link
	 * nachtraeglich die Vorschau anhaengt: bis 20.11.2026 stand deshalb jede
	 * zweite Nachricht mit Link (108 von 206) als "bearbeitet" im Transcript,
	 * obwohl niemand sie angefasst hatte.
	 */
	void aktualisiere(Message message) {
		Database.update(
				"UPDATE ticket_messages SET content = ?, embeds_json = CAST(? AS jsonb), "
						+ "edited_at = CASE WHEN ? THEN CURRENT_TIMESTAMP ELSE edited_at END "
						+ "WHERE message_id = ?",
				textVon(message), embedsVon(message), message.isEdited(), message.getId());
	}

	// -----------------------------------------------------------------------
	// Was ausser dem eigenen Text zu einer Nachricht gehoert
	// -----------------------------------------------------------------------

	/*
	 * Anlass (Eigeninitiative 12.12.2026): 19 von 5307 Nachrichten von Menschen
	 * standen ganz leer im Verlauf — ohne Text, Embed und Anhang. An den zwei
	 * noch stehenden nachgesehen: eine weitergeleitete Nachricht (Discords
	 * "Weiterleiten": Text, Anhaenge und Embeds stecken dann im Schnappschuss,
	 * die Nachricht selbst ist leer) und ein Sticker. Die anderen 17 lagen in
	 * schon geloeschten Tickets; was dort weitergeleitet wurde, steht in
	 * keinem Archiv.
	 */

	/** Die Schnappschuesse einer weitergeleiteten Nachricht; sonst leer. */
	private static List<net.dv8tion.jda.api.entities.messages.MessageSnapshot> weitergeleitetes(Message message) {
		try {
			final List<net.dv8tion.jda.api.entities.messages.MessageSnapshot> s = message.getMessageSnapshots();
			return s == null ? List.of() : s;
		} catch (final RuntimeException e) {
			return List.of();
		}
	}

	/** Eigene Anhaenge und die einer weitergeleiteten Nachricht. */
	public static List<Attachment> anhaengeVon(Message message) {
		final List<Attachment> alle = new ArrayList<>();
		if (message.getAttachments() != null) {
			alle.addAll(message.getAttachments());
		}
		for (final net.dv8tion.jda.api.entities.messages.MessageSnapshot s : weitergeleitetes(message)) {
			if (s.getAttachments() != null) {
				alle.addAll(s.getAttachments());
			}
		}
		return alle;
	}

	/**
	 * Der Text fuer den Verlauf: der eigene, dazu Weitergeleitetes, Sticker und
	 * Umfrage. Ein Fehler beim Lesen der Zusaetze darf den eigenen Text nicht
	 * kosten.
	 */
	static String textVon(Message message) {
		final String eigener = message.getContentRaw();
		try {
			final List<String> weiter = new ArrayList<>();
			for (final net.dv8tion.jda.api.entities.messages.MessageSnapshot s : weitergeleitetes(message)) {
				weiter.add(textMit(s.getContentRaw(), List.of(), stickerNamen(s.getStickers()), null));
			}
			String umfrage = null;
			final net.dv8tion.jda.api.entities.messages.MessagePoll poll = message.getPoll();
			if (poll != null && poll.getQuestion() != null) {
				final List<String> antworten = new ArrayList<>();
				if (poll.getAnswers() != null) {
					for (final var a : poll.getAnswers()) {
						antworten.add(a.getText());
					}
				}
				umfrage = poll.getQuestion().getText() + (antworten.isEmpty() ? "" : " — " + String.join(" / ", antworten));
			}
			return textMit(eigener, weiter, stickerNamen(message.getStickers()), umfrage);
		} catch (final RuntimeException e) {
			System.err.println("Zusätze von Nachricht " + message.getId() + " nicht lesbar: " + e);
			return eigener == null ? "" : eigener;
		}
	}

	private static List<String> stickerNamen(List<net.dv8tion.jda.api.entities.sticker.StickerItem> sticker) {
		final List<String> namen = new ArrayList<>();
		if (sticker != null) {
			for (final net.dv8tion.jda.api.entities.sticker.StickerItem s : sticker) {
				namen.add(s.getName());
			}
		}
		return namen;
	}

	/** Marke vor weitergeleitetem Text; steht allein, wenn nur Anhaenge weitergeleitet wurden. */
	static final String WEITERGELEITET = "↪ Weitergeleitet";

	/**
	 * Setzt den Verlaufstext zusammen. Ohne Zusaetze kommt der eigene Text
	 * unveraendert zurueck.
	 *
	 * @param weitergeleitet je Schnappschuss dessen Text (leer, wenn er nur Anhaenge trug)
	 */
	static String textMit(String eigener, List<String> weitergeleitet, List<String> sticker, String umfrage) {
		final List<String> teile = new ArrayList<>();
		if (eigener != null && !eigener.isEmpty()) {
			teile.add(eigener);
		}
		for (final String w : weitergeleitet) {
			teile.add(w == null || w.isEmpty() ? WEITERGELEITET : WEITERGELEITET + ":\n" + w);
		}
		for (final String s : sticker) {
			teile.add("[Sticker: " + s + "]");
		}
		if (umfrage != null && !umfrage.isEmpty()) {
			teile.add("[Umfrage: " + umfrage + "]");
		}
		return String.join("\n", teile);
	}

	/** Die Embeds als JSON; ein Fehler dabei darf die Nachricht nicht kosten. */
	private static String embedsVon(Message message) {
		try {
			final List<net.dv8tion.jda.api.entities.MessageEmbed> alle = new ArrayList<>();
			if (message.getEmbeds() != null) {
				alle.addAll(message.getEmbeds());
			}
			for (final net.dv8tion.jda.api.entities.messages.MessageSnapshot s : weitergeleitetes(message)) {
				if (s.getEmbeds() != null) {
					alle.addAll(s.getEmbeds());
				}
			}
			return Einbettungen.alsJson(alle);
		} catch (final RuntimeException e) {
			System.err.println("Embeds von Nachricht " + message.getId() + " nicht lesbar: " + e);
			return null;
		}
	}

	@Override
	public void onMessageDelete(@Nonnull MessageDeleteEvent event) {
		if (!event.isFromGuild()) {
			return;
		}
		final MessageChannel kanal = event.getChannel();
		final String messageId = event.getMessageId();
		imMitschnitt(event.getJDA(), "Löschung", () -> {
			if (ticketZu(kanal).isEmpty()) {
				return;
			}
			// Der Inhalt bleibt stehen, nur der Zeitpunkt der Loeschung kommt dazu.
			Database.update(
					"UPDATE ticket_messages SET deleted_at = CURRENT_TIMESTAMP WHERE message_id = ?",
					messageId);
		});
	}

	/**
	 * Laedt jeden Anhang herunter und legt ihn unveraendert im Storage-Kanal ab.
	 *
	 * Bewusst ohne Umkodierung: Speicher ist bei diesem Ansatz unbegrenzt und
	 * kostenlos, eine Bildpipeline wuerde also nur ein Problem loesen, das es
	 * nicht gibt - und dabei Qualitaet kosten und eine Abhaengigkeit einbringen.
	 */
	private void mirrorAttachments(long ticketId, long messageRowId, List<Attachment> attachments) {
		final TextChannel storage = TranscriptArchiver.storageKanal();
		if (storage == null) {
			System.err.println("Kein Storage-Kanal erreichbar - " + attachments.size()
					+ " Anhang/Anhaenge aus Ticket " + ticketId + " werden nicht gesichert.");
			spiegelFehlgeschlagen(ticketId, attachments.size());
			for (final Attachment a : attachments) {
				vermerkeLuecke(ticketId, messageRowId, a, "Spiegeln gescheitert: kein Storage-Kanal erreichbar");
			}
			return;
		}
		final long grenze = grenzeFuerTests > 0 ? grenzeFuerTests : storage.getGuild().getMaxFileSize();

		for (final Attachment attachment : attachments) {
			// Groesser, als der Storage-Server annimmt: kein Versuch kann das
			// je schaffen. Vermerken statt dreimal 35 s zu wiederholen, damit
			// das Archiv wenigstens sagt, dass es die Datei gab — und das
			// Loeschen nicht ewig an ihr haengt.
			if (grenze > 0 && attachment.getSize() > grenze) {
				vermerkeZuGross(ticketId, messageRowId, attachment, grenze);
				continue;
			}
			try {
				// Herunterladen und Hochladen zusammen wiederholen: ein Aussetzer
				// mittendrin laesst sonst einen halb gelesenen Strom zurueck. Die
				// Datenbankzeile kommt erst danach, damit ein Fehler dort keinen
				// zweiten Storage-Post ausloest.
				final Message stored = mitWiederholung(
						"Anhang '" + attachment.getFileName() + "' aus Ticket " + ticketId,
						WIEDERHOLUNG_PAUSEN_MS, () -> {
							try (InputStream in = attachment.getProxy().download().join()) {
								return storage
										.sendMessage("Ticket " + ticketId + " · " + attachment.getFileName())
										.addFiles(FileUpload.fromData(in, attachment.getFileName()))
										.complete();
							}
						});

				final var storedAttachment = stored.getAttachments().isEmpty()
						? null
						: stored.getAttachments().get(0);
				if (storedAttachment == null) {
					System.err.println("Anhang " + attachment.getFileName() + " kam im Storage nicht an.");
					spiegelFehlgeschlagen(ticketId, 1);
					vermerkeLuecke(ticketId, messageRowId, attachment, "Spiegeln gescheitert: kam im Storage nicht an");
					continue;
				}

				Database.update(
						"INSERT INTO ticket_attachments (ticket_id, ticket_message_id, filename, content_type, "
								+ "size_bytes, storage_channel_id, storage_message_id, storage_attach_id) "
								+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
						ticketId, messageRowId, attachment.getFileName(), attachment.getContentType(),
						(long) attachment.getSize(), storage.getId(), stored.getId(), storedAttachment.getId());
				// Ein frueherer Fehlschlag ist damit erledigt.
				Database.update("DELETE FROM ticket_anhang_luecken WHERE ticket_id = ? AND attachment_id = ?",
						ticketId, attachment.getId());
			} catch (final Exception e) {
				// Ein verlorener Anhang darf den Ticketbetrieb nicht stoeren -
				// laut loggen, weitermachen. Vor dem Loeschen versucht es
				// sichereVorDemLoeschen erneut, solange der Kanal noch steht.
				System.err.println("Anhang '" + attachment.getFileName() + "' aus Ticket " + ticketId
						+ " konnte nicht gesichert werden: " + e);
				spiegelFehlgeschlagen(ticketId, 1);
				// Vermerken: loescht jemand den Kanal von Hand, bevor es ein
				// zweiter Versuch schafft, nennt das Archiv die Datei wenigstens
				// (Zweitpruefung 10.12.2026) — vorher verschwand sie still.
				vermerkeLuecke(ticketId, messageRowId, attachment, "Spiegeln gescheitert: " + e);
			}
		}
	}

	/** Nur fuer Tests: eine kleinere Uploadgrenze des Storage-Servers (0 = die echte). */
	static volatile long grenzeFuerTests;

	private static void vermerkeZuGross(long ticketId, long messageRowId, Attachment a, long grenze) {
		final String grund = "zu groß für den Storage-Kanal (" + (a.getSize() / 1_048_576) + " MB, Grenze "
				+ (grenze / 1_048_576) + " MB)";
		System.err.println("Anhang '" + a.getFileName() + "' aus Ticket " + ticketId + ": " + grund
				+ " — nicht gespiegelt, im Archiv als nicht gesichert vermerkt.");
		vermerkeLuecke(ticketId, messageRowId, a, grund);
	}

	/** "zu groß …" gilt als endgueltig, alles andere versucht der naechste Abgleich erneut. */
	private static void vermerkeLuecke(long ticketId, long messageRowId, Attachment a, String grund) {
		try {
			Database.update(
					"INSERT INTO ticket_anhang_luecken (ticket_id, ticket_message_id, attachment_id, filename, "
							+ "size_bytes, grund) VALUES (?, ?, ?, ?, ?, ?) "
							+ "ON CONFLICT (ticket_id, attachment_id) DO UPDATE SET grund = EXCLUDED.grund",
					ticketId, messageRowId, a.getId(), a.getFileName(), (long) a.getSize(),
					grund.length() > 300 ? grund.substring(0, 300) : grund);
		} catch (final RuntimeException e) {
			System.err.println("Vermerk zu Anhang '" + a.getFileName() + "' nicht geschrieben: " + e);
			spiegelFehlgeschlagen(ticketId, 1);
		}
	}

	// -----------------------------------------------------------------------
	// Endgueltig gescheiterte Spiegelungen je Ticket
	// -----------------------------------------------------------------------

	/**
	 * Wie viele Spiegelungen je Ticket seit dem letzten
	 * {@link #sichereVorDemLoeschen} endgueltig gescheitert sind (nach allen
	 * Wiederholungen). Zu grosse Dateien zaehlen nicht — die sind vermerkt.
	 */
	private static final java.util.Map<Long, java.util.concurrent.atomic.AtomicInteger> SPIEGEL_FEHLER =
			new java.util.concurrent.ConcurrentHashMap<>();

	private static void spiegelFehlgeschlagen(long ticketId, int anzahl) {
		SPIEGEL_FEHLER.computeIfAbsent(ticketId, k -> new java.util.concurrent.atomic.AtomicInteger())
				.addAndGet(anzahl);
	}

	/** Gescheiterte Spiegelungen seit dem letzten Abgleich vor dem Loeschen. */
	public static int spiegelFehler(long ticketId) {
		final var zahl = SPIEGEL_FEHLER.get(ticketId);
		return zahl == null ? 0 : zahl.get();
	}

	// -----------------------------------------------------------------------
	// Laufende Spiegelungen je Ticket
	// -----------------------------------------------------------------------

	/**
	 * Wie viele Anhang-Spiegelungen je Ticket noch in der Warteschlange stehen
	 * oder laufen.
	 *
	 * Anlass (Review 09.12.2026): das Spiegeln laeuft asynchron, mit
	 * Wiederholungen bis zu 35 s und hinter einer Warteschlange von nur zwei
	 * Faeden. Wer ein Bild ins Ticket stellt und das Team loescht den Kanal
	 * gleich danach, archivierte bisher, bevor der Anhang im Storage lag: der
	 * Archiv-Post kannte ihn nicht, und mit dem Kanal verschwand auch die
	 * Quelle, aus der er noch haette geholt werden koennen.
	 */
	private static final java.util.Map<Long, java.util.concurrent.atomic.AtomicInteger> OFFENE_SPIEGEL =
			new java.util.concurrent.ConcurrentHashMap<>();

	/** Oeffentlich nur fuer Tests; sonst ruft es allein {@link #erfasse}. */
	public static void spiegelBeginnt(long ticketId) {
		OFFENE_SPIEGEL.computeIfAbsent(ticketId, k -> new java.util.concurrent.atomic.AtomicInteger())
				.incrementAndGet();
	}

	public static void spiegelEndet(long ticketId) {
		OFFENE_SPIEGEL.computeIfPresent(ticketId, (k, zahl) -> zahl.decrementAndGet() <= 0 ? null : zahl);
	}

	/** Werden fuer dieses Ticket gerade noch Anhaenge gespiegelt? */
	public static boolean spiegeltNoch(long ticketId) {
		return OFFENE_SPIEGEL.containsKey(ticketId);
	}

	/**
	 * Wartet, bis alle Anhaenge dieses Tickets im Storage liegen (oder endgueltig
	 * gescheitert sind), hoechstens {@code maxMs}.
	 *
	 * @return {@code true}, wenn nichts mehr offen ist
	 */
	public static boolean warteAufSpiegel(long ticketId, long maxMs) {
		final long ende = System.currentTimeMillis() + maxMs;
		while (spiegeltNoch(ticketId)) {
			if (System.currentTimeMillis() >= ende) {
				return false;
			}
			try {
				Thread.sleep(100);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
				return !spiegeltNoch(ticketId);
			}
		}
		return true;
	}

	/**
	 * Pausen zwischen den Versuchen beim Spiegeln eines Anhangs. Anlass: drei
	 * Anhaenge (Tickets 319, 427, 460) gingen zwischen September und November
	 * an je einem einzelnen Netzaussetzer verloren (Timeout, Stream-Reset).
	 * Die signierte Adresse gilt noch rund einen Tag - ein zweiter Versuch
	 * Sekunden spaeter haette jeden davon gerettet.
	 */
	static final long[] WIEDERHOLUNG_PAUSEN_MS = { 5_000, 30_000 };

	/**
	 * Fuehrt {@code aufgabe} aus und wiederholt sie nach jeder Pause in
	 * {@code pausenMs}, solange sie scheitert. Insgesamt also hoechstens
	 * {@code pausenMs.length + 1} Versuche; der letzte Fehler wird geworfen.
	 * Ein {@code Error} wird nicht wiederholt (siehe CLAUDE.md: Error ist keine
	 * Exception) und geht unveraendert durch.
	 */
	static <T> T mitWiederholung(String was, long[] pausenMs, Callable<T> aufgabe) throws Exception {
		for (int versuch = 0;; versuch++) {
			try {
				return aufgabe.call();
			} catch (final Exception e) {
				if (versuch >= pausenMs.length) {
					throw e;
				}
				System.err.println(was + ": Versuch " + (versuch + 1) + " gescheitert (" + e
						+ "), neuer Versuch in " + (pausenMs[versuch] / 1000) + " s.");
				Thread.sleep(pausenMs[versuch]);
			}
		}
	}
}
