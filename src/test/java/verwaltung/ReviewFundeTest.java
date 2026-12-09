package verwaltung;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import commands.PanelCommand;
import db.Database;
import db.MenuDao;
import db.PanelDao;
import model.Menu;
import model.Panel;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import ticket.Attrappen;
import ticket.Attrappen.Protokoll;

/**
 * Funde aus dem Review vom 09.12.2026 an der gemeinsamen Verwaltungslogik —
 * echte Datenbank unter einer erfundenen Server-ID, Discord als Attrappe.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReviewFundeTest {

	private static final String KANAL_ID = "123456789012345678";

	private final String guildId = "test-review-" + System.nanoTime();
	private Protokoll p;
	private Guild guild;

	@BeforeAll
	void datenbank() {
		final String dbUrl = System.getenv("TICKETBOT_DB_URL");
		assumeTrue(dbUrl != null && !dbUrl.isBlank(), "TICKETBOT_DB_URL fehlt — uebersprungen");
		Database.init(dbUrl, System.getenv("TICKETBOT_DB_USER"),
				System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.applySchema();
		p = new Protokoll();
		final Map<String, TextChannel> kanaele = new HashMap<>();
		kanaele.put(KANAL_ID, Attrappen.kanal(p, "menukanal", KANAL_ID, "tickets"));
		guild = Attrappen.guild(p, guildId, kanaele);
	}

	@AfterAll
	void aufraeumen() {
		if (p == null) {
			return;
		}
		Database.update("DELETE FROM menus WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM panels WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM guild_config WHERE guild_id = ?", guildId);
		Database.shutdown();
	}

	@Test
	@DisplayName("Review: eine eingefügte Kanal-Erwähnung wird als reine ID gespeichert, nicht als „<#…>“")
	void erwaehnungWirdZurId() {
		final long panelId = PanelDao.create(guildId, "review-" + System.nanoTime());
		final Panel panel = PanelDao.byId(panelId).orElseThrow();

		Verwaltung.panelFeldSetzen(guild, panel, PanelCommand.Field.LOG_KANAL, "<#" + KANAL_ID + ">");

		assertEquals(KANAL_ID, PanelDao.byId(panelId).orElseThrow().logChannelId(),
				"Gespeichert werden muss, was geprüft wurde — sonst scheitert später jeder Zugriff");
	}

	@Test
	@DisplayName("Review: zweimal „posten“ mit demselben (veralteten) Menü-Stand postet nur eine Nachricht")
	void menuNichtDoppeltPosten() {
		final long panelId = PanelDao.create(guildId, "review-menu-" + System.nanoTime());
		final long menuId = MenuDao.create(guildId, KANAL_ID, Menu.Style.BUTTONS);
		MenuDao.setEmbed(menuId, "Tickets", "Hier öffnen", null, null);
		MenuDao.addEntry(menuId, panelId, "Hilfe", null, null, 2, 0);
		final Message gepostet = Attrappen.attrappe(Message.class, "menupost", p, Map.of("getId", a -> "menupost-1"));
		p.ergebnisse.put("menukanal.sendMessage", gepostet);
		p.ergebnisse.put("menukanal.retrieveMessageById", gepostet);

		// Beide Aufrufer halten den Stand von vor dem ersten Posten — wie zwei
		// Klicks, die gleichzeitig unterwegs waren.
		final Menu veraltet = MenuDao.byId(menuId).orElseThrow();
		Verwaltung.menuPosten(guild, veraltet);
		Verwaltung.menuPosten(guild, veraltet);

		assertEquals(1, p.alle().stream().filter(z -> z.startsWith("menukanal.sendMessage(")).count(),
				"Zweite Menü-Nachricht wäre verwaist im Kanal geblieben: " + p);
	}

	@Test
	@DisplayName("Zweitprüfung: ein inzwischen gelöschtes Menü wird nicht mehr gepostet")
	void geloeschtesMenuNichtPosten() {
		final long panelId = PanelDao.create(guildId, "review-weg-" + System.nanoTime());
		final long menuId = MenuDao.create(guildId, KANAL_ID, Menu.Style.BUTTONS);
		MenuDao.setEmbed(menuId, "Tickets", "Hier öffnen", null, null);
		MenuDao.addEntry(menuId, panelId, "Hilfe", null, null, 2, 0);
		final Menu veraltet = MenuDao.byId(menuId).orElseThrow();
		MenuDao.delete(menuId);
		final long vorher = p.alle().stream().filter(z -> z.startsWith("menukanal.sendMessage(")).count();

		org.junit.jupiter.api.Assertions.assertThrows(Verwaltung.Fehler.class,
				() -> Verwaltung.menuPosten(guild, veraltet));
		assertEquals(vorher, p.alle().stream().filter(z -> z.startsWith("menukanal.sendMessage(")).count(),
				"Für ein gelöschtes Menü ging eine Nachricht raus: " + p);
	}
}
