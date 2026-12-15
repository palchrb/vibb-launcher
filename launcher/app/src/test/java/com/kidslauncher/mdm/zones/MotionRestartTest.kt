package com.kidslauncher.mdm.zones

import com.kidslauncher.mdm.server.ServerJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner's Jelly (2026-12-15): still from 22:06, the self-update at 11:01 started a new process moved, and its first
 * beat reported a ±158 m router fix as fresh. The heartbeat's flags now survive a restart by the still origin's rule
 * ([restoredMotion]): same boot, the origin watching and seen alive within [STILL_RESTART_GAP_MAX_MS].
 */
class MotionRestartTest {
    private val minute = 60_000L
    private val still = 1_797_890_760_000L // 22:06
    private val alive = still + 12 * 60 * minute + 45 * minute // 10:51, the last report before the update
    private val boot = 7

    /** A fresh fix at rest at 22:06: `STILL`. */
    private val flags = MotionFlags().moved(1).afterTry(1, still, heartbeat = true, nowMs = still)
    private val kept = flags.kept(boot, elapsedMs = 5_000_000)
    private val origin = StillOrigin().armed(still).alive(alive)

    private fun restart(atMs: Long, nowBoot: Int = boot, nowElapsed: Long = 6_000_000) =
        restoredMotion(kept, origin.keptAcrossRestart(atMs), nowBoot, nowElapsed)

    @Test
    fun `a restart within the gap keeps STILL, a new process's own fires and scan stamp`() {
        assertEquals(Motion.STILL, flags.motion(sensor = true, anchor = true))
        val r = restart(alive + 20 * minute)
        assertEquals(Motion.STILL, r.motion(sensor = true, anchor = true))
        assertTrue(r.restored)
        assertEquals(still, r.stillSinceMs)
        assertEquals("the count is the process's own", 0, r.fires)
        assertEquals("no scan from before the gap", 6_000_000L, r.movedAtElapsedMs)
        assertEquals(kept, ServerJson.decodeFromString(KeptMotion.serializer(), ServerJson.encodeToString(KeptMotion.serializer(), kept)))
    }

    @Test
    fun `past the gap, after a reboot or with nothing kept the new process starts moved`() {
        assertEquals(Motion.MOVED, restart(alive + 46 * minute).motion(sensor = true, anchor = true))
        assertEquals(Motion.MOVED, restart(alive + minute, nowBoot = boot + 1).motion(sensor = true, anchor = true))
        assertEquals(Motion.MOVED, restart(alive + minute, nowBoot = -1).motion(sensor = true, anchor = true))
        assertEquals(Motion.MOVED, restart(alive + minute, nowElapsed = 4_000_000).motion(sensor = true, anchor = true))
        assertEquals(Motion.MOVED, restoredMotion(null, true, boot, 6_000_000).motion(sensor = true, anchor = true))
        assertFalse(restart(alive + 46 * minute).restored)
        // An origin that fired and wasn't armed again keeps nothing.
        val fired = origin.fired(alive - minute)
        assertEquals(Motion.MOVED, restoredMotion(kept, fired.keptAcrossRestart(alive), boot, 6_000_000).motion(sensor = true, anchor = true))
    }

    @Test
    fun `a fire after the restart is a move, and a fresh fix ends the restored mark`() {
        val r = restart(alive + 20 * minute)
        val fired = r.moved(6_100_000)
        assertEquals(Motion.MOVED, fired.motion(sensor = true, anchor = true))
        assertFalse(fired.restored)
        val fixed = r.afterTry(0, alive + 30 * minute, heartbeat = true, nowMs = alive + 30 * minute)
        assertEquals(Motion.STILL, fixed.motion(sensor = true, anchor = true))
        assertFalse(fixed.restored)
    }

    @Test
    fun `kept flags on the move stay moved, and the restored gap is no D7 evidence or fence echo`() {
        val moving = MotionFlags().afterTry(0, still, heartbeat = true, nowMs = still, moving = true).kept(boot, 5_000_000)
        assertEquals(Motion.MOVED, restoredMotion(moving, true, boot, 6_000_000).motion(sensor = true, anchor = true))
        assertTrue(d7Applies(Motion.STILL, mismatchSinceFresh = false))
        assertFalse(d7Applies(Motion.STILL, mismatchSinceFresh = false, restored = true))
        assertTrue(stillSinceRegistration(Motion.STILL, 6_000_100, 6_000_000, 6_000_200, fires = 0, movedAtElapsedMs = 6_000_000))
        assertFalse(stillSinceRegistration(Motion.STILL, 6_000_100, 6_000_000, 6_000_200, fires = 0, movedAtElapsedMs = 6_000_000, restored = true))
    }
}
