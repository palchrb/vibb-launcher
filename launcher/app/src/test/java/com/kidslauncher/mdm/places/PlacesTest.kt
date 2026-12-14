package com.kidslauncher.mdm.places

import com.kidslauncher.mdm.server.dto.PolicyZone
import com.kidslauncher.mdm.zones.STILL_SKIP_MAX_MS
import com.kidslauncher.mdm.zones.distanceM
import java.io.File
import java.util.Random
import kotlin.math.cos
import kotlin.math.log10
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 125 step 1 on the phone: the pure rules over `wifi_places.json` (usable APs, who teaches, the accuracy) and in
 * code (pairing, rows, moves, the lookup, zone links, cells, the counts, the codec), a synthetic town whose indoor fixes
 * must hold their 68 % accuracy, design QA H2's rows, and by source the glue's load-bearing lines.
 */
class PlacesTest {
    private val keys = PlaceKeys("test-key-not-a-secret".toByteArray())
    private val moving = MovingSsids.parse(File("src/main/assets/places/moving_ssids.json").readText())
    private val rows = Json.parseToJsonElement(File("src/test/resources/wifi_places.json").readText()).jsonObject
    private fun JsonElement.str() = if (this is JsonNull) null else jsonPrimitive.content
    private fun JsonElement.dbl() = if (this is JsonNull) null else jsonPrimitive.double
    private fun mac(i: Int) = "00:00:5e:00:53:%02x".format(i)
    private val day = 1440

    // --- D4 ---

    @Test
    fun `usable - every row`() {
        for (r in rows["usable"]!!.jsonArray.map { it.jsonObject }) {
            assertEquals(r["why"]!!.str(), r["usable"]!!.jsonPrimitive.boolean, usableAp(r["bssid"]!!.str(), r["ssid"]!!.str(), moving))
        }
    }

    @Test
    fun `usable - every entry of the moving list is moving`() {
        val sections = Json.parseToJsonElement(File("src/main/assets/places/moving_ssids.json").readText()).jsonObject["sections"]!!.jsonObject
        assertTrue("the Norwegian slot is there, empty until seen in the field", sections["norwegian"]!!.jsonObject["exact"]!!.jsonArray.isEmpty())
        var n = 0
        for ((_, section) in sections) {
            fun list(name: String) = section.jsonObject[name]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            val ssids = list("words").map { "My $it 42" } + list("prefixes").map { it + "x1" } + list("suffixes").map { "Kari $it" } +
                list("exact") + list("contains").map { "x$it" } + list("first_words").map { "$it 9" }
            for (ssid in ssids) {
                n++
                assertFalse(ssid, usableAp(mac(1), ssid, moving))
            }
        }
        assertTrue(n > 150)
        assertEquals(listOf("WIFIonICE", "wifionice"), listOf("WIFIonICE", "wifionice").filter { moving.moving(it, mac(1)) })
    }

    @Test
    fun `the connected AP - a dead WifiInfo is no connection`() {
        assertNull(connectedBssid(null))
        assertNull(connectedBssid("02:00:00:00:00:00"))
        assertEquals(mac(1), connectedBssid("00:00:5E:00:53:01"))
    }

    // --- D1, D2 ---

    @Test
    fun `teach - every row`() {
        for (r in rows["teach"]!!.jsonArray.map { it.jsonObject }) {
            val fix = TeachFix(59.9, 10.75, r["accuracy"]!!.dbl()?.toFloat(), r["speed"]!!.dbl()?.toFloat(), 0, r["provider"]!!.str(),
                r["satellites"]!!.dbl()?.toInt(), r["mock"]!!.jsonPrimitive.boolean)
            assertEquals(r["why"]!!.str(), r["teaches"]!!.jsonPrimitive.boolean, teaches(fix, release = r["release"]!!.jsonPrimitive.boolean))
        }
    }

    private fun gps(elapsed: Long, acc: Float = 8f, speed: Float? = 1f, lat: Double = 59.9, lng: Double = 10.75) =
        TeachFix(lat, lng, acc, speed, elapsed, "gps", 9, false)

    /** Each AP its own device (an MLO address each: the documentation block has one five-octet prefix). */
    private fun scan(vararg aps: Pair<Int, Int>, at: Long = 10_000, ssid: (Int) -> String = { "Hus$it" }, freq: Int = 2437) =
        aps.map { (i, rssi) -> ScanAp(mac(i), ssid(i), mac(0x80 + i), freq, rssi, at) }

    @Test
    fun `pairing - the nearest stream fix within a second, the error grows with speed and time`() {
        val h = hear(scan(1 to -50, 2 to -60, at = 10_400), null, keys, moving, emptyMap(), 11_000)
        val stream = listOf(gps(9_000, lat = 59.0), gps(10_000, acc = 6f, speed = 2f, lat = 59.9), gps(11_000, lat = 60.0))
        val s = pairings(h, stream, PAIR_STREAM_MS)
        assertEquals(2, s.size)
        assertTrue(s.all { it.lat == 59.9 })
        assertEquals(6 + 2 * 0.4, s[0].accEff, 1e-6)
        // Nothing within a second of the stream: nothing taught.
        assertTrue(pairings(h, listOf(gps(8_000), gps(12_000)), PAIR_STREAM_MS).isEmpty())
        // A single fix within +-30 s, speed unknown: 1.5 m/s.
        val single = pairings(h, listOf(gps(30_000, acc = 5f, speed = null)), PAIR_SINGLE_MS)
        assertEquals(5 + 1.5 * 19.6, single[0].accEff, 1e-6)
        assertTrue(pairings(h, listOf(gps(41_000)), PAIR_SINGLE_MS).isEmpty())
        // accEff over 40 m teaches nothing.
        assertTrue(pairings(h, listOf(gps(40_000, acc = 20f, speed = 1f)), PAIR_SINGLE_MS).isEmpty())
    }

    @Test
    fun `pairing - the 60 strongest, suspect results and stale scans teach nothing, the cell pairs within 30 s`() {
        val many = hear(scan(*(0 until 80).map { it to -40 - it }.toTypedArray()), null, keys, moving, emptyMap(), 10_000)
        val s = pairings(many, listOf(gps(10_000)), PAIR_STREAM_MS)
        assertEquals(TEACH_APS_MAX, s.size)
        assertEquals(-40, s.maxOf { it.heard.rssi })
        assertEquals(-99, s.minOf { it.heard.rssi })
        // The stale guard: a newer result at the very same level as before is suspect (never taught).
        val six = (1..6).map { it to -40 - 5 * it }
        val first = hear(scan(*six.toTypedArray(), at = 1_000), null, keys, moving, emptyMap(), 1_000)
        val two = six.map { (i, rssi) -> i to if (i <= 2) rssi else rssi - 1 }
        val again = hear(scan(*two.toTypedArray(), at = 5_000), null, keys, moving, first.readings, 5_000)
        assertEquals(listOf(true, true, false, false, false, false), again.heard.map { it.suspect })
        assertFalse("a few repeats are noise (code QA H1)", again.stale)
        assertEquals(4, pairings(again, listOf(gps(5_000)), PAIR_STREAM_MS).size)
        // Five of six repeated (>= 5 and >= 80 % of those heard before): stale, nothing taught.
        val five = six.map { (i, rssi) -> i to if (i <= 5) rssi else rssi - 1 }
        val stale = hear(scan(*five.toTypedArray(), at = 5_000), null, keys, moving, first.readings, 5_000)
        assertTrue(stale.stale)
        assertTrue(pairings(stale, listOf(gps(5_000)), PAIR_STREAM_MS).isEmpty())
        // The same list read twice is no repeat (its own time).
        assertFalse(hear(scan(*six.toTypedArray(), at = 1_000), null, keys, moving, first.readings, 9_000).stale)
        // A still phone: two scans of 30 APs with 2 dB of noise on whole-number levels are not stale.
        val rng = Random(3)
        val levels = (1..30).map { it to -45 - it }
        fun noisy(at: Long) = scan(*levels.map { (i, l) -> i to l + Math.round(rng.nextGaussian() * 2).toInt() }.toTypedArray(), at = at)
        val a = hear(noisy(1_000), null, keys, moving, emptyMap(), 1_000)
        val b = hear(noisy(31_000), null, keys, moving, a.readings, 31_000)
        assertTrue(b.heard.count { it.suspect } <= 15)
        assertFalse(b.stale)
        // The serving cell pairs within 30 s whatever the teacher, without the 40 m cap.
        val cell = Heard(keys.cell("242|01|1001|50001"), "c", "c", Band.CELL, 0, 20_000, kind = RowKind.CELL)
        val withCell = Hearing(listOf(cell), false, emptyMap())
        assertEquals(1, pairings(withCell, listOf(gps(1_000)), PAIR_STREAM_MS).size)
    }

    @Test
    fun `the refusal's reason, a fix too fast, the results paired with the best teacher`() {
        assertNull(teachRefusal(gps(0), release = true))
        assertEquals("nosat", teachRefusal(gps(0).copy(satellites = null), true))
        assertEquals("coarse", teachRefusal(gps(0, acc = 30f), true))
        assertEquals("fast", teachRefusal(gps(0, speed = 4f), true))
        assertEquals("mock", teachRefusal(gps(0).copy(mock = true), true))
        assertEquals("provider", teachRefusal(gps(0).copy(provider = "fused"), true))
        assertTrue(tooFastToTeach(gps(0, speed = 3.5f)))
        assertFalse(tooFastToTeach(gps(0, speed = null)))
        // Code QA M1: only results after the last fire and within the window of the best teacher.
        val h = hear(scan(1 to -50, at = 9_500) + scan(2 to -55, at = 12_000) + scan(3 to -60, at = 4_000), null, keys, moving, emptyMap(), 13_000)
        assertEquals(listOf(h.heard[0]), pairedWith(h.heard, gps(10_000), PAIR_STREAM_MS, 0))
        assertEquals(listOf(h.heard[0], h.heard[1]), pairedWith(h.heard, gps(10_000), PAIR_SINGLE_MS, 5_000))
        assertTrue(pairedWith(h.heard, gps(10_000), PAIR_SINGLE_MS, 12_500).isEmpty())
    }

    @Test
    fun `the attempt's plan - D14's table`() {
        val rows = listOf(
            Triple(AttemptPath.HEARTBEAT, com.kidslauncher.mdm.zones.Motion.MOVED, false) to AttemptPlan.TOGETHER,
            Triple(AttemptPath.HEARTBEAT, com.kidslauncher.mdm.zones.Motion.NO_SENSOR, false) to AttemptPlan.TOGETHER,
            Triple(AttemptPath.HEARTBEAT, com.kidslauncher.mdm.zones.Motion.STILL_SINCE_TRY, false) to AttemptPlan.LEARNED_FIRST,
            Triple(AttemptPath.HEARTBEAT, com.kidslauncher.mdm.zones.Motion.STILL, false) to AttemptPlan.LEARNED_FIRST,
            Triple(AttemptPath.HEARTBEAT, com.kidslauncher.mdm.zones.Motion.STILL, true) to AttemptPlan.TOGETHER,
            Triple(AttemptPath.CONFIRM, com.kidslauncher.mdm.zones.Motion.MOVED, false) to AttemptPlan.GPS_FIRST,
            Triple(AttemptPath.CONFIRM, com.kidslauncher.mdm.zones.Motion.STILL, true) to AttemptPlan.GPS_FIRST,
            Triple(AttemptPath.LOCATE, com.kidslauncher.mdm.zones.Motion.STILL, false) to AttemptPlan.LOCATE,
            Triple(AttemptPath.LOCATE, com.kidslauncher.mdm.zones.Motion.MOVED, true) to AttemptPlan.LOCATE,
        )
        for ((input, plan) in rows) assertEquals("$input", plan, attemptPlan(input.first, input.second, input.third))
    }

    @Test
    fun `lastSeen moves at most once a day, and an unchanged table is the same table`() {
        val row = PlaceRow(RowKind.WIFI, "a", lastSeenMin = 1000)
        val rows = listOf(row, row.copy(key = "b"))
        assertTrue(touchSeen(rows, setOf("a"), 1000 + SEEN_STEP_MIN - 1) === rows)
        assertEquals(listOf(1000 + SEEN_STEP_MIN, 1000), touchSeen(rows, setOf("a"), 1000 + SEEN_STEP_MIN).map { it.lastSeenMin })
    }

    @Test
    fun `the connected AP is added when the results lack it, a metered one goes`() {
        val connected = Connected(mac(9), "Hjemme", -45, 5180, unmetered = true)
        val h = hear(scan(1 to -50, 2 to -60), connected, keys, moving, emptyMap(), 7_000)
        assertEquals(3, h.heard.size)
        assertTrue(h.heard.single { it.connected }.let { it.elapsedMs == 7_000L && it.band == Band.G5 })
        val metered = hear(scan(1 to -50, 9 to -40), connected.copy(unmetered = false), keys, moving, emptyMap(), 7_000)
        assertEquals(1, metered.heard.size)
        assertTrue(metered.heard.none { it.connected })
        assertEquals(2, hear(scan(1 to -50, 2 to -60), connected.copy(bssid = "02:00:00:00:00:00"), keys, moving, emptyMap(), 7_000).heard.size)
    }

    // --- D5-D8 ---

    private fun sighting(i: Int, lat: Double, lng: Double, accEff: Double = 10.0, rssi: Int = -60, freq: Int = 2437) =
        Sighting(hear(listOf(ScanAp(mac(i), "Hus$i", null, freq, rssi, 0)), null, keys, moving, emptyMap(), 0).heard.single(), lat, lng, accEff)

    private val lat0 = 59.9
    private val lng0 = 10.75
    private fun north(m: Double) = lat0 + m / 111_195.0

    @Test
    fun `update - centroid, band floors, occasions and days`() {
        val (r1, c1) = teachRow(null, sighting(1, lat0, lng0), 1000, 20000)
        assertEquals(RowChange.NEW, c1)
        assertEquals(100f, r1.rangeM)
        assertEquals(60f, teachRow(null, sighting(2, lat0, lng0, freq = 5180), 1000, 20000).first.rangeM)
        assertEquals(1, r1.occasions)
        // 20 min later, 40 m north: the centroid moves, no new occasion, the same day.
        val (r2, c2) = teachRow(r1, sighting(1, north(40.0), lng0), 1020, 20000)
        assertEquals(RowChange.TAUGHT, c2)
        assertEquals(20.0, distanceM(lat0, lng0, r2.lat, r2.lng), 0.5)
        assertEquals(1, r2.occasions)
        // 40 min after the last occasion, the next day: an occasion and a day.
        val r3 = teachRow(r2, sighting(1, north(40.0), lng0), 1040, 20001).first
        assertEquals(2, r3.occasions)
        assertEquals(2, r3.days)
        // The range grows to cover a sighting, beyond the floor (never capped below the band's reach).
        val r4 = teachRow(r3, sighting(1, north(200.0), lng0, accEff = 20.0), 1100, 20001).first
        assertTrue(r4.rangeM > 150f)
        // The weight is capped: the newest ~20 sightings dominate.
        var r = r1
        repeat(100) { r = teachRow(r, sighting(1, lat0, lng0), 1000, 20000).first }
        assertEquals(WEIGHT_CAP, r.weight)
    }

    @Test
    fun `update - a move per band, two moves within 60 days block for 60 days, then it restarts`() {
        val home = teachRow(null, sighting(1, lat0, lng0, accEff = 10.0), 1000, 20000).first
        // 2.4 GHz: 300 m beyond the error.
        assertEquals(RowChange.TAUGHT, teachRow(home, sighting(1, north(305.0), lng0, accEff = 10.0), 1100, 20000).second)
        val (moved, c) = teachRow(home, sighting(1, north(320.0), lng0, accEff = 10.0), 1100, 20000)
        assertEquals(RowChange.MOVED, c)
        assertEquals(1, moved.moves)
        assertEquals(1, moved.occasions)
        assertEquals(north(320.0), moved.lat, 1e-9)
        // 5 GHz: 150 m.
        val five = teachRow(null, sighting(2, lat0, lng0, freq = 5180), 1000, 20000).first
        assertEquals(RowChange.MOVED, teachRow(five, sighting(2, north(170.0), lng0, freq = 5180), 1100, 20000).second)
        // A second move within 60 days: blocked for 60 days, a tombstone never taught.
        val (blocked, c2) = teachRow(moved, sighting(1, lat0, lng0), 1200 + 30 * day, 20030)
        assertEquals(RowChange.BLOCKED, c2)
        assertTrue(blocked.blocked(1200 + 89 * day))
        assertEquals(RowChange.SKIPPED, teachRow(blocked, sighting(1, lat0, lng0), 1200 + 31 * day, 20031).second)
        assertFalse(blocked.trusted(1200 + 31 * day))
        // After the block it restarts.
        val (back, c3) = teachRow(blocked, sighting(1, lat0, lng0), 1200 + 91 * day, 20091)
        assertEquals(RowChange.NEW, c3)
        assertEquals(0, back.moves)
        // A move more than 60 days after the last one is a first move again.
        assertEquals(RowChange.MOVED, teachRow(moved, sighting(1, lat0, lng0), 1100 + 61 * day, 20061).second)
    }

    @Test
    fun `prune - unseen 180 days goes, a blocked row stays while blocked, the least recently seen above the cap`() {
        val base = PlaceRow(RowKind.WIFI, "a", lastSeenMin = 0)
        val kept = prune(listOf(base, base.copy(key = "b", lastSeenMin = 10), base.copy(key = "c", blockedUntilMin = ROW_UNSEEN_MIN + 100)), ROW_UNSEEN_MIN + 5)
        assertEquals(listOf("b", "c"), kept.map { it.key })
        val many = (0 until ROWS_MAX + 10).map { base.copy(key = "k$it", lastSeenMin = 1000 + it) }
        val capped = prune(many, 2000)
        assertEquals(ROWS_MAX, capped.size)
        assertFalse(capped.any { it.key == "k0" })
        assertTrue(capped.any { it.key == "k${ROWS_MAX + 9}" })
    }

    // --- D9 ---

    /** A row learned at metres east/north of the origin, trusted (two occasions). */
    private fun learned(i: Int, east: Double, north: Double, range: Float = 100f, occasions: Int = 5, mld: String? = mac(0x80 + i), freq: Int = 2437, ssid: String = "Hus$i"): PlaceRow {
        val h = hear(listOf(ScanAp(mac(i), ssid, mld, freq, -60, 0)), null, keys, moving, emptyMap(), 0).heard.single()
        val (lat, lng) = Town.ll(east, north)
        return PlaceRow(RowKind.WIFI, h.key, h.device, h.network, h.band, lat, lng, 5f, range, occasions, 3, 20000, 0, 0)
    }

    private fun view(vararg aps: Pair<Int, Int>, at: Long = 100_000, now: Long = 100_000, connected: Connected? = null, ssid: (Int) -> String = { "Hus$it" }) =
        scanView(hear(scan(*aps, at = at, ssid = ssid), connected, keys, moving, emptyMap(), now), now, 0)!!

    @Test
    fun `lookup - the fire rule, a partial scan, the fallback not fresh, the oldest time`() {
        val h = hear(scan(1 to -50, 2 to -55, 3 to -60, at = 90_000) + scan(4 to -70, at = 60_000), null, keys, moving, emptyMap(), 100_000)
        assertTrue(scanView(h, 100_000, 0)!!.fresh)
        assertEquals(3, scanView(h, 100_000, 0)!!.heard.size)
        // A fire at 95 s: nothing heard after it.
        assertNull(scanView(h, 100_000, 95_000))
        // A fire at 80 s: three results after it but not 30 s fresh at 125 s - the fallback.
        val fallback = scanView(h, 125_000, 80_000)!!
        assertFalse(fallback.fresh)
        // Two results only: no lookup.
        assertNull(scanView(hear(scan(1 to -50, 2 to -55, at = 0), null, keys, moving, emptyMap(), 0), 0, -1))
        // Over two minutes: none.
        assertNull(scanView(h, 300_000, 0))
        // The fix's time is the oldest used result's.
        val table = listOf(learned(1, 0.0, 0.0), learned(2, 30.0, 0.0), learned(3, 0.0, 30.0))
        val mixed = hear(scan(1 to -50, at = 80_000) + scan(2 to -55, 3 to -60, at = 95_000), null, keys, moving, emptyMap(), 100_000)
        val fix = learnedFix(scanView(mixed, 100_000, 0)!!, table, 0)!!
        assertEquals(80_000L, fix.elapsedMs)
        assertTrue(fix.fresh)
        assertFalse(learnedFix(fallback, table, 0)!!.fresh)
    }

    @Test
    fun `lookup - one network never gives a fix, a 2-2 split none, untrusted and blocked rows count for nothing`() {
        // A mesh: three nodes, one SSID, each its own device.
        val mesh = (1..3).map { learned(it, it * 10.0, 0.0, mld = mac(0x80 + it), ssid = "Mesh") }
        assertNull(learnedFix(view(1 to -40, 2 to -45, 3 to -50, ssid = { "Mesh" }), mesh, 0))
        // Two networks agree: a fix, which doesn't stand alone after a move.
        val two = mesh + learned(4, 30.0, 20.0)
        val fix = learnedFix(view(1 to -40, 2 to -45, 3 to -50, 4 to -60, ssid = { if (it == 4) "Hus4" else "Mesh" }), two, 0)!!
        assertEquals(2, fix.networks)
        assertFalse(standsAlone(fix, movedSinceFresh = true))
        assertTrue(standsAlone(fix, movedSinceFresh = false))
        // A 2-2 split, a kilometre apart: no fix.
        val split = listOf(learned(1, 0.0, 0.0), learned(2, 20.0, 0.0), learned(3, 1000.0, 0.0), learned(4, 1020.0, 0.0))
        assertNull(learnedFix(view(1 to -50, 2 to -50, 3 to -50, 4 to -50), split, 0))
        // 3-1: the three win, and the fix stands alone after a move.
        val three = split + learned(5, 10.0, 20.0)
        assertEquals(3, learnedFix(view(1 to -50, 2 to -50, 3 to -50, 4 to -50, 5 to -50), three, 0)!!.networks)
        val f = learnedFix(view(1 to -50, 2 to -50, 5 to -50, 3 to -50), three, 0)!!
        assertEquals(3, f.networks)
        assertTrue(standsAlone(f, movedSinceFresh = true))
        assertTrue(distanceM(f.lat, f.lng, Town.ll(10.0, 7.0).first, Town.ll(10.0, 7.0).second) < 20)
        // Untrusted (one occasion) and blocked rows don't count.
        val weak = listOf(learned(1, 0.0, 0.0), learned(2, 20.0, 0.0, occasions = 1), learned(3, 0.0, 20.0).copy(blockedUntilMin = 100))
        assertNull(learnedFix(view(1 to -50, 2 to -50, 3 to -50), weak, 0))
    }

    @Test
    fun `lookup - complete link, not single link`() {
        // A chain 0 - 150 - 300 m: single link would join all; complete link leaves out the far end.
        val chain = listOf(learned(1, 0.0, 0.0, range = 80f), learned(2, 150.0, 0.0, range = 80f), learned(3, 300.0, 0.0, range = 80f), learned(4, 10.0, 10.0, range = 80f))
        val fix = learnedFix(view(1 to -50, 2 to -60, 3 to -70, 4 to -55), chain, 0)!!
        val (lat, lng) = Town.ll(0.0, 0.0)
        assertTrue(distanceM(fix.lat, fix.lng, lat, lng) < 90)
        assertFalse(fix.keys.contains(chain[2].key))
    }

    @Test
    fun `lookup - a false five-octet merge is harmless`() {
        // Two neighbours' routers of one vendor share five octets (no MLO): one device, still two networks.
        val a = learned(1, 0.0, 0.0, ssid = "A", mld = null)
        val b = learned(2, 30.0, 0.0, ssid = "B", mld = null)
        assertEquals(a.device, b.device)
        val table = listOf(a, b, learned(0x40, 0.0, 40.0, mld = mac(0x90), ssid = "C"), learned(0x41, 40.0, 40.0, mld = mac(0x91), ssid = "D"))
        val v = scanView(
            hear(
                listOf(
                    ScanAp(mac(1), "A", null, 2437, -40, 100_000), ScanAp(mac(2), "B", null, 2437, -60, 100_000),
                    ScanAp(mac(0x40), "C", mac(0x90), 2437, -65, 100_000), ScanAp(mac(0x41), "D", mac(0x91), 2437, -70, 100_000),
                ),
                null, keys, moving, emptyMap(), 100_000,
            ),
            100_000, 0,
        )!!
        val fix = learnedFix(v, table, 0)!!
        assertTrue(distanceM(fix.lat, fix.lng, a.lat, a.lng) <= fix.accuracyM)
    }

    @Test
    fun `lookup - the connected network weighs double, a suspect result a quarter`() {
        val table = listOf(learned(1, 0.0, 0.0), learned(2, 60.0, 0.0), learned(3, 30.0, 50.0))
        val plain = learnedFix(view(1 to -60, 2 to -60, 3 to -60), table, 0)!!
        val connected = learnedFix(view(1 to -60, 2 to -60, 3 to -60, connected = Connected(mac(1), "Hus1", -60, 2437, true)), table, 0)!!
        val (lat, lng) = Town.ll(0.0, 0.0)
        assertTrue(distanceM(connected.lat, connected.lng, lat, lng) < distanceM(plain.lat, plain.lng, lat, lng))
        val first = hear(scan(1 to -60, 2 to -61, 3 to -62, at = 1_000), null, keys, moving, emptyMap(), 1_000)
        val again = hear(scan(1 to -60, 2 to -64, 3 to -63, at = 5_000), null, keys, moving, first.readings, 5_000)
        val quarter = learnedFix(scanView(again, 5_000, 0)!!, table, 0)!!
        assertTrue(distanceM(quarter.lat, quarter.lng, lat, lng) > distanceM(plain.lat, plain.lng, lat, lng))
    }

    @Test
    fun `accuracy - every row`() {
        for (r in rows["accuracy"]!!.jsonArray.map { it.jsonObject }) {
            val acc = learnedAccuracy(
                r["spread"]!!.jsonPrimitive.double, r["range_med"]!!.jsonPrimitive.double, r["networks"]!!.jsonPrimitive.int,
                r["median_occasions"]!!.jsonPrimitive.int, r["rssi"]!!.jsonPrimitive.int, Band.valueOf(r["band"]!!.str()!!),
                r["stronger_unknown"]!!.jsonPrimitive.int,
            )
            val want = r["accuracy"]!!.dbl()
            if (want == null) assertNull(r["why"]!!.str(), acc) else assertEquals(r["why"]!!.str(), want, acc!!, 0.01)
        }
    }

    // --- D10 ---

    @Test
    fun `cells - an empty list is a miss, three occasions give a fix, a far cell vetoes`() {
        assertNull(cellFix(emptyList(), emptyList(), 0))
        val cell = Heard(keys.cell("242|01|1001|50001"), "c", "c", Band.CELL, 0, 5_000, kind = RowKind.CELL, registered = true)
        val (lat, lng) = Town.ll(0.0, 0.0)
        var row: PlaceRow? = null
        for (t in 0 until 3) row = teachRow(row, Sighting(cell, lat, lng, 10.0), t * 60, 20000 + t).first
        assertEquals(CELL_RANGE_MIN_M, row!!.rangeM)
        assertEquals(3, row.occasions)
        val fix = cellFix(listOf(cell), listOf(row), 200)!!
        assertEquals(PROVIDER_CELL, fix.provider)
        assertEquals(500.0, fix.accuracyM, 0.0)
        assertNull(cellFix(listOf(cell), listOf(row.copy(occasions = 2)), 200))
        // A cell's range is capped at 10 km, and it moves at 20 km.
        val wide = teachRow(row, Sighting(cell, Town.ll(0.0, 15_000.0).first, lng, 10.0), 300, 20004).first
        assertEquals(CELL_RANGE_MAX_M, wide.rangeM)
        assertEquals(RowChange.MOVED, teachRow(row, Sighting(cell, Town.ll(0.0, 25_000.0).first, lng, 10.0), 300, 20004).second)
        // The veto: a Wi-Fi fix 3 km from the learned serving cell (range 500 m + 2 km).
        val far = LearnedFix(Town.ll(0.0, 3_000.0).first, lng, 40.0, 3, 0, true, emptySet())
        assertTrue(cellVetoes(listOf(cell), listOf(row), far, 200))
        assertFalse(cellVetoes(listOf(cell), listOf(row), far.copy(lat = Town.ll(0.0, 2_000.0).first), 200))
        assertFalse(cellVetoes(emptyList(), listOf(row), far, 200))
        // Design 125b step 3a: a cell fix is never fresh.
        assertFalse(fix.fresh)
    }

    @Test
    fun `design 125b C9 - cell_report, every row`() {
        val (lat, lng) = Town.ll(0.0, 0.0)
        val now = 10_000_000_000L
        fun north(m: Double) = Town.ll(0.0, m).first
        for (r in rows["cell_report"]!!.jsonArray.map { it.jsonObject }) {
            val why = r["why"]!!.str()
            val fix = LearnedFix(lat, lng, r["accuracy"]!!.dbl()!!, 1, 0, false, emptySet(), PROVIDER_CELL)
            val vouch = r["vouch_m"]!!.dbl()?.let { SeenFix(north(it), lng, r["vouch_acc"]!!.dbl()!!, now - 30 * 60_000L) }
            val fresh = r["fresh_m"]!!.dbl()?.let { SeenFix(north(it), lng, r["fresh_acc"]!!.dbl()!!, now - r["fresh_age_min"]!!.dbl()!!.toLong() * 60_000L) }
            val got = cellReport(fix, r["still"]!!.jsonPrimitive.boolean, vouch, fresh, now, r["locate"]!!.jsonPrimitive.boolean)
            assertEquals(why, r["verdict"]!!.str(), got.name)
        }
    }

    @Test
    fun `design 125b C9_3 - the last fresh fix's age is elapsed realtime, never the wall clock (code QA L4)`() {
        val (lat, lng) = Town.ll(0.0, 0.0)
        val fix = LearnedFix(lat, lng, 1000.0, 1, 0, false, emptySet(), PROVIDER_CELL)
        val nowElapsed = 50_000_000L
        val hourOld = SeenFix(Town.ll(0.0, 800.0).first, lng, 20.0, nowElapsed - 60 * 60_000L)
        assertEquals(CellVerdict.WITHHOLD, cellReport(fix, false, null, hourOld, nowElapsed, false))
        // A fix of another boot (no elapsed time): its age unknown, nothing held back - whatever the wall clock says.
        assertEquals(CellVerdict.REPORT, cellReport(fix, false, null, hourOld.copy(elapsedMs = null), nowElapsed, false))
        // An elapsed time after now (not this boot's): never under 4 h.
        assertEquals(CellVerdict.REPORT, cellReport(fix, false, null, hourOld.copy(elapsedMs = nowElapsed + 1), nowElapsed, false))
        assertEquals(CellVerdict.REPORT, cellReport(fix, false, null, hourOld.copy(elapsedMs = nowElapsed - STILL_SKIP_MAX_MS), nowElapsed, false))
    }

    // --- D12 ---

    private val home = PolicyZone(7, lat0, lng0, 150)
    private val zones = listOf(LinkZone(home, keys.zone(home)))
    private val homeNet = "0123456789abcdef"

    private fun inside(rows: List<PlaceRow>, min: Int, today: Int) = teachLinks(rows, zones, lat0, lng0, 10.0, homeNet, min, today)

    @Test
    fun `zone link - learned at three inside occasions on two days`() {
        var r = inside(emptyList(), 0, 20000)
        r = inside(r, 10, 20000)
        r = inside(r, 60, 20000)
        assertEquals(2, r.single().occasions)
        assertFalse(r.single().linked(100))
        r = inside(r, day, 20001)
        assertTrue(r.single().linked(day + 1))
        // Not connected inside, or a fix not surely inside: nothing.
        assertEquals(r, teachLinks(r, zones, lat0, lng0, 10.0, null, 2 * day, 20002))
        assertEquals(r, teachLinks(r, zones, north(145.0), lng0, 10.0, homeNet, 2 * day, 20002))
        // Design 138 D7: a heard network name far outside strikes nothing any more (the strikes go by router).
        assertEquals(r, teachLinks(r, zones, north(400.0), lng0, 10.0, null, 2 * day, 20002))
        // A zone moved (another key): its links go.
        val moved = PolicyZone(7, north(10.0), lng0, 150)
        assertTrue(teachLinks(r, listOf(LinkZone(moved, keys.zone(moved))), 0.0, 0.0, 10.0, null, 3 * day, 20003).isEmpty())
    }

    @Test
    fun `zone link - it only renews a still vouch surely inside, never with the refresh due`() {
        // Design 138: the renewal goes through the router (zoneRenews) - the learned link and its router rows.
        val c = Connected(mac(1), "Hus", -45, 5180, true, LinkSecurity.PSK, 7)
        val lc = linkConn(c, keys)!!
        val router = routerOf(c, keys)!!
        fun taught(times: List<Pair<Int, Int>>, binding: String = lc.binding) =
            times.fold(emptyList<PlaceRow>()) { r, (min, today) -> teachLinks(r, zones, lat0, lng0, 10.0, lc.network, min, today, binding, routers = router.keys) }
        val r = taught(listOf(0 to 20000, 60 to 20000, day to 20001))
        val now = day + 10
        val v = Vouched(north(20.0), lng0, 15.0)
        fun renews(rows: List<PlaceRow> = r, vouch: Vouched = v, at: Connected = c, still: Boolean = true, refresh: Boolean = false) =
            zoneRenews(rows, zones, vouch, routerOf(at, keys), linkConn(at, keys), still, refresh, now, emptyList(), emptySet())
        assertTrue(renews())
        assertFalse("after a move (the cabin MiFi)", renews(still = false))
        assertFalse("the daily refresh", renews(refresh = true))
        assertFalse("another network", renews(at = c.copy(ssid = "Annet")))
        assertFalse("another router of the name", renews(at = c.copy(bssid = "00:00:5e:00:54:01")))
        assertFalse("not connected", zoneRenews(r, zones, v, null, null, true, false, now, emptyList(), emptySet()))
        assertFalse("the vouch not surely inside", renews(vouch = Vouched(north(140.0), lng0, 15.0)))
        assertFalse("not yet linked", renews(rows = taught(listOf(0 to 20000))))
        // QA L8: an enterprise learned link never renews a still vouch (no fix to hold its AP - conservative).
        val eap = c.copy(security = LinkSecurity.EAP)
        val eapRows = taught(listOf(0 to 20000, 60 to 20000, day to 20001), linkConn(eap, keys)!!.binding)
        assertFalse(renews(rows = eapRows, at = eap))
        assertTrue(router.keys.isNotEmpty())
    }

    @Test
    fun `the refresh and the teaching budget`() {
        assertFalse(refreshDue(1_000, 1_000 + REFRESH_MS - 1))
        assertTrue(refreshDue(1_000, 1_000 + REFRESH_MS))
        assertTrue("the clock set back", refreshDue(1_000, 500))
        var b: TeachBudget? = null
        repeat(TEACH_PER_DAY) { b = budgetAfterTeach(b, "2026-11-22") }
        assertEquals(0, teachesLeft(b, "2026-11-22"))
        assertEquals(TEACH_PER_DAY, teachesLeft(b, "2026-11-23"))
    }

    // --- D15, D16 ---

    @Test
    fun `loo - the counts per class over 30 days, and the learned contradiction`() {
        val fix3 = LearnedFix(lat0, lng0, 50.0, 3, 1_000, true, emptySet())
        assertEquals(LooClass.THREE to true, leaveOneOut(fix3, north(40.0), lng0))
        assertEquals(LooClass.TWO to false, leaveOneOut(fix3.copy(networks = 2), north(60.0), lng0))
        assertNull(leaveOneOut(null, lat0, lng0))
        var days = countsWith(emptyList(), 20000) { it.loo(LooClass.THREE, true) }
        days = countsWith(days, 20000) { it.loo(LooClass.THREE, false) }
        days = countsWith(days, 20010) { it.loo(LooClass.TWO, true).loo(LooClass.ZONE, true) }
        days = countsWith(days, 20010) { it.copy(contradictions = it.contradictions + 1) }
        assertEquals("loo 3+=1/2 2=1/1 zone=1/1 own=0/0 apple=0/0 mixed=0/0 err own=- apple=- mixed=- contradictions=1 apple_contradictions=0 cell_contradictions=0", countsLine(days))
        assertEquals("loo 3+=0/0 2=1/1 zone=1/1 own=0/0 apple=0/0 mixed=0/0 err own=- apple=- mixed=- contradictions=1 apple_contradictions=0 cell_contradictions=0", countsLine(countsWith(days, 20030) { it }))
        assertTrue(learnedContradiction(fix3, north(600.0), lng0, 1_000 + 9 * 60_000))
        assertFalse("within 500 m", learnedContradiction(fix3, north(400.0), lng0, 1_000))
        assertFalse("more than 10 min", learnedContradiction(fix3, north(600.0), lng0, 1_000 + 11 * 60_000))
        assertFalse("two networks", learnedContradiction(fix3.copy(networks = 2), north(600.0), lng0, 1_000))
        assertTrue(gpsWins(40.0, 40f))
        assertFalse(gpsWins(40.0, 41f))
        assertFalse(gpsWins(40.0, null))
        assertTrue(gpsWins(null, 80f))
    }

    // --- D18 ---

    @Test
    fun `codec - a round trip, another version dropped`() {
        val table = listOf(learned(1, 10.0, 20.0), learned(2, -5.0, 3.0, mld = mac(0x80), freq = 5180).copy(moves = 1, lastMoveMin = 99, blockedUntilMin = 7),
            PlaceRow(RowKind.LINK, keys.zone(home), device = keys.binding(LinkSecurity.PSK, 7), network = homeNet, occasions = 3, days = 2, lastDay = 20001, lastTeachMin = 5, lastSeenMin = 6),
            PlaceRow(RowKind.CELL, keys.cell("x"), "0011223344556677", "0011223344556677", Band.CELL, lat0, lng0, 2f, 600f, 3, 1, 1, 2, 3))
        val bytes = encodeTable(table)
        assertEquals(3 + 1 + 4 + 4 * 71, bytes.size)
        val back = decodeTable(bytes)!!
        assertEquals(table.map { it.copy(lat = 0.0, lng = 0.0) }, back.map { it.copy(lat = 0.0, lng = 0.0) })
        table.zip(back).forEach { (a, b) -> assertTrue(distanceM(a.lat, a.lng, b.lat, b.lng) < 0.02) }
        assertNull("another version", decodeTable(bytes.copyOf().also { it[3] = 2 }))
        assertNull("truncated", decodeTable(bytes.copyOf(bytes.size - 1)))
        assertNull("not ours", decodeTable("nope".toByteArray()))
        assertEquals(emptyList<PlaceRow>(), decodeTable(encodeTable(emptyList())))
    }

    // --- The synthetic town (§8) ---

    /**
     * A town of 24 houses on a 40 m grid and a school, each house a dual-band router (one device by its MLO address,
     * the documentation block having one five-octet prefix), the school six APs of one network. Reach: log-distance,
     * 2.4 GHz -20 dBm at 1 m and exponent 3.3 (heard to ~150 m outdoors), 5 GHz -26 dBm and 3.5, 7/10 dB per wall,
     * 6 dB shadowing; heard down to -92 dBm.
     */
    private class Town(seed: Long) {
        data class Ap(val bssid: String, val ssid: String, val mld: String, val x: Double, val y: Double, val freq: Int, val house: Int)

        val rng = Random(seed)
        val houses = (0 until 24).map { (it % 6) * 40.0 to (it / 6) * 40.0 } + listOf(300.0 to 60.0)
        val aps = houses.indices.flatMap { h ->
            val (hx, hy) = houses[h]
            if (h < 24) {
                val (jx, jy) = rng.nextGaussian() * 5 to rng.nextGaussian() * 5
                listOf(2437 to 2 * h, 5180 to 2 * h + 1).map { (f, i) -> Ap(mac(i), "Hus$h", mac(0x80 + h), hx + jx, hy + jy, f, h) }
            } else {
                (0 until 6).map { k -> Ap(mac(0x30 + k), "Skolen", mac(0xa0 + k), hx - 20 + (k % 3) * 20, hy - 15 + (k / 3) * 30, if (k % 2 == 0) 5180 else 2437, h) }
            }
        }

        fun rssi(ap: Ap, x: Double, y: Double, inHouse: Int?): Double {
            val d = maxOf(1.0, Math.hypot(ap.x - x, ap.y - y))
            val g24 = ap.freq < 3000
            val walls = (if (inHouse != ap.house) 1 else 0) + (if (inHouse != null && inHouse != ap.house) 1 else 0)
            // Walls differ: up to 12 dB more, fixed per AP and room.
            val extra = if (walls == 0) 0.0 else (((ap.bssid.hashCode() * 31 + (inHouse ?: -1) * 17) and 0xff) / 255.0) * 12
            return (if (g24) -20.0 else -26.0) - 10 * (if (g24) 3.3 else 3.5) * log10(d) - walls * (if (g24) 7 else 10) - extra + rng.nextGaussian() * 6
        }

        fun scan(x: Double, y: Double, inHouse: Int?, at: Long): List<ScanAp> =
            aps.mapNotNull { ap -> rssi(ap, x, y, inHouse).takeIf { it >= -92 }?.let { ScanAp(ap.bssid, ap.ssid, ap.mld, ap.freq, it.toInt(), at) } }

        companion object {
            private const val LAT0 = 59.9
            private const val LNG0 = 10.75
            fun mac(i: Int) = "00:00:5e:00:53:%02x".format(i)
            fun ll(x: Double, y: Double) = (LAT0 + y / 111_195.0) to (LNG0 + x / (111_195.0 * cos(Math.toRadians(LAT0))))
        }
    }

    /** Every street of the town: five east-west, five north-south. */
    private val allStreets = listOf(-20.0, 20.0, 60.0, 100.0, 140.0).map { y -> (-40..340 step 10).map { it.toDouble() to y } } +
        listOf(-20.0, 100.0, 220.0, 260.0, 340.0).map { x -> (-20..140 step 10).map { x to it.toDouble() } }

    /** Walks along [streets] on four occasions over three days, GPS within ~10 m, a scan every 10 m. */
    private fun taught(town: Town, streets: List<List<Pair<Double, Double>>> = allStreets): List<PlaceRow> {
        var table = emptyList<PlaceRow>()
        var elapsed = 0L
        for ((walk, min) in listOf(0 to 600, 1 to 900, 2 to day + 600, 3 to 2 * day + 960)) {
            var previous = emptyMap<String, Reading>()
            for (street in streets) for ((x, y) in street) {
                elapsed += 8_000
                val h = hear(town.scan(x, y, null, elapsed), null, keys, moving, previous, elapsed)
                previous = h.readings
                val (lat, lng) = Town.ll(x + town.rng.nextGaussian() * 6, y + town.rng.nextGaussian() * 6)
                val fix = TeachFix(lat, lng, 10f, 1.2f, elapsed, "gps", 9, false)
                table = teach(table, pairings(h, listOf(fix), PAIR_STREAM_MS), min, 20000 + walk).rows
            }
        }
        return table
    }

    /** Indoor fixes in every house: how many, how many within their accuracy, the median error and accuracy. */
    private fun indoor(town: Town, table: List<PlaceRow>, now: Int): List<Pair<Double, Double>> {
        val out = mutableListOf<Pair<Double, Double>>()
        for (h in town.houses.indices) repeat(4) {
            val (hx, hy) = town.houses[h]
            val (x, y) = hx + town.rng.nextGaussian() * 4 to hy + town.rng.nextGaussian() * 4
            val v = scanView(hear(town.scan(x, y, h, 1_000), null, keys, moving, emptyMap(), 1_000), 1_000, 0) ?: return@repeat
            val fix = learnedFix(v, table, now) ?: return@repeat
            val (lat, lng) = Town.ll(x, y)
            out += distanceM(fix.lat, fix.lng, lat, lng) to fix.accuracyM
        }
        return out
    }

    /**
     * The binding row (D9), at home (house 7): a point [dx], [dy] metres from it, indoors in a house with no router of
     * its own and never taught there, whose scans hear home - every fix there is outside a zone of [radius] (smaller than
     * the distance) by the server's rule, `d + a > r`. Returns how many fixes were checked.
     */
    private fun neverInside(town: Town, table: List<PlaceRow>, now: Int, dx: Double, dy: Double, radius: Int): Int {
        val (homeX, homeY) = town.houses[7]
        val (zlat, zlng) = Town.ll(homeX, homeY)
        val homeAps = town.aps.filter { it.house == 7 }.map { it.bssid }.toSet()
        var checked = 0
        repeat(200) {
            val (x, y) = homeX + dx + town.rng.nextGaussian() * 3 to homeY + dy + town.rng.nextGaussian() * 3
            val results = town.scan(x, y, 99, 1_000)
            if (results.none { it.bssid in homeAps }) return@repeat
            val fix = learnedFix(scanView(hear(results, null, keys, moving, emptyMap(), 1_000), 1_000, 0) ?: return@repeat, table, now) ?: return@repeat
            checked++
            val d = distanceM(fix.lat, fix.lng, zlat, zlng)
            assertTrue("($dx, $dy) inside a $radius m zone: d=${d.toInt()} a=${fix.accuracyM.toInt()}", d + fix.accuracyM > radius)
        }
        return checked
    }

    private fun townRows(town: Town, table: List<PlaceRow>, label: String) {
        val now = 3 * day
        val fixes = indoor(town, table, now)
        val within = fixes.count { (err, acc) -> err <= acc }
        val median = { l: List<Double> -> l.sorted()[l.size / 2].toInt() }
        println("synthetic town, $label: ${fixes.size} fixes at ${town.houses.size * 4} indoor points, $within within; median error ${median(fixes.map { it.first })} m, median accuracy ${median(fixes.map { it.second })} m")
        assertTrue("$label: most indoor points give a fix", fixes.size >= town.houses.size * 4 * 0.5)
        assertTrue("$label: 68 %: $within of ${fixes.size}", within >= fixes.size * 0.68)
        // The neighbour 120 m from home is never surely inside a 150 m zone at home.
        assertEquals(120.0, town.houses[10].first - town.houses[7].first, 0.0)
        neverInside(town, table, now, 120.0, 0.0, 150)
        // Code QA H2: houses 50 and 70 m from home that hear home's router, zones just smaller than the distance.
        val near = neverInside(town, table, now, 50.0, 0.0, 45) + neverInside(town, table, now, 0.0, 70.0, 65) +
            neverInside(town, table, now, -35.0, 35.0, 45)
        println("synthetic town, $label: $near fixes near home checked")
        assertTrue("$label: the near houses hear home and get fixes", near >= 50)
    }

    @Test
    fun `the synthetic town - indoor fixes hold their 68 percent, a neighbour is never inside home's zone`() {
        val town = Town(42)
        townRows(town, taught(town), "every street")
        // Taught from one street only (y = 20, past home): every row's position leans to that street.
        townRows(town, taught(town, allStreets.take(2).drop(1)), "one street")
    }

    @Test
    fun `H2 - a moved mesh, a cabin MiFi, a moved lone router give no wrong standing fix`() {
        val town = Town(7)
        var table = taught(town)
        val now = 3 * day
        // A mesh at house 0 (three nodes, one SSID), learned on two occasions from the street.
        val mesh = (0 until 3).map { k -> ScanAp(Town.mac(0x60 + k), "Mesh", Town.mac(0xc0 + k), 2437, -45 - 5 * k, 0) }
        for ((i, min) in listOf(600, 900).withIndex()) {
            val h = hear(mesh.map { it.copy(elapsedMs = i * 1000L) }, null, keys, moving, emptyMap(), i * 1000L)
            val (lat, lng) = Town.ll(0.0, -15.0)
            table = teach(table, pairings(h, listOf(TeachFix(lat, lng, 8f, 0f, i * 1000L, "gps", 9, false)), PAIR_STREAM_MS), min, 20000).rows
        }
        // Moved 2 km: the mesh alone is one network - no fix.
        assertNull(learnedFix(scanView(hear(mesh.map { it.copy(elapsedMs = 5_000) }, null, keys, moving, emptyMap(), 5_000), 5_000, 0)!!, table, now))
        // ... with two unknown networks beside it: still none.
        val strangers = listOf(ScanAp("00:00:5e:00:53:e0", "Ny1", null, 2437, -50, 5_000), ScanAp("00:00:5e:00:53:e1", "Ny2", null, 2437, -55, 5_000))
        assertNull(learnedFix(scanView(hear(mesh.map { it.copy(elapsedMs = 5_000) } + strangers, null, keys, moving, emptyMap(), 5_000), 5_000, 0)!!, table, now))
        // Moved into the town's far corner (house 23): if a fix comes, it is right within its accuracy.
        repeat(20) {
            val (hx, hy) = town.houses[23]
            val scan = town.scan(hx, hy, 23, 5_000) + mesh.map { it.copy(elapsedMs = 5_000) }
            val fix = learnedFix(scanView(hear(scan, null, keys, moving, emptyMap(), 5_000), 5_000, 0)!!, table, now) ?: return@repeat
            val (lat, lng) = Town.ll(hx, hy)
            assertTrue("a wrong standing fix", !standsAlone(fix, true) || distanceM(fix.lat, fix.lng, lat, lng) <= fix.accuracyM)
        }
        // The cabin MiFi: linked to home, then alone at the cabin - no fix; a fire on the drive ends any renewal (design
        // 138 D7: a teaching fix at the cabin strikes its router, `ZoneLinksTest`).
        val mifi = hear(listOf(ScanAp("00:00:5e:00:53:f0", "Hytta", null, 2437, -40, 0)), null, keys, moving, emptyMap(), 0).heard.single()
        assertNull(scanView(Hearing(listOf(mifi), false, emptyMap()), 0, -1))
        val homeZone = PolicyZone(1, Town.ll(40.0, 40.0).first, Town.ll(40.0, 40.0).second, 150)
        val z = listOf(LinkZone(homeZone, keys.zone(homeZone)))
        val mifiConn = Connected("00:00:5e:00:53:f0", "Hytta", -40, 2437, true, LinkSecurity.PSK, 3)
        val mlc = linkConn(mifiConn, keys)!!
        assertEquals(mifi.network, mlc.network)
        val mr = routerOf(mifiConn, keys)!!
        var links = teachLinks(emptyList(), z, homeZone.latitude, homeZone.longitude, 8.0, mifi.network, 0, 20000, mlc.binding, routers = mr.keys)
        links = teachLinks(links, z, homeZone.latitude, homeZone.longitude, 8.0, mifi.network, 60, 20000, mlc.binding, routers = mr.keys)
        links = teachLinks(links, z, homeZone.latitude, homeZone.longitude, 8.0, mifi.network, day, 20001, mlc.binding, routers = mr.keys)
        val vouch = Vouched(homeZone.latitude, homeZone.longitude, 10.0)
        assertTrue(zoneRenews(links, z, vouch, mr, mlc, true, false, day + 1, emptyList(), emptySet()))
        assertFalse(zoneRenews(links, z, vouch, mr, mlc, false, false, day + 1, emptyList(), emptySet()))
        // A moved lone router: one network, no fix; the first GPS fix there moves its row.
        val alone = town.aps.filter { it.house == 23 }.map { ScanAp(it.bssid, it.ssid, it.mld, it.freq, -50, 9_000) }
        assertNull(learnedFix(scanView(hear(alone, null, keys, moving, emptyMap(), 9_000), 9_000, 0) ?: ScanView(emptyList(), true), table, now))
        val lone = table.first { it.network == keys.network("Hus23", it.device) }
        val far = Town.ll(2_000.0, 0.0)
        val moved = teachRow(lone, Sighting(Heard(lone.key, lone.device, lone.network, lone.band, -40, 0), far.first, far.second, 8.0), now, 20003)
        assertEquals(RowChange.MOVED, moved.second)
    }

    // --- Design 125 step 2: the Apple rows (A3, A9) ---

    /** Apple's position for AP [i] at metres east/north, stored at [now] (the month of the epoch's start). */
    private fun appleRows(vararg aps: Triple<Int, Pair<Double, Double>, Int>, now: Int = 0, rows: List<PlaceRow> = emptyList()): List<PlaceRow> =
        storeApple(rows, aps.map { (i, at, acc) -> Town.ll(at.first, at.second).let { (lat, lng) -> AppleAp(mac(i), lat, lng, acc, APPLE_FRESH_MONTHS) } }, emptyList(), keys, now)

    private fun ap(i: Int, east: Double, north: Double, acc: Int = 30) = Triple(i, east to north, acc)

    @Test
    fun `apple - asked only for what the phone lacks, strongest first, at most 40`() {
        val untrusted = learned(2, 0.0, 0.0, occasions = 1)
        val table = listOf(learned(1, 0.0, 0.0), untrusted) + appleRows(ap(3, 0.0, 0.0)) +
            // 4 a tombstone (its own row disagrees).
            reconcileApple(listOf(learned(4, 0.0, 0.0)) + appleRows(ap(4, 900.0, 0.0)), 0).filter { it.kind == RowKind.APPLE }
        val heard = view(1 to -40, 2 to -70, 3 to -45, 4 to -50, 6 to -60, 7 to -55).heard
        // 1 trusted, 3 live, 4 a tombstone: left out; 2 (an untrusted own row), 6 and 7 asked.
        assertEquals(listOf(mac(7), mac(6), mac(2)), appleAsk(heard, table, 0))
        // 90 days on: the Apple row and the tombstone have run out - asked again.
        assertEquals(listOf(mac(3), mac(4), mac(7), mac(6), mac(2)), appleAsk(heard, table, APPLE_ROW_MIN))
        val many = view(*(1..60).map { it to -30 - it }.toTypedArray()).heard
        assertEquals((1..40).map(::mac), appleAsk(many, emptyList(), 0))
    }

    @Test
    fun `apple - the rows stored, a tombstone kept, the cap, the switch off`() {
        val tenth = 60 * 24 * 9
        val rows = storeApple(
            emptyList(),
            listOf(
                AppleAp(mac(1), 59.9, 10.75, 30, 3),
                AppleAp("02:00:5e:00:53:02", 59.9, 10.75, 30, 3),
                AppleAp(mac(3), 59.9, 10.75, 0, 3),
                AppleAp(mac(4), 91.0, 10.75, 30, 3),
                // More months than the server's rule, or fewer than none: no row.
                AppleAp(mac(5), 59.9, 10.75, 30, 4),
                AppleAp(mac(6), 59.9, 10.75, 30, -1),
                // Stale (served while Apple couldn't be asked): a day's grace (code QA M1).
                AppleAp(mac(7), 59.9, 10.75, 30, 0),
            ),
            listOf(mac(8), "02:00:5e:00:53:09"),
            keys,
            tenth,
        )
        val live = rows.filter { it.appleLive(tenth) }
        assertEquals(setOf(keys.ap(mac(1)), keys.ap(mac(7))), live.map { it.key }.toSet())
        assertTrue(live.all { it.kind == RowKind.APPLE && it.rangeM == 30f })
        // Three months left on 1970-01-10: until 1970-04-01 (the server asks Apple again that month).
        assertEquals(monthStartMin(tenth, 3), live.first { it.key == keys.ap(mac(1)) }.lastTeachMin)
        assertEquals(90 * 24 * 60, monthStartMin(tenth, 3))
        assertEquals(tenth + APPLE_STALE_GRACE_MIN, live.first { it.key == keys.ap(mac(7)) }.lastTeachMin)
        assertFalse(live.first { it.key == keys.ap(mac(7)) }.appleLive(tenth + APPLE_STALE_GRACE_MIN))
        // A negative (code QA M2): no position, blocks the ask until the month ends - then asked again.
        val negative = rows.single { it.key == keys.ap(mac(8)) }
        assertFalse(negative.appleLive(tenth))
        assertEquals(monthStartMin(tenth, 1), negative.blockedUntilMin)
        val heard8 = hear(scan(8 to -50), null, keys, moving, emptyMap(), 0).heard
        assertEquals(emptyList<String>(), appleAsk(heard8, rows, tenth))
        assertEquals(listOf(mac(8)), appleAsk(heard8, rows, monthStartMin(tenth, 1)))
        assertEquals(3, rows.size)
        // A clock set back far behind a row's end: not live.
        assertFalse(live.first().appleLive(live.first().lastTeachMin - APPLE_LIVE_MAX_MIN - 1))
        // A tombstone stays one while it blocks; a live row is replaced.
        val stone = reconcileApple(listOf(learned(1, 0.0, 0.0)) + appleRows(ap(1, 900.0, 0.0)), 0)
        assertEquals(0.0, stone.first { it.kind == RowKind.APPLE }.lat, 0.0)
        val again = appleRows(ap(1, 0.0, 0.0), rows = stone)
        assertTrue(again.first { it.kind == RowKind.APPLE }.blocked(0))
        val replaced = appleRows(ap(9, 0.0, 0.0, acc = 50), rows = appleRows(ap(9, 0.0, 0.0, acc = 30)))
        assertEquals(listOf(50f), replaced.filter { it.kind == RowKind.APPLE }.map { it.rangeM })
        // Expired rows go, a tombstone after its block too; at most 3000, the least recently seen out.
        assertTrue(prune(again, APPLE_ROW_MIN).none { it.kind == RowKind.APPLE })
        val crowd = (0 until APPLE_ROWS_MAX + 5).map { PlaceRow(RowKind.APPLE, "k$it", lat = 1.0, lng = 1.0, rangeM = 30f, lastTeachMin = 60 * 24, lastSeenMin = it) }
        val kept = prune(crowd, 0)
        assertEquals(APPLE_ROWS_MAX, kept.size)
        assertTrue(kept.none { it.lastSeenMin < 5 })
        // The switch off drops every Apple row, nothing else.
        assertEquals(listOf(RowKind.WIFI), dropApple(stone).map { it.kind })
        // The store keeps them.
        assertEquals(rows, decodeTable(encodeTable(rows)))
    }

    @Test
    fun `apple - own and Apple rows by trust and agreement`() {
        val now = 0
        val own = listOf(learned(1, 0.0, 0.0, range = 100f), learned(2, 60.0, 0.0), learned(3, 0.0, 60.0))
        val v = view(1 to -50, 2 to -55, 3 to -60)
        val ownFix = learnedFix(v, own, now)!!
        assertEquals(PlaceSource.OWN, ownFix.source)
        assertEquals(PROVIDER_WIFI, ownFix.provider)
        // An untrusted own row doesn't block Apple: Apple's row is used (and asked for while it has none).
        val untrusted = listOf(learned(1, 0.0, 0.0, occasions = 1), learned(2, 60.0, 0.0), learned(3, 0.0, 60.0))
        assertEquals(listOf(mac(1)), appleAsk(v.heard, untrusted, now))
        val mixed = learnedFix(v, untrusted + appleRows(ap(1, 5.0, 5.0)), now)!!
        assertEquals(PlaceSource.MIXED, mixed.source)
        assertEquals(PROVIDER_APPLE, mixed.provider)
        assertEquals(3, mixed.networks)
        // Apple alone.
        val apple = learnedFix(v, appleRows(ap(1, 0.0, 0.0), ap(2, 60.0, 0.0), ap(3, 0.0, 60.0)), now)!!
        assertEquals(PlaceSource.APPLE, apple.source)
        // Trusted and agreeing: the smaller range gives the position (a 100 m own row against Apple's 2.4 GHz floor,
        // 100 m: a tie - the own row).
        val h1 = v.heard.first { it.key == keys.ap(mac(1)) }
        val appleNear = appleRows(ap(1, 40.0, 0.0, acc = 30)).single()
        assertEquals(false, chooseRow(h1, own[0], appleNear, now)!!.second)
        val h5 = hear(scan(1 to -50, freq = 5180), null, keys, moving, emptyMap(), 0).heard.single()
        val own5 = learned(1, 0.0, 0.0, range = 150f, freq = 5180)
        assertEquals(true, chooseRow(h5, own5, appleNear, now)!!.second)
        assertEquals(60f, chooseRow(h5, own5, appleNear, now)!!.first.rangeM)
        // Disagreeing: the own row, and the Apple row a tombstone; an agreeing one never.
        val far = appleRows(ap(1, 400.0, 0.0)).single()
        assertEquals(false, chooseRow(h1, own[0], far, now)!!.second)
        val reconciled = reconcileApple(own + far, now)
        assertTrue(reconciled.first { it.kind == RowKind.APPLE }.blocked(now))
        assertEquals(appleNear, reconcileApple(own + appleNear, now).first { it.kind == RowKind.APPLE })
        // An untrusted own row against it: no tombstone (only ground truth makes one).
        assertEquals(far, reconcileApple(untrusted + far, now).first { it.kind == RowKind.APPLE })
        // An own teach beyond the Apple row's band reach (300 m at 2.4 GHz past the error): a tombstone.
        val (lat, lng) = Town.ll(500.0, 0.0)
        val s = Sighting(h1, lat, lng, 10.0)
        assertTrue(appleTaught(listOf(appleNear), listOf(s), now).single().blocked(now))
        val (nlat, nlng) = Town.ll(200.0, 0.0)
        assertEquals(appleNear, appleTaught(listOf(appleNear), listOf(Sighting(h1, nlat, nlng, 10.0)), now).single())
    }

    @Test
    fun `apple - still means still, the waits, the counts by source`() {
        val vouch = Vouched(59.9, 10.75, 20.0)
        val fix = LearnedFix(59.9, 10.75, 50.0, 3, 0, true, emptySet(), PROVIDER_APPLE, PlaceSource.APPLE)
        val (flat, flng) = Town.ll(60.0, 0.0)
        val off = fix.copy(lat = flat, lng = flng, accuracyM = 30.0)
        val still = com.kidslauncher.mdm.zones.Motion.STILL
        val moved = com.kidslauncher.mdm.zones.Motion.MOVED
        fun step(f: LearnedFix, v: Vouched?, m: com.kidslauncher.mdm.zones.Motion) = wifiVerdict(f, null, m, v, Jump.NONE).step
        assertEquals(WifiStep.RENEW, step(fix, vouch, still))
        assertEquals(WifiStep.REFUSE, step(off, vouch, still))
        assertEquals(WifiStep.USE, step(off, vouch, moved))
        // Design 131: still with no vouch, GPS runs for any unchecked Wi-Fi fix (never withheld); outside the vouch an
        // own fix is refused too.
        assertEquals(WifiStep.GPS, step(off, null, still))
        assertEquals(WifiStep.GPS, step(off.copy(source = PlaceSource.OWN), null, still))
        assertEquals(WifiStep.REFUSE, step(off.copy(source = PlaceSource.OWN), vouch, still))
        assertEquals(WifiStep.USE, step(fix.copy(source = PlaceSource.OWN), vouch, still))
        assertEquals(WifiStep.REFUSE, step(off.copy(source = PlaceSource.MIXED), vouch, still))
        // Still means STILL alone: moved since the vouch with only a failed try after it, Apple may move the phone.
        assertTrue(appleStillMotion(com.kidslauncher.mdm.zones.Motion.STILL))
        assertFalse(appleStillMotion(com.kidslauncher.mdm.zones.Motion.STILL_SINCE_TRY))
        assertFalse(appleStillMotion(com.kidslauncher.mdm.zones.Motion.MOVED))
        assertFalse(appleStillMotion(com.kidslauncher.mdm.zones.Motion.NO_SENSOR))
        // The waits: until the time, a 409 until a policy says on, a wait past a day is a clock set back.
        assertTrue(appleMayAsk(1_000, 0, off = false))
        assertFalse(appleMayAsk(1_000, 2_000, off = false))
        assertFalse(appleMayAsk(1_000, 0, off = true))
        assertTrue(appleMayAsk(1_000, 1_000 + APPLE_WAIT_MAX_MS + 1, off = false))
        // D16 by source, the mean error per source.
        val days = countsWith(emptyList(), 5) { it.looSource(PlaceSource.APPLE, true, 30.0).looSource(PlaceSource.APPLE, false, 90.0).looSource(PlaceSource.OWN, true, 12.0) }
        val line = countsLine(days)
        assertTrue(line, line.contains("own=1/1 apple=1/2 mixed=0/0 err own=12 apple=60 mixed=-"))
    }

    @Test
    fun `the synthetic town with Apple's rows - alone and mixed, a neighbour never inside`() {
        val town = Town(42)
        val now = 3 * day
        // Apple's crowd-sourced positions: off by ~15 m, accuracies 20-80 m.
        val rng = java.util.Random(5)
        val positions = town.aps.map { a ->
            Triple(a.bssid, a.x + rng.nextGaussian() * 15 to a.y + rng.nextGaussian() * 15, 20 + rng.nextInt(60))
        }
        fun apple(rows: List<PlaceRow>) = storeApple(rows, positions.map { (bssid, at, acc) -> Town.ll(at.first, at.second).let { (lat, lng) -> AppleAp(bssid, lat, lng, acc, APPLE_FRESH_MONTHS) } }, emptyList(), keys, now)
        townRows(town, apple(emptyList()), "Apple alone")
        townRows(town, apple(taught(town, allStreets.take(2).drop(1))), "Apple and one street")
        // Every fix from Apple's rows names it.
        val appleOnly = apple(emptyList())
        val providers = town.houses.indices.mapNotNull { h ->
            val (x, y) = town.houses[h]
            scanView(hear(town.scan(x, y, h, 1_000), null, keys, moving, emptyMap(), 1_000), 1_000, 0)?.let { learnedFix(it, appleOnly, now) }?.provider
        }
        assertEquals(setOf(PROVIDER_APPLE), providers.toSet())
    }

    @Test
    fun `source - the Apple ask only on a learned miss with the switch on, the switch from each fresh policy`() {
        val glue = source("places/WifiPlaces.kt")
        // The one ask, behind the switch, the waits and a network (A3); never from the teaching fix or a passive fix.
        assertEquals(1, Regex("""askApple\(app, """).findAll(glue).count())
        assertTrue(glue.contains("if (store == null || !appleAllowed(app)) return null"))
        assertTrue(Regex("""learned\(\) \?: appleFix\(\)""").findAll(glue).count() == 3)
        val teachAlarm = Regex("""internal fun onTeachAlarm\([\s\S]*?\n    }""").find(glue)!!.value
        assertFalse(teachAlarm.contains("apple", ignoreCase = true))
        // The attempt runs only with the network provider off (H1), so the ask does too.
        assertTrue(source("server/LocateCommands.kt").contains("places != null && WifiPlaces.networkOff(lm) ->"))
        assertTrue(source("server/MdmSyncWorker.kt").contains("WifiPlaces.policyAccepted(context, com.kidslauncher.mdm.places.wifiLookupOn(freshPolicy))"))
        assertFalse(source("places/ApplePlan.kt").contains("Log."))
    }

    // --- By source: the glue's load-bearing lines ---

    private fun source(path: String) = File("src/main/java/com/kidslauncher/mdm/$path").readText()

    @Test
    fun `source - no identifier in a log line, no neverForLocation, the clears, no scan with the network provider on`() {
        val glue = source("places/WifiPlaces.kt")
        val text = glue + source("places/PlacesPlan.kt")
        var calls = 0
        for (m in Regex("""Log\.\w\(""").findAll(text)) {
            var depth = 1
            var i = m.range.last + 1
            while (depth > 0) depth += when (text[i++]) { '(' -> 1; ')' -> -1; else -> 0 }
            val call = text.substring(m.range.first, i)
            calls++
            assertFalse(call, Regex("""bssid|ssid|cellId|keys\.|\.key\b|secret|\blat|\blng|\.rows""", RegexOption.IGNORE_CASE).containsMatchIn(call))
        }
        assertTrue(calls > 10)
        assertFalse(File("src/main/AndroidManifest.xml").readText().contains(Regex("""NEARBY_WIFI_DEVICES"\s+android:usesPermissionFlags""")))
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains(".places.WifiPlacesTeachReceiver"))
        // D19: Off, unmanaged and a new enrollment (release, which forget calls) clear the table.
        assertTrue(Regex("""fun clearCachedFix\(context: Context\) \{\s+com\.kidslauncher\.mdm\.zones\.MotionGate\.markMoved\(\)\s+WifiPlaces\.clear\(context, "off"\)""").containsMatchIn(source("server/LocateCommands.kt")))
        assertTrue(source("zones/ZoneWatch.kt").contains("com.kidslauncher.mdm.places.WifiPlaces.clear(app, \"unenrol\")"))
        assertTrue(Regex("""fun forget\(context: Context\) \{\s+val app = context\.applicationContext\s+release\(app\)""").containsMatchIn(source("zones/ZoneWatch.kt")))
        // H1: the attempt (and every scan) only with the network provider off; the teaching fix checks it too.
        assertTrue(source("server/LocateCommands.kt").contains("places != null && WifiPlaces.networkOff(lm) ->"))
        assertEquals(1, Regex("""wm\.startScan\(\)""").findAll(glue).count())
        assertEquals(4, Regex("""scanNow\(""").findAll(glue).count())
        assertTrue(glue.contains("if (snap.results.none { r -> streamMs.any { abs(it - r.elapsedMs) <= PAIR_STREAM_MS } } && networkOff(lm)) {"))
        assertTrue(glue.contains("ZoneWatch.stillOn(context, currentPolicyDecision().policy) && QuickControls.isLocationEnabled(context) && networkOff(lm)"))
        assertEquals("armed and run only when allowed (L2)", 2, Regex("""if \(!teachAllowed\(app, lm\)""").findAll(glue).count())
        // The passive feed teaches against cached results only, never a scan of ours.
        val passive = Regex("""fun offerPassive\([\s\S]*?\n    }""").find(glue)!!.value
        assertFalse(passive.contains("scanNow") || Regex("""[^.]snapshot\(""").containsMatchIn(passive))
        // A blob a healthy key can't open is cleared (code QA M2), a broken key clears, the rest is transient.
        assertTrue(glue.contains("e is AEADBadTagException || e is IllegalArgumentException -> clearLocked(context, \"unreadable\")"))
        assertTrue(glue.contains("Secrets.box.keyBroken() -> clearLocked(context, \"keybroken\")"))
        assertEquals(2, Regex("""notOpened\(context, e\)""").findAll(glue).count())
        // A cancellation is never swallowed by the attempt.
        assertTrue(glue.contains("} catch (e: CancellationException) {\n            throw e"))
        // The motion fire's time reaches the scan rule; a fire arms the teaching fix.
        assertEquals(5L, com.kidslauncher.mdm.zones.MotionFlags().moved(5).movedAtElapsedMs)
        assertTrue(source("zones/ZoneSensors.kt").contains("context?.let { com.kidslauncher.mdm.places.WifiPlaces.armTeach(it) }"))
        assertTrue(source("zones/ZoneSensors.kt").contains("com.kidslauncher.mdm.places.WifiPlaces.offerPassive(context, location)"))
    }


    // --- Design 131: a Wi-Fi fix carries what confirmed it ---

    @Test
    fun `design 131 - checks, every row`() {
        val nowElapsed = 100_000_000L
        val nowTrusted = 1_800_000_000_000L
        val boot = 7
        fun obj(e: JsonElement?) = e?.takeIf { it !is JsonNull }?.jsonObject
        for (r in rows["checks"]!!.jsonArray.map { it.jsonObject }) {
            val why = r["why"]!!.str()!!
            val apple = r["source"]!!.str() == "apple"
            val fix = LearnedFix(lat0, lng0, r["fix_acc"]!!.dbl()!!, 3, nowElapsed, true, emptySet(),
                if (apple) PROVIDER_APPLE else PROVIDER_WIFI, if (apple) PlaceSource.APPLE else PlaceSource.OWN)
            val vouch = r["vouch_m"]!!.dbl()?.let { Vouched(north(it), lng0, r["vouch_acc"]!!.dbl()!!) }
            val last = obj(r["last_gnss"])?.let { g ->
                val ago = g["ago_s"]!!.dbl()!!.toLong() * 1000
                val same = g["same_boot"]!!.jsonPrimitive.boolean
                val fastAgo = g["fast_ago_s"]!!.dbl()?.let { it.toLong() * 1000 }
                LastGnss(north(g["m"]!!.dbl()!!), lng0, g["acc"]!!.dbl()!!, null, nowTrusted - ago, if (same) nowElapsed - ago else 5_000L,
                    if (same) boot else boot - 1, fastAgo?.let { nowTrusted - it }, fastAgo?.let { if (same) nowElapsed - it else 5_000L }, if (same) boot else boot - 1)
            }
            // As the glue judges it: a link check as given, else the last satellite fix of this boot.
            val carried = last?.takeIf { it.bootCount == boot }?.let { TeachFix(it.lat, it.lng, it.accuracyM.toFloat(), null, it.elapsedMs, "gps", null, false) }
            val check = FixCheck.of(r["check"]!!.str()) ?: FixCheck.GNSS.takeIf { gnssConfirms(carried, fix, true) }
            val jump = jumpGate(fix, last, nowTrusted, nowElapsed, boot)
            val verdict = wifiVerdict(fix, check, com.kidslauncher.mdm.zones.Motion.valueOf(r["motion"]!!.str()!!), vouch, jump)
            // Design 145: `sats` null is a fix without the extra; `plan` (TOGETHER) and `supported` (false) optional.
            // Design 160: `acc` is the claim, `cn0` (optional) the max C/N0 - the fix floored as teachFix floors it.
            val gps = obj(r["gps"])?.let { g ->
                val sats = g["sats"]!!.jsonPrimitive.intOrNull
                val cn0 = g["cn0"]?.jsonPrimitive?.intOrNull
                val claim = g["acc"]!!.dbl()!!.toFloat()
                TeachFix(north(g["m"]!!.dbl()!!), lng0, gnssAccuracyFloor(claim, sats, cn0), 0f, nowElapsed, "gps", sats, false, cn0, claim)
            }
            val plan = r["plan"]?.str()?.let { AttemptPlan.valueOf(it) } ?: AttemptPlan.TOGETHER
            val supported = r["supported"]?.jsonPrimitive?.boolean ?: false
            val k = attemptKeep(plan, verdict.step, fix, check, gps, release = true, supported = supported)
            val kept = when (k.kept) {
                Kept.GPS -> "gps"
                Kept.WIFI -> "wifi"
                Kept.RENEW -> "vouch"
                Kept.NONE -> "none"
            }
            assertEquals(why, r["step"]!!.str(), verdict.step.name)
            assertEquals(why, r["kept"]!!.str(), kept)
            assertEquals(why, r["kept_check"]!!.str(), k.check?.wire)
            assertEquals(why, r["disagreed"]!!.jsonPrimitive.boolean, verdict.disagreed || k.disagreed)
            r["held"]?.let { assertEquals(why, it.str(), k.held?.wire) }
        }
    }

    @Test
    fun `design 131 - one rise an attempt, an unchecked fix is never fresh, Locate's short stop only on a link`() {
        val d = Disagreement()
        assertEquals(0L, d.rise())
        // The satellites overrule (D1) and the learned contradiction on the same pair: still one.
        d.mark()
        d.mark()
        assertEquals(1L, d.rise())
        val fix = LearnedFix(lat0, lng0, 40.0, 3, 0, true, emptySet())
        assertFalse(wifiFresh(fix, null))
        assertTrue(wifiFresh(fix, FixCheck.LINK))
        assertTrue(wifiFresh(fix, FixCheck.GNSS))
        assertFalse("the 2-min fallback", wifiFresh(fix.copy(fresh = false), FixCheck.LINK))
        assertTrue(locateStopsShort(fix, FixCheck.LINK))
        assertFalse("unchecked: the long bound", locateStopsShort(fix, null))
        assertFalse(locateStopsShort(fix, FixCheck.GNSS))
        assertFalse(locateStopsShort(fix.copy(accuracyM = 61.0), FixCheck.LINK))
        assertEquals(FixCheck.LINK, FixCheck.of("link"))
        assertNull(FixCheck.of("alone"))
    }

    @Test
    fun `design 131 - the last satellite fix, kept across a reboot, and its speed`() {
        val good = TeachFix(lat0, lng0, 12f, 1f, 1_000, "gps", 8, false)
        val kept = lastGnssWith(null, good, 50_000, 3, release = true)!!
        assertEquals(12.0, kept.accuracyM, 0.0)
        assertEquals(50_000L, kept.trustedMs)
        assertNull("a coarse first fix keeps nothing", lastGnssWith(null, good.copy(accuracyM = 80f), 50_000, 3, true))
        assertEquals("not a satellite fix", kept, lastGnssWith(kept, good.copy(provider = "fused", elapsedMs = 2_000), 60_000, 3, true))
        assertEquals("a mock fix in a release build", kept, lastGnssWith(kept, good.copy(mock = true, elapsedMs = 2_000), 60_000, 3, true))
        assertEquals("an older fix of the same boot", kept, lastGnssWith(kept, good.copy(elapsedMs = 500, lat = north(100.0)), 49_000, 3, true))
        // A fast fix stamps the speed even when too coarse to be the place.
        val fast = lastGnssWith(kept, good.copy(accuracyM = 70f, speedMps = 20f, elapsedMs = 3_000), 70_000, 3, true)!!
        assertEquals(kept.lat, fast.lat, 0.0)
        assertEquals(70_000L, fast.fastTrustedMs)
        assertEquals(3_000L, fast.fastElapsedMs)
        // The stamp rides on with the next good fix.
        val next = lastGnssWith(fast, good.copy(elapsedMs = 4_000, lat = north(50.0)), 71_000, 3, true)!!
        assertEquals(70_000L, next.fastTrustedMs)
        assertEquals(north(50.0), next.lat, 0.0)
        val codec = com.kidslauncher.mdm.server.ServerJson
        assertEquals(next, codec.decodeFromString(LastGnss.serializer(), codec.encodeToString(LastGnss.serializer(), next)))
    }

    @Test
    fun `design 131 - a result on another band or under another name is left out, the band counted`() {
        // Three networks learned at 5 GHz.
        val table = listOf(learned(1, 0.0, 0.0, freq = 5180), learned(2, 30.0, 0.0, freq = 5180), learned(3, 0.0, 30.0, freq = 5180))
        val right = scanView(hear(scan(1 to -50, 2 to -55, 3 to -60, at = 100_000, freq = 5180), null, keys, moving, emptyMap(), 100_000), 100_000, 0)!!
        assertTrue(learnedFix(right, table, 0) != null)
        assertFalse(bandDisagrees(right, table, 0))
        // A row learned at 5 GHz heard at 2412 MHz: left out, and the attempt disagreed.
        val wrong = scanView(hear(scan(1 to -50, 2 to -55, 3 to -60, at = 100_000, freq = 2412), null, keys, moving, emptyMap(), 100_000), 100_000, 0)!!
        assertNull(learnedFix(wrong, table, 0))
        assertTrue("three rows on another band", bandDisagrees(wrong, table, 0))
        // Code QA L1: one row on another band is noise unless it carried the fix.
        val four = table + learned(4, 30.0, 30.0, freq = 5180)
        val oneOff = scanView(hear(scan(1 to -50, 2 to -55, 3 to -60, at = 100_000, freq = 5180) + scan(4 to -65, at = 100_000, freq = 2412), null, keys, moving, emptyMap(), 100_000), 100_000, 0)!!
        assertTrue(learnedFix(oneOff, four, 0) != null)
        assertFalse(bandDisagrees(oneOff, four, 0))
        val carried = scanView(hear(scan(1 to -50, at = 100_000, freq = 5180) + scan(4 to -65, at = 100_000, freq = 2412), null, keys, moving, emptyMap(), 100_000), 100_000, 0)
        if (carried != null) assertTrue(bandDisagrees(carried, four, 0) == (learnedFix(carried, four, 0, checkBand = false) != null))
        // Heard under another name than its row's: left out, not counted (a renamed router).
        val renamed = view(1 to -50, 2 to -55, 3 to -60, ssid = { if (it == 1) "Annet" else "Hus$it" })
        val learned24 = listOf(learned(1, 0.0, 0.0), learned(2, 30.0, 0.0), learned(3, 0.0, 30.0))
        assertEquals(setOf(2, 3).map { keys.ap(mac(it)) }.toSet(), learnedFix(renamed, learned24, 0)!!.keys)
        assertFalse(bandDisagrees(renamed, learned24, 0))
        // A hidden SSID has no name to compare.
        val hidden = view(1 to -50, 2 to -55, 3 to -60, ssid = { if (it == 1) "" else "Hus$it" })
        assertEquals(3, learnedFix(hidden, learned24, 0)!!.keys.size)
    }

    @Test
    fun `design 131 - the link check, bound to the saved network`() {
        val homeZone = PolicyZone(7, lat0, lng0, 150)
        val linkZones = listOf(LinkZone(homeZone, keys.zone(homeZone)))
        val net = keys.network("Hjemme", "")
        val binding = keys.binding(LinkSecurity.PSK, 7)
        var rows = emptyList<PlaceRow>()
        val routers = routerOf(Connected(mac(1), "Hjemme", -45, 5180, true, LinkSecurity.PSK, 7), keys)!!.keys
        for ((min, today) in listOf(0 to 20000, 60 to 20000, day to 20001)) rows = teachLinks(rows, linkZones, lat0, lng0, 10.0, net, min, today, binding, routers = routers)
        val now = day + 10
        val fix = LearnedFix(north(20.0), lng0, 40.0, 3, 0, true, setOf(keys.ap(mac(1))))
        fun conn(bssid: String = mac(1), ssid: String = "Hjemme", security: LinkSecurity = LinkSecurity.PSK, id: Int = 7, unmetered: Boolean = true) =
            Connected(bssid, ssid, -45, 5180, unmetered, security, id)
        // Design 138: the learned link through linkCheck - the neighbours' own fix (the same one here) agreeing.
        fun linkConfirms(f: LearnedFix, c: Connected, r: List<PlaceRow>, z: List<LinkZone>, n: Int) =
            linkCheck(f, routerOf(c, keys), linkConn(c, keys), r, z, n, emptyList(), emptySet(), Rest.Fix(f)) { false } == LinkBy.LEARNED
        assertTrue("PSK, the same id and type", linkConfirms(fix, conn(), rows, linkZones, now))
        // Code QA H1: the same saved network negotiated as WPA3 (a mesh node, another band): still the link.
        assertTrue("the same id seen as SAE", linkConfirms(fix, conn(security = LinkSecurity.SAE), rows, linkZones, now))
        // Code QA M1: no network id is no learned link - neither checked nor taught.
        assertNull(linkConn(conn(id = -1), keys))
        assertFalse(linkConfirms(fix, conn(id = -1), rows, linkZones, now))
        assertFalse("the same name saved anew (a new id)", linkConfirms(fix, conn(security = LinkSecurity.SAE, id = 9), rows, linkZones, now))
        assertFalse("another class (enterprise)", linkConfirms(fix, conn(security = LinkSecurity.EAP), rows, linkZones, now))
        assertFalse("a new id", linkConfirms(fix, conn(id = 8), rows, linkZones, now))
        assertFalse("open or OWE", linkConfirms(fix, conn(security = LinkSecurity.OTHER), rows, linkZones, now))
        assertFalse("metered", linkConfirms(fix, conn(unmetered = false), rows, linkZones, now))
        assertFalse("another network", linkConfirms(fix, conn(ssid = "Venn"), rows, linkZones, now))
        assertFalse("not surely inside", linkConfirms(fix.copy(lat = north(140.0)), conn(), rows, linkZones, now))
        // Design 138: the link holds the router - another band of it confirms, another router of the name does not.
        assertTrue("the router's other band", linkConfirms(fix, conn(bssid = mac(9)), rows, linkZones, now))
        assertFalse("another router (a mesh node of its own prefix)", linkConfirms(fix, conn(bssid = "02:00:5e:00:53:09"), rows, linkZones, now))
        // An enterprise network needs its connected AP among the fix's own rows.
        val eap = keys.binding(LinkSecurity.EAP, 7)
        var eapRows = emptyList<PlaceRow>()
        for ((min, today) in listOf(0 to 20000, 60 to 20000, day to 20001)) eapRows = teachLinks(eapRows, linkZones, lat0, lng0, 10.0, net, min, today, eap, routers = routers)
        assertTrue(linkConfirms(fix, conn(security = LinkSecurity.EAP), eapRows, linkZones, now))
        assertFalse("its AP not in the cluster", linkConfirms(fix, conn(bssid = mac(5), security = LinkSecurity.EAP), eapRows, linkZones, now))
        // Saved anew: the row learns again (3 occasions on 2 days), its strikes kept; the renewal follows the binding.
        val other = keys.binding(LinkSecurity.PSK, 8)
        val again = teachLinks(rows, linkZones, lat0, lng0, 10.0, net, now, 20002, other)
        assertEquals(1, again.single { it.kind == RowKind.LINK }.occasions)
        assertFalse(again.single { it.kind == RowKind.LINK }.linked(now))
        // Code QA M1: the first teach after a boot rebinds a row of the same class, its occasions kept; another class
        // starts over.
        val rebound = teachLinks(rows, linkZones, lat0, lng0, 10.0, net, now, 20002, other, rebind = true)
        assertTrue(rebound.single { it.kind == RowKind.LINK }.linked(now))
        assertEquals(other, rebound.single { it.kind == RowKind.LINK }.device)
        val otherClass = teachLinks(rows, linkZones, lat0, lng0, 10.0, net, now, 20002, keys.binding(LinkSecurity.EAP, 8), rebind = true)
        assertFalse(otherClass.single { it.kind == RowKind.LINK }.linked(now))
        assertTrue(rebindAllowed(lastBoot = 4, lastCount = 6, boot = 5, count = 6, named = 1))
        assertFalse("not the first teach of the boot", rebindAllowed(5, 6, 5, 6, 1))
        assertFalse("a network forgotten or added", rebindAllowed(4, 6, 5, 7, 1))
        assertFalse("two saved networks of that name", rebindAllowed(4, 6, 5, 6, 2))
        assertFalse("nothing known before", rebindAllowed(null, null, 5, 6, 1))
        // The 131 gate: Android lists a WPA2 network with its WPA3 upgrade twice under one id - one saved network.
        val listed = listOf("AndroidWifi" to 0, "AndroidWifi" to 0, "Hjemme" to 1, "Hjemme" to 1, null to 2)
        assertEquals(3 to 1, savedNetworkCounts(listed, "Hjemme"))
        assertEquals(3 to 0, savedNetworkCounts(listed, "Gammel"))
        assertEquals("two saved networks of that name", 4 to 2, savedNetworkCounts(listed + ("Hjemme" to 4), "Hjemme"))
        // One id under two types, and a second id of the same name under another type: two networks of that name.
        val twoOfAName = listOf("Hjemme" to 1, "Hjemme" to 1, "Hjemme" to 5)
        assertEquals(2 to 2, savedNetworkCounts(twoOfAName, "Hjemme"))
        assertFalse(rebindAllowed(4, 2, 5, savedNetworkCounts(twoOfAName, "Hjemme").first, savedNetworkCounts(twoOfAName, "Hjemme").second))
        val v = Vouched(north(20.0), lng0, 15.0)
        fun renews(c: Connected) = zoneRenews(rows, linkZones, v, routerOf(c, keys), linkConn(c, keys), true, false, now, emptyList(), emptySet())
        assertTrue(renews(conn()))
        assertFalse(renews(conn(id = 8)))
    }

    @Test
    fun `design 131 - the synthetic town, home's networks heard 3 km away on 2_4 GHz only`() {
        val town = Town(42)
        val table = taught(town)
        val now = 3 * day
        val (homeX, homeY) = town.houses[7]
        // Home's three strongest networks as heard at home, repeated far away on 2.4 GHz alone, the phone on another network.
        val atHome = town.scan(homeX, homeY, 7, 1_000).sortedByDescending { it.rssi }.take(3)
        assertTrue("a 5 GHz network among them", atHome.any { it.frequencyMhz >= 5000 })
        val far = atHome.map { it.copy(frequencyMhz = 2412, rssi = -50) }
        val friend = Connected("00:00:5e:00:53:f0", "Venn", -40, 2437, true, LinkSecurity.PSK, 3)
        val view = scanView(hear(far, friend, keys, moving, emptyMap(), 1_000), 1_000, 0)!!
        // Code QA L1: counted when two or more rows are on another band, or the one would have carried the fix.
        if (atHome.count { it.frequencyMhz >= 5000 } >= 2) assertTrue("the 5 GHz rows heard at 2.4 GHz", bandDisagrees(view, table, now))
        val fix = learnedFix(view, table, now)
        val fiveGhz = atHome.filter { it.frequencyMhz >= 5000 }.map { keys.ap(normalBssid(it.bssid)!!) }.toSet()
        assertTrue("the 5 GHz rows left out", fix == null || fix.keys.none { it in fiveGhz })
        // Never a link: the phone is on the friend's network.
        val homeZone = PolicyZone(7, Town.ll(homeX, homeY).first, Town.ll(homeX, homeY).second, 150)
        val linkZones = listOf(LinkZone(homeZone, keys.zone(homeZone)))
        val homeNet = keys.network("Hus7", "")
        val binding = keys.binding(LinkSecurity.PSK, 7)
        var links = table
        for ((min, today) in listOf(0 to 20000, 60 to 20000, day to 20001)) {
            links = teachLinks(links, linkZones, homeZone.latitude, homeZone.longitude, 10.0, homeNet, min, today, binding)
        }
        // The 2.4 GHz copies alone make a fix; it is the Wi-Fi alone, and good satellites 3 km away overrule it.
        val only24 = atHome.filter { it.frequencyMhz < 5000 }.ifEmpty { atHome.take(1) } + town.aps.filter { it.house == 8 && it.freq < 5000 }.map {
            ScanAp(it.bssid, it.ssid, it.mld, it.freq, -55, 1_000)
        } + town.aps.filter { it.house == 6 && it.freq < 5000 }.map { ScanAp(it.bssid, it.ssid, it.mld, it.freq, -60, 1_000) }
        val copied = scanView(hear(only24.map { it.copy(rssi = -50) }, friend, keys, moving, emptyMap(), 1_000), 1_000, 0)!!
        val alone = learnedFix(copied, links, now)!!
        assertNull(linkCheck(alone, routerOf(friend, keys), linkConn(friend, keys), links, linkZones, now, emptyList(), emptySet(), Rest.Fix(alone)) { false })
        assertEquals(WifiStep.USE, wifiVerdict(alone, null, com.kidslauncher.mdm.zones.Motion.MOVED, null, Jump.NONE).step)
        val (flat, flng) = Town.ll(homeX + 3_000.0, homeY)
        val satellites = TeachFix(flat, flng, 12f, 0.5f, 1_000, "gps", 8, false)
        val keep = keepBetter(satellites, alone, null, release = true)
        assertFalse(keep.wifi)
        assertTrue(keep.disagreed)
        // The same home networks at home on home's network: the link confirms.
        val atHomeConn = Connected(atHome.first().bssid, "Hus7", -40, 2437, true, LinkSecurity.PSK, 7)
        val homeView = scanView(hear(town.scan(homeX, homeY, 7, 1_000), atHomeConn, keys, moving, emptyMap(), 1_000), 1_000, 0)!!
        val homeFix = learnedFix(homeView, links, now)
        if (homeFix != null && distanceM(homeFix.lat, homeFix.lng, homeZone.latitude, homeZone.longitude) + homeFix.accuracyM <= 150) {
            val withRouter = teachLinks(links, linkZones, homeZone.latitude, homeZone.longitude, 10.0, homeNet, day + 1, 20001, binding, routers = routerOf(atHomeConn, keys)!!.keys)
            assertEquals(LinkBy.LEARNED, linkCheck(homeFix, routerOf(atHomeConn, keys), linkConn(atHomeConn, keys), withRouter, linkZones, now, emptyList(), emptySet(), Rest.Fix(homeFix)) { false })
        }
    }

    @Test
    fun `design 131 - source - every re-send keeps the check, a renewal never upgrades it`() {
        val locate = source("server/LocateCommands.kt")
        assertTrue(locate.contains("QueuedFix(it.latitude, it.longitude, it.accuracy, it.timeMs, it.provider, it.mock, it.elapsedMs, it.bootCount, it.check, supported = it.supported)"))
        assertTrue(locate.contains("QueuedFix(kept.latitude, kept.longitude, kept.accuracy, kept.timeMs, kept.provider, kept.mock, kept.elapsedMs, kept.bootCount, kept.check, kept.satellites, kept.supported, kept.maxCn0, kept.claimedM, kept.sky)"))
        assertEquals(2, Regex("""check = location\.fixCheck\(\),""").findAll(locate).count())
        assertTrue(locate.contains("}.withFixCheck(cached.check)"))
        val sync = source("server/MdmSyncWorker.kt")
        assertTrue(sync.contains("time = q.timeMs\n    }.withFixCheck(q.check)"))
        assertTrue(source("zones/ZoneWatch.kt").contains("    check = fixCheck(),\n    satellites = "))
        assertTrue(source("server/PowerEvents.kt").contains("check = newest.check,"))
        val glue = source("places/WifiPlaces.kt")
        // An unchecked Wi-Fi fix never stamps the fresh fix; one rise an attempt.
        assertTrue(glue.contains("ask.notFresh = !wifiFresh(j.fix, check)"))
        assertEquals(1, Regex("""ZoneWatch\.countWifiDisagreed\(app, disagreement\.rise\(\)\)""").findAll(glue).count())
        // The renewal re-sends the vouch as it is.
        assertTrue(glue.contains("fun renew(): Location? = ask.stillVouch.also {"))
    }

    @Test
    fun `design 131 - the still vouch, a backwards jump, the order after the judging`() {
        // Code QA H2: a still vouch is satellites of teaching quality or a checked Wi-Fi fix.
        assertTrue(stillVouchQualifies("gps", 12f, 8, null, false, true))
        assertFalse("a poor indoor satellite fix", stillVouchQualifies("gps", 40f, 8, null, false, true))
        assertFalse("too few satellites", stillVouchQualifies("gps", 12f, 3, null, false, true))
        assertFalse("satellites unknown", stillVouchQualifies("gps", 12f, null, null, false, true))
        assertFalse("fused", stillVouchQualifies("fused", 5f, 8, null, false, true))
        assertTrue(stillVouchQualifies(PROVIDER_WIFI, 40f, null, "link", false, true))
        assertFalse("the Wi-Fi alone", stillVouchQualifies(PROVIDER_WIFI, 40f, null, null, false, true))
        // Code QA L3: a satellite fix newer than the Wi-Fi fix (its results heard before it) judges no jump.
        val fix = LearnedFix(lat0, lng0, 40.0, 3, 1_000_000, true, emptySet())
        val newer = LastGnss(north(8000.0), lng0, 10.0, null, 0, 1_060_000, 7)
        assertEquals(Jump.NONE, jumpGate(fix, newer, 0, 1_100_000, 7))
        assertEquals(Jump.IMPOSSIBLE, jumpGate(fix, newer.copy(elapsedMs = 900_000), 0, 1_100_000, 7))
        // The order after the judging, per plan.
        val far = TeachFix(north(3000.0), lng0, 12f, 0f, 1_000_000, "gps", 8, false)
        val near = TeachFix(north(30.0), lng0, 45f, 0f, 1_000_000, "gps", 4, false)
        fun keep(plan: AttemptPlan, step: WifiStep, gps: TeachFix?, check: FixCheck? = null) = attemptKeep(plan, step, fix, check, gps, true)
        assertEquals(AttemptKeep(Kept.GPS, disagreed = true), keep(AttemptPlan.TOGETHER, WifiStep.USE, far))
        assertEquals(AttemptKeep(Kept.WIFI, FixCheck.GNSS), keep(AttemptPlan.TOGETHER, WifiStep.USE, near))
        assertEquals(AttemptKeep(Kept.WIFI), keep(AttemptPlan.TOGETHER, WifiStep.GPS, null))
        assertEquals(AttemptKeep(Kept.NONE), keep(AttemptPlan.TOGETHER, WifiStep.REFUSE, null))
        assertEquals(AttemptKeep(Kept.GPS), keep(AttemptPlan.TOGETHER, WifiStep.REFUSE, near))
        // LEARNED_FIRST: a used fix runs no GPS; its else branch keeps as TOGETHER does.
        assertFalse(runsGps(AttemptPlan.LEARNED_FIRST, WifiStep.USE))
        assertFalse(runsGps(AttemptPlan.LEARNED_FIRST, WifiStep.RENEW))
        assertTrue(runsGps(AttemptPlan.LEARNED_FIRST, WifiStep.GPS))
        assertTrue(runsGps(AttemptPlan.LEARNED_FIRST, null))
        assertEquals(AttemptKeep(Kept.WIFI, FixCheck.LINK), keep(AttemptPlan.LEARNED_FIRST, WifiStep.USE, null, FixCheck.LINK))
        assertEquals(AttemptKeep(Kept.RENEW), keep(AttemptPlan.LEARNED_FIRST, WifiStep.RENEW, null))
        assertEquals(AttemptKeep(Kept.GPS, disagreed = true), keep(AttemptPlan.LEARNED_FIRST, WifiStep.GPS, far))
        assertEquals(AttemptKeep(Kept.WIFI), keep(AttemptPlan.LEARNED_FIRST, WifiStep.GPS, null))
        assertEquals(AttemptKeep(Kept.GPS), keep(AttemptPlan.LEARNED_FIRST, WifiStep.REFUSE, near))
        // GPS_FIRST: GPS when it came (no D1 count), else the fix - unchecked when it needed GPS.
        assertEquals(AttemptKeep(Kept.GPS), keep(AttemptPlan.GPS_FIRST, WifiStep.USE, far))
        assertEquals(AttemptKeep(Kept.WIFI), keep(AttemptPlan.GPS_FIRST, WifiStep.GPS, null))
        assertEquals(AttemptKeep(Kept.NONE), keep(AttemptPlan.GPS_FIRST, WifiStep.REFUSE, null))
        assertEquals(AttemptKeep(Kept.RENEW), keep(AttemptPlan.GPS_FIRST, WifiStep.RENEW, null))
        // LOCATE: stops short on a link fix only; then keeps as TOGETHER does.
        assertTrue(locateStopsShort(fix, FixCheck.LINK))
        assertFalse(locateStopsShort(fix, null))
        assertEquals(AttemptKeep(Kept.WIFI, FixCheck.LINK), keep(AttemptPlan.LOCATE, WifiStep.USE, null, FixCheck.LINK))
        assertEquals(AttemptKeep(Kept.GPS, disagreed = true), keep(AttemptPlan.LOCATE, WifiStep.USE, far))
        assertEquals(AttemptKeep(Kept.NONE), attemptKeep(AttemptPlan.LOCATE, null, null, null, null, true))
    }

    // --- Design 145: a weak GPS fix never beats the router ---

    @Test
    fun `design 145 - counted, strong, the stream's pick, the glue`() {
        fun g(acc: Float, sats: Int?) = TeachFix(lat0, lng0, acc, 0f, 1_000, "gps", sats, false)
        assertFalse(gpsCounted(g(10f, 0)))
        assertFalse(gpsCounted(g(10f, null)))
        assertTrue(gpsCounted(g(10f, 1)))
        assertTrue(gpsStrong(g(25f, 5), true))
        assertFalse("over 25 m", gpsStrong(g(26f, 13), true))
        assertFalse("4 satellites", gpsStrong(g(13f, 4), true))
        assertFalse("fused", gpsStrong(g(13f, 8).copy(provider = "fused"), true))
        // D6: against a Wi-Fi fix the most accurate counted fix; without one the most accurate of all.
        assertEquals(1, streamPick(listOf(g(18f, 0), g(18f, 7)), preferCounted = true))
        assertEquals(1, streamPick(listOf(g(7f, 0), g(6f, 6)), preferCounted = true))
        assertEquals(0, streamPick(listOf(g(66f, 0)), preferCounted = true))
        assertEquals(1, streamPick(listOf(g(7f, 0), g(60f, 6)), preferCounted = true))
        assertEquals(0, streamPick(listOf(g(7f, 0), g(60f, 6)), preferCounted = false))
        assertNull(streamPick(emptyList(), preferCounted = true))
        // The default keeps every caller as it was: no support, today's choice.
        val link = LearnedFix(lat0, lng0, 60.0, 3, 1_000, true, emptySet())
        val weak = TeachFix(north(170.0), lng0, 47f, 0f, 1_000, "gps", 10, false)
        assertEquals(Keep(false, null), keepBetter(weak, link, FixCheck.LINK, true))
        assertEquals(Keep(true, FixCheck.LINK, held = Held.WEAK), keepBetter(weak, link, FixCheck.LINK, true, supported = true))
        assertEquals("support counts only with a link check", Keep(false, null), keepBetter(weak, link, null, true, supported = true))
        // The glue: the attempt hands the keep its support and a counted pick; judged reads the router fix's own.
        val glue = source("places/WifiPlaces.kt")
        assertTrue(glue.contains("val gps = run?.pick(preferCounted = j != null && j.verdict.step != WifiStep.REFUSE, strongFirst = j?.supported == true && j.verdict.step != WifiStep.REFUSE)"))
        assertTrue(glue.contains("attemptKeep(asPlan, j?.verdict?.step, j?.fix, j?.check, gps?.let(::teachFix), release, j?.supported == true, gnss?.let(::teachFix), GpsVs.extras(app))"))
        assertTrue(glue.contains("val supported = check == FixCheck.LINK && (if (fix.router) fix.neighbours else rest is Rest.Fix)"))
        assertTrue(source("places/ZoneLinks.kt").contains("router = true, neighbours = rest is Rest.Fix,"))
        // QA H1: the span is stamped before the request, closed on a failed start and at the stop.
        val stream = Regex("""private class GpsStream[\s\S]*?\n    }""").find(glue)!!.value
        assertTrue(Regex("""val opened = spanOpened\(duration\)[\s\S]*?lm\.requestLocationUpdates""").containsMatchIn(stream))
        assertTrue(Regex("""catch \(e: Exception\) \{\s+spanClosed\(opened\)""").containsMatchIn(stream))
        assertTrue(Regex("""fun stop\(\) \{\s+runCatching \{ lm\.removeUpdates\(this\) \}\s+span\?\.let\(::spanClosed\)""").containsMatchIn(stream))
        assertTrue(Regex("""\} finally \{\s+stream\.stop\(\)""").containsMatchIn(glue))
        // D8 (code QA M1): a weak teaching fix is dropped only on a linked router.
        assertTrue(teachKeeps(strong = true, onLinkedRouter = true))
        assertFalse(teachKeeps(strong = false, onLinkedRouter = true))
        assertTrue("off the router a departure still shows", teachKeeps(strong = false, onLinkedRouter = false))
        assertTrue(glue.contains("if (teachKeeps(strong, !strong && runCatching { onLinkedRouter(app, store) }.getOrDefault(false))) {"))
        assertTrue(Regex("""\} else \{\s+(//[^\n]*\s+)*stampHeld\(run\)\s+Log\.i\(LOG_TAG, "teaching fix weak, not kept"\)""").containsMatchIn(glue))
        // D9 (code QA M1): only a run the keep held back is skipped as last-known; the streams themselves never stamp.
        assertTrue(keepHeldGps(AttemptKeep(Kept.WIFI, FixCheck.LINK, held = Held.WEAK), gpsCame = true))
        assertTrue("Wi-Fi kept over a GPS fix", keepHeldGps(AttemptKeep(Kept.WIFI), gpsCame = true))
        assertTrue(keepHeldGps(AttemptKeep(Kept.RENEW), gpsCame = true))
        assertFalse(keepHeldGps(AttemptKeep(Kept.GPS), gpsCame = true))
        assertFalse("no GPS fix came", keepHeldGps(AttemptKeep(Kept.WIFI), gpsCame = false))
        assertTrue(glue.contains("if (run != null && keepHeldGps(k, gps != null)) stampHeld(run)"))
        assertEquals(3, Regex("""stampHeld\(""").findAll(glue).count())
        assertFalse(stream.contains("ownNewestFixElapsedMs"))
        // Code QA L2: a strong fix first where strength decides.
        assertEquals(1, streamPick(listOf(g(10f, 4), g(20f, 6)), preferCounted = true, strongFirst = true))
        assertEquals(0, streamPick(listOf(g(10f, 4), g(20f, 6)), preferCounted = true))
        assertEquals("no strong one: the counted", 1, streamPick(listOf(g(10f, 0), g(40f, 6)), preferCounted = false, strongFirst = true))
        // Code QA L1: the gnss check reads the stream's most accurate fix, not the counted one weighed - design 160
        // D-extra: of those that may check (a fix without the satellites extra may; one counting 0 never does).
        val unchecked = LearnedFix(lat0, lng0, 40.0, 3, 1_000, true, emptySet())
        val counted = TeachFix(north(120.0), lng0, 45f, 0f, 1_000, "gps", 6, false)
        val witness = TeachFix(north(20.0), lng0, 8f, 0f, 1_000, "gps", null, false)
        assertEquals(Keep(true, null), keepBetter(counted, unchecked, null, true))
        assertEquals(Keep(true, FixCheck.GNSS), keepBetter(counted, unchecked, null, true, gnss = witness))
        assertEquals(Keep(true, null), keepBetter(counted, unchecked, null, true, gnss = witness.copy(satellites = 0)))
        assertTrue(glue.contains("val gnss = run?.checker()"))
    }

    // --- Design 160: a GNSS signal floor ---

    /** A `gps` fix as teachFix makes it: [claim] the platform's accuracy, floored by its signal. */
    private fun sat(claim: Float?, sats: Int?, cn0: Int?, m: Double = 0.0, elapsed: Long = 1_000) =
        TeachFix(north(m), lng0, gnssAccuracyFloor(claim, sats, cn0), 0f, elapsed, "gps", sats, false, cn0, claim)

    @Test
    fun `design 160 - weak and its floor, row for row (section 4) and at the edges`() {
        // (satellites, max C/N0, claim) -> weak, floored
        val table = listOf(
            Triple(Triple(5, 26, 8f), true, 50f), // 12-14 09:20, 20+ m off
            Triple(Triple(5, 25, 8f), true, 50f), // 11-23 07:57, 30-40 m off
            Triple(Triple(13, 29, 14f), true, 50f), // the cost
            Triple(Triple(13, 31, 13f), false, 13f), // about right
            Triple(Triple(7, 32, 18f), false, 18f),
            Triple(Triple(22, 34, 21f), false, 21f),
            Triple(Triple(6, 33, 6f), false, 6f),
            Triple(Triple(13, 34, 24f), false, 24f),
            Triple(Triple(11, 33, 35f), false, 35f),
            Triple(Triple(6, 40, 114f), false, 114f),
            Triple(Triple(6, 36, 144f), false, 144f),
            Triple(Triple(5, 27, 131f), true, 131f),
            Triple(Triple(7, 29, 73f), true, 73f),
            Triple(Triple(6, 27, 80f), true, 80f),
            Triple(Triple(10, 31, 47f), false, 47f),
            Triple(Triple(12, 30, 63f), false, 63f),
            Triple(Triple(11, 32, 38f), false, 38f),
        )
        for ((sig, weak, floored) in table) {
            val (sats, cn0, claim) = sig
            assertEquals("$sig", weak, gnssWeak(sats, cn0))
            assertEquals("$sig", floored, gnssAccuracyFloor(claim, sats, cn0)!!, 0f)
        }
        assertNull("0/0/0@66: uncounted, 145 D1's", gnssWeak(0, 0))
        assertEquals(66f, gnssAccuracyFloor(66f, 0, 0)!!, 0f)
        assertNull("no extra at all", gnssWeak(null, null))
        assertEquals(false, gnssWeak(6, 30))
        assertEquals("max C/N0 missing: the satellites alone", true, gnssWeak(5, null))
        assertEquals(false, gnssWeak(6, null))
        assertNull("no accuracy stays none", gnssAccuracyFloor(null, 5, 26))
        assertEquals("idempotent", 50f, gnssAccuracyFloor(gnssAccuracyFloor(8f, 5, 26), 5, 26)!!, 0f)
        // A positional fix reads its accuracy as its claim; a floored one keeps its claim.
        assertEquals(12f, TeachFix(lat0, lng0, 12f, null, 0, "gps", 8, false).claim()!!, 0f)
        assertEquals(8f, sat(8f, 5, 26).claim()!!, 0f)
        assertEquals(50f, sat(8f, 5, 26).accuracyM!!, 0f)
    }

    @Test
    fun `design 160 - a stream's uncounted fixes share its sky`() {
        assertEquals(listOf(true, true), streamWeak(listOf(sat(9f, 0, 0), sat(8f, 5, 26))))
        assertEquals(listOf(false, false), streamWeak(listOf(sat(7f, 0, 0), sat(6f, 6, 33))))
        assertEquals("a lone uncounted fix stays unknown", listOf(false), streamWeak(listOf(sat(66f, 0, 0))))
        assertEquals("after a weak one", listOf(true, true), streamWeak(listOf(sat(8f, 5, 26), sat(9f, 0, 0))))
        assertEquals("the first counted fix after it decides", listOf(false, false, true), streamWeak(listOf(sat(9f, 0, 0), sat(12f, 13, 34), sat(8f, 5, 26))))
        assertEquals(listOf(1, 1, 2), streamSky(listOf(sat(9f, 0, 0), sat(12f, 13, 34), sat(8f, 5, 26))))
        assertEquals("extras absent: nothing counted", listOf(null, null), streamSky(listOf(sat(9f, null, null), sat(8f, null, null))))
    }

    @Test
    fun `design 160 - teaching, strong, the keep's slot and the still vouch read the floor`() {
        val nine20 = sat(8f, 5, 26)
        assertEquals("09:20: the floor alone takes it out", "weak", teachRefusal(nine20, true))
        assertFalse(teaches(nine20, true))
        assertFalse(gpsStrong(nine20, true))
        assertFalse("on a linked router the teaching fix doesn't keep it", teachKeeps(gpsStrong(nine20, true), onLinkedRouter = true))
        assertEquals("4 satellites stay nosat", "nosat", teachRefusal(sat(8f, 4, 40), true))
        assertEquals("a claim of 30 stays coarse", "coarse", teachRefusal(sat(30f, 5, 26), true))
        assertEquals("C/N0 alone", "weak", teachRefusal(sat(14f, 13, 29), true))
        assertNull(teachRefusal(sat(13f, 13, 31).copy(speedMps = 1f), true))
        // QA M2: a weak kept fix re-read from the slot judges as the Location did.
        val kept = com.kidslauncher.mdm.zones.QueuedFix(lat0, lng0, 50f, 1_000, "gps", satellites = 5, maxCn0 = 26, claimedM = 8f)
        val reread = teachFixOf(kept)
        assertEquals(50f, reread.accuracyM!!, 0f)
        assertEquals(8f, reread.claim()!!, 0f)
        assertEquals("weak", teachRefusal(reread, true))
        assertFalse(gpsStrong(reread, true))
        assertEquals("an old row without the claim reads its accuracy", 50f, teachFixOf(kept.copy(claimedM = null)).claim()!!, 0f)
        assertEquals("a Wi-Fi fix as it is", 40f, teachFixOf(kept.copy(provider = PROVIDER_WIFI, accuracy = 40f, satellites = null, maxCn0 = null, claimedM = null)).accuracyM!!, 0f)
        // A floored fix is no still vouch (its reported accuracy is the floored one).
        assertFalse(stillVouchQualifies("gps", 50f, 5, null, false, true))
        assertTrue(stillVouchQualifies("gps", 13f, 13, null, false, true))
    }

    @Test
    fun `design 160 D4 - a weak checker confirms only inside the Wi-Fi fix, on its claim`() {
        val wifi = LearnedFix(lat0, lng0, 60.0, 3, 1_000, true, emptySet())
        assertTrue("a non-weak checker claiming 8, as today", gnssConfirms(sat(8f, 9, 38, m = 60.0), wifi, true))
        assertTrue(gnssConfirms(sat(8f, 9, 38, m = 67.0), wifi, true))
        assertTrue("weak, inside", gnssConfirms(sat(8f, 5, 26, m = 55.0), wifi, true))
        assertFalse("weak, outside the Wi-Fi fix", gnssConfirms(sat(8f, 5, 26, m = 65.0), wifi, true))
        assertFalse("a claim of 60 checks nothing", gnssConfirms(sat(60f, 9, 38, m = 10.0), wifi, true))
        assertTrue("a claim of 50 still does", gnssConfirms(sat(50f, 9, 38, m = 10.0), wifi, true))
        // The carried check: LastGnss stores the claim and the signal, judged's gnssNow reads them.
        val stored = lastGnssWith(null, sat(8f, 5, 26, m = 55.0), 50_000, 3, true)!!
        assertEquals(8.0, stored.accuracyM, 0.0)
        assertEquals(5, stored.satellites)
        assertEquals(26, stored.maxCn0)
        fun carried(l: LastGnss) = TeachFix(l.lat, l.lng, l.accuracyM.toFloat(), l.speedMps, l.elapsedMs, "gps", l.satellites, false, l.maxCn0)
        assertTrue(gnssConfirms(carried(stored), wifi, true))
        assertFalse(gnssConfirms(carried(lastGnssWith(null, sat(8f, 5, 26, m = 65.0), 50_000, 3, true)!!), wifi, true))
        assertTrue("a non-weak stored fix within its claim + W", gnssConfirms(carried(lastGnssWith(null, sat(8f, 9, 38, m = 65.0), 50_000, 3, true)!!), wifi, true))
        assertTrue("an old row without a signal: as today", gnssConfirms(carried(stored.copy(lat = north(65.0), satellites = null, maxCn0 = null)), wifi, true))
        // The overrule on the claim with >= 6 satellites, the distance on the floored accuracy.
        assertTrue(gpsOverrules(sat(14f, 13, 29, m = 3_000.0), wifi, true))
        assertFalse(gpsOverrules(sat(8f, 5, 26, m = 3_000.0), wifi, true))
        assertFalse(gpsOverrules(sat(14f, 13, 29, m = 400.0), wifi, true))
        assertFalse("a claim over 25", gpsOverrules(sat(30f, 13, 38, m = 3_000.0), wifi, true))
    }

    @Test
    fun `design 160 D-extra - a fix counting no satellite never checks, a fix without the extra as before`() {
        val wifi = LearnedFix(lat0, lng0, 60.0, 3, 1_000, true, emptySet())
        // The owner's log, 2026-12-14 19:23: sig=0/0/0@33, then "wifi fix check=gnss" - no more.
        assertFalse(gnssConfirms(sat(33f, 0, 0, m = 20.0), wifi, true))
        assertFalse(gnssConfirms(sat(8f, 0, null, m = 0.0), wifi, true))
        assertTrue("extras absent: unchanged", gnssConfirms(sat(33f, null, null, m = 20.0), wifi, true))
        assertTrue("a counted fix: unchanged", gnssConfirms(sat(12f, 9, 38, m = 20.0), wifi, true))
        // The carried check: a 0-satellite fix never becomes the stored place; its speed still stamps.
        assertNull(lastGnssWith(null, sat(33f, 0, 0), 50_000, 3, true))
        val prev = lastGnssWith(null, sat(12f, 9, 38, elapsed = 1_000), 50_000, 3, true)!!
        assertEquals(prev, lastGnssWith(prev, sat(10f, 0, 0, m = 100.0, elapsed = 2_000), 51_000, 3, true))
        val fast = lastGnssWith(prev, sat(10f, 0, 0, m = 100.0, elapsed = 2_000).copy(speedMps = 20f), 51_000, 3, true)!!
        assertEquals(prev.lat, fast.lat, 0.0)
        assertEquals(51_000L, fast.fastTrustedMs)
        assertEquals("extras absent: stored as before", 33.0, lastGnssWith(null, sat(33f, null, null), 50_000, 3, true)!!.accuracyM, 0.0)
        assertEquals("a counted fix: stored as before", 12.0, prev.accuracyM, 0.0)
        // The stream's checker: the most accurate that may check.
        assertEquals(1, checkerPick(listOf(sat(5f, 0, 0), sat(12f, 13, 34))))
        assertEquals("extras absent may check", 0, checkerPick(listOf(sat(5f, null, null), sat(12f, 13, 34))))
        assertNull(checkerPick(listOf(sat(33f, 0, 0))))
    }

    @Test
    fun `design 160 - source - the floor at every source, the stream's sky, the teaching run's pair`() {
        val glue = source("places/WifiPlaces.kt")
        val stream = Regex("""private class GpsStream[\s\S]*?\n    }""").find(glue)!!.value
        assertTrue(stream.contains("fixes += floored(location)"))
        assertTrue(Regex("""val all = floorStream\(stream\.all\(\)\)\s+noteGnss\(context, all\)""").containsMatchIn(glue))
        val quiet = Regex("""private fun learnedQuietly\([\s\S]*?\n    }""").find(glue)!!.value
        assertTrue(quiet.contains("hearing(context, store, snap, remember = false)"))
        assertFalse(quiet.contains("touchSeen") || quiet.contains("lastLearned") || quiet.contains("Log."))
        assertTrue(Regex("""learnedQuietly\(store, snap, context, movedAtElapsedMs\)[\s\S]*?taught = teachWith\(""").containsMatchIn(glue))
        assertTrue(glue.contains("withTimeoutOrNull(SCAN_WAIT_MS) { first.await() }?.let { learnedQuietly(store, it, context, movedAtElapsedMs) }"))
        assertTrue(glue.contains("recordPairs(app, askIds.incrementAndGet(), best, VsPlan.TEACH, listOf(Triple(before, null, null)))"))
        assertTrue(glue.contains("if (!weak) GpsVs.afterFix("))
        val sensors = source("zones/ZoneSensors.kt")
        val offer = Regex("""private fun offer\([\s\S]*?\n    }""").find(sensors)!!.value
        assertTrue(Regex("""val location = com\.kidslauncher\.mdm\.places\.WifiPlaces\.floored\(raw\)\s+com\.kidslauncher\.mdm\.places\.WifiPlaces\.offerPassive\(context, location\)[\s\S]*passiveFixWorth\(""").containsMatchIn(offer))
        val locate = source("server/LocateCommands.kt")
        assertTrue(Regex("""lm\.getLastKnownLocation\(provider\)\?\.let\(WifiPlaces::floored\)[\s\S]*?\.filter \{ !\(networkOff""").containsMatchIn(locate))
        assertTrue(Regex("""private suspend fun requestFreshFix\([\s\S]*?\}\?\.let\(WifiPlaces::floored\)\n    }""").containsMatchIn(locate))
        val keep = Regex("""fun keepFix\([\s\S]*?\n    }""").find(locate)!!.value
        assertTrue(keep.contains("maxCn0 = location.extras?.getInt(\"maxCn0\", -1)?.takeIf { it >= 0 },") && keep.contains("claimedM = location.fixClaimedM(),"))
        assertTrue(locate.contains("kept.check, kept.satellites, kept.supported, kept.maxCn0, kept.claimedM, kept.sky)"))
        assertTrue(glue.contains("private fun queuedTeachFix(q: com.kidslauncher.mdm.zones.QueuedFix) = teachFixOf(q)"))
        // Code QA L4: floorStream's copy - the sky's satellites and max C/N0 (removed when the sky has none), the mark,
        // then floored.
        val floorStream = Regex("""private fun floorStream\([\s\S]*?\n    }""").find(glue)!!.value
        assertTrue(Regex("""floored\(\s+Location\(l\)\.apply \{\s+extras = \(extras \?: android\.os\.Bundle\(\)\)\.apply \{\s+putInt\("satellites", t\[s\]\.satellites \?: 0\)\s+t\[s\]\.maxCn0\?\.let \{ putInt\("maxCn0", it\) \} \?: remove\("maxCn0"\)\s+intExtra\(fixes\[s\], "meanCn0"\)\?\.let \{ putInt\("meanCn0", it\) \} \?: remove\("meanCn0"\)\s+putBoolean\(FIX_SKY_EXTRA, true\)""").containsMatchIn(floorStream))
        assertTrue(floorStream.contains("if (s == null || s == i || !weak[i] || l.provider != LocationManager.GPS_PROVIDER) {"))
        assertTrue(glue.contains("sky = l.fixSky(),"))
        // The weak check: judged logs `by=weak` and carries it; the keep logs the one it adds; counted once an attempt,
        // when the result is the fix that carries it (code QA L3).
        assertTrue(glue.contains("val weakCheck = check == FixCheck.GNSS && gnssWeak(gnssNow?.satellites, gnssNow?.maxCn0) == true"))
        assertTrue(glue.contains("Log.i(LOG_TAG, \"wifi fix check=\${check?.wire ?: \"none\"}\${if (weakCheck) \" by=weak\" else \"\"} step=\${verdict.step}\")"))
        assertTrue(glue.contains("return Judged(fix, check, verdict, supported, restClass, weakCheck)"))
        assertTrue(glue.contains("val keepByWeak = j != null && j.check == null && k.check == FixCheck.GNSS && weakChecker"))
        assertTrue(glue.contains("Kept.WIFI -> j?.let { jj -> report(jj, k.check)?.also { if (keepByWeak || (k.check == FixCheck.GNSS && jj.byWeak)) ask.weakChecked = it } } ?: gps"))
        assertTrue(glue.contains("if (result != null && result === ask.weakChecked) runCatching { GpsVs.countGnssByWeak(app) }"))
        assertEquals(1, Regex("""countGnssByWeak\(""").findAll(glue).count())
    }

    @Test
    fun `design 160 code QA L1, L2 - a fix that took its stream's sky checks as that sky, never counts as its own`() {
        val wifi = LearnedFix(lat0, lng0, 60.0, 3, 1_000, true, emptySet())
        // An uncounted 0/0/0@9 that took a weak 5/26 sky: weak, floored, a weak checker - only within the Wi-Fi fix.
        val borrowed = sat(9f, 5, 26, m = 55.0).copy(sky = true)
        assertEquals(50f, borrowed.accuracyM!!, 0f)
        assertFalse(gnssZeroCounted(borrowed))
        assertTrue(gnssConfirms(borrowed, wifi, true))
        assertFalse(gnssConfirms(borrowed.copy(lat = north(65.0)), wifi, true))
        // Never its own count: nosat for teaching (not `weak`), no overrule on borrowed satellites.
        assertEquals("nosat", teachRefusal(borrowed, true))
        val far = sat(9f, 13, 29, m = 3_000.0)
        assertTrue(gpsOverrules(far, wifi, true))
        assertFalse(gpsOverrules(far.copy(sky = true), wifi, true))
        // On a floored tie the fix with its own count is weighed and checks.
        val stream = listOf(sat(9f, 5, 26).copy(sky = true), sat(8f, 5, 26))
        assertEquals(1, streamPick(stream, preferCounted = true))
        assertEquals(1, streamPick(stream, preferCounted = false))
        assertEquals(1, checkerPick(stream))
        assertEquals("more accurate still wins", 0, streamPick(listOf(sat(9f, 5, 26).copy(sky = true), sat(60f, 5, 26)), preferCounted = true))
        // The kept slot keeps the mark.
        val kept = com.kidslauncher.mdm.zones.QueuedFix(lat0, lng0, 50f, 1_000, "gps", satellites = 5, maxCn0 = 26, claimedM = 9f, sky = true)
        assertTrue(teachFixOf(kept).sky)
    }
}
