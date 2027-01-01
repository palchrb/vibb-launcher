package com.kidslauncher.mdm.follow

import com.kidslauncher.mdm.server.dto.LocationFollow
import com.kidslauncher.mdm.server.dto.LocationPolicy
import com.kidslauncher.mdm.server.locationStaysOn
import com.kidslauncher.mdm.zones.QueuedFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Design 167: Følg's pure rules - the service against the policy (the ended ids, the time left, the 61-min cap), the
 * batches (moving, still, searching), the queue's cap, order and back-to-back drain, the leftovers, and Location after
 * a session (H1). */
class FollowPlanTest {
    private val follow = LocationFollow(41, 1_800_000_000_000)

    private fun fix(t: Long, lat: Double = 0.001, acc: Float? = 10f) = QueuedFix(lat, 0.002, acc, t)

    @Test
    fun `the service follows the policy, never an ended id, and ends with no time left`() {
        assertEquals(FollowStep.Start(41, 60_000), followPlan(follow, 60_000, running = null, ended = emptyList()))
        assertEquals(FollowStep.Keep, followPlan(follow, 60_000, running = 41, ended = emptyList()))
        assertEquals("another session replaces the running one", FollowStep.Start(41, 60_000), followPlan(follow, 60_000, running = 40, ended = emptyList()))
        assertEquals(FollowStep.Stop(null), followPlan(null, 0, running = 41, ended = emptyList()))
        assertEquals(FollowStep.None, followPlan(null, 0, running = null, ended = emptyList()))
        // M5: a stale cached policy still naming an ended session never starts it again.
        assertEquals(FollowStep.None, followPlan(follow, 60_000, running = null, ended = listOf(41)))
        assertEquals(FollowStep.Stop(null), followPlan(follow, 60_000, running = 41, ended = listOf(41)))
        // No time left: stopped and ended; nothing running, still marked ended.
        assertEquals(FollowStep.Stop(41), followPlan(follow, 0, running = 41, ended = emptyList()))
        assertEquals(FollowStep.None, followPlan(follow, -5, running = null, ended = emptyList()))
        assertEquals(41L, followEndedBy(follow, -5))
        assertNull(followEndedBy(follow, 5))
    }

    @Test
    fun `the end is the time left, never past 61 min from the start here`() {
        assertEquals(1_000 + 30 * 60_000L, followEndElapsed(1_000, 1_000, 30 * 60_000L))
        // A clock that says 3 h left can't stretch it.
        assertEquals(1_000 + FOLLOW_CAP_MS, followEndElapsed(1_000, 1_000, 3 * 3_600_000L))
        assertEquals(1_000 + FOLLOW_CAP_MS, followEndElapsed(1_000, 50 * 60_000L, 30 * 60_000L))
        assertEquals(5_000L, followEndElapsed(1_000, 5_000, -1))
    }

    @Test
    fun `the ended ids keep the last eight`() {
        var ended = emptyList<Long>()
        for (id in 1L..10L) ended = followEndedWith(ended, id)
        assertEquals((3L..10L).toList(), ended)
        assertEquals(listOf(3L, 4L, 5L, 6L, 7L, 8L, 10L, 9L), followEndedWith(ended, 9))
    }

    @Test
    fun `moving sends every fix, still only the newest`() {
        val sent = fix(0)
        assertTrue("nothing sent yet", followMoving(fix(1), null))
        assertFalse("10 m away", followMoving(fix(1, lat = 0.001 + 0.00009), sent))
        assertTrue("about 56 m away", followMoving(fix(1, lat = 0.0015), sent))
        assertFalse("inside a 100 m accuracy", followMoving(fix(1, lat = 0.0015, acc = 100f), sent))
        var still = FollowQueue(lastSent = sent)
        for (t in 1L..3L) still = followQueued(still, 41, fix(t))
        assertEquals(listOf(FollowFix(41, fix(3))), followBatch(still, live = true))
        val after = followSent(still, followBatch(still, live = true))
        assertEquals("the older still fixes go with the newest", emptyList<FollowFix>(), after.fixes)
        assertEquals(fix(3), after.lastSent)
        var moving = FollowQueue(lastSent = sent)
        for (t in 1L..3L) moving = followQueued(moving, 41, fix(t, lat = 0.001 + t * 0.001))
        assertEquals((1L..3L).map { FollowFix(41, fix(it, lat = 0.001 + it * 0.001)) }, followBatch(moving, live = true))
    }

    @Test
    fun `the queue caps at an hour, drains oldest first and back to back, and after the end every fix goes`() {
        var queue = FollowQueue()
        // Code QA L3: the hour at a fix every 15 s.
        assertEquals(240, FOLLOW_QUEUE_MAX)
        for (t in 1L..250L) queue = followQueued(queue, 41, fix(t, lat = t * 0.001))
        assertEquals(FOLLOW_QUEUE_MAX, queue.fixes.size)
        assertEquals("the newest kept", 11L, queue.fixes.first().fix.timeMs)
        var batches = 0
        while (true) {
            val batch = followBatch(queue, live = true)
            if (batch.isEmpty()) break
            assertEquals("oldest first", batch.map { it.fix.timeMs }.sorted(), batch.map { it.fix.timeMs })
            assertTrue(batch.size <= 20)
            queue = followSent(queue, batch)
            batches++
            if (!followDrainMore(batch, queue)) break
        }
        assertEquals("twelve full batches back to back", 12, batches)
        assertTrue(queue.fixes.isEmpty())
        // Leftovers of an ended session with a still phone: every fix goes after the end.
        var left = FollowQueue(lastSent = fix(0))
        for (t in 1L..3L) left = followQueued(left, 41, fix(t))
        assertEquals(3, followBatch(left, live = false).size)
        // An older session's leftovers go first, whole, before the new one's.
        left = followQueued(left, 42, fix(4))
        assertEquals(listOf(41L, 41L, 41L), followBatch(left, live = true).map { it.session })
        assertEquals(listOf(42L), followDropSession(left, 41).fixes.map { it.session })
    }

    @Test
    fun `leftovers older than a day go, searching after 45 s without a fix, a batch every 30 s`() {
        val now = 100L * 3_600_000L
        var queue = followQueued(FollowQueue(), 41, fix(now - 25 * 3_600_000L))
        queue = followQueued(queue, 41, fix(now - 3_600_000L))
        assertEquals(listOf(now - 3_600_000L), followFresh(queue, now).fixes.map { it.fix.timeMs })
        assertFalse(followSearching(44_999, null, 0))
        assertTrue(followSearching(45_000, null, 0))
        assertFalse(followSearching(100_000, 60_000, 0))
        assertTrue(followBatchDue(10, null))
        assertFalse(followBatchDue(29_999, 0))
        assertTrue(followBatchDue(30_000, 0))
    }

    /** H1: no live session and the session's own marker set - Location goes off (unless the policy needs it on) and
     * the marker goes; a live session or no marker changes nothing. */
    @Test
    fun `Location after a session that died`() {
        assertEquals(FollowLocationStep(switchOff = true, clearMarker = true), followLocationAfter(live = false, markerSet = true, staysOn = false))
        assertEquals(FollowLocationStep(switchOff = false, clearMarker = true), followLocationAfter(live = false, markerSet = true, staysOn = true))
        assertEquals(FollowLocationStep(switchOff = false, clearMarker = false), followLocationAfter(live = true, markerSet = true, staysOn = false))
        assertEquals(FollowLocationStep(switchOff = false, clearMarker = false), followLocationAfter(live = false, markerSet = false, staysOn = false))
        // D9: a live session keeps Location on; without one, On request doesn't.
        assertTrue(locationStaysOn(LocationPolicy("on_request"), hardeningForcesOn = false, zonesOn = false, followLive = true))
        assertFalse(locationStaysOn(LocationPolicy("on_request"), hardeningForcesOn = false, zonesOn = false, followLive = false))
    }

    /** D10's order in the sync: the Følg step right after the zone watch, before the location step; Off drops the
     * queue beside the cached fix. */
    @Test
    fun `the sync runs the step in its place`() {
        val path = "java/com/kidslauncher/mdm/server/MdmSyncWorker.kt"
        val sync = listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.exists() }.readText()
        val zones = sync.indexOf("ZoneWatch.apply(context, decision.policy)")
        val step = sync.indexOf("FollowSessions.apply(")
        val location = sync.indexOf("val locationPolicy = enforcedLocationPolicy(decision.policy)")
        assertTrue(zones in 0 until step && step < location)
        assertTrue(sync.contains("LocateCommands.clearCachedFix(context)\n        com.kidslauncher.mdm.follow.FollowSessions.dropQueue(context)"))
    }

    /** Code QA H1: an `over` for an earlier session's leftovers never ends the running one - those fixes go and the
     * drain goes on; only an `over` for the running session ends it. */
    @Test
    fun `the drain's step after each answer`() {
        val batch = listOf(FollowFix(40, fix(1)))
        var left = FollowQueue()
        for (t in 2L..4L) left = followQueued(left, 41, fix(t))
        val full = (1L..20L).map { FollowFix(41, fix(it, lat = it * 0.001)) }
        assertEquals(FollowDrainStep.NEXT, followDrainStep(FollowPost.OVER, 40, running = 41, live = true, sent = batch, left = left))
        assertEquals(FollowDrainStep.DONE, followDrainStep(FollowPost.OVER, 40, running = 41, live = true, sent = batch, left = FollowQueue()))
        assertEquals(FollowDrainStep.END_RUNNING, followDrainStep(FollowPost.OVER, 41, running = 41, live = true, sent = full, left = left))
        assertEquals(FollowDrainStep.DONE, followDrainStep(FollowPost.FAILED, 41, running = 41, live = true, sent = full, left = left))
        // While a session runs the next batch goes at once only after a full one; after the end always while fixes wait.
        assertEquals(FollowDrainStep.NEXT, followDrainStep(FollowPost.ON, 41, running = 41, live = true, sent = full, left = left))
        assertEquals(FollowDrainStep.DONE, followDrainStep(FollowPost.ON, 41, running = 41, live = true, sent = batch, left = left))
        assertEquals(FollowDrainStep.NEXT, followDrainStep(FollowPost.ON, 40, running = null, live = false, sent = batch, left = left))
        assertEquals(FollowDrainStep.NEXT, followDrainStep(FollowPost.REFUSED, 40, running = null, live = false, sent = batch, left = left))
        assertEquals(FollowDrainStep.DONE, followDrainStep(FollowPost.ON, 41, running = null, live = false, sent = batch, left = FollowQueue()))
        // After the end no session runs: an `over` is never END_RUNNING.
        assertEquals(FollowDrainStep.NEXT, followDrainStep(FollowPost.OVER, 41, running = null, live = false, sent = batch, left = left))
    }

    /** Code QA M1: no stop while a foreground start awaits its onStartCommand; that start decides from what is wanted
     * now. */
    @Test
    fun `a stop waits for a pending start, which decides from the current state`() {
        assertTrue(followStopsNow(0))
        assertFalse(followStopsNow(1))
        assertTrue(followStartRuns(41, 60_000, emptyList()))
        assertFalse("stopped meanwhile", followStartRuns(null, 60_000, emptyList()))
        assertFalse("ended meanwhile", followStartRuns(41, 60_000, listOf(41)))
        assertFalse("no time left", followStartRuns(41, 0, emptyList()))
    }

    /** Code QA M2: Location already on at the start with nothing else needing it (the Wi-Fi page switched it on and
     * leaves it to the session) - the session takes it over, so it goes back off after; never when the policy needs it
     * on or the marker is already set. */
    @Test
    fun `the session takes over Location another owner left on`() {
        assertTrue(followAdoptsLocation(locationOn = true, staysOnWithout = false, markerSet = false))
        assertFalse(followAdoptsLocation(locationOn = true, staysOnWithout = true, markerSet = false))
        assertFalse(followAdoptsLocation(locationOn = false, staysOnWithout = false, markerSet = false))
        assertFalse(followAdoptsLocation(locationOn = true, staysOnWithout = false, markerSet = true))
        // Taken over, the session's end switches it off (H1's step).
        assertEquals(FollowLocationStep(switchOff = true, clearMarker = true), followLocationAfter(live = false, markerSet = true, staysOn = false))
    }

    /** Code QA L2, M1, M3: the service's source keeps the guards (no unit can start a foreground service). */
    @Test
    fun `the service's guards`() {
        fun src(name: String): String {
            val path = "java/com/kidslauncher/mdm/follow/$name"
            return listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.exists() }.readText()
        }
        val service = src("FollowService.kt")
        val stop = service.substringAfter("fun stop(context: Context) {").substringBefore("\n        }\n")
        assertTrue("stopService only with no start pending", stop.indexOf("followStopsNow(startsPending.get())") in 0 until stop.indexOf("stopService"))
        assertTrue("the teardown on the handler", service.substringAfter("override fun onDestroy()").substringBefore("super.onDestroy()").contains("handler.post {"))
        assertTrue("execute after shutdown caught", service.contains("catch (e: RejectedExecutionException)"))
        assertTrue("H1 in the service", service.contains("FollowSessions.drain(app, live = true, running = id) == id"))
        val sessions = src("FollowSessions.kt")
        assertTrue("L2", sessions.contains("if (step !is FollowStep.Start && step != FollowStep.Keep) restoreLocation(context, staysOn)"))
        // Gate H1: every request goes in through the provider gate; gate L2: the start's empty batch.
        assertEquals(2, Regex("""startListening\(lm, """).findAll(service).count())
        assertTrue(service.substringAfter("private fun begin(").substringBefore("internal fun newEnd(").contains("send(searching = false, hello = true)"))
    }

    /** The emulator gate's H1 (Android 16): the request goes in only once a provider reports enabled - `fused` when
     * present and on, else `gps`; waiting at most 10 s after the switch, then the best there is. */
    @Test
    fun `the request waits for a provider that is on`() {
        assertEquals(FollowListen.FUSED, followListen(locationOn = true, fusedPresent = true, fusedOn = true, gpsOn = true, waitedMs = 0))
        // The switch went on, its providers not yet: wait - not a `gps` request that stays inactive.
        assertEquals(FollowListen.WAIT, followListen(locationOn = false, fusedPresent = true, fusedOn = false, gpsOn = false, waitedMs = 0))
        assertEquals(FollowListen.WAIT, followListen(locationOn = true, fusedPresent = true, fusedOn = false, gpsOn = false, waitedMs = 500))
        assertEquals(FollowListen.WAIT, followListen(locationOn = true, fusedPresent = true, fusedOn = false, gpsOn = true, waitedMs = 500))
        // No fused provider at all: gps once it is on.
        assertEquals(FollowListen.GPS, followListen(locationOn = true, fusedPresent = false, fusedOn = false, gpsOn = true, waitedMs = 0))
        assertEquals(FollowListen.WAIT, followListen(locationOn = true, fusedPresent = false, fusedOn = false, gpsOn = false, waitedMs = 0))
        // Past the wait: the best there is; the re-register is the net.
        assertEquals(FollowListen.GPS, followListen(locationOn = false, fusedPresent = true, fusedOn = false, gpsOn = false, waitedMs = FOLLOW_PROVIDER_WAIT_MS))
        assertEquals(FollowListen.GPS, followListen(locationOn = true, fusedPresent = true, fusedOn = false, gpsOn = true, waitedMs = FOLLOW_PROVIDER_WAIT_MS))
        // The safety net: no fix 45 s after the request goes in again; a fix since, or too soon, not.
        assertTrue(followRelisten(listening = true, registeredElapsedMs = 1_000, lastFixElapsedMs = null, nowElapsedMs = 46_000))
        assertFalse(followRelisten(listening = true, registeredElapsedMs = 1_000, lastFixElapsedMs = null, nowElapsedMs = 45_999))
        assertFalse(followRelisten(listening = true, registeredElapsedMs = 1_000, lastFixElapsedMs = 20_000, nowElapsedMs = 90_000))
        assertTrue("a fix from before the request", followRelisten(listening = true, registeredElapsedMs = 30_000, lastFixElapsedMs = 20_000, nowElapsedMs = 80_000))
        assertFalse("still waiting for a provider", followRelisten(listening = false, registeredElapsedMs = 1_000, lastFixElapsedMs = null, nowElapsedMs = 90_000))
    }

    /** The gate's L3: the notice's minute is never before the server's end. */
    @Test
    fun `the notice's end is never a minute early`() {
        val whole = 1_800_000_000_000L - Math.floorMod(1_800_000_000_000L, 60_000L)
        assertEquals(whole + 60_000, followNoticeEndMs(whole + 40_000))
        assertEquals(whole + 60_000, followNoticeEndMs(whole + 59_999))
        assertEquals("on the minute", whole, followNoticeEndMs(whole))
        assertEquals("a clock's jitter past it", whole, followNoticeEndMs(whole + 800))
        assertTrue(followNoticeEndMs(whole + 1_500) >= whole + 1_500)
    }
}
