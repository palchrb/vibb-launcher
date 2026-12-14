package com.kidslauncher.mdm.places

import com.kidslauncher.mdm.server.dto.PolicyZone
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 146's build: 145's keep for the passive feed (the owner's Jelly, 2026-12-01), the extras fallback, D4's count,
 * the data step's pairs, ring and dump, and by source the glue's load-bearing lines. Positions are metres north of a
 * made-up origin.
 */
class GpsVsTest {
    private fun north(m: Double) = m / 111_195.0
    private fun gps(m: Double, acc: Float, sats: Int?, provider: String = "gps") = TeachFix(north(m), 0.0, acc, 0f, 1_000, provider, sats, false)
    private fun wifi(acc: Double, networks: Int = 3, m: Double = 0.0) = LearnedFix(north(m), 0.0, acc, networks, 1_000, true, emptySet())
    private val link = wifi(60.0)
    private fun reported(provider: String? = PROVIDER_WIFI, check: String? = "link", acc: Float? = 60f, supported: Boolean = true) =
        com.kidslauncher.mdm.zones.QueuedFix(0.0, 0.0, acc, 1_000, provider, check = check, supported = supported)
    private fun refusal(g: TeachFix, holds: RouterHolds = RouterHolds.YES, extras: Boolean = true, q: com.kidslauncher.mdm.zones.QueuedFix? = reported()) =
        passiveRefusal(g, reportedLink(q), holds, extras, release = true)

    @Test
    fun `the reported fix as the passive rule reads it - a link Wi-Fi fix with its persisted support`() {
        assertEquals(60.0, reportedLink(reported())!!.accuracyM, 0.0)
        assertTrue("its support (code QA M3)", reportedLink(reported())!!.neighbours)
        assertFalse(reportedLink(reported(supported = false))!!.neighbours)
        assertEquals(PROVIDER_APPLE, reportedLink(reported(provider = PROVIDER_APPLE))!!.provider)
        assertNull("unchecked", reportedLink(reported(check = null)))
        assertNull("gnss-checked", reportedLink(reported(check = "gnss")))
        assertNull("a satellite fix", reportedLink(reported(provider = "gps")))
        assertNull("no accuracy", reportedLink(reported(acc = null)))
        assertNull(reportedLink(null))
    }

    @Test
    fun `passive - 145's keep against the reported fix whose zone the router still holds`() {
        // The Jelly's row: a passive fix of +-119 m naming no satellite, beside a link fix, connected to its router.
        assertEquals("nosat", refusal(gps(170.0, 119f, 0)))
        assertEquals("missing extra", "nosat", refusal(gps(170.0, 119f, null)))
        assertEquals("D1 holds for the router alone too", "nosat", refusal(gps(170.0, 40f, 0), q = reported(supported = false)))
        // A strong passive fix is as 145: it wins by accuracy, and far off it overrules.
        assertNull(refusal(gps(80.0, 12f, 8)))
        assertNull(refusal(gps(900.0, 14f, 15)))
        // Weak: held against a supported link fix (the support persisted, code QA M3); against the router alone by accuracy.
        assertEquals("weak", refusal(gps(170.0, 47f, 10)))
        assertNull(refusal(gps(170.0, 47f, 10), q = reported(supported = false)))
        assertEquals("accuracy", refusal(gps(170.0, 119f, 10), q = reported(supported = false)))
        // Code QA M1: the router holds the zone, the reported fix anything else (a weak GPS fix on arrival) - D1 at least.
        assertEquals("nosat", refusal(gps(170.0, 119f, 0), q = reported(provider = "gps", check = null)))
        assertEquals("nosat", refusal(gps(170.0, 119f, 0), q = reported(check = null)))
        assertNull("counted: by its own merits", refusal(gps(170.0, 119f, 10), q = reported(provider = "gps", check = null)))
        // Code QA L1: the connection unreadable - against a link fix D1 still holds, nothing more.
        assertEquals("nosat", refusal(gps(170.0, 119f, 0), holds = RouterHolds.UNREADABLE))
        assertNull(refusal(gps(170.0, 47f, 10), holds = RouterHolds.UNREADABLE))
        assertNull(refusal(gps(170.0, 119f, 0), holds = RouterHolds.UNREADABLE, q = reported(provider = "gps", check = null)))
        // Off the router, or not a gps fix: as before.
        assertNull("router gone", refusal(gps(170.0, 119f, 0), holds = RouterHolds.NO))
        assertNull("not gps", refusal(gps(170.0, 119f, 0, provider = "fused")))
        // The extras fallback: by accuracy; D1 off for any reported fix.
        assertNull(refusal(gps(170.0, 40f, 0), extras = false))
        assertEquals("accuracy", refusal(gps(170.0, 119f, 0), extras = false))
        assertNull(refusal(gps(170.0, 119f, 0), extras = false, q = reported(provider = "gps", check = null)))
    }

    @Test
    fun `the extras fallback - 20 streams in a row with no satellites extra, one fix carrying it ends it`() {
        // Code QA H1: the Jelly's one-fix 0/0/0 stream carries the extra - it never counts.
        assertTrue(extrasSeen(listOf(gps(0.0, 66f, 0))))
        assertEquals(0, uncountedAfter(5, 1, extrasSeen(listOf(gps(0.0, 66f, 0)))))
        assertFalse(extrasSeen(listOf(gps(0.0, 66f, null), gps(0.0, 40f, null))))
        assertEquals(1, uncountedAfter(0, 6, seen = false))
        assertEquals("a stream with no fix says nothing", 7, uncountedAfter(7, 0, seen = false))
        assertEquals(0, uncountedAfter(25, 3, seen = true))
        assertTrue(extrasPresent(19))
        assertFalse(extrasPresent(UNCOUNTED_STREAMS_OFF))
        // Off: D1 and D3 hold nothing, the choice is by accuracy; GPS_FIRST keeps GPS when it came.
        val uncounted = gps(170.0, 40f, 0)
        assertEquals(Keep(true, FixCheck.LINK, held = Held.NOSAT), keepBetter(uncounted, link, FixCheck.LINK, true, supported = true))
        assertEquals(Keep(false, null), keepBetter(uncounted, link, FixCheck.LINK, true, supported = true, extras = false))
        assertEquals(Keep(true, FixCheck.LINK), keepBetter(gps(170.0, 70f, 0), link, FixCheck.LINK, true, supported = true, extras = false))
        assertEquals(AttemptKeep(Kept.WIFI, FixCheck.LINK, held = Held.NOSAT), attemptKeep(AttemptPlan.GPS_FIRST, WifiStep.USE, link, FixCheck.LINK, uncounted, true, supported = true))
        assertEquals(AttemptKeep(Kept.GPS), attemptKeep(AttemptPlan.GPS_FIRST, WifiStep.USE, link, FixCheck.LINK, uncounted, true, supported = true, extras = false))
    }

    @Test
    fun `D4 - a Wi-Fi fix surely outside the connected router's zone`() {
        val zone = PolicyZone(1, 0.0, 0.0, 150)
        assertTrue(routerDisagrees(wifi(60.0, m = 300.0), listOf(zone)))
        assertFalse("not surely outside", routerDisagrees(wifi(60.0, m = 200.0), listOf(zone)))
        assertFalse("no zone the router holds", routerDisagrees(wifi(60.0, m = 300.0), emptyList()))
        assertFalse("the router's own fix", routerDisagrees(wifi(60.0, m = 300.0).copy(router = true), listOf(zone)))
        // Code QA L4: overlapping zones the router links - only outside them all.
        assertFalse(routerDisagrees(wifi(60.0, m = 300.0), listOf(zone, PolicyZone(2, north(300.0), 0.0, 150))))
        assertTrue(routerDisagrees(wifi(60.0, m = 700.0), listOf(zone, PolicyZone(2, north(300.0), 0.0, 150))))
    }

    private val at = VsAt(atMin = 1_000_000, atElapsedMs = 50_000_000, boot = 3)

    @Test
    fun `pairs - class, rest, networks, rounded distance, outside`() {
        val g = gps(170.0, 47f, 10)
        val (p, pos) = vsPair(0, 4, g, 31, link, FixCheck.LINK, VsRest.FIX, VsPlan.TOGETHER, at)
        assertEquals("link/fix/n3:d170x", vsToken(p))
        assertEquals(listOf(10, 31, 47, 60), listOf(p.satellites, p.maxCn0, p.gpsAccuracyM, p.wifiAccuracyM))
        assertEquals(4, pos.askId)
        val apple = wifi(40.0, networks = 4, m = 150.0).copy(provider = PROVIDER_APPLE)
        val near = vsPair(1, 4, g, null, apple, null, null, VsPlan.LOCATE, at).first
        assertEquals("apple/n4:d20", vsToken(near))
        assertEquals("link/fix/n3:d170x,apple/n4:d20", vsText(listOf(p, near)))
        assertEquals("router/fix/n1:d170x", vsToken(vsPair(2, 4, g, null, wifi(60.0, 1).copy(router = true, neighbours = true), FixCheck.LINK, null, VsPlan.GPS_FIRST, at).first))
        assertEquals("own/gnss/n3:d170x", vsToken(vsPair(3, 4, g, null, link, FixCheck.GNSS, VsRest.FIX, VsPlan.TOGETHER, at).first))
        assertEquals("a link fix with no rest computed", "link/unknown/n3:d170x", vsToken(vsPair(4, 4, g, null, link, FixCheck.LINK, null, VsPlan.TOGETHER, at).first))
    }

    @Test
    fun `pairs - the next fresh fix of a later attempt says which side it agrees with`() {
        val (p, pos) = vsPair(0, 4, gps(170.0, 47f, 10), 31, link, FixCheck.LINK, VsRest.FIX, VsPlan.TOGETHER, at)
        fun next(m: Double, acc: Float = 10f, boot: Int = 3, moved: Long = 0, after: Int = 3) = VsNext(north(m), 0.0, acc, at.atMin + after, boot, moved, gps = true)
        assertEquals(VsOutcome.WIFI, vsJudged(p, pos, next(10.0)).outcome)
        assertEquals(VsOutcome.GPS, vsJudged(p, pos, next(165.0)).outcome)
        assertEquals(VsOutcome.BOTH, vsJudged(p, pos, next(100.0, acc = 50f)).outcome)
        assertEquals(VsOutcome.NEITHER, vsJudged(p, pos, next(-200.0)).outcome)
        assertEquals("a fire between", VsOutcome.UNJUDGED, vsJudged(p, pos, next(10.0, moved = at.atElapsedMs + 1_000)).outcome)
        assertEquals("another boot", VsOutcome.UNJUDGED, vsJudged(p, pos, next(10.0, boot = 4)).outcome)
        assertEquals("coarse", VsOutcome.UNJUDGED, vsJudged(p, pos, next(10.0, acc = 150f)).outcome)
        assertEquals("a day later", VsOutcome.UNJUDGED, vsJudged(p, pos, next(10.0, after = OUTCOME_WAIT_MIN + 1)).outcome)
        assertEquals("no positions (a new process)", VsOutcome.UNJUDGED, vsJudged(p, null, next(10.0)).outcome)
        // The same attempt's fix never judges its own pairs; a later one does, and the positions go.
        val ring = vsRingWith(VsRing(), listOf(p), at.atMin)
        val (same, waiting) = vsRingAfterFix(ring, listOf(pos), next(10.0), askId = 4)
        assertEquals(VsOutcome.PENDING, same.pairs.single().outcome)
        assertEquals(listOf(pos), waiting)
        val (later, left) = vsRingAfterFix(ring, listOf(pos), next(10.0), askId = 5)
        assertEquals(VsOutcome.WIFI, later.pairs.single().outcome)
        assertTrue(left.isEmpty())
        assertEquals("a pair whose positions were lost", VsOutcome.UNJUDGED, vsRingAfterFix(ring, emptyList(), next(10.0), askId = 5).first.pairs.single().outcome)
    }

    @Test
    fun `ring - capped, numbered, a round trip, another version dropped, a dump without positions`() {
        val g = gps(170.0, 47f, 10)
        val many = (0 until RING_MAX + 5).map { vsPair(it, 1, g, 31, link, FixCheck.LINK, VsRest.FIX, VsPlan.TOGETHER, at).first }
        val ring = vsRingWith(VsRing(), many, at.atMin)
        assertEquals(RING_MAX, ring.pairs.size)
        assertEquals(RING_MAX + 5, ring.nextSeq)
        val judged = ring.copy(pairs = ring.pairs.mapIndexed { i, p -> if (i == 0) p.copy(outcome = VsOutcome.GPS, byGps = true) else p })
        assertEquals(judged, decodeVsRing(encodeVsRing(judged)))
        val bytes = encodeVsRing(judged).also { it[3] = (VS_FORMAT_VERSION + 1).toByte() }
        assertNull(decodeVsRing(bytes))
        val lines = vsDumpLines(VsCounts(routerDisagreed = 2, uncountedStreams = 1, passiveHeld = 3), judged, at.atMin)
        assertEquals("gps-vs (design 146): extras=present uncounted_streams=1 router_disagreed=2 passive_held=3 gnss_by_weak=0", lines[0])
        assertTrue(lines.any { it.endsWith("plan=together sig=10/31@47 wifi=60 link/fix/n3:d170x -> gps by=gps") })
        assertTrue(vsDumpLines(VsCounts(uncountedStreams = 20, extrasAbsentSinceDay = 0), VsRing(), 0)[0].contains("extras=absent since=1970-01-01"))
    }

    private fun source(path: String) = File("src/main/java/com/kidslauncher/mdm/$path").readText()

    @Test
    fun `source - the glue applies 145's keep to the passive feed and the kept slot, logs and dumps no position`() {
        val sensors = source("zones/ZoneSensors.kt")
        val offer = Regex("""private fun offer\([\s\S]*?\n    }""").find(sensors)!!.value
        // After the drop reasons and the worth, before the kept slot.
        assertTrue(Regex("""passiveDropReason[\s\S]*passiveFixWorth\([\s\S]*if \(verdict == FixVerdict\.KEEP && com\.kidslauncher\.mdm\.places\.WifiPlaces\.passiveRefused\(context, location, networkOff\)\) return[\s\S]*LocateCommands\.keepFix""").containsMatchIn(offer))
        // A heartbeat never promotes a kept fix the rule refuses now.
        assertTrue(source("server/MdmSyncWorker.kt").contains("val kept = if (zonesOn) LocateCommands.keptUnreported()?.takeUnless { WifiPlaces.keptRefused(context, it, networkOff) } else null"))
        val glue = source("places/WifiPlaces.kt")
        // One rule: 145's keep through the pure passiveRefusal, the router holding the zone the reported fix lies in.
        assertTrue(glue.contains("return passiveRefusal(g, link, holds, GpsVs.extras(context), release)"))
        assertTrue(glue.contains("store == null || conn.read == LinkRead.UNREADABLE -> RouterHolds.UNREADABLE"))
        assertTrue(glue.contains("linkedRouter(context, store, conn.connected) { z -> distanceM(reported.latitude, reported.longitude, z.zone.latitude, z.zone.longitude) <= z.zone.radiusM } -> RouterHolds.YES"))
        // Code QA M3: the support rides on the reported fix itself, across a new process.
        assertTrue(glue.contains("}.withFixCheck(check?.wire).withFixSupported(supported && check == FixCheck.LINK)"))
        assertTrue(glue.contains("location(j.fix, check, j.supported).takeIf(accept)"))
        assertTrue(source("server/LocateCommands.kt").contains("}.withFixCheck(cached.check).withFixSupported(cached.supported)"))
        assertEquals(2, Regex("""supported = location\.fixSupported\(\),""").findAll(source("server/LocateCommands.kt")).count())
        // Code QA M2: the last-known fallback; L3: the kept slot's other readers.
        // Verification L3: judged after the other filters; L2: the callback read, a cancellation rethrown.
        assertTrue(Regex("""ZoneWatch\.accept\(context, it\) && reportable\(it\) \}\s+(//[^\n]*\s+)*\.filter \{ !WifiPlaces\.lastKnownRefused\(context, it, networkOff\) \}""").containsMatchIn(source("server/LocateCommands.kt")))
        assertTrue(Regex("""\.maxByOrNull \{ it\.time \}\s+\} catch \(e: kotlinx\.coroutines\.CancellationException\) \{\s+throw e""").containsMatchIn(source("server/LocateCommands.kt")))
        assertTrue(glue.contains("val reason = refusalNow(context, teachFix(location), networkOff) ?: return false\n        Log.i(\"ZoneWatch\", \"Last-known"))
        // Verification L1: a failed plain read is unreadable for the rule; L5: no Wi-Fi places key is made for it.
        assertTrue(glue.contains("readConnection(context, failed = LinkRead.UNREADABLE)"))
        assertTrue(glue.contains("val store = if (placesKeyExists(context)) open(context) else null"))
        assertTrue(source("server/PowerEvents.kt").contains("val newest = com.kidslauncher.mdm.places.WifiPlaces.newestKnownChecked(app)"))
        assertTrue(glue.contains("val known = newestKnownChecked(context)?.let {"))
        // The attempt's keep takes the fallback; D4 counts once an attempt, never as wifi_disagreed.
        assertTrue(glue.contains("gnss?.let(::teachFix), GpsVs.extras(app))"))
        assertTrue(glue.contains("if (routerDisagrees(fix, linked)) ask.routerDisagreed = true"))
        assertTrue(glue.contains("if (ask.routerDisagreed) runCatching { GpsVs.countRouterDisagreed(app) }"))
        assertTrue(glue.contains("GpsVs.noteStream(context, all.size, extrasSeen(all.map(::teachFix)))"))
        assertTrue(Regex("""StillPrints\.clear\(context, reason\)\s+// Design 146[^\n]*\s+GpsVs\.clear\(context\)""").containsMatchIn(glue))
        // The kept slot carries the satellites the heartbeat weighs.
        assertTrue(source("server/LocateCommands.kt").contains("kept.bootCount, kept.check, kept.satellites, kept.supported, kept.maxCn0, kept.claimedM, kept.sky)"))
        // The dump: only with its argument.
        assertTrue(source("server/CommandListenerService.kt").contains("if (args?.contains(\"gps-vs\") == true) return com.kidslauncher.mdm.places.GpsVs.dump(applicationContext, writer)"))
        // No Log line of the new code takes a coordinate, key or name; the dump's lines none either.
        val text = source("places/GpsVs.kt") + source("places/GpsVsPlan.kt")
        var calls = 0
        for (m in Regex("""Log\.\w\(""").findAll(text)) {
            var depth = 1
            var i = m.range.last + 1
            while (depth > 0) depth += when (text[i++]) { '(' -> 1; ')' -> -1; else -> 0 }
            val call = text.substring(m.range.first, i)
            calls++
            assertFalse(call, Regex("""bssid|ssid|keys\.|\.key\b|secret|\blat|\blng|latitude|longitude""", RegexOption.IGNORE_CASE).containsMatchIn(call))
        }
        assertTrue(calls >= 4)
        val dump = Regex("""fun vsPairText\([\s\S]*?\n}\n""").find(text)!!.value + Regex("""fun vsDumpLines\([\s\S]*?\n}\n""").find(text)!!.value
        assertFalse(dump, Regex("""\blat\b|\blng\b|Lat\b|Lng\b""").containsMatchIn(dump))
    }

    // --- Design 160: the floor in the passive keep and the ring ---

    /** A `gps` fix as teachFix makes it: [claim] the platform's, floored by its signal. */
    private fun sat(m: Double, claim: Float, sats: Int?, cn0: Int?) = TeachFix(north(m), 0.0, gnssAccuracyFloor(claim, sats, cn0), 0f, 1_000, "gps", sats, false, cn0, claim)

    @Test
    fun `design 160 - a floored passive fix - weak against a supported link fix, by accuracy against the router alone`() {
        assertEquals("weak", refusal(sat(20.0, 8f, 5, 26)))
        assertNull("at +-50 against an unsupported link fix at 60: kept by accuracy", refusal(sat(20.0, 8f, 5, 26), q = reported(supported = false)))
        assertEquals("accuracy", refusal(sat(20.0, 8f, 5, 26), q = reported(acc = 45f, supported = false)))
        assertNull("off the router", refusal(sat(20.0, 8f, 5, 26), holds = RouterHolds.NO))
        assertNull("a strong one as before", refusal(sat(20.0, 13f, 13, 31)))
    }

    @Test
    fun `design 160 D6 - the teaching run's pair on the claim, floored, its own plan, the counter`() {
        val g = sat(30.0, 8f, 5, 26)
        val (p, pos) = vsPair(7, 9, g, g.maxCn0, wifi(60.0, networks = 5), null, null, VsPlan.TEACH, at)
        assertEquals("the claim in all three places", 8, p.gpsAccuracyM)
        assertEquals(8.0, pos.gpsAccuracyM, 0.0)
        assertFalse("30 m: inside 8 + 60", p.outside)
        assertTrue(vsPair(7, 9, g, 26, wifi(15.0, networks = 5), null, null, VsPlan.TEACH, at).first.outside)
        assertTrue(p.floored)
        assertEquals(9, pos.askId)
        assertEquals("own/n5:d30", vsToken(p))
        assertFalse(vsPair(1, 1, sat(30.0, 13f, 13, 31), 31, link, null, null, VsPlan.TOGETHER, at).first.floored)
        assertEquals(VsPlan.GPS_FIRST, VsPlan.of(AttemptPlan.GPS_FIRST))
        assertEquals("the attempt's plans keep their bytes", AttemptPlan.entries.map { it.name }, VsPlan.entries.take(AttemptPlan.entries.size).map { it.name })
        // The codec: TEACH and the value 4 round-trip beside the other flags.
        val judged = p.copy(outcome = VsOutcome.GPS, byGps = true)
        val ring = vsRingWith(VsRing(), listOf(judged), at.atMin)
        assertEquals(ring, decodeVsRing(encodeVsRing(ring)))
        assertEquals("plan=teach sig=5/26@8f wifi=60 own/n5:d30 -> gps by=gps", vsPairText(judged))
        assertTrue(vsDumpLines(VsCounts(gnssByWeak = 4), ring, at.atMin)[0].endsWith(" gnss_by_weak=4"))
        // A weak fresh fix judges nothing (the glue skips GpsVs.afterFix for it).
        assertTrue(source("places/WifiPlaces.kt").contains("val weak = fresh.provider == LocationManager.GPS_PROVIDER && gnssWeak(fresh.satellites, fresh.maxCn0) == true"))
    }
}
