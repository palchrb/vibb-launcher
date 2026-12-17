package com.kidslauncher.mdm.notes

import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.server.dto.ParentNoteTicksAnswer
import com.kidslauncher.mdm.server.dto.ParentNoteTicksBody
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Design 162 §5: the launcher's side of `contracts/core/parent_notes.json` - the policy read, every `notes_read` vector
 * (D8), `due` (D5), `window` (D6, DST days included), the post and the answer, and the limits. */
class ParentNotesContractTest {
    private val contract = ServerJson.parseToJsonElement(
        javaClass.classLoader!!.getResource("parent_notes.json")!!.readText(),
    ).jsonObject

    @Test
    fun `the policy and every note vector read as the contract says`() {
        val notes = parentNotesPolicy(contract.getValue("policy"))
        assertEquals(listOf(41L, 42L), notes.map { it.id })
        assertEquals(LocalDate.of(2026, 12, 17), notes[0].date)
        assertEquals(setOf(java.time.DayOfWeek.TUESDAY, java.time.DayOfWeek.THURSDAY), notes[1].days)
        for (case in contract.getValue("notes_read").jsonArray) {
            val o = case.jsonObject
            val kept = parentNoteOf(o.getValue("note")) != null
            assertEquals(o.getValue("case").jsonPrimitive.content, o.getValue("kept").jsonPrimitive.boolean, kept)
        }
    }

    @Test
    fun `due and the window`() {
        for (case in contract.getValue("due").jsonArray) {
            val o = case.jsonObject
            val notes = parentNotesPolicy(kotlinx.serialization.json.JsonObject(mapOf("notes" to o.getValue("notes"))))
            val ids = notesDue(notes, LocalDate.parse(o.getValue("date").jsonPrimitive.content)).map { it.id }
            assertEquals(o.getValue("case").jsonPrimitive.content, o.getValue("ids").jsonArray.map { it.jsonPrimitive.long }, ids)
        }
        val note = ParentNote(1, "Gym", null, java.time.DayOfWeek.entries.toSet())
        for (case in contract.getValue("window").jsonArray) {
            val o = case.jsonObject
            val local = LocalDateTime.parse(o.getValue("local").jsonPrimitive.content)
            val at = local.atZone(ZoneId.of(o.getValue("zone").jsonPrimitive.content))
            assertEquals("$o", o.getValue("shown").jsonPrimitive.boolean, notesNow(listOf(note), NoteTicks(), at) != null)
        }
    }

    @Test
    fun `the post, the answer and the limits`() {
        val post = ServerJson.decodeFromJsonElement(ParentNoteTicksBody.serializer(), contract.getValue("post"))
        assertEquals(contract.getValue("post"), ServerJson.encodeToJsonElement(ParentNoteTicksBody.serializer(), post))
        val answer = ServerJson.decodeFromJsonElement(ParentNoteTicksAnswer.serializer(), contract.getValue("answer"))
        assertEquals(listOf(true to null, false to "gone"), answer.ticks.map { it.stored to it.reason })
        val limits = contract.getValue("limits").jsonObject
        assertEquals(NOTES_DAY_MAX, limits.getValue("phone_day_max").jsonPrimitive.int)
        assertEquals(NOTE_TICKS_MAX, limits.getValue("ticks_max").jsonPrimitive.int)
        assertEquals(NOTES_FROM_MINUTE, limits.getValue("from_minute").jsonPrimitive.int)
        // Twenty ticks of the longest shape fit the route's body.
        val worst = ParentNoteTicksBody(List(NOTE_TICKS_MAX) { com.kidslauncher.mdm.server.dto.ParentNoteTickPost(Long.MAX_VALUE, "2026-12-17", false, Long.MAX_VALUE) })
        assertTrue(ServerJson.encodeToString(ParentNoteTicksBody.serializer(), worst).length <= limits.getValue("body_max").jsonPrimitive.int)
    }
}
