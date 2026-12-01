package com.kidslauncher.mdm.timerules

import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.ui.AgainPart
import com.kidslauncher.mdm.ui.LockAsk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 153 §4.2, §6: the app group sheet's ask - every `group_states` row of the shared contract `time_request.json`
 * (in `contracts/core/`) through [requestState] (the group's source and the other targets' asks on their way),
 * [askNote] and [groupAsk]; [groupAskStep]'s gates.
 */
class GroupAskTest {
    private val parsed = Json.parseToJsonElement(javaClass.classLoader!!.getResource("time_request.json")!!.readText()).jsonObject

    private fun policy(name: String): TimePolicy =
        ServerJson.decodeFromString(TimePolicy.serializer(), parsed.getValue(name).jsonObject.getValue("time_policy").toString())

    private fun record(json: JsonObject): TimeRequestRecord = ServerJson.decodeFromString(TimeRequestRecord.serializer(), json.toString())

    private fun group(json: JsonObject) = GroupState(
        id = json.getValue("id").jsonPrimitive.long,
        name = json.getValue("name").jsonPrimitive.content,
        apps = setOf("org.example.game"),
        limitMinutes = json.getValue("limit_minutes").jsonPrimitive.int,
        usedMs = json.getValue("used_ms").jsonPrimitive.long,
        extraMinutes = json.getValue("extra_minutes").jsonPrimitive.int,
        status = GroupStatus.valueOf(json.getValue("status").jsonPrimitive.content),
        lifted = json.getValue("lifted").jsonPrimitive.boolean,
        askable = json.getValue("askable").jsonPrimitive.boolean,
    )

    private fun stateWord(state: RequestState): String = when (state) {
        RequestState.Idle -> "idle"
        is RequestState.Pending -> "pending"
        is RequestState.Waiting -> "waiting"
        is RequestState.Answered -> if (state.no) "answered_no" else "answered_yes"
        RequestState.Capped -> "capped"
    }

    private fun noteWord(note: AskNote): String = when (note) {
        AskNote.None -> "none"
        is AskNote.Sending -> if (note.offline) "offline" else "sending"
        is AskNote.Waiting -> "waiting"
        is AskNote.No -> listOfNotNull("no", note.by).joinToString(":")
        is AskNote.Given -> listOfNotNull("given", note.by, note.minutes.toString()).joinToString(":")
    }

    private fun askWord(ask: LockAsk?): String = when {
        ask == null -> "none"
        ask == LockAsk.Button -> "button"
        ask is LockAsk.Note && ask.again == AgainPart.NONE -> "note"
        ask is LockAsk.Note && ask.again == AgainPart.ASK_AGAIN -> "ask_again"
        else -> "capped"
    }

    @Test
    fun `every group_states row`() {
        val rows = parsed.getValue("group_states").jsonArray.map { it.jsonObject }
        assertTrue(rows.size >= 15)
        for (row in rows) {
            val name = row.getValue("name").jsonPrimitive.content
            val groupJson = row.getValue("group").takeUnless { it is JsonNull }?.jsonObject
            val gid = groupJson?.getValue("id")?.jsonPrimitive?.long ?: 1L
            val source = AskSource.Group(gid)
            val record = row.getValue("record").takeUnless { it is JsonNull }?.let { record(it.jsonObject) }
            val others = row.getValue("others").jsonArray.map { record(it.jsonObject) }
            val count = row.getValue("count").takeUnless { it is JsonNull }
                ?.let { ServerJson.decodeFromString(TimeRequestCount.serializer(), it.toString()) }
            val policy = row.getValue("policy").takeUnless { it is JsonNull }?.let { policy(it.jsonPrimitive.content) }
            val day = row.getValue("day").jsonPrimitive.content
            val nowMs = row.getValue("now_ms").jsonPrimitive.long
            val dayStart = java.time.LocalDate.parse(day).atStartOfDay(java.time.ZoneId.of("Europe/Oslo")).toInstant().toEpochMilli()
            val all = listOfNotNull(record) + others
            val state = requestState(record, count, day, policy, source, pendingElsewhere(all, day, source))
            val note = askNote(state, policy, nowMs, NoteSurface.SCREEN, dayStart, source)
            val locked = row.getValue("phone_locked").jsonPrimitive.boolean
            // A group gone from the policy has no sheet: no ask.
            val ask = groupJson?.let { groupAsk(group(it), locked, windowOpen = false, enrolled = true, state, note) }
            assertEquals(name, row.getValue("state").jsonPrimitive.content, stateWord(state))
            assertEquals(name, row.getValue("note").jsonPrimitive.content, noteWord(note))
            assertEquals(name, row.getValue("ask").jsonPrimitive.content, askWord(ask))
            // The tap asks exactly where the block shows a button.
            val step = groupJson?.let { groupAskStep(group(it), locked, false, true, state) } ?: AskStep.IGNORE
            val button = ask == LockAsk.Button || (ask is LockAsk.Note && ask.again == AgainPart.ASK_AGAIN)
            assertEquals(name, button, step == AskStep.ASK)
            // QA L2: screen time counts the groups' asks on their way too.
            row["screen_can_ask"]?.let { want ->
                val screen = requestState(null, count, day, policy, AskSource.Screen, pendingElsewhere(all, day, AskSource.Screen))
                assertEquals(name, want.jsonPrimitive.boolean, askStep(true, true, false, screen) == AskStep.ASK)
            }
        }
    }

    @Test
    fun `the tap's gates - a 0 day asks, can't count never does`() {
        val base = GroupState(1, "Spill", setOf("a.b"), 0, 0, 0, GroupStatus.NOT_TODAY, askable = true)
        assertEquals(AskStep.ASK, groupAskStep(base, false, false, true, RequestState.Idle))
        assertEquals(AskStep.IGNORE, groupAskStep(base.copy(status = GroupStatus.CANT_COUNT, askable = false), false, false, true, RequestState.Idle))
        assertEquals("locked", AskStep.IGNORE, groupAskStep(base, true, false, true, RequestState.Idle))
        assertEquals("the pause", AskStep.IGNORE, groupAskStep(base, false, true, true, RequestState.Idle))
        assertEquals("not enrolled", AskStep.IGNORE, groupAskStep(base, false, false, false, RequestState.Idle))
        assertEquals("lifted", AskStep.IGNORE, groupAskStep(base.copy(lifted = true), false, false, true, RequestState.Idle))
        assertEquals("open", AskStep.IGNORE, groupAskStep(base, false, false, true, RequestState.Waiting(1)))
        assertEquals(AskStep.IGNORE, groupAskStep(base, false, false, true, RequestState.Capped))
        assertEquals(AskStep.ASK, groupAskStep(base, false, false, true, RequestState.Answered(true, null, 1, null, canAskAgain = true)))
        assertEquals(AskStep.IGNORE, groupAskStep(base, false, false, true, RequestState.Answered(true, null, 1, null, canAskAgain = false)))
    }

    /** A screen-time answer never closes a group record, nor a group's answer screen time's. */
    @Test
    fun `answers stay with their own target`() {
        val day = "2026-10-26"
        val screen = TimeRequestRecord("0123456789abcdef0123456789abcdef", 1_793_034_120_000, day, TimeRequestPhase.ASKED)
        assertEquals(RequestState.Waiting(1_793_034_120_000), requestState(screen, null, day, policy("policy_group_yes")))
        val answered = requestState(screen, null, day, policy("policy_yes"))
        assertTrue(answered is RequestState.Answered)
        // The shade (screen time) never shows a group's gift.
        assertEquals(AskNote.None, askNote(RequestState.Idle, policy("policy_group_yes"), 1_793_034_660_000, NoteSurface.SHADE))
    }
}
