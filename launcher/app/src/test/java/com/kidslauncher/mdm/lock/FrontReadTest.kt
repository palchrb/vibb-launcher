package com.kidslauncher.mdm.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 144 §7.2's closed rule, case by case (its "Every case" table) and the event lists of §6 (14 and 16): the fold,
 * the pairing by order, the wake bound, the quiet time and settledness. Times are wall ms from an arbitrary zero.
 */
class FrontReadTest {
    private val us = "me.vibb.launcher"
    private val glance = GLANCE_CLASS
    private val home = "com.kidslauncher.mdm.ui.HomeActivity"
    private val blockedPkg = "android"
    private val app = "org.example.app"
    private val appMain = "org.example.app.Main"
    private val sos = "com.google.android.apps.safetyhub"
    private val sosAct = "com.google.android.apps.safetyhub.emergencysos.ui.EmergencySosActivity"
    private val dialerAct = "com.google.android.apps.safetyhub.emergencydialer.ui.EmergencyDialerActivity"
    private val dialPad = "com.google.android.apps.safetyhub.emergencydialer.ui.DialPadActivity"
    private val clock = "com.google.android.deskclock"
    private val timer = "com.android.deskclock.timer.ExpiredTimersActivity"
    private val dream = "android.service.dreams.DreamActivity"

    private fun r(at: Long, pkg: String, cls: String) = FrontEvent(FrontEventKind.RESUMED, at, pkg, cls)
    private fun p(at: Long, pkg: String, cls: String) = FrontEvent(FrontEventKind.PAUSED, at, pkg, cls)
    private fun s(at: Long, pkg: String, cls: String) = FrontEvent(FrontEventKind.STOPPED, at, pkg, cls)
    private fun off(at: Long) = FrontEvent(FrontEventKind.SCREEN_OFF, at)
    private fun on(at: Long) = FrontEvent(FrontEventKind.SCREEN_ON, at)
    private fun blocked(at: Long) = listOf(r(at, blockedPkg, BLOCKED_APP_ACTIVITY), p(at + 2, blockedPkg, BLOCKED_APP_ACTIVITY))

    private fun fold(events: List<FrontEvent>, casts: List<ScreenCast> = emptyList(), now: Long = 100_000L) =
        foldFront(FrontFold(), events, casts, castsSince = 0L, nowMs = now)

    private fun front(f: FrontFold, now: Long, resumed: Set<String> = emptySet(), settled: Boolean = true, emergency: Set<String> = emptySet()) =
        frontOf(f, now, FrontOurs(us, resumed), settled, emergency)

    private fun cover(pkg: String, cls: String) = Front(FrontKind.COVER, pkg, cls)

    @Test
    fun `K1 - a blocked start over the glance reads through to the glance - nothing once settled`() {
        val f = fold(listOf(r(0, us, glance), p(100, us, glance)) + blocked(103) + listOf(s(300, blockedPkg, BLOCKED_APP_ACTIVITY)))
        assertEquals(glance, f.n?.cls)
        assertEquals(Front.UNSETTLED, front(f, 400, settled = false))
        assertEquals(Front.NOTHING, front(f, 400))
        // Settled: the blocked start's RESUMED after the glance's PAUSED plus one more read with nothing new.
        val state = FrontReadState(fold = f, lossAt = 100, quietReads = 0, first = false)
        assertFalse(frontSettled(state))
        assertTrue(frontSettled(state.copy(quietReads = 1)))
        // Or the glance's own STOPPED.
        val stopped = foldFront(f, listOf(s(500, us, glance)), emptyList(), 0L, 100_000L)
        assertTrue(frontSettled(state.copy(fold = stopped)))
    }

    @Test
    fun `K1 - an ordinary app over the glance - a cover, then nothing after its lit stop and the quiet time`() {
        val f = fold(listOf(r(0, us, glance), p(100, us, glance), r(110, app, appMain), p(120, app, appMain), s(600, app, appMain), s(650, us, glance)))
        assertEquals(cover(app, appMain), front(f, 120))
        assertTrue(f.ended)
        assertEquals(cover(app, appMain), front(f, 650 + QUIET_MS - 1))
        assertEquals(Front.NOTHING, front(f, 650 + QUIET_MS))
    }

    @Test
    fun `K2 - a showWhenLocked cover, a floating one - a cover`() {
        assertEquals(cover(clock, timer), front(fold(listOf(r(0, us, glance), p(5, us, glance), r(11, clock, timer))), 5_000))
        // A floating cover pauses the glance and never stops it (rev 4's L6).
        assertEquals(cover(app, appMain), front(fold(listOf(r(0, us, glance), p(5, us, glance), r(8, app, appMain))), 9_000))
    }

    @Test
    fun `E20 - resume-while-pausing in both orders is a cover`() {
        // As measured: the glance's PAUSED 0-3 ms before X's RESUMED, X PAUSED and RESUMED again within 2 ms.
        val measured = fold(listOf(r(0, us, glance), p(1_000, us, glance), r(1_002, app, appMain), p(1_003, app, appMain), r(1_004, app, appMain), s(1_600, us, glance)))
        assertEquals(cover(app, appMain), front(measured, 3_000))
        // The order the table names: X RESUMED before the glance's PAUSED.
        val named = fold(listOf(r(0, us, glance), r(1_000, app, appMain), p(1_001, us, glance), s(1_600, us, glance)))
        assertEquals(cover(app, appMain), front(named, 3_000))
    }

    @Test
    fun `a hop A to B (16's emergency dialer) is never nothing`() {
        // §6.6 E16: EmergencyDialerActivity RESUMED, PAUSED 10 ms later, DialPadActivity RESUMED 2 ms after, the first STOPPED 0.76 s after.
        val events = listOf(r(0, us, glance), p(50, us, glance), r(77, sos, dialerAct), s(600, us, glance), p(5_000, sos, dialerAct), r(5_002, sos, dialPad), s(5_760, sos, dialerAct))
        // From the dialer's RESUMED on (before it the glance is the newest: ours).
        for (cut in 3..events.size) {
            val f = fold(events.take(cut))
            val now = events[cut - 1].atMs + 3_000
            assertTrue("after ${events[cut - 1]}", front(f, now, emergency = setOf(sos)).kind != FrontKind.NOTHING)
        }
        assertEquals(cover(sos, dialPad), front(fold(events), 10_000, emergency = setOf(sos)))
    }

    @Test
    fun `a hop to a cold process - A PAUSED, B RESUMED 93-120 ms later, A STOPPED after - B is the cover`() {
        val f = fold(listOf(r(0, app, "A"), p(1_000, app, "A"), r(1_120, "org.example.other", "B"), s(1_400, app, "A")))
        assertEquals(cover("org.example.other", "B"), front(f, 3_000))
    }

    @Test
    fun `rev 10's M2 - a hop within one class - the old instance's stop ends nothing`() {
        val f = fold(listOf(r(0, app, "A"), p(1_000, app, "A"), r(1_001, app, "A"), s(1_033, app, "A")))
        assertFalse(f.ended)
        assertEquals(cover(app, "A"), front(f, 5_000))
    }

    @Test
    fun `a trampoline that finishes first - held by the quiet time, 2 s for the emergency set`() {
        val gap = fold(listOf(r(0, sos, dialerAct), p(1_000, sos, dialerAct), s(1_010, sos, dialerAct)))
        assertEquals(cover(sos, dialerAct), front(gap, 1_010 + QUIET_MS + 100, emergency = setOf(sos)))
        assertEquals(cover(sos, dialerAct), front(gap, 1_010 + QUIET_EMERGENCY_MS - 1, emergency = setOf(sos)))
        assertEquals(Front.NOTHING, front(gap, 1_010 + QUIET_EMERGENCY_MS, emergency = setOf(sos)))
        // Not in the set: 0.4 s.
        assertEquals(Front.NOTHING, front(gap, 1_010 + QUIET_MS))
        // B came within the gap: a cover again.
        val next = foldFront(gap, listOf(r(1_300, sos, dialPad)), emptyList(), 0L, 100_000L)
        assertEquals(cover(sos, dialPad), front(next, 5_000, emergency = setOf(sos)))
    }

    @Test
    fun `K3 - a cover leaves and WM resumes the glance - ours`() {
        val f = fold(listOf(r(0, us, glance), p(10, us, glance), r(20, app, appMain), p(5_000, app, appMain), r(5_003, us, glance), s(5_550, app, appMain)))
        assertEquals(Front(FrontKind.OURS, us, glance), front(f, 6_000, resumed = setOf(glance)))
    }

    @Test
    fun `a floating cover closing into the cover under it`() {
        val f = fold(listOf(r(0, sos, sosAct), r(1_000, app, appMain), p(2_000, app, appMain), r(2_003, sos, sosAct), s(2_200, app, appMain)))
        assertEquals(cover(sos, sosAct), front(f, 5_000))
    }

    @Test
    fun `K4 - a cover leaves into a task that can't show - nothing after the quiet time (C26)`() {
        val f = fold(listOf(r(0, us, glance), p(10, us, glance)) + blocked(20) + listOf(r(700, sos, sosAct), p(7_000, sos, sosAct), s(7_400, sos, sosAct)))
        assertEquals(cover(sos, sosAct), front(f, 7_000, emergency = setOf(sos)))
        assertEquals(cover(sos, sosAct), front(f, 7_400 + 1_000, emergency = setOf(sos)))
        assertEquals(Front.NOTHING, front(f, 7_400 + QUIET_EMERGENCY_MS, emergency = setOf(sos)))
    }

    private val darkCasts = listOf(ScreenCast(on = false, atMs = 10_520), ScreenCast(on = true, atMs = 20_030))
    private val dark = listOf(off(10_000), on(20_000))

    @Test
    fun `K6 - a cover finishes in the dark - its sleep stop ignored, ended by the wake bound`() {
        val events = listOf(r(0, app, appMain), off(10_000), p(10_520, app, appMain), s(10_600, app, appMain), on(20_000))
        val f = fold(events, darkCasts)
        assertFalse("the sleep's stop ends nothing", f.ended)
        assertEquals(cover(app, appMain), front(f, 20_000 + WAKE_BOUND_MS - 1))
        assertEquals(Front.NOTHING, front(f, 20_000 + WAKE_BOUND_MS))
        // The glance's RESUMED at the wake (its task next): ours.
        val g = foldFront(f, listOf(r(20_004, us, glance)), darkCasts, 0L, 100_000L)
        assertEquals(Front(FrontKind.OURS, us, glance), front(g, 21_000, resumed = setOf(glance)))
    }

    @Test
    fun `K6 - a cover that survives the dark resumes after the wake (E10 1-42 ms)`() {
        val events = listOf(r(0, clock, timer), off(10_000), p(10_520, clock, timer), s(10_600, clock, timer), on(20_000), r(20_006, clock, timer))
        assertEquals(cover(clock, timer), front(fold(events, darkCasts), 60_000))
    }

    @Test
    fun `rev 10's H1 - SOS by the gesture resumed inside the dark ends only by a lit stop`() {
        val events = listOf(r(0, us, glance), off(10_000), p(10_520, us, glance), s(10_560, us, glance), r(15_000, sos, sosAct), on(20_000))
        val f = fold(events, darkCasts)
        assertEquals(cover(sos, sosAct), front(f, 60_000))
        // E10 as measured: the SOS RESUMED 1.10-1.15 s after the paired wake - a RESUMED after wakeAt: a cover.
        val measured = fold(listOf(r(0, us, glance), off(10_000), on(20_000), r(20_002, us, glance), p(21_100, us, glance), r(21_120, sos, sosAct)), darkCasts)
        assertEquals(cover(sos, sosAct), front(measured, 60_000))
    }

    @Test
    fun `rev 9's M1 - a cover finished in the dark, then an alarm or a blocked start at the wake`() {
        val base = listOf(r(0, sos, sosAct), off(10_000), s(10_600, sos, sosAct), on(20_000))
        assertEquals(cover(clock, timer), front(fold(base + r(20_010, clock, timer), darkCasts), 60_000))
        val withBlocked = fold(base + blocked(20_010), darkCasts)
        assertEquals("transparent: the wake bound still runs", cover(sos, sosAct), front(withBlocked, 20_000 + WAKE_BOUND_MS - 1))
        assertEquals(Front.NOTHING, front(withBlocked, 20_000 + WAKE_BOUND_MS))
    }

    @Test
    fun `rev 9's H1 - the lock-up from Home, the wake, then a blocked start - nothing, no phantom cover`() {
        val events = listOf(r(0, us, home), off(10_000), r(10_100, us, glance), p(10_520, us, home), s(10_600, us, home), on(20_000), r(20_005, us, glance), p(30_000, us, glance)) +
            blocked(30_003) + listOf(s(30_200, blockedPkg, BLOCKED_APP_ACTIVITY), s(30_300, us, glance))
        val f = fold(events, darkCasts)
        assertEquals(glance, f.n?.cls)
        assertEquals(Front.NOTHING, front(f, 31_000))
    }

    @Test
    fun `E21 - a blocked start over a running cover - nothing once the cover's lit stop is read`() {
        val f = fold(listOf(r(0, sos, sosAct), p(1_000, sos, sosAct)) + blocked(1_020) + listOf(s(1_400, sos, sosAct)))
        assertEquals(cover(sos, sosAct), front(f, 1_200, emergency = setOf(sos)))
        assertEquals(Front.NOTHING, front(f, 1_400 + QUIET_EMERGENCY_MS, emergency = setOf(sos)))
    }

    @Test
    fun `K7 - our start dropped - the front as before the start - retry`() {
        val f = fold(listOf(r(0, us, glance), p(100, us, glance)) + blocked(103) + listOf(s(400, us, glance)))
        assertEquals(Front.NOTHING, front(f, 2_000))
    }

    @Test
    fun `K14 and E4 - a dream's screen events don't pair - the dream is a cover`() {
        // E4: SCREEN_NON_INTERACTIVE at the dream's start with no ACTION_SCREEN_OFF; the dream RESUMED 65-70 ms later.
        val start = listOf(r(0, us, glance), off(10_000), p(10_060, us, glance), r(10_068, clock, dream))
        val early = fold(start, now = 11_000)
        assertEquals("the off event waits for its pairing", 3, early.pending.size)
        assertEquals(Front.UNSETTLED, frontNow(FrontReadState(fold = early, first = false), FrontNeed.NOW, 11_000, FrontOurs(us)))
        val late = fold(start, now = 12_001)
        assertTrue(late.pending.isEmpty())
        assertFalse("unpaired: no dark", late.dark)
        assertEquals(cover(clock, dream), front(late, 12_001))
        // A tap: the dream PAUSED, the glance RESUMED 2 ms later, SCREEN_INTERACTIVE unpaired, the dream STOPPED ~40 ms later.
        val tap = foldFront(late, listOf(p(20_000, clock, dream), r(20_002, us, glance), on(20_003), s(20_040, clock, dream)), emptyList(), 0L, 30_000L)
        assertEquals(Front(FrontKind.OURS, us, glance), front(tap, 30_000, resumed = setOf(glance)))
        assertNull(tap.wakeAt)
    }

    @Test
    fun `E10's finding 3 - pairing by order - our screen-off after the next SCREEN_INTERACTIVE`() {
        // A 273 ms dark; our screen-off came 5 ms after the next SCREEN_INTERACTIVE stamp.
        val casts = listOf(ScreenCast(false, 278), ScreenCast(true, 300))
        val f = fold(listOf(off(0), on(273)), casts, now = 5_000)
        assertEquals(0L, f.darkAt)
        assertEquals(273L, f.wakeAt)
        assertFalse(f.dark)
        assertEquals(setOf(ScreenCast(false, 278), ScreenCast(true, 300)), f.usedCasts)
        // Each event takes the first unused broadcast of its kind from just before it on, within 2 s.
        assertEquals(ScreenCast(false, 278), screenCastFor(off(0), casts, emptySet(), 0L))
        assertNull(screenCastFor(off(0), listOf(ScreenCast(false, 2_100)), emptySet(), 0L))
        assertNull("used", screenCastFor(off(0), casts, setOf(ScreenCast(false, 278)), 0L))
        // Before our receiver existed (a new process): paired by assumption.
        assertNotNull(screenCastFor(on(500), emptyList(), emptySet(), castsSince = 10_000L))
    }

    @Test
    fun `E10 - the sleep's pause and stop between the screen events never end a cover`() {
        // SCREEN_NON_INTERACTIVE first, the sleep's PAUSED 0.50-0.54 s and STOPPED 0.53-0.63 s after it, our broadcast ~0.5 s.
        val events = listOf(r(0, app, appMain), off(10_000), p(10_520, app, appMain), s(10_600, app, appMain))
        val f = fold(events, listOf(ScreenCast(false, 10_540)), now = 11_000)
        assertTrue(f.dark)
        assertFalse(f.ended)
        assertEquals(cover(app, appMain), front(f, 11_000))
    }

    @Test
    fun `the Android-open lock-up's follow-up read - the front at the paired off event`() {
        val events = listOf(r(0, us, home), p(1_000, us, home), r(1_077, sos, dialerAct), s(1_700, us, home), off(10_000), r(10_100, us, glance), p(10_520, sos, dialerAct), s(10_600, sos, dialerAct))
        val f = fold(events, listOf(ScreenCast(false, 10_520)), now = 11_000)
        val state = FrontReadState(fold = f, first = false)
        assertEquals(cover(sos, dialerAct), frontAtDark(state, 10_520, FrontOurs(us), setOf(sos)))
        // Not reached (no paired off event at this screen-off): unsettled.
        assertEquals(Front.UNSETTLED, frontAtDark(FrontReadState(fold = fold(events.take(4)), first = false), 10_520, FrontOurs(us)))
        // Home at the dark: ours, never a cover to keep.
        val fromHome = fold(listOf(r(0, us, home), off(10_000), r(10_100, us, glance)), listOf(ScreenCast(false, 10_520)), now = 11_000)
        assertEquals(FrontKind.OURS, frontAtDark(FrontReadState(fold = fromHome, first = false), 10_520, FrontOurs(us)).kind)
    }

    @Test
    fun `K9 - a new process - settled by its first read plus one more with nothing new`() {
        val events = listOf(r(0, us, glance), p(100, us, glance), s(700, us, glance))
        val first = frontAfterRead(FrontReadState(), events, emptyList(), castsSince = 50_000L, nowMs = 50_000L)
        assertFalse(first.first)
        assertEquals(0, first.quietReads)
        assertEquals(Front.UNSETTLED, frontNow(first, FrontNeed.NOW, 50_000, FrontOurs(us)))
        val second = frontAfterRead(first, emptyList(), emptyList(), 50_000L, 50_200L)
        assertEquals(1, second.quietReads)
        assertEquals(Front.NOTHING, frontNow(second, FrontNeed.NOW, 50_200, FrontOurs(us)))
        // An empty fold: the wake bound's nothing after a paired wake; unsettled without one.
        val empty = frontAfterRead(FrontReadState(), listOf(on(40_000)), emptyList(), 50_000L, 50_000L)
        assertEquals(Front.NOTHING, frontNow(empty, FrontNeed.NOW, 50_000, FrontOurs(us)))
        assertEquals(Front.UNSETTLED, frontNow(frontAfterRead(FrontReadState(), emptyList(), emptyList(), 50_000L, 50_000L), FrontNeed.NOW, 50_000, FrontOurs(us)))
    }

    @Test
    fun `K18 - a loss read that hasn't reached the glance's pause is unsettled`() {
        val state = FrontReadState(fold = fold(listOf(r(0, us, glance))), lossAt = 5_000L, first = false)
        assertFalse(frontReached(state, FrontNeed.LOSS))
        assertEquals(Front.UNSETTLED, frontNow(state, FrontNeed.LOSS, 5_100, FrontOurs(us)))
        val reached = state.copy(fold = foldFront(state.fold, listOf(p(5_002, us, glance)), emptyList(), 0L, 6_000L))
        assertTrue(frontReached(reached, FrontNeed.LOSS))
        // A wake read before the paired SCREEN_INTERACTIVE is folded: unsettled.
        assertFalse(frontReached(state.copy(wakeCastAt = 9_000L), FrontNeed.WAKE))
    }

    @Test
    fun `the window - kept reads overlap the last, a gap past a minute or a future stamp starts afresh`() {
        val now = 1_000_000L
        val kept = FrontReadState(fold = FrontFold(newest = now - 120_000L), lastReadAt = now - 200L, first = false)
        assertEquals("from the last read less the overlap", now - 200L - FRONT_OVERLAP_MS, frontQueryStart(kept.copy(fold = FrontFold(newest = now - 200L)), now))
        // A cover up for two minutes (its RESUMED long ago): a minute back at most, never an hour each poll.
        assertEquals(now - FRONT_WINDOW_MS, frontQueryStart(kept, now))
        assertEquals(now - FRONT_DEEP_MS, frontQueryStart(kept.copy(lastReadAt = now - FRONT_WINDOW_MS - 1), now))
        assertEquals(now - FRONT_DEEP_MS, frontQueryStart(kept, now, deep = true))
        assertFalse(frontResetDue(kept, emptyList(), now))
        assertTrue(frontResetDue(kept.copy(lastReadAt = now - FRONT_WINDOW_MS - 1), emptyList(), now))
        assertTrue(frontResetDue(kept, listOf(r(now + FRONT_FUTURE_MS + 1, app, appMain)), now))
        // Events read twice in the overlap are folded once.
        val f = fold(listOf(r(0, app, appMain), p(100, app, appMain)))
        val again = foldFront(f, listOf(p(100, app, appMain), s(500, app, appMain)), emptyList(), 0L, 100_000L)
        assertTrue(again.ended)
        assertEquals(f.recentKeys.size + 1, again.recentKeys.size)
    }
}
