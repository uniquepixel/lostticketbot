package util;

import java.util.function.Consumer;

/**
 * Startet die Arbeit nach einer Quittung ({@code deferReply}/{@code deferEdit})
 * in einem eigenen Thread — und sorgt dafür, dass der Klickende in JEDEM Fall
 * eine Antwort bekommt.
 *
 * Anlass (Review 09.12.2026): die Arbeitsthreads fingen nur
 * {@code RuntimeException}, und auch das nur um den Kern herum. Ein
 * Datenbankfehler beim ersten {@code TicketDao.byId} oder ein {@code Error}
 * (etwa {@code NoClassDefFoundError} nach einem Jar-Tausch) beendete den
 * Thread still; der Nutzer sah für immer „denkt nach …“ — von außen nicht von
 * einem hängenden Bot zu unterscheiden. Genau das, wovor die Doku warnt:
 * {@code catch (Exception)} fängt keinen {@code Error}.
 */
public final class Hintergrund {

	/** Was der Klickende liest, wenn etwas Unerwartetes passiert ist. */
	public static final String FEHLERTEXT = "Da ist etwas schiefgegangen. Bitte versuch es gleich noch einmal "
			+ "oder gib der Orga Bescheid.";

	private Hintergrund() {
	}

	/**
	 * @param name          Threadname (steht im Journal)
	 * @param fehlerMelden  schreibt dem Klickenden den Fehlertext (z. B. über den Hook)
	 * @param arbeit        die eigentliche Arbeit
	 */
	public static Thread starte(String name, Consumer<String> fehlerMelden, Runnable arbeit) {
		final Thread t = new Thread(() -> ausfuehren(name, fehlerMelden, arbeit), name);
		t.start();
		return t;
	}

	/** Dasselbe ohne Thread — für Tests und für Aufrufer, die schon in einem eigenen Thread sind. */
	public static void ausfuehren(String name, Consumer<String> fehlerMelden, Runnable arbeit) {
		try {
			arbeit.run();
		} catch (final Throwable e) {
			System.err.println("Unerwarteter Fehler in " + name + ": " + e);
			try {
				fehlerMelden.accept(FEHLERTEXT);
			} catch (final Throwable egal) {
				// Die Antwort selbst ist gescheitert — mehr als loggen geht nicht.
				System.err.println("… und die Fehlermeldung an den Nutzer ging auch nicht raus: " + egal);
			}
			if (e instanceof VirtualMachineError) {
				// Speicher alle o. ä.: nicht verschlucken.
				throw (VirtualMachineError) e;
			}
		}
	}
}
