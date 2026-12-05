package ticket;

import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;

/**
 * Gemeinsame JDA-Attrappen für Tests der Knopf-Logik, gebaut aus
 * {@link Proxy} (kein Mockito in der pom).
 *
 * Grundgedanke: jede Attrappe schreibt jeden Aufruf in ein {@link Protokoll}
 * ("ziel.methode(argumente)"). Methoden, die ein JDA-Aufruf-Kette zurückgibt
 * ({@code kanal.delete().reason(..).complete()}), liefern wieder eine
 * Attrappe, die weiterprotokolliert — so lässt sich an der Reihenfolge der
 * Zeilen prüfen, was der Bot wann getan hat, ohne echtes Discord.
 *
 * Die Ereignisklasse selbst ist keine Schnittstelle; sie wird echt gebaut und
 * leitet an eine {@link ButtonInteraction}-Attrappe weiter.
 */
final class Attrappen {

	private Attrappen() {
	}

	/** Aufzeichnung aller Aufrufe samt Steuerung von Fehlern und Quittungen. */
	static final class Protokoll {
		private final List<String> zeilen = new CopyOnWriteArrayList<>();
		/** Ziele (z. B. "kanal.delete"), deren complete()/queue() eine Ausnahme wirft. */
		final Set<String> scheitern = java.util.concurrent.ConcurrentHashMap.newKeySet();
		/** Rückgabewert, den queue(consumer)/complete() je Ziel liefert (z. B. der Hook). */
		final Map<String, Object> ergebnisse = new HashMap<>();
		/** Hält die Quittungs-Rückrufe (deferReply/deferEdit) an, bis der Test sie freigibt. */
		volatile boolean quittungenHalten;
		private final List<Runnable> gehalten = new CopyOnWriteArrayList<>();

		void add(String zeile) {
			zeilen.add(zeile);
		}

		List<String> alle() {
			return List.copyOf(zeilen);
		}

		/** Position der ersten Zeile, die den Text enthält, sonst -1. */
		int index(String teil) {
			final List<String> kopie = alle();
			for (int i = 0; i < kopie.size(); i++) {
				if (kopie.get(i).contains(teil)) {
					return i;
				}
			}
			return -1;
		}

		boolean enthaelt(String teil) {
			return index(teil) >= 0;
		}

		void freigeben() {
			quittungenHalten = false;
			final List<Runnable> kopie = new ArrayList<>(gehalten);
			gehalten.clear();
			kopie.forEach(Runnable::run);
		}

		/** Wartet (die Knopf-Arbeit läuft in einem eigenen Thread), bis die Bedingung gilt. */
		boolean warteBis(Supplier<Boolean> bedingung) {
			final long ende = System.currentTimeMillis() + 8000;
			while (System.currentTimeMillis() < ende) {
				if (bedingung.get()) {
					return true;
				}
				try {
					Thread.sleep(25);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
			return bedingung.get();
		}

		/** Wartet auf die Zeile und dann, bis das Protokoll kurz still steht (der Thread schreibt weiter). */
		boolean warteAuf(String teil) {
			if (!warteBis(() -> enthaelt(teil))) {
				return false;
			}
			int groesse;
			do {
				groesse = zeilen.size();
				try {
					Thread.sleep(80);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
					return true;
				}
			} while (groesse != zeilen.size());
			return true;
		}

		/** Kurz abwarten, damit ein (fälschlich) nachlaufender Thread sichtbar würde. */
		void beruhigen() {
			try {
				Thread.sleep(300);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		@Override
		public String toString() {
			return String.join("\n", zeilen);
		}
	}

	/**
	 * Allgemeine Attrappe: Methoden aus {@code fest} antworten wie vorgegeben,
	 * alles andere wird protokolliert und liefert eine Kettenattrappe bzw.
	 * einen Leerwert.
	 */
	@SuppressWarnings("unchecked")
	static <T> T attrappe(Class<T> typ, String ziel, Protokoll p, Map<String, Function<Object[], Object>> fest) {
		final Object[] selbst = new Object[1];
		selbst[0] = Proxy.newProxyInstance(typ.getClassLoader(), new Class<?>[] { typ }, (proxy, m, args) -> {
			final Object[] a = args == null ? new Object[0] : args;
			final String name = m.getName();
			if (m.getDeclaringClass() == Object.class) {
				return switch (name) {
					case "toString" -> ziel;
					case "hashCode" -> System.identityHashCode(proxy);
					case "equals" -> proxy == a[0];
					default -> null;
				};
			}
			final Function<Object[], Object> f = fest.get(name);
			if (f != null) {
				return f.apply(a);
			}
			p.add(ziel + "." + name + "(" + formatiere(a) + ")");
			if (name.equals("queue") || name.equals("complete")) {
				if (p.scheitern.contains(ziel)) {
					final RuntimeException fehler = new RuntimeException("Discord gescheitert: " + ziel);
					if (name.equals("queue") && a.length == 2 && a[1] != null) {
						((Consumer<Throwable>) a[1]).accept(fehler);
						return null;
					}
					throw fehler;
				}
				final Object ergebnis = p.ergebnisse.get(ziel);
				if (name.equals("queue") && a.length >= 1 && a[0] instanceof Consumer && ergebnis != null) {
					final Consumer<Object> erfolg = (Consumer<Object>) a[0];
					if (p.quittungenHalten) {
						p.gehalten.add(() -> erfolg.accept(ergebnis));
					} else {
						erfolg.accept(ergebnis);
					}
					return null;
				}
				return name.equals("complete") ? ergebnis : null;
			}
			final Class<?> rt = m.getReturnType();
			if (rt == void.class) {
				return null;
			}
			if (rt.isPrimitive()) {
				return rt == boolean.class ? (Object) false : rt == long.class ? (Object) 0L
						: rt == int.class ? (Object) 0 : rt == double.class ? (Object) 0d : (Object) (byte) 0;
			}
			if (rt.isInstance(proxy)) {
				return proxy;
			}
			if (List.class.isAssignableFrom(rt)) {
				return List.of();
			}
			if (rt.isInterface()) {
				return attrappe(rt, ziel + "." + name, p, Map.of());
			}
			return null;
		});
		return (T) selbst[0];
	}

	static String formatiere(Object[] args) {
		final List<String> teile = new ArrayList<>();
		for (final Object o : args) {
			teile.add(formatiere(o));
		}
		return String.join(", ", teile);
	}

	private static String formatiere(Object o) {
		if (o == null) {
			return "null";
		}
		if (o instanceof MessageEmbed e) {
			return "Embed[" + e.getTitle() + " | " + e.getDescription() + "]";
		}
		if (o instanceof Collection<?> c) {
			final List<String> t = new ArrayList<>();
			c.forEach(x -> t.add(formatiere(x)));
			return t.toString();
		}
		if (o.getClass().isArray()) {
			final List<String> t = new ArrayList<>();
			for (int i = 0; i < Array.getLength(o); i++) {
				t.add(formatiere(Array.get(o, i)));
			}
			return t.toString();
		}
		return String.valueOf(o);
	}

	// -----------------------------------------------------------------------
	// Entitäten
	// -----------------------------------------------------------------------

	static TextChannel kanal(Protokoll p, String ziel, String id, String name) {
		return attrappe(TextChannel.class, ziel, p, Map.of(
				"getId", a -> id,
				"getName", a -> name,
				"getAsMention", a -> "<#" + id + ">"));
	}

	/** Server mit den angegebenen Kanälen (Schlüssel = Kanal-ID); Mitglieder kennt er nicht. */
	static Guild guild(Protokoll p, String id, Map<String, TextChannel> kanaele) {
		return attrappe(Guild.class, "guild", p, Map.of(
				"getId", a -> id,
				"getName", a -> "Testserver",
				"getTextChannelById", a -> kanaele.get(String.valueOf(a[0])),
				"getMemberById", a -> null));
	}

	static Member mitglied(Protokoll p, String id, List<String> rollenIds, Set<Permission> rechte) {
		final List<Role> rollen = rollenIds.stream().map(r -> attrappe(Role.class, "rolle", p,
				Map.<String, Function<Object[], Object>>of("getId", a -> r))).toList();
		final User nutzer = attrappe(User.class, "nutzer", p, Map.of(
				"getId", a -> id,
				"getName", a -> "nutzer-" + id,
				"getAsMention", a -> "<@" + id + ">"));
		return attrappe(Member.class, "mitglied", p, Map.of(
				"getId", a -> id,
				"getUser", a -> nutzer,
				"getAsMention", a -> "<@" + id + ">",
				"isOwner", a -> false,
				"getRoles", a -> rollen,
				"hasPermission", a -> rechte.containsAll(Arrays.asList((Permission[]) a[0]))));
	}

	/**
	 * Knopfdruck. {@code guild}/{@code member} dürfen null sein (Druck aus einer
	 * DM). Quittungen (deferReply/deferEdit) liefern den Hook, der unter dem
	 * Ziel "hook" protokolliert.
	 */
	static ButtonInteractionEvent knopf(Protokoll p, String komponentenId, Guild guild, Member member) {
		final InteractionHook hook = attrappe(InteractionHook.class, "hook", p, Map.of());
		p.ergebnisse.put("ereignis.deferReply", hook);
		p.ergebnisse.put("ereignis.deferEdit", hook);
		final ButtonInteraction interaktion = attrappe(ButtonInteraction.class, "ereignis", p, Map.of(
				"getComponentId", a -> komponentenId,
				"getGuild", a -> guild,
				"getMember", a -> member,
				"getUser", a -> member == null ? null : member.getUser(),
				"getHook", a -> hook,
				"getMessage", a -> attrappe(net.dv8tion.jda.api.entities.Message.class, "nachricht", p, Map.of())));
		return new ButtonInteractionEvent(null, 1L, interaktion);
	}
}
