package db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import robust.StoerProxy;
import robust.WegwerfSchema;

/**
 * Der Stoerungsschalter in {@link Database} (Lauf tbrobust, 10.12.2026): ist die
 * Datenbank weg, wartet nicht jeder Aufrufer zehn Sekunden; kommt sie wieder,
 * erfahren es die Angemeldeten. Ein bloss voller Pool ist keine Stoerung.
 *
 * Laeuft ueber einen Stoer-Proxy vor der echten Datenbank und fragt nur
 * {@code SELECT 1} — keine Tabelle wird beruehrt.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StoerungsschalterTest {

	private StoerProxy proxy;
	private boolean verfuegbar;
	private final AtomicInteger wiederkehr = new AtomicInteger();

	@BeforeAll
	void setUp() throws Exception {
		final String url = System.getenv("TICKETBOT_DB_URL");
		verfuegbar = url != null && !url.isBlank();
		assumeTrue(verfuegbar, "TICKETBOT_DB_URL fehlt — uebersprungen");
		final String[] hp = WegwerfSchema.hostUndPort(url);
		proxy = new StoerProxy(hp[0], Integer.parseInt(hp[1]));
		final String rest = url.substring(url.indexOf("//") + 2);
		final String dbName = rest.substring(rest.indexOf('/') + 1).split("\\?")[0];
		Database.init("jdbc:postgresql://127.0.0.1:" + proxy.port() + "/" + dbName,
				System.getenv("TICKETBOT_DB_USER"), System.getenv().getOrDefault("TICKETBOT_DB_PASSWORD", ""));
		Database.beiWiederkehr(wiederkehr::incrementAndGet);
	}

	@AfterAll
	void tearDown() {
		if (verfuegbar) {
			Database.shutdown();
			proxy.close();
		}
	}

	@Test
	@Order(1)
	@DisplayName("Datenbank weg: nach dem ersten Fehlversuch scheitert jede Abfrage sofort, danach kommt sie wieder")
	void wegUndWieder() throws Exception {
		assertEquals(1, Database.count("SELECT 1"));
		proxy.trennen();
		// Erst bemerken (gekappte Verbindung aus dem Pool, dann bis 10 s).
		final long a = System.currentTimeMillis();
		for (int i = 0; i < 5 && !Database.gestoert(); i++) {
			assertThrows(Database.DatabaseException.class, () -> Database.count("SELECT 1"));
		}
		assertTrue(Database.gestoert());
		assertTrue(System.currentTimeMillis() - a < 25_000);

		// Jetzt sofort, nicht noch einmal zehn Sekunden.
		for (int i = 0; i < 20; i++) {
			final long b = System.currentTimeMillis();
			assertThrows(Database.DatabaseException.class, () -> Database.count("SELECT 1"));
			assertTrue(System.currentTimeMillis() - b < 300, "wartete trotz Störung");
		}

		proxy.wiederherstellen();
		final long ende = System.currentTimeMillis() + 20_000;
		boolean wieder = false;
		while (!wieder && System.currentTimeMillis() < ende) {
			try {
				wieder = Database.count("SELECT 1") == 1;
			} catch (final Database.DatabaseException noch) {
				Thread.sleep(200);
			}
		}
		assertTrue(wieder);
		assertFalse(Database.gestoert());
		assertEquals(1, wiederkehr.get(), "die Angemeldeten erfahren genau einmal von der Wiederkehr");
	}

	@Test
	@Order(2)
	@DisplayName("Voller Pool ist keine Störung: niemand wird abgewiesen, der nicht selbst gewartet hat")
	void vollerPoolIstKeineStoerung() throws Exception {
		final List<Connection> belegt = new ArrayList<>();
		try {
			for (int i = 0; i < 6; i++) {
				belegt.add(Database.getConnection());
			}
			final SQLException e = assertThrows(SQLException.class, Database::getConnection);
			assertTrue(e instanceof SQLTransientConnectionException);
			assertFalse(Database.gestoert(), "ein voller Pool schaltete den Störungsschalter");
		} finally {
			for (final Connection c : belegt) {
				c.close();
			}
		}
		assertEquals(1, Database.count("SELECT 1"));
	}

	@Test
	@Order(3)
	@DisplayName("Verbindungsfehler erkennen: kein Platz im Pool, abgerissene Verbindung (08…), nicht aber SQL-Fehler")
	void verbindungsfehlerErkennen() {
		assertTrue(Database.verbindungsfehler(new Database.DatabaseException("x",
				new SQLTransientConnectionException("weg"))));
		assertTrue(Database.verbindungsfehler(new Database.DatabaseException("x",
				new SQLException("I/O error", "08006"))));
		assertFalse(Database.verbindungsfehler(new Database.DatabaseException("x",
				new SQLException("duplicate key", "23505"))));
		assertFalse(Database.verbindungsfehler(new RuntimeException("irgendwas")));
	}
}
