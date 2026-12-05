package com.kidslauncher.mdm.logins

import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.timerules.AskSource
import com.kidslauncher.mdm.timerules.AskStep
import com.kidslauncher.mdm.timerules.GivenWords
import com.kidslauncher.mdm.timerules.RequestState
import com.kidslauncher.mdm.timerules.TimePolicy
import com.kidslauncher.mdm.timerules.TimeRequestCount
import com.kidslauncher.mdm.timerules.TimeRequestRecord
import com.kidslauncher.mdm.timerules.givenWords
import com.kidslauncher.mdm.timerules.pendingElsewhere
import com.kidslauncher.mdm.timerules.requestState
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design 156 §3: the kid's login ask over `time_request.json`'s `login_states` rows (in `contracts/core/`) - D6's
 * offer, the login record's state with its own three a day, and the Kid Settings card. */
class LoginAskTest {
    private val contract = ServerJson.parseToJsonElement(javaClass.classLoader!!.getResource("time_request.json")!!.readText()).jsonObject

    private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean
    private fun JsonElement.orNull(): JsonElement? = takeUnless { it is JsonNull }

    private fun inputs(o: JsonObject) = LoginAskInputs(
        roleOn = o.bool("role_on"), roleReady = o.bool("role_ready"),
        hosts = o.getValue("hosts").jsonArray.map { it.jsonPrimitive.content }, asks = o.bool("asks"), gateOn = o.bool("gate_on"),
        roleHeld = o.bool("role_held"), lifted = o.bool("lifted"), timeLocked = o.bool("time_locked"),
        updateWindow = o.bool("update_window"), windowOpen = o.bool("window_open"), enrolled = o.bool("enrolled"),
    )

    private fun stateWord(state: RequestState) = when (state) {
        RequestState.Idle -> "idle"
        is RequestState.Pending -> "pending"
        is RequestState.Waiting -> "waiting"
        is RequestState.Answered -> "answered"
        RequestState.Capped -> "capped"
    }

    @Test
    fun `every login_states row`() {
        val rows = contract.getValue("login_states").jsonArray.map { it.jsonObject }
        assertTrue(rows.size >= 15)
        for (row in rows) {
            val name = row.getValue("name").jsonPrimitive.content
            val inputs = inputs(row.getValue("inputs").jsonObject)
            val offered = loginAskOffered(inputs)
            // The policy still takes an ask (loginAsksOpen's rule, from the row's inputs).
            val asksOpen = inputs.roleOn && inputs.hosts.isNotEmpty() && inputs.asks
            assertEquals(name, row.bool("offered"), offered)
            val record = row.getValue("record").orNull()?.let { ServerJson.decodeFromJsonElement(TimeRequestRecord.serializer(), it) }
            val count = row.getValue("count").orNull()?.let { ServerJson.decodeFromJsonElement(TimeRequestCount.serializer(), it) }
            val others = row.getValue("others").jsonArray.map { ServerJson.decodeFromJsonElement(TimeRequestRecord.serializer(), it) }
            val policy = row.getValue("policy").orNull()?.let { ServerJson.decodeFromJsonElement(TimePolicy.serializer(), it) }
            val day = row.getValue("day").jsonPrimitive.content
            val state = requestState(
                record, count, day, policy, AskSource.Login, pendingElsewhere(listOfNotNull(record) + others, day, AskSource.Login),
            )
            assertEquals(name, row.getValue("state").jsonPrimitive.content, stateWord(state))
            val minutes = row.getValue("minutes").orNull()?.jsonPrimitive?.long?.toInt()
            if (state is RequestState.Answered) assertEquals(name, minutes, state.minutes)
            val card = loginCard(offered, row.getValue("mode_ends_ms").orNull()?.jsonPrimitive?.long, state, asksOpen)
            val word = when (card) {
                null -> "none"
                LoginCard.Ask -> "ask"
                is LoginCard.Note -> "note"
                is LoginCard.Open -> "open"
            }
            assertEquals(name, row.getValue("card").jsonPrimitive.content, word)
            if (card is LoginCard.Note) {
                assertEquals(name, row.bool("again"), card.again)
                assertEquals(name, row.bool("capped"), card.capped)
            }
        }
    }

    /** The tap asks only while offered and the state may ask; the policy takes an ask only with the role on, a site and
     * the parent's asks on (D14). */
    @Test
    fun `the tap and the policy's own gate`() {
        assertEquals(AskStep.ASK, loginAskStep(true, RequestState.Idle))
        assertEquals(AskStep.IGNORE, loginAskStep(false, RequestState.Idle))
        assertEquals(AskStep.IGNORE, loginAskStep(true, RequestState.Pending(1)))
        assertEquals(AskStep.ASK, loginAskStep(true, RequestState.Answered(true, "Pappa", 1, null, canAskAgain = true)))
        assertEquals(AskStep.IGNORE, loginAskStep(true, RequestState.Capped))
        val on = LoginBrowserPolicy(CHROME_PACKAGE, listOf("login.example"))
        assertEquals(true, loginAsksOpen(on, listOf("org.example.game")))
        assertEquals(false, loginAsksOpen(on.copy(asks = false), listOf("org.example.game")))
        assertEquals(false, loginAsksOpen(on.copy(hosts = emptyList()), listOf("org.example.game")))
        assertEquals("Chrome ticked", false, loginAsksOpen(on, listOf(CHROME_PACKAGE)))
        assertEquals("unmanaged", false, loginAsksOpen(on, null))
    }

    /** Design 156 §15 (b): a login yes in its own words, named and unnamed - never screen time's "ga deg"/"mer"; the
     * Kid Settings card asks for them. */
    @Test
    fun `a login yes has its own words`() {
        assertEquals(GivenWords.LOGIN, givenWords(named = true, login = true))
        assertEquals(GivenWords.LOGIN_UNNAMED, givenWords(named = false, login = true))
        assertEquals(GivenWords.GIVEN, givenWords(named = true, login = false))
        assertEquals(GivenWords.GIVEN_UNNAMED, givenWords(named = false, login = false))

        fun string(file: String, name: String) =
            Regex("""<string name="$name">([^<]*)</string>""").find(java.io.File(file).readText())!!.groupValues[1]
        val nb = "src/main/res/values-nb/strings.xml"
        val en = "src/main/res/values/strings.xml"
        assertEquals("%1\$s åpnet innlogging i %2\$s", string(nb, "kid_login_given"))
        assertEquals("Innlogging åpen i %1\$s", string(nb, "kid_login_given_unnamed"))
        assertEquals("%1\$s opened login for %2\$s", string(en, "kid_login_given"))
        assertEquals("Login open for %1\$s", string(en, "kid_login_given_unnamed"))
        val card = java.io.File("src/main/java/com/kidslauncher/mdm/ui/kidsettings/LoginCardView.kt").readText()
        assertTrue(card.contains("AnchorNotice.noteText(activity, now.note, login = true)"))
        val notice = java.io.File("src/main/java/com/kidslauncher/mdm/server/AnchorNotice.kt").readText()
        assertTrue(notice.contains("GivenWords.LOGIN_UNNAMED -> context.getString(R.string.kid_login_given_unnamed"))
    }
}
