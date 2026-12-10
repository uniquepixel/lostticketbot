package robust;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Ein TCP-Zwischenstueck zwischen Bot und Postgres, das sich stoeren laesst.
 *
 * Damit laesst sich im Test nachstellen, was im Betrieb passiert, wenn die
 * Datenbank kurz weg ist — ohne die echte Datenbank anzufassen:
 * <ul>
 * <li>{@link #trennen()}: alle offenen Verbindungen reissen ab, neue werden
 * sofort wieder geschlossen (wie ein Postgres-Neustart),</li>
 * <li>{@link #einfrieren()}: nichts kommt mehr durch, aber nichts bricht ab
 * (wie ein haengendes Netz oder eine volle Platte),</li>
 * <li>{@link #wiederherstellen()}: alles laeuft wieder.</li>
 * </ul>
 * Hoert nur auf 127.0.0.1.
 */
public final class StoerProxy implements AutoCloseable {

	private enum Zustand {
		DURCH, GETRENNT, EINGEFROREN
	}

	private final ServerSocket server;
	private final String zielHost;
	private final int zielPort;
	private final List<Socket> offen = new CopyOnWriteArrayList<>();
	private volatile Zustand zustand = Zustand.DURCH;
	private volatile boolean laeuft = true;

	public StoerProxy(String zielHost, int zielPort) throws IOException {
		this.zielHost = zielHost;
		this.zielPort = zielPort;
		server = new ServerSocket();
		server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
		final Thread t = new Thread(this::annehmen, "stoer-proxy");
		t.setDaemon(true);
		t.start();
	}

	public int port() {
		return server.getLocalPort();
	}

	public void trennen() {
		zustand = Zustand.GETRENNT;
		for (final Socket s : offen) {
			schliessen(s);
		}
		offen.clear();
	}

	public void einfrieren() {
		zustand = Zustand.EINGEFROREN;
	}

	public void wiederherstellen() {
		zustand = Zustand.DURCH;
		synchronized (this) {
			notifyAll();
		}
	}

	private void annehmen() {
		while (laeuft) {
			final Socket client;
			try {
				client = server.accept();
			} catch (final IOException e) {
				return;
			}
			if (zustand == Zustand.GETRENNT) {
				schliessen(client);
				continue;
			}
			try {
				final Socket ziel = new Socket(zielHost, zielPort);
				offen.add(client);
				offen.add(ziel);
				pumpe(client, ziel);
				pumpe(ziel, client);
			} catch (final IOException e) {
				schliessen(client);
			}
		}
	}

	private void pumpe(Socket von, Socket nach) {
		final Thread t = new Thread(() -> {
			final byte[] puffer = new byte[16384];
			try (InputStream in = von.getInputStream(); OutputStream out = nach.getOutputStream()) {
				int n;
				while ((n = in.read(puffer)) >= 0) {
					warteSolangeEingefroren();
					if (zustand == Zustand.GETRENNT) {
						break;
					}
					out.write(puffer, 0, n);
					out.flush();
				}
			} catch (final IOException | InterruptedException e) {
				// Verbindung weg — das ist hier der Normalfall.
			} finally {
				schliessen(von);
				schliessen(nach);
			}
		}, "stoer-proxy-pumpe");
		t.setDaemon(true);
		t.start();
	}

	private synchronized void warteSolangeEingefroren() throws InterruptedException {
		while (zustand == Zustand.EINGEFROREN && laeuft) {
			wait(200);
		}
	}

	private static void schliessen(Socket s) {
		try {
			s.close();
		} catch (final IOException e) {
			// egal
		}
	}

	@Override
	public void close() {
		laeuft = false;
		try {
			server.close();
		} catch (final IOException e) {
			// egal
		}
		trennen();
	}
}
