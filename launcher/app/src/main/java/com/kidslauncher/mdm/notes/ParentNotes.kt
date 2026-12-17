package com.kidslauncher.mdm.notes

import com.kidslauncher.mdm.day.CalendarInfo
import com.kidslauncher.mdm.day.CalendarPolicy
import com.kidslauncher.mdm.day.DayView
import com.kidslauncher.mdm.day.calendarShown
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

/*
 * Design 162: "Husk!" - the parents' notes on the kid's phone. Pure: the policy's `parent_notes` read note by note (D8),
 * the notes of a day (D5), the 06:00-midnight window (D6), the glance row's text (D15), the next boundary (D22), the
 * kid's ticks queued, stamped and answered (D9, D10, D21), Kalender's Home tile (D19) and the day page's items with the
 * card (§4.4). ParentNotesTest, ParentNotesContractTest (`contracts/core/parent_notes.json`). The Android side is
 * [ParentNotesStore].
 */

/** One note as the policy carries it: a one-off on [date] (the phone's local date), or weekly on [days]. */
data class ParentNote(val id: Long, val text: String, val date: LocalDate?, val days: Set<DayOfWeek>) {
    override fun toString() = "ParentNote($id)"
}

/** D4: the phone shows at most this many notes a day, the first by id (the server's cap is 5 at the add). */
const val NOTES_DAY_MAX = 8

/** D6: a day's notes show from this local minute (06:00) to midnight. */
const val NOTES_FROM_MINUTE = 360

/** §5: ticks in one post. */
const val NOTE_TICKS_MAX = 20

/** D21: a tick is kept this many days (today and the two before). */
const val NOTE_TICKS_KEEP_DAYS = 3L

/** D8: the policy's `parent_notes` - `{"notes": [...]}`. Missing, or not an object, is no notes; a note that doesn't
 * read is dropped alone, never the policy. Id order. */
fun parentNotesPolicy(element: JsonElement?): List<ParentNote> {
    val notes = ((element as? JsonObject)?.get("notes") as? JsonArray) ?: return emptyList()
    return notes.mapNotNull(::parentNoteOf).distinctBy { it.id }.sortedBy { it.id }
}

/** One note (§5, D8): a positive id, a text, and exactly one of a date (`YYYY-MM-DD`) and 1-7 ISO days; else `null`. */
fun parentNoteOf(element: JsonElement): ParentNote? {
    val o = element as? JsonObject ?: return null
    val id = (o["id"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it > 0 } ?: return null
    val text = (o["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return null
    val date = when (val d = o["date"]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (d.isString) parseDay(d.content) ?: return null else return null
        else -> return null
    }
    val days = when (val list = o["days"]) {
        null, JsonNull -> emptySet()
        is JsonArray -> list.map { day ->
            val n = (day as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            if (n !in 1..7) return null
            DayOfWeek.of(n.toInt())
        }.toSet()
        else -> return null
    }
    if ((date == null) == days.isEmpty()) return null
    return ParentNote(id, text, date, days)
}

private fun parseDay(text: String): LocalDate? = try {
    LocalDate.parse(text)
} catch (e: DateTimeParseException) {
    null
}

/** The note is due on [date] (D5): a one-off on its date, a weekly note on its weekdays. */
fun ParentNote.dueOn(date: LocalDate): Boolean = if (this.date != null) this.date == date else date.dayOfWeek in days

/** The notes of [date] (D5), id order, at most [NOTES_DAY_MAX] (D4). */
fun notesDue(notes: List<ParentNote>, date: LocalDate): List<ParentNote> =
    notes.filter { it.dueOn(date) }.sortedBy { it.id }.take(NOTES_DAY_MAX)

/** D6: a local time inside the window (06:00 to midnight). */
fun notesWindowOpen(time: LocalTime): Boolean = time.hour * 60 + time.minute >= NOTES_FROM_MINUTE

/** One kept tick (D21): the note, the phone's date it is for (`YYYY-MM-DD`), its state, the phone's time of the
 * change, and whether the server has answered it. */
@Serializable
data class NoteTick(val note: Long, val day: String, val ticked: Boolean, val atMs: Long, val sent: Boolean = false)

/** The ticks file's content (D21). */
@Serializable
data class NoteTicks(val ticks: List<NoteTick> = emptyList()) {
    fun of(note: Long, day: LocalDate): NoteTick? = day.toString().let { d -> ticks.firstOrNull { it.note == note && it.day == d } }

    override fun toString() = "NoteTicks(${ticks.size})"
}

/** A note of today with its state. */
data class NoteOfDay(val note: ParentNote, val ticked: Boolean)

/** Today's notes inside the window ([notesNow]): the date and each note with its state. */
data class NotesDay(val date: LocalDate, val notes: List<NoteOfDay>) {
    val allTicked: Boolean get() = notes.all { it.ticked }
}

/** D6, D9: the notes of [now]'s date with each one's state from its newest local tick; `null` outside 06:00-24:00 or
 * with nothing due. */
fun notesNow(notes: List<ParentNote>, ticks: NoteTicks, now: ZonedDateTime): NotesDay? {
    if (!notesWindowOpen(now.toLocalTime())) return null
    val date = now.toLocalDate()
    val due = notesDue(notes, date).takeIf { it.isNotEmpty() } ?: return null
    return NotesDay(date, due.map { NoteOfDay(it, ticks.of(it.id, date)?.ticked == true) })
}

/** D15: the glance row's text - the notes not yet ticked, joined " · "; `null` when all are ticked. */
fun noteRowText(day: NotesDay, separator: String = " · "): String? =
    day.notes.filter { !it.ticked }.takeIf { it.isNotEmpty() }?.joinToString(separator) { it.note.text }

/** D22: the next 06:00 or midnight after [nowMs] in [zone] (epoch ms), by the zone's own rules: a 06:00 in a DST gap is
 * the first instant after it, a midnight that doesn't exist the day's first instant. */
fun nextNotesBoundary(nowMs: Long, zone: ZoneId): Long {
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    val six = ZonedDateTime.of(now.toLocalDate(), LocalTime.of(NOTES_FROM_MINUTE / 60, NOTES_FROM_MINUTE % 60), zone)
    val next = if (now.isBefore(six)) six else now.toLocalDate().plusDays(1).atStartOfDay(zone)
    return next.toInstant().toEpochMilli()
}

/** D9, D10: [ticks] with the kid's change of ([note], [day]) queued: the newer change replaces a queued one (a quick
 * tick-untick-tick sends once), stamped `max(now, previous + 1)` so a later change always outranks an earlier one even
 * with the clock stepped back. */
fun noteTick(ticks: NoteTicks, note: Long, day: LocalDate, ticked: Boolean, nowMs: Long): NoteTicks {
    val previous = ticks.of(note, day)
    val atMs = maxOf(nowMs, (previous?.atMs ?: 0L) + 1)
    val entry = NoteTick(note, day.toString(), ticked, atMs, sent = false)
    return NoteTicks(ticks.ticks.filterNot { it.note == note && it.day == entry.day } + entry)
}

/** The ticks to post now: the unsent ones, oldest change first, at most [NOTE_TICKS_MAX]. */
fun notesToSend(ticks: NoteTicks): List<NoteTick> = ticks.ticks.filter { !it.sent }.sortedBy { it.atMs }.take(NOTE_TICKS_MAX)

/** The server's answer to one post (D10). */
sealed interface NoteSendAnswer {
    /** 200: one entry per posted tick, in its order - stored, or refused with a reason. */
    data class Answered(val answers: List<Pair<Boolean, String?>>) : NoteSendAnswer

    /** No answer, or a 5xx: kept for the next try. */
    data object NoAnswer : NoteSendAnswer

    /** A 400 or 413: the body is refused whole and would be again - the batch dropped. */
    data object Refused : NoteSendAnswer
}

/** D10: [ticks] after [sent] was answered [answer]. Stored or refused marks a tick sent (`gone` drops it: its note is
 * removed); a change made meanwhile (a newer `at_ms`) stays queued; no answer keeps all; a refused body drops the
 * batch. */
fun noteSendPlan(ticks: NoteTicks, sent: List<NoteTick>, answer: NoteSendAnswer): NoteTicks = when (answer) {
    NoteSendAnswer.NoAnswer -> ticks
    NoteSendAnswer.Refused -> {
        val dropped = sent.map { Triple(it.note, it.day, it.atMs) }.toSet()
        NoteTicks(ticks.ticks.filterNot { Triple(it.note, it.day, it.atMs) in dropped })
    }
    is NoteSendAnswer.Answered -> {
        val reasons = sent.zip(answer.answers).associate { (tick, a) -> Triple(tick.note, tick.day, tick.atMs) to a.second }
        NoteTicks(
            ticks.ticks.mapNotNull { tick ->
                val key = Triple(tick.note, tick.day, tick.atMs)
                when {
                    key !in reasons -> tick
                    reasons[key] == "gone" -> null
                    else -> tick.copy(sent = true)
                }
            },
        )
    }
}

/** D21: the ticks of the last [NOTE_TICKS_KEEP_DAYS] days ([today] and before), less a sent tick of a note the policy no
 * longer holds - [notes] `null` (no usable policy) keeps by day only (code QA L3). */
fun notesPrune(ticks: NoteTicks, notes: List<ParentNote>?, today: LocalDate): NoteTicks {
    val from = today.minusDays(NOTE_TICKS_KEEP_DAYS - 1).toString()
    val ids = notes?.map { it.id }?.toSet()
    return NoteTicks(ticks.ticks.filter { it.day >= from && (ids == null || !it.sent || it.note in ids) })
}

/** D19: Kalender's Home tile - a usable policy with Dagen on Home, and either a readable provider with a calendar shown
 * (or the kid's own to come) or any note: a phone without a calendar keeps the tile while it has a note. */
fun dayTileShown(policy: CalendarPolicy, readable: Boolean, calendars: List<CalendarInfo>, hasNotes: Boolean): Boolean =
    policy.usable && policy.onHome &&
        ((readable && (calendars.any { calendarShown(it, policy) } || (policy.kidAdds && policy.kidCalendarKey == null))) || hasNotes)

/** One item of a day page's list (§4.4). */
sealed interface DayItem {
    data object Card : DayItem
    data class Row(val index: Int) : DayItem
    data object Empty : DayItem
    data object Legend : DayItem
}

/** §4.4: the page's items - the Husk! card first when [card], whatever the day's read; then nothing while the day isn't
 * read ([view] `null`), one EMPTY for an empty day, else its rows and the key. */
fun dayItems(card: Boolean, view: DayView?): List<DayItem> {
    val head = if (card) listOf(DayItem.Card) else emptyList()
    val rest = when {
        view == null -> emptyList()
        view.empty -> listOf(DayItem.Empty)
        else -> (view.allDay + view.timed).indices.map { DayItem.Row(it) } + (if (view.legendShown) listOf(DayItem.Legend) else emptyList())
    }
    return head + rest
}
