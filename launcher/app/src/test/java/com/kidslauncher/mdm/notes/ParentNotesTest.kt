package com.kidslauncher.mdm.notes

import com.kidslauncher.mdm.day.CalendarInfo
import com.kidslauncher.mdm.day.CalendarPolicy
import com.kidslauncher.mdm.day.DayView
import com.kidslauncher.mdm.server.ServerJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Design 162 §4.1: the pure notes - the lenient read (D8), the day's notes and the cap, the window, the row's text, the
 * boundary, the tick queue and its answers (D9, D10, D21), Kalender's tile (D19) and the day page's items (§4.4). */
class ParentNotesTest {
    private val oslo = ZoneId.of("Europe/Oslo")
    private val thu = LocalDate.of(2026, 12, 17)

    private fun note(id: Long, date: LocalDate? = thu, days: Set<DayOfWeek> = emptySet()) = ParentNote(id, "Lapp $id", date, days)

    private fun read(json: String) = parentNotesPolicy(ServerJson.parseToJsonElement(json))

    @Test
    fun `the policy is read note by note, a bad one dropped alone`() {
        assertEquals(emptyList<ParentNote>(), parentNotesPolicy(null))
        assertEquals(emptyList<ParentNote>(), read("""{"notes": null}"""))
        val notes = read(
            """{"notes": [{"id": 9, "text": "B", "date": null, "days": [7, 1]}, {"id": 3, "text": "A", "date": "2026-12-17", "days": []},
               {"id": 4, "text": "", "date": "2026-12-17", "days": []}, {"id": 5, "text": "C", "date": null, "days": [1, 9]}]}""",
        )
        assertEquals(listOf(3L, 9L), notes.map { it.id })
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY), notes[1].days)
    }

    @Test
    fun `the day's notes - weekly days, id order, at most eight`() {
        val notes = listOf(note(7, days = setOf(DayOfWeek.THURSDAY), date = null), note(2), note(3, thu.plusDays(1))) +
            (10L..20L).map { note(it) }
        val due = notesDue(notes, thu)
        assertEquals(NOTES_DAY_MAX, due.size)
        assertEquals(listOf(2L, 7L, 10L, 11L, 12L, 13L, 14L, 15L), due.map { it.id })
        assertEquals(listOf(3L), notesDue(notes, thu.plusDays(1)).map { it.id })
    }

    @Test
    fun `the window - 05 59, 06 00, 23 59, midnight and both DST days`() {
        val notes = listOf(note(1, date = null, days = DayOfWeek.entries.toSet()))
        fun at(local: String) = notesNow(notes, NoteTicks(), LocalDateTime.parse(local).atZone(oslo))
        assertNull(at("2026-12-17T05:59"))
        assertEquals(thu, at("2026-12-17T06:00")!!.date)
        assertEquals(thu, at("2026-12-17T23:59")!!.date)
        assertNull(at("2026-12-18T00:00"))
        assertNull(at("2027-03-28T05:59"))
        assertTrue(at("2027-03-28T06:00") != null)
        assertNull(at("2026-10-25T05:59"))
        assertTrue(at("2026-10-25T06:00") != null)
        // Nothing due: no day at all.
        assertNull(notesNow(listOf(note(2, thu.plusDays(3))), NoteTicks(), LocalDateTime.parse("2026-12-17T12:00").atZone(oslo)))
    }

    @Test
    fun `the row says what is left`() {
        val notes = listOf(note(1), note(2))
        val noon = LocalDateTime.parse("2026-12-17T12:00").atZone(oslo)
        val none = notesNow(notes, NoteTicks(), noon)!!
        assertEquals("Lapp 1 · Lapp 2", noteRowText(none))
        assertEquals("Lapp 1, Lapp 2", noteRowText(none, ", "))
        val one = noteTick(NoteTicks(), 1, thu, true, 1_000)
        assertEquals("Lapp 2", noteRowText(notesNow(notes, one, noon)!!))
        val both = noteTick(one, 2, thu, true, 2_000)
        val day = notesNow(notes, both, noon)!!
        assertTrue(day.allTicked)
        assertNull(noteRowText(day))
    }

    @Test
    fun `the next boundary is 06 00 or midnight by the zone's rules`() {
        fun ms(local: String) = LocalDateTime.parse(local).atZone(oslo).toInstant().toEpochMilli()
        assertEquals(ms("2026-12-17T06:00"), nextNotesBoundary(ms("2026-12-17T03:10"), oslo))
        assertEquals(ms("2026-12-18T00:00"), nextNotesBoundary(ms("2026-12-17T06:00"), oslo))
        assertEquals(ms("2027-03-28T06:00"), nextNotesBoundary(ms("2027-03-28T01:30"), oslo))
        assertEquals(ms("2026-10-26T00:00"), nextNotesBoundary(ms("2026-10-25T22:00"), oslo))
        // A zone whose midnight doesn't exist on its DST day: the day's first instant.
        val santiago = ZoneId.of("America/Santiago")
        val next = nextNotesBoundary(LocalDateTime.parse("2026-09-05T22:00").atZone(santiago).toInstant().toEpochMilli(), santiago)
        assertEquals(LocalDate.of(2026, 9, 6).atStartOfDay(santiago).toInstant().toEpochMilli(), next)
    }

    @Test
    fun `the queue - one entry per change, at_ms rising with the clock stepped back`() {
        val a = noteTick(NoteTicks(), 1, thu, true, 5_000)
        val b = noteTick(a, 1, thu, false, 5_100)
        val c = noteTick(b, 1, thu, true, 4_000)
        assertEquals(1, c.ticks.size)
        assertEquals(listOf(true), c.ticks.map { it.ticked })
        assertEquals(5_101L, c.ticks.single().atMs)
        assertFalse(c.ticks.single().sent)
        assertEquals(c.ticks, notesToSend(c))
    }

    @Test
    fun `the answers - stored and refused mark sent, gone drops, no answer keeps, a refused body drops the batch`() {
        val ticks = noteTick(noteTick(noteTick(NoteTicks(), 1, thu, true, 10), 2, thu, true, 20), 3, thu, true, 30)
        val sent = notesToSend(ticks)
        val answered = noteSendPlan(ticks, sent, NoteSendAnswer.Answered(listOf(true to null, false to "gone", false to "stale")))
        assertEquals(listOf(1L to true, 3L to true), answered.ticks.map { it.note to it.sent })
        assertEquals(ticks, noteSendPlan(ticks, sent, NoteSendAnswer.NoAnswer))
        assertEquals(emptyList<NoteTick>(), noteSendPlan(ticks, sent, NoteSendAnswer.Refused).ticks)
        // A change made while the post was out stays queued.
        val changed = noteTick(ticks, 1, thu, false, 40)
        val after = noteSendPlan(changed, sent, NoteSendAnswer.Answered(listOf(true to null, true to null, true to null)))
        assertFalse(after.of(1, thu)!!.sent)
        // The prune: three days kept; a sent tick of a note gone from the policy goes, an unsent one stays.
        val old = NoteTicks(
            listOf(
                NoteTick(1, thu.minusDays(3).toString(), true, 1, sent = true),
                NoteTick(1, thu.minusDays(2).toString(), true, 1, sent = true),
                NoteTick(9, thu.toString(), true, 1, sent = true),
                NoteTick(8, thu.toString(), true, 1, sent = false),
            ),
        )
        assertEquals(listOf(1L to thu.minusDays(2).toString(), 8L to thu.toString()), notesPrune(old, listOf(note(1)), thu).ticks.map { it.note to it.day })
        // No usable policy: kept by day only - no tick is taken for a gone note's (code QA L3).
        assertEquals(3, notesPrune(old, null, thu).ticks.size)
    }

    @Test
    fun `Kalender's tile - a note keeps it, Kalender off never shows it`() {
        val on = CalendarPolicy(usable = true, onHome = true)
        val calendar = CalendarInfo(id = 1, key = "k", accountType = "org.example", displayName = "Skolen")
        assertTrue(dayTileShown(on, readable = true, calendars = emptyList(), hasNotes = true))
        assertFalse(dayTileShown(on, readable = true, calendars = emptyList(), hasNotes = false))
        assertFalse(dayTileShown(on.copy(onHome = false), readable = true, calendars = listOf(calendar), hasNotes = true))
        assertTrue(dayTileShown(on, readable = false, calendars = emptyList(), hasNotes = true))
        assertTrue(dayTileShown(on, readable = true, calendars = listOf(calendar), hasNotes = false))
        assertFalse(dayTileShown(CalendarPolicy.UNKNOWN, readable = true, calendars = listOf(calendar), hasNotes = true))
    }

    @Test
    fun `the day page's items - the card whatever the read`() {
        fun row(id: Long) = com.kidslauncher.mdm.day.DayRow(
            id, 0, 0, com.kidslauncher.mdm.day.RowKind.TIMED, "T", "", "", 1, "k", "Skolen", ongoing = false, ownedByVibb = false,
        )
        val day = DayView(emptyList(), listOf(row(1), row(2)))
        assertEquals(listOf(DayItem.Card, DayItem.Empty), dayItems(true, DayView.EMPTY))
        assertEquals(listOf(DayItem.Card), dayItems(true, null))
        assertEquals(listOf(DayItem.Card, DayItem.Row(0), DayItem.Row(1), DayItem.Legend), dayItems(true, day))
        // No card: the day's items exactly as before.
        assertEquals(emptyList<DayItem>(), dayItems(false, null))
        assertEquals(listOf(DayItem.Empty), dayItems(false, DayView.EMPTY))
        assertEquals(listOf(DayItem.Row(0), DayItem.Row(1), DayItem.Legend), dayItems(false, day))
    }
}
