package com.kidslauncher.mdm.ui

import com.kidslauncher.mdm.timerules.AskNote
import org.junit.Assert.assertEquals
import org.junit.Test

/** Design 153 §4.3: the ask block's one binder - what it shows for each [LockAsk] (the time-rule screen and the group
 * sheet alike; only the look differs). */
class AskBlockTest {
    private val ask = "Be om mer tid"
    private val again = "Spør igjen"

    @Test
    fun `each LockAsk's texts`() {
        assertEquals(AskShown(null, ask, AskPill.ASK, capped = false), askShown(LockAsk.Button, null, ask, again))
        val waiting = LockAsk.Note(AskNote.Waiting(1), AgainPart.NONE)
        assertEquals(
            "the note in the pill's place: TalkBack's focus stays",
            AskShown(null, "Spurt kl. 14:02 · venter på svar", AskPill.NOTE, capped = false),
            askShown(waiting, "Spurt kl. 14:02 · venter på svar", ask, again),
        )
        assertEquals(AskShown(null, null, null, capped = false), askShown(waiting, null, ask, again))
        val given = LockAsk.Note(AskNote.Given("Mamma", 15), AgainPart.ASK_AGAIN)
        assertEquals(AskShown("Mamma ga deg 15 min", again, AskPill.AGAIN, capped = false), askShown(given, "Mamma ga deg 15 min", ask, again))
        val capped = LockAsk.Note(AskNote.No("Pappa", 1), AgainPart.CAPPED)
        assertEquals(AskShown("Pappa svarte nei kl. 14:10", null, null, capped = true), askShown(capped, "Pappa svarte nei kl. 14:10", ask, again))
        assertEquals(AskShown(null, null, null, capped = true), askShown(LockAsk.Note(AskNote.None, AgainPart.CAPPED), null, ask, again))
    }
}
