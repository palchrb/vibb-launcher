package com.kidslauncher.mdm.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design 144 §7.5-§7.8: the one input every start asks, the rule with the access on, the SOS window and the loop bound. */
class GlanceStartTest {
    private val sos = "com.google.android.apps.safetyhub"
    private val emergency = setOf(sos, "com.android.phone", "com.google.android.cellbroadcastreceiver")
    private val cover = Front(FrontKind.COVER, "org.example.app", "org.example.app.Main")
    private val sosCover = Front(FrontKind.COVER, sos, "x.EmergencySosActivity")
    private val ours = Front(FrontKind.OURS, "me.vibb.launcher", GLANCE_CLASS)

    @Test
    fun `each start with Android locked - only over nothing or ours, never in doubt or with a guard`() {
        assertTrue(glanceStartAllowed(Front.NOTHING, guards = false, androidLocked = true, emergency = emergency))
        assertTrue(glanceStartAllowed(ours, false, true, emergency))
        assertFalse(glanceStartAllowed(cover, false, true, emergency))
        assertFalse(glanceStartAllowed(sosCover, false, true, emergency))
        assertFalse("doubt never starts the glance", glanceStartAllowed(Front.UNSETTLED, false, true, emergency))
        assertFalse(glanceStartAllowed(Front.NOTHING, guards = true, androidLocked = true, emergency = emergency))
        // Without the access: today's own gate alone.
        assertTrue(glanceStartAllowed(Front.NO_ACCESS, guards = true, androidLocked = true, emergency = emergency))
    }

    @Test
    fun `each start with Android open - unless the front is a screen of the emergency set, or in doubt`() {
        assertTrue("the kid's app", glanceStartAllowed(cover, false, androidLocked = false, emergency = emergency))
        assertTrue(glanceStartAllowed(ours, false, false, emergency))
        for (pkg in emergency) assertFalse(pkg, glanceStartAllowed(Front(FrontKind.COVER, pkg, "x.A"), false, false, emergency))
        assertFalse(glanceStartAllowed(Front.UNSETTLED, false, false, emergency))
        assertFalse(glanceStartAllowed(cover, guards = true, androidLocked = false, emergency = emergency))
    }

    @Test
    fun `the lock-up with Android open - the kept front, then the follow-up read's step aside`() {
        assertTrue("the dialer from Home, up", lockUpSkipsForKept(KeptFront(sos, "x.EmergencyDialerActivity", ended = false), emergency))
        assertFalse("stopped", lockUpSkipsForKept(KeptFront(sos, "x.EmergencyDialerActivity", ended = true), emergency))
        assertFalse("an app", lockUpSkipsForKept(KeptFront("org.example.app", "x.Main", ended = false), emergency))
        assertFalse("unknown after 10 s: the start, then the follow-up read", lockUpSkipsForKept(null, emergency))
        assertTrue(stepAsideAfterLockUp(sosCover, emergency))
        assertFalse(stepAsideAfterLockUp(cover, emergency))
        assertFalse("unsettled: the glance stays (today's lock-up)", stepAsideAfterLockUp(Front.UNSETTLED, emergency))
        // The kept front: a screen not ours newer than ours.
        val home = FrontFold(n = FrontActivity("me.vibb.launcher", "com.kidslauncher.mdm.ui.HomeActivity", 0))
        assertNull(keptFrontOf(home, "me.vibb.launcher"))
        assertEquals(KeptFront(sos, "x.D", false), keptFrontOf(home.copy(n = FrontActivity(sos, "x.D", 10)), "me.vibb.launcher"))
    }

    private val locked = RefrontInputs(
        locked = true, lockResumed = false, interactive = true, ourCall = false, telecomInCall = false, emergencyFlow = false,
        alarmRinging = false, android = AndroidLoss.LOCKED, androidFreshLoss = false, front = Front.NOTHING,
    )

    @Test
    fun `the rule with the access - nothing in front re-fronts, a cover or doubt is left and polled`() {
        assertEquals(RefrontAction.Refront(FRONT_POLL_MS, noUserAction = true), refrontAction(locked, 0))
        assertEquals("no fresh-loss rule with the access (row 12)", RefrontAction.Refront(FRONT_POLL_MS, noUserAction = true), refrontAction(locked.copy(androidFreshLoss = false), 3))
        assertEquals(RefrontAction.Yield("cover", FRONT_POLL_MS), refrontAction(locked.copy(front = cover), 0))
        assertEquals(RefrontAction.Yield("unsettled", FRONT_POLL_MS), refrontAction(locked.copy(front = Front.UNSETTLED), 0))
        // Ours: nothing, the poll going on (the cancelled ask's dialer is seen to stop, row 14).
        assertEquals(RefrontAction.Yield("ours", FRONT_POLL_MS), refrontAction(locked.copy(front = ours), 0))
        assertEquals(RefrontAction.Yield("ours", FRONT_POLL_MS), refrontAction(locked.copy(androidOurs = true), 0))
        assertEquals(RefrontAction.Stop, refrontAction(locked.copy(interactive = false), 0))
        assertEquals(RefrontAction.Stop, refrontAction(locked.copy(lockResumed = true), 0))
        assertEquals(RefrontAction.AndroidLeave, refrontAction(locked.copy(android = AndroidLoss.OPEN), 0))
        assertEquals(RefrontAction.AndroidWait, refrontAction(locked.copy(android = AndroidLoss.WAIT), 0))
        // Row 7: SOS by timing isn't read with the access.
        assertEquals(RefrontAction.Refront(FRONT_POLL_MS, noUserAction = true), refrontAction(locked.copy(sosFlow = true), 0))
    }

    @Test
    fun `the guards - a call for its whole length, the others end early on a quiet read with nothing in front`() {
        assertEquals(RefrontAction.Yield("call", CALL_GUARD_RECHECK_MS), refrontAction(locked.copy(ourCall = true), 0))
        assertEquals(RefrontAction.Yield("system_call", CALL_GUARD_RECHECK_MS), refrontAction(locked.copy(telecomInCall = true), 0))
        for ((reason, inputs) in listOf(
            "emergency" to locked.copy(emergencyFlow = true),
            "alarm" to locked.copy(alarmRinging = true),
            "voip" to locked.copy(voipCall = true),
        )) {
            assertEquals(reason, RefrontAction.Yield(reason, FRONT_POLL_MS), refrontAction(inputs.copy(front = cover), 0))
            assertEquals(reason, RefrontAction.Yield(reason, FRONT_POLL_MS), refrontAction(inputs.copy(front = Front.UNSETTLED), 0))
            assertEquals(reason, RefrontAction.Refront(FRONT_POLL_MS, noUserAction = true, endedGuard = reason), refrontAction(inputs, 0))
        }
    }

    @Test
    fun `the SOS window - a nothing read waits for its end, a tagged screen-on doesn't`() {
        assertEquals(SOS_GESTURE_WINDOW_MS - 1_000L + SOS_WINDOW_TAIL_MS, sosWindowWaitMs(10_000L, powerWake = false, nowMs = 11_000L))
        assertEquals(0L, sosWindowWaitMs(10_000L, powerWake = true, nowMs = 11_000L))
        assertEquals(0L, sosWindowWaitMs(10_000L, powerWake = false, nowMs = 13_000L))
        assertEquals(0L, sosWindowWaitMs(null, powerWake = false, nowMs = 13_000L))
        assertEquals(RefrontAction.Yield("sos_window", 2_250L), refrontAction(locked.copy(sosWindowWaitMs = 2_250L), 0))
        assertEquals("a cover is left whatever the window", RefrontAction.Yield("cover", FRONT_POLL_MS), refrontAction(locked.copy(front = cover, sosWindowWaitMs = 2_250L), 0))
    }

    @Test
    fun `the loop bound - three quick re-fronts, then none until the glance holds 2 s`() {
        var b = LoopBound()
        var now = 0L
        repeat(LOOP_BOUND) {
            assertTrue(b.allows())
            b = b.refronted(now).resumed(now + 200).lost(now + 1_000)
            now += 1_500
        }
        assertFalse(b.allows())
        assertEquals("loop bound", b.reached())
        // The glance resumes by itself and holds 2 s: the count starts again.
        b = b.resumed(now).lost(now + STABLE_MS)
        assertTrue(b.allows())
        assertEquals(0, b.inARow)
        // A start that never resumed (the confirm) counts too.
        assertEquals(1, LoopBound().refronted(0).lost(CONFIRM_MS).inARow)
        // A loss with no re-front before it counts nothing.
        assertEquals(0, LoopBound().resumed(0).lost(100).inARow)
    }

    @Test
    fun `the ceiling - six per screen-on, again after the glance held 5 min, new at each screen-off`() {
        var b = LoopBound()
        var now = 0L
        repeat(SCREEN_ON_CEILING) {
            assertTrue(b.allows())
            b = b.refronted(now).resumed(now + 200).lost(now + 200 + STABLE_MS)
            now += 10_000
        }
        assertEquals(0, b.inARow)
        assertFalse(b.allows())
        assertEquals("ceiling reached", b.reached())
        b = b.resumed(now).lost(now + CEILING_HELD_MS)
        assertTrue(b.allows())
        assertEquals(0, b.total)
        assertTrue("a screen-off starts a new one", LoopBound().allows())
        assertEquals(RefrontAction.Stop, refrontAction(locked.copy(loopAllows = false), 0))
    }

    @Test
    fun `the VoIP call screen's reopen - once per call per screen-on with the access and Android locked`() {
        assertTrue(voipReopenAllowed(frontReads = false, androidLocked = true, reopened = true, nothingAfter = true))
        assertTrue(voipReopenAllowed(frontReads = true, androidLocked = false, reopened = true, nothingAfter = true))
        assertTrue(voipReopenAllowed(true, true, reopened = false, nothingAfter = false))
        assertFalse(voipReopenAllowed(true, true, reopened = true, nothingAfter = false))
        assertFalse(voipReopenAllowed(true, true, reopened = false, nothingAfter = true))
    }

    @Test
    fun `the reads run with the switch, usage access and the face - else today's code`() {
        assertTrue(frontReadsOn(switchOn = true, usageAccess = true, face = true))
        assertFalse("the off switch", frontReadsOn(false, true, true))
        assertFalse(frontReadsOn(true, false, true))
        assertFalse("unread", frontReadsOn(true, null, true))
        assertFalse(frontReadsOn(true, true, face = false))
        // Without the access every row of today, unchanged (the front's default).
        assertEquals(Front.NO_ACCESS, RefrontInputs(true, false, true, false, false, false, false).front)
    }

    @Test
    fun `QA H1 and M4 - a refused RemoteLock or process start locks Android only when the read is in doubt`() {
        // H1: RemoteLock with Android open after an hour in one app with no events - the deep read is empty: unsettled.
        val empty = frontNow(frontAfterRead(FrontReadState(), emptyList(), emptyList(), 0L, 10_000_000L, deep = true), FrontNeed.NOW, 10_000_000L, FrontOurs("me.vibb.launcher"))
        assertEquals(Front.UNSETTLED, empty)
        assertFalse(glanceStartAllowed(empty, false, androidLocked = false, emergency = emergency))
        assertTrue(relockOnRefusal(empty, androidLocked = false, relockSite = true))
        // M4: the kid in the emergency dialer when the launcher restarts - no lockNow (it would end the dialer, E19).
        assertFalse(relockOnRefusal(sosCover, androidLocked = false, relockSite = true))
        assertFalse("Android locked: the poll", relockOnRefusal(Front.UNSETTLED, androidLocked = true, relockSite = true))
        assertFalse("not a start meant to lock", relockOnRefusal(Front.UNSETTLED, androidLocked = false, relockSite = false))
    }

    @Test
    fun `QA H2 - the notice wake and VoIP's wake after a lock-up from an app start without a read`() {
        // A power press from an allowed app: the app's PAUSED/STOPPED come in the dark, the glance (started by the lock-up)
        // isn't resumed in the dark - the fold names the app.
        val app = "org.example.app"
        val events = listOf(
            FrontEvent(FrontEventKind.RESUMED, 0, app, "A"), FrontEvent(FrontEventKind.SCREEN_OFF, 10_000),
            FrontEvent(FrontEventKind.PAUSED, 10_520, app, "A"), FrontEvent(FrontEventKind.STOPPED, 10_600, app, "A"),
        )
        val f = foldFront(FrontFold(), events, listOf(ScreenCast(false, 10_510)), 0L, 60_000L)
        assertEquals(FrontKind.COVER, frontOf(f, 60_000L, FrontOurs("me.vibb.launcher"), settled = true).kind)
        // So a dark start right after this screen-off's lock-up (the glance on top) takes no read: today's start.
        assertTrue(darkStartWithoutRead(interactive = false, lockOnTop = true))
        assertFalse("stepped aside or skipped: the read decides", darkStartWithoutRead(interactive = false, lockOnTop = false))
        assertFalse("lit: the read decides", darkStartWithoutRead(interactive = true, lockOnTop = true))
    }

    @Test
    fun `gate B-1 - ProcessStart reads the cached switch, a sync's never overwritten`() {
        assertTrue("cached On: never today's path", frontSwitchAtStart(syncSeen = false, current = false, cached = true))
        assertFalse(frontSwitchAtStart(syncSeen = false, current = false, cached = false))
        assertFalse("no cached policy or no key: off", frontSwitchAtStart(syncSeen = false, current = false, cached = null))
        assertFalse("a sync's Off stays", frontSwitchAtStart(syncSeen = true, current = false, cached = true))
        assertTrue("a sync's On stays", frontSwitchAtStart(syncSeen = true, current = true, cached = false))
        // With the switch and the access read, the start's gate takes the read: the dialer (Android open) is refused.
        assertTrue(frontReadsOn(frontSwitchAtStart(false, false, true), usageAccess = true, face = true))
        assertFalse(glanceStartAllowed(Front(FrontKind.COVER, "com.android.phone", "com.android.phone.EmergencyDialer"), false, androidLocked = false, emergency = emergency))
    }

    @Test
    fun `gate B-1 - the switch and the access are read before ProcessStart is dispatched`() {
        val path = "java/com/kidslauncher/mdm/lock/PinLockRuntime.kt"
        val runtime = listOf("src/main/$path", "app/src/main/$path").map { java.io.File(it) }.first { it.exists() }.readText()
        val read = runtime.indexOf("\n            frontReadsAtStart(app)\n")
        val dispatch = runtime.indexOf("LockEvent.ProcessStart(active, interactive(app)")
        assertTrue("frontReadsAtStart(app) must run right before ProcessStart's dispatch", read in 0 until dispatch)
    }
}
