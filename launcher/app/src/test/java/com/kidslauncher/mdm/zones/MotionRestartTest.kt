package com.kidslauncher.mdm.zones

import com.kidslauncher.mdm.server.ServerJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The owner's Jelly (2026-12-15): still from 22:06, the self-update at 11:01 started a new process moved, and its first
 * beat reported a ±158 m router fix as fresh. The heartbeat's flags now survive our own self-update only: stamped right
 * before the commit, restored when the new process reads the stamp and arms its trigger within
 * [SELF_UPDATE_RESTORE_MAX_MS] of it, the same boot ([restoredMotion], [MotionFlags.armed]).
 */
class MotionRestartTest {
    private val minute = 60_000L
    private val still = 1_797_890_760_000L // 22:06
    private val boot = 7
    private val stampAt = 50_000_000L // elapsed realtime at the commit

    /** A fresh fix at rest at 22:06: `STILL`. */
    private val flags = MotionFlags().moved(1).afterTry(1, still, heartbeat = true, nowMs = still)
    private val stamp = flags.kept(boot, stampAt)

    private fun MotionFlags.gate() = motion(sensor = true, anchor = true)

    @Test
    fun `our own update keeps STILL once the trigger is armed close to the stamp`() {
        assertEquals(Motion.STILL, flags.gate())
        val r = restoredMotion(stamp, boot, stampAt + 10_000) // the Jelly's ~10 s
        assertTrue(r.restored)
        assertEquals("MOVED until the trigger is armed", Motion.MOVED, r.gate())
        val armed = r.armed(stampAt + 15_000)
        assertEquals(Motion.STILL, armed.gate())
        assertTrue("no D7 or echo until a fresh fix", armed.restored)
        assertEquals(still, armed.stillSinceMs)
        assertEquals("the count is the process's own", 0, armed.fires)
        assertEquals("no scan from before the gap", stampAt + 10_000, armed.movedAtElapsedMs)
    }

    @Test
    fun `no stamp, an old stamp, another boot or an arm past the bound is MOVED`() {
        val bound = SELF_UPDATE_RESTORE_MAX_MS
        assertEquals("a crash or the low-memory killer: no stamp", Motion.MOVED, restoredMotion(null, boot, stampAt).armed(stampAt).gate())
        assertEquals(Motion.MOVED, restoredMotion(stamp, boot, stampAt + bound + 1).armed(stampAt + bound + 2).gate())
        assertEquals(Motion.MOVED, restoredMotion(stamp, boot + 1, stampAt + 10_000).armed(stampAt + 15_000).gate())
        assertEquals(Motion.MOVED, restoredMotion(stamp, -1, stampAt + 10_000).armed(stampAt + 15_000).gate())
        assertEquals(Motion.MOVED, restoredMotion(stamp, boot, stampAt - 1).armed(stampAt).gate())
        // Read in time (a fence or the teach alarm loaded the gate), but the trigger armed only after the bound.
        val late = restoredMotion(stamp, boot, stampAt + 10_000).armed(stampAt + bound + 1)
        assertEquals(Motion.MOVED, late.gate())
        assertFalse(late.restored)
    }

    @Test
    fun `a fire before the load or after the restart is a move, and a fresh fix ends the restored mark`() {
        val markedFirst = MotionFlags(movedAtElapsedMs = stampAt).moved(stampAt + 1_000)
        assertEquals("the fires guard: a mark before the load stands", markedFirst, loadedMotion(markedFirst, stamp, boot, stampAt + 2_000))
        assertTrue(loadedMotion(MotionFlags(movedAtElapsedMs = stampAt), stamp, boot, stampAt + 2_000).restored)
        val armed = restoredMotion(stamp, boot, stampAt + 10_000).armed(stampAt + 15_000)
        val fired = armed.moved(stampAt + 60_000)
        assertEquals(Motion.MOVED, fired.gate())
        assertFalse(fired.restored)
        val fixed = armed.afterTry(0, still + 13 * 60 * minute, heartbeat = true, nowMs = still + 13 * 60 * minute)
        assertEquals(Motion.STILL, fixed.gate())
        assertFalse(fixed.restored)
    }

    @Test
    fun `the stamp round trips, on the move stays moved, and the restored gap is no D7 evidence or fence echo`() {
        assertEquals(stamp, ServerJson.decodeFromString(KeptMotion.serializer(), ServerJson.encodeToString(KeptMotion.serializer(), stamp)))
        val moving = MotionFlags().afterTry(0, still, heartbeat = true, nowMs = still, moving = true).kept(boot, stampAt)
        assertEquals(Motion.MOVED, restoredMotion(moving, boot, stampAt + 10_000).armed(stampAt + 15_000).gate())
        assertTrue(d7Applies(Motion.STILL, mismatchSinceFresh = false))
        assertFalse(d7Applies(Motion.STILL, mismatchSinceFresh = false, restored = true))
        assertTrue(stillSinceRegistration(Motion.STILL, 6_000_100, 6_000_000, 6_000_200, fires = 0, movedAtElapsedMs = 6_000_000))
        assertFalse(stillSinceRegistration(Motion.STILL, 6_000_100, 6_000_000, 6_000_200, fires = 0, movedAtElapsedMs = 6_000_000, restored = true))
    }

    @Test
    fun `source - stamped only before our own commit, on disk at once, dropped by a change, a failed commit or the read`() {
        fun source(path: String) = File("src/main/java/com/kidslauncher/mdm/$path").readText()
        val sync = source("server/MdmSyncWorker.kt")
        assertTrue(Regex("""UpdateFence\.fenceBeforeCommit\(context, sessionId, pending\.releaseTag\)\s+//[^\n]*\n\s+MotionGate\.beforeSelfUpdate\(context\)\s+true""").containsMatchIn(sync))
        assertTrue(Regex("""commitFailed = \{\s+UpdateFence\.commitFailed\(context\)\s+MotionGate\.selfUpdateFailed\(context\)""").containsMatchIn(sync))
        assertEquals("one stamp site", 1, Regex("""MotionGate\.beforeSelfUpdate\(""").findAll(sync).count())
        val watch = source("zones/ZoneWatch.kt")
        assertTrue(watch.contains("putString(KEY_MOTION_FLAGS, ServerJson.encodeToString(KeptMotion.serializer(), kept)).commit()"))
        assertTrue(watch.contains("p.edit().remove(KEY_MOTION_FLAGS).commit()"))
        val gate = source("zones/ZoneSensors.kt")
        assertTrue(Regex("""flags = loadedMotion\(flags, ZoneWatch\.keptMotion\(app\), BootClock\.bootCount\(\), SystemClock\.elapsedRealtime\(\)\)\s+ZoneWatch\.clearKeptMotion\(app\)""").containsMatchIn(gate))
        assertEquals("the stamp's only writer", 1, Regex("""ZoneWatch\.saveKeptMotion\(""").findAll(gate).count())
        // Both arm paths check the bound; every move after the stamp drops it.
        assertEquals(2, Regex("""flags = flags\.armed\(SystemClock\.elapsedRealtime\(\)\)""").findAll(gate).count())
        assertTrue(Regex("""moveOrigin\(a\) \{ it\.fired\(TrustedClock\.nowMs\(\)\) \}\s+unstamp\(a\)""").containsMatchIn(gate))
        assertTrue(Regex("""moveOrigin\(a\) \{ it\.crossed\(now, stillFence\) \}\s+unstamp\(a\)""").containsMatchIn(gate))
        assertTrue(Regex("""moveOrigin\(context\.applicationContext\) \{ it\.unwatched\(\) \}\s+unstamp\(context\)\s+if \(fakeArmed\)""").containsMatchIn(gate))
    }
}
