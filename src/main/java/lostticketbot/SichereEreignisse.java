package lostticketbot;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.annotation.Nonnull;

import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.hooks.InterfacedEventManager;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import util.Hintergrund;
import util.MessageUtil;

/**
 * Verteilt die Discord-Ereignisse an die Listener — mit zwei Sicherungen, die
 * JDA von sich aus nicht hat (Lauf tbrobust, 10.12.2026).
 *
 * <ol>
 * <li><b>Eigener Faden statt Lesethread des Gateways</b> ({@link #faden()}).
 * JDA ruft die Listener sonst in genau dem Thread auf, der auch die
 * Herzschlag-Bestaetigungen von Discord liest. Gemessen: haengt ein Listener
 * (Datenbank weg, zehn Sekunden je Verbindungsversuch), bleibt nach zwei
 * Herzschlaegen die Bestaetigung aus, JDA haelt die Verbindung fuer tot und
 * baut sie neu auf — und das, waehrend sich die Ereignisse stauen. Ein
 * einziger Faden, damit die Reihenfolge der Ereignisse bleibt.</li>
 * <li><b>Jede Interaktion bekommt eine Antwort.</b> Wirft ein Listener, bevor
 * er die Interaktion quittiert hat, sah der Klickende bisher nur Discords
 * "Die Anwendung reagiert nicht" — von einem abgestuerzten Bot nicht zu
 * unterscheiden. Jetzt bekommt er denselben Satz wie bei einem Fehler im
 * Hintergrund ({@link Hintergrund#FEHLERTEXT}).</li>
 * </ol>
 */
public class SichereEreignisse extends InterfacedEventManager {

	/** Der Faden, in dem alle Listener laufen. */
	public static ExecutorService faden() {
		return Executors.newSingleThreadExecutor(r -> {
			final Thread t = new Thread(r, "jda-ereignisse");
			t.setDaemon(true);
			return t;
		});
	}

	@Override
	public void handle(@Nonnull GenericEvent event) {
		boolean gescheitert = false;
		VirtualMachineError schwer = null;
		for (final Object listener : getRegisteredListeners()) {
			try {
				((EventListener) listener).onEvent(event);
			} catch (final Throwable e) {
				System.err.println("Fehler in " + listener.getClass().getSimpleName() + " bei "
						+ event.getClass().getSimpleName() + ": " + e);
				gescheitert = true;
				if (e instanceof VirtualMachineError v) {
					schwer = v;
					break;
				}
			}
		}
		// Erst nach allen Listenern: vielleicht beantwortet ein spaeterer die
		// Interaktion noch richtig.
		if (gescheitert) {
			antwortNachreichen(event);
		}
		if (schwer != null) {
			throw schwer;
		}
	}

	/** Hat noch niemand auf die Interaktion geantwortet, bekommt der Klickende wenigstens den Fehlersatz. */
	static void antwortNachreichen(GenericEvent event) {
		if (!(event instanceof IReplyCallback interaktion)) {
			return;
		}
		try {
			if (interaktion.isAcknowledged()) {
				return;
			}
			interaktion.replyEmbeds(MessageUtil.error(Hintergrund.FEHLERTEXT)).setEphemeral(true)
					.queue(ok -> {
					}, fehler -> System.err.println("… und die Fehlermeldung an den Nutzer ging auch nicht raus: "
							+ fehler.getMessage()));
		} catch (final RuntimeException e) {
			System.err.println("… und die Fehlermeldung an den Nutzer ging auch nicht raus: " + e);
		}
	}
}
