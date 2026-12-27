package verify;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import commands.PanelCommand;
import commands.TicketCommand;
import db.Database;
import db.PanelDao;
import db.TicketDao;
import model.Panel;
import model.Ticket;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.utils.data.DataObject;
import ticket.Attrappen;
import ticket.Attrappen.Protokoll;
import verify.LostManagerKlient.Ergebnis;
import verwaltung.Verwaltung;

/**
 * Verifizierung im Ticket ({@link Verifizierung}, {@link LostManagerKlient}, {@link Versuchsbremse}).
 *
 * Datenbank echt (Panel/Ticket unter erfundener Server-ID, danach gelöscht), Discord als
 * {@link Attrappen}, der LOST Manager als Attrappe bzw. lokaler HTTP-Server. Der API-Token
 * {@link #TOKEN} darf nach keinem Pfad in Ausgabe, Protokoll oder Datenbank stehen.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VerifizierungTest {

	static final String EROEFFNER = "960000000000000010";
	static final String TEAMLER = "960000000000000020";
	static final String FREMD = "960000000000000030";
	static final String SUPPORT = "960000000000000001";
	static final String ROLLE = "960000000000000100";
	static final String TOKEN = "probeToken9zq";

	String guildId;
	long panelId;
	Protokoll p;
	TextChannel kanal;
	String kanalId;
	Role verifiziert;
	Guild guild;
	Map<String, TextChannel> kanaele;
	final Set<String> mitglieder = java.util.concurrent.ConcurrentHashMap.newKeySet();
	final List<String[]> aufrufe = new CopyOnWriteArrayList<>();
	volatile LostManagerKlient.Antwort naechste;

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
		LostManagerKlient.setzeWegFuerTests(null);
		Database.shutdown();
	}

	@BeforeEach
	void aufbau() {
		guildId = "test-verify-" + System.nanoTime();
		panelId = PanelDao.create(guildId, "f2p-probe");
		PanelDao.addRole(panelId, SUPPORT, "support");
		p = new Protokoll();
		kanalId = "kanal-" + guildId;
		kanal = Attrappen.kanalUnion(p, "ticketkanal", "4" + (System.nanoTime() % 100000000000000L), "f2p-2027-1");
		kanalId = kanal.getId();
		final Message gesendet = Attrappen.attrappe(Message.class, "anleitung", p, Map.of("getId", a -> "msg-anleitung"));
		p.ergebnisse.put("ticketkanal.sendMessage", gesendet);
		verifiziert = rolle(ROLLE, EnumSet.noneOf(Permission.class));
		kanaele = new HashMap<>();
		kanaele.put(kanalId, kanal);
		mitglieder.clear();
		final Map<String, Role> rollen = new HashMap<>();
		rollen.put(ROLLE, verifiziert);
		guild = gilde(kanaele, rollen, true);
		aufrufe.clear();
		naechste = new LostManagerKlient.Antwort(Ergebnis.VERKNUEPFT, "#2PQ8LYJUV", "Bewerber_*x*", 16);
		LostManagerKlient.setzeWegFuerTests((tag, token, id) -> {
			aufrufe.add(new String[] { tag, token, id });
			return naechste;
		});
	}

	@AfterEach
	void abbau() {
		Database.update("DELETE FROM tickets WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM panel_roles WHERE panel_id IN (SELECT id FROM panels WHERE guild_id = ?)", guildId);
		Database.update("DELETE FROM panels WHERE guild_id = ?", guildId);
		Database.update("DELETE FROM guild_config WHERE guild_id = ?", guildId);
	}

	Role rolle(String id, EnumSet<Permission> rechte) {
		return Attrappen.attrappe(Role.class, "rolle-" + id, p, Map.of(
				"getId", a -> id,
				"getName", a -> "Rolle " + id,
				"isPublicRole", a -> false,
				"isManaged", a -> false,
				"getPermissions", a -> rechte,
				"getAsMention", a -> "<@&" + id + ">"));
	}

	Ticket ticket(boolean offen) {
		final long id = TicketDao.create(guildId, panelId, 1, kanalId, "f2p-2027-1", EROEFFNER);
		if (!offen) {
			TicketDao.close(id, TEAMLER, null, "closed-1");
		}
		return TicketDao.byId(id).orElseThrow();
	}

	void verifizierungAn() {
		PanelDao.set(panelId, "verify_enabled", true);
	}

	int hinweise(long ticketId) {
		return Database.count("SELECT COUNT(*) FROM ticket_verify_hint WHERE ticket_id = ?", ticketId);
	}

	int gesendeteAnleitungen() {
		return (int) p.alle().stream().filter(z -> z.startsWith("ticketkanal.sendMessage(")).count();
	}

	// ------------------------------------------------------------- Verwaltung

	@Test
	void panelFeldVorgabeAusUndUeberVerwaltungSchaltbar() {
		final Panel neu = PanelDao.byId(panelId).orElseThrow();
		assertFalse(neu.verifyEnabled(), "Vorgabe aus");
		assertNull(neu.verifyRoleId());
		assertEquals(true, Verwaltung.panelFeldSetzen(guild, neu, PanelCommand.Field.VERIFIZIERUNG, "ja"));
		assertEquals(ROLLE, Verwaltung.panelFeldSetzen(guild, neu, PanelCommand.Field.VERIFIZIERT_ROLLE, "<@&" + ROLLE + ">"));
		final Panel jetzt = PanelDao.byId(panelId).orElseThrow();
		assertTrue(jetzt.verifyEnabled());
		assertEquals(ROLLE, jetzt.verifyRoleId());
		assertEquals(true, api.VerwaltungEndpointsZugang.panelJson(jetzt).get("verify_enabled"));
		Verwaltung.panelFeldSetzen(guild, jetzt, PanelCommand.Field.VERIFIZIERT_ROLLE, "-");
		assertNull(PanelDao.byId(panelId).orElseThrow().verifyRoleId());
	}

	@Test
	void teamRollenSindAlsVerifiziertRolleVerboten() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Map<String, Role> rollen = new HashMap<>();
		rollen.put("960000000000000201", rolle("960000000000000201", EnumSet.of(Permission.ADMINISTRATOR)));
		rollen.put("960000000000000202", rolle("960000000000000202", EnumSet.of(Permission.MESSAGE_MANAGE, Permission.VIEW_CHANNEL)));
		rollen.put("960000000000000203", rolle("960000000000000203", EnumSet.of(Permission.MANAGE_ROLES)));
		final Guild g = gilde(Map.of(), rollen, true);
		for (String id : rollen.keySet()) {
			assertThrows(Verwaltung.Fehler.class,
					() -> Verwaltung.panelFeldSetzen(g, panel, PanelCommand.Field.VERIFIZIERT_ROLLE, id), id);
		}
		assertThrows(Verwaltung.Fehler.class,
				() -> Verwaltung.panelFeldSetzen(g, panel, PanelCommand.Field.VERIFIZIERT_ROLLE, "960000000000000299"));
		assertNull(PanelDao.byId(panelId).orElseThrow().verifyRoleId());
	}

	@Test
	void supportRolleUndVerifiziertRolleSchliessenSichAus() {
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Map<String, Role> rollen = new HashMap<>();
		rollen.put(SUPPORT, rolle(SUPPORT, EnumSet.noneOf(Permission.class)));
		rollen.put(ROLLE, verifiziert);
		final Guild g = gilde(Map.of(), rollen, true);
		// Support-Rolle (ohne Server-Rechte, aber mit Ticket-Rechten) als Verifiziert-Rolle: nein
		final var f = assertThrows(Verwaltung.Fehler.class,
				() -> Verwaltung.panelFeldSetzen(g, panel, PanelCommand.Field.VERIFIZIERT_ROLLE, SUPPORT));
		assertTrue(f.getMessage().contains("Support- oder Ping-Rolle"), f.getMessage());
		// auch über ein anderes Panel desselben Servers
		final long zweites = PanelDao.create(guildId, "anderes");
		PanelDao.addRole(zweites, ROLLE, "ping");
		assertThrows(Verwaltung.Fehler.class,
				() -> Verwaltung.panelFeldSetzen(g, panel, PanelCommand.Field.VERIFIZIERT_ROLLE, ROLLE));
		Database.update("DELETE FROM panel_roles WHERE panel_id = ?", zweites);
		// umgekehrt: die Verifiziert-Rolle wird keine Support-/Ping-Rolle
		Verwaltung.panelFeldSetzen(g, panel, PanelCommand.Field.VERIFIZIERT_ROLLE, ROLLE);
		final Panel p2 = PanelDao.byId(zweites).orElseThrow();
		for (final String art : List.of("support", "ping")) {
			assertThrows(Verwaltung.Fehler.class, () -> Verwaltung.panelRolle(g, p2, ROLLE, art, false), art);
		}
		assertEquals(0, Database.count("SELECT COUNT(*) FROM panel_roles WHERE panel_id = ?", zweites));
	}

	// ------------------------------------------------------- Anleitung, von selbst

	int wartende(long ticketId) {
		return Database.count("SELECT COUNT(*) FROM ticket_verify_wartet WHERE ticket_id = ?", ticketId);
	}

	/** Lässt die Wartezeit des Tickets ablaufen (statt drei Minuten zu warten). */
	void wartezeitAbgelaufen(long ticketId) {
		Database.update("UPDATE ticket_verify_wartet SET faellig_at = CURRENT_TIMESTAMP - INTERVAL '1 second' "
				+ "WHERE ticket_id = ?", ticketId);
	}

	int uhr() {
		return Verifizierung.faelligeAbarbeiten(List.of(guild));
	}

	@Test
	void zweiBilderInEinerNachrichtSofortGenauEinmal() {
		verifizierungAn();
		final Ticket t = ticket(true);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 2);
		assertEquals(1, gesendeteAnleitungen(), p.toString());
		assertEquals("msg-anleitung", Database.queryOne("SELECT message_id FROM ticket_verify_hint WHERE ticket_id = ?",
				rs -> rs.getString(1), t.id()).orElse(null));
		assertEquals(0, wartende(t.id()), "keine Wartezeit mehr offen");
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 3);
		assertEquals(0, uhr());
		assertEquals(1, gesendeteAnleitungen(), "nur einmal je Ticket:\n" + p);
	}

	@Test
	void zweiBilderInZweiNachrichtenGenauEine() {
		verifizierungAn();
		final Ticket t = ticket(true);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		assertEquals(0, gesendeteAnleitungen(), "beim ersten Bild noch nicht:\n" + p);
		assertEquals(1, wartende(t.id()));
		// zweites Bild (Profil) in einer eigenen Nachricht, neue Instanz wie nach einem Neustart
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		assertEquals(1, gesendeteAnleitungen(), p.toString());
		assertEquals(0, wartende(t.id()));
		assertEquals(0, uhr(), "später keine weitere");
		assertEquals(1, gesendeteAnleitungen());
	}

	@Test
	void einBildAnleitungErstNachDreiMinuten() {
		verifizierungAn();
		mitglieder.add(EROEFFNER);
		final Ticket t = ticket(true);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		final long sekunden = Database.queryOne("SELECT EXTRACT(EPOCH FROM faellig_at - CURRENT_TIMESTAMP)::bigint "
				+ "FROM ticket_verify_wartet WHERE ticket_id = ?", rs -> rs.getLong(1), t.id()).orElseThrow();
		assertTrue(sekunden > 170 && sekunden <= 180, "fällig in drei Minuten: " + sekunden);
		assertEquals(0, uhr(), "vor Ablauf nichts");
		assertEquals(0, gesendeteAnleitungen());
		wartezeitAbgelaufen(t.id());
		assertEquals(1, uhr(), p.toString());
		assertEquals(1, gesendeteAnleitungen());
		assertEquals(1, hinweise(t.id()));
		assertEquals(0, uhr());
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 2);
		assertEquals(1, gesendeteAnleitungen(), "danach keine weitere:\n" + p);
		assertEquals(0, wartende(t.id()), "nach der Anleitung wird nicht mehr gezählt");
	}

	@Test
	void neustartInDerWartezeit() {
		verifizierungAn();
		mitglieder.add(EROEFFNER);
		final Ticket t = ticket(true);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		// Neustart: nichts aus dem Speicher, nur die Fälligkeit in der Datenbank; die neue Uhr findet sie.
		assertEquals(1, wartende(t.id()));
		wartezeitAbgelaufen(t.id());
		final Verifizierung nachNeustart = new Verifizierung();
		assertEquals(1, Verifizierung.faelligeAbarbeiten(List.of(guild)));
		nachNeustart.bearbeiteBilder(kanal, EROEFFNER, 1);
		assertEquals(1, gesendeteAnleitungen(), p.toString());
	}

	@Test
	void zeitablaufUndZweitesBildFallenZusammen() {
		verifizierungAn();
		mitglieder.add(EROEFFNER);
		// a) zweites Bild kommt, als die Wartezeit schon abgelaufen, die Uhr aber noch nicht dran war
		final Ticket t = ticket(true);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		wartezeitAbgelaufen(t.id());
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		assertEquals(0, uhr());
		assertEquals(1, gesendeteAnleitungen(), p.toString());
		// b) Uhr hat die Fälligkeit schon genommen, dann kommt das zweite Bild
		TicketDao.close(t.id(), TEAMLER, null, "closed-1");
		final TextChannel zweiter = zweiterKanal();
		final Ticket t2 = TicketDao.byId(TicketDao.create(guildId, panelId, 2, zweiter.getId(), "f2p-2027-2", EROEFFNER))
				.orElseThrow();
		new Verifizierung().bearbeiteBilder(zweiter, EROEFFNER, 1);
		wartezeitAbgelaufen(t2.id());
		assertEquals(1, uhr());
		new Verifizierung().bearbeiteBilder(zweiter, EROEFFNER, 1);
		assertEquals(0, uhr());
		assertEquals(2, gesendeteAnleitungenAlle(), "je Ticket genau eine:\n" + p);
		assertEquals(1, hinweise(t2.id()));
		// gleichzeitig: Uhr und Bild-Pfad beanspruchen denselben Vermerk – nur einer bekommt ihn
		final Ticket t3 = TicketDao.byId(TicketDao.create(guildId, panelId, 3, "kanal-gleichzeitig-" + guildId,
				"f2p-2027-3", EROEFFNER)).orElseThrow();
		final java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(8);
		final java.util.concurrent.atomic.AtomicInteger gewonnen = new java.util.concurrent.atomic.AtomicInteger();
		final List<Thread> faeden = new java.util.ArrayList<>();
		for (int i = 0; i < 8; i++) {
			faeden.add(Thread.ofPlatform().start(() -> {
				try {
					start.await();
					if (Verifizierung.anleitungBeanspruchen(t3.id())) {
						gewonnen.incrementAndGet();
					}
				} catch (final Exception e) {
					throw new RuntimeException(e);
				}
			}));
		}
		for (final Thread f : faeden) {
			try {
				f.join();
			} catch (final InterruptedException e) {
				throw new RuntimeException(e);
			}
		}
		assertEquals(1, gewonnen.get());
	}

	@Test
	void folgekategorieGenausoWieErsteKategorie() {
		verifizierungAn();
		final TextChannel zweiter = zweiterKanal();
		TicketDao.create(guildId, panelId, 51, zweiter.getId(), "f2p-2027-51", EROEFFNER);
		new Verifizierung().bearbeiteBilder(zweiter, EROEFFNER, 2);
		assertEquals(1, gesendeteAnleitungenAlle(), "maßgeblich ist das Panel, nicht die Kategorie:\n" + p);
	}

	@Test
	void nachAblaufNichtsWennGeschlossenErstellerWegOderPanelAus() {
		verifizierungAn();
		// geschlossen
		final Ticket t = ticket(true);
		mitglieder.add(EROEFFNER);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		TicketDao.close(t.id(), TEAMLER, null, "closed-1");
		wartezeitAbgelaufen(t.id());
		assertEquals(0, uhr());
		assertEquals(0, wartende(t.id()), "Fälligkeit ist verbraucht");
		// Ersteller hat den Server verlassen
		final TextChannel zweiter = zweiterKanal();
		final long id2 = TicketDao.create(guildId, panelId, 2, zweiter.getId(), "f2p-2027-2", EROEFFNER);
		new Verifizierung().bearbeiteBilder(zweiter, EROEFFNER, 1);
		mitglieder.clear();
		wartezeitAbgelaufen(id2);
		assertEquals(0, uhr());
		// Panel inzwischen aus
		mitglieder.add(EROEFFNER);
		TicketDao.close(id2, TEAMLER, null, "closed-2");
		final TextChannel dritter = zweiterKanal();
		final long id3 = TicketDao.create(guildId, panelId, 3, dritter.getId(), "f2p-2027-3", EROEFFNER);
		new Verifizierung().bearbeiteBilder(dritter, EROEFFNER, 1);
		PanelDao.set(panelId, "verify_enabled", false);
		wartezeitAbgelaufen(id3);
		assertEquals(0, uhr());
		// Ticketkanal gelöscht: Zeile fällt mit dem Ticket weg (ON DELETE CASCADE) bzw. Kanal fehlt
		assertEquals(0, gesendeteAnleitungenAlle(), p.toString());
	}

	@Test
	void keineAnleitungBeiPanelAusOderFremdemAutor() {
		final Ticket t = ticket(true);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 2); // Panel aus (Vorgabe)
		verifizierungAn();
		new Verifizierung().bearbeiteBilder(kanal, FREMD, 2); // Bilder eines anderen (z. B. Team)
		new Verifizierung().bearbeiteBilder(kanal, FREMD, 1);
		assertEquals(0, gesendeteAnleitungen(), p.toString());
		assertEquals(0, hinweise(t.id()));
		assertEquals(0, wartende(t.id()), "fremde Bilder zählen nicht");
	}

	@Test
	void uhrNimmtNurTicketsDerEigenenServer() {
		verifizierungAn();
		mitglieder.add(EROEFFNER);
		final Ticket t = ticket(true);
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 1);
		wartezeitAbgelaufen(t.id());
		final Guild fremd = Attrappen.attrappe(Guild.class, "fremd", p, Map.of("getId", a -> "test-verify-anderer"));
		assertEquals(0, Verifizierung.faelligeAbarbeiten(List.of(fremd)));
		assertEquals(1, wartende(t.id()), "fremde Uhr lässt die Fälligkeit liegen");
		assertEquals(1, uhr());
	}

	@Test
	void gescheitertesSendenWirdBeimNaechstenBildNachgeholt() {
		verifizierungAn();
		final Ticket t = ticket(true);
		p.scheitern.add("ticketkanal.sendMessage");
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 2);
		assertEquals(0, hinweise(t.id()), "Vermerk zurückgenommen");
		p.scheitern.clear();
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 2);
		assertEquals(1, hinweise(t.id()));
		assertEquals(2, gesendeteAnleitungen());
	}

	@Test
	void anleitungPingtNurDenErsteller() {
		final var data = Verifizierung.anleitung(4711, EROEFFNER);
		assertEquals("<@" + EROEFFNER + ">", data.getContent());
		assertEquals(Set.of(EROEFFNER), data.getMentionedUsers(), "erlaubt ist genau diese User-ID");
		assertTrue(data.getMentionedRoles().isEmpty(), "keine Rollen");
		assertTrue(data.getAllowedMentions().isEmpty(), "keine Art pauschal (kein everyone/here, keine Rollen, keine Nutzer)");
		final var ohne = Verifizierung.anleitung(4711, "kein-snowflake");
		assertEquals("", ohne.getContent());
		assertTrue(ohne.getMentionedUsers().isEmpty());
		// die Erfolgszeile im Ticket pingt weiter niemanden (Erwähnung nur im Embed)
		final var a = Verifizierung.auswerten(ticket(true), null, EROEFFNER, "#2PQ8LYJUV", naechste);
		assertTrue(a.sichtbar().getDescription().contains("<@" + EROEFFNER + ">"));
	}

	TextChannel zweiterKanal() {
		final TextChannel k = Attrappen.kanalUnion(p, "ticketkanal2", "5" + (System.nanoTime() % 100000000000000L),
				"f2p-2027-2");
		p.ergebnisse.put("ticketkanal2.sendMessage", p.ergebnisse.get("ticketkanal.sendMessage"));
		kanaele.put(k.getId(), k);
		return k;
	}

	int gesendeteAnleitungenAlle() {
		return (int) p.alle().stream().filter(z -> z.startsWith("ticketkanal.sendMessage(")
				|| z.startsWith("ticketkanal2.sendMessage(")).count();
	}

	@Test
	void anleitungUndFormularPassenZuDiscordsGrenzen() {
		final var data = Verifizierung.anleitung(4711, EROEFFNER);
		assertEquals("Account verifizieren", data.getEmbeds().get(0).getTitle());
		assertTrue(data.getEmbeds().get(0).getDescription().contains("Mehr Einstellungen"));
		assertTrue(data.getEmbeds().get(0).getDescription().contains("nicht in den Chat"));
		final var knopf = ((net.dv8tion.jda.api.interactions.components.ActionRow) data.getComponents().get(0)).getButtons().get(0);
		assertEquals(Verifizierung.KNOPF_PREFIX + "4711", knopf.getId(), "Knopf trägt nur die Ticket-ID");
		final var form = Verifizierung.formular(4711);
		assertEquals(Verifizierung.FORM_PREFIX + "4711", form.getId());
		assertEquals(2, form.getComponents().size());
	}

	@Test
	void bilderErkennen() {
		assertTrue(Verifizierung.istBild("dorf.PNG", null));
		assertTrue(Verifizierung.istBild("x", "image/jpeg"));
		assertTrue(Verifizierung.istBild("IMG_1.heic", "application/octet-stream"));
		assertFalse(Verifizierung.istBild("log.txt", "text/plain"));
		assertFalse(Verifizierung.istBild("video.mp4", "video/mp4"));
		assertFalse(Verifizierung.istBild(null, null));
	}

	@Test
	void teamBefehlSchicktAnleitungAuchBeiPanelAus() {
		final Ticket t = ticket(true);
		final Member team = Attrappen.mitglied(p, TEAMLER, List.of(SUPPORT), Set.of());
		final Member eroeffner = Attrappen.mitglied(p, EROEFFNER, List.of(), Set.of());
		new TicketCommand().onSlashCommandInteraction(
				Attrappen.slash(p, "ticket", "verifizierung", List.of(), guild, eroeffner, kanal));
		assertEquals(0, gesendeteAnleitungen(), "der Eröffner darf das nicht:\n" + p);
		new TicketCommand().onSlashCommandInteraction(
				Attrappen.slash(p, "ticket", "verifizierung", List.of(), guild, team, kanal));
		assertEquals(1, gesendeteAnleitungen(), p.toString());
		assertEquals(1, hinweise(t.id()));
		// danach kommt sie von selbst nicht noch einmal
		verifizierungAn();
		new Verifizierung().bearbeiteBilder(kanal, EROEFFNER, 2);
		assertEquals(1, gesendeteAnleitungen());
	}

	// ------------------------------------------------------------ Knopf, Formular

	@Test
	void nurDerEroeffnerImOffenenTicket() {
		final Ticket t = ticket(true);
		assertTrue(Verifizierung.darfVerifizieren(java.util.Optional.of(t), kanalId, EROEFFNER).isEmpty());
		assertTrue(Verifizierung.darfVerifizieren(java.util.Optional.of(t), kanalId, TEAMLER).isPresent());
		assertTrue(Verifizierung.darfVerifizieren(java.util.Optional.of(t), "anderer-kanal", EROEFFNER).isPresent());
		assertTrue(Verifizierung.darfVerifizieren(java.util.Optional.empty(), kanalId, EROEFFNER).isPresent());
		TicketDao.close(t.id(), TEAMLER, null, "closed-1");
		final Ticket zu = TicketDao.byId(t.id()).orElseThrow();
		assertTrue(Verifizierung.darfVerifizieren(java.util.Optional.of(zu), kanalId, EROEFFNER).isPresent());
	}

	@Test
	void knopfZeigtFormularNurDemEroeffner() {
		final Ticket t = ticket(true);
		new Verifizierung().onButtonInteraction(knopf(Verifizierung.KNOPF_PREFIX + t.id(), FREMD));
		assertFalse(p.enthaelt("replyModal"), p.toString());
		assertTrue(p.enthaelt("nur, wer das Ticket eröffnet hat"), p.toString());
		new Verifizierung().onButtonInteraction(knopf(Verifizierung.KNOPF_PREFIX + t.id(), EROEFFNER));
		assertTrue(p.enthaelt("ereignis.replyModal("), p.toString());
		// unsinnige ID: Fehlermeldung, kein Absturz
		new Verifizierung().onButtonInteraction(knopf(Verifizierung.KNOPF_PREFIX + "abc", EROEFFNER));
		assertTrue(p.enthaelt("gibt es nicht mehr"), p.toString());
	}

	@Test
	void formularErfolgRolleUndSichtbareZeile() throws Exception {
		PanelDao.set(panelId, "verify_role_id", ROLLE);
		final Ticket t = ticket(true);
		final String alles = mitAusgabe(() -> {
			new Verifizierung().onModalInteraction(formular(t.id(), EROEFFNER, " #2pq8lyjuv ", TOKEN));
			assertTrue(p.warteAuf("hook.editOriginalEmbeds"), p.toString());
		});
		assertEquals(1, aufrufe.size());
		assertEquals(" #2pq8lyjuv ", aufrufe.get(0)[0]);
		assertEquals(TOKEN, aufrufe.get(0)[1]);
		assertEquals(EROEFFNER, aufrufe.get(0)[2], "verknüpft wird immer der Klickende");
		assertTrue(p.enthaelt("guild.addRoleToMember(UserSnowflake:" + EROEFFNER + ", Rolle " + ROLLE + ")")
				|| p.alle().stream().anyMatch(z -> z.startsWith("guild.addRoleToMember(") && z.contains(EROEFFNER)),
				p.toString());
		assertTrue(p.alle().stream().anyMatch(z -> z.startsWith("ticketkanal.sendMessageEmbeds(")
				&& z.contains("✅ <@" + EROEFFNER + "> hat **Bewerber_\\*x\\*** (`#2PQ8LYJUV`, Rathaus 16) verifiziert.")),
				p.toString());
		assertTrue(p.alle().stream().anyMatch(z -> z.startsWith("hook.editOriginalEmbeds(") && z.contains("ist verifiziert")),
				p.toString());
		assertTrue(p.warteAuf("setName(f2p-2027-1-verifiziert)"), p.toString());
		assertFalse(p.toString().contains(TOKEN), "Token im Discord-Protokoll:\n" + p);
		assertFalse(alles.contains(TOKEN), "Token in der Ausgabe:\n" + alles);
		assertTrue(alles.contains("Verifizierung in f2p-2027-1: " + EROEFFNER + " #2PQ8LYJUV → VERKNUEPFT"), alles);
	}

	@Test
	void formularVomFremdenGehtNichtRaus() {
		final Ticket t = ticket(true);
		new Verifizierung().onModalInteraction(formular(t.id(), FREMD, "#2PQ8LYJUV", TOKEN));
		p.beruhigen();
		assertTrue(aufrufe.isEmpty(), "kein Aufruf beim LOST Manager");
		assertTrue(p.enthaelt("nur, wer das Ticket eröffnet hat"), p.toString());
		assertFalse(p.enthaelt("hook."), "keine Arbeit nach einer Quittung:\n" + p);
	}

	@Test
	void bremseFuenfVersucheInZehnMinuten() {
		final Ticket t = ticket(true);
		naechste = new LostManagerKlient.Antwort(Ergebnis.TOKEN_FALSCH, "#2PQ8LYJUV", "x", 9);
		final String wer = "960000000000000077"; // eigener Nutzer: BREMSE ist statisch
		Database.update("UPDATE tickets SET owner_id = ? WHERE id = ?", wer, t.id());
		for (int i = 0; i < Versuchsbremse.MAX; i++) {
			new Verifizierung().onModalInteraction(formular(t.id(), wer, "#2PQ8LYJUV", "falsch" + i));
		}
		p.warteBis(() -> aufrufe.size() == Versuchsbremse.MAX);
		new Verifizierung().onModalInteraction(formular(t.id(), wer, "#2PQ8LYJUV", TOKEN));
		p.beruhigen();
		assertEquals(Versuchsbremse.MAX, aufrufe.size(), "der sechste geht nicht mehr raus");
		assertTrue(p.enthaelt("Zu viele Versuche"), p.toString());
		// der Knopf zeigt dann gar kein Formular mehr
		new Verifizierung().onButtonInteraction(knopf(Verifizierung.KNOPF_PREFIX + t.id(), wer));
		assertFalse(p.enthaelt("replyModal"), p.toString());
	}

	@Test
	void bremseUhr() {
		final AtomicLong uhr = new AtomicLong(0);
		final Versuchsbremse b = new Versuchsbremse(uhr::get);
		for (int i = 0; i < 5; i++) {
			assertEquals(0, b.versuch("a"));
		}
		assertTrue(b.versuch("a") > 0);
		assertTrue(b.wartezeit("a") > 0);
		assertEquals(0, b.versuch("b"), "je Person");
		uhr.set(Versuchsbremse.FENSTER_MS);
		assertEquals(0, b.wartezeit("a"));
		assertEquals(0, b.versuch("a"));
	}

	// ------------------------------------------------------------- Auswertung

	@Test
	void alleAntwortenDesLostManagers() {
		PanelDao.set(panelId, "verify_role_id", ROLLE);
		final Ticket t = ticket(true);
		final Panel panel = PanelDao.byId(panelId).orElseThrow();
		final Map<Ergebnis, Verifizierung.Ausgang> a = new HashMap<>();
		for (Ergebnis e : Ergebnis.values()) {
			a.put(e, Verifizierung.auswerten(t, panel, EROEFFNER, "#2pq8",
					new LostManagerKlient.Antwort(e, "#2PQ8", "Name", 15)));
		}
		assertTrue(a.get(Ergebnis.VERKNUEPFT).erfolg());
		assertEquals(ROLLE, a.get(Ergebnis.VERKNUEPFT).rolle());
		assertNotNull(a.get(Ergebnis.VERKNUEPFT).sichtbar());
		assertTrue(a.get(Ergebnis.SCHON_DEINER).erfolg());
		assertEquals(ROLLE, a.get(Ergebnis.SCHON_DEINER).rolle(), "schon verknüpft = Erfolg, Rolle trotzdem");
		final Verifizierung.Ausgang anderer = a.get(Ergebnis.ANDERER);
		assertFalse(anderer.erfolg());
		assertNull(anderer.rolle());
		assertTrue(anderer.sichtbar().getDescription().contains("anderen Discord-Konto"), "Hinweis ans Team");
		assertTrue(anderer.antwort().contains("anderen Discord-Konto"));
		for (Ergebnis e : List.of(Ergebnis.TOKEN_FALSCH, Ergebnis.TAG_UNBEKANNT, Ergebnis.API_GESTOERT, Ergebnis.UNGUELTIG,
				Ergebnis.INTERN, Ergebnis.GEBREMST, Ergebnis.NICHT_ERREICHBAR)) {
			assertFalse(a.get(e).erfolg(), e.name());
			assertNull(a.get(e).rolle(), e.name());
			assertNull(a.get(e).sichtbar(), e.name() + ": kein Eintrag im Ticket");
		}
		assertTrue(a.get(Ergebnis.TOKEN_FALSCH).antwort().contains("API-Token passt nicht"));
		assertTrue(a.get(Ergebnis.TAG_UNBEKANNT).antwort().contains("gibt es nicht"));
		assertTrue(a.get(Ergebnis.API_GESTOERT).antwort().contains("Wartung"));
		assertTrue(a.get(Ergebnis.NICHT_ERREICHBAR).antwort().contains("gleich nochmal"));
		assertTrue(a.get(Ergebnis.INTERN).antwort().contains("gleich nochmal"));
		assertTrue(a.get(Ergebnis.GEBREMST).antwort().contains("Zu viele Versuche"));
		// Panel ohne Rolle: Erfolg ohne Rolle
		PanelDao.set(panelId, "verify_role_id", null);
		assertNull(Verifizierung.auswerten(t, PanelDao.byId(panelId).orElseThrow(), EROEFFNER, "#2pq8",
				new LostManagerKlient.Antwort(Ergebnis.VERKNUEPFT, "#2PQ8", "Name", 15)).rolle());
	}

	@Test
	void rolleMitTeamRechtenWirdNieVergeben() {
		final Role admin = rolle(ROLLE, EnumSet.of(Permission.ADMINISTRATOR));
		final Map<String, Role> rollen = new HashMap<>();
		rollen.put(ROLLE, admin);
		final Guild g = gilde(Map.of(kanalId, kanal), rollen, true);
		Verifizierung.rolleVergeben(g, EROEFFNER, ROLLE);
		assertFalse(p.enthaelt("addRoleToMember"), p.toString());
		// Rolle über der des Bots: ebenfalls nicht
		final Guild tief = gilde(Map.of(kanalId, kanal), Map.of(ROLLE, verifiziert), false);
		Verifizierung.rolleVergeben(tief, EROEFFNER, ROLLE);
		assertFalse(p.enthaelt("addRoleToMember"), p.toString());
		Verifizierung.rolleVergeben(guild, EROEFFNER, ROLLE);
		assertTrue(p.enthaelt("addRoleToMember"), p.toString());
	}

	// ------------------------------------------------------ Weg zum LOST Manager

	@Test
	void httpWegZumLostManager() throws Exception {
		final Path ordner = Files.createTempDirectory("tb-verify");
		final Path datei = ordner.resolve("geheimnis");
		final String geheim = "x".repeat(40);
		Files.writeString(datei, geheim + "\n");
		final List<String> koepfe = new CopyOnWriteArrayList<>();
		final List<JsonNode> rumpfe = new CopyOnWriteArrayList<>();
		final AtomicInteger status = new AtomicInteger(200);
		final HttpServer lm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		lm.createContext("/api/verknuepfen", ex -> {
			koepfe.add(ex.getRequestHeaders().getFirst("Authorization"));
			rumpfe.add(new ObjectMapper().readTree(ex.getRequestBody().readAllBytes()));
			final byte[] b = ("{\"ergebnis\":\"VERKNUEPFT\",\"tag\":\"#2PQ8\",\"name\":\"N\",\"rathaus\":14}")
					.getBytes(StandardCharsets.UTF_8);
			ex.sendResponseHeaders(status.get(), b.length);
			ex.getResponseBody().write(b);
			ex.close();
		});
		lm.start();
		try {
			final URI ziel = URI.create("http://127.0.0.1:" + lm.getAddress().getPort() + "/api/verknuepfen");
			final LostManagerKlient.Http http = new LostManagerKlient.Http(ziel, datei);
			final String alles = mitAusgabe(() -> {
				final LostManagerKlient.Antwort a = http.verknuepfen("#2pq8", TOKEN, EROEFFNER);
				assertEquals(Ergebnis.VERKNUEPFT, a.ergebnis());
				assertEquals("N", a.name());
				assertEquals(14, a.rathaus());
				status.set(429);
				assertEquals(Ergebnis.GEBREMST, http.verknuepfen("#2pq8", TOKEN, EROEFFNER).ergebnis());
				status.set(500);
				assertEquals(Ergebnis.NICHT_ERREICHBAR, http.verknuepfen("#2pq8", TOKEN, EROEFFNER).ergebnis());
				// Datei fehlt: gar keine Anfrage
				final int vorher = koepfe.size();
				assertEquals(Ergebnis.NICHT_ERREICHBAR,
						new LostManagerKlient.Http(ziel, ordner.resolve("fehlt")).verknuepfen("#2pq8", TOKEN, EROEFFNER)
								.ergebnis());
				assertEquals(vorher, koepfe.size());
				// Dienst aus
				assertEquals(Ergebnis.NICHT_ERREICHBAR, new LostManagerKlient.Http(
						URI.create("http://127.0.0.1:1/api/verknuepfen"), datei).verknuepfen("#2pq8", TOKEN, EROEFFNER)
						.ergebnis());
			});
			assertEquals("Bearer " + geheim, koepfe.get(0));
			assertEquals(TOKEN, rumpfe.get(0).get("token").asText());
			assertEquals("#2pq8", rumpfe.get(0).get("tag").asText());
			assertEquals(EROEFFNER, rumpfe.get(0).get("discord_id").asText());
			assertFalse(alles.contains(TOKEN), alles);
			assertFalse(alles.contains(geheim), alles);
		} finally {
			lm.stop(0);
		}
	}

	@Test
	void tokenNirgendsInDerDatenbank() throws Exception {
		formularErfolgRolleUndSichtbareZeile();
		final List<String[]> spalten = Database.query(
				"SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = current_schema() "
						+ "AND data_type IN ('text', 'character varying', 'jsonb', 'json')",
				rs -> new String[] { rs.getString(1), rs.getString(2) });
		assertFalse(spalten.isEmpty());
		final List<String> funde = new ArrayList<>();
		for (String[] s : spalten) {
			final int n = Database.count("SELECT COUNT(*) FROM \"" + s[0] + "\" WHERE \"" + s[1] + "\"::text LIKE ?",
					"%" + TOKEN + "%");
			if (n > 0) {
				funde.add(s[0] + "." + s[1]);
			}
		}
		assertTrue(funde.isEmpty(), "Token gefunden in " + funde);
	}

	// ------------------------------------------------------------------ Hilfen

	ButtonInteractionEvent knopf(String id, String userId) {
		final Member m = Attrappen.mitglied(p, userId, List.of(), Set.of());
		final ButtonInteraction i = Attrappen.attrappe(ButtonInteraction.class, "ereignis", p, Map.of(
				"getComponentId", a -> id,
				"getGuild", a -> guild,
				"getMember", a -> m,
				"getUser", a -> m.getUser(),
				"getChannel", a -> kanal));
		return new ButtonInteractionEvent(null, 1L, i);
	}

	ModalInteractionEvent formular(long ticketId, String userId, String tag, String token) {
		final Member m = Attrappen.mitglied(p, userId, List.of(), Set.of());
		final InteractionHook hook = Attrappen.attrappe(InteractionHook.class, "hook", p, Map.of());
		p.ergebnisse.put("ereignis.deferReply", hook);
		final Map<String, ModalMapping> werte = Map.of(
				Verifizierung.FELD_TAG, mapping(Verifizierung.FELD_TAG, tag),
				Verifizierung.FELD_TOKEN, mapping(Verifizierung.FELD_TOKEN, token));
		final Map<String, Function<Object[], Object>> fest = new HashMap<>();
		fest.put("getModalId", a -> Verifizierung.FORM_PREFIX + ticketId);
		fest.put("getGuild", a -> guild);
		fest.put("getMember", a -> m);
		fest.put("getUser", a -> m.getUser());
		fest.put("getChannel", a -> kanal);
		fest.put("getHook", a -> hook);
		fest.put("getValue", a -> werte.get(String.valueOf(a[0])));
		fest.put("getValues", a -> List.copyOf(werte.values()));
		final ModalInteraction i = Attrappen.attrappe(ModalInteraction.class, "ereignis", p, fest);
		return new ModalInteractionEvent(null, 1L, i);
	}

	static ModalMapping mapping(String id, String wert) {
		return new ModalMapping(DataObject.empty().put("custom_id", id).put("value", wert).put("type", 4));
	}

	static String mitAusgabe(Runnable r) {
		final PrintStream out = System.out, err = System.err;
		final ByteArrayOutputStream puffer = new ByteArrayOutputStream();
		final PrintStream fang = new PrintStream(puffer, true, StandardCharsets.UTF_8);
		System.setOut(fang);
		System.setErr(fang);
		try {
			r.run();
		} finally {
			System.setOut(out);
			System.setErr(err);
		}
		return puffer.toString(StandardCharsets.UTF_8);
	}

	/** Server wie {@link Attrappen#guildMit}, dazu das Bot-Mitglied ({@code canInteract}). */
	Guild gilde(Map<String, TextChannel> kanaele, Map<String, Role> rollen, boolean botDarf) {
		final Member selbst = Attrappen.attrappe(Member.class, "bot", p, Map.of("canInteract", a -> botDarf));
		return Attrappen.attrappe(Guild.class, "guild", p, Map.of(
				"getId", a -> guildId,
				"getName", a -> "Testserver",
				"getTextChannelById", a -> kanaele.get(String.valueOf(a[0])),
				"getMemberById", a -> mitglieder.contains(String.valueOf(a[0]))
						? Attrappen.mitglied(p, String.valueOf(a[0]), List.of(), Set.of()) : null,
				"getRoleById", a -> rollen.get(String.valueOf(a[0])),
				"getSelfMember", a -> selbst,
				"getCategoryById", a -> null));
	}
}
