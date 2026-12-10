package db;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Zugang zur Datenbank.
 *
 * Anders als die übrigen LOST-Bots wird hier nicht eine einzige statische
 * Verbindung geteilt, sondern ein kleiner Pool benutzt — der Transcript-
 * Recorder schreibt bei jeder Nachricht mit und würde eine geteilte Verbindung
 * dauerhaft belegen.
 *
 * Fehler werden bewusst NICHT verschluckt. Ein stiller Schreibfehler im
 * Transcript fällt sonst erst auf, wenn jemand ein Ticket nachlesen will und es
 * halb leer ist.
 */
public final class Database {

	private static HikariDataSource dataSource;

	private Database() {
	}

	public static void init(String url, String user, String password) {
		final HikariConfig config = new HikariConfig();
		config.setJdbcUrl(url);
		config.setUsername(user);
		config.setPassword(password);
		config.setPoolName("ticketbot");
		// Klein halten: der Bot ist kein Webserver, und Postgres teilt sich die
		// Maschine mit mehreren anderen Diensten.
		config.setMaximumPoolSize(6);
		config.setMinimumIdle(1);
		config.setConnectionTimeout(10_000);
		config.setValidationTimeout(5_000);
		config.setKeepaliveTime(60_000);
		// Bricht hängende Socket-Reads ab, statt einen Thread ewig zu blockieren.
		config.addDataSourceProperty("socketTimeout", "30");
		config.addDataSourceProperty("connectTimeout", "10");
		config.addDataSourceProperty("tcpKeepAlive", "true");
		dataSource = new HikariDataSource(config);
		gestoertSeit = 0L;
		naechsterVersuch = 0L;
		PROBE.set(false);
	}

	public static void shutdown() {
		if (dataSource != null && !dataSource.isClosed()) {
			dataSource.close();
		}
	}

	public static Connection getConnection() throws SQLException {
		final HikariDataSource ds = dataSource;
		if (ds == null) {
			throw new IllegalStateException("Database.init() wurde nicht aufgerufen.");
		}
		// Störungsschalter (Lauf tbrobust, 10.12.2026): ist die Datenbank
		// gerade nicht erreichbar, wartet nicht jeder Aufrufer erneut die vollen
		// zehn Sekunden auf eine Verbindung. Gemessen: zwölf Nachrichten bei
		// getrennter Datenbank hielten den Gateway-Thread zwei Minuten fest,
		// Discord kappte die Sitzung ("Missed 2 heartbeats"). Jetzt versucht es
		// je Pause genau ein Aufrufer; alle anderen scheitern sofort.
		final boolean probe;
		if (gestoertSeit != 0L) {
			if (UHR.getAsLong() < naechsterVersuch || !PROBE.compareAndSet(false, true)) {
				throw new SQLTransientConnectionException("Datenbank seit "
						+ ((UHR.getAsLong() - gestoertSeit) / 1000) + " s nicht erreichbar — Abfrage nicht versucht");
			}
			probe = true;
		} else {
			probe = false;
		}
		try {
			final Connection c = ds.getConnection();
			wiederErreichbar();
			return c;
		} catch (final SQLTransientConnectionException e) {
			// Ohne Ursache ist es ein voller Pool (alle Verbindungen belegt),
			// keine Störung der Datenbank.
			if (e.getCause() != null) {
				nichtErreichbar(e);
			}
			throw e;
		} finally {
			if (probe) {
				PROBE.set(false);
			}
		}
	}

	// -----------------------------------------------------------------------
	// Störungsschalter
	// -----------------------------------------------------------------------

	/** So lange scheitern Abfragen nach einem Fehlversuch sofort. */
	static final long STOERUNG_PAUSE_MS = 3_000L;

	static java.util.function.LongSupplier UHR = System::currentTimeMillis;

	private static volatile long gestoertSeit;
	private static volatile long naechsterVersuch;
	private static final java.util.concurrent.atomic.AtomicBoolean PROBE =
			new java.util.concurrent.atomic.AtomicBoolean();
	private static final List<Runnable> BEI_WIEDERKEHR = new java.util.concurrent.CopyOnWriteArrayList<>();

	private static synchronized void nichtErreichbar(SQLException e) {
		final long jetzt = UHR.getAsLong();
		if (gestoertSeit == 0L) {
			gestoertSeit = jetzt;
			System.err.println("Datenbank nicht erreichbar: " + e.getMessage()
					+ " — Abfragen scheitern jetzt sofort, je " + (STOERUNG_PAUSE_MS / 1000)
					+ " s gibt es einen neuen Versuch.");
		}
		naechsterVersuch = jetzt + STOERUNG_PAUSE_MS;
	}

	private static void wiederErreichbar() {
		if (gestoertSeit == 0L) {
			return;
		}
		final long seit;
		synchronized (Database.class) {
			if (gestoertSeit == 0L) {
				return;
			}
			seit = gestoertSeit;
			gestoertSeit = 0L;
		}
		System.out.println("Datenbank wieder erreichbar (nach " + ((UHR.getAsLong() - seit) / 1000) + " s).");
		for (final Runnable r : BEI_WIEDERKEHR) {
			try {
				r.run();
			} catch (final RuntimeException ex) {
				System.err.println("Nach der Datenbank-Störung: " + ex);
			}
		}
	}

	/**
	 * Ein Fehler der Verbindung, nicht der Abfrage: keine Verbindung zu
	 * bekommen, oder eine bestehende ist abgerissen (SQLSTATE-Klasse 08).
	 * Solche Schritte darf man wiederholen, wenn sie idempotent sind.
	 */
	public static boolean verbindungsfehler(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof SQLTransientConnectionException) {
				return true;
			}
			if (t instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
				return true;
			}
		}
		return false;
	}

	/** Ist die Datenbank gerade als gestört vermerkt? */
	public static boolean gestoert() {
		return gestoertSeit != 0L;
	}

	/**
	 * Läuft, sobald die Datenbank nach einer Störung wieder antwortet — im
	 * Thread des Aufrufers, der es gemerkt hat; also kurz halten (Arbeit
	 * abgeben).
	 */
	public static void beiWiederkehr(Runnable r) {
		BEI_WIEDERKEHR.add(r);
	}

	/** Nur für Tests. */
	static void stoerungZuruecksetzen() {
		gestoertSeit = 0L;
		naechsterVersuch = 0L;
		PROBE.set(false);
		UHR = System::currentTimeMillis;
	}

	/**
	 * Legt fehlende Tabellen an. schema.sql ist durchgehend mit
	 * {@code CREATE TABLE IF NOT EXISTS} geschrieben und darf deshalb bei jedem
	 * Start laufen.
	 */
	public static void applySchema() {
		final String sql = readResource("/schema.sql");
		try (Connection conn = getConnection(); Statement stmt = conn.createStatement()) {
			stmt.execute(sql);
			System.out.println("Schema geprüft und aktuell.");
		} catch (final SQLException e) {
			throw new DatabaseException("Schema konnte nicht angewendet werden", e);
		}
	}

	private static String readResource(String path) {
		try (InputStream in = Database.class.getResourceAsStream(path)) {
			if (in == null) {
				throw new DatabaseException("Ressource fehlt im Jar: " + path, null);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (final IOException e) {
			throw new DatabaseException("Ressource nicht lesbar: " + path, e);
		}
	}

	// -----------------------------------------------------------------------
	// Abfragen
	// -----------------------------------------------------------------------

	@FunctionalInterface
	public interface RowMapper<T> {
		T map(ResultSet rs) throws SQLException;
	}

	public static int update(String sql, Object... params) {
		try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
			bind(ps, params);
			return ps.executeUpdate();
		} catch (final SQLException e) {
			throw new DatabaseException("Update fehlgeschlagen: " + sql, e);
		}
	}

	/** Führt ein INSERT aus und gibt die erzeugte BIGSERIAL-id zurück. */
	public static long insert(String sql, Object... params) {
		try (Connection conn = getConnection();
				PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
			bind(ps, params);
			ps.executeUpdate();
			try (ResultSet keys = ps.getGeneratedKeys()) {
				if (keys.next()) {
					return keys.getLong(1);
				}
			}
			throw new DatabaseException("INSERT lieferte keine id: " + sql, null);
		} catch (final SQLException e) {
			throw new DatabaseException("Insert fehlgeschlagen: " + sql, e);
		}
	}

	/**
	 * Wie {@link #insert}, aber vertraeglich mit {@code ON CONFLICT DO NOTHING}:
	 * wurde nichts eingefuegt, kommt 0 zurueck statt einer Ausnahme.
	 */
	public static long insertIgnoringConflict(String sql, Object... params) {
		try (Connection conn = getConnection();
				PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
			bind(ps, params);
			ps.executeUpdate();
			try (ResultSet keys = ps.getGeneratedKeys()) {
				return keys.next() ? keys.getLong(1) : 0L;
			}
		} catch (final SQLException e) {
			throw new DatabaseException("Insert fehlgeschlagen: " + sql, e);
		}
	}

	public static <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
		final List<T> out = new ArrayList<>();
		try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
			bind(ps, params);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					out.add(mapper.map(rs));
				}
			}
		} catch (final SQLException e) {
			throw new DatabaseException("Abfrage fehlgeschlagen: " + sql, e);
		}
		return out;
	}

	public static <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
		final List<T> rows = query(sql, mapper, params);
		return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
	}

	public static int count(String sql, Object... params) {
		return queryOne(sql, rs -> rs.getInt(1), params).orElse(0);
	}

	private static void bind(PreparedStatement ps, Object... params) throws SQLException {
		for (int i = 0; i < params.length; i++) {
			ps.setObject(i + 1, params[i]);
		}
	}

	/** Signalisiert einen Datenbankfehler, statt ihn zu verschlucken. */
	public static class DatabaseException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public DatabaseException(String message, Throwable cause) {
			super(message, cause);
		}
	}
}
