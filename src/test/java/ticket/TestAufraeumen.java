package ticket;

import db.Database;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;

/**
 * Raeumt Ticketkanaele der Discord-Tests weg — in der richtigen Reihenfolge.
 *
 * Der laufende Produktivbot sitzt mit demselben Token auch auf dem
 * Testserver, hoert dort jedes ChannelDeleteEvent und liest dieselbe
 * Datenbank. Faellt ein Kanal, zu dem noch eine Ticketzeile steht, haelt sein
 * {@link TicketKanalWaechter} ihn fuer von Hand geloescht und "rettet" das
 * Test-Ticket: Status, Log-Eintrag, notfalls ein Archiv-Post in den echten
 * Storage-Kanal auf LOST Family. Bis 09.12.2026 passierte das bei jedem
 * Testlauf mit rund sieben Test-Tickets.
 *
 * Deshalb hier immer: erst die Zeile (samt Verlauf, Anhaengen und Archiv-Zeiger
 * per ON DELETE CASCADE), dann der Kanal. Dann findet der Waechter zum Kanal
 * kein Ticket mehr und tut nichts. Die Archivpflicht des Produktivbots bleibt
 * unangetastet — fuer echte Tickets gilt weiter: kein Kanal faellt ohne
 * Verlauf im Storage.
 *
 * Nicht hierher gehoeren Tests, die genau das Loeschen eines Kanals mit
 * stehender Ticketzeile pruefen (Loeschknopf, Kanalwaechter). Dort sieht der
 * Produktivbot das Event zwangslaeufig mit. In deren echten Kanaelen schreibt
 * deshalb nur der Bot selbst ({@code author_bot = true}) — so findet der
 * fremde Waechter nie etwas, das er in den echten Storage-Kanal archivieren
 * muesste ("es war nichts aufgezeichnet").
 */
public final class TestAufraeumen {

	private TestAufraeumen() {
	}

	/** Erst die Ticketzeile zu diesem Kanal, dann den Kanal selbst. */
	public static void ticketKanal(Guild guild, String kanalId) {
		if (kanalId == null) {
			return;
		}
		Database.update("DELETE FROM tickets WHERE channel_id = ?", kanalId);
		final TextChannel kanal = guild.getTextChannelById(kanalId);
		if (kanal != null) {
			kanal.delete().complete();
		}
	}

	/** Wie {@link #ticketKanal(Guild, String)}, fuer einen Kanal in der Hand. */
	public static void ticketKanal(TextChannel kanal) {
		if (kanal == null) {
			return;
		}
		Database.update("DELETE FROM tickets WHERE channel_id = ?", kanal.getId());
		kanal.delete().complete();
	}
}
