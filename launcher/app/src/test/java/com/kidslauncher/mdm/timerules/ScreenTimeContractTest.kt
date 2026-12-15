package com.kidslauncher.mdm.timerules

import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.server.dto.ScreenDay
import com.kidslauncher.mdm.server.dto.ScreenDaysAnswer
import com.kidslauncher.mdm.server.dto.ScreenDaysBody
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Design 161 §5: the launcher's side of `contracts/core/screen_time.json` - the day's encoding, the post and the
 * answer, the worst-case day within the limits, D3's four keys and their words, and D16's `weeks` vectors. */
class ScreenTimeContractTest {
    private val contract = ServerJson.parseToJsonElement(
        javaClass.classLoader!!.getResource("screen_time.json")!!.readText(),
    ).jsonObject

    @Test
    fun `the day, the post and the answer encode the contract`() {
        for (key in listOf("day", "today")) {
            val day = ServerJson.decodeFromJsonElement(ScreenDay.serializer(), contract.getValue(key))
            assertEquals(key, contract.getValue(key), ServerJson.encodeToJsonElement(ScreenDay.serializer(), day))
        }
        val post = ServerJson.decodeFromJsonElement(ScreenDaysBody.serializer(), contract.getValue("post"))
        assertEquals(contract.getValue("post"), ServerJson.encodeToJsonElement(ScreenDaysBody.serializer(), post))
        val answer = ServerJson.decodeFromJsonElement(ScreenDaysAnswer.serializer(), contract.getValue("answer"))
        assertEquals(listOf(true, false), answer.days.map { it.stored })
        assertEquals("too_old", answer.days[1].reason)
    }

    @Test
    fun `the worst-case day fits the limits, and eight of them the body`() {
        val limits = contract.getValue("limits").jsonObject
        val worst = ServerJson.decodeFromJsonElement(ScreenDay.serializer(), limits.getValue("worst_day"))
        assertEquals(TOP_APPS.toLong(), limits.getValue("apps_max").jsonPrimitive.long)
        assertEquals(APP_MIN_S, limits.getValue("app_min_s").jsonPrimitive.long)
        assertEquals(LABEL_CHARS.toLong(), limits.getValue("label_chars").jsonPrimitive.long)
        assertEquals(SEND_BATCH.toLong(), limits.getValue("max_days").jsonPrimitive.long)
        assertEquals(TOP_APPS, worst.apps.size)
        assertTrue(worst.apps.all { it.label!!.codePointCount(0, it.label!!.length) == LABEL_CHARS })
        val body = ServerJson.encodeToString(ScreenDaysBody.serializer(), ScreenDaysBody(List(SEND_BATCH) { worst }))
        assertTrue(body.toByteArray().size <= limits.getValue("body_bytes").jsonPrimitive.long)
    }

    @Test
    fun `the four keys of Vibb's own screens, and their words`() {
        val screens = contract.getValue("vibb_screens").jsonArray.map { it.jsonObject }
        assertEquals(listOf(VIBB_HOME, VIBB_MESSAGES, VIBB_PHONE, VIBB_CALENDAR), screens.map { it.getValue("key").jsonPrimitive.content })
        val res = listOf("src/main/res", "app/src/main/res").map(::File).first { it.isDirectory }
        for ((dir, lang) in listOf("values" to "en", "values-nb" to "nb")) {
            val strings = File(res, "$dir/strings.xml").readText()
            for (screen in screens) {
                val name = "screen_time_" + screen.getValue("key").jsonPrimitive.content.replace(':', '_')
                val word = Regex("""<string name="$name">([^<]*)</string>""").find(strings)?.groupValues?.get(1)
                assertEquals("$dir $name", screen.getValue(lang).jsonPrimitive.content, word)
            }
        }
    }

    @Test
    fun `the week vectors`() {
        for (case in contract.getValue("weeks").jsonArray.map { it.jsonObject }) {
            fun longs(key: String) = case.getValue(key).jsonArray.map { it.jsonPrimitive.long }
            val week = weekSummary(longs("days"), longs("previous"))
            val out = case.getValue("out").jsonObject
            val name = case.getValue("case").jsonPrimitive.content
            fun nullable(key: String) = out.getValue(key).takeUnless { it is JsonNull }?.jsonPrimitive?.long
            assertEquals(name, nullable("avg_s"), week.avgS)
            assertEquals(name, out.getValue("total_s").jsonPrimitive.long, week.totalS)
            assertEquals(name, out.getValue("counted").jsonPrimitive.long.toInt(), week.counted)
            assertEquals(name, nullable("change_pct"), week.changePct)
            assertEquals(name, out.getValue("today_only").jsonPrimitive.content.toBoolean(), week.todayOnly)
        }
    }
}
