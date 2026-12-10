package lostticketbot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import net.dv8tion.jda.api.events.GenericEvent;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;

/**
 * Wirft ein Listener, bevor er eine Interaktion quittiert hat, bekommt der
 * Klickende trotzdem eine Antwort (Lauf tbrobust, 10.12.2026) — vorher sah er
 * Discords "Die Anwendung reagiert nicht".
 */
class SichereEreignisseTest {

	/** Eine Interaktion als Attrappe: zeichnet Antworten auf, merkt sich die Quittung. */
	private static GenericEvent interaktion(List<String> protokoll, AtomicBoolean quittiert) {
		final Object[] aktion = new Object[1];
		aktion[0] = Proxy.newProxyInstance(SichereEreignisseTest.class.getClassLoader(),
				new Class<?>[] { net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction.class },
				(p, m, a) -> switch (m.getName()) {
					case "queue" -> {
						quittiert.set(true);
						protokoll.add("antwort");
						yield null;
					}
					case "setEphemeral" -> {
						protokoll.add("nur-für-dich=" + a[0]);
						yield aktion[0];
					}
					default -> aktion[0];
				});
		return (GenericEvent) Proxy.newProxyInstance(SichereEreignisseTest.class.getClassLoader(),
				new Class<?>[] { GenericEvent.class, IReplyCallback.class },
				(p, m, a) -> switch (m.getName()) {
					case "isAcknowledged" -> quittiert.get();
					case "replyEmbeds" -> {
						protokoll.add("replyEmbeds");
						yield aktion[0];
					}
					case "toString" -> "Interaktion";
					case "hashCode" -> 1;
					case "equals" -> p == a[0];
					default -> null;
				});
	}

	@Test
	@DisplayName("Listener wirft vor der Quittung: der Klickende bekommt den Fehlersatz, nur für sich")
	void wirftVorQuittung() {
		final List<String> protokoll = new CopyOnWriteArrayList<>();
		final AtomicBoolean quittiert = new AtomicBoolean();
		final SichereEreignisse em = new SichereEreignisse();
		final List<String> danach = new CopyOnWriteArrayList<>();
		em.register((EventListener) e -> {
			throw new IllegalStateException("Datenbank weg");
		});
		em.register((EventListener) e -> danach.add("zweiter Listener lief"));

		em.handle(interaktion(protokoll, quittiert));

		assertEquals(List.of("replyEmbeds", "nur-für-dich=true", "antwort"), protokoll);
		assertEquals(List.of("zweiter Listener lief"), danach, "ein Fehler darf die übrigen Listener nicht kosten");
	}

	@Test
	@DisplayName("Listener hat schon geantwortet und wirft danach: keine zweite Antwort")
	void wirftNachQuittung() {
		final List<String> protokoll = new CopyOnWriteArrayList<>();
		final AtomicBoolean quittiert = new AtomicBoolean();
		final SichereEreignisse em = new SichereEreignisse();
		em.register((EventListener) e -> {
			quittiert.set(true);
			throw new IllegalStateException("nach der Antwort");
		});
		em.handle(interaktion(protokoll, quittiert));
		assertTrue(protokoll.isEmpty(), protokoll.toString());
	}

	@Test
	@DisplayName("Auch ein Error (nicht nur Exception) bekommt eine Antwort und geht dann weiter nach oben")
	void errorBekommtAntwort() {
		final List<String> protokoll = new CopyOnWriteArrayList<>();
		final AtomicBoolean quittiert = new AtomicBoolean();
		final SichereEreignisse em = new SichereEreignisse();
		em.register((EventListener) e -> {
			throw new NoClassDefFoundError("nach Jar-Tausch");
		});
		em.handle(interaktion(protokoll, quittiert));
		assertTrue(protokoll.contains("antwort"));
		em.register((EventListener) e -> {
			throw new OutOfMemoryError("voll");
		});
		boolean geworfen = false;
		try {
			em.handle(interaktion(protokoll, new AtomicBoolean()));
		} catch (final OutOfMemoryError e) {
			geworfen = true;
		}
		assertTrue(geworfen, "Speicher voll darf nicht verschluckt werden");
	}

	@Test
	@DisplayName("Ein früherer Listener wirft, ein späterer antwortet richtig: keine vorgezogene Fehlerantwort")
	void spaetererListenerAntwortet() {
		final List<String> protokoll = new CopyOnWriteArrayList<>();
		final AtomicBoolean quittiert = new AtomicBoolean();
		final SichereEreignisse em = new SichereEreignisse();
		em.register((EventListener) e -> {
			throw new IllegalStateException("fremder Listener");
		});
		em.register((EventListener) e -> {
			quittiert.set(true);
			protokoll.add("richtige Antwort");
		});
		em.handle(interaktion(protokoll, quittiert));
		assertEquals(List.of("richtige Antwort"), protokoll);
	}
}
