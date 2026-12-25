package ticket;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import ticket.Zielkategorie.Kat;
import ticket.Zielkategorie.Reihe;

/**
 * Welche Kategorien sind Folgen voneinander, und wie heißt die nächste?
 *
 * Die Beispiele sind die echten Kategorienamen der beiden LOST-Server
 * (Stand 25.12.2026).
 */
class CategoryOverflowTest {

	private static final List<String> BEWERBUNGEN = List.of("Leader", "Allgemein", "Bewerbungen", "LOST F2P 2",
			"LOST F2P (2) Warteliste", "LOST 3", "LOST 4", "LOST 5", "Lost 5 Warteliste", "LOST 6",
			"6-🎨┋Warteliste", "LOST 7", "Lost 7 Warteliste", "LOST 8", "Warteliste Lost 8", "LOST GP", "Anthrazit",
			"LOST CR", "Angenommen CR 1", "Angenommen CR 2", "Angenommen CR F2P + Pass", "CR Tickets",
			"CR Tickets F2P + Pass", "CR Warten auf Antwort", "LOST BS", "ANGENOMMEN 1", "ANGENOMMEN 2",
			"ANGENOMMEN 3", "ANGENOMMEN 4", "ANGENOMMEN 5", "Mülleimer");
	/** Die Zielkategorien der Panels dort. */
	private static final Set<String> ZIELE = Set.of("CR Warten auf Antwort", "LOST BS", "LOST GP", "LOST F2P 2",
			"LOST 4", "LOST 5", "LOST 6", "LOST 7", "LOST 8", "Anthrazit");

	private static Reihe reihe(String ziel, List<String> namen, Set<String> ziele) {
		final List<Kat> alle = new ArrayList<>();
		for (int i = 0; i < namen.size(); i++) {
			alle.add(new Kat(i + 1, namen.get(i)));
		}
		final Kat z = alle.stream().filter(k -> k.name().equals(ziel)).findFirst().orElseThrow();
		return Zielkategorie.reihe(z, alle, alle.stream().filter(k -> k != z && ziele.contains(k.name()))
				.map(Kat::id).collect(Collectors.toSet()));
	}

	private static void pruefe(String ziel, List<String> namen, Set<String> ziele, List<String> glieder,
			String naechste) {
		final Reihe r = reihe(ziel, namen, ziele);
		assertEquals(glieder, r.glieder().stream().map(Kat::name).toList(), "Reihe von " + ziel);
		assertEquals(naechste, r.naechsterName(), "Nächste nach " + ziel);
	}

	private static List<String> mit(String... weitere) {
		final List<String> l = new ArrayList<>(BEWERBUNGEN);
		l.addAll(List.of(weitere));
		return l;
	}

	@Test
	@DisplayName("F2P 2027 -> F2P 2027 2 -> F2P 2027 3; das Jahr ist keine laufende Nummer")
	void jahreszahl() {
		pruefe("F2P 2027", mit("F2P 2027", "F2P 2026"), ZIELE, List.of("F2P 2027"), "F2P 2027 2");
		pruefe("F2P 2027", mit("F2P 2026", "F2P 2026 2", "F2P 2027 2", "F2P 2027"), ZIELE,
				List.of("F2P 2027", "F2P 2027 2"), "F2P 2027 3");
	}

	@Test
	@DisplayName("Zeigt das Panel auf eine Folgekategorie, geht die Reihe weiter statt sich zu verschachteln")
	void zielIstFolge() {
		pruefe("F2P 2027 2", mit("F2P 2027", "F2P 2027 2"), ZIELE, List.of("F2P 2027", "F2P 2027 2"), "F2P 2027 3");
		pruefe("LOST 5 2", mit("LOST 5 2"), Set.of("LOST 4", "LOST 6"), List.of("LOST 5", "LOST 5 2"), "LOST 5 3");
	}

	@Test
	@DisplayName("Jede echte Zielkategorie steht für sich: Clans weichen nie aufeinander aus")
	void clans() {
		for (final String ziel : ZIELE) {
			pruefe(ziel, BEWERBUNGEN, ZIELE, List.of(ziel), ziel + " 2");
		}
		pruefe("LOST 3", BEWERBUNGEN, ZIELE, List.of("LOST 3"), "LOST 3 2");
		// Selbst wenn es ein "LOST 1" gäbe: andere Panels zielen auf die Geschwister.
		pruefe("LOST 5", mit("LOST 1"), ZIELE, List.of("LOST 5"), "LOST 5 2");
	}

	@Test
	@DisplayName("Das Ziel eines anderen Panels ist nie Ausweiche, seine Nummer wird aber übersprungen")
	void fremdesZiel() {
		pruefe("LOST F2P", mit("LOST F2P"), ZIELE, List.of("LOST F2P"), "LOST F2P 3");
	}

	@Test
	@DisplayName("ANGENOMMEN 1 bis 5 bleiben eine Reihe, die nächste ist 6")
	void vonHandGepflegteReihe() {
		final List<String> alle = List.of("ANGENOMMEN 1", "ANGENOMMEN 2", "ANGENOMMEN 3", "ANGENOMMEN 4",
				"ANGENOMMEN 5");
		pruefe("ANGENOMMEN 1", BEWERBUNGEN, ZIELE, alle, "ANGENOMMEN 6");
		pruefe("ANGENOMMEN 3", BEWERBUNGEN, ZIELE, alle, "ANGENOMMEN 6");
		pruefe("Angenommen CR 1", BEWERBUNGEN, ZIELE, List.of("Angenommen CR 1", "Angenommen CR 2"),
				"Angenommen CR 3");
	}

	@Test
	@DisplayName("Lücken, Schreibweise und Leerraum stören nicht; sortiert wird nach Nummer")
	void randfaelle() {
		pruefe("Bewerbungen", mit("bewerbungen 10", "Bewerbungen  3 ", "Bewerbungen 2 alt"), ZIELE,
				List.of("Bewerbungen", "Bewerbungen  3 ", "bewerbungen 10"), "Bewerbungen 11");
		pruefe("2027", List.of("2027", "2026"), Set.of(), List.of("2027"), "2027 2");
		pruefe("42", List.of("42"), Set.of(), List.of("42"), "42 2");
	}
}
