package robust;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Ein eigenes Postgres-Schema je Testlauf, damit Last- und Stoertests weder
 * die Produktivtabellen beruehren noch vom laufenden Produktivbot gesehen
 * werden (der liest nur {@code public}).
 *
 * Wird am Ende samt Inhalt entfernt.
 */
public final class WegwerfSchema implements AutoCloseable {

	private final String name;
	private final String basisUrl;
	private final String user;
	private final String passwort;

	public WegwerfSchema(String basisUrl, String user, String passwort) throws SQLException {
		this.basisUrl = basisUrl;
		this.user = user;
		this.passwort = passwort;
		this.name = "tbrobust_" + System.currentTimeMillis();
		try (Connection c = DriverManager.getConnection(basisUrl, user, passwort);
				Statement s = c.createStatement()) {
			s.execute("CREATE SCHEMA " + name);
		}
	}

	public String name() {
		return name;
	}

	/** JDBC-Adresse, die ueber {@code port} (etwa den Stoer-Proxy) in dieses Schema fuehrt. */
	public String urlUeber(int port) {
		final String ohneParameter = basisUrl.contains("?") ? basisUrl.substring(0, basisUrl.indexOf('?')) : basisUrl;
		final String rest = ohneParameter.substring("jdbc:postgresql://".length());
		final String datenbank = rest.substring(rest.indexOf('/') + 1);
		return "jdbc:postgresql://127.0.0.1:" + port + "/" + datenbank + "?currentSchema=" + name;
	}

	/** Host und Port der echten Datenbank aus der Basis-Adresse. */
	public static String[] hostUndPort(String basisUrl) {
		final String rest = basisUrl.substring("jdbc:postgresql://".length());
		final String hostPort = rest.substring(0, rest.indexOf('/'));
		final int doppelpunkt = hostPort.lastIndexOf(':');
		return doppelpunkt < 0 ? new String[] { hostPort, "5432" }
				: new String[] { hostPort.substring(0, doppelpunkt), hostPort.substring(doppelpunkt + 1) };
	}

	@Override
	public void close() throws SQLException {
		try (Connection c = DriverManager.getConnection(basisUrl, user, passwort);
				Statement s = c.createStatement()) {
			s.execute("DROP SCHEMA IF EXISTS " + name + " CASCADE");
		}
	}
}
