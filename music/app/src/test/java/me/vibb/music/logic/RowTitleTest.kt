package me.vibb.music.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class RowTitleTest {
    @Test fun dropsARepeatedNameAndItsSeparator() {
        assertEquals("Tittel", rowTitle("Serie - Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie – Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie — Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie: Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie | Tittel", "Serie"))
        assertEquals("Tittel", rowTitle("Serie · Tittel", "Serie"))
        assertEquals("Serie og hemmeligheten", rowTitle("Serie - Serie og hemmeligheten", "Serie"))
    }

    @Test fun keepsATitleThatOnlyStartsWithTheName() {
        assertEquals("Serie og hemmeligheten", rowTitle("Serie og hemmeligheten", "Serie"))
        assertEquals("Serie Tittel", rowTitle("Serie Tittel", "Serie"))
        assertEquals("Serie 3: Tittel", rowTitle("Serie 3: Tittel", "Serie"))
        assertEquals("Serie, Tittel", rowTitle("Serie, Tittel", "Serie"))
        assertEquals("Serie. Tittel", rowTitle("Serie. Tittel", "Serie"))
    }

    @Test fun ignoresCaseAndSurroundingSpace() {
        assertEquals("Tittel", rowTitle("  SERIE - Tittel ", " serie "))
    }

    @Test fun neverCutsInsideAWord() {
        assertEquals("Kokosbananas 3", rowTitle("Kokosbananas 3", "Kokos"))
        assertEquals("Pippi's eventyr", rowTitle("Pippi's eventyr", "Pippi"))
        assertEquals("Serie! Tittel", rowTitle("Serie! Tittel", "Serie"))
        assertEquals("Ole-Bole", rowTitle("Ole-Bole", "Ole"))
        assertEquals("Serie:Tittel", rowTitle("Serie:Tittel", "Serie"))
    }

    @Test fun keepsTheFullTitleWhenNothingUsefulRemains() {
        assertEquals("Serie", rowTitle("Serie", "Serie"))
        assertEquals("Serie - ", rowTitle("Serie - ", "Serie"))
        assertEquals("Serie - ...", rowTitle("Serie - ...", "Serie"))
    }

    @Test fun keepsTheFullTitleWhenItDoesNotStartWithTheNameOrTheNameIsBlank() {
        assertEquals("Tittel - Serie", rowTitle("Tittel - Serie", "Serie"))
        assertEquals("Serie - Tittel", rowTitle("Serie - Tittel", "  "))
    }
}
