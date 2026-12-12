package transcript;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Der Text, der zu einer Nachricht in den Verlauf kommt (Eigeninitiative
 * 12.12.2026): eine weitergeleitete Nachricht, ein Sticker oder eine Umfrage
 * stand bis dahin ganz leer im Verlauf und damit im Archiv.
 */
class VerlaufsTextTest {

	@Test
	@DisplayName("Ohne Zusätze bleibt der eigene Text unverändert, ein fehlender wird leer")
	void ohneZusaetze() {
		assertEquals("Hallo", TranscriptRecorder.textMit("Hallo", List.of(), List.of(), null));
		assertEquals("", TranscriptRecorder.textMit(null, List.of(), List.of(), null));
		assertEquals("", TranscriptRecorder.textMit("", List.of(), List.of(), ""));
	}

	@Test
	@DisplayName("Weitergeleiteter Text steht mit Marke im Verlauf; nur Anhänge weitergeleitet ergibt die Marke allein")
	void weitergeleitet() {
		assertEquals("↪ Weitergeleitet:\nmein Dorf, RH 16",
				TranscriptRecorder.textMit("", List.of("mein Dorf, RH 16"), List.of(), null));
		assertEquals("↪ Weitergeleitet", TranscriptRecorder.textMit("", List.of(""), List.of(), null));
		assertEquals("schau mal\n↪ Weitergeleitet:\neins\n↪ Weitergeleitet",
				TranscriptRecorder.textMit("schau mal", java.util.Arrays.asList("eins", null), List.of(), null));
	}

	@Test
	@DisplayName("Sticker und Umfrage hinterlassen eine Zeile")
	void stickerUndUmfrage() {
		assertEquals("[Sticker: Wumpus]", TranscriptRecorder.textMit("", List.of(), List.of("Wumpus"), null));
		assertEquals("ok\n[Sticker: a]\n[Sticker: b]\n[Umfrage: Wann? — Sa / So]",
				TranscriptRecorder.textMit("ok", List.of(), List.of("a", "b"), "Wann? — Sa / So"));
	}
}
