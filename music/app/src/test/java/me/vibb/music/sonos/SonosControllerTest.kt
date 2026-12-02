package me.vibb.music.sonos

import me.vibb.music.logic.Repeat
import me.vibb.music.model.Source
import me.vibb.music.playback.RendererState
import me.vibb.music.storytel.Mint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The controller (design 26a §3.2, §4.2-§4.6, §4.8, §5.2) against a recording speaker: ports of
 * palchrb/vibb `tests/sonos_renderer.py` 2-4, `sonos_same_tile.py` 1-7, `sonos_grouped.py` 2-3,
 * `sonos_migrate.py` 1-4 and the non-Storytel checks of `storytel_sonos.py` (the bookmark hold, the
 * regression guard, the duration carry, the seek hold, playpause from STOPPED; MIT, Copyright (c) 2026
 * palchrb), plus the phone's own rules: the §3.2 state table, the hand-off, the step coalescer, the
 * natural advance and the sleep ramp; and Storytel on a room (design 26b §5.1-§5.4, step 4b): vibb
 * `tests/storytel_sonos.py` 3, 4, 5, 10, 13 and 14 with a fake minter, and the job's token (QA M6).
 */
class SonosControllerTest {
    private val r = ControllerRig()

    /** Playing ep1 at [rel], measured just now. */
    private fun playing(rel: String = "0:07:11", transport: String = "PLAYING") {
        r.start()
        r.speaker(rel, transport)
        r.poll()
    }

    // -- start (sonos_renderer.py 2) --

    @Test
    fun `a start posts one body to our uid and seeds the snapshot - shown, never bookmarked`() {
        r.start()
        assertEquals(listOf("seturi", "play"), r.spk.commands)
        assertEquals(r.url(0), r.spk.lastUri)
        assertEquals(listOf("ep1" to r.url(0)), r.host.played)
        val spec = r.c.spec(r.now)
        assertEquals("a play in flight reads BUFFERING, playing", PlayPhase.BUFFERING, spec.phase)
        assertTrue(spec.playWhenReady)
        assertTrue("the seed shows playing at once", r.c.showsPlaying(r.now))
        r.c.bookmarkNow(force = true)
        assertTrue("the seed is not a measurement", r.store.writes.isEmpty())
    }

    @Test
    fun `fresh PLAYING - playing, position is rel plus one age term, the speaker's duration`() {
        playing("0:07:11")
        val spec = r.c.spec(r.now)
        assertEquals(PlayPhase.READY, spec.phase)
        assertTrue(spec.playWhenReady)
        assertTrue(r.c.showsPlaying(r.now))
        r.advance(2_000)
        assertEquals("RelTime + 0.5 s (it truncates; design 53 §2.4) + the age", 433_500L, r.c.spec(r.now).positionAt(r.now))
        assertEquals(1_453_000L, spec.durationMs)
        assertNull(r.c.rendererState(r.now))
        val w = r.store.writes.single()
        assertEquals("ep1", w.itemKey)
        assertEquals(431_000L, w.posMs)
        assertEquals("the speaker measured it", 1_453_000L, w.durationMs)
    }

    @Test
    fun `stale - not playing, the position kept (never zeroed), UNREACHABLE`() {
        playing("0:07:11")
        r.advance(60_000)
        assertFalse(r.c.showsPlaying(r.now))
        assertEquals(RendererState.UNREACHABLE, r.c.rendererState(r.now))
        val spec = r.c.spec(r.now)
        assertEquals(PlayPhase.READY, spec.phase)
        assertFalse(spec.playWhenReady)
        assertEquals("the display anchor (RelTime + 0.5 s)", 431_500L, spec.positionAt(r.now))
    }

    // -- the state table (§3.2, QA H2) --

    @Test
    fun `failed polls - the first three read BUFFERING holding playWhenReady, never IDLE, then READY paused`() {
        playing()
        r.c.shown(r.c.spec(r.now))
        r.spk.failOn = mapOf("getposition" to { SpeakerUnreachable("gone") })
        for (n in 1..3) {
            r.advance(5_000)
            r.poll()
            val spec = r.c.spec(r.now)
            assertEquals("failure $n", PlayPhase.BUFFERING, spec.phase)
            assertTrue("failure $n holds playWhenReady", spec.playWhenReady)
            r.c.shown(spec)
        }
        r.advance(5_000)
        r.poll()
        val spec = r.c.spec(r.now)
        assertEquals(PlayPhase.READY, spec.phase)
        assertFalse(spec.playWhenReady)
        assertEquals("the last position held", 431_500L, spec.positionAt(r.now))
    }

    @Test
    fun `before a start IDLE at the planned place, the queue's end ENDED`() {
        r.c.load(r.entry, r.items, 1, 42_000)
        val spec = r.c.spec(r.now)
        assertEquals(PlayPhase.IDLE, spec.phase)
        assertEquals(1, spec.index)
        assertEquals(42_000L, spec.positionAt(r.now))
        assertTrue("nothing went to the speaker", r.spk.log.isEmpty())
    }

    // -- not ours (sonos_renderer.py 3b, sonos_grouped.py 2-3) --

    @Test
    fun `a foreign uri is TAKEN_OVER - not playing, its position never shown, no bookmark, no verbs`() {
        playing("0:07:11")
        val before = r.store.writes.size
        r.advance(5_000)
        r.speaker("0:31:00", uri = "x-sonos-spotify:guest")
        r.poll()
        assertEquals(RendererState.TAKEN_OVER, r.c.rendererState(r.now))
        assertFalse(r.c.showsPlaying(r.now))
        assertEquals("someone else's position is never shown", 0L, r.c.spec(r.now).positionAt(r.now))
        assertNull("nor its duration", r.c.spec(r.now).durationMs)
        assertEquals(before, r.store.writes.size)
        val commands = r.spk.commands.size
        r.c.pause()
        r.work.drain()
        assertEquals("pause is ours-gated", commands, r.spk.commands.size)
    }

    @Test
    fun `grouped 2 - grouped away is not shadowed by taken over, and the parent's position is never painted`() {
        playing()
        r.advance(5_000)
        r.speaker("0:20:34", uri = "x-rincon:RINCON_PARENT01400", dur = "1:06:40")
        r.poll()
        assertEquals(RendererState.GROUPED_AWAY, r.c.rendererState(r.now))
        assertFalse(r.c.showsPlaying(r.now))
        val spec = r.c.spec(r.now)
        assertEquals("the member's RelTime is the PARENT's (vibb: position None)", 0L, spec.positionAt(r.now))
        assertFalse(spec.moving)
        assertNull("nor the parent's duration", spec.durationMs)
        assertEquals(PlayPhase.READY, spec.phase)
        assertFalse(spec.playWhenReady)
        r.advance(60_000) // no poll since: stale - the last ours values, never zeroed (§3.3)
        assertEquals(RendererState.UNREACHABLE, r.c.rendererState(r.now))
        assertEquals(431_500L, r.c.spec(r.now).positionAt(r.now))
        assertEquals(1_453_000L, r.c.spec(r.now).durationMs)
        r.speaker("0:07:30") // ours again (the household ungrouped it)
        r.poll()
        assertEquals(450_500L, r.c.spec(r.now).positionAt(r.now))
    }

    @Test
    fun `lost session - STOPPED with an empty uri`() {
        playing()
        r.advance(5_000)
        r.speaker("0:00:00", transport = "STOPPED", uri = "")
        r.poll()
        assertEquals(RendererState.LOST_SESSION, r.c.rendererState(r.now))
    }

    // -- the hand-off (sonos_renderer.py 4, §4.6) --

    @Test
    fun `switching away bookmarks the live position before exactly one stop, and says it was playing`() {
        playing("0:07:11")
        r.advance(4_000)
        r.speaker("0:11:52")
        var wasPlaying: Boolean? = null
        r.c.handOff { wasPlaying = it }
        r.work.drain()
        assertEquals(true, wasPlaying)
        val w = r.store.writes.last()
        assertEquals("the live classify's second", 712_000L, w.posMs)
        assertTrue(w.force)
        assertEquals("written before the stop", r.spk.commands.indexOf("stop"), w.commandsBefore)
        assertEquals(1, r.spk.commands.count { it == "stop" })
        assertTrue(r.c.closed)
        r.c.bookmarkNow(force = true)
        r.c.pause()
        r.work.drain()
        assertEquals("nothing after the hand-off", 1, r.spk.commands.count { it == "stop" })
    }

    @Test
    fun `a paused speaker comes home paused`() {
        playing("0:07:11", transport = "PAUSED_PLAYBACK")
        r.advance(9_000) // past our own play's 8 s hold
        r.poll()
        var wasPlaying: Boolean? = null
        r.c.handOff { wasPlaying = it }
        r.work.drain()
        assertEquals(false, wasPlaying)
    }

    @Test
    fun `a grouped-away speaker is never stopped by the hand-off`() {
        playing()
        r.speaker("0:20:34", uri = "x-rincon:RINCON_PARENT01400")
        r.c.handOff { }
        r.work.drain()
        assertFalse(r.spk.commands.contains("stop"))
    }

    // -- same tile (sonos_same_tile.py) --

    @Test
    fun `same tile - PLAYING sends nothing, PAUSED one resume`() {
        playing()
        r.advance(9_000)
        r.speaker("0:07:20")
        r.poll()
        val before = r.spk.commands.size
        r.c.playTile()
        r.work.drain()
        assertEquals("a press on the playing tile commands nothing", before, r.spk.commands.size)
        r.advance(5_000)
        r.speaker("0:07:25", transport = "PAUSED_PLAYBACK")
        r.poll()
        r.c.playTile()
        r.work.drain()
        assertEquals(listOf("play"), r.spk.commands.drop(before))
        assertTrue("the flip is held", r.c.showsPlaying(r.now))
    }

    /**
     * vibb's `steady()`: our stream measured just now, nothing settling, the press would be trusted -
     * then each check below breaks exactly one thing, so its guard is the only reason for the full start.
     */
    private fun steady(transport: String = "PLAYING") {
        r.start()
        r.advance(9_000) // past our own play's 8 s hold
        r.speaker("0:07:20", transport)
        r.poll()
        assertEquals(listOf("seturi", "play"), r.spk.commands)
        assertTrue("steady: fresh and ours", r.c.snap!!.fresh(r.now) && r.c.snap!!.ours)
    }

    private fun seturis() = r.spk.commands.count { it == "seturi" }

    @Test
    fun `same tile 3b - the shown item isn't the speaker's (a skip while paused) - the full start is the heal`() {
        steady("PAUSED_PLAYBACK")
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals("the skip only moved where the next play starts", 1, seturis())
        r.c.playTile()
        r.work.drain()
        assertEquals("a full start of the shown item, not a resume of the old one", 2, seturis())
        assertEquals(r.url(1), r.spk.lastUri)
    }

    @Test
    fun `same tile 4 - a press while our own play or verb settles falls through to the full start`() {
        steady("PAUSED_PLAYBACK")
        r.c.playPause() // our resume: optTr PLAYING, held against the next polls
        r.work.drain()
        r.advance(2_000)
        r.poll() // the speaker still says PAUSED: our own guess, not its truth
        r.c.playTile()
        r.work.drain()
        assertEquals("the optimistic hold is no steady state", 2, seturis())
        val q = ControllerRig()
        q.start()
        q.advance(9_000)
        q.speaker("0:07:20")
        q.poll()
        q.c.stepTo(1, 0) // a step's play in flight (pending)
        q.c.playTile()
        q.work.drain()
        assertEquals("mid-jump the snapshot may describe the OLD track", 3, q.spk.commands.count { it == "seturi" })
    }

    @Test
    fun `same tile 5 - a stale snapshot falls through to the full start`() {
        steady()
        r.c.playTile()
        r.work.drain()
        assertEquals("steady PLAYING: nothing", 1, seturis())
        r.advance(60_000) // no poll since: stale
        r.c.playTile()
        r.work.drain()
        assertEquals("stale 'playing' may be long over", 2, seturis())
    }

    @Test
    fun `same tile 6 - an explicit pick or a start from the top always starts`() {
        steady()
        r.c.load(r.entry, r.items, 2, 0) // a tap on an episode in the list
        r.c.playTile()
        r.work.drain()
        assertEquals(2, seturis())
        assertEquals(r.url(2), r.spk.lastUri)
        r.advance(9_000)
        r.speaker("0:03:00", uri = r.url(2))
        r.poll()
        r.c.load(r.entry, r.items, 2, 0) // "from the start" on the episode that plays
        r.c.playTile()
        r.work.drain()
        assertEquals(3, seturis())
    }

    @Test
    fun `same tile 7 - grouped away, the press reclaims OUR uid, never the coordinator`() {
        steady()
        r.advance(5_000)
        r.speaker("0:20:34", uri = "x-rincon:RINCON_PARENT01400")
        r.poll()
        r.resolvedUids.clear()
        r.c.playTile()
        r.work.drain()
        assertEquals("the reclaim", 2, seturis())
        assertEquals(r.uid, r.resolvedUids.first())
        assertTrue(r.resolvedUids.none { it == "RINCON_PARENT01400" })
    }

    // -- playpause (§4.5) --

    @Test
    fun `playpause - STOPPED starts from the bookmark, PAUSED resumes, PLAYING does nothing`() {
        playing("0:07:11")
        r.advance(9_000)
        r.speaker("0:07:20", transport = "STOPPED")
        r.poll()
        r.c.playPause()
        r.work.drain()
        assertEquals("a STOPPED speaker is started, never blindly resumed", 2, r.spk.commands.count { it == "seturi" })
        assertTrue("from the bookmark", "seek 0:07:11" in r.spk.commands)
        r.advance(9_000)
        r.speaker("0:07:30", transport = "PAUSED_PLAYBACK")
        r.poll()
        val before = r.spk.commands.size
        r.c.playPause()
        r.work.drain()
        assertEquals(listOf("play"), r.spk.commands.drop(before))
        r.advance(9_000)
        r.speaker("0:07:40")
        r.poll()
        val after = r.spk.commands.size
        r.c.playPause()
        r.work.drain()
        assertEquals(after, r.spk.commands.size)
    }

    @Test
    fun `pause - bookmark first, then the verb, the extrapolated position frozen for the screen only`() {
        playing("0:01:40")
        r.advance(4_000)
        r.c.pause()
        assertEquals("bookmarked before the pause", 104_000L, r.store.writes.last().posMs)
        r.work.drain()
        assertEquals("pause", r.spk.commands.last())
        r.advance(3_000)
        val spec = r.c.spec(r.now)
        assertFalse(spec.playWhenReady)
        assertEquals("frozen, not snapped back to the 100 s measurement", 104_500L, spec.positionAt(r.now))
        assertEquals("the snapshot stays measured", 100.0, r.c.snap!!.relS!!, 0.0)
    }

    @Test
    fun `a pause pressed while the play is in flight is kept`() {
        r.start(drain = false)
        r.c.pause()
        r.work.drain()
        assertEquals(listOf("seturi", "play", "pause"), r.spk.commands)
        assertFalse(r.c.spec(r.now).playWhenReady)
    }

    // -- the bookmark (storytel_sonos.py's hold and guard, §4.4) --

    @Test
    fun `the refused-seek hold keeps 3120 over 39 and releases after 120 s of listening`() {
        r.store.saved["ep1"] = 3_120_000
        repeat(3) { r.spk.seekFaults.addLast(UpnpFault(701, null)) }
        r.c.load(r.entry, r.items, 0, 3_120_000)
        r.c.playTile()
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:00:39")
        r.poll()
        assertTrue("held", r.store.writes.isEmpty())
        assertEquals(3_120_000L, r.store.saved["ep1"])
        r.advance(121_000)
        r.speaker("0:02:40")
        r.poll()
        assertEquals("real listening now", 160_000L, r.store.writes.single().posMs)
    }

    @Test
    fun `the regression guard keeps a long place against a restart nobody asked for`() {
        r.store.saved["ep1"] = 3_120_000
        r.c.load(r.entry, r.items, 0, 3_120_000)
        r.c.playTile()
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:00:05")
        r.poll()
        assertTrue(r.store.writes.isEmpty())
        r.c.seek(5_000)
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:00:05")
        r.poll()
        assertEquals("a seek is the user's", 5_000L, r.store.writes.single().posMs)
    }

    @Test
    fun `a deliberate restart is written - next at 0 over a saved place`() {
        playing("0:07:11")
        r.store.saved["ep2"] = 2_400_000
        r.c.stepTo(1, 0)
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:00:05", uri = r.url(1))
        r.poll()
        assertEquals("ep2", r.store.writes.last().itemKey)
        assertEquals(5_000L, r.store.writes.last().posMs)
    }

    @Test
    fun `the duration - the listing's when the speaker says 0, never deciding done - carried only for the same uri`() {
        playing("0:07:11")
        r.advance(5_000)
        r.speaker("0:07:16", dur = "0:00:00")
        r.poll()
        assertEquals(1_453_000L, r.c.spec(r.now).durationMs)
        assertNull("a listing length never decides done", r.store.writes.last().durationMs)
    }

    @Test
    fun `duration carry - falsy never erases, a new uri never inherits`() {
        val noLength = r.items.map { it.copy(durationMs = null) }
        r.c.load(r.entry, noLength, 0, 0)
        r.c.playTile()
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:07:11", dur = "0:20:00")
        r.poll()
        r.advance(5_000)
        r.speaker("0:07:16", dur = "0:00:00")
        r.poll()
        assertEquals(1_200.0, r.c.snap!!.durS!!, 0.0)
        assertEquals("the speaker's own, carried", 1_200_000L, r.store.writes.last().durationMs)
        r.advance(5_000)
        r.speaker("0:00:16", dur = "0:00:00", uri = "x-sonos-spotify:guest")
        r.poll()
        assertEquals("not carried onto another uri", 0.0, r.c.snap!!.durS ?: 0.0, 0.0)
    }

    // -- seek (§4.5) --

    @Test
    fun `seek - clamped short of the end, held for the screen, never in the snapshot nor the store`() {
        playing("0:07:11")
        val writes = r.store.writes.size
        r.c.seek(99_999_000)
        assertEquals("1453 - 5", 1_448_000L, r.c.spec(r.now).positionAt(r.now))
        r.work.drain()
        assertEquals("seek 0:24:08", r.spk.commands.last())
        assertEquals(431.0, r.c.snap!!.relS!!, 0.0)
        assertEquals(writes, r.store.writes.size)
        r.advance(5_000) // a poll's bookmark at most every 5 s (design 53 §2.4)
        r.speaker("0:07:16")
        r.poll()
        assertEquals("still held while the speaker isn't there", 1_448_000L, r.c.spec(r.now).positionAt(r.now))
        assertEquals("the bookmark is the measurement", 436_000L, r.store.writes.last().posMs)
        r.advance(1_000)
        r.speaker("0:24:05")
        r.poll()
        assertEquals("landed within 6 s: the measurement shows (+ 0.5 s)", 1_445_500L, r.c.spec(r.now).positionAt(r.now))
    }

    @Test
    fun `seek - the hold expires after 12 s, and a mash sends the first and the latest`() {
        playing("0:07:11")
        r.c.seek(600_000)
        r.c.seek(700_000)
        r.c.seek(800_000)
        r.work.drain()
        assertEquals(listOf("seek 0:10:00", "seek 0:13:20"), r.spk.commands.filter { it.startsWith("seek") })
        r.advance(13_000)
        r.speaker("0:07:24")
        r.poll()
        assertEquals(444_500L, r.c.spec(r.now).positionAt(r.now))
    }

    @Test
    fun `seek - no duration is refused (live)`() {
        r.c.load(r.entry, r.items.map { it.copy(durationMs = null) }, 0, 0)
        r.c.playTile()
        r.work.drain()
        r.speaker("0:07:11", dur = "0:00:00")
        r.poll()
        r.c.seek(30_000)
        r.work.drain()
        assertFalse(r.spk.commands.any { it.startsWith("seek") })
    }

    // -- next / previous (§4.5) --

    @Test
    fun `a step mash flips the index at once and plays the first and the latest want only`() {
        playing()
        r.c.stepTo(1, 0)
        r.c.stepTo(2, 0)
        assertEquals("optimistic", 2, r.c.index)
        r.work.drain()
        assertEquals("ep2 went out, superseded: only what landed last is ours", listOf(r.url(0), r.url(2)), r.host.played.map { it.second })
        assertEquals(3, r.spk.commands.count { it == "seturi" })
        r.advance(me.vibb.music.logic.MASH_QUIET_MS) // design 151 §4: a new burst's first press leads again
        r.c.stepTo(0, 0)
        r.c.stepTo(1, 0)
        r.c.stepTo(2, 0)
        r.work.drain()
        assertEquals("the first want and the latest", 5, r.spk.commands.count { it == "seturi" })
        assertEquals(listOf(r.url(2)), r.host.played.drop(2).map { it.second })
        assertEquals(2, r.c.index)
        assertFalse("never a seek: steps start at 0", r.spk.commands.any { it.startsWith("seek") })
    }

    // -- design 151 §4: a mash plays twice - the leading press and the final want --

    /** The delayed blocks by when they are due (FakeWork only lists them): the clock decides. */
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()

    /** The actor's jobs, then every timer due by now - again until nothing is left to run. */
    private fun settle() {
        while (true) {
            r.work.drain(afters = false)
            r.work.afters.forEach { (d, b) -> timers += (r.now + d) to b }
            r.work.afters.clear()
            val ready = timers.filter { it.first <= r.now }
            if (ready.isEmpty()) return
            timers.removeAll(ready)
            ready.forEach { it.second() }
        }
    }

    /** [ms] pass in 10 ms ticks; each tick that sent a play notes its time since [t0] in [sentAt]. */
    private fun pass(ms: Long, t0: Long, sentAt: MutableList<Long>) {
        repeat((ms / 10).toInt()) {
            val before = sends()
            r.advance(10)
            settle()
            if (sends() > before) sentAt += r.now - t0
        }
    }

    private fun sends() = r.spk.commands.count { it == "seturi" }

    /** A press at the clock's now; its time since [t0] in [sentAt] when it sent a play at once. */
    private fun press(idx: Int, t0: Long, sentAt: MutableList<Long>) {
        val before = sends()
        r.c.stepTo(idx, 0)
        settle()
        if (sends() > before) sentAt += r.now - t0
    }

    @Test
    fun `d151 presses 100 ms apart - the leading play at once, then one of the last want 400 ms after the last press`() {
        playing()
        val t0 = r.now
        val sentAt = mutableListOf<Long>()
        press(1, t0, sentAt)
        for (i in listOf(2, 0, 1)) {
            pass(100, t0, sentAt)
            press(i, t0, sentAt)
            assertEquals("the index follows every press", i, r.c.index)
        }
        pass(1_000, t0, sentAt)
        assertEquals(listOf(0L, 700L), sentAt)
        assertEquals(r.url(1), r.spk.lastUri)
    }

    @Test
    fun `d151 three seconds of presses - a play 1,5 s after the first held one, then the last want`() {
        playing()
        val t0 = r.now
        val sentAt = mutableListOf<Long>()
        press(1, t0, sentAt)
        for (i in 1..30) {
            pass(100, t0, sentAt)
            press(i % 3, t0, sentAt)
        }
        pass(1_000, t0, sentAt)
        assertEquals(listOf(0L, 1_600L, 3_100L), sentAt)
        assertEquals("the last press's want", r.url(0), r.spk.lastUri)
        assertEquals(0, r.c.index)
    }

    @Test
    fun `d151 a held want - a pause keeps it for the next play, play sends it at once, a play not allowed sends nothing`() {
        playing()
        val t0 = r.now
        val sentAt = mutableListOf<Long>()
        press(1, t0, sentAt)
        pass(100, t0, sentAt)
        press(2, t0, sentAt)
        r.c.pause()
        settle()
        pass(2_000, t0, sentAt)
        assertEquals("the want never went", listOf(0L), sentAt)
        assertEquals("the pause went to what plays", "pause", r.spk.commands.last())
        assertEquals("the index on the want", 2, r.c.index)
        r.c.playPause()
        settle()
        assertEquals("play starts the want", r.url(2), r.spk.lastUri)

        val q = ControllerRig()
        q.start()
        q.speaker("0:07:11")
        q.poll()
        q.c.stepTo(1, 0)
        q.work.drain(afters = false)
        q.c.stepTo(2, 0)
        q.work.drain(afters = false)
        q.c.playPause()
        q.work.drain(afters = false)
        assertEquals("play sends the held want at once", q.url(2), q.spk.lastUri)

        val s = ControllerRig()
        s.start()
        s.speaker("0:07:11")
        s.poll()
        s.c.stepTo(1, 0)
        s.work.drain(afters = false)
        s.c.stepTo(2, 0)
        s.allowed = false // the time rule came on while the want was held
        val n = s.spk.commands.count { it == "seturi" }
        s.work.drain()
        assertEquals("nothing sent", n, s.spk.commands.count { it == "seturi" })
    }

    @Test
    fun `d151 qa L1 a reorder while a want is held - the kept want plays as the new first item`() {
        playing()
        r.c.stepTo(1, 0)
        r.work.drain(afters = false)
        r.c.stepTo(2, 0) // held: ep3
        r.c.reorder(2, listOf(r.items[0], r.items[1])) // shuffle on: ep3 first, as the service keeps the shown item
        r.work.drain()
        assertEquals("ep3 plays, never the old index's item of the new order", r.url(2), r.spk.lastUri)
        assertEquals(0, r.c.index)
    }

    @Test
    fun `d151 a follow while a want is held - the want goes to the room the stream moved to`() {
        playing()
        // the stream moved while it plays on: the adopt waits in the actor
        r.c.onPoll(Tick.Next(5_000), hinted().copy(transport = TransportState.PLAYING))
        r.c.stepTo(1, 0) // leading: queued behind the adopt
        r.c.stepTo(2, 0) // held
        r.work.drain(afters = false)
        assertEquals("RINCON_KITCHEN01400", r.c.uid)
        r.resolvedUids.clear()
        r.work.drain()
        assertEquals("the held want went", r.url(2), r.spk.lastUri)
        assertEquals("to the new room", "RINCON_KITCHEN01400", r.resolvedUids.last())
    }

    @Test
    fun `d39 - a flip while ep2 plays reorders the queue, sends the speaker nothing, and next goes the shown way`() {
        r.start(index = 1)
        r.speaker("0:03:00")
        r.poll()
        val sent = r.spk.commands.toList()
        // the service's flippedQueue: oldest first ep1 ep2 ep3 -> newest first from ep2: ep2 ep1 ep3
        r.c.reorder(1, listOf(r.items[0], r.items[2]))
        assertEquals(listOf("ep2", "ep1", "ep3"), r.c.items.map { it.key })
        assertEquals(0, r.c.index)
        assertEquals("the speaker plays on: nothing sent", sent, r.spk.commands)
        assertTrue(r.c.showsPlaying(r.now))
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals("next is ep1, the shown direction", r.url(0), r.host.played.last().second)
    }

    @Test
    fun `a failed step is dropped and the worker lives on`() {
        playing()
        r.work.failNext = SpeakerUnreachable("burp")
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals("back to what the speaker plays", 0, r.c.index)
        assertNull("no revert to the phone for a step", r.c.takeLost())
        r.c.stepTo(2, 0)
        r.work.drain()
        assertEquals(r.url(2), r.host.played.last().second)
    }

    @Test
    fun `a failed start is lost - the service goes back to the phone`() {
        r.spk.failOn = mapOf("seturi" to { UpnpFault(714, null) })
        r.start()
        assertNotNull(r.c.takeLost())
        assertFalse(r.c.session)
        assertEquals(PlayPhase.IDLE, r.c.spec(r.now).phase)
    }

    // -- the natural advance (§4.3) --

    @Test
    fun `an episode that runs off its end plays the next at 0, automatic - the last one stops the queue`() {
        playing("0:23:59")
        r.c.takeAuto()
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        assertEquals(1, r.c.index)
        assertTrue(r.c.takeAuto())
        assertEquals(r.url(1), r.host.played.last().second)
        assertFalse(r.spk.commands.last().startsWith("seek"))
        // ep3 runs out: the queue's end
        r.c.stepTo(2, 0)
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:24:00", uri = r.url(2))
        r.poll()
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED", uri = r.url(2))
        r.poll()
        assertEquals("stop", r.spk.commands.last())
        assertTrue(r.c.takeEnded())
        assertEquals(PlayPhase.ENDED, r.c.spec(r.now).phase)
    }

    @Test
    fun `d50 - Til slutten holds at the next item at 0 when the episode runs off its end, once`() {
        playing("0:23:59")
        var held = 0
        r.c.holdAtEnd = { held++ }
        val plays = r.host.played.size
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        r.work.drain()
        assertEquals("the speaker held at the end: nothing more played", plays, r.host.played.size)
        assertEquals("the next item waits at 0, as for a play that isn't allowed", 1, r.c.index)
        assertEquals(1, held)
        assertNull("run once, then off", r.c.holdAtEnd)
        // the next play starts that item at 0
        r.c.playTile()
        r.work.drain()
        assertEquals(r.url(1), r.spk.lastUri)
    }

    @Test
    fun `d49 - repeat all wraps to the first item at the queue's end, repeat one plays the item again - no Stop, no end`() {
        r.c.repeat = Repeat.ALL
        playing("0:23:59")
        r.c.stepTo(2, 0)
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:24:00", uri = r.url(2))
        r.poll()
        r.advance(5_000)
        r.c.takeAuto()
        r.speaker("0:24:13", transport = "STOPPED", uri = r.url(2))
        r.poll()
        r.work.drain()
        assertEquals(0, r.c.index)
        assertEquals("a new URI set + Play of the first", r.url(0), r.host.played.last().second)
        assertTrue("the wrap is the natural advance (the last one done)", r.c.takeAuto())
        assertFalse(r.c.takeEnded())
        assertFalse(r.spk.commands.contains("stop"))
        r.c.repeat = Repeat.ONE
        val plays = r.host.played.size
        r.advance(5_000)
        r.speaker("0:24:00", uri = r.url(0))
        r.poll()
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED", uri = r.url(0))
        r.poll()
        r.work.drain()
        assertEquals(0, r.c.index)
        assertEquals("the same item again", plays + 1, r.host.played.size)
        assertEquals(r.url(0), r.host.played.last().second)
        assertFalse("the same item: no item change, no done mark", r.c.takeAuto())
        assertFalse(r.c.takeEnded())
    }

    /** The speaker plays [index] at 0:00:05 after a wrap or a replay: the bookmark takes the new start (the guard's deliberate). */
    private fun startKept(index: Int) {
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:00:05", uri = r.url(index))
        r.poll()
        val w = r.store.writes.last()
        assertEquals("ep${index + 1}", w.itemKey)
        assertEquals("the new start at 0 over the saved place, not the guard's hold", 5_000L, w.posMs)
    }

    @Test
    fun `qa-music-a-code 4 - a wrap and a replay start below the saved place deliberately - the bookmark takes them`() {
        r.c.repeat = Repeat.ALL
        r.store.saved["ep1"] = 1_200_000 // item 0 heard far in before
        playing("0:23:59")
        r.c.stepTo(2, 0)
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:24:00", uri = r.url(2))
        r.poll()
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED", uri = r.url(2))
        r.poll()
        startKept(0)
        // repeat one: the same item again, its saved place near its end
        r.c.repeat = Repeat.ONE
        r.advance(5_000)
        r.speaker("0:24:00", uri = r.url(0))
        r.poll()
        assertTrue(r.store.saved["ep1"]!! > 1_000_000)
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED", uri = r.url(0))
        r.poll()
        startKept(0)
    }

    @Test
    fun `qa-music-a-code 4 - a wrap that waits for a play (nothing may play) starts deliberately when it comes`() {
        r.c.repeat = Repeat.ALL
        r.store.saved["ep1"] = 1_200_000
        playing("0:23:59")
        r.c.stepTo(2, 0)
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:24:00", uri = r.url(2))
        r.poll()
        r.advance(5_000)
        r.allowed = false
        val before = r.host.played.size
        r.speaker("0:24:13", transport = "STOPPED", uri = r.url(2))
        r.poll()
        r.work.drain()
        assertEquals("nothing sent while nothing may play", before, r.host.played.size)
        assertEquals(0, r.c.index)
        r.allowed = true
        r.c.playTile()
        startKept(0)
    }

    @Test
    fun `d50 - Til slutten beats repeat one - held at the same item at 0, nothing played again`() {
        r.c.repeat = Repeat.ONE
        playing("0:23:59")
        var held = 0
        r.c.holdAtEnd = { held++ }
        val plays = r.host.played.size
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        r.work.drain()
        assertEquals("no replay", plays, r.host.played.size)
        assertEquals(0, r.c.index)
        assertEquals(1, held)
        assertFalse(r.c.takeEnded())
    }

    @Test
    fun `d50 - Til slutten beats repeat all - held at the first item at 0 after the last, no wrap played`() {
        r.c.repeat = Repeat.ALL
        playing("0:23:59")
        r.c.stepTo(2, 0)
        r.work.drain()
        r.advance(5_000)
        r.speaker("0:24:00", uri = r.url(2))
        r.poll()
        var held = 0
        r.c.holdAtEnd = { held++ }
        val plays = r.host.played.size
        r.advance(5_000)
        r.speaker("0:24:13", transport = "STOPPED", uri = r.url(2))
        r.poll()
        r.work.drain()
        assertEquals("no wrap played", plays, r.host.played.size)
        assertEquals(0, r.c.index)
        assertEquals(1, held)
        assertFalse(r.c.takeEnded())
        assertFalse(r.spk.commands.contains("stop"))
    }

    @Test
    fun `a stop far from the end is a human and stays stopped`() {
        playing("0:10:00")
        r.advance(5_000)
        r.speaker("0:10:05", transport = "STOPPED")
        r.poll()
        assertEquals(0, r.c.index)
        assertEquals(1, r.host.played.size)
    }

    // -- migration follow (sonos_migrate.py, §4.8) --

    private fun hinted(uid: String = "RINCON_KITCHEN01400", snapUid: String = r.uid, measuredAt: Long = r.now, uri: String = r.url(0)): Fields =
        r.session.snapshot.copy(
            uid = snapUid, transport = TransportState.STOPPED, uri = "", ours = false, measuredAt = measuredAt,
            streamMoved = Moved(uid, "Kjøkken", uri),
        )

    @Test
    fun `migration follow - adopt first with the hint's uri, then renderer json, the volume base reset, later verbs to the new uid`() {
        playing()
        r.c.setVolume(40)
        r.work.drain()
        assertEquals(40, r.c.volOpt)
        // vibb's HINT: the uri the other coordinator plays, not necessarily the one we set (a signed CDN url)
        val hintUri = "https://cdn.example/signed/ep1.mp3?tok=abc"
        assertTrue(hintUri != r.session.uri)
        r.host.onFollowed = {
            assertEquals("adopted before the identity write", "RINCON_KITCHEN01400", r.session.uid)
            assertEquals("adopted with the hint's uri", hintUri, r.session.uri)
        }
        r.c.onPoll(Tick.Next(5_000), hinted(uri = hintUri))
        r.work.drain()
        assertEquals(listOf("RINCON_KITCHEN01400" to "Kjøkken"), r.host.followed)
        assertEquals("RINCON_KITCHEN01400", r.c.uid)
        assertNull("new speaker, new volume world", r.c.volOpt)
        assertEquals("zero transport commands", listOf("seturi", "play", "volume 40"), r.spk.commands)
        r.c.onPoll(Tick.Next(5_000), r.session.snapshot.copy(uid = "RINCON_KITCHEN01400", ours = true, transport = TransportState.PLAYING, uri = hintUri, measuredAt = r.now, relS = 450.0))
        assertEquals("the bookmark follows the hint's uri", 450_000L, r.store.writes.last().posMs)
        r.resolvedUids.clear()
        r.c.pause()
        r.work.drain()
        assertEquals("RINCON_KITCHEN01400", r.resolvedUids.single())
    }

    @Test
    fun `migration follow - same uid, another session, stale or absent hints are no-ops, a failed adopt changes nothing`() {
        playing()
        r.c.onPoll(Tick.Next(5_000), hinted(uid = r.uid))
        r.c.onPoll(Tick.Next(5_000), hinted(snapUid = "RINCON_SOMEONE01400"))
        r.c.onPoll(Tick.Next(5_000), hinted(measuredAt = r.now - 120_000))
        r.c.onPoll(Tick.Next(5_000), hinted().copy(streamMoved = null))
        r.work.drain()
        assertTrue(r.host.followed.isEmpty())
        r.work.failNext = SonosException("adopt failed")
        r.c.onPoll(Tick.Next(5_000), hinted())
        r.work.drain()
        assertTrue(r.host.followed.isEmpty())
        assertEquals(r.uid, r.c.uid)
        r.c.onPoll(Tick.Next(5_000), hinted())
        r.work.drain()
        assertEquals("retried next tick", 1, r.host.followed.size)
    }

    @Test
    fun `a tick that throws never stops the next one`() {
        playing()
        r.store.throwOnSave = IllegalStateException("disk full")
        r.advance(5_000)
        r.speaker("0:07:16")
        r.poll()
        assertTrue(r.host.logs.any { it.startsWith("sonos poll tick failed") })
        r.store.throwOnSave = null
        r.advance(5_000)
        r.speaker("0:07:21")
        r.poll()
        assertEquals(441_000L, r.store.writes.last().posMs)
    }

    // -- volume (§5.3; the cap: SonosLifecycleTest) and the sleep ramp (§5.2) --

    @Test
    fun `volume - clamped 0 to 100, a press from our own last set, else the last read`() {
        playing()
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("from the read 30", "volume 33", r.spk.commands.last())
        r.c.setVolume(150)
        r.work.drain()
        assertEquals("volume 100", r.spk.commands.last())
        r.c.setVolume(40)
        r.c.adjustVolume(3)
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("a burst builds on our own sets", "volume 46", r.spk.commands.last())
        r.c.setVolume(-5)
        r.work.drain()
        assertEquals("volume 0", r.spk.commands.last())
        assertEquals(0, r.c.deviceVolume())
    }

    // -- the cap at a session's start (§5.3, correction 2026-10-12) --

    @Test
    fun `a start brings a louder speaker down to the cap once, before Play`() {
        r.capPct = 40
        r.spk.vol = 70 // left loud by the last listener
        r.start()
        assertEquals(listOf("volume 40", "seturi", "play"), r.spk.commands)
        assertTrue("read before it was set", r.spk.log.indexOf("getvolume") < r.spk.log.indexOf("volume 40"))
        assertEquals("the base of the next press", 40, r.c.volOpt)
        assertEquals(40, r.c.deviceVolume())
        assertEquals(40, r.session.snapshot.volume)
        r.c.adjustVolume(-3)
        r.work.drain()
        assertEquals("volume 37", r.spk.commands.last())
    }

    @Test
    fun `a start from a bookmark caps inside the hush`() {
        r.capPct = 40
        r.spk.vol = 70
        r.start(startMs = 720_000)
        assertEquals(listOf("mute true", "volume 40", "seturi", "play", "seek 0:12:00", "mute false"), r.spk.commands)
    }

    @Test
    fun `no cap, or a speaker at or below it - the start reads and sets nothing more`() {
        r.spk.vol = 90
        r.start()
        assertEquals("no cap: not even read", listOf("clearqueue", "seturi", "play"), r.spk.log)
        assertNull(r.c.volOpt)
        val q = ControllerRig()
        q.capPct = 40
        q.spk.vol = 40
        q.start()
        assertEquals(listOf("getvolume", "clearqueue", "seturi", "play"), q.spk.log)
        assertNull(q.c.volOpt)
    }

    @Test
    fun `the start cap is once per session - a step or an advance never pulls a louder speaker down`() {
        r.capPct = 40
        r.start()
        r.spk.vol = 80 // from the Sonos app while ours plays
        r.speaker("0:07:11")
        r.poll()
        assertEquals("the louder volume shows", 80, r.c.deviceVolume())
        val reads = r.spk.log.count { it == "getvolume" }
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals("the step's play went out", 2, r.spk.commands.count { it == "play" })
        assertEquals("the step reads no volume", reads, r.spk.log.count { it == "getvolume" })
        assertFalse(r.spk.commands.any { it.startsWith("volume") })
    }

    @Test
    fun `a speaker that won't say its volume still plays`() {
        r.capPct = 40
        r.spk.failOn = mapOf("getvolume" to { SpeakerUnreachable("slow") })
        r.start()
        assertEquals(listOf("seturi", "play"), r.spk.commands)
        assertTrue(r.c.showsPlaying(r.now))
    }

    @Test
    fun `M1 - a cap lowered during the session pulls our own louder set down once`() {
        r.start()
        r.speaker("0:07:11")
        r.poll()
        r.c.setVolume(70) // no cap in force (the override): our own set
        r.work.drain()
        r.capPct = 40 // the override ended: the restrictions broadcast
        r.c.capChanged()
        r.work.drain()
        assertEquals("volume 40", r.spk.commands.last())
        assertEquals(40, r.c.volOpt)
        val sent = r.spk.commands.size
        r.c.capChanged()
        r.work.drain()
        assertEquals("once", sent, r.spk.commands.size)
        r.capPct = null
        r.c.capChanged()
        r.work.drain()
        assertEquals("a lifted cap sends nothing", sent, r.spk.commands.size)
    }

    @Test
    fun `M1 - a louder volume from the Sonos app, ours at or below the cap, or no session - the cap edge sends nothing`() {
        r.start()
        r.spk.vol = 80 // from the Sonos app
        r.speaker("0:07:11")
        r.poll()
        r.capPct = 40
        r.c.capChanged()
        r.work.drain()
        assertFalse("vibb never fights an external change", r.spk.commands.any { it.startsWith("volume") })
        r.c.setVolume(30)
        r.work.drain()
        r.capPct = 35
        r.c.capChanged()
        r.work.drain()
        assertEquals(1, r.spk.commands.count { it.startsWith("volume") })
        r.c.setVolume(35)
        r.c.stop()
        r.work.drain()
        r.capPct = 20
        r.c.capChanged()
        r.work.drain()
        assertEquals("no session: nothing", "stop", r.spk.commands.last())
    }

    @Test
    fun `M2 - a start caps every room of the group, inside the hush, an unknown or silent member never blocks it`() {
        val shared = mutableListOf<String>()
        val coord = FakeSpeaker("RINCON_KJOKKEN01400").apply { vol = 70; this.shared = shared }
        val stua = FakeSpeaker("RINCON_STUA01400").apply { vol = 80; this.shared = shared }
        val bad = FakeSpeaker("RINCON_BAD01400").apply { vol = 30; this.shared = shared }
        val sleepy = FakeSpeaker("RINCON_SLEEPY01400").apply { failOn = mapOf("getvolume" to { SpeakerUnreachable("slow") }); this.shared = shared }
        val byUid = listOf(coord, stua, bad, sleepy).associateBy { it.uid }
        val clock = FakeClock()
        val session = SonosSession({ clock.now })
        val transport = SonosTransport(session, { u, _, _ -> byUid[u] ?: throw UnknownUid(u) }, NrkService({ _, _ -> SonosFakes.fixture("accounts.xml") }), clock.clock)
        val work = FakeWork()
        val members = listOf(coord.uid, stua.uid, "RINCON_GONE01400", bad.uid, sleepy.uid)
        val c = SonosController(transport, work, FakeStore(coord), { clock.now }, coord.uid, "Kjøkken + Stua", FakeHost(), sleep = clock.clock.sleep, cap = { 40 }, members = { members })
        c.load(r.entry, r.items, 0, 720_000)
        c.playTile()
        work.drain()
        assertEquals(
            listOf(
                // AM-129: every room of the row hushed first, each its own mute back after the seek
                "${coord.uid} getmute", "${coord.uid} mute true", "${coord.uid} getgroupstate", "${stua.uid} getmute", "${stua.uid} mute true",
                "${bad.uid} getmute", "${bad.uid} mute true", "${sleepy.uid} getmute", "${sleepy.uid} mute true",
                "${coord.uid} getvolume", "${coord.uid} volume 40",
                "${stua.uid} getvolume", "${stua.uid} volume 40", "${bad.uid} getvolume", "${coord.uid} clearqueue", "${coord.uid} seturi",
                "${coord.uid} play", "${coord.uid} gettransport", "${coord.uid} mute false",
                "${stua.uid} mute false", "${bad.uid} mute false", "${sleepy.uid} mute false",
            ),
            shared,
        )
        assertEquals("the coordinator's is the base of the next press", 40, c.volOpt)
        // a step inside the session caps no one
        shared.clear()
        c.stepTo(1, 0)
        work.drain()
        assertTrue(shared.none { it.endsWith("getvolume") || it.contains(" volume ") })
    }

    @Test
    fun `L1 - a ramp's leftover put back below the cap is the base of the next press`() {
        val f = ControllerRig()
        f.spk.vol = 80
        val c = SonosController(f.transport, f.work, f.store, { f.clock.now }, f.uid, "Barnerom", f.host, sleep = f.clock.clock.sleep, restoreVolume = 30, cap = { 50 })
        c.load(f.entry, f.items, 0, 0)
        c.playTile()
        f.work.drain()
        assertEquals(listOf("volume 50", "seturi", "play", "volume 30"), f.spk.commands)
        assertEquals("what the speaker holds", 30, c.volOpt)
        assertEquals(30, c.deviceVolume())
        c.adjustVolume(-3)
        f.work.drain()
        assertEquals("volume 27", f.spk.commands.last())
    }

    @Test
    fun `L1 - a key press while the start is in flight stands over the start's cap`() {
        r.capPct = 40
        r.spk.vol = 70
        r.c.load(r.entry, r.items, 0, 0)
        r.c.playTile()
        r.c.setVolume(20) // the slider, before the play's result came back
        r.work.drain()
        assertEquals(listOf("volume 40", "seturi", "play", "volume 20"), r.spk.commands)
        assertEquals(20, r.c.volOpt)
    }

    @Test
    fun `a ramp's leftover volume is put back no louder than the cap`() {
        val f = ControllerRig()
        val c = SonosController(f.transport, f.work, f.store, { f.clock.now }, f.uid, "Barnerom", f.host, sleep = f.clock.clock.sleep, restoreVolume = 70, cap = { 50 })
        c.load(f.entry, f.items, 0, 0)
        c.playTile()
        f.work.drain()
        assertEquals(listOf("seturi", "play", "volume 50"), f.spk.commands)
    }

    @Test
    fun `the sleep ramp - three steps 1 s apart, pause, the volume back`() {
        playing()
        var done = false
        r.c.fadeOutAndPause { done = true }
        r.work.drain()
        assertTrue(done)
        assertEquals(listOf("volume 20", "volume 10", "volume 0", "pause", "volume 30"), r.spk.commands.drop(2))
        assertEquals(listOf(1_000L, 1_000L, 1_000L), r.clock.sleeps.takeLast(3))
        assertEquals(listOf(30, null), r.host.ramps)
        assertFalse(r.c.spec(r.now).playWhenReady)
    }

    @Test
    fun `the sleep ramp cancelled puts the volume back, never pauses and never reports the timer's end (M3)`() {
        playing()
        var done = false
        r.c.fadeOutAndPause { done = true }
        r.c.cancelFade()
        r.work.drain()
        assertEquals(listOf("volume 30"), r.spk.commands.drop(2))
        assertFalse("a new timer set during the ramp survives it", done)
    }

    @Test
    fun `d53b the sleep ramp on a group fades every known room with ours, never above the cap, and puts each one's own volume back`() {
        playing()
        r.volumes.held[kitchenRoom] = 35 // Bad doesn't answer: never touched (no volume to put back)
        r.c.topology(listOf(r.uid, kitchenRoom, "RINCON_BATH01400"))
        r.capPct = 20
        var done = false
        r.c.fadeOutAndPause { done = true }
        r.work.drain()
        assertTrue(done)
        assertEquals(listOf("volume 20", "volume 10", "volume 0", "pause", "volume 30"), r.spk.commands.drop(2))
        assertEquals("2/3, 1/3, 0 of 35 (the first under the cap), then its own 35 back", listOf(20, 12, 0, 35), r.volumes.sets.filter { it.first == kitchenRoom }.map { it.second })
        assertFalse(r.volumes.sets.any { it.first == "RINCON_BATH01400" })
        assertEquals(35, r.c.roomVolumes()[kitchenRoom])
        // cancelled: every room back at once
        r.volumes.sets.clear()
        r.c.playTile()
        r.work.drain()
        r.speaker("0:07:20")
        r.poll()
        r.c.fadeOutAndPause { }
        r.c.cancelFade()
        r.work.drain()
        assertEquals(listOf(kitchenRoom to 35), r.volumes.sets)
    }

    private val kitchenRoom = "RINCON_KITCHEN01400"

    @Test
    fun `the player offers the GET commands and the remote volume`() {
        val commands = SONOS_COMMANDS.toSet()
        for (c in listOf(
            androidx.media3.common.Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            androidx.media3.common.Player.COMMAND_GET_TIMELINE,
            androidx.media3.common.Player.COMMAND_GET_METADATA,
            androidx.media3.common.Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
            androidx.media3.common.Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
            androidx.media3.common.Player.COMMAND_PLAY_PAUSE,
            androidx.media3.common.Player.COMMAND_SEEK_TO_MEDIA_ITEM,
        )) {
            assertTrue("$c", c in commands)
        }
        assertFalse("no playlist edits from outside", androidx.media3.common.Player.COMMAND_SET_MEDIA_ITEM in commands)
    }

    // -- the instant switch (logic/Switch.kt, the merge of main 2026-10-12) --

    @Test
    fun `a step on a playing room shows the target at once, from 0 - the screens' skip switch counts on both`() {
        playing()
        val changes = r.host.changes
        r.c.stepTo(1, 42_000) // the phone's resume place for ep2
        // before the speaker has answered anything: the index the service publishes is the target
        assertEquals(1, r.c.index)
        assertTrue("the service is told at once", r.host.changes > changes)
        r.work.drain()
        assertEquals(r.url(1), r.spk.lastUri)
        assertFalse("a step on a playing room starts from 0, not the resume place", r.spk.commands.any { it.startsWith("seek") })
        assertEquals(0L, r.c.spec(r.now).positionAt(r.now))
    }

    // -- the fix round (qa-26a-step3a-code) --

    @Test
    fun `H1 - a skip on a paused speaker only moves where the next play starts`() {
        playing("0:07:11", transport = "PAUSED_PLAYBACK")
        r.advance(9_000)
        r.poll()
        val before = r.spk.commands.size
        r.c.stepTo(1, 42_000)
        r.work.drain()
        assertEquals("nothing went to the speaker", before, r.spk.commands.size)
        assertEquals(1, r.c.index)
        assertEquals(42_000L, r.c.spec(r.now).positionAt(r.now))
        assertFalse(r.c.spec(r.now).playWhenReady)
        r.c.playPause()
        r.work.drain()
        assertEquals("the play starts the picked item at its place", r.url(1), r.spk.lastUri)
        assertTrue("seek 0:00:42" in r.spk.commands)
    }

    @Test
    fun `H1 - while nothing may play, neither a skip nor a start reaches the speaker`() {
        playing()
        r.allowed = false
        val before = r.spk.commands.size
        r.c.stepTo(1, 0)
        r.c.playTile()
        r.work.drain()
        assertEquals(before, r.spk.commands.size)
        val fresh = ControllerRig().apply { allowed = false }
        fresh.start()
        assertTrue(fresh.spk.commands.isEmpty())
    }

    @Test
    fun `H2a - a failed start while our session plays is refused - the renderer stays, the index back, no Lost`() {
        playing("0:07:11")
        r.spk.failOn = mapOf("seturi" to { UpnpFault(714, null) })
        r.c.load(r.entry, r.items, 2, 0)
        r.c.playTile()
        r.work.drain()
        assertNull(r.c.takeLost())
        assertNotNull(r.c.takeRefused())
        assertEquals("back on what the speaker plays", 0, r.c.index)
        assertTrue(r.c.session)
        assertFalse(r.spk.commands.contains("stop"))
        r.advance(5_000)
        r.spk.failOn = emptyMap()
        r.speaker("0:07:16", uri = r.url(0))
        r.poll()
        assertTrue(r.c.showsPlaying(r.now))
    }

    @Test
    fun `H2b - a tap superseded while its play is in flight fails quietly, the newer play owns the session`() {
        r.c.load(r.entry, r.items, 0, 0)
        r.c.playTile()
        r.c.load(r.entry, r.items, 1, 0)
        r.c.playTile()
        r.work.failNext = SpeakerUnreachable("the first play")
        r.work.drain()
        assertNull(r.c.takeLost())
        assertTrue(r.c.session)
        assertEquals(1, r.c.index)
        assertEquals(listOf("ep2" to r.url(1)), r.host.played)
    }

    @Test
    fun `H2c - an older play's result never blinks the index back nor reaches renderer json`() {
        r.start(drain = false)
        r.c.stepTo(2, 0)
        assertEquals(2, r.c.index)
        r.work.jobs.removeFirst()() // the first play lands
        assertEquals("no blink back to ep1", 2, r.c.index)
        assertTrue(r.host.played.isEmpty())
        r.work.drain()
        assertEquals(listOf("ep3" to r.url(2)), r.host.played)
        assertEquals(2, r.c.index)
    }

    @Test
    fun `M1 - an abandoned hand-off bookmarks the last poll and queues an ours-gated Stop`() {
        playing("0:07:11")
        r.advance(3_000)
        r.c.abandon()
        assertEquals(434_000L, r.store.writes.last().posMs)
        assertTrue(r.c.closed)
        r.work.drain()
        assertEquals("stop", r.spk.commands.last())
    }

    @Test
    fun `L2 - a refused same-tile resume falls through to the full start`() {
        playing("0:07:11", transport = "PAUSED_PLAYBACK")
        r.advance(9_000)
        r.poll()
        r.work.failNext = UpnpFault(701, null)
        r.c.playTile()
        r.work.drain()
        assertEquals("the transfer is the heal", 2, r.spk.commands.count { it == "seturi" })
    }

    @Test
    fun `L3 - play after a pause while a play is in flight - the last intent wins`() {
        r.start(drain = false)
        r.c.pause()
        r.c.playPause()
        r.work.drain()
        assertEquals(listOf("seturi", "play", "pause", "play"), r.spk.commands)
        assertTrue(r.c.spec(r.now).playWhenReady)
    }

    @Test
    fun `L4 - the bookmark's age term is at most 5 s`() {
        playing("0:01:40")
        r.advance(12_000)
        r.c.pause()
        assertEquals(105_000L, r.store.writes.last().posMs)
    }

    @Test
    fun `L5 - a pause pressed just before the switch comes home paused even when the live read fails`() {
        playing("0:07:11")
        r.c.pause()
        r.spk.failOn = mapOf("getposition" to { SpeakerUnreachable("gone") })
        var wasPlaying: Boolean? = null
        r.c.handOff { wasPlaying = it }
        r.work.drain()
        assertEquals(false, wasPlaying)
    }

    @Test
    fun `L6 - TRANSITIONING reads BUFFERING holding playWhenReady`() {
        playing()
        r.c.shown(r.c.spec(r.now))
        r.advance(5_000)
        r.speaker("0:07:16", transport = "TRANSITIONING")
        r.poll()
        val spec = r.c.spec(r.now)
        assertEquals(PlayPhase.BUFFERING, spec.phase)
        assertTrue(spec.playWhenReady)
    }

    @Test
    fun `L6 - a disarmed session reads IDLE and a play starts it again from the bookmark`() {
        playing("0:07:11")
        r.c.onPoll(Tick.Disarmed, r.session.snapshot.copy(armed = false))
        assertEquals(PlayPhase.IDLE, r.c.spec(r.now).phase)
        assertFalse(r.c.ownsSpeaker)
        r.c.playPause()
        r.work.drain()
        assertEquals(2, r.spk.commands.count { it == "seturi" })
        assertTrue("from the bookmark", "seek 0:07:11" in r.spk.commands)
    }

    @Test
    fun `L6 - the player's playlist - unique uids, an index inside them, empty only in IDLE or ENDED`() {
        val spec = SonosSpec(PlayPhase.READY, true, 5, 0, 0, false, null)
        val plan = playlistPlan(listOf("1/a", "1/a", ""), 3, spec)
        assertEquals(3, plan.uids.toSet().size)
        assertEquals(2, plan.index)
        assertEquals(PlayPhase.READY, plan.phase)
        val mismatch = playlistPlan(listOf("1/a"), 2, spec)
        assertTrue(mismatch.uids.isEmpty())
        assertEquals(PlayPhase.IDLE, mismatch.phase)
        assertEquals(PlayPhase.ENDED, playlistPlan(emptyList(), 0, spec.copy(phase = PlayPhase.ENDED)).phase)
    }

    @Test
    fun `L1 - a cut ramp's volume survives a switch home and belongs to its room`() {
        val f = java.io.File.createTempFile("renderer", ".json").apply { deleteOnExit() }
        RendererChoice.write(f, RendererChoice(RendererChoice.SONOS, "RINCON_A", "Stua", volume = 30, volumeUid = "RINCON_A"))
        RendererChoice.write(f, RendererChoice.local(RendererChoice.read(f)))
        val back = RendererChoice.read(f)
        assertFalse(back.sonos)
        assertEquals(30, back.volume)
        assertEquals("RINCON_A", back.volumeUid)
        assertEquals(RendererChoice.LOCAL_CHOICE, RendererChoice.local(RendererChoice(volume = 30)))
    }

    // -- Storytel on a room (design 26b §5.1-§5.4; vibb tests/storytel_sonos.py; QA M6) --

    private val series = SonosFakes.entry(id = 9, source = Source.STORYTEL, target = "storytel:series:26175", name = "Kokosbananas")

    /** Three books, none on the phone (a room plays them all), each with its own shelf length. */
    private val books = listOf("111" to 721_893L, "222" to 700_000L, "333" to 650_000L)
        .map { (cid, ms) -> SonosFakes.item(key = cid, url = null, durationMs = ms, entryId = 9) }

    private fun startBook(index: Int = 0, startMs: Long = 0, drain: Boolean = true) {
        r.c.load(series, books, index, startMs)
        r.c.playTile()
        if (drain) r.work.drain()
    }

    /** The speaker plays what it was last handed (the minted URL), at [rel]; it reports no length for a signed URL. */
    private fun bookPolled(rel: String, transport: String = "PLAYING", dur: String = "0:00:00") {
        r.speaker(rel, transport, uri = r.spk.lastUri, dur = dur)
        r.poll()
    }

    private fun setUris() = r.spk.commands.count { it == "seturi" }

    @Test
    fun `storytel_sonos 3 - one mint per play, 6 s for the asset call, 10 s in all, its URL to the speaker with the listing's length`() {
        startBook()
        assertEquals(listOf(FakeMinter.Call("111", 6_000, 10_000)), r.minter.calls)
        assertEquals(listOf("seturi", "play"), r.spk.commands)
        val minted = FakeMinter.signed("111", 1)
        assertEquals("the signed URL, minted in the job right before SetAVTransportURI", minted, r.spk.lastUri)
        val meta = r.spk.lastMeta!!
        assertTrue("the shelf's length in the DIDL (vibb 9)", meta.contains("duration=\"${hms(721.893)}\""))
        assertFalse("no art to the speaker (design 26a §9)", meta.contains("albumArtURI"))
        assertEquals("the host gets the minted URL (renderer.json stores the marker, RendererChoice.played)", listOf("111" to minted), r.host.played)
        assertTrue(r.host.unavailable.isEmpty())
        // the seed and the polls: ours by the minted URL; the length by consumableId (§5.4), never deciding done
        assertEquals(721_893L, r.c.spec(r.now).durationMs)
        r.advance(5_000)
        bookPolled("0:01:00")
        assertTrue(r.c.showsPlaying(r.now))
        assertEquals(721_893L, r.c.spec(r.now).durationMs)
        val w = r.store.writes.last()
        assertEquals("111", w.itemKey)
        assertEquals(60_000L, w.posMs)
        assertNull("a listing length never marks a book heard (vibb 19)", w.durationMs)
    }

    @Test
    fun `storytel_sonos 4 - a failed mint never raises, hands no uri over, sends nothing and touches no volume - the failed play`() {
        val cases = listOf(
            Mint.Unreachable("timeout") to "network",
            Mint.Failed(503) to "http_503",
            Mint.NoAudio(403) to "no_audio",
            Mint.Refused(0) to "login_refused",
            Mint.LoginFailed("unreachable", 1) to "login_failed",
            Mint.NotConfigured to "storytel_off",
        )
        for ((mint, code) in cases) {
            val rig = ControllerRig()
            rig.capPct = 40
            rig.spk.vol = 80
            rig.minter.answer = { mint }
            rig.c.load(series, books, 0, 60_000)
            rig.c.playTile()
            rig.work.drain()
            assertEquals("$mint: nothing reaches the speaker, not even GetVolume or the mute", emptyList<String>(), rig.spk.log)
            assertEquals(code, listOf("111" to code), rig.host.unavailable)
            assertTrue(rig.host.played.isEmpty())
            assertNotNull("a first start is lost: \"Kan ikke spilles på Sonos\", the phone, paused", rig.c.takeLost())
            // the controller (and the actor) live on: the next play mints again and goes out
            rig.minter.answer = { cid -> Mint.Url(FakeMinter.signed(cid, rig.minter.calls.size)) }
            rig.c.load(series, books, 0, 0)
            rig.c.playTile()
            rig.work.drain()
            assertEquals(listOf("volume 40", "seturi", "play"), rig.spk.commands)
        }
        // a minter that throws anyway is an unreachable mint, never an exception out of the job
        val rig = ControllerRig()
        rig.minter.answer = { throw IllegalStateException("boom") }
        rig.c.load(series, books, 0, 0)
        rig.c.playTile()
        rig.work.drain()
        assertEquals(listOf("111" to "network"), rig.host.unavailable)
        assertNotNull(rig.c.takeLost())
    }

    @Test
    fun `a minted URL a speaker mustn't fetch - a private literal unless the debug switch - is a failed play`() {
        val fake = "http://10.0.2.2:8730/cdn/111.wav?consumableId=111&token=FAKE-SIG-1"
        r.minter.answer = { Mint.Url(fake) }
        startBook()
        assertTrue(r.spk.commands.isEmpty())
        assertEquals(listOf("111" to "address"), r.host.unavailable)
        assertNotNull(r.c.takeLost())
        r.privateMint = true // design 26b §4.6 (d): the emulator's fake Storytel
        startBook()
        assertEquals(fake, r.spk.lastUri)
    }

    @Test
    fun `storytel_sonos 5 - a URL for every play the controller sends, never for a resume, a seek or the stall retry`() {
        startBook(startMs = 60_000) // the hush and the settled seek belong to the play: still one mint
        assertEquals(1, r.minter.calls.size)
        assertTrue(r.spk.commands.containsAll(listOf("mute true", "seturi", "play", "seek 0:01:00")))
        bookPolled("0:01:00")
        r.c.pause()
        r.work.drain()
        bookPolled("0:01:02", transport = "PAUSED_PLAYBACK")
        r.c.playPause()
        r.work.drain()
        assertEquals("pause and resume mint nothing", 1, r.minter.calls.size)
        assertEquals("play", r.spk.commands.last())
        r.c.seek(120_000)
        r.work.drain()
        assertEquals("a seek mints nothing", 1, r.minter.calls.size)
        // the stall retry: Stop, Play on the speaker's own uri (vibb `_stall_bookkeeping`)
        repeat(5) {
            r.advance(5_000) // the stall counts polls 5 s apart (design 53 §2.4)
            bookPolled("0:02:00")
        }
        assertTrue(r.spk.commands.contains("stop"))
        assertEquals("the stall retry mints nothing", 1, r.minter.calls.size)
        // a step mints; a natural advance mints
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals(listOf("111", "222"), r.minter.calls.map { it.cid })
        assertEquals(FakeMinter.signed("222", 2), r.spk.lastUri)
        bookPolled("0:11:30", dur = "0:11:40")
        r.advance(5_000)
        bookPolled("0:11:39", transport = "STOPPED", dur = "0:11:40")
        assertEquals(listOf("111", "222", "333"), r.minter.calls.map { it.cid })
        // a stopped room plays from the bookmark with a new URL (vibb 16)
        bookPolled("0:00:30")
        r.advance(5_000)
        bookPolled("0:00:31", transport = "STOPPED")
        r.c.playPause()
        r.work.drain()
        assertEquals(listOf("111", "222", "333", "333"), r.minter.calls.map { it.cid })
        assertEquals("one SetAVTransportURI per mint", r.minter.calls.size, setUris())
    }

    @Test
    fun `M6 - a step pressed again during a mint sends one SetAVTransportURI, for the latest want`() {
        startBook()
        bookPolled("0:01:00")
        r.c.stepTo(1, 0)
        r.minter.during = { r.c.stepTo(2, 0) } // pressed while the mint takes its seconds
        r.work.drain()
        assertEquals("222's mint ran, its play dropped by the token", listOf("111", "222", "333"), r.minter.calls.map { it.cid })
        assertEquals("the start and one step", 2, setUris())
        assertEquals(FakeMinter.signed("333", 3), r.spk.lastUri)
        assertEquals(2, r.c.index)
        assertEquals(listOf("111", "333"), r.host.played.map { it.first })
    }

    @Test
    fun `M6 - a job superseded while it queued never mints`() {
        r.c.load(series, books, 0, 0)
        r.c.playTile() // queued behind whatever the actor holds
        r.c.stepTo(1, 0) // a newer play before it ran
        r.work.drain()
        assertEquals(listOf("222"), r.minter.calls.map { it.cid })
        assertEquals(listOf("seturi", "play"), r.spk.commands)
        assertEquals(FakeMinter.signed("222", 1), r.spk.lastUri)
    }

    @Test
    fun `M6 - a release or a suspension during a mint sends no Play`() {
        r.c.load(series, books, 0, 0)
        r.c.playTile()
        r.minter.during = { r.c.close() } // the renderer released (a hand-off, onDestroy)
        r.work.drain()
        assertEquals(1, r.minter.calls.size)
        assertEquals(emptyList<String>(), r.spk.log)
        val rig = ControllerRig()
        rig.c.load(series, books, 1, 90_000)
        rig.c.playTile()
        rig.minter.during = { rig.allowed = false } // the launcher suspended the app (a time rule)
        rig.work.drain()
        assertEquals(emptyList<String>(), rig.spk.log)
        assertNull("dropped, not a failed play", rig.c.takeLost())
        assertTrue(rig.host.unavailable.isEmpty())
        assertEquals("the book waits at its place for the next play", 90_000L, rig.c.spec(rig.now).positionAt(rig.now))
        assertEquals(1, rig.c.spec(rig.now).index)
        rig.allowed = true
        rig.c.playTile()
        rig.work.drain()
        assertEquals("a new play mints again", listOf("222", "222"), rig.minter.calls.map { it.cid })
        assertTrue(rig.spk.commands.containsAll(listOf("seturi", "play", "seek 0:01:30")))
    }

    @Test
    fun `a hand-off queued behind a mint waits for it - the play goes out, then the bookmark and Stop`() {
        // The room's actor is serial and never cancels a job (qa-26b-merge-code Low 1, Low 6): every job behind a
        // mint - a poll, a pause, a volume key, a hand-off - waits up to MINT_BUDGET_MS; HANDOFF_MS covers it.
        var wasPlaying: Boolean? = null
        r.c.load(series, books, 0, 0)
        r.c.playTile()
        r.minter.during = { r.c.handOff { wasPlaying = it } }
        r.speaker("0:00:01", uri = FakeMinter.signed("111", 1)) // what the hand-off's live look will read
        r.work.drain()
        assertEquals(listOf("seturi", "play", "stop"), r.spk.commands)
        assertEquals(true, wasPlaying)
        assertTrue(r.c.closed)
        assertTrue(SonosController.MINT_BUDGET_MS + 10_000 < me.vibb.music.playback.PlaybackService.HANDOFF_MS)
        assertTrue("the drain outlasts a mint and a hushed play", SonosController.MINT_BUDGET_MS + 10_000 <= SonosActor.DRAIN_MS)
    }

    @Test
    fun `storytel_sonos 14 and 10 - the length by consumableId first, never another book's, a zero never erasing it`() {
        startBook()
        bookPolled("0:01:00")
        assertEquals(721_893L, r.c.spec(r.now).durationMs)
        // a real length from the speaker wins (vibb: the lookup only fills a falsy one)
        r.advance(5_000) // a poll's bookmark at most every 5 s (design 53 §2.4)
        bookPolled("0:01:05", dur = "0:12:30")
        assertEquals(750_000L, r.c.spec(r.now).durationMs)
        assertEquals("the speaker measured it", 750_000L, r.store.writes.last().durationMs)
        // the next zero: the lookup again (flagged), never erasing
        r.advance(5_000)
        bookPolled("0:01:10")
        assertEquals(721_893L, r.c.spec(r.now).durationMs)
        assertNull(r.store.writes.last().durationMs)
        // a book started from the speaker itself (vibb's other case): not ours, but its length is known by its
        // consumableId - 222's, though the token holds 111's digits - and never shown under our title
        r.speaker("0:00:20", uri = "https://cdn.example.invalid/mp3/222/abook.mp3?consumableId=222&token=FAKE-SIG-111", dur = "0:00:00")
        r.poll()
        assertEquals(700.0, r.c.snap!!.durS!!, 0.0)
        assertNull("someone else's stream shows no length", r.c.spec(r.now).durationMs)
    }

    @Test
    fun `storytel_sonos 13 and 7 - adopt by consumableId restores the book's length from the queue, never another book's`() {
        // the speaker holds a URL minted by the previous process: book 222, whose token holds 111's digits
        val live = "https://cdn.example.invalid/mp3/222/abook.mp3?consumableId=222&token=abc111xyz"
        val marker = "storytel:book:222"
        val choice = RendererChoice(RendererChoice.SONOS, r.uid, "Barnerom", entryId = 9, itemKey = "222", uri = marker)
        r.speaker("1:10:00", uri = live, dur = "0:00:00")
        val f = kotlinx.coroutines.runBlocking {
            r.transport.adoptLive(r.uid, kindOfUri(marker), marker, 1_500) { if (ourLiveSession(choice, it)) it.uri else null }
        }!!
        assertTrue("ours by consumableId", f.ours)
        assertEquals("the session goes on with the live signed URL (§5.3)", live, r.session.uri)
        val idx = adoptIndex(series, books, live)!!
        assertEquals(1, idx)
        r.c.adopt(series, books, idx, live, f)
        assertEquals("the queue row's length, not 111's", 700_000L, r.c.spec(r.now).durationMs)
        assertEquals("nothing sent", emptyList<String>(), r.spk.commands)
        assertTrue(r.minter.calls.isEmpty())
        r.advance(15_000)
        r.speaker("1:10:15", uri = live, dur = "0:00:00")
        r.poll()
        val w = r.store.writes.last()
        assertEquals("222", w.itemKey)
        assertEquals(4_215_000L, w.posMs)
        assertNull(w.durationMs)
    }

    @Test
    fun `migration follow of a book - the hint's signed URL goes to renderer json's writer, which stores the marker`() {
        startBook()
        bookPolled("0:01:00")
        val hint = "https://cdn.example.invalid/mp3/111/abook.mp3?consumableId=111&token=FAKE-SIG-9"
        r.c.onPoll(Tick.Next(5_000), hinted(uri = hint))
        r.work.drain()
        assertEquals(listOf("111" to hint), r.host.followedUris)
        assertTrue("an adopt and its follow mint nothing", r.minter.calls.size == 1)
        val written = RendererChoice(RendererChoice.SONOS, r.uid, "Barnerom", 9, "111", "storytel:book:111").followed("RINCON_KITCHEN01400", "Kjøkken", series, "111", hint)
        assertEquals("storytel:book:111", written.uri)
    }

    @Test
    fun `L1 - the token is asked again right before SetAVTransportURI - a step during the start's cap sends no superseded uri`() {
        // the window between the mint and SetAVTransportURI holds the speaker check, the hush, the cap (members
        // included) and the queue clear: a step pressed there is the kid's latest want, the older play sends no uri
        r.capPct = 40
        var stepped = false
        r.spk.failOn = mapOf(
            "getvolume" to {
                if (!stepped) {
                    stepped = true
                    r.c.stepTo(1, 0)
                }
                SpeakerUnreachable("slow")
            },
        )
        r.c.load(series, books, 0, 0)
        r.c.playTile()
        r.work.drain()
        assertTrue(stepped)
        assertEquals("only the step's book reached the speaker", 1, setUris())
        assertEquals(FakeMinter.signed("222", 2), r.spk.lastUri)
        assertEquals(listOf("222"), r.host.played.map { it.first })
        assertNull(r.c.takeLost())
    }

    @Test
    fun `L2 - an RSS play queued behind a slow mint is gated too - a suspension during the mint sends nothing`() {
        r.c.load(series, books, 0, 0)
        r.c.playTile()
        r.minter.during = {
            // the kid taps an RSS entry while the book mints, then the launcher suspends the app
            r.c.load(r.entry, r.items, 1, 0)
            r.c.playTile()
            r.allowed = false
        }
        r.work.drain()
        assertEquals(listOf("111"), r.minter.calls.map { it.cid })
        assertEquals("neither play reached the speaker", emptyList<String>(), r.spk.log)
        assertNull("dropped, not lost", r.c.takeLost())
        assertEquals("the RSS episode waits at its place", 1, r.c.spec(r.now).index)
        assertEquals(PlayPhase.IDLE, r.c.spec(r.now).phase)
        r.allowed = true
        r.c.playTile()
        r.work.drain()
        assertEquals(r.url(1), r.spk.lastUri)
        // and a release drains a queued url play without sending it
        val rig = ControllerRig()
        rig.c.load(rig.entry, rig.items, 0, 0)
        rig.c.playTile()
        rig.c.close()
        rig.work.drain()
        assertEquals(emptyList<String>(), rig.spk.log)
    }

    @Test
    fun `L3 - a no_audio mint is recorded under the entry the play was sent for, whatever plays meanwhile`() {
        r.minter.answer = { Mint.NoAudio(403) }
        r.c.load(series, books, 1, 0)
        r.c.playTile()
        r.minter.during = { r.c.load(r.entry, r.items, 0, 0) } // another entry tapped while the book minted
        r.work.drain()
        assertEquals(listOf("222" to "no_audio"), r.host.unavailable)
        assertEquals("the series, never the RSS entry now loaded", listOf(9L), r.host.unavailableEntries)
    }

    // -- design 53 §2.3-§2.4: the event socket (events only; every decision stays the poll's) --

    /** Ours and PLAYING at [rel] of ep1, the socket healthy and agreeing. */
    private fun live(rel: String = "0:07:11") {
        r.link.healthy = true
        playing(rel)
        r.event(WsPlayback.PLAYING, hmsToS(rel)!!.toLong() * 1000 + 300)
        r.c.shown(r.c.spec(r.now)) // what the renderer's flush does after every change
    }

    private fun setUrisNow() = r.spk.commands.count { it == "seturi" }

    @Test
    fun `d53 BUFFERING during a seek or a resume keeps playWhenReady, never changes the transport, never clears the seek hold`() {
        live()
        r.c.seek(600_000)
        r.work.drain()
        r.advance(200)
        r.event(WsPlayback.BUFFERING, 431_500) // the pre-seek position
        val spec = r.c.spec(r.now)
        assertTrue("held: no Paused, no IsPlaying flip", spec.playWhenReady)
        assertEquals(PlayPhase.BUFFERING, spec.phase)
        assertEquals(TransportState.PLAYING, r.c.effectiveTransport(r.now))
        assertTrue(r.c.showsPlaying(r.now))
        assertEquals("the seek's target still shows", 600_000L, spec.positionAt(r.now))
        r.advance(300)
        r.event(WsPlayback.PLAYING, 600_100)
        assertEquals("an exact position near the target ends the hold", 600_100L, r.c.spec(r.now).positionAt(r.now))
        assertEquals(PlayPhase.READY, r.c.spec(r.now).phase)
        // a resume from paused: BUFFERING keeps the play button's intent
        r.event(WsPlayback.PAUSED, 601_000)
        r.c.shown(r.c.spec(r.now))
        r.c.playPause()
        r.c.shown(r.c.spec(r.now))
        r.advance(100)
        r.event(WsPlayback.BUFFERING, 601_000)
        assertTrue(r.c.spec(r.now).playWhenReady)
        assertEquals(TransportState.PLAYING, r.c.effectiveTransport(r.now))
    }

    @Test
    fun `d53 our own verb wins - a PAUSED event inside SETTLE_MS of our resume changes nothing, a matching one settles it`() {
        live()
        r.c.pause()
        r.work.drain()
        r.advance(200)
        r.event(WsPlayback.PAUSED, 431_800)
        r.advance(1_000)
        r.c.playPause() // optTr PLAYING
        r.advance(100)
        r.event(WsPlayback.PAUSED, 431_800) // a late one, from before our resume
        assertEquals(TransportState.PLAYING, r.c.effectiveTransport(r.now))
        assertTrue(r.c.spec(r.now).playWhenReady)
        r.advance(200)
        r.event(WsPlayback.PLAYING, 431_900)
        r.advance(SonosController.SETTLE_MS + 1) // our verb's window over: only the socket's word remains
        assertEquals("confirmed by the socket", TransportState.PLAYING, r.c.effectiveTransport(r.now))
        assertEquals("on from our tap (the event within the second re-bases, QA 3)", 432_100L + SonosController.SETTLE_MS + 1, r.c.spec(r.now).positionAt(r.now))
    }

    @Test
    fun `d53 a pause from the Sonos app shows at once - the poll confirms it, the bookmark at once (not throttled)`() {
        live()
        val writes = r.store.writes.size
        val wakes = r.wakes
        r.advance(2_000)
        r.event(WsPlayback.PAUSED, 433_400)
        assertEquals(TransportState.PAUSED_PLAYBACK, r.c.effectiveTransport(r.now))
        assertFalse(r.c.spec(r.now).playWhenReady)
        assertEquals("the exact pause point", 433_400L, r.c.spec(r.now).positionAt(r.now + 5_000))
        assertEquals("no store.save from an event", writes, r.store.writes.size)
        assertEquals("a confirm poll asked", wakes + 1, r.wakes)
        r.advance(300)
        r.speaker("0:07:13", transport = "PAUSED_PLAYBACK")
        r.poll()
        assertEquals("a transport change writes at once, 2.3 s after the last", writes + 1, r.store.writes.size)
        assertEquals(433_000L, r.store.writes.last().posMs)
        assertEquals("the measured pause point holds against the poll's whole second", 433_400L, r.c.spec(r.now).positionAt(r.now))
    }

    @Test
    fun `d53 an event while our answered play settles is parked and applied by the landing poll - one before the answer is dropped`() {
        r.link.healthy = true
        r.c.load(r.entry, r.items, 0, 0)
        r.c.playTile()
        r.event(WsPlayback.IDLE, 0) // the old track's, before the play answered
        r.work.drain()
        r.advance(400)
        r.event(WsPlayback.PLAYING, 1_200) // ours, while pending
        assertEquals("parked: the seed shows", 400L, r.c.spec(r.now).positionAt(r.now))
        r.advance(1_000)
        r.speaker("0:00:01")
        r.poll()
        assertEquals("applied by the landing poll: exact, the poll within a second ignored (healthy)", 2_200L, r.c.spec(r.now).positionAt(r.now))
        assertTrue(r.c.showsPlaying(r.now))
    }

    @Test
    fun `d53 no socket measurement after an IDLE or a BUFFERING we didn't cause until an ours poll`() {
        live()
        r.advance(SonosController.SETTLE_MS + 1) // nothing of ours in the window
        r.event(WsPlayback.BUFFERING, 440_000)
        r.advance(100)
        r.event(WsPlayback.PLAYING, 900_000) // a takeover's start, perhaps
        assertTrue("not taken: far from 900 s", r.c.spec(r.now).positionAt(r.now) < 500_000)
        r.advance(400)
        r.speaker("0:07:20")
        r.poll()
        r.event(WsPlayback.PAUSED, 441_000)
        assertEquals("after an ours poll it counts", 441_000L, r.c.spec(r.now).positionAt(r.now))
    }

    /** Near the end of ep1, the socket healthy: the last tail poll seen. */
    private fun nearTheEnd() {
        live("0:23:58")
        r.advance(5_000)
        r.speaker("0:24:03")
        r.poll()
    }

    @Test
    fun `d53 IDLE near the end - a confirm poll at once, its STOPPED of ours advances through advance()`() {
        nearTheEnd()
        val wakes = r.wakes
        r.advance(10_000)
        r.event(WsPlayback.IDLE, 0)
        assertEquals("the confirm poll at once", wakes + 1, r.wakes)
        assertEquals("the event alone sends nothing", 1, setUrisNow())
        r.advance(200)
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        assertEquals("the next episode", 2, setUrisNow())
        assertEquals(r.url(1), r.spk.lastUri)
        assertTrue(r.c.takeAuto())
        // a second wake and its poll: still exactly one play (pending, then the new item's)
        r.event(WsPlayback.IDLE, 0)
        r.poll()
        assertEquals(2, setUrisNow())
    }

    @Test
    fun `d53 IDLE near the end keeps Til slutten, repeat one and repeat all - and with playing not allowed sends nothing`() {
        nearTheEnd()
        var held = 0
        r.c.holdAtEnd = { held++ }
        r.event(WsPlayback.IDLE, 0)
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        assertEquals("held at the end", 1, held)
        assertEquals(1, setUrisNow())

        val one = ControllerRig()
        one.link.healthy = true
        one.c.repeat = Repeat.ONE
        one.start()
        one.speaker("0:24:03")
        one.poll()
        one.event(WsPlayback.IDLE, 0)
        one.speaker("0:24:13", transport = "STOPPED")
        one.poll()
        assertEquals("the same item again", listOf(one.url(0), one.url(0)), one.host.played.map { it.second })

        val all = ControllerRig()
        all.c.repeat = Repeat.ALL
        all.start(index = 2)
        all.speaker("0:24:03", uri = all.url(2))
        all.poll()
        all.event(WsPlayback.IDLE, 0)
        all.speaker("0:24:13", transport = "STOPPED", uri = all.url(2))
        all.poll()
        assertEquals("wrapped", all.url(0), all.spk.lastUri)

        val barred = ControllerRig()
        barred.start()
        barred.speaker("0:24:03")
        barred.poll()
        barred.allowed = false
        val commands = barred.spk.commands.size
        barred.event(WsPlayback.IDLE, 0)
        barred.speaker("0:24:13", transport = "STOPPED")
        barred.poll()
        assertEquals("mayPlay false: no SOAP at all", commands, barred.spk.commands.size)
    }

    @Test
    fun `d53 the takeover race - a PLAYING or BUFFERING we didn't cause after the IDLE, and that STOPPED decides nothing`() {
        nearTheEnd()
        r.advance(SonosController.SETTLE_MS + 1)
        r.event(WsPlayback.IDLE, 0)
        r.advance(100)
        r.event(WsPlayback.BUFFERING, 0) // someone started a stream on our room at the episode's end
        r.speaker("0:24:13", transport = "STOPPED") // the poll still reads ours, stopped
        r.poll()
        assertEquals("their stream is never replaced", 1, setUrisNow())
        assertTrue(r.host.logs.any { "no advance" in it })
    }

    @Test
    fun `d53 IDLE mid-item, IDLE while our play is pending, IDLE then x-rincon - nothing`() {
        live("0:10:00")
        r.event(WsPlayback.IDLE, 0)
        r.speaker("0:10:00", transport = "STOPPED")
        r.poll()
        assertEquals("a stop mid-item is a human: stays stopped", 1, setUrisNow())

        val p = ControllerRig()
        p.link.healthy = true
        p.start(drain = false)
        p.event(WsPlayback.IDLE, 0)
        p.work.drain()
        assertEquals(1, p.spk.commands.count { it == "seturi" })

        val g = ControllerRig()
        g.start()
        g.speaker("0:24:03")
        g.poll()
        g.event(WsPlayback.IDLE, 0)
        g.speaker("0:20:34", uri = "x-rincon:RINCON_PARENT01400")
        g.poll()
        assertEquals("grouped away: not ours, nothing acts", 1, g.spk.commands.count { it == "seturi" })
        assertEquals(RendererState.GROUPED_AWAY, g.c.rendererState(g.now))
    }

    @Test
    fun `d53 the event wake - at most once a second (the rest trails), an IDLE at once, none while the last poll failed`() {
        live()
        val base = r.wakes
        r.advance(1_000)
        r.event(WsPlayback.PAUSED, 432_000)
        r.advance(100)
        r.event(WsPlayback.PLAYING, 432_000)
        r.advance(100)
        r.event(WsPlayback.PAUSED, 432_100)
        assertEquals("one now", base + 1, r.wakes)
        assertEquals("the rest trails once", 1, r.work.afters.size)
        r.event(WsPlayback.IDLE, 0)
        assertEquals("an IDLE at once", base + 2, r.wakes)
        r.work.afters.clear()
        r.spk.failOn = mapOf("getposition" to { SpeakerUnreachable("gone") })
        r.advance(5_000)
        r.poll()
        val after = r.wakes
        r.advance(2_000)
        r.event(WsPlayback.PLAYING, 440_000)
        r.event(WsPlayback.IDLE, 0)
        assertEquals("the UNREACHABLE backoff stands", after, r.wakes)
        assertTrue(r.work.afters.isEmpty())
    }

    @Test
    fun `d53 liveness - a pause on a confirmed PLAYING owes an event, a seek while paused and a pause while paused owe none (N3)`() {
        live()
        r.c.pause()
        r.work.drain()
        assertEquals("the pause on PLAYING", 1, r.link.owed.size)
        r.event(WsPlayback.PAUSED, 431_900)
        r.advance(5_000)
        r.speaker("0:07:11", transport = "PAUSED_PLAYBACK")
        r.poll()
        r.c.seek(100_000)
        r.work.drain()
        r.c.pause()
        r.work.drain()
        assertEquals("nothing owed for a seek or a pause while paused", 1, r.link.owed.size)
        r.c.playPause()
        r.work.drain()
        assertEquals("the resume on PAUSED", 2, r.link.owed.size)
        // a step on a confirmed PLAYING: owed too
        r.event(WsPlayback.PLAYING, 100_000)
        r.advance(5_000)
        r.speaker("0:01:45")
        r.poll()
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals(3, r.link.owed.size)
        // without a healthy socket nothing is owed
        r.link.healthy = false
        r.advance(5_000)
        r.speaker("0:00:05", uri = r.url(1))
        r.poll()
        r.c.pause()
        r.work.drain()
        assertEquals(3, r.link.owed.size)
    }

    @Test
    fun `d53 disagreement - two ours polls against the socket's state, each 3 s after its last event, close it`() {
        live()
        r.advance(SonosController.DISAGREE_AFTER_MS)
        r.event(WsPlayback.PLAYING, 434_500) // the socket's last word
        r.advance(SonosController.DISAGREE_AFTER_MS)
        r.speaker("0:07:20", transport = "PAUSED_PLAYBACK")
        r.poll()
        assertEquals(0, r.link.disagreements)
        r.advance(5_000)
        r.poll()
        assertEquals("the socket missed a pause made outside the app", 1, r.link.disagreements)
    }

    @Test
    fun `d53 the extra polls write a bookmark at most every 5 s - another item or a changed transport at once`() {
        playing("0:07:11")
        val writes = r.store.writes.size
        r.advance(1_000)
        r.speaker("0:07:12")
        r.poll()
        assertEquals("a confirm poll a second later: no write", writes, r.store.writes.size)
        r.advance(4_000)
        r.speaker("0:07:16")
        r.poll()
        assertEquals(writes + 1, r.store.writes.size)
    }

    // -- qa-53a-code's fixes --

    @Test
    fun `d53 under a healthy socket the bar keeps moving with polls 15 s apart - never stopped at the 60 s cap (QA 1)`() {
        live() // the socket's one PLAYING: events come on a change only
        repeat(6) { i ->
            r.advance(15_000)
            r.speaker(hms(431.0 + 15 * (i + 1)))
            r.poll()
        }
        val shown = r.c.spec(r.now).positionAt(r.now)
        assertTrue("about 431.3 s + 90 s, was $shown", kotlin.math.abs(shown - 521_300) < 1_000)
    }

    @Test
    fun `d53 our resume confirmed by the socket - no step back by the command's latency (QA 3)`() {
        live()
        r.c.pause()
        r.work.drain()
        r.advance(200)
        r.event(WsPlayback.PAUSED, 431_800)
        r.advance(2_000)
        r.c.playPause()
        r.advance(300)
        val before = r.c.spec(r.now).positionAt(r.now)
        r.event(WsPlayback.PLAYING, 431_900) // the speaker started 0.2 s after our tap
        val after = r.c.spec(r.now).positionAt(r.now)
        assertTrue("$before -> $after", after >= before)
        r.advance(1_000)
        assertEquals("and it moves on", after + 1_000, r.c.spec(r.now).positionAt(r.now))
    }

    @Test
    fun `d53 an IDLE's confirm poll that still reads PLAYING asks again every second, for up to 3 s (QA 4)`() {
        nearTheEnd()
        r.advance(10_000)
        r.event(WsPlayback.IDLE, 0)
        val wakes = r.wakes
        r.advance(100)
        r.speaker("0:24:12") // UPnP lags the change
        r.poll()
        assertEquals("one recheck a second later", wakes + 1, r.wakes)
        r.advance(1_000)
        r.poll()
        assertEquals("and again", wakes + 2, r.wakes)
        r.advance(2_000)
        r.poll()
        // design 53-d: the confirm is over (a recheck would land past 4 s); the one more wake is the disagreement
        // rule's second look - UPnP still PLAYING 3 s after the socket's IDLE
        assertEquals("3 s after the IDLE: the normal cadence", wakes + 3, r.wakes)
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        assertEquals("the advance still comes at the STOPPED", 2, setUrisNow())
    }

    @Test
    fun `d53 the confirm polls read the old state within 3 s of an event - no disagreement (QA 5, M10)`() {
        live()
        r.advance(500)
        r.event(WsPlayback.PAUSED, 432_000) // a pause from the Sonos app
        r.advance(1_000)
        r.poll() // UPnP still reads PLAYING
        r.advance(1_000)
        r.poll()
        assertEquals(0, r.link.disagreements)
    }

    @Test
    fun `d53 a PLAYING far from the seek's target keeps the hold - only one within a second ends it (QA 5, M11)`() {
        live()
        r.c.seek(600_000)
        r.work.drain()
        r.advance(200)
        r.event(WsPlayback.PLAYING, 431_900) // the old place, before the seek took
        assertEquals(600_000L, r.c.spec(r.now).positionAt(r.now))
    }

    @Test
    fun `d53 an IDLE is never the effective transport, and nothing the socket says counts after it until an ours poll (QA 5)`() {
        live()
        r.advance(1_000)
        r.event(WsPlayback.IDLE, 0)
        assertEquals(TransportState.PLAYING, r.c.effectiveTransport(r.now))
        assertTrue(r.c.spec(r.now).playWhenReady)
        r.advance(100)
        r.event(WsPlayback.PAUSED, 900_000)
        assertEquals("blocked: neither the transport nor the place", TransportState.PLAYING, r.c.effectiveTransport(r.now))
        assertTrue(r.c.spec(r.now).positionAt(r.now) < 500_000)
        r.advance(100)
        r.speaker("0:07:12")
        r.poll()
        r.advance(100)
        r.event(WsPlayback.PAUSED, 432_400)
        assertEquals(TransportState.PAUSED_PLAYBACK, r.c.effectiveTransport(r.now))
        assertEquals(432_400L, r.c.spec(r.now).positionAt(r.now))
    }

    // -- design 53-d: the polling round --

    @Test
    fun `d53d a pause from the Sonos app - a confirm poll every second until UPnP shows it, the screen never taken back meanwhile`() {
        live()
        r.advance(SonosController.SETTLE_MS + 1) // nothing of ours in the window
        val wakes = r.wakes
        r.event(WsPlayback.PAUSED, 440_000)
        assertEquals("a confirm poll at once", wakes + 1, r.wakes)
        r.advance(300)
        r.work.delays.clear()
        r.poll() // UPnP lags: still PLAYING
        assertEquals("asks again", wakes + 2, r.wakes)
        assertEquals("a second later (qa-53d-code 4)", SonosController.CONFIRM_EVERY_MS, r.work.delays.first())
        assertEquals("the lagging poll doesn't take the pause back", TransportState.PAUSED_PLAYBACK, r.c.effectiveTransport(r.now))
        assertFalse(r.c.spec(r.now).playWhenReady)
        assertEquals("nor the bar", 440_000L, r.c.spec(r.now).positionAt(r.now + 5_000))
        r.advance(1_000)
        r.speaker("0:07:20", transport = "PAUSED_PLAYBACK")
        r.poll()
        assertEquals("UPnP shows it: no more", wakes + 2, r.wakes)
        assertEquals("the pause point bookmarked at UPnP's PAUSED", 440_000L, r.store.writes.last().posMs)
        r.advance(1_000)
        r.poll()
        assertEquals(wakes + 2, r.wakes)
    }

    @Test
    fun `d53d a confirm ends 4 s after its event when UPnP never shows it - then the poll's word, and none from our own verb's event`() {
        live()
        r.advance(SonosController.SETTLE_MS + 1)
        val wakes = r.wakes
        r.event(WsPlayback.PAUSED, 440_000)
        r.link.healthy = false // the socket's own disagreement rule aside (the test below)
        repeat(4) {
            r.advance(1_000)
            r.poll() // PLAYING every time
        }
        assertEquals("the event's poll and three rechecks (at 1, 2 and 3 s)", wakes + 4, r.wakes)
        assertEquals("over: the speaker's own word", TransportState.PLAYING, r.c.effectiveTransport(r.now))
        // our own pause: its PAUSED is ours - the verb window's polls confirm it, no confirm of its own
        r.c.pause()
        r.work.drain()
        val ours = r.wakes
        r.advance(200)
        r.event(WsPlayback.PAUSED, 445_000)
        r.advance(300)
        r.poll()
        assertEquals("the event's one wake only", ours + 1, r.wakes)
    }

    @Test
    fun `d53d a newer state supersedes the one being confirmed - a pause and a resume from the Sonos app, ours or not`() {
        live()
        r.advance(SonosController.SETTLE_MS + 1)
        r.event(WsPlayback.PAUSED, 440_000)
        r.advance(1_000)
        r.event(WsPlayback.PLAYING, 440_000) // played again at once: UPnP never stopped showing PLAYING
        r.work.drain()
        val wakes = r.wakes
        r.advance(300)
        r.poll()
        assertEquals("nothing left to confirm", wakes, r.wakes)
        assertEquals(TransportState.PLAYING, r.c.effectiveTransport(r.now))
    }

    @Test
    fun `d53d a new item we didn't cause - polled for until UPnP's TrackURI changes, never while the last poll failed`() {
        live()
        r.event(WsPlayback.PLAYING, 432_000, item = "item-2")
        r.work.drain()
        r.advance(SonosController.SETTLE_MS + 1)
        val wakes = r.wakes
        r.event(WsPlayback.BUFFERING, 0, item = "item-7") // the Sonos app plays something else here
        assertEquals(wakes + 1, r.wakes)
        r.advance(300)
        r.poll() // still our TrackURI
        assertEquals("asks again", wakes + 2, r.wakes)
        r.advance(1_000)
        r.speaker("0:00:01", uri = "x-sonos-spotify:spotify%3atrack%3aFAKE")
        r.poll()
        assertEquals("their TrackURI: seen, no more", wakes + 2, r.wakes)
        assertEquals(RendererState.TAKEN_OVER, r.c.rendererState(r.now))
        assertEquals("their stream is never replaced", 1, setUrisNow())

        val f = ControllerRig()
        f.link.healthy = true
        f.start()
        f.speaker("0:07:11")
        f.poll()
        f.event(WsPlayback.PLAYING, 431_000, item = "item-2")
        f.advance(SonosController.SETTLE_MS + 1)
        f.event(WsPlayback.PAUSED, 440_000)
        f.spk.failOn = mapOf("getposition" to { SpeakerUnreachable("gone") })
        f.advance(300)
        f.poll()
        f.spk.failOn = emptyMap()
        f.advance(1_000)
        val after = f.wakes
        f.poll() // answers again, still PLAYING
        assertEquals("a failed poll ended it: no recheck after it", after, f.wakes)
    }

    @Test
    fun `d53d the socket going unhealthy asks for a poll at once - the slow check was its, today's cadence comes from that poll`() {
        live()
        val wakes = r.wakes
        r.link.healthy = false
        r.c.onSocket(SocketEvent.Health(false))
        assertEquals(wakes + 1, r.wakes)
    }

    @Test
    fun `d53d a poll that disagrees with a healthy socket looks again 3 s later - a socket that stopped pushing is closed in seconds`() {
        live()
        r.advance(SonosController.DISAGREE_AFTER_MS)
        r.speaker("0:07:20", transport = "PAUSED_PLAYBACK") // the socket said nothing
        val wakes = r.wakes
        r.work.delays.clear()
        r.poll()
        assertEquals("the second look asked", wakes + 1, r.wakes)
        assertEquals("3 s later (qa-53d-code 4)", listOf(SonosController.DISAGREE_AFTER_MS), r.work.delays)
        assertEquals(0, r.link.disagreements)
        r.advance(SonosController.DISAGREE_AFTER_MS)
        r.poll()
        assertEquals("closed", 1, r.link.disagreements)
    }

    // -- qa-53d-code's fixes --

    @Test
    fun `d53d QA 1 - a step a minute after the last poll bookmarks the old item from a live read first, ahead of the play`() {
        playing("0:07:11")
        r.advance(50_000)
        r.speaker("0:08:01")
        val before = r.spk.commands.size
        r.c.stepTo(1, 0)
        r.work.drain()
        val w = r.store.writes.last { it.itemKey == "ep1" }
        assertEquals("the live read's place, not 7:16", 481_000L, w.posMs)
        assertTrue(w.force)
        assertEquals("before the next episode's SetAVTransportURI", before, w.commandsBefore)
        assertEquals(r.url(1), r.spk.lastUri)
        // a fresh measurement needs no read
        val f = ControllerRig()
        f.start()
        f.speaker("0:07:11")
        f.poll()
        f.advance(5_000)
        val reads = f.spk.log.count { it == "getposition" }
        f.c.stepTo(1, 0)
        f.work.drain()
        assertEquals(reads, f.spk.log.count { it == "getposition" })
    }

    @Test
    fun `d53d QA 1 - the player's stop and a new pick read the old item's place live too, never ending a play's settle`() {
        playing("0:07:11")
        r.advance(50_000)
        r.speaker("0:08:01")
        r.c.stop()
        r.work.drain()
        assertEquals(481_000L, r.store.saved["ep1"])
        assertEquals("the read went out before the Stop", "stop", r.spk.commands.last())

        val p = ControllerRig()
        p.start()
        p.speaker("0:07:11")
        p.poll()
        p.c.bookmarkNow(force = false) // the service's saveNow before its new pick (it pins the queue it holds)
        p.advance(50_000)
        p.speaker("0:08:01")
        p.c.load(p.entry, p.items, 2, 0)
        p.c.playTile()
        p.work.drain()
        assertEquals(481_000L, p.store.saved["ep1"])
        assertEquals("the new pick plays", p.url(2), p.spk.lastUri)
        assertEquals(PlayPhase.BUFFERING, p.c.spec(p.now).phase)
    }

    @Test
    fun `d53d QA 2 - with no set of ours, the fade and the keys read the speaker's volume first when the last read is old`() {
        playing("0:07:11") // the first poll's aux read the volume: 30
        r.advance(SonosSession.AUX_MIN_MS + 1_000)
        r.spk.vol = 12 // the parent turned it down on the speaker at bedtime
        r.speaker("0:08:12")
        var done = 0
        r.c.fadeOutAndPause { done++ }
        r.work.drain()
        val sets = r.spk.commands.filter { it.startsWith("volume") }
        assertEquals("the ramp from 12, and 12 put back - never 30", listOf("volume 8", "volume 4", "volume 0", "volume 12"), sets)
        assertEquals(1, done)

        val k = ControllerRig()
        k.start()
        k.speaker("0:07:11")
        k.poll()
        k.advance(SonosSession.AUX_MIN_MS + 1_000)
        k.spk.vol = 12
        k.c.adjustVolume(3)
        k.c.adjustVolume(3) // a second press while the read is out: one read, both steps
        k.work.drain()
        assertEquals(listOf("volume 18"), k.spk.commands.filter { it.startsWith("volume") })
        assertEquals("one read for the two", 2, k.spk.log.count { it == "getvolume" })
        // a fresh read (or a set of ours) is the base without another
        k.c.adjustVolume(-3)
        k.work.drain()
        assertEquals(2, k.spk.log.count { it == "getvolume" })
        assertEquals("volume 15", k.spk.commands.last())
    }

    @Test
    fun `d53d QA 3 - an IDLE superseded by a PLAYING is decided by the next ours poll - a rebuffer near the end never skips the advance`() {
        live("0:10:00")
        r.advance(SonosController.SETTLE_MS + 1)
        r.event(WsPlayback.IDLE, 0) // a stop from the Sonos app ...
        r.advance(1_000)
        r.event(WsPlayback.PLAYING, 600_500) // ... and its play again
        r.advance(500)
        r.speaker("0:10:01")
        r.poll()
        r.advance(840_000)
        r.speaker("0:24:03")
        r.poll()
        r.event(WsPlayback.BUFFERING, 1_443_500) // a rebuffer we didn't cause, near the end
        r.event(WsPlayback.IDLE, 0) // the natural end
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        assertEquals("the next episode", 2, setUrisNow())
    }

    @Test
    fun `d53d QA 3 - an IDLE's confirm that ends unconfirmed clears the takeover race (M16)`() {
        nearTheEnd()
        r.advance(SonosController.SETTLE_MS + 1)
        r.event(WsPlayback.IDLE, 0)
        r.speaker("0:24:05", transport = "TRANSITIONING") // UPnP never shows the IDLE in the window
        repeat(5) {
            r.advance(1_000)
            r.poll()
        }
        r.event(WsPlayback.BUFFERING, 1_449_000) // a rebuffer we didn't cause, after the window
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        assertEquals("no stale race: the advance", 2, setUrisNow())
    }

    /** The speaker's own messages for our group, as the capture has them (design 53 §5 check 1), from the handshake on. */
    private fun capture(): List<String> =
        (kotlinx.serialization.json.Json.parseToJsonElement(SonosFakes.fixture("ws/capture_2026-10-21.json")) as kotlinx.serialization.json.JsonArray)
            .map { it.toString().replace("RINCON_00000000000001400", r.uid) }

    @Test
    fun `d53d the capture - our DIDL's id and the new item's PLAYING re-base the bar while our play settles, display only`() {
        // the capture's first play (messages 30-33: the queue's IDLE, BUFFERING item-2, the metadata vibb-1, PLAYING at 1186 ms)
        r.link.healthy = true
        val plan = SonosEvents.Plan(r.uid, "10.0.0.16")
        val wire = capture()
        wire.take(29).forEach { r.wire(plan, it) } // the handshake; the speaker idle on item "0"
        r.c.load(r.entry, r.items, 0, 0)
        r.c.playTile()
        r.wire(plan, wire[30]) // the queue's IDLE, before the play answered: dropped
        r.work.drain()
        r.advance(300)
        r.wire(plan, wire[31]) // BUFFERING item-2
        r.wire(plan, wire[32]) // metadata: vibb-1
        assertEquals("no PLAYING yet: the seed, buffering", PlayPhase.BUFFERING, r.c.spec(r.now).phase)
        r.advance(400)
        r.wire(plan, wire[33]) // PLAYING item-2 at 1186
        val spec = r.c.spec(r.now)
        assertEquals("READY before UPnP confirms", PlayPhase.READY, spec.phase)
        assertEquals("the event's exact place", 1_186L, spec.positionAt(r.now))
        assertNull("the play still settles: no state line", r.c.rendererState(r.now))
        val writes = r.store.writes.size
        r.advance(300)
        r.speaker("0:07:11", uri = "https://elsewhere.example/old.mp3") // UPnP still shows the stream before ours
        r.poll()
        assertNull("UPnP's TrackURI is the verdict: still settling, never TAKEN_OVER", r.c.rendererState(r.now))
        assertEquals("nothing bookmarked from the hint", writes, r.store.writes.size)
        r.advance(700)
        r.speaker("0:00:02")
        r.poll()
        assertEquals("landed: on from the event, no step", 1_186L + 1_000, r.c.spec(r.now).positionAt(r.now))
        assertTrue(r.c.showsPlaying(r.now))
    }

    @Test
    fun `d53d an absent or other object id is no evidence - the seed shows until UPnP's TrackURI`() {
        for (id in listOf(null, "spotify:track:FAKE", "vibb-2")) {
            val x = ControllerRig()
            x.link.healthy = true
            x.event(WsPlayback.IDLE, 0, item = "0")
            x.c.load(x.entry, x.items, 0, 0)
            x.c.playTile()
            x.work.drain()
            x.advance(300)
            x.meta(id)
            x.event(WsPlayback.PLAYING, 1_186, item = "item-2")
            assertEquals("$id", PlayPhase.BUFFERING, x.c.spec(x.now).phase)
            assertEquals("$id: the seed's place", 300L, x.c.spec(x.now).positionAt(x.now))
        }
        // our id, but from before the play went out (the previous episode's): no evidence of this play (qa-53d-code 5)
        val early = ControllerRig()
        early.link.healthy = true
        early.event(WsPlayback.IDLE, 0, item = "0")
        early.c.load(early.entry, early.items, 0, 0)
        early.c.playTile()
        early.meta(OUR_OBJECT_ID, at = early.now - 1)
        early.work.drain()
        early.advance(300)
        early.event(WsPlayback.PLAYING, 1_186, item = "item-2")
        assertEquals(PlayPhase.BUFFERING, early.c.spec(early.now).phase)
        // ours, but the speaker's item unchanged since the play went out: not the new item's event
        val same = ControllerRig()
        same.link.healthy = true
        same.event(WsPlayback.PLAYING, 400_000, item = "item-1")
        same.c.load(same.entry, same.items, 0, 0)
        same.c.playTile()
        same.work.drain()
        same.meta(OUR_OBJECT_ID)
        same.event(WsPlayback.PLAYING, 401_000, item = "item-1")
        assertEquals(PlayPhase.BUFFERING, same.c.spec(same.now).phase)
    }

    // -- design 53-b: grouping (§2.6-§2.9, §2.12) --

    private val kitchen = "RINCON_KITCHEN01400"
    private val bath = "RINCON_BATH01400"

    private fun room(uid: String, vol: Int) = FakeSpeaker(uid).apply { this.vol = vol }.also { r.others[uid] = it }

    /** The household for the migration probe: our room, Kjøkken and Bad, each alone; [carries] maps an ip to what it plays. */
    private class HouseProbe(val carries: Map<String, Pair<TransportState, String>>) : MigrationProbe {
        var looks = 0

        /** The candidates' ips in the order the probe asked them. */
        val asked = mutableListOf<String>()

        override fun refreshTopology(): SpeakerDoc {
            looks++
            return SpeakerDoc(
                players = mapOf(
                    "RINCON_KID01400" to CachedPlayer("10.0.0.10", name = "Barnerom"),
                    "RINCON_KITCHEN01400" to CachedPlayer("10.0.0.11", name = "Kjøkken"),
                    "RINCON_BATH01400" to CachedPlayer("10.0.0.12", name = "Bad"),
                ),
                groups = listOf(
                    CachedGroup("RINCON_BATH01400", listOf("RINCON_BATH01400")),
                    CachedGroup("RINCON_KITCHEN01400", listOf("RINCON_KITCHEN01400")),
                    CachedGroup("RINCON_KID01400", listOf("RINCON_KID01400")),
                ),
            )
        }

        override fun live(player: CachedPlayer): ProbeLive? {
            asked += player.ip
            return (carries[player.ip] ?: (TransportState.STOPPED to "")).let { ProbeLive(it.first, it.second) }
        }
    }

    /** Our stream found playing on this room at start (design 26a §4.7): adopted with zero commands. */
    private fun adopted() {
        r.speaker("0:07:11")
        val f = kotlinx.coroutines.runBlocking { r.transport.adoptLive(r.uid, Kind.URL, r.url(0), 1_500) { it.uri } }!!
        r.c.adopt(r.entry, r.items, 0, r.url(0), f)
    }

    @Test
    fun `d53b a room grouped in from outside is accepted and capped once only when louder - a start whose rows weren't loaded caps it when it shows`() {
        r.capPct = 40
        val k = room(kitchen, 80)
        val b = room(bath, 20)
        playing() // the rows not loaded at the start: its members were our room alone
        r.c.topology(listOf(r.uid, kitchen, bath))
        r.work.drain()
        assertEquals("brought down to the cap once", listOf("volume 40"), k.commands)
        assertTrue("a quieter room is left alone", b.commands.isEmpty())
        assertEquals("Q4: both accepted - outside the scope or not", setOf(kitchen, bath), r.c.accepted)
        assertEquals(listOf(kitchen, bath), joiners(setOf(r.uid), listOf(r.uid, kitchen, bath), r.uid))
        // the same topology again, a louder volume from the Sonos app since: never pulled down
        k.vol = 90
        r.c.topology(listOf(r.uid, kitchen, bath))
        r.work.drain()
        assertEquals(listOf("volume 40"), k.commands)
        // Kjøkken leaves and comes back: a new join, capped again
        r.c.topology(listOf(r.uid, bath))
        r.c.topology(listOf(r.uid, kitchen, bath))
        r.work.drain()
        assertEquals(listOf("volume 40", "volume 40"), k.commands)
    }

    @Test
    fun `d53b the rooms a start capped are known - never a joiner, never accepted`() {
        r.capPct = 40
        val k = room(kitchen, 80)
        r.membersOf = { listOf(r.uid, kitchen) }
        playing()
        assertEquals("the start's own cap (26a §5.3)", listOf("volume 40"), k.commands)
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain()
        assertEquals(1, k.commands.size)
        assertTrue(r.c.accepted.isEmpty())
    }

    @Test
    fun `d53b an adopt's baseline sends nothing and its members are accepted - a third room later is capped`() {
        r.capPct = 40
        val k = room(kitchen, 80)
        val b = room(bath, 90)
        adopted()
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain()
        assertTrue("adopt stays zero commands - volumes the household set are left alone", k.commands.isEmpty() && r.spk.commands.isEmpty())
        assertEquals(setOf(kitchen), r.c.accepted)
        r.c.topology(listOf(r.uid, kitchen, bath))
        r.work.drain()
        assertEquals(listOf("volume 40"), b.commands)
        assertTrue(k.commands.isEmpty())
    }

    @Test
    fun `d53b the label follows the household`() {
        r.c.relabel("Barnerom + Kjøkken")
        assertEquals("Barnerom + Kjøkken", r.c.name)
        r.c.relabel(null)
        assertEquals("an unknown label keeps the last", "Barnerom + Kjøkken", r.c.name)
    }

    @Test
    fun `d53b right after a group change the end probes first - a kept TrackURI never advances while our stream plays elsewhere`() {
        room(kitchen, 30)
        playing("0:23:59")
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain()
        // the kid holds Play on our room: its socket's groups show Kjøkken alone, coordinating - the follow's candidate
        r.advance(1_000)
        r.c.onSocket(SocketEvent.Groups("${r.uid}:1", r.uid, listOf(r.uid), listOf(WsGroup("${r.uid}:1", r.uid, listOf(r.uid)), WsGroup("$kitchen:4", kitchen, listOf(kitchen)))))
        assertEquals("the topology read again", 1, r.host.regroups)
        r.work.drain(afters = false) // the hint and the window reach the session through the actor
        val probe = HouseProbe(mapOf("10.0.0.11" to (TransportState.PLAYING to r.url(0))))
        r.probe = probe
        r.advance(1_500)
        r.speaker("0:24:13", transport = "STOPPED") // the old coordinator kept our TrackURI
        r.poll()
        assertEquals(1, probe.looks)
        assertEquals("the groups event's candidate Kjøkken asked first (Bad comes first in the household)", listOf("10.0.0.11"), probe.asked)
        assertEquals("followed to Kjøkken", kitchen, r.c.uid)
        assertEquals("no next episode here", 1, r.spk.commands.count { it == "seturi" })
        assertFalse(r.c.takeAuto())
    }

    @Test
    fun `d53b a group change's window - the end waits for the probe, advances when its last try misses or once the window closed`() {
        playing("0:23:59")
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain(afters = false)
        // no probe ran (none on this poll): the advance waits
        r.advance(2_000)
        r.speaker("0:24:13", transport = "STOPPED")
        r.poll()
        assertEquals(0, r.c.index)
        // the probe's tries, 1.5 s apart: the first two misses don't decide (the new coordinator may not show yet, QA 7)
        val probe = HouseProbe(emptyMap())
        r.probe = probe
        r.advance(2_000)
        r.poll()
        r.advance(SonosSession.MIGRATE_SPACING_MS)
        r.poll()
        assertEquals(2, probe.looks)
        assertEquals(0, r.c.index)
        // the last try misses: nobody carries our stream - the advance runs, gated as ever
        r.advance(SonosSession.MIGRATE_SPACING_MS)
        r.poll()
        assertEquals(3, probe.looks)
        assertEquals(1, r.c.index)
        assertEquals(r.url(1), r.host.played.last().second)
        // and with no probe at all, once the window closed
        val g = ControllerRig()
        g.start()
        g.speaker("0:23:59")
        g.poll()
        g.c.topology(listOf(g.uid, kitchen))
        g.work.drain(afters = false)
        g.advance(SonosController.SETTLE_MS)
        g.speaker("0:24:13", transport = "STOPPED")
        g.poll()
        assertEquals(1, g.c.index)
    }

    @Test
    fun `d53b − on our coordinator is BecomeCoordinatorOfStandaloneGroup in our actor, then the poll burst and the candidate`() {
        playing()
        val before = r.wakes
        var ok: Boolean? = null
        assertTrue("sent", r.c.leaveGroup(kitchen) { ok = it })
        r.work.drain(afters = false)
        assertEquals(true, ok)
        assertEquals("standalone", r.spk.commands.last())
        assertTrue("a poll at once", r.wakes > before)
        assertEquals("then +1.5 s and +3.5 s", listOf(SonosController.BURST_FIRST_MS, SonosController.BURST_SECOND_MS), r.work.afters.map { it.first }.filter { it >= 1_500L }.take(2))
        r.c.stop()
        r.work.drain()
        ok = null
        assertFalse("no session: refused, nothing sent", r.c.leaveGroup(kitchen) { ok = it })
        r.work.drain()
        assertNull("never a no-contact answer for a refusal (QA 11)", ok)
    }

    @Test
    fun `d53b the keys and the system's slider move every room of the group - the coordinator through the actor, the others off it`() {
        room(kitchen, 35)
        playing()
        r.volumes.held[kitchen] = 35
        r.c.topology(listOf(r.uid, kitchen)) // the members change: their volumes read
        assertEquals(listOf(listOf(r.uid, kitchen)), r.volumes.reads)
        assertEquals("the mean of 30 and 35", 33, r.c.deviceVolume())
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("volume 33", r.spk.commands.last())
        assertEquals(kitchen to 38, r.volumes.sets.last())
        r.c.setDeviceVolume(50) // the system's slider: the new mean (36 -> 50), the same delta for both
        r.work.drain()
        assertEquals("volume 47", r.spk.commands.last())
        assertEquals(kitchen to 52, r.volumes.sets.last())
        // a member's own slider touches only it
        val sent = r.spk.commands.size
        r.c.setRoomVolume(kitchen, 20)
        r.work.drain()
        assertEquals(kitchen to 20, r.volumes.sets.last())
        assertEquals(sent, r.spk.commands.size)
        assertEquals(mapOf(r.uid to 47, kitchen to 20), r.c.roomVolumes())
    }

    @Test
    fun `d53b Begge - every room from the drag's base, each clamped to the cap, dragging back restores the balance`() {
        room(kitchen, 35)
        playing()
        r.c.setVolume(55)
        r.work.drain()
        r.volumes.held[kitchen] = 35
        r.c.topology(listOf(r.uid, kitchen))
        assertEquals(45, r.c.groupVolume())
        r.capPct = 60
        r.c.setGroupVolume(55, drag = 1)
        r.work.drain()
        assertEquals(mapOf(r.uid to 60, kitchen to 45), r.c.roomVolumes())
        r.c.setGroupVolume(45, drag = 1)
        r.work.drain()
        assertEquals("the drag's base: the balance back", mapOf(r.uid to 55, kitchen to 35), r.c.roomVolumes())
        // not ours to drive: nothing set
        r.c.stop()
        r.work.drain()
        val sets = r.volumes.sets.size
        r.c.setGroupVolume(80, drag = 2)
        r.c.setRoomVolume(kitchen, 80)
        assertEquals(sets, r.volumes.sets.size)
    }

    @Test
    fun `d53b a cap lowered pulls each room whose own last set by us is above it down - a louder volume set elsewhere stays`() {
        room(kitchen, 35)
        room(bath, 80)
        playing()
        r.volumes.held[kitchen] = 35
        r.volumes.held[bath] = 80 // the Sonos app's
        r.c.topology(listOf(r.uid, kitchen, bath))
        r.work.drain()
        r.c.setVolume(50)
        r.c.setRoomVolume(kitchen, 55)
        r.work.drain()
        r.capPct = 45
        r.c.capChanged()
        r.work.drain()
        assertEquals("volume 45", r.spk.commands.last())
        assertEquals(kitchen to 45, r.volumes.sets.last())
        assertFalse("never fights an external change", r.volumes.sets.any { it.first == bath })
        assertTrue(r.others.getValue(bath).commands.isEmpty())
        // a room that left our group with our own set above the next cap is no longer ours to pull down (M15)
        r.c.setRoomVolume(kitchen, 44)
        r.capPct = null
        r.c.setRoomVolume(kitchen, 70)
        r.c.topology(listOf(r.uid, bath))
        val sets = r.volumes.sets.size
        r.capPct = 30
        r.c.capChanged()
        r.work.drain()
        assertEquals(sets, r.volumes.sets.size)
        assertEquals("our coordinator follows", "volume 30", r.spk.commands.last())
    }

    // -- design 53-b fix round (qa-53b-code.md) --

    @Test
    fun `d53b QA 1 - a room grouped in while nothing of ours plays is no joiner - neither accepted nor capped, the next start caps it`() {
        r.capPct = 40
        val k = room(kitchen, 80)
        playing()
        r.c.stop()
        r.work.drain()
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain()
        assertTrue("the scope judges it as before Q4's exception (M7)", r.c.accepted.isEmpty())
        assertTrue(k.commands.isEmpty())
        // the next start's members cap it with the rest of the row
        r.membersOf = { listOf(r.uid, kitchen) }
        r.c.playTile()
        r.work.drain()
        assertEquals("hushed with the row (AM-129), capped inside the hush", listOf("mute true", "volume 40", "mute false"), k.commands)
        assertTrue(r.c.accepted.isEmpty())
        // ... while a session plays, a joiner is accepted (Q4) and capped
        val b = room(bath, 90)
        r.c.topology(listOf(r.uid, kitchen, bath))
        r.work.drain()
        assertEquals(setOf(bath), r.c.accepted)
        assertEquals(listOf("volume 40"), b.commands)
    }

    @Test
    fun `d53b QA 2 and 8 - a follow keeps the group's rooms known and accepted as they were - a louder new room is capped after it`() {
        r.capPct = 40
        room(kitchen, 30)
        val b = room(bath, 30)
        r.membersOf = { listOf(r.uid, kitchen, bath) } // the app put them there: known, not accepted
        playing()
        b.vol = 80 // turned up in the Sonos app since: never pulled down
        r.c.topology(listOf(r.uid, kitchen, bath))
        // the kid takes our room out by hold-Play: the topology shows it alone before the follow lands
        r.c.topology(listOf(r.uid))
        val regroups = r.host.regroups
        r.c.onPoll(Tick.Next(5_000), hinted(uri = r.url(0)))
        r.work.drain()
        assertEquals(kitchen, r.c.uid)
        assertTrue("the follow asks for a fresh topology", r.host.regroups > regroups)
        r.c.topology(listOf(kitchen, bath)) // the fresh read, equal to the rows
        r.work.drain()
        assertTrue("nothing sent at a follow", b.commands.isEmpty())
        assertTrue("rooms the app put there stay judged by the scope", r.c.accepted.isEmpty())
        // a room the kids add afterwards is a joiner: accepted and capped
        val loft = room("RINCON_LOFT01400", 90)
        r.c.topology(listOf(kitchen, bath, loft.uid))
        r.work.drain()
        assertEquals(listOf("volume 40"), loft.commands)
        assertEquals(setOf(loft.uid), r.c.accepted)
    }

    @Test
    fun `d53b QA 2 - an adopt's baseline is the first fresh topology after it, asked for by the adopt`() {
        r.capPct = 40
        val k = room(kitchen, 80)
        adopted()
        assertEquals(1, r.host.regroups)
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain()
        assertTrue(k.commands.isEmpty())
        assertEquals(setOf(kitchen), r.c.accepted)
    }

    @Test
    fun `d53b QA 13 - a topology between our join and its landing never makes our own room a joiner`() {
        r.capPct = 40
        val k = room(kitchen, 80)
        playing()
        r.c.joining(kitchen)
        r.c.topology(listOf(r.uid)) // read before Kjøkken's join landed
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain()
        assertTrue(k.commands.isEmpty())
        assertTrue(r.c.accepted.isEmpty())
        assertFalse(r.host.logs.any { it.contains("from outside") })
        // after the job, a room that left is forgotten: joining again from outside is a new join
        r.c.joinDone(listOf(kitchen))
        r.c.topology(listOf(r.uid))
        r.c.topology(listOf(r.uid, kitchen))
        r.work.drain()
        assertEquals(listOf("volume 40"), k.commands)
    }

    @Test
    fun `d53b M13 - an accepted room that left stays accepted for the grace, then it is no longer`() {
        playing()
        r.c.topology(listOf(r.uid, kitchen))
        assertEquals(setOf(kitchen), r.c.accepted)
        r.c.topology(listOf(r.uid))
        assertEquals("our stream may follow it", setOf(kitchen), r.c.accepted)
        r.advance(SonosController.ACCEPTED_GRACE_MS)
        r.c.topology(listOf(r.uid))
        assertTrue(r.c.accepted.isEmpty())
    }

    @Test
    fun `d53b QA 3 - a raise never sends a stale read back above the cap, an older read never replaces a newer set, a newer one does`() {
        r.capPct = 40
        room(kitchen, 80)
        r.membersOf = { listOf(r.uid, kitchen) }
        playing() // the start capped Kjøkken to 40
        r.volumes.held[kitchen] = 80 // a read from before that cap
        r.c.topology(listOf(r.uid, kitchen))
        r.c.adjustVolume(3)
        r.work.drain()
        assertFalse("never above the cap", r.volumes.sets.any { it.second > 40 })
        // a read started before our own set answers late: it never replaces the set (M14's area)
        r.volumes.held[kitchen] = 35
        r.volumes.deferred = true
        r.c.readVolumes()
        r.c.setRoomVolume(kitchen, 20)
        r.volumes.answer()
        assertEquals(20, r.c.roomVolumes()[kitchen])
        // a read after it that differs (the Sonos app turned it up) replaces our set once its hold is over (design 152
        // §5.3: within it, a value is a step on its way) - and is never pulled down
        r.advance(me.vibb.music.logic.VOLUME_HOLD_MS)
        r.volumes.held[kitchen] = 30
        r.c.readVolumes()
        r.volumes.answer()
        assertEquals(30, r.c.roomVolumes()[kitchen])
        val sets = r.volumes.sets.size
        r.capPct = 25
        r.c.capChanged()
        r.work.drain()
        assertEquals("not ours any more (M14)", sets, r.volumes.sets.size)
    }

    @Test
    fun `d53b QA 4 - a member that can't be read never disables the group's keys or Begge - the known rooms move`() {
        room(kitchen, 35)
        playing()
        r.volumes.held[kitchen] = 35 // Bad switched off: no answer
        r.c.topology(listOf(r.uid, kitchen, bath))
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("volume 33", r.spk.commands.last())
        assertEquals(kitchen to 38, r.volumes.sets.last())
        val reads = r.volumes.reads.size
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("not asked again before every press", reads, r.volumes.reads.size)
        assertEquals(kitchen to 41, r.volumes.sets.last())
        assertEquals("Begge from the known rooms (36, 41)", 39, r.c.groupVolume())
        r.c.setGroupVolume(48, drag = 7)
        r.work.drain()
        assertEquals(mapOf(r.uid to 45, kitchen to 50), r.c.roomVolumes())
    }

    @Test
    fun `d53b QA 6 - the system's slider on a group moves from its slide's base like Begge - sliding back restores the balance`() {
        room(kitchen, 35)
        playing()
        r.c.setVolume(55)
        r.work.drain()
        r.volumes.held[kitchen] = 35
        r.c.topology(listOf(r.uid, kitchen))
        r.capPct = 60
        r.advance(2_000)
        r.c.setDeviceVolume(60)
        r.work.drain()
        assertEquals(mapOf(r.uid to 60, kitchen to 50), r.c.roomVolumes())
        r.advance(200)
        r.c.setDeviceVolume(45)
        r.work.drain()
        assertEquals(mapOf(r.uid to 55, kitchen to 35), r.c.roomVolumes())
    }

    // -- music round r13: the connecting line (qa-music-r13-code Q-2) --

    /** What the renderer's flush reads: the spec shown (the held playWhenReady), then the line. */
    private fun ControllerRig.line(): Boolean {
        c.shown(c.spec(now))
        return c.connecting(now)
    }

    @Test
    fun `r13 the connecting line - from the play until the room reports PLAYING, never after`() {
        assertFalse("no session yet", r.line())
        r.start(drain = false)
        assertTrue("the play queued for the actor", r.line())
        r.work.drain()
        assertTrue("answered, settling until a poll sees our stream", r.line())
        r.advance(1_000)
        r.speaker("0:00:01")
        r.poll()
        assertFalse("the landing poll reads PLAYING: the usual times", r.line())
    }

    @Test
    fun `r13 the connecting line - the speaker's TRANSITIONING of our stream keeps it, within 8 s of the answer only`() {
        r.start()
        assertTrue(r.line())
        r.advance(1_000)
        r.speaker("0:00:00", "TRANSITIONING")
        r.poll()
        assertTrue("landed, the speaker still buffering our stream", r.line())
        r.advance(SonosController.SETTLE_MS)
        assertFalse("no hand-over 8 s after the answer: a rebuffer isn't one", r.line())
    }

    @Test
    fun `r13 the connecting line - the early hint, a failed or dropped play and a pause end it`() {
        // the early hint: our DIDL's id and the new item's PLAYING on the socket - READY before UPnP
        val hint = ControllerRig()
        hint.link.healthy = true
        hint.event(WsPlayback.IDLE, 0, item = "0")
        hint.c.load(hint.entry, hint.items, 0, 0)
        hint.c.playTile()
        hint.work.drain()
        hint.advance(300)
        hint.meta(OUR_OBJECT_ID)
        hint.event(WsPlayback.PLAYING, 1_186, item = "item-2")
        assertFalse("the early hint", hint.line())
        // a failed start
        val failed = ControllerRig()
        failed.spk.failOn = mapOf("seturi" to { UpnpFault(714, null) })
        failed.start()
        assertFalse("a failed start", failed.line())
        // a failed step while the snapshot still reads our stream TRANSITIONING within 8 s of the earlier answer
        r.start()
        assertTrue(r.line())
        r.advance(1_000)
        r.speaker("0:00:00", "TRANSITIONING")
        r.poll()
        assertTrue(r.line())
        r.work.failNext = SpeakerUnreachable("burp")
        r.c.stepTo(1, 0)
        r.work.drain()
        assertFalse("a failed step ends it: the earlier answer doesn't keep it", r.line())
        // a play its token dropped (playing stopped being allowed while it queued)
        val dropped = ControllerRig()
        dropped.c.load(dropped.entry, dropped.items, 0, 0)
        dropped.c.playTile()
        dropped.allowed = false
        dropped.work.drain()
        assertTrue("nothing went out", dropped.spk.commands.isEmpty())
        assertFalse("a dropped play", dropped.line())
        // a pause pressed while the play settles
        val paused = ControllerRig()
        paused.start(drain = false)
        paused.c.pause()
        paused.work.drain()
        assertFalse("paused while it settles", paused.line())
    }

    // -- design 152 §5: the volume pushed by the speaker, one verdict by time --

    private val hold = me.vibb.music.logic.VOLUME_HOLD_MS

    private fun outsideLogs() = r.host.logs.filter { "changed outside the app" in it }

    @Test
    fun `d152 own 36 - an event of 33 within the hold is in between, 36 confirms it, nothing is an outside change`() {
        playing()
        r.c.setVolume(36)
        r.work.drain()
        r.advance(500)
        r.volume(33)
        assertEquals("a step on its way: the slider stays on ours", 36, r.c.deviceVolume())
        r.advance(500)
        r.volume(36)
        r.advance(hold * 2)
        r.work.drain()
        assertEquals(36, r.c.deviceVolume())
        assertTrue(outsideLogs().isEmpty())
    }

    @Test
    fun `d152 after the hold an event of 15 is the room's - the next plus sends 18 and the slider shows 15`() {
        playing()
        r.c.setVolume(36)
        r.work.drain()
        r.advance(hold)
        r.volume(15)
        assertEquals(15, r.c.deviceVolume())
        assertEquals(listOf("sonos: the room's volume changed outside the app (36 -> 15)"), outsideLogs())
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("volume 18", r.spk.commands.last())
        assertEquals(18, r.c.deviceVolume())
    }

    @Test
    fun `d152 QA M2 a press queued behind a 4 s actor job is ours from when it went out - its steps and its event confirm it`() {
        playing()
        r.c.setVolume(36) // the actor busy: not sent yet
        r.advance(4_000)
        assertEquals("a press on its way is the base", 36, r.c.deviceVolume())
        r.work.drain() // it goes out now
        r.advance(50)
        r.volume(33) // within the hold of when it went out (4 s after the press)
        assertEquals(36, r.c.deviceVolume())
        r.advance(50)
        r.volume(36)
        r.advance(hold * 2)
        assertEquals(36, r.c.deviceVolume())
        assertTrue("never an outside change", outsideLogs().isEmpty())
    }

    @Test
    fun `d152 QA M2 the start's cap is ours inside the play job - its event before the result reaches main confirms it`() {
        r.capPct = 40
        r.spk.vol = 70
        r.work.holdResults = true
        r.c.load(r.entry, r.items, 0, 0)
        r.c.playTile()
        r.work.drain()
        assertEquals(listOf("volume 40", "seturi", "play"), r.spk.commands)
        r.advance(hold + 1_000)
        r.volume(40) // the play's result still on its way to main
        r.work.deliver()
        assertTrue(outsideLogs().isEmpty())
        assertEquals(40, r.c.deviceVolume())
        assertEquals(40, r.c.volOpt)
    }

    @Test
    fun `d152 an outside change inside the hold (15 during our 36) is taken at the hold's end`() {
        playing()
        r.c.setVolume(36)
        r.work.drain()
        r.advance(500)
        r.volume(15)
        assertEquals("in the hold: ours", 36, r.c.deviceVolume())
        r.advance(hold)
        r.work.drain() // the hold's timer
        assertEquals("never lost", 15, r.c.deviceVolume())
        assertEquals(1, outsideLogs().size)
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("volume 18", r.spk.commands.last())
    }

    @Test
    fun `d152 QA M3 with the socket down the aux read newer than our set is the base`() {
        playing()
        r.c.setVolume(40)
        r.work.drain()
        r.advance(61_000)
        // the 60 s aux read: the parent turned the room down in the Sonos app
        r.c.onPoll(Tick.Next(5_000), r.session.snapshot.copy(measuredAt = r.now, relS = 497.0, volume = 15, volumeAt = r.now, volumeSeen = 15))
        assertEquals(15, r.c.deviceVolume())
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("never 43", "volume 18", r.spk.commands.last())
    }

    @Test
    fun `d152 the cap - an outside 80 over 60 is never pulled down, our own raise over an override's cap is when it ends`() {
        playing()
        r.c.setVolume(70) // the override: no cap in force
        r.work.drain()
        r.advance(hold)
        r.volume(80) // the speaker's own buttons
        r.capPct = 60
        r.c.capChanged()
        r.work.drain()
        assertEquals("never fights an outside change", 1, r.spk.commands.count { it.startsWith("volume") })

        val o = ControllerRig()
        o.start()
        o.speaker("0:07:11")
        o.poll()
        o.c.setVolume(75)
        o.work.drain()
        o.advance(500)
        o.volume(75) // confirmed: still ours
        o.advance(hold * 3)
        o.capPct = 60
        o.c.capChanged()
        o.work.drain()
        assertEquals("our own raise follows the cap down", "volume 60", o.spk.commands.last())
    }

    @Test
    fun `d152 with the volume push live a key press sends no GetVolume, without it a stale room reads first`() {
        playing()
        r.advance(61_000)
        r.link.volumeSubscribed = setOf(r.uid)
        val reads = r.spk.log.count { it == "getvolume" }
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals(reads, r.spk.log.count { it == "getvolume" })
        assertEquals("volume 33", r.spk.commands.last())
        r.advance(61_000)
        r.link.volumeSubscribed = emptySet()
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals(reads + 1, r.spk.log.count { it == "getvolume" })
    }

    @Test
    fun `d152 QA L5 an outside change on our coordinator while grouped reads the members - none with the group's volume pushed`() {
        room(kitchen, 35)
        playing()
        r.volumes.held[kitchen] = 35
        r.c.topology(listOf(r.uid, kitchen))
        assertEquals(1, r.volumes.reads.size)
        r.advance(hold)
        r.volumes.held[kitchen] = 12 // the Sonos app's group slider moved both rooms
        r.volume(10)
        assertEquals("the members' bases go and they are read", listOf(kitchen), r.volumes.reads.last())
        assertEquals(12, r.c.roomVolumes()[kitchen])
        r.c.adjustVolume(3)
        r.work.drain()
        assertEquals("no second read", 2, r.volumes.reads.size)
        assertEquals("volume 13", r.spk.commands.last())
        assertEquals(kitchen to 15, r.volumes.sets.last())

        // code QA L3, the owner's measurement: a change on the coordinator alone leaves the members as they were, and
        // the group's pushed value tells a member's change - so with it the members are left alone
        val g = ControllerRig()
        g.others[kitchen] = FakeSpeaker(kitchen).apply { vol = 35 }
        g.start()
        g.speaker("0:07:11")
        g.poll()
        g.volumes.held[kitchen] = 35
        g.c.topology(listOf(g.uid, kitchen))
        g.link.groupVolumeSubscribed = true
        g.advance(hold)
        g.volume(10)
        assertEquals("no read", 1, g.volumes.reads.size)
        assertEquals(35, g.c.roomVolumes()[kitchen])
    }

    @Test
    fun `d152 §5_4 the group's volume off the mean we know reads the members once per burst - equal or in our hold never`() {
        room(kitchen, 35)
        playing()
        r.volumes.held[kitchen] = 35
        r.c.topology(listOf(r.uid, kitchen))
        val reads = r.volumes.reads.size
        r.groupVolume(33) // the mean of 30 and 35
        r.groupVolume(32)
        r.work.drain()
        assertEquals("equal (Sonos' rounding either way): no read", reads, r.volumes.reads.size)
        r.volumes.held[kitchen] = 15
        r.groupVolume(25)
        r.groupVolume(23)
        r.groupVolume(22) // a member's slider in the Sonos app: a burst
        r.work.drain()
        assertEquals("one read of the members", listOf(listOf(kitchen)), r.volumes.reads.drop(reads))
        assertEquals(15, r.c.roomVolumes()[kitchen])
        // our own set's hold: the group's value on its way says nothing
        r.c.setRoomVolume(kitchen, 25)
        r.groupVolume(20)
        r.work.drain()
        assertEquals(reads + 1, r.volumes.reads.size)
    }

    @Test
    fun `d152 code QA L2 a group value that came during our own hold is looked at once when the hold ends`() {
        room(kitchen, 35)
        playing()
        r.volumes.held[kitchen] = 35
        r.c.topology(listOf(r.uid, kitchen))
        val reads = r.volumes.reads.size
        r.c.setRoomVolume(kitchen, 25) // our own set: its hold is open
        r.volumes.held[kitchen] = 10 // meanwhile turned down in the Sonos app
        r.groupVolume(20)
        r.work.drain(afters = false)
        assertEquals("not in the hold", reads, r.volumes.reads.size)
        r.advance(hold)
        r.work.drain()
        assertEquals("looked at again at the hold's end: one read", reads + 1, r.volumes.reads.size)
        assertEquals(10, r.c.roomVolumes()[kitchen])
    }

    @Test
    fun `d152 AM-122 a start the room never answered is told apart from one the speaker refused`() {
        r.spk.failOn = mapOf("seturi" to { SpeakerUnreachable("ConnectException", java.net.ConnectException("refused")) })
        r.start()
        assertTrue(me.vibb.music.logic.roomUnreachable(r.c.takeLost()!!))
        val h = ControllerRig()
        h.spk.failOn = mapOf("seturi" to { SpeakerUnreachable("SetAVTransportURI: HTTP 500") })
        h.start()
        assertFalse("it answered: today's words", me.vibb.music.logic.roomUnreachable(h.c.takeLost()!!))
    }
}
