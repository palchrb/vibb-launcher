package com.kidslauncher.mdm.zones

import com.kidslauncher.mdm.server.dto.PolicyZone
import com.kidslauncher.mdm.server.dto.ZoneNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 159 D6: the mirror is the server's `zones::step`, so its rows are the server's `zones::tests` rows for `step`,
 * one for one (with the mirror's pessimistic clock margins, L-3), rule 2's rows (D11) and rev 2's three divergences as
 * regressions.
 */
class ZoneMirrorTest {
    private val minute = 60_000L
    private val net = listOf(ZoneNetwork(1, "Net-A", "00:00:5e:00:53:01"))

    /** The server's HOME (r = 150 m, Oslo), with a confirmed router. */
    private val home = PolicyZone(4, 59.9139, 10.7522, 150, net)
    private val near = 59.91417 to 10.7522
    private val away = 59.9229 to 10.7522

    /** About 21 km past HOME's edge. */
    private val far = 60.1041 to 10.7522

    /** About 200 m north: outside the circle. */
    private val pastEdge = 59.9157 to 10.7522

    private fun fix(atMin: Double, place: Pair<Double, Double>, accuracy: Float?, provider: String? = "gps", check: String? = null) =
        QueuedFix(place.first, place.second, accuracy, Math.round(atMin * minute), provider = provider, check = check)

    private fun inside(atMin: Double) = fix(atMin, near, 20f)
    private fun outside(atMin: Double) = fix(atMin, away, 30f)
    private fun wifiAlone(atMin: Double, place: Pair<Double, Double> = near) = fix(atMin, place, 40f, "vibb_wifi")
    private fun link(atMin: Double, place: Pair<Double, Double> = near, accuracy: Float = 200f) = fix(atMin, place, accuracy, "vibb_apple", "link")

    private fun known(side: Boolean) = MirrorState(side = side, cursorMs = -1)

    /** [fixes] through [zone] from [state]: the steps and the end state. */
    private fun run(state: MirrorState, vararg fixes: QueuedFix, zone: PolicyZone = home): Pair<List<MirrorStep>, MirrorState> {
        var s = state
        val steps = fixes.map { f -> mirrorStep(s, zone, f).also { s = it.first }.second }
        return steps to s
    }

    @Test
    fun `two sure fixes apart cross at the first, and back`() {
        val (steps, s) = run(known(true), outside(10.0), outside(30.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.SECOND), steps)
        assertEquals(false, s.side)
        assertNull(s.pendingSide)
        assertEquals(30 * minute, s.cursorMs)
        assertEquals(listOf(MirrorStep.START, MirrorStep.SECOND), run(s, inside(100.0), inside(101.5)).first)
    }

    @Test
    fun `the second fix needs seventy seconds in the mirror - sixty and the margin`() {
        // A burst, and 65 s: neither confirms nor breaks (the server would at 60 s - the mirror stays pending, L-3).
        val (steps, s) = run(known(true), outside(10.0), fix(10.0 + 1.0 / 60, away, 30f), fix(10.0 + 65.0 / 60, away, 30f))
        assertEquals(listOf(MirrorStep.START, MirrorStep.NONE, MirrorStep.NONE), steps)
        assertEquals(false, s.pendingSide)
        assertEquals(true, s.side)
        // At 70 s it counts.
        assertEquals(MirrorStep.SECOND, mirrorStep(s, home, fix(10.0 + 70.0 / 60, away, 30f)).second)
    }

    @Test
    fun `one bad fix flaps nothing and an unsure fix breaks nothing`() {
        val (steps, s) = run(known(true), outside(10.0), inside(20.0), outside(30.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.DROP, MirrorStep.START), steps)
        assertEquals(true, s.side)
        // Unsure between the two of a pair: the pair still counts.
        val (steps2, s2) = run(known(true), outside(10.0), fix(15.0, near, 500f), outside(20.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.NONE, MirrorStep.SECOND), steps2)
        assertEquals(false, s2.side)
    }

    @Test
    fun `a fix not after the cursor is ignored`() {
        val (_, s) = run(known(true), outside(10.0))
        assertEquals(s to MirrorStep.NONE, mirrorStep(s, home, outside(10.0)))
        assertEquals(s to MirrorStep.NONE, mirrorStep(s, home, outside(5.0)))
    }

    @Test
    fun `the first side is silent, then a crossing is told`() {
        val (steps, s) = run(MirrorState(), inside(0.0), inside(30.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.SECOND), steps)
        assertEquals(true, s.side)
        assertEquals(listOf(MirrorStep.START, MirrorStep.SECOND), run(s, outside(60.0), outside(90.0)).first)
    }

    @Test
    fun `a moved zone starts over and fixes go in time order for every zone`() {
        val (_, s) = run(known(true), outside(10.0))
        val book = mapOf(mirrorKey(home) to s)
        // Moved: a new key, the old entry dropped, the new one empty.
        val moved = home.copy(latitude = home.latitude + 0.01)
        assertEquals(setOf(mirrorKey(moved)), mirrorAfter(book, listOf(moved), emptyList()).keys)
        assertEquals(MirrorState(), mirrorAfter(book, listOf(moved), emptyList())[mirrorKey(moved)])
        // A report's fixes out of order are read in time order: inside's pair confirmed, then outside pending.
        val school = PolicyZone(9, 59.92, 10.76, 300)
        val after = mirrorAfter(emptyMap(), listOf(home, school), listOf(outside(40.0), inside(10.0), inside(20.0)))
        assertEquals(true, after.getValue(mirrorKey(home)).side)
        assertEquals(false, after.getValue(mirrorKey(home)).pendingSide)
        assertEquals(40 * minute, after.getValue(mirrorKey(school)).cursorMs)
    }

    @Test
    fun `a coarse fix is never inside, outside only far, its pair ten minutes and the margin apart`() {
        fun cell(atMin: Double, place: Pair<Double, Double>) = fix(atMin, place, 1000f, "vibb_cell")
        assertEquals(MirrorStep.NONE, mirrorStep(known(false), home, cell(10.0, near)).second)
        assertEquals(MirrorStep.NONE, mirrorStep(known(true), home, cell(10.0, away)).second)
        val (steps, s) = run(known(true), cell(0.0, far), cell(10.0, far))
        assertEquals(listOf(MirrorStep.START, MirrorStep.NONE), steps)
        assertEquals(MirrorStep.SECOND, mirrorStep(s, home, cell(10.0 + 10.0 / 60, far)).second)
        // A fine fix after a coarse start needs the coarse gap too.
        assertEquals(MirrorStep.NONE, mirrorStep(s, home, outside(10.0 + 5.0 / 60)).second)
    }

    @Test
    fun `a Wi-Fi fix alone starts nothing inside, confirms a fine arrival within the window, counts outside`() {
        // Inside twice from outside: nothing.
        assertEquals(listOf(MirrorStep.NONE, MirrorStep.NONE), run(known(false), wifiAlone(0.0), wifiAlone(5.0)).first)
        // A fine fix outside pending: the Wi-Fi alone inside keeps it.
        val (steps, s) = run(known(true), outside(0.0), wifiAlone(1.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.NONE), steps)
        assertEquals(false, s.pendingSide)
        // Satellites inside, the Wi-Fi alone 2 min later confirms; at 11 min or 30 s it doesn't.
        assertEquals(MirrorStep.SECOND, run(known(false), inside(0.0), wifiAlone(2.0)).first[1])
        assertEquals(MirrorStep.NONE, run(known(false), inside(0.0), wifiAlone(11.0)).first[1])
        assertEquals(MirrorStep.NONE, run(known(false), inside(0.0), wifiAlone(0.5)).first[1])
        // The window's margins (L-3): not at 9 min 55 s, at 9 min 50 s yes.
        assertEquals(MirrorStep.NONE, run(known(false), inside(0.0), wifiAlone(9.0 + 55.0 / 60)).first[1])
        assertEquals(MirrorStep.SECOND, run(known(false), inside(0.0), wifiAlone(9.0 + 50.0 / 60)).first[1])
        // Outside it counts as a fine fix.
        val (out, so) = run(known(true), wifiAlone(0.0, away), wifiAlone(1.5, away))
        assertEquals(listOf(MirrorStep.START, MirrorStep.SECOND), out)
        assertEquals(false, so.side)
    }

    @Test
    fun `rule 2 - a link fix confirms a GPS-started arrival within the window`() {
        // ±200 m, centre inside: unsure by the plain rule, confirmed at 2 min.
        val (steps, s) = run(known(false), inside(0.0), link(2.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.SECOND), steps)
        assertEquals(true, s.side)
        // Not at 30 s or 11 min; not without a confirmed router; not with the centre outside.
        assertEquals(MirrorStep.NONE, run(known(false), inside(0.0), link(0.5)).first[1])
        assertEquals(MirrorStep.NONE, run(known(false), inside(0.0), link(11.0)).first[1])
        assertEquals(MirrorStep.NONE, run(known(false), inside(0.0), link(2.0), zone = home.copy(networks = emptyList())).first[1])
        assertEquals(MirrorStep.NONE, run(known(false), inside(0.0), link(2.0, pastEdge, 100f)).first[1])
        // Never starts, never drops: outside, a link fix inside; inside with a pending outside.
        assertEquals(MirrorStep.NONE, mirrorStep(known(false), home, link(0.0)).second)
        val (drop, sd) = run(known(true), outside(0.0), link(1.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.NONE), drop)
        assertEquals(false, sd.pendingSide)
        // A sure link fix is a fine fix: it starts a pending side, not a GPS-backed one.
        val (_, ss) = run(known(false), link(0.0, near, 20f))
        assertEquals(true, ss.pendingSide)
        assertFalse(ss.pendingGps)
    }

    @Test
    fun `rule 2 needs a GPS-backed start - gps or a gnss-checked Wi-Fi fix (Q2)`() {
        assertEquals(MirrorStep.NONE, run(known(false), fix(0.0, near, 20f, "fused"), link(2.0)).first[1])
        assertEquals(MirrorStep.SECOND, run(known(false), fix(0.0, near, 20f, "vibb_wifi", "gnss"), link(2.0)).first[1])
        assertTrue(gpsStart("gps", null))
        assertTrue(gpsStart("vibb_apple", "gnss"))
        assertFalse(gpsStart("fused", null))
        assertFalse(gpsStart("network", null))
        assertFalse(gpsStart("vibb_wifi", "link"))
    }

    @Test
    fun `rev 2's divergences stay closed`() {
        // (a) A link-checked start, gps inside 30 s later, a link fix 3 min after the start: not paired (the start is not
        // GPS-backed; the gps fix is too soon to confirm and starts nothing new).
        val (a, sa) = run(known(false), link(0.0, near, 20f), inside(0.5), link(3.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.NONE, MirrorStep.NONE), a)
        assertEquals(false, sa.side)
        // (b) gps, gps 40 s later, link 10.5 min after the first: nothing.
        val (b, sb) = run(known(false), inside(0.0), fix(40.0 / 60, near, 20f), link(10.5))
        assertEquals(listOf(MirrorStep.START, MirrorStep.NONE, MirrorStep.NONE), b)
        assertEquals(false, sb.side)
        // (c) gps inside, sure outside a minute later, link 3 min after that: no run started (the outside drops it).
        val (c, sc) = run(known(false), inside(0.0), outside(1.0), link(4.0))
        assertEquals(listOf(MirrorStep.START, MirrorStep.DROP, MirrorStep.NONE), c)
        assertEquals(false, sc.side)
        assertNull(sc.pendingSide)
    }
}
