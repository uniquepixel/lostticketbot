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
import net.dv8tion.jda.api.entities.ISnowflake;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.AutoCompleteQuery;
import net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.utils.data.DataObject;
import gnu.trove.map.TLongObjectMap;
import gnu.trove.map.hash.TLongObjectHashMap;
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
public final class Attrappen {

	/** Als Ergebnis eintragen, wenn queue(erfolg) gelingen soll, aber nichts (null) liefert (RestAction<Void>). */
	public static final Object OHNE_WERT = new Object();

	private Attrappen() {
	}

	/** Aufzeichnung aller Aufrufe samt Steuerung von Fehlern und Quittungen. */
	public static final class Protokoll {
		private final List<String> zeilen = new CopyOnWriteArrayList<>();
		/** Ziele (z. B. "kanal.delete"), deren complete()/queue() eine Ausnahme wirft. */
		public final Set<String> scheitern = java.util.concurrent.ConcurrentHashMap.newKeySet();
		/** Rückgabewert, den queue(consumer)/complete() je Ziel liefert (z. B. der Hook). */
		public final Map<String, Object> ergebnisse = new HashMap<>();
		/** Hält die Quittungs-Rückrufe (deferReply/deferEdit) an, bis der Test sie freigibt. */
		public volatile boolean quittungenHalten;
		private final List<Runnable> gehalten = new CopyOnWriteArrayList<>();

		public void add(String zeile) {
			zeilen.add(zeile);
		}

		/** Leert die Aufzeichnung (die Attrappen schreiben weiter in dasselbe Protokoll) samt Steuerung. */
		public void leeren() {
			zeilen.clear();
			scheitern.clear();
			ergebnisse.clear();
			gehalten.clear();
			quittungenHalten = false;
		}

		public List<String> alle() {
			return List.copyOf(zeilen);
		}

		/** Position der ersten Zeile, die den Text enthält, sonst -1. */
		public int index(String teil) {
			final List<String> kopie = alle();
			for (int i = 0; i < kopie.size(); i++) {
				if (kopie.get(i).contains(teil)) {
					return i;
				}
			}
			return -1;
		}

		public boolean enthaelt(String teil) {
			return index(teil) >= 0;
		}

		public void freigeben() {
			quittungenHalten = false;
			final List<Runnable> kopie = new ArrayList<>(gehalten);
			gehalten.clear();
			kopie.forEach(Runnable::run);
		}

		/** Wartet (die Knopf-Arbeit läuft in einem eigenen Thread), bis die Bedingung gilt. */
		public boolean warteBis(Supplier<Boolean> bedingung) {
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
		public boolean warteAuf(String teil) {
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
		public void beruhigen() {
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
	public static <T> T attrappe(Class<T> typ, String ziel, Protokoll p, Map<String, Function<Object[], Object>> fest) {
		return typ.cast(attrappeMehrfach(new Class<?>[] { typ }, ziel, p, fest));
	}

	/**
	 * Wie {@link #attrappe}, aber für ein Objekt, das mehrere Schnittstellen
	 * zugleich erfüllt (z. B. ein Kanal, der {@code TextChannel} und
	 * {@code MessageChannelUnion} ist — so reicht JDA ihn aus Ereignissen heraus).
	 */
	public static Object attrappeMehrfach(Class<?>[] typen, String ziel, Protokoll p,
			Map<String, Function<Object[], Object>> fest) {
		final Object[] selbst = new Object[1];
		selbst[0] = Proxy.newProxyInstance(typen[0].getClassLoader(), typen, (proxy, m, args) -> {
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
			if (name.equals("submit") && java.util.concurrent.CompletableFuture.class.isAssignableFrom(m.getReturnType())) {
				// Wie complete(), nur als Zukunft (TicketService.mitFrist).
				if (p.scheitern.contains(ziel)) {
					return java.util.concurrent.CompletableFuture.failedFuture(
							new RuntimeException("Discord gescheitert: " + ziel));
				}
				final Object roh = p.ergebnisse.get(ziel);
				return java.util.concurrent.CompletableFuture.completedFuture(roh == OHNE_WERT ? null : roh);
			}
			if (name.equals("queue") || name.equals("complete")) {
				if (p.scheitern.contains(ziel)) {
					final RuntimeException fehler = new RuntimeException("Discord gescheitert: " + ziel);
					if (name.equals("queue") && a.length == 2 && a[1] != null) {
						((Consumer<Throwable>) a[1]).accept(fehler);
						return null;
					}
					throw fehler;
				}
				final Object roh = p.ergebnisse.get(ziel);
				final Object ergebnis = roh == OHNE_WERT ? null : roh;
				if (name.equals("queue") && a.length >= 1 && a[0] instanceof Consumer && roh != null) {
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
		return selbst[0];
	}

	public static String formatiere(Object[] args) {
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
			return "Embed[" + e.getTitle() + " | " + e.getDescription() + "]"
					+ ((e.getColorRaw() & 0xFFFFFF) == 0xC0392B ? "#FEHLER" : "");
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

	public static TextChannel kanal(Protokoll p, String ziel, String id, String name) {
		return attrappe(TextChannel.class, ziel, p, Map.of(
				"getId", a -> id,
				"getName", a -> name,
				"getAsMention", a -> "<#" + id + ">"));
	}

	/** Server mit den angegebenen Kanälen (Schlüssel = Kanal-ID); Mitglieder kennt er nicht. */
	public static Guild guild(Protokoll p, String id, Map<String, TextChannel> kanaele) {
		return attrappe(Guild.class, "guild", p, Map.of(
				"getId", a -> id,
				"getName", a -> "Testserver",
				"getTextChannelById", a -> kanaele.get(String.valueOf(a[0])),
				"getMemberById", a -> null));
	}

	public static Member mitglied(Protokoll p, String id, List<String> rollenIds, Set<Permission> rechte) {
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
	public static ButtonInteractionEvent knopf(Protokoll p, String komponentenId, Guild guild, Member member) {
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

	// -----------------------------------------------------------------------
	// Slash-Befehle
	// -----------------------------------------------------------------------

	/**
	 * Kanal, wie JDA ihn aus einem Slash-Ereignis (und aus einer Kanal-Option)
	 * herausreicht: zugleich {@link TextChannel}, {@link MessageChannelUnion} und
	 * {@link GuildChannelUnion}. Der Befehlscode castet und fragt per
	 * {@code instanceof} — mit einer reinen TextChannel-Attrappe ginge das nicht.
	 */
	public static TextChannel kanalUnion(Protokoll p, String ziel, String id, String name) {
		final Object[] selbst = new Object[1];
		selbst[0] = attrappeMehrfach(
				new Class<?>[] { TextChannel.class, MessageChannelUnion.class, GuildChannelUnion.class },
				ziel, p, Map.of(
						"getId", a -> id,
						"getIdLong", a -> Long.parseLong(id),
						"getName", a -> name,
						"getType", a -> ChannelType.TEXT,
						"asTextChannel", a -> selbst[0],
						"getAsMention", a -> "<#" + id + ">"));
		return (TextChannel) selbst[0];
	}

	/** Server mit Kanälen, Mitgliedern (Schlüssel = Nutzer-ID) und Rollen (Schlüssel = Rollen-ID). */
	public static Guild guildMit(Protokoll p, String id, Map<String, TextChannel> kanaele,
			Map<String, Member> mitglieder, Map<String, Role> rollen) {
		return attrappe(Guild.class, "guild", p, Map.of(
				"getId", a -> id,
				"getName", a -> "Testserver",
				"getTextChannelById", a -> kanaele.get(String.valueOf(a[0])),
				"getMemberById", a -> mitglieder.get(String.valueOf(a[0])),
				"getRoleById", a -> rollen.get(String.valueOf(a[0])),
				"getCategoryById", a -> null));
	}

	public static Role rolle(Protokoll p, String id, String name, boolean oeffentlich) {
		return attrappe(Role.class, "rolle", p, Map.of(
				"getId", a -> id,
				"getName", a -> name,
				"isPublicRole", a -> oeffentlich,
				"getAsMention", a -> "<@&" + id + ">"));
	}

	/**
	 * Eine Slash-Option, so wie JDA sie aus der Discord-Nutzlast baut (echtes
	 * {@link OptionMapping}). Für USER/ROLE/CHANNEL/MENTIONABLE ist {@code wert}
	 * die (Attrappen-)Entität mit numerischer ID, sonst String/Long/Boolean.
	 */
	public static OptionMapping option(String name, OptionType typ, Object wert) {
		final TLongObjectMap<Object> aufgeloest = new TLongObjectHashMap<>();
		final DataObject daten = DataObject.empty().put("name", name).put("type", typ.getKey());
		switch (typ) {
			case USER, ROLE, CHANNEL, MENTIONABLE -> {
				final String id = ((ISnowflake) wert).getId();
				aufgeloest.put(Long.parseLong(id), wert);
				daten.put("value", id);
			}
			default -> daten.put("value", wert);
		}
		return new OptionMapping(daten, aufgeloest, null, null);
	}

	/**
	 * Ein Slash-Befehl. {@code guild}/{@code member} dürfen null sein (Aufruf aus
	 * einer DM). Quittungen (deferReply) liefern den Hook, der unter "hook"
	 * protokolliert; Antworten stehen als "ereignis.deferReply…" im Protokoll.
	 */
	public static SlashCommandInteractionEvent slash(Protokoll p, String befehl, String unterbefehl,
			List<OptionMapping> optionen, Guild guild, Member member, TextChannel kanal) {
		final InteractionHook hook = attrappe(InteractionHook.class, "hook", p, Map.of());
		p.ergebnisse.put("ereignis.deferReply", hook);
		final Map<String, Function<Object[], Object>> fest = new HashMap<>();
		fest.put("getName", a -> befehl);
		fest.put("getSubcommandName", a -> unterbefehl);
		fest.put("getSubcommandGroup", a -> null);
		fest.put("getOptions", a -> optionen);
		fest.put("getGuild", a -> guild);
		fest.put("getMember", a -> member);
		fest.put("getUser", a -> member == null ? null : member.getUser());
		fest.put("getChannel", a -> kanal);
		fest.put("getHook", a -> hook);
		final SlashCommandInteraction interaktion = attrappe(SlashCommandInteraction.class, "ereignis", p, fest);
		return new SlashCommandInteractionEvent(null, 1L, interaktion);
	}

	/** Autovervollständigung: {@code optionName} ist die Option, die gerade getippt wird, {@code eingabe} ihr bisheriger Text. */
	public static CommandAutoCompleteInteractionEvent autovervollstaendigen(Protokoll p, String befehl,
			String optionName, String eingabe, Guild guild) {
		final Map<String, Function<Object[], Object>> fest = new HashMap<>();
		fest.put("getName", a -> befehl);
		fest.put("getGuild", a -> guild);
		fest.put("getFocusedOption", a -> new AutoCompleteQuery(option(optionName, OptionType.STRING, eingabe)));
		final CommandAutoCompleteInteraction interaktion = attrappe(CommandAutoCompleteInteraction.class,
				"ereignis", p, fest);
		return new CommandAutoCompleteInteractionEvent(null, 1L, interaktion);
	}
}
