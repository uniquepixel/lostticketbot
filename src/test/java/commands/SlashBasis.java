package commands;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;

import db.Database;
import db.PanelDao;
import db.TicketDao;
import model.Ticket;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import ticket.Attrappen;
import ticket.Attrappen.Protokoll;

/**
 * Gemeinsamer Unterbau der Slash-Befehl-Tests: echte Datenbank unter einer
 * erfundenen Server-ID (nach jedem Test restlos entfernt), Discord als
 * {@link Attrappen}. Es läuft nichts gegen ein echtes Discord.
 *
 * Alle IDs sind numerisch, weil JDA Optionen mit Entitäten über Long-IDs
 * auflöst.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class SlashBasis {

	private static final AtomicLong IDS = new AtomicLong(940_000_000_000_000_000L + System.nanoTime() % 1_000_000_000L);

	static final String SUPPORT = "910000000000000001";
	static final String EROEFFNER = "910000000000000010";
	static final String TEAMLER = "910000000000000020";
	static final String FREMD = "910000000000000030";
	static final String ADMIN = "910000000000000040";
	static final String VERWALTER = "910000000000000050";

	String guildId;
	long panelId;
	Protokoll p;
	TextChannel ticketKanal;
	TextChannel logKanal;
	String ticketKanalId;
	String logKanalId;
	Guild guild;
	final Map<String, Member> mitglieder = new HashMap<>();
	final Map<String, TextChannel> kanaele = new HashMap<>();
	final Map<String, Role> rollen = new HashMap<>();

	static String neueId() {
		return String.valueOf(IDS.incrementAndGet());
	}

	@BeforeAll
	void datenbank() {
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		assumeTrue(dbUrl != null && !dbUrl.isBlank(), "TICKETBOT_DB_URL fehlt — uebersprungen");
		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();
	}

	@AfterAll
	void ende() {
		if (guildId != null) {
			aufraeumen();
		}
		Database.shutdown();
	}

	@BeforeEach
	void neuerServer() {
		ticket.TicketServiceTestZugang.umbenennungenAlleVergessen();
		guildId = "test-slash-" + System.nanoTime();
		panelId = PanelDao.create(guildId, "slashpanel");
		PanelDao.addRole(panelId, SUPPORT, "support");
		p = new Protokoll();
		mitglieder.clear();
		kanaele.clear();
		rollen.clear();
		ticketKanalId = neueId();
		logKanalId = neueId();
		ticketKanal = Attrappen.kanalUnion(p, "ticketkanal", ticketKanalId, "ticket-0001");
		logKanal = Attrappen.kanalUnion(p, "logkanal", logKanalId, "log");
		kanaele.put(ticketKanalId, ticketKanal);
		kanaele.put(logKanalId, logKanal);
		PanelDao.set(panelId, "log_channel_id", logKanalId);
		mitglieder.put(EROEFFNER, Attrappen.mitglied(p, EROEFFNER, List.of(), Set.of()));
		mitglieder.put(TEAMLER, Attrappen.mitglied(p, TEAMLER, List.of(SUPPORT), Set.of()));
		mitglieder.put(FREMD, Attrappen.mitglied(p, FREMD, List.of("irgendeine-rolle"), Set.of()));
		mitglieder.put(ADMIN, Attrappen.mitglied(p, ADMIN, List.of(), Set.of(Permission.ADMINISTRATOR)));
		mitglieder.put(VERWALTER, Attrappen.mitglied(p, VERWALTER, List.of(), Set.of(Permission.MANAGE_SERVER)));
		guild = Attrappen.guildMit(p, guildId, kanaele, mitglieder, rollen);
	}

	@AfterEach
	void aufraeumen() {
		Database.update("DELETE FROM tickets WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM menus WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM panels WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM blacklist WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM legacy_transcripts WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM guild_config WHERE guild_id = ?", guildId);
	}

	Member m(String id) {
		return mitglieder.get(id);
	}

	/** Ein Ticket im Ticketkanal der Attrappe (Eröffner {@link #EROEFFNER}). */
	Ticket ticket(boolean offen) {
		final long id = TicketDao.create(guildId, panelId, 1, ticketKanalId, "ticket-0001", EROEFFNER);
		if (!offen) {
			TicketDao.close(id, TEAMLER, null, "ticket-closed-0001");
		}
		return TicketDao.byId(id).orElseThrow();
	}

	/** Slash-Befehl im Ticketkanal. */
	SlashCommandInteractionEvent slash(String befehl, String unter, Member von, OptionMapping... optionen) {
		return Attrappen.slash(p, befehl, unter, List.of(optionen), guild, von, ticketKanal);
	}

	SlashCommandInteractionEvent slashIn(TextChannel kanal, String befehl, String unter, Member von,
			OptionMapping... optionen) {
		return Attrappen.slash(p, befehl, unter, List.of(optionen), guild, von, kanal);
	}

	int zaehle(String tabelle) {
		return Database.count("SELECT COUNT(*) FROM " + tabelle + " WHERE guild_id = ?", guildId);
	}

	void ausgabe() {
		System.out.println("--- Protokoll ---\n" + p);
	}
}
