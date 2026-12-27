package verify;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.requests.GatewayIntent;
import ticket.TestAufraeumen;
import verwaltung.Verwaltung;

/**
 * Verifizierung im Ticket gegen echtes Discord – nur auf dem Testserver
 * ({@code TICKETBOT_TEST_GUILD}), nie auf einem Produktivserver.
 *
 * Ein Bot kann seinen eigenen Knopf nicht drücken und kein Formular ausfüllen. Geprüft wird
 * deshalb, was dahinter hängt: die Anleitung landet mit Knopf im Kanal (ID nur mit Ticket-ID,
 * Vermerk in der DB), und ein Erfolg vergibt die Rolle wirklich und schreibt die sichtbare Zeile.
 * Der LOST Manager ist dabei nicht beteiligt (die Antwort wird vorgegeben).
 * Kanal, Rolle, Panel und Ticket werden danach weggeräumt (erst Zeile, dann Kanal).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VerifizierungEndToEndTest {

	JDA jda;
	Guild guild;
	TextChannel kanal;
	Role rolle;
	long panelId;
	boolean verfuegbar;

	@BeforeAll
	void aufbau() throws Exception {
		final String token = System.getenv("TICKETBOT_TOKEN");
		final String guildId = System.getenv("TICKETBOT_TEST_GUILD");
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = token != null && !token.isBlank() && guildId != null && !guildId.isBlank() && dbUrl != null
				&& !dbUrl.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_TOKEN/TEST_GUILD/DB_URL fehlen — übersprungen");
		assertFalse(List.of("733857906117574717", "1108449987827876022").contains(guildId),
				"TICKETBOT_TEST_GUILD zeigt auf einen Produktivserver");
		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"), System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();
		jda = JDABuilder.createDefault(token).enableIntents(GatewayIntent.GUILD_MEMBERS).build().awaitReady();
		guild = jda.getGuildById(guildId);
		assertNotNull(guild);
		kanal = guild.createTextChannel("e2e-verify").complete();
		rolle = guild.createRole().setName("e2e-verified").setPermissions(0L).complete();
		panelId = PanelDao.create(guild.getId(), "e2e-verify-" + System.currentTimeMillis());
		PanelDao.set(panelId, "verify_enabled", true);
	}

	@AfterAll
	void abbau() {
		if (!verfuegbar) {
			return;
		}
		try {
			TestAufraeumen.ticketKanal(kanal);
		} finally {
			if (rolle != null) {
				rolle.delete().complete();
			}
			Database.update("DELETE FROM tickets WHERE panel_id = ?", panelId);
			Database.update("DELETE FROM panels WHERE id = ?", panelId);
			Database.shutdown();
			jda.shutdownNow();
		}
	}

	@Test
	void anleitungUndErfolgAufDemTestserver() throws Exception {
		final Member bot = guild.getSelfMember();
		// Rolle über die gemeinsame Verwaltung setzen: echte Prüfung von Rechten und Rang
		Verwaltung.panelFeldSetzen(guild, PanelDao.byId(panelId).orElseThrow(),
				commands.PanelCommand.Field.VERIFIZIERT_ROLLE, rolle.getId());
		final long id = TicketDao.create(guild.getId(), panelId, 1, kanal.getId(), kanal.getName(), bot.getId());
		final Ticket ticket = TicketDao.byId(id).orElseThrow();

		Verifizierung.anleitungSenden(kanal, ticket);
		final Message anleitung = warteAufNachricht(m -> !m.getEmbeds().isEmpty()
				&& "Account verifizieren".equals(m.getEmbeds().get(0).getTitle()));
		assertNotNull(anleitung, "Anleitung kam nicht an");
		// Ausnahme von „pingt nie“: genau der Ersteller (hier der Bot selbst) wird wirklich erwähnt, sonst niemand
		assertEquals("<@" + bot.getId() + ">", anleitung.getContentRaw());
		assertEquals(List.of(bot.getId()), anleitung.getMentions().getUsers().stream().map(u -> u.getId()).toList(),
				"Discord meldet genau diese eine Erwähnung");
		assertTrue(anleitung.getMentions().getRoles().isEmpty());
		assertFalse(anleitung.getMentions().mentionsEveryone());
		final var knopf = ((ActionRow) anleitung.getComponents().get(0)).getButtons().get(0);
		assertEquals(Verifizierung.KNOPF_PREFIX + id, knopf.getId());
		assertEquals(1, Database.count("SELECT COUNT(*) FROM ticket_verify_hint WHERE ticket_id = ?", id));
		assertTrue(warteBis(() -> anleitung.getId().equals(Database.queryOne(
				"SELECT message_id FROM ticket_verify_hint WHERE ticket_id = ?", rs -> rs.getString(1), id).orElse(null))));

		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Verifizierung.Ausgang a = Verifizierung.auswerten(ticket, panel, bot.getId(), "#2PQ8",
				new LostManagerKlient.Antwort(LostManagerKlient.Ergebnis.VERKNUEPFT, "#2PQ8", "E2E Probe", 12));
		Verifizierung.anwenden(guild, kanal, bot.getId(), a);
		final Message zeile = warteAufNachricht(m -> !m.getEmbeds().isEmpty() && m.getEmbeds().get(0).getDescription() != null
				&& m.getEmbeds().get(0).getDescription().contains("verifiziert") && m.getEmbeds().get(0)
						.getDescription().contains("`#2PQ8`, Rathaus 12"));
		assertNotNull(zeile, "sichtbare Zeile fehlt");
		assertTrue(zeile.getMentions().getUsers().isEmpty(), "die Erfolgszeile pingt niemanden");
		assertTrue(warteBis(() -> guild.retrieveMemberById(bot.getId()).complete().getRoles().contains(rolle)),
				"Rolle nicht vergeben");
		// Kanalname bleibt und bekommt genau einmal „-verifiziert“ (auch beim zweiten Account)
		Verifizierung.nameErgaenzen(guild, id);
		assertTrue(warteBis(() -> "e2e-verify-verifiziert".equals(guild.getTextChannelById(kanal.getId()).getName())),
				"Kanalname nicht ergänzt");
		Verifizierung.nameErgaenzen(guild, id);
		assertEquals("e2e-verify-verifiziert", TicketDao.byId(id).orElseThrow().channelName());
		assertEquals("e2e-verify-verifiziert", guild.getTextChannelById(kanal.getId()).getName());
		// Die verwaltete Rolle des Bots selbst darf nie als Verifiziert-Rolle durchgehen
		final Role eigene = guild.getBotRole();
		if (eigene != null) {
			assertThrows(Verwaltung.Fehler.class, () -> Verwaltung.pruefeVerifiziertRolle(guild, eigene.getId()));
		}
	}

	Message warteAufNachricht(java.util.function.Predicate<Message> passt) throws InterruptedException {
		final long ende = System.currentTimeMillis() + 15_000;
		while (System.currentTimeMillis() < ende) {
			for (final Message m : kanal.getHistory().retrievePast(20).complete()) {
				if (passt.test(m)) {
					return m;
				}
			}
			TimeUnit.MILLISECONDS.sleep(500);
		}
		return null;
	}

	static boolean warteBis(java.util.function.BooleanSupplier b) throws InterruptedException {
		final long ende = System.currentTimeMillis() + 15_000;
		while (System.currentTimeMillis() < ende) {
			if (b.getAsBoolean()) {
				return true;
			}
			TimeUnit.MILLISECONDS.sleep(300);
		}
		return b.getAsBoolean();
	}
}
