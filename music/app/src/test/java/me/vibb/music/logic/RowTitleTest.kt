package me.vibb.music.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class RowTitleTest {
    @Test fun dropsTheNameAndItsSeparator() {
        assertEquals("Tittel", rowTitle("Serie - Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie – Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie: Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie, Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie. Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie | Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie Tittel", "Serie"))
    }

    @Test fun keepsAnEpisodeNumber() {
        assertEquals("3: Tittel", rowTitle("Serie 3: Tittel", "Serie"))
    }

    @Test fun ignoresCaseAndSurroundingSpace() {
        assertEquals("Tittel", rowTitle("  SERIE - Tittel ", " serie "))
    }

    @Test fun neverCutsInsideAWord() {
        assertEquals("Kokosbananas 3", rowTitle("Kokosbananas 3", "Kokos"))
        assertEquals("Pippi's eventyr", rowTitle("Pippi's eventyr", "Pippi"))
        assertEquals("Serie! Tittel", rowTitle("Serie! Tittel", "Serie"))
        assertEquals("Bole", rowTitle("Ole-Bole", "Ole"))
    }

    @Test fun keepsTheFullTitleWhenNothingUsefulRemains() {
        assertEquals("Serie", rowTitle("Serie", "Serie"))
        assertEquals("Serie - ", rowTitle("Serie - ", "Serie"))
        assertEquals("Serie ...", rowTitle("Serie ...", "Serie"))
    }

    @Test fun keepsTheFullTitleWhenItDoesNotStartWithTheNameOrTheNameIsBlank() {
        assertEquals("Tittel - Serie", rowTitle("Tittel - Serie", "Serie"))
        assertEquals("Serie - Tittel", rowTitle("Serie - Tittel", "  "))
    }
}
