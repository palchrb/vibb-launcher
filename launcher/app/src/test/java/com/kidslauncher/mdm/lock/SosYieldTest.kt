package com.kidslauncher.mdm.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * qa-25b-25f H1: the "sos" yield (without usage access, design 144 §7.12) - QA's scenarios, each as the decision it now
 * gets. Design 144 row 8: lock task is no longer narrowed for it (dead as the face, Android's locked keyguard holds).
 */
class SosYieldTest {
    private val base = RefrontInputs(locked = true, lockResumed = false, interactive = true, ourCall = false,
        android = AndroidLoss.WAIT, androidWaited = true,
        telecomInCall = false, emergencyFlow = false, alarmRinging = false)

    private fun code(path: String) = listOf("src/main/$path", "app/src/main/$path").map(::File).first { it.exists() }.readText()
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\\n]*"), "")

    private fun body(code: String, name: String): String {
        val start = code.indexOf("fun $name(")
        assertTrue("fun $name exists", start >= 0)
        val rest = code.substring(start)
        return rest.substring(0, Regex("""\n    }\n""").find(rest)?.range?.first ?: rest.length)
    }

    @Test
    fun `1 - Recents to an allowed app's thumbnail in the window - the sos yield`() {
        // The stop of the lock in the window marks SOS and the check yields to it ...
        assertTrue(sosGestureLikely(lastScreenOnAtMs = 10_000L, leftFrontAtMs = 10_900L, sosAppPresent = true))
        val action = refrontAction(base.copy(sosFlow = true), 0)
        assertEquals(RefrontAction.Yield("sos"), action)
        assertTrue(sosMarkKept(action))
        // The pause before it (Recents itself) waits the grace only, then re-fronts.
        assertEquals(SOS_PAUSE_GRACE_MS, pauseRefrontDelayMs(10_000L, 10_200L))
        assertTrue(refrontAction(base, 0) is RefrontAction.Refront)
    }

    @Test
    fun `2 - a system-dialer call that woke the screen - its own yield, the mark ends, the lock comes back after it`() {
        val during = refrontAction(base.copy(telecomInCall = true, sosFlow = true), 0)
        assertEquals(RefrontAction.Yield("system_call"), during)
        assertFalse("the mark ends", sosMarkKept(during))
        // After the call the mark is gone (sosFlow false): re-front.
        assertTrue(refrontAction(base, 0) is RefrontAction.Refront)
    }

    @Test
    fun `3 - an allowed app's full-screen intent in the window - the sos yield`() {
        assertEquals(RefrontAction.Yield("sos"), refrontAction(base.copy(sosFlow = true), 0))
    }

    @Test
    fun `4 - the system clock's alarm in the window - an alarm yield, never SOS`() {
        val action = refrontAction(base.copy(alarmRinging = true, sosFlow = true), 0)
        assertEquals(RefrontAction.Yield("alarm"), action)
        assertFalse(sosMarkKept(action))
        assertEquals(null, alarmAfterResume(1_000L, "alarm"))
    }

    @Test
    fun `5 - VoIP and our own call screen are never SOS`() {
        // VoIP and our own call screen are never SOS either.
        assertFalse(sosMarkKept(refrontAction(base.copy(voipCall = true, sosFlow = true), 0)))
        assertFalse(sosMarkKept(refrontAction(base.copy(ourCall = true, sosFlow = true), 0)))
    }

    @Test
    fun `the yield is short and ends when the lock is in front or the screen goes off`() {
        assertEquals(15_000L, SOS_FLOW_MS)
        assertFalse(sosMarkKept(refrontAction(base.copy(lockResumed = true, sosFlow = true), 0)))
        assertFalse(sosMarkKept(refrontAction(base.copy(interactive = false, sosFlow = true), 0)))
        assertFalse(sosFlowNow(untilMs = 25_000L, nowMs = 25_000L, ownScreenInFront = false))
    }

    @Test
    fun `design 144 row 8 - the runtime no longer narrows lock task for the yield`() {
        val runtime = code("java/com/kidslauncher/mdm/lock/PinLockRuntime.kt")
        val check = body(runtime, "runRefrontCheck")
        assertTrue(check.contains("val sos = sosMarkKept(action)"))
        assertTrue(check.contains("if (!sos) sosFlowUntilElapsed = 0L"))
        assertFalse(runtime.contains("narrowForSos"))
        assertFalse(code("java/com/kidslauncher/mdm/lock/LockTaskChrome.kt").contains("sosYield"))
    }
}
