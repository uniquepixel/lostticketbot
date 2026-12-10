package ticket;

/** Zugang zu den Test-Stellschrauben von {@link TicketService} fuer Tests ausserhalb des Pakets. */
public final class TicketServiceTestZugang {

	private TicketServiceTestZugang() {
	}

	public static void nachKanalAnlegen(Runnable r) {
		TicketService.nachKanalAnlegenFuerTests = r;
	}

	/** Setzt die Pausen der DB-Wiederholung und gibt die alten zurueck. */
	public static long[] dbPausen(long[] neu) {
		final long[] alt = TicketService.dbPausenMs;
		TicketService.dbPausenMs = neu;
		return alt;
	}

	public static void umbenennungenVergessen(String kanalId) {
		TicketService.umbenennungenVergessen(kanalId);
	}

	/** Attrappen-Kanäle tragen in allen Tests dieselbe ID — die Umbenennungs-Buchführung je Test leeren. */
	public static void umbenennungenAlleVergessen() {
		TicketService.umbenennungenAlleVergessen();
	}

	public static boolean nachziehen(net.dv8tion.jda.api.entities.Guild guild, long ticketId) {
		return TicketService.nachziehen(guild, ticketId, TicketService.NACHZIEHEN_HOECHSTENS);
	}
}
