package com.kidslauncher.mdm.portal

import com.kidslauncher.mdm.server.ServerJson
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.LocalDate
import javax.xml.parsers.DocumentBuilderFactory

/** Design 102 Part A: the window's and the entry's rules over `login_rules.json` (the launcher's alone). */
class PortalRulesTest {
    private val rules = ServerJson.parseToJsonElement(javaClass.classLoader!!.getResource("login_rules.json")!!.readText()).jsonObject

    private fun rows(name: String) = rules.getValue(name).jsonArray.map { it.jsonObject }
    private fun JsonObject.str(key: String): String? = get(key)?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
    private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean
    private fun JsonObject.name() = str("name") ?: toString()

    @Test
    fun `navigation`() {
        for (row in rows("navigation")) {
            val sites = row.getValue("sites").jsonObject
            val chain = row["chain"]?.takeIf { it !is JsonNull }?.jsonObject?.let {
                PortalChain(ChainStart.of(it.str("start")!!), it.str("from"), it.bool("from_portal"), it.str("target"))
            }
            val step = row.getValue("step").jsonObject
            val outcome = portalNavigation(
                kind = PortalKind.of(row.str("kind"))!!,
                pause = row.bool("pause"),
                recordedSite = row.str("recorded"),
                sites = PortalSites(
                    portal = sites.getValue("portal").jsonArray.map { it.jsonPrimitive.content }.toSet(),
                    current = sites.str("current"),
                    settled = sites.bool("settled"),
                ),
                chain = chain,
                step = NavStep(StepKind.of(step.str("kind")!!), step.str("site")!!),
            )
            assertEquals(row.name(), row.bool("allow"), outcome.allow)
            assertEquals(row.name(), row.getValue("portal_after").jsonArray.map { it.jsonPrimitive.content }.toSet(), outcome.sites.portal)
        }
    }

    @Test
    fun `sites and schemes`() {
        for (row in rows("sites")) assertEquals(row.str("host"), row.str("site"), siteOf(row.str("host")!!))
        for (row in rows("schemes")) assertEquals(row.str("scheme"), row.str("verdict"), schemeVerdict(row.str("scheme")).name.lowercase())
    }

    @Test
    fun `approve`() {
        for (row in rows("approve")) {
            val input = ApproveInput(
                kind = PortalKind.of(row.str("kind"))!!,
                networkOk = row.bool("network_ok"),
                passes = row.bool("passes"),
                locked = row.bool("locked"),
                windowOpen = row.bool("window_open"),
                requireCode = row.bool("require_code"),
                pause = row.bool("pause"),
                grantLeft = row.bool("grant_left"),
            )
            val result = when (val a = portalApprove(input, PinOutcome.of(row.str("pin")))) {
                Approval.Keypad -> "keypad"
                Approval.Forward -> "forward"
                is Approval.Open -> "open:${a.approved}"
                is Approval.Refuse -> "refuse:${a.reason}"
            }
            assertEquals(row.name(), row.str("result"), result)
        }
    }

    /** Rev 6: the window opening by itself, each row an override of the base (`auto_open_comment`). */
    @Test
    fun `auto open`() {
        for (row in rows("auto_open")) {
            fun flag(key: String, base: Boolean) = row[key]?.jsonPrimitive?.boolean ?: base
            val input = AutoOpenInput(
                partOn = flag("part_on", true),
                captive = flag("captive", true),
                spent = flag("spent", false),
                screenOn = flag("screen_on", true),
                keyguard = flag("keyguard", false),
                locked = flag("locked", false),
                timeRule = flag("time_rule", false),
                inCall = flag("in_call", false),
                windowOpen = flag("window_open", false),
                requireCode = flag("require_code", false),
                pause = flag("pause", false),
                grantLeft = flag("grant_left", false),
                passes = row["passes"]?.jsonPrimitive?.boolean,
            )
            val result = when (val a = portalAutoOpen(input)) {
                AutoOpen.None -> "none"
                AutoOpen.Wait -> "wait"
                AutoOpen.Check -> "check"
                AutoOpen.Spent -> "spent"
                is AutoOpen.Open -> "open:${a.approved}"
            }
            assertEquals(row.name(), row.str("result"), result)
        }
    }

    /** Rev 6 (§6db's Lows): the window in a task of its own, in `:portal`, in Recents while it lives. */
    @Test
    fun `the window's own task`() {
        val ns = "http://schemas.android.com/apk/res/android"
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        val nodes = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest).getElementsByTagName("activity")
        val activities = (0 until nodes.length).map { nodes.item(it) as Element }
        val window = activities.single { it.getAttributeNS(ns, "name") == ".portal.PortalWindowActivity" }
        assertEquals("\${applicationId}.portal", window.getAttributeNS(ns, "taskAffinity"))
        assertEquals(":portal", window.getAttributeNS(ns, "process"))
        assertEquals("false", window.getAttributeNS(ns, "exported"))
        assertEquals("", window.getAttributeNS(ns, "excludeFromRecents"))
        assertEquals("", window.getAttributeNS(ns, "launchMode"))
        assertTrue(activities.none { it !== window && it.getAttributeNS(ns, "taskAffinity") == "\${applicationId}.portal" })
    }

    @Test
    fun `frames and passes`() {
        for (row in rows("frames")) assertEquals(row.toString(), row.bool("document"), frameDocument(row.str("accept"), row.bool("main")))
        fun answer(row: JsonObject, key: String) = row[key]?.takeIf { it !is JsonNull }?.jsonObject?.let {
            CheckAnswer(it.getValue("status").jsonPrimitive.int, it.bool("empty"))
        }
        for (row in rows("passes")) {
            assertEquals(row.name(), row.bool("pass"), portalPasses(answer(row, "google"), answer(row, "cloudflare"), answer(row, "server")))
        }
    }

    @Test
    fun `close`() {
        for (row in rows("close")) {
            val input = CloseInput(
                kind = PortalKind.of(row.str("kind"))!!,
                validated = row.bool("validated"),
                passes = row.bool("passes"),
                elapsedMs = row.getValue("elapsed_ms").jsonPrimitive.long,
                minutes = 10,
                openedInPause = row.bool("opened_in_pause"),
                pauseOn = row.bool("pause_on"),
            )
            assertEquals(row.name(), row.str("outcome"), portalClose(input))
        }
    }

    /** §6dc's Low 1 and Low 2: a window takes only its own opening; the main process ends a window that can't. */
    @Test
    fun `the window's opening and its end from the main process`() {
        val t = 1_794_000_000_000L
        val min = 60_000L
        // Low 1: the start names the snapshot's opening, fresh; the snapshot is taken once.
        assertTrue(portalWindowStarts(t, t, t + 500))
        assertEquals(false, portalWindowStarts(0L, t, t + 500)) // no opening named (a forward's stray)
        assertEquals(false, portalWindowStarts(t, t, t + 61_000)) // stale
        val dir = kotlin.io.path.createTempDirectory("portal").toFile()
        try {
            val snap = PortalSnapshot(openedMs = t, kind = "sign_in", start = "vibb", approved = "none", url = "http://x", minutes = 10, filterOn = false)
            PortalFiles.write(PortalFiles.snapshot(dir), PortalJson.encodeToString(PortalSnapshot.serializer(), snap))
            assertNull(PortalFiles.takeSnapshot(dir, t - 30_000, t + 500)) // a dead card's old opening: left to its own window
            assertEquals(snap, PortalFiles.takeSnapshot(dir, t, t + 500))
            assertNull(PortalFiles.takeSnapshot(dir, t, t + 600)) // taken (a restored or recreated window)
        } finally {
            dir.deleteRecursively()
        }
        // Low 2: when it's due, and the time a late window writes.
        assertEquals(t + 10 * min, portalDueMs(t, 10, null))
        assertEquals(t + 30 * min, portalDueMs(t, 10, t + 30 * min))
        assertEquals(t + 10 * min, portalClosedAt("timeout", t + 12 * min, t, 10, null))
        assertEquals(t + 20 * min, portalClosedAt("closed_by_vibb", t + 25 * min, t, 10, t + 20 * min))
        assertEquals(t + 5 * min, portalClosedAt("closed_by_vibb", t + 5 * min, t, 10, t + 20 * min))
        assertEquals(t + 5 * min, portalClosedAt("passes", t + 5 * min, t, 10, null))
        fun file(closed: Boolean = false, pauseEnd: Long? = null) = PortalSessionFile(
            openedMs = t, closedMs = if (closed) t + min else null, start = "vibb", approved = "none", kind = "sign_in", pauseEndMs = pauseEnd,
        )
        assertNull(portalDue(file(), t + 9 * min, 10, pauseOn = false, closeAll = false))
        assertEquals(PortalDue(t + 10 * min, "timeout"), portalDue(file(), t + 10 * min + 5_000, 10, pauseOn = false, closeAll = false))
        assertNull(portalDue(file(closed = true), t + 20 * min, 10, pauseOn = false, closeAll = true))
        // A pause window: no minutes while its pause lasts; ends at the pause's end, or when the pause is cleared early.
        assertNull(portalDue(file(pauseEnd = t + 60 * min), t + 30 * min, 10, pauseOn = true, closeAll = false))
        assertEquals(PortalDue(t + 30 * min, "closed_by_vibb"), portalDue(file(pauseEnd = t + 60 * min), t + 30 * min, 10, pauseOn = false, closeAll = false))
        assertEquals(PortalDue(t + 60 * min, "closed_by_vibb"), portalDue(file(pauseEnd = t + 60 * min), t + 61 * min, 10, pauseOn = true, closeAll = false))
        // Code QA L1: the session's own minutes, whatever the policy says now (the policy's only for a file without them).
        val own = file().copy(minutes = 30)
        assertNull(portalDue(own, t + 20 * min, 10, pauseOn = false, closeAll = false))
        assertEquals(PortalDue(t + 30 * min, "timeout"), portalDue(own, t + 31 * min, 10, pauseOn = false, closeAll = false))
        assertTrue(sessionOpen(own, t + 20 * min, 10))
        assertEquals(t + 30 * min, sessionDueMs(own, 10))
        assertEquals(t + 10 * min, sessionDueMs(file(), 10))
        // The lock and Part A off: any window opened before the close, at the close.
        assertEquals(PortalDue(t + 2 * min, "closed_by_vibb"), portalDue(file(), t + 2 * min, 10, pauseOn = false, closeAll = true))
        assertNull(portalDue(file(), t - 1_000, 10, pauseOn = false, closeAll = true))
    }

    private fun grantsOf(o: JsonObject) = PortalGrants(
        date = o.str("date")!!,
        left = o.getValue("left").jsonPrimitive.int,
        seen = o.getValue("seen").jsonPrimitive.long,
    )

    @Test
    fun `grants and open sessions`() {
        for (row in rows("grants")) {
            val stored = row["stored"]?.takeIf { it !is JsonNull }?.jsonObject?.let(::grantsOf)
            var g = grantsToday(stored, LocalDate.parse(row.str("today")), row.getValue("grant").jsonPrimitive.long)
            for (take in row.getValue("takes").jsonArray) g = takeGrant(g, take.jsonPrimitive.content)
            assertEquals(row.name(), grantsOf(row.getValue("expect").jsonObject), g)
            assertEquals(row.name(), row.bool("grant_left"), grantLeft(g))
        }
        // The daily count's old pref hands today's unused grants over once (2026-11-18).
        val old = """{"date":"2026-11-18","openings":4,"ms":1200000,"grantUsed":2,"grantOpenings":1,"grantSeen":7}"""
        assertEquals(PortalGrants("2026-11-18", 1, 7), storedGrants(null, old))
        assertEquals(
            PortalGrants("2026-11-18", 0, 7),
            storedGrants(null, """{"date":"2026-11-18","openings":4,"ms":0,"grantUsed":1,"grantOpenings":2,"grantSeen":7}"""),
        )
        assertNull(storedGrants(null, "{not json"))
        assertNull(storedGrants(null, null))
        assertEquals(PortalGrants("2026-11-18", 3, 9), storedGrants("""{"date":"2026-11-18","left":3,"seen":9}""", old))
        val now = 1_794_000_000_000L
        for (row in rows("open_sessions")) {
            val opened = now - row.getValue("opened_ago_ms").jsonPrimitive.long
            val file = PortalSessionFile(
                openedMs = opened,
                closedMs = if (row.bool("closed")) opened + 1_000L else null,
                start = "system", approved = "code", kind = "sign_in",
                pauseEndMs = row["pause_end_in_ms"]?.let { now + it.jsonPrimitive.long },
            )
            assertEquals(row.name(), row.bool("open"), sessionOpen(file, now, row.getValue("minutes").jsonPrimitive.int))
        }
    }

    @Test
    fun `wifi rows and the reopen's match`() {
        for (row in rows("wifi_rows")) {
            val got = wifiRowState(row.bool("part_on"), row.bool("captive"), row.bool("revisit"))
            assertEquals(row.name(), row.str("row"), got.name.lowercase())
        }
        for (row in rows("revisit")) {
            val r = row.getValue("record").jsonObject
            val record = RevisitRecord("http://portal.hotel.example/login", "hotel.example", r.str("ssid"), r.getValue("handle").jsonPrimitive.long, r.getValue("boot").jsonPrimitive.int, r.str("date")!!)
            val got = revisitMatches(record, row.str("today")!!, row.getValue("boot").jsonPrimitive.int, row.getValue("handle").jsonPrimitive.long, row.str("ssid"))
            assertEquals(row.name(), row.bool("match"), got)
        }
        assertNull(PortalRuntime.cleanSsid("<unknown ssid>"))
        assertEquals("Hotel Fjord", PortalRuntime.cleanSsid("\"Hotel Fjord\""))
    }
}
