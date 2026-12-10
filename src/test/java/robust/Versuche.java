package robust;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import db.Database;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

/**
 * Einmalige Messungen (Lauf tbrobust, 10.12.2026) — keine Regressionstests.
 * Laufen nur mit TICKETBOT_VERSUCH=<name>, sonst uebersprungen.
 */
class Versuche {

	private static boolean an(String name) {
		return name.equals(System.getenv("TICKETBOT_VERSUCH"))
				&& System.getenv("TICKETBOT_TOKEN") != null
				&& System.getenv("TICKETBOT_TEST_GUILD") != null;
	}

	private static void log(String s) {
		System.out.println("[versuch " + String.format("%tT", System.currentTimeMillis()) + "] " + s);
	}

	/** Blockiert ein Listener (DB weg), bleibt dann der Herzschlag des Gateways stehen? */
	@Test
	void gatewayBeiDbAusfall() throws Exception {
		assumeTrue(an("gateway"));
		final String basis = System.getenv("TICKETBOT_DB_URL");
		final String[] hp = WegwerfSchema.hostUndPort(basis);
		try (WegwerfSchema schema = new WegwerfSchema(basis, System.getenv("TICKETBOT_DB_USER"),
				System.getenv("TICKETBOT_DB_PASSWORD"));
				StoerProxy proxy = new StoerProxy(hp[0], Integer.parseInt(hp[1]))) {
			Database.init(schema.urlUeber(proxy.port()), System.getenv("TICKETBOT_DB_USER"),
					System.getenv("TICKETBOT_DB_PASSWORD"));
			Database.applySchema();

			final List<Long> gesehen = new java.util.concurrent.CopyOnWriteArrayList<>();
			final JDA jda = JDABuilder.createDefault(System.getenv("TICKETBOT_TOKEN"))
					.addEventListeners(new transcript.TranscriptRecorder(), new ListenerAdapter() {
						@Override
						public void onMessageReceived(MessageReceivedEvent e) {
							if (e.getChannel().getName().equals("robust-gateway")) {
								gesehen.add(System.currentTimeMillis());
							}
						}
					})
					.build().awaitReady();
			final Guild guild = jda.getGuildById(System.getenv("TICKETBOT_TEST_GUILD"));
			final Category kat = guild.createCategory("robust-versuch").complete();
			final TextChannel kanal = guild.createTextChannel("robust-gateway").setParent(kat).complete();
			try {
				Thread.sleep(3000);
				log("Ping vorher " + jda.getGatewayPing() + " ms, Status " + jda.getStatus());
				proxy.trennen();
				log("DB getrennt; schicke 12 Nachrichten");
				final long start = System.currentTimeMillis();
				for (int i = 0; i < 12; i++) {
					kanal.sendMessage("versuch " + i).complete();
				}
				log("gesendet nach " + (System.currentTimeMillis() - start) + " ms");
				JDA.Status vorher = jda.getStatus();
				final long ende = start + 180_000;
				while (System.currentTimeMillis() < ende && gesehen.size() < 12) {
					if (jda.getStatus() != vorher) {
						log("Status " + vorher + " -> " + jda.getStatus());
						vorher = jda.getStatus();
					}
					Thread.sleep(250);
				}
				log("gesehen " + gesehen.size() + " von 12; letzte nach "
						+ (gesehen.isEmpty() ? -1 : gesehen.get(gesehen.size() - 1) - start) + " ms; Status "
						+ jda.getStatus());
				proxy.wiederherstellen();
				Thread.sleep(15_000);
				log("nach Wiederherstellung: gesehen " + gesehen.size() + ", Status " + jda.getStatus());
			} finally {
				proxy.wiederherstellen();
				kanal.delete().complete();
				kat.delete().complete();
				jda.shutdownNow();
				jda.awaitShutdown(10, TimeUnit.SECONDS);
				Database.shutdown();
			}
		}
	}

	/** Wie lange blockiert das dritte Umbenennen desselben Kanals binnen zehn Minuten? */
	@Test
	void umbenennenRatenlimit() throws Exception {
		assumeTrue(an("umbenennen"));
		final JDA jda = JDABuilder.createLight(System.getenv("TICKETBOT_TOKEN")).build().awaitReady();
		final Guild guild = jda.getGuildById(System.getenv("TICKETBOT_TEST_GUILD"));
		final Category kat = guild.createCategory("robust-versuch").complete();
		final TextChannel kanal = guild.createTextChannel("robust-name-0").setParent(kat).complete();
		try {
			final Category ziel = guild.createCategory("robust-versuch-2").complete();
			try {
				for (int i = 1; i <= 2; i++) {
					final long t0 = System.currentTimeMillis();
					kanal.getManager().setName("robust-name-" + i).complete();
					log("Umbenennen " + i + ": " + (System.currentTimeMillis() - t0) + " ms");
				}
				long t0 = System.currentTimeMillis();
				if ("frist".equals(System.getenv("TICKETBOT_VERSUCH_ART"))) {
					final var f = kanal.getManager().setName("robust-name-3").setParent(ziel).submit();
					log("submit nach " + (System.currentTimeMillis() - t0) + " ms");
					try {
						f.get(5, TimeUnit.SECONDS);
						log("get durch");
					} catch (final java.util.concurrent.TimeoutException e) {
						log("get: Frist nach " + (System.currentTimeMillis() - t0) + " ms");
						final boolean c = f.cancel(true);
						log("cancel=" + c + " nach " + (System.currentTimeMillis() - t0) + " ms");
					}
					t0 = System.currentTimeMillis();
					kanal.upsertPermissionOverride(guild.getSelfMember())
							.grant(net.dv8tion.jda.api.Permission.VIEW_CHANNEL).complete();
					log("Rechte nach Abbruch: " + (System.currentTimeMillis() - t0) + " ms");
					return;
				}
				try {
					kanal.getManager().setName("robust-name-3").timeout(5, TimeUnit.SECONDS).complete();
					log("Umbenennen 3 mit 5-s-Frist: durch nach " + (System.currentTimeMillis() - t0) + " ms");
				} catch (final RuntimeException e) {
					log("Umbenennen 3 mit 5-s-Frist: " + e.getClass().getName() + " / Ursache " + e.getCause()
							+ " nach " + (System.currentTimeMillis() - t0) + " ms");
				}
				t0 = System.currentTimeMillis();
				try {
					kanal.getManager().setParent(ziel).timeout(5, TimeUnit.SECONDS).complete();
					log("Verschieben ohne Namen im Limit: durch nach " + (System.currentTimeMillis() - t0) + " ms");
				} catch (final RuntimeException e) {
					log("Verschieben ohne Namen im Limit: " + e + " nach " + (System.currentTimeMillis() - t0) + " ms");
				}
				t0 = System.currentTimeMillis();
				kanal.upsertPermissionOverride(guild.getSelfMember())
						.grant(net.dv8tion.jda.api.Permission.VIEW_CHANNEL).timeout(5, TimeUnit.SECONDS).complete();
				log("Rechte im Limit: durch nach " + (System.currentTimeMillis() - t0) + " ms");
			} finally {
				kanal.delete().complete();
				ziel.delete().complete();
			}
		} finally {
			kat.delete().complete();
			jda.shutdownNow();
		}
	}

	/** Speicher und Dauer beim Archivieren eines sehr langen Verlaufs (JSON + HTML), Xmx wie im Dienst. */
	@Test
	void langerVerlauf() throws Exception {
		assumeTrue(an("speicher"));
		final String basis = System.getenv("TICKETBOT_DB_URL");
		final String user = System.getenv("TICKETBOT_DB_USER");
		final String pw = System.getenv("TICKETBOT_DB_PASSWORD");
		try (WegwerfSchema schema = new WegwerfSchema(basis, user, pw)) {
			final String[] hp = WegwerfSchema.hostUndPort(basis);
			Database.init(schema.urlUeber(Integer.parseInt(hp[1])), user, pw);
			Database.applySchema();
			final JDA jda = JDABuilder.createLight(System.getenv("TICKETBOT_TOKEN")).build().awaitReady();
			final Guild guild = jda.getGuildById(System.getenv("TICKETBOT_TEST_GUILD"));
			log("Xmx " + (Runtime.getRuntime().maxMemory() >> 20) + " MB, Upload-Grenze Testserver "
					+ (guild.getMaxFileSize() >> 20) + " MB");
			final Category kat = guild.createCategory("robust-versuch").complete();
			final TextChannel storage = guild.createTextChannel("robust-speicher").setParent(kat).complete();
			transcript.TranscriptArchiver.setzeStorageFuerTests(storage);
			try {
				final long panelId = db.PanelDao.create(guild.getId(), "speicher");
				final int n = Integer.parseInt(System.getenv().getOrDefault("TICKETBOT_VERSUCH_N", "10000"));
				final int laenge = Integer.parseInt(System.getenv().getOrDefault("TICKETBOT_VERSUCH_LAENGE", "500"));
				final long tid = db.TicketDao.create(guild.getId(), panelId, 1, "1", "speicher-0001", guild.getSelfMember().getId());
				Database.update("INSERT INTO ticket_messages (ticket_id, message_id, author_id, author_name, author_bot, content, sent_at) "
						+ "SELECT ?, g::text, (g % 7)::text, 'Person ' || (g % 7), false, repeat('Ä text ', ? / 7), "
						+ "now() - (? - g) * interval '1 second' FROM generate_series(1, ?) g", tid, laenge, n, n);
				final var ticket = db.TicketDao.byId(tid).orElseThrow();
				final var panel = db.PanelDao.byId(panelId).orElseThrow();
				for (final var pool : java.lang.management.ManagementFactory.getMemoryPoolMXBeans()) {
					pool.resetPeakUsage();
				}
				System.gc();
				final long vorher = belegt();
				long t0 = System.currentTimeMillis();
				final String html = transcript.HtmlRenderer.rendern(ticket, panel, true);
				log(n + " Nachrichten à " + laenge + " Zeichen: HTML " + (html.length() >> 10) + " KB in "
						+ (System.currentTimeMillis() - t0) + " ms");
				t0 = System.currentTimeMillis();
				transcript.TranscriptArchiver.archive(guild, ticket, panel, null);
				log("Archiv (JSON + Upload) in " + (System.currentTimeMillis() - t0) + " ms, archiviert="
						+ transcript.TranscriptArchiver.istArchiviert(tid));
				long spitze = 0;
				for (final var pool : java.lang.management.ManagementFactory.getMemoryPoolMXBeans()) {
					if (pool.getType() == java.lang.management.MemoryType.HEAP) {
						spitze += pool.getPeakUsage().getUsed();
					}
				}
				log("Heap vorher " + (vorher >> 20) + " MB, Spitze (Summe der Pools) " + (spitze >> 20) + " MB");
			} finally {
				transcript.TranscriptArchiver.setzeStorageFuerTests(null);
				storage.delete().complete();
				kat.delete().complete();
				jda.shutdownNow();
				Database.shutdown();
			}
		}
	}

	private static long belegt() {
		final Runtime r = Runtime.getRuntime();
		return r.totalMemory() - r.freeMemory();
	}
}
