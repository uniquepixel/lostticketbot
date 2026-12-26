package verify;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Höchstens {@link #MAX} Verifizierungsversuche je Person in {@link #FENSTER_MS}
 * (Auftrag: 5 in 10 min). Nur im Speicher – nach einem Neustart beginnt die Zählung
 * neu; dahinter bremst der LOST Manager zusätzlich (10 in 10 min).
 */
public final class Versuchsbremse {

	public static final int MAX = 5;
	public static final long FENSTER_MS = 10 * 60_000L;

	private final LongSupplier uhr;
	private final Map<String, Deque<Long>> versuche = new ConcurrentHashMap<>();

	public Versuchsbremse() {
		this(System::currentTimeMillis);
	}

	public Versuchsbremse(LongSupplier uhr) {
		this.uhr = uhr;
	}

	/** Zählt einen Versuch. 0 = erlaubt, sonst Sekunden bis zum nächsten freien Versuch. */
	public long versuch(String userId) {
		final Deque<Long> d = versuche.computeIfAbsent(userId, k -> new ArrayDeque<>());
		synchronized (d) {
			final long w = warten(d);
			if (w > 0) {
				return w;
			}
			d.addLast(uhr.getAsLong());
			return 0;
		}
	}

	/** Wie {@link #versuch}, zählt aber nicht mit (vor dem Formular). */
	public long wartezeit(String userId) {
		final Deque<Long> d = versuche.get(userId);
		if (d == null) {
			return 0;
		}
		synchronized (d) {
			return warten(d);
		}
	}

	private long warten(Deque<Long> d) {
		final long jetzt = uhr.getAsLong();
		while (!d.isEmpty() && jetzt - d.peekFirst() >= FENSTER_MS) {
			d.pollFirst();
		}
		if (d.size() < MAX) {
			return 0;
		}
		return Math.max(1, (d.peekFirst() + FENSTER_MS - jetzt + 999) / 1000);
	}
}
