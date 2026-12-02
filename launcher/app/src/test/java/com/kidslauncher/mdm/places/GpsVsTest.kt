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
    private fun refusal(g: TeachFix, holds: Boolean = true, supported: Boolean = true, extras: Boolean = true, check: FixCheck? = FixCheck.LINK, reported: LearnedFix? = link) =
        passiveRefusal(g, reported, check, holds, supported, extras, release = true)

    @Test
    fun `passive - 145's keep against the reported link fix the router still holds`() {
        // The Jelly's row: a passive fix of +-119 m naming no satellite, beside a link fix, connected to its router.
        assertEquals("nosat", refusal(gps(170.0, 119f, 0)))
        assertEquals("missing extra", "nosat", refusal(gps(170.0, 119f, null)))
        assertEquals("D1 holds for the router alone too", "nosat", refusal(gps(170.0, 40f, 0), supported = false))
        // A strong passive fix is as 145: it wins by accuracy, and far off it overrules.
        assertNull(refusal(gps(80.0, 12f, 8)))
        assertNull(refusal(gps(900.0, 14f, 15)))
        // Weak: held against a supported link fix; against the router alone by accuracy (145's Q4).
        assertEquals("weak", refusal(gps(170.0, 47f, 10)))
        assertNull(refusal(gps(170.0, 47f, 10), supported = false))
        assertEquals("accuracy", refusal(gps(170.0, 119f, 10), supported = false))
        // Only where the link fix is still in hand: its router connected, a link check, a reported Wi-Fi fix, a gps fix.
        assertNull("router gone", refusal(gps(170.0, 119f, 0), holds = false))
        assertNull("unchecked", refusal(gps(170.0, 119f, 0), check = null))
        assertNull("gnss-checked", refusal(gps(170.0, 119f, 0), check = FixCheck.GNSS))
        assertNull("no reported Wi-Fi fix", refusal(gps(170.0, 119f, 0), reported = null))
        assertNull("not gps", refusal(gps(170.0, 119f, 0, provider = "fused")))
        // The extras fallback: by accuracy.
        assertNull(refusal(gps(170.0, 40f, 0), extras = false))
        assertEquals("accuracy", refusal(gps(170.0, 119f, 0), extras = false))
    }

    @Test
    fun `the extras fallback - 20 streams in a row with no count, one counted fix ends it`() {
        assertEquals(1, uncountedAfter(0, 6, counted = false))
        assertEquals("a stream with no fix says nothing", 7, uncountedAfter(7, 0, counted = false))
        assertEquals(0, uncountedAfter(25, 3, counted = true))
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
    }

    private val at = VsAt(atMin = 1_000_000, atElapsedMs = 50_000_000, boot = 3)

    @Test
    fun `pairs - class, rest, networks, rounded distance, outside`() {
        val g = gps(170.0, 47f, 10)
        val (p, pos) = vsPair(0, 4, g, 31, link, FixCheck.LINK, VsRest.FIX, AttemptPlan.TOGETHER, at)
        assertEquals("link/fix/n3:d170x", vsToken(p))
        assertEquals(listOf(10, 31, 47, 60), listOf(p.satellites, p.maxCn0, p.gpsAccuracyM, p.wifiAccuracyM))
        assertEquals(4, pos.askId)
        val apple = wifi(40.0, networks = 4, m = 150.0).copy(provider = PROVIDER_APPLE)
        val near = vsPair(1, 4, g, null, apple, null, null, AttemptPlan.LOCATE, at).first
        assertEquals("apple/n4:d20", vsToken(near))
        assertEquals("link/fix/n3:d170x,apple/n4:d20", vsText(listOf(p, near)))
        assertEquals("router/fix/n1:d170x", vsToken(vsPair(2, 4, g, null, wifi(60.0, 1).copy(router = true, neighbours = true), FixCheck.LINK, null, AttemptPlan.GPS_FIRST, at).first))
        assertEquals("own/gnss/n3:d170x", vsToken(vsPair(3, 4, g, null, link, FixCheck.GNSS, VsRest.FIX, AttemptPlan.TOGETHER, at).first))
        assertEquals("a link fix with no rest computed", "link/unknown/n3:d170x", vsToken(vsPair(4, 4, g, null, link, FixCheck.LINK, null, AttemptPlan.TOGETHER, at).first))
    }

    @Test
    fun `pairs - the next fresh fix of a later attempt says which side it agrees with`() {
        val (p, pos) = vsPair(0, 4, gps(170.0, 47f, 10), 31, link, FixCheck.LINK, VsRest.FIX, AttemptPlan.TOGETHER, at)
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
        val many = (0 until RING_MAX + 5).map { vsPair(it, 1, g, 31, link, FixCheck.LINK, VsRest.FIX, AttemptPlan.TOGETHER, at).first }
        val ring = vsRingWith(VsRing(), many, at.atMin)
        assertEquals(RING_MAX, ring.pairs.size)
        assertEquals(RING_MAX + 5, ring.nextSeq)
        val judged = ring.copy(pairs = ring.pairs.mapIndexed { i, p -> if (i == 0) p.copy(outcome = VsOutcome.GPS, byGps = true) else p })
        assertEquals(judged, decodeVsRing(encodeVsRing(judged)))
        val bytes = encodeVsRing(judged).also { it[3] = (VS_FORMAT_VERSION + 1).toByte() }
        assertNull(decodeVsRing(bytes))
        val lines = vsDumpLines(VsCounts(routerDisagreed = 2, uncountedStreams = 1, passiveHeld = 3), judged, at.atMin)
        assertEquals("gps-vs (design 146): extras=present uncounted_streams=1 router_disagreed=2 passive_held=3", lines[0])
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
        assertTrue(glue.contains("return passiveRefusal(g, fix, FixCheck.LINK, holds, supported, GpsVs.extras(context), release)"))
        assertTrue(glue.contains("onLinkedRouter(context, store) { z -> distanceM(fix.lat, fix.lng, z.zone.latitude, z.zone.longitude) <= z.zone.radiusM }"))
        assertTrue(glue.contains("if (k.check == FixCheck.LINK) linkReport = LinkReport(it.time, w.supported)"))
        // The attempt's keep takes the fallback; D4 counts once an attempt, never as wifi_disagreed.
        assertTrue(glue.contains("gnss?.let(::teachFix), GpsVs.extras(app))"))
        assertTrue(glue.contains("if (routerDisagrees(fix, linked)) ask.routerDisagreed = true"))
        assertTrue(glue.contains("if (ask.routerDisagreed) runCatching { GpsVs.countRouterDisagreed(app) }"))
        assertTrue(glue.contains("GpsVs.noteStream(context, all.size, all.any { gpsCounted(teachFix(it)) })"))
        assertTrue(Regex("""StillPrints\.clear\(context, reason\)\s+// Design 146[^\n]*\s+GpsVs\.clear\(context\)""").containsMatchIn(glue))
        // The kept slot carries the satellites the heartbeat weighs.
        assertTrue(source("server/LocateCommands.kt").contains("kept.bootCount, kept.check, kept.satellites)"))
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
}
