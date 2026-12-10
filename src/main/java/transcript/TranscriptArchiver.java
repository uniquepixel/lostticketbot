package transcript;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import db.Database;
import lostticketbot.Bot;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.utils.FileUpload;

/**
 * Archiviert ein geschlossenes Ticket und schreibt den Log-Eintrag.
 *
 * Der Archiv-Post im Storage-Kanal traegt die Metadaten im Nachrichtentext und
 * den Volltext als JSON-Anhang. Damit ist die Datenbank rekonstruierbar: geht
 * sie verloren, liest ein Durchlauf des Storage-Kanals alles zurueck. Discord
 * ist die Wahrheit, die Datenbank der schnelle Zugriffsweg.
 */
public final class TranscriptArchiver {

	private static final ObjectMapper JSON = new ObjectMapper();

	/** Titel des Embeds, das der Bot ins geschlossene Ticket stellt — siehe {@link #archivIstAktuell}. */
	public static final String SCHLIESSNACHRICHT_TITEL = "Ticket geschlossen";

	private TranscriptArchiver() {
	}

	/** Eine Zeile des Verlaufs, so wie sie in der Datenbank steht. */
	private record Row(String messageId, String authorId, String authorName, boolean bot,
			String content, String embedsJson, String sentAt, String editedAt, String deletedAt,
			String threadId, String threadName) {
	}

	/** Warum archiviert wird — das aendert den Log-Eintrag und die DM. */
	public enum Anlass {
		GESCHLOSSEN,
		/** Ueber den Loeschknopf: der Bot loescht den Kanal gleich selbst. */
		GELOESCHT,
		/** Der Kanal war schon weg, als es dem Bot auffiel — von Hand entfernt. */
		KANAL_ENTFERNT
	}

	/** Liegt fuer dieses Ticket schon ein Archiv-Post im Storage-Kanal? */
	public static boolean istArchiviert(long ticketId) {
		return Database.count("SELECT COUNT(*) FROM transcript_archives WHERE ticket_id = ?",
				ticketId) > 0;
	}

	/**
	 * Ist das vorhandene Archiv noch vollstaendig?
	 *
	 * Nach dem Schliessen verliert der Eroeffner das Schreibrecht, das Team
	 * aber nicht — und der Mitschnitt laeuft weiter. Ein Archiv vom
	 * Schliesszeitpunkt kennt diese spaeteren Nachrichten nicht. Solange der
	 * Kanal steht, faellt das nicht auf; wird er geloescht, waeren sie nur noch
	 * in der Datenbank, und die ist ausdruecklich der wegwerfbare Teil.
	 *
	 * Nicht mit zaehlt eine Bot-Nachricht ohne Text und ohne Anhang: das ist das
	 * Embed mit den Knoepfen, das der Bot eine Sekunde NACH dem Archivieren ins
	 * geschlossene Ticket stellt. Im Archiv stuende davon nur eine leere Zeile.
	 * Bis 17.11.2026 zaehlte es mit, und so schrieb jedes Loeschen eines
	 * geschlossenen Tickets das Archiv ein zweites Mal (151 von 175 Faellen) —
	 * der erste Post blieb als Doppel im Storage-Kanal liegen.
	 *
	 * Seit 20.11.2026 stehen Embeds im Verlauf. Die Ausnahme gilt seitdem nur
	 * noch fuer genau diese Schliessnachricht (und fuer Zeilen ohne Embed):
	 * schickt ein anderer Bot nach dem Schliessen eine Auskunft als Embed,
	 * gehoert die ins Archiv.
	 */
	static boolean archivIstAktuell(long ticketId) {
		// Seit 10.12.2026 zaehlt auch, was NACH dem Archiv in die Datenbank kam,
		// egal wann es geschrieben wurde: nachgetragene Nachrichten (alter
		// Zeitstempel), nachgespiegelte Anhaenge, vermerkte zu grosse Dateien.
		// Sonst schrieb das Loeschen nach dem Abgleich nicht neu, und genau das
		// Nachgeholte fehlte im Archiv.
		return Database.count(
				"SELECT COUNT(*) FROM transcript_archives a "
						+ "WHERE a.ticket_id = ? "
						+ "AND NOT EXISTS (SELECT 1 FROM ticket_attachments t "
						+ "  WHERE t.ticket_id = a.ticket_id AND t.stored_at > a.archived_at) "
						+ "AND NOT EXISTS (SELECT 1 FROM ticket_anhang_luecken l "
						+ "  WHERE l.ticket_id = a.ticket_id AND l.erfasst_at > a.archived_at) "
						+ "AND NOT EXISTS ("
						+ "  SELECT 1 FROM ticket_messages m "
						+ "  WHERE m.ticket_id = a.ticket_id "
						+ "  AND (m.sent_at > a.archived_at OR m.erfasst_at > a.archived_at "
						// Bearbeitet oder geloescht nach dem Archiv — nur bei Menschen:
						// der Bot nimmt nach dem Schliessen die Knoepfe aus seinen
						// Nachrichten, das zaehlt Discord auch als Bearbeitung (94 von
						// 103 Faellen im Bestand) und darf kein Doppel-Archiv ausloesen.
						+ "       OR (NOT m.author_bot AND (m.edited_at > a.archived_at OR m.deleted_at > a.archived_at))) "
						+ "  AND NOT (m.author_bot AND COALESCE(m.content, '') = '' "
						+ "    AND (m.embeds_json IS NULL OR m.embeds_json->0->>'title' = ?) "
						+ "    AND NOT EXISTS (SELECT 1 FROM ticket_attachments t "
						+ "                    WHERE t.ticket_message_id = m.id)))",
				ticketId, SCHLIESSNACHRICHT_TITEL) > 0;
	}

	/**
	 * Sichert den Verlauf, bevor der Kanal faellt.
	 *
	 * Das Archiv wird nur dann neu geschrieben, wenn es fehlt oder Luecken hat
	 * — der Log-Eintrag dagegen immer: er ist der Nachweis, WER geloescht hat,
	 * und traegt die lesbare Datei ein letztes Mal, denn danach gibt es den
	 * Kanal nicht mehr, in dem man haette nachsehen koennen.
	 */
	public static boolean archiviereVorDemLoeschen(Guild guild, Ticket ticket, Panel panel,
			String byUserId) {
		return archive(guild, ticket, panel, byUserId, Anlass.GELOESCHT);
	}

	/**
	 * Sichert den Verlauf, nachdem der Kanal schon gefallen ist.
	 *
	 * Der Fall aus dem Betrieb: jemand loescht den Ticketkanal von Hand in
	 * Discord. Zu retten ist dann nur noch, was in der Datenbank steht — genau
	 * deshalb wird laufend mitgeschrieben und nicht erst beim Schliessen aus der
	 * Kanalhistorie geholt.
	 */
	public static boolean archiviereNachKanalLoeschung(Guild guild, Ticket ticket, Panel panel,
			String byUserId) {
		return archive(guild, ticket, panel, byUserId, Anlass.KANAL_ENTFERNT);
	}

	public static void archive(Guild guild, Ticket ticket, Panel panel, String closedBy) {
		archive(guild, ticket, panel, closedBy, Anlass.GESCHLOSSEN);
	}

	/**
	 * Wie lange vor dem Archivieren auf laufende Anhang-Spiegelungen gewartet
	 * wird: zwei Wiederholungen (5 s + 30 s) plus Herunter- und Hochladen
	 * groesserer Dateien.
	 */
	public static final long SPIEGEL_WARTEN_MS = 90_000L;

	/** Wie {@link #SPIEGEL_WARTEN_MS}; Tests verkuerzen es. */
	static volatile long spiegelWartenMs = SPIEGEL_WARTEN_MS;

	/**
	 * @return {@code true}, wenn der Verlauf danach im Storage-Kanal liegt
	 *         (neu geschrieben, schon aktuell vorhanden, oder es war nichts
	 *         aufzuzeichnen). Bei {@code false} darf kein Kanal fallen.
	 */
	private static boolean archive(Guild guild, Ticket ticket, Panel panel, String closedBy,
			Anlass anlass) {
		// Erst die Anhaenge fertig spiegeln lassen, sonst fehlen sie im
		// Archiv-Post — und beim Loeschen verschwindet mit dem Kanal auch die
		// Quelle, aus der sie noch zu holen waeren (Review 09.12.2026).
		// Der Mitschnitt laeuft seit dem Lauf tbrobust in einem eigenen Faden:
		// was kurz vor dem Klick geschrieben wurde, soll noch ins Archiv.
		TranscriptRecorder.mitschnittAbwarten(5_000);
		final boolean spiegelFertig = TranscriptRecorder.warteAufSpiegel(ticket.id(), spiegelWartenMs);
		// Auch wenn der Kanal schon weg ist (KANAL_ENTFERNT): eine Spiegelung,
		// die erst nach dem Archiv fertig wird, stuende in keinem Archiv-Post.
		// Das Ticket bleibt dann stehen, und der Waechter versucht es beim
		// naechsten Durchgang (Lauf archiv, 10.12.2026).
		if (!spiegelFertig && anlass != Anlass.GESCHLOSSEN) {
			System.err.println("Ticket " + ticket.channelName() + ": Anhänge werden noch gespiegelt — "
					+ (anlass == Anlass.GELOESCHT ? "der Kanal bleibt vorerst stehen."
							: "das Archiv wird später geschrieben."));
			return false;
		}
		if (anlass == Anlass.GELOESCHT && TranscriptRecorder.spiegelFehler(ticket.id()) > 0) {
			System.err.println("Ticket " + ticket.channelName() + ": eine Anhang-Spiegelung ist gescheitert — "
					+ "der Kanal bleibt stehen.");
			return false;
		}

		// E: Stand VOR dem Lesen festhalten. Was waehrend des Uploads
		// ankommt, steht nicht im Archiv und muss deshalb als juenger gelten
		// (Zweitpruefung 10.12.2026: bisher galt der Zeitpunkt nach dem Upload).
		final java.sql.Timestamp stand = Database.queryOne("SELECT LOCALTIMESTAMP",
				rs -> rs.getTimestamp(1)).orElse(null);
		final List<Row> rows = loadRows(ticket.id());
		final Map<String, Integer> perAuthor = countPerAuthor(rows);

		// Ein von Hand geloeschter Kanal, in dem nie ein Mensch etwas geschrieben
		// hat, ist nichts, was man retten muesste: die uebernommenen Alt-Tickets
		// haben bei uns nie Verlauf aufgezeichnet, ihr Inhalt liegt in den
		// Ticket-Tool-Transcripts. Ein leerer Archiv-Post waere nur Rauschen im
		// Storage-Kanal — der Log-Eintrag darunter kommt trotzdem.
		final boolean nichtsAufgezeichnet = anlass == Anlass.KANAL_ENTFERNT
				&& rows.stream().allMatch(Row::bot);

		// Beim Loeschen nur neu schreiben, wenn das vorhandene Archiv fehlt oder
		// Luecken hat. Sonst bliebe der alte Post als Leiche im Storage-Kanal
		// zurueck, waehrend der Zeiger schon auf den neuen zeigt.
		final boolean neuSchreiben = !nichtsAufgezeichnet
				&& (anlass == Anlass.GESCHLOSSEN || !archivIstAktuell(ticket.id()));

		String archiveMessageId = null;
		boolean gesichert = !neuSchreiben;
		final TextChannel storage = storageKanal();
		if (storage != null && neuSchreiben) {
			archiveMessageId = writeArchive(storage, ticket, panel, closedBy, rows, stand);
			gesichert = archiveMessageId != null;
		} else if (storage == null && neuSchreiben) {
			System.err.println("Kein Storage-Kanal — Ticket " + ticket.channelName()
					+ " wird nicht archiviert. Der Verlauf steht weiterhin in der Datenbank.");
		} else {
			archiveMessageId = Database.queryOne(
					"SELECT storage_message_id FROM transcript_archives WHERE ticket_id = ?",
					rs -> rs.getString(1), ticket.id()).orElse(null);
		}

		// Die Fussnote wird hier gebildet, nicht im Log-Eintrag: nur an dieser
		// Stelle ist bekannt, WARUM kein Archiv entstand. "nicht archiviert —
		// kein Storage-Kanal" unter ein Ticket zu schreiben, bei dem schlicht
		// nichts aufzuzeichnen war, waere eine falsche Fehlermeldung.
		// Kanal loeschen nur, wenn der Verlauf wirklich im Storage liegt
		// (Review 09.12.2026). Bis dahin wurde ein Fehlschlag von writeArchive
		// (oder ein fehlender Storage-Kanal) nur ins Log geschrieben, und der
		// Kanal fiel trotzdem — der Verlauf stand dann allein in der Datenbank,
		// dem ausdruecklich wegwerfbaren Teil. Kein Log-Eintrag "geloescht" in
		// dem Fall: es ist (noch) nichts geloescht, und beim Waechter versucht
		// es der naechste Start erneut.
		if (!gesichert && anlass != Anlass.GESCHLOSSEN) {
			System.err.println("Ticket " + ticket.channelName() + " (id " + ticket.id()
					+ "): Verlauf konnte nicht im Storage-Kanal gesichert werden"
					+ (storage == null ? " (kein Storage-Kanal erreichbar)" : "")
					+ (anlass == Anlass.GELOESCHT ? " — der Kanal bleibt stehen."
							: " — das Ticket bleibt stehen, der nächste Start versucht es erneut."));
			return false;
		}

		final String fussnote;
		if (archiveMessageId != null) {
			fussnote = "Archiv: " + archiveMessageId;
		} else if (nichtsAufgezeichnet) {
			fussnote = "kein Archiv — es war nichts aufgezeichnet";
		} else {
			fussnote = "nicht archiviert — kein Storage-Kanal";
		}

		postLog(guild, ticket, panel, closedBy, rows.size(), perAuthor, fussnote, anlass);

		// Beim Loeschen keine DM: geschlossen wurde vorher schon einmal
		// gemeldet, und "dein Ticket wurde geschlossen" zum zweiten Mal
		// verwirrt mehr, als es erklaert.
		if (anlass == Anlass.GESCHLOSSEN && panel != null && panel.dmOnClose()) {
			// retrieveUserById statt Member: wer den Server verlassen hat, ist
			// kein Mitglied mehr - und gerade dann wird oft geschlossen.
			guild.getJDA().retrieveUserById(ticket.ownerId()).queue(
					user -> util.Dm.send(user, util.MessageUtil.embed("Ticket geschlossen",
							"Dein Ticket **" + ticket.channelName() + "** auf **" + guild.getName()
									+ "** wurde geschlossen.",
							0x1ec45c)),
					err -> System.out.println("Schliess-DM: Nutzer " + ticket.ownerId()
							+ " nicht gefunden."));
		}
		return gesichert;
	}

	/** Nur fuer Tests: ein Storage-Kanal ohne laufenden Bot ({@code null} schaltet zurueck). */
	private static volatile TextChannel storageFuerTests;

	public static void setzeStorageFuerTests(TextChannel kanal) {
		storageFuerTests = kanal;
	}

	/** Der Storage-Kanal fuer Archive und gespiegelte Anhaenge (in Tests der Wegwerf-Kanal). */
	public static TextChannel storageKanal() {
		final TextChannel test = storageFuerTests;
		if (test != null) {
			return test;
		}
		final String id = Bot.storageChannelId();
		if (id == null || id.isBlank() || Bot.jda() == null) {
			return null;
		}
		return Bot.jda().getTextChannelById(id);
	}

	private static List<Row> loadRows(long ticketId) {
		return Database.query(
				"SELECT message_id, author_id, author_name, author_bot, content, embeds_json, sent_at, edited_at, deleted_at, "
						+ "thread_id, thread_name "
						+ "FROM ticket_messages WHERE ticket_id = ? ORDER BY sent_at, id",
				rs -> new Row(
						rs.getString("message_id"),
						rs.getString("author_id"),
						rs.getString("author_name"),
						rs.getBoolean("author_bot"),
						rs.getString("content"),
						rs.getString("embeds_json"),
						String.valueOf(rs.getTimestamp("sent_at")),
						rs.getTimestamp("edited_at") == null ? null : String.valueOf(rs.getTimestamp("edited_at")),
						rs.getTimestamp("deleted_at") == null ? null : String.valueOf(rs.getTimestamp("deleted_at")),
						rs.getString("thread_id"),
						rs.getString("thread_name")),
				ticketId);
	}

	/** Nachrichten je Teilnehmer — Ticket Tool zeigt das im Log als "Users in transcript". */
	private static Map<String, Integer> countPerAuthor(List<Row> rows) {
		final Map<String, Integer> counts = new LinkedHashMap<>();
		for (final Row r : rows) {
			counts.merge(r.authorId(), 1, Integer::sum);
		}
		return counts;
	}

	private static String writeArchive(TextChannel storage, Ticket ticket, Panel panel,
			String closedBy, List<Row> rows, java.sql.Timestamp stand) {
		try {
			final ObjectNode root = JSON.createObjectNode();
			root.put("ticket_id", ticket.id());
			root.put("guild_id", ticket.guildId());
			root.put("panel", panel == null ? null : panel.name());
			root.put("number", ticket.number());
			root.put("channel_id", ticket.channelId());
			root.put("channel_name", ticket.channelName());
			root.put("owner_id", ticket.ownerId());
			root.put("closed_by", closedBy);
			root.put("opened_at", String.valueOf(ticket.openedAt()));

			final ArrayNode messages = root.putArray("messages");
			for (final Row r : rows) {
				final ObjectNode m = messages.addObject();
				m.put("message_id", r.messageId());
				m.put("author_id", r.authorId());
				m.put("author_name", r.authorName());
				m.put("bot", r.bot());
				m.put("content", r.content());
				final var embeds = Einbettungen.alsKnoten(r.embedsJson());
				if (embeds != null) {
					m.set("embeds", embeds);
				}
				m.put("sent_at", r.sentAt());
				if (r.editedAt() != null) {
					m.put("edited_at", r.editedAt());
				}
				if (r.deletedAt() != null) {
					m.put("deleted_at", r.deletedAt());
				}
				if (r.threadId() != null) {
					m.put("thread_id", r.threadId());
					m.put("thread_name", r.threadName());
				}
			}

			// Anhaenge sind schon beim Mitschreiben gespiegelt worden; hier
			// kommen nur die Zeiger dazu, damit das Archiv fuer sich steht.
			final ArrayNode attachments = root.putArray("attachments");
			Database.query(
					"SELECT filename, content_type, size_bytes, storage_channel_id, storage_message_id, "
							+ "storage_attach_id FROM ticket_attachments WHERE ticket_id = ? ORDER BY id",
					rs -> {
						final ObjectNode a = attachments.addObject();
						a.put("filename", rs.getString("filename"));
						a.put("content_type", rs.getString("content_type"));
						a.put("size_bytes", rs.getLong("size_bytes"));
						a.put("storage_channel_id", rs.getString("storage_channel_id"));
						a.put("storage_message_id", rs.getString("storage_message_id"));
						a.put("storage_attach_id", rs.getString("storage_attach_id"));
						return null;
					}, ticket.id());

			// Was sich nie spiegeln liess (groesser als der Storage annimmt):
			// das Archiv sagt wenigstens, dass es die Datei gab.
			final List<String[]> luecken = Database.query(
					"SELECT l.filename, l.size_bytes, l.grund, m.message_id FROM ticket_anhang_luecken l "
							+ "LEFT JOIN ticket_messages m ON m.id = l.ticket_message_id "
							+ "WHERE l.ticket_id = ? ORDER BY l.id",
					rs -> new String[] { rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4) },
					ticket.id());
			if (!luecken.isEmpty()) {
				final ArrayNode nicht = root.putArray("nicht_gesichert");
				for (final String[] l : luecken) {
					final ObjectNode a = nicht.addObject();
					a.put("filename", l[0]);
					a.put("size_bytes", l[1] == null ? null : Long.valueOf(l[1]));
					a.put("grund", l[2]);
					a.put("message_id", l[3]);
				}
			}

			final byte[] payload = JSON.writerWithDefaultPrettyPrinter()
					.writeValueAsBytes(root);

			// Die Metadaten stehen bewusst auch im Klartext, damit der Kanal
			// ohne Datenbank durchsuchbar bleibt.
			final String header = "**" + ticket.channelName() + "** · Panel `"
					+ (panel == null ? "—" : panel.name())
					+ "` · Owner <@" + ticket.ownerId() + "> · "
					+ rows.size() + " Nachrichten · Ticket-ID " + ticket.id();

			final Message posted = storage.sendMessage(header)
					.addFiles(FileUpload.fromData(payload,
							"transcript-" + ticket.channelName() + ".json"))
					.complete();

			Database.update(
					"INSERT INTO transcript_archives (ticket_id, storage_channel_id, storage_message_id, archived_at) "
							+ "VALUES (?, ?, ?, COALESCE(?, LOCALTIMESTAMP)) ON CONFLICT (ticket_id) DO UPDATE "
							+ "SET storage_channel_id = EXCLUDED.storage_channel_id, "
							+ "storage_message_id = EXCLUDED.storage_message_id, "
							// Sonst bliebe der Zeitpunkt des ERSTEN Archivs stehen, und
							// nach Wiedereroeffnen und erneutem Schliessen galte das
							// neue Archiv faelschlich als lueckenhaft.
							+ "archived_at = EXCLUDED.archived_at",
					ticket.id(), storage.getId(), posted.getId(), stand);

			return posted.getId();
		} catch (final Exception e) {
			System.err.println("Archivierung von Ticket " + ticket.channelName() + " fehlgeschlagen: " + e);
			return null;
		}
	}

	/** Der Log-Eintrag im Kanal des Panels — bewusst nah an dem, was Ticket Tool schreibt. */
	private static void postLog(Guild guild, Ticket ticket, Panel panel, String closedBy,
			int messageCount, Map<String, Integer> perAuthor, String fussnote,
			Anlass anlass) {
		// Ohne Panel gibt es keinen Log-Kanal, an den man den Eintrag haengen
		// koennte. Der Verlauf ist trotzdem gesichert — das Archiv haengt am
		// Storage-Kanal, nicht am Panel.
		if (panel == null || panel.logChannelId() == null || panel.logChannelId().isBlank()) {
			return;
		}
		final TextChannel log = guild.getTextChannelById(panel.logChannelId());
		if (log == null) {
			System.err.println("Log-Kanal " + panel.logChannelId() + " für Panel " + panel.name()
					+ " gibt es nicht mehr.");
			return;
		}

		final StringBuilder participants = new StringBuilder();
		perAuthor.entrySet().stream()
				.sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
				.limit(10)
				.forEach(e -> participants.append(e.getValue()).append(" · <@").append(e.getKey()).append(">\n"));

		final boolean geloescht = anlass != Anlass.GESCHLOSSEN;
		final EmbedBuilder embed = new EmbedBuilder()
				.setColor(new java.awt.Color(geloescht ? 0xC0392B : 0x1ec45c))
				.addField("Ticket", ticket.channelName(), true)
				.addField("Panel", panel.name(), true)
				.addField("Eröffner", "<@" + ticket.ownerId() + ">", true)
				.addField(geloescht ? "Gelöscht von" : "Geschlossen von",
						closedBy == null ? "automatisch" : "<@" + closedBy + ">", true)
				.addField("Nachrichten", String.valueOf(messageCount), true);
		if (anlass == Anlass.GELOESCHT) {
			// Der Kanal ist gleich weg. Wer spaeter sucht, soll hier sehen,
			// dass es ihn gab und wo der Verlauf liegt.
			embed.setTitle("Ticket gelöscht");
			embed.setDescription("Der Kanal wurde entfernt. Der Verlauf bleibt über "
					+ "`/transcript holen id:" + ticket.id() + "` abrufbar.");
		} else if (anlass == Anlass.KANAL_ENTFERNT) {
			// Bewusst als eigener Fall erkennbar: hier hat jemand den Kanal in
			// Discord geloescht statt den Loeschknopf zu benutzen. Der Verlauf
			// ist gerettet, aber nur das, was bis dahin mitgeschrieben wurde.
			embed.setTitle("Ticketkanal von Hand gelöscht");
			embed.setDescription(messageCount == 0
					? "Der Kanal wurde direkt in Discord entfernt, nicht über den Löschknopf. "
							+ "Aufgezeichnet war nichts — für dieses Ticket gibt es keinen Verlauf."
					: "Der Kanal wurde direkt in Discord entfernt, nicht über den Löschknopf. "
							+ "Der Bot hat den Verlauf aus der Datenbank nachträglich gesichert — "
							+ "abrufbar über `/transcript holen id:" + ticket.id() + "`.");
		}

		if (participants.length() > 0) {
			embed.addField("Beteiligte", participants.toString(), false);
		}
		embed.setFooter(fussnote);

		// Die lesbare Datei haengt am Log-Eintrag, so wie es Ticket Tool
		// gemacht hat. Die Orga oeffnet den Log-Kanal und klickt die Datei an —
		// diese Gewohnheit soll die Umstellung nicht kosten. Bilder stecken
		// darin, damit die Datei auch in einem Jahr noch vollstaendig ist.
		final byte[] html = htmlErzeugen(ticket, panel);
		if (html == null) {
			log.sendMessageEmbeds(embed.build()).queue();
			return;
		}
		log.sendMessageEmbeds(embed.build())
				.addFiles(FileUpload.fromData(html, "transcript-" + ticket.channelName() + ".html"))
				.queue(ok -> {
				}, err -> {
					// Meist das Uploadlimit. Der Log-Eintrag selbst ist
					// wichtiger als die Datei, also lieber ohne als gar nicht.
					System.err.println("Transcript-Datei für " + ticket.channelName()
							+ " konnte nicht angehängt werden: " + err.getMessage());
					log.sendMessageEmbeds(embed.build()).queue();
				});
	}

	private static byte[] htmlErzeugen(Ticket ticket, Panel panel) {
		try {
			return HtmlRenderer.rendern(ticket, panel, true)
					.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		} catch (final RuntimeException e) {
			System.err.println("Transcript-HTML für " + ticket.channelName()
					+ " fehlgeschlagen: " + e);
			return null;
		}
	}
}
