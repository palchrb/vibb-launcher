package me.vibb.music.sonos

import kotlinx.coroutines.runBlocking
import me.vibb.music.logic.QueueRead
import me.vibb.music.logic.Repeat
import me.vibb.music.model.PlayItem
import me.vibb.music.model.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 54 round 54-a2: Spotify on a room through the speaker's own queue - the controller's share path (§2.2-§2.11,
 * R2), the look's verdict under a queue marker (QA-2, QA-4), the speaker's sleep timer to the edge, the park's retry.
 * vibb's `tests/sonos_spotify_queue.py` cases where they apply (MIT License, Copyright (c) 2026 palchrb).
 */
class SonosShareTest {
    private val a = "1FakeTrackA00000000001"
    private val c = "1FakeTrackC00000000003"
    private val d = "1FakeTrackD00000000004"
    private val target = "spotify:playlist:0FakePlaylistKveld0001"
    private val spEntry = SonosFakes.entry(id = 9, source = Source.SPOTIFY, target = target, name = "Kveldsmusikk")
    private fun track(key: String) = PlayItem(9, key, "Sang — Artist", null, false, 180_000)
    private val keys = listOf(a, c, d)
    private val spItems = keys.map(::track)

    private fun rig(queue: List<String> = keys) = ControllerRig().apply { spk.shareTracks = queue.map { FakeSpeaker.qTrack(it) } }

    private fun ControllerRig.startShare(index: Int = 0, startMs: Long = 0, list: List<PlayItem> = spItems) {
        c.load(spEntry, list, index, startMs, listed = keys)
        c.playTile()
        work.drain()
    }

    /** The speaker plays queue [position] ([id]) at [rel]. */
    private fun ControllerRig.at(position: Int, id: String, rel: String, transport: String = "PLAYING") {
        spk.position = PositionInfo(position.toString(), FakeSpeaker.qTrack(id), rel, "0:03:00", "<DIDL-Lite><item><dc:title>Ekstra</dc:title><dc:creator>Noen</dc:creator></item></DIDL-Lite>")
        spk.transport = transport
    }

    private fun count(r: ControllerRig, what: String) = r.spk.log.count { it.startsWith(what) }

    @Test
    fun `a transfer adds the link once, lands on its position and track, and a step is one jump - never an add (vibb 1, 3)`() {
        val r = rig()
        r.startShare(index = 1)
        assertEquals(1, count(r, "addqueue 2311"))
        assertTrue("NORMAL first (§2.7)", r.spk.log.contains("playmode NORMAL"))
        assertTrue("the start's position", r.spk.log.contains("seektrack 2"))
        assertEquals(queueUri(r.uid), r.host.played.last().second)
        assertEquals(target, r.host.shared.last().first)
        r.at(2, c, "0:00:01")
        r.poll()
        assertTrue(r.c.showsPlaying(r.now))
        r.c.stepTo(2, 0)
        r.work.drain()
        assertEquals("a step is a jump in the speaker's queue", 1, count(r, "addqueue"))
        assertTrue(r.spk.log.contains("seektrack 3"))
        assertEquals(2, r.c.index)
    }

    @Test
    fun `the speaker's own advance is followed as natural - done, no correction - and a press as pressed (§2_5)`() {
        val r = rig()
        r.startShare(index = 0)
        r.at(1, a, "0:02:58")
        r.poll()
        r.c.takeAuto()
        r.advance(2_500)
        r.at(2, c, "0:00:00")
        r.poll()
        assertEquals(1, r.c.index)
        assertTrue("the finished track is marked done", r.c.takeAuto())
        assertEquals("our next follows: nothing sent", 1, count(r, "seektrack"))
        r.advance(30_000)
        r.at(3, d, "0:00:02")
        r.poll()
        assertEquals(2, r.c.index)
        assertFalse("the speaker's button: no done mark", r.c.takeAuto())
        assertEquals("never corrected", 1, count(r, "seektrack"))
    }

    @Test
    fun `a natural boundary off our order is corrected after the mode read, a mode we didn't set is followed (§2_6, 54-5)`() {
        val r = rig()
        // our order: A, D, C (a flip or shuffle); the speaker's queue: A, C, D
        r.startShare(index = 0, list = listOf(track(a), track(d), track(c)))
        r.at(1, a, "0:02:58")
        r.poll()
        r.advance(2_500)
        r.at(2, c, "0:00:00")
        r.poll()
        assertTrue("GetTransportSettings without a socket", r.spk.log.contains("getplaymode"))
        assertTrue("our next (D) at position 3", r.spk.log.contains("seektrack 3"))
        assertEquals(1, r.c.index)

        val shuffled = rig()
        shuffled.startShare(index = 0, list = listOf(track(a), track(d), track(c)))
        shuffled.spk.playModeValue = "SHUFFLE_NOREPEAT"
        shuffled.at(1, a, "0:02:58")
        shuffled.poll()
        shuffled.advance(2_500)
        shuffled.at(2, c, "0:00:00")
        shuffled.poll()
        assertEquals("a shuffle from the Sonos app is followed", 1, count(shuffled, "seektrack"))
        assertEquals(2, shuffled.c.index)
    }

    @Test
    fun `the belt pauses once per track while playing isn't allowed (§2_9, 54-2)`() {
        val r = rig()
        r.startShare()
        r.at(1, a, "0:00:10")
        r.poll()
        r.allowed = false
        r.advance(5_000)
        r.at(1, a, "0:00:15")
        r.poll()
        r.advance(5_000)
        r.at(1, a, "0:00:20")
        r.poll()
        assertEquals("one Pause", 1, r.spk.commands.count { it == "pause" })
    }

    @Test
    fun `the park stops and clears an unlisted track of our queue - ours by the prefix (54-1)`() {
        val x = "1FakeTrackX00000000009"
        val r = rig(queue = keys + x)
        r.startShare()
        r.at(1, a, "0:00:10")
        r.poll()
        r.advance(60_000)
        r.at(4, x, "0:00:10")
        r.poll()
        assertNotNull("the unmapped look", r.c.unmappedShown)
        assertEquals("design 151 §3 B: the index on our item before the row", 2, r.c.index)
        val writes = r.store.writes.size
        r.advance(5_000)
        r.poll()
        assertEquals("an unmapped track writes no bookmark", writes, r.store.writes.size)
        var done = false
        r.c.handOff(park = true) { done = true }
        r.work.drain()
        assertTrue(done)
        assertTrue(r.spk.commands.contains("stop"))
        assertTrue("the queue cleared", r.spk.log.contains("clearqueue"))
        assertFalse(r.c.parkNoAnswer)
    }

    // -- design 151 §3 B: steps from a row our list doesn't name --

    private val e = "1FakeTrackE00000000005"
    private val x = "1FakeTrackX00000000009"
    private val four = listOf(a, c, d, e)

    /** Our listing A C D E on a queue A C X D E (X: an episode, a track the server's account can't play), on X now. */
    private fun onUnlisted(): ControllerRig {
        val r = rig(queue = listOf(a, c, x, d, e))
        r.c.load(spEntry, four.map(::track), 0, 0, listed = four)
        r.c.playTile()
        r.work.drain()
        r.at(1, a, "0:00:10")
        r.poll()
        r.advance(60_000)
        r.at(3, x, "0:00:05")
        r.poll()
        return r
    }

    @Test
    fun `d151 on an unlisted row the index sits before it, next and previous go from the row, nothing is written`() {
        val r = onUnlisted()
        assertNotNull("the unmapped look", r.c.unmappedShown)
        assertTrue(r.c.unmappedNow)
        assertEquals("C, the item before the row", 1, r.c.index)
        val writes = r.store.writes.size
        r.advance(5_000)
        r.poll()
        assertEquals("no bookmark, no done mark", writes, r.store.writes.size)
        assertEquals("previous: the item before the row", 1, r.c.stepFrom(forward = false))
        assertEquals("next: the first after it, never index + 1 by luck alone", 2, r.c.stepFrom(forward = true))
        val reads = r.spk.log.count { it == "getposition" }
        r.c.stepTo(2, 0)
        r.work.drain()
        assertEquals("one GetPositionInfo in the step's job", reads + 1, r.spk.log.count { it == "getposition" })
        assertEquals("the speaker still on the row: the step as asked", "seektrack 4", r.spk.log.last { it.startsWith("seektrack") })
        assertEquals(2, r.c.index)
        assertFalse(r.c.unmappedNow)
    }

    @Test
    fun `d151 the speaker moved on before the step's job - never a song twice, never a song skipped unheard`() {
        // Sonos skipped the dead row by itself and just started D, the step's own target: nothing is sent
        val r = onUnlisted()
        assertEquals(2, r.c.stepFrom(forward = true))
        r.c.stepTo(2, 0)
        r.at(4, d, "0:00:01")
        r.work.drain()
        assertEquals("no jump: D plays on from where it is", listOf("seektrack 1"), r.spk.log.filter { it.startsWith("seektrack") })
        assertEquals(2, r.c.index)
        r.poll()
        assertEquals("landed on D", 2, r.c.index)
        assertNull(r.c.unmappedShown)
        assertEquals("a press from the list again counts from the index", null, r.c.stepFrom(forward = true))

        // ... and on D for a while already (the screen was behind): the next goes on from D, D never again
        val w = onUnlisted()
        w.c.stepFrom(forward = true)
        w.c.stepTo(2, 0)
        w.at(4, d, "0:00:20")
        w.work.drain()
        val jumps = w.spk.log.filter { it.startsWith("seektrack") }
        assertEquals("E, the next after where the speaker is", listOf("seektrack 1", "seektrack 5"), jumps)
        assertEquals("the landing corrects the index", 3, w.c.index)

        // the Track read fails: the step as asked
        val f = onUnlisted()
        f.c.stepFrom(forward = true)
        f.c.stepTo(2, 0)
        f.spk.failOn = mapOf("getposition" to { SpeakerUnreachable("no answer") })
        f.work.drain()
        assertEquals("seektrack 4", f.spk.log.last { it.startsWith("seektrack") })
        assertEquals(2, f.c.index)
        // a pick (not a next or previous) reads nothing more: it is the kid's own choice
        val s = onUnlisted()
        val reads = s.spk.log.count { it == "getposition" }
        s.c.stepTo(1, 0)
        s.work.drain()
        assertEquals(reads, s.spk.log.count { it == "getposition" })
        assertEquals("seektrack 2", s.spk.log.last { it.startsWith("seektrack") })
    }

    @Test
    fun `the speaker refusing the link is a lost start that asks a grown-up (§2_13)`() {
        val r = rig()
        r.spk.addFaults = mapOf(2311 to { UpnpFault(800, "refused") }, 3079 to { UpnpFault(800, "refused") })
        r.startShare()
        assertTrue(r.c.takeLost() is ShareRefused)
        assertFalse(r.spk.log.any { it.startsWith("seektrack") })
    }

    @Test
    fun `QA-7 a start near a track's end lands on the next track the map names, then follows it as natural`() {
        val r = rig()
        r.startShare(index = 0, startMs = 179_000)
        r.c.takeAuto()
        // the first poll after the answer already reads the next position
        r.advance(1_500)
        r.at(2, c, "0:00:01")
        r.poll()
        assertEquals(1, r.c.index)
        assertTrue(r.c.takeAuto())
        assertEquals(1, count(r, "addqueue"))
    }

    @Test
    fun `an untrusted map makes the next press a transfer (vibb 5)`() {
        val r = rig()
        r.startShare()
        r.at(1, a, "0:00:10")
        r.poll()
        // the Sonos app edited the queue: position 2 plays A again, our map says C
        r.advance(60_000)
        r.at(2, a, "0:00:05")
        r.poll()
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals("the heal is a fresh transfer", 2, count(r, "addqueue"))
    }

    @Test
    fun `a pick of an item the queue doesn't hold is refused and nothing changes (§2_3)`() {
        val r = rig(queue = listOf(a, c))
        r.startShare()
        r.at(1, a, "0:00:10")
        r.poll()
        val sent = r.spk.commands.size
        r.c.load(spEntry, spItems, 2, 0, listed = keys)
        r.c.playTile()
        r.work.drain()
        assertTrue(r.c.takeRefused() is NotInQueue)
        assertEquals(sent, r.spk.commands.size)
    }

    @Test
    fun `adopt sends no transport command, reads the map and takes the index from Track (§2_9, vibb adopt)`() {
        val r = rig()
        r.spk.queue += keys.map { FakeSpeaker.qTrack(it) }
        r.at(2, c, "0:01:00")
        val live = runBlocking { r.transport.adoptLive(r.uid, Kind.SPOTIFY_SHARELINK, queueUri(r.uid), 1_500) { queueUri(r.uid) } }!!
        assertTrue(live.ours)
        // adoptIndex's first guess is wrong on purpose: Track says position 2
        r.c.adopt(spEntry, spItems, 0, queueUri(r.uid), live, listed = keys)
        r.work.drain()
        assertTrue("zero transport commands", r.spk.commands.isEmpty())
        assertTrue("the map read", r.spk.log.any { it.startsWith("getbrowse") })
        assertEquals(1, r.c.index)
        assertEquals(Kind.SPOTIFY_SHARELINK, r.session.kind)
    }

    @Test
    fun `the speaker's sleep timer runs to the edge at the transfer and is re-set at a boundary only past 30 s (§2_9 item 4)`() {
        val r = rig()
        r.suspendAtMs = r.wallMs + 180_000
        r.startShare()
        assertTrue(r.spk.log.contains("sleeptimer 0:03:00"))
        r.at(1, a, "0:02:58")
        r.poll()
        r.advance(2_500)
        r.wallMs += 2_500
        r.at(2, c, "0:00:00")
        r.poll()
        assertEquals("within 30 s: nothing sent", 1, count(r, "sleeptimer"))
        r.suspendAtMs += 600_000
        r.c.edgeChanged()
        r.work.drain()
        assertEquals("the edge moved: set again", 2, count(r, "sleeptimer"))
        r.suspendAtMs = 0
        r.spk.sleepRemaining = "0:12:30"
        r.c.edgeChanged()
        r.work.drain()
        assertTrue("no edge: our own cleared", r.spk.log.contains("sleeptimer "))
    }

    @Test
    fun `repeat all past our last item with a queue going on wraps to our first by a jump (§2_7, 54-8)`() {
        val x = "1FakeTrackX00000000009"
        val r = rig(queue = keys + x)
        r.c.repeat = Repeat.ALL
        r.startShare(index = 2)
        r.at(3, d, "0:02:59")
        r.poll()
        assertTrue("the at-end timer armed", r.work.delays.any { it in 0..600 })
        assertTrue("our first item at position 1", r.spk.log.contains("seektrack 1"))
    }

    // -- the code QA's fixes (qa-54a2-code) --

    @Test
    fun `H1 Til slutten at our last item ends paused and never reads as the run's end`() {
        val r = rig()
        r.startShare(index = 2)
        var held = false
        r.c.holdAtEnd = { held = true }
        r.at(3, d, "0:02:59")
        r.poll()
        assertTrue("paused at the end", r.spk.commands.contains("pause"))
        assertTrue("the queue ended (the service's queueEnded holds it)", r.c.takeEnded())
        assertFalse("held() never runs there - the next favourite would start", held)
        assertNotNull("Til slutten stays for queueEnded", r.c.holdAtEnd)
    }

    @Test
    fun `M1 a heart's one-track map never serves the whole playlist`() {
        val r = rig()
        r.c.load(spEntry, listOf(track(c)), 0, 0, listed = keys, one = true)
        r.c.playTile()
        r.work.drain()
        r.at(2, c, "0:00:05")
        r.poll()
        r.c.load(spEntry, spItems, 0, 0, listed = keys)
        r.c.playTile()
        r.work.drain()
        assertEquals("the playlist is a transfer of its own", 2, count(r, "addqueue"))
    }

    @Test
    fun `M2 the bedtime park takes our stopped share queue too - its clear`() {
        val r = rig()
        r.startShare()
        r.at(1, a, "0:00:30")
        r.poll()
        r.c.stop()
        r.work.drain()
        r.at(1, a, "0:00:30", transport = "STOPPED")
        val clears = r.spk.log.count { it == "clearqueue" }
        r.c.handOff(park = true) { }
        r.work.drain()
        assertEquals("parked: the queue cleared", clears + 1, r.spk.log.count { it == "clearqueue" })
    }

    @Test
    fun `M3 our list's end on a queue that goes on clears our own sleep timer`() {
        val r = rig(queue = keys + "1FakeTrackX00000000009")
        r.suspendAtMs = r.wallMs + 3_600_000
        r.startShare(index = 2)
        assertTrue(r.spk.log.contains("sleeptimer 1:00:00"))
        r.at(3, d, "0:02:59")
        r.poll()
        assertTrue(r.c.takeEnded())
        assertTrue("cleared (still ours)", r.spk.log.contains("sleeptimer "))
    }

    @Test
    fun `M1 music - our own timer ending within the slack is never cleared by an edge of 0`() = runBlocking {
        val r = rig()
        r.session.beginPlay(r.uid, Kind.SPOTIFY_SHARELINK)
        r.session.played(queueUri(r.uid))
        r.session.ownSleepTimer(r.uid, 20_000)
        assertFalse(r.transport.syncSleepTimer(0, r.wallMs, r.uid))
        assertFalse(r.spk.log.contains("sleeptimer "))
        r.session.ownSleepTimer(r.uid, 600_000)
        r.spk.sleepRemaining = "0:10:00"
        assertTrue("an edge gone well ahead clears ours", r.transport.syncSleepTimer(0, r.wallMs, r.uid))
        assertTrue(r.spk.log.contains("sleeptimer "))
    }

    // -- round 54-a2': a context on a room (§2.12) --

    private val ctxEntry = spEntry.copy(spotifyMode = "context")
    private val ctxItem = PlayItem(9, "context", "Kveldsmusikk", null, false, null)

    private fun ControllerRig.startContext(live: String?, startMs: Long = 0) {
        c.load(ctxEntry, listOf(ctxItem), 0, startMs, contextTrack = live?.let { "spotify:track:$it" })
        c.playTile()
        work.drain()
    }

    @Test
    fun `d151 a context's mash - the leading press jumps at once, the held want once after the quiet, a pause drops it`() {
        val r = rig()
        r.startContext("1FakeTrackX00000000009")
        r.at(1, a, "0:00:01")
        r.poll()
        val jumps = { r.spk.log.filter { it.startsWith("seektrack") }.drop(1) }
        r.c.stepContext(forward = true)
        r.c.stepContext(forward = true)
        r.work.drain(afters = false)
        assertEquals("the leading press only", listOf("seektrack 2"), jumps())
        assertEquals(me.vibb.music.logic.MASH_QUIET_MS, r.work.delays.last())
        r.advance(me.vibb.music.logic.MASH_QUIET_MS)
        r.work.drain()
        assertEquals("then the held want, once", listOf("seektrack 2", "seektrack 3"), jumps())

        r.advance(1_000)
        r.at(3, d, "0:00:01")
        r.poll()
        r.c.stepContext(forward = false)
        r.c.stepContext(forward = false)
        r.c.pause()
        r.work.drain()
        assertEquals("the held want went nowhere; the pause did", "seektrack 2", jumps().last())
        assertEquals("pause", r.spk.commands.last())
    }

    @Test
    fun `d151 qa L5 a seek while a context's want is held and a jump in flight starts the held jump there`() {
        val r = rig()
        r.startContext("1FakeTrackX00000000009")
        r.at(1, a, "0:00:01")
        r.poll()
        r.c.stepContext(forward = true) // in flight
        r.c.stepContext(forward = true) // held
        r.c.seek(30_000)
        r.work.drain()
        val held = r.spk.log.indexOf("seektrack 3")
        val sought = r.spk.log.indexOfFirst { it.startsWith("seek 0:00:30") }
        assertTrue("the held jump went", held >= 0)
        assertTrue("the seek after it, never on the track in flight", sought > held)
    }

    @Test
    fun `d151 qa M1 a held step refused at its send leaves no pending - the poll goes on and the belt pauses`() {
        val r = rig()
        r.startShare()
        r.at(1, a, "0:00:10")
        r.poll()
        r.c.stepTo(1, 0) // leading
        r.c.stepTo(2, 0) // held
        r.work.drain(afters = false)
        r.allowed = false // the time rule came on while the want was held
        r.work.drain() // the held want's send is refused
        r.advance(1_000)
        r.at(2, c, "0:00:02")
        r.poll()
        assertTrue("the belt's Pause: the poll got past the settle", r.spk.commands.contains("pause"))
        assertEquals("the want waits at its place", 2, r.c.index)
    }

    @Test
    fun `a context resumes at its live track, follows the speaker's tracks by their titles and never marks done`() {
        assertNull("a playlist context goes to a room", PlayBodies.speakerDropReason(ctxEntry, ctxItem))
        val r = rig()
        r.startContext(c, startMs = 42_000)
        assertTrue("findInQueue found it: position 2, the place sought", r.spk.log.contains("seektrack 2") && r.spk.log.any { it.startsWith("seek 0:00:42") })
        r.at(2, c, "0:00:43")
        r.poll()
        r.advance(60_000)
        r.at(3, d, "0:00:02")
        r.poll()
        assertEquals(0, r.c.index)
        assertFalse("never a done mark", r.c.takeAuto())
        assertEquals("the live track and its title through the store's port", Triple("spotify:track:$d", "Ekstra — Noen", false), r.host.contexts.last())
        // the hand-off writes it forced (QA-6)
        var done = false
        r.c.handOff { done = true }
        r.work.drain()
        assertTrue(done)
        assertTrue(r.host.contexts.last().third)
    }

    @Test
    fun `a context's live track not in the queue starts at position 1 with no seek, steps are the queue's ±1`() {
        val r = rig()
        r.startContext("1FakeTrackX00000000009", startMs = 42_000)
        assertTrue(r.spk.log.contains("seektrack 1"))
        assertFalse(r.spk.log.any { it.startsWith("seek 0:") })
        r.at(1, a, "0:00:01")
        r.poll()
        r.c.stepContext(forward = true)
        r.work.drain()
        assertTrue(r.spk.log.contains("seektrack 2"))
        assertEquals(1, count(r, "addqueue"))
        r.at(2, c, "0:00:20")
        r.poll()
        r.c.stepContext(forward = false)
        r.work.drain()
        assertTrue("previous more than 5 s in restarts at 0", r.spk.log.any { it.startsWith("seek 0:00:00") })
        r.advance(1_000)
        r.at(2, c, "0:00:02")
        r.poll()
        r.c.stepContext(forward = false)
        r.work.drain()
        assertEquals("seektrack 1", r.spk.log.last { it.startsWith("seektrack") })
        assertTrue("Q2: a context's shuffle is hidden on a room", !me.vibb.music.logic.shuffleShown(ctxEntry, onRoom = true))
    }

    // -- the look under a queue marker (QA-2, QA-4) --

    private val marker = queueUri("RINCON_KID01400")
    private val choice = RendererChoice(RendererChoice.SONOS, "RINCON_KID01400", "Barnerom", 9, a, marker, shareTarget = target, queueUpdateId = "40")

    private fun look(queue: List<String>, playing: String, position: Int, updateId: Int, ch: RendererChoice = choice): Fields? {
        val r = rig()
        r.spk.queue += queue.map { FakeSpeaker.qTrack(it) }
        r.spk.updateId = updateId
        r.at(position, playing, "0:01:00")
        val base = shareBaselineOf(ch, spEntry, keys)
        return runBlocking { r.transport.adoptLive(r.uid, kindOfUri(marker), marker, 1_500, aux = false, share = base) { null } }
    }

    @Test
    fun `QA-2 roomVerdict under a queue marker is the share classify - never sameStream(marker, TrackURI)`() {
        val x = "1FakeTrackX00000000009"
        assertEquals("our listed track", RoomVerdict.OURS_LIVE, roomVerdict(choice, look(keys, c, 2, 40)))
        assertEquals("an unlisted track of our queue, the version as stored", RoomVerdict.OURS_LIVE, roomVerdict(choice, look(keys + x, x, 4, 40)))
        assertEquals("a queue someone replaced: moved UpdateID and a track in neither list", RoomVerdict.NOT_OURS, roomVerdict(choice, look(listOf(x), x, 1, 77)))
        assertEquals("no baseline stored: vibb's prefix rule", RoomVerdict.OURS_LIVE, roomVerdict(choice.copy(shareTarget = null), look(listOf(x), x, 1, 77, choice.copy(shareTarget = null))))
        assertEquals(RoomVerdict.OURS_STOPPED, roomVerdict(choice, look(keys, c, 2, 40)?.copy(transport = TransportState.STOPPED)))
    }

    @Test
    fun `adoptIndex finds a Spotify queue track by its decoded uri, and QA-4 adopts an unlisted one unmapped at the stored item`() {
        assertEquals(1, adoptIndex(spEntry, spItems, FakeSpeaker.qTrack(c)))
        assertNull(adoptIndex(spEntry, spItems, FakeSpeaker.qTrack("1FakeTrackX00000000009")))
        val plan = adoptPlan(spEntry, spItems, null, false, FakeSpeaker.qTrack("1FakeTrackX00000000009"), storedItem = d)!!
        assertEquals(2, plan.index)
        assertFalse(plan.mapped)
        assertEquals(0, adoptPlan(spEntry, spItems, null, false, FakeSpeaker.qTrack("1FakeTrackX00000000009"), storedItem = "gone")!!.index)
        assertNull("another entry's uri is no adopt", adoptPlan(SonosFakes.entry(), listOf(SonosFakes.item()), null, false, FakeSpeaker.qTrack(c)))
        val base = shareBaselineOf(choice, spEntry, keys)!!
        assertEquals(keys.map { "spotify:track:$it" }, base.listed)
        assertEquals("40", base.updateId)
        assertNull("not a marker", shareBaselineOf(choice.copy(uri = "https://podkast.example/ep1.mp3"), spEntry, keys))
    }

    @Test
    fun `the park's retry tries again only while suspended, within two hours, until a definite verdict (§2_9 item 3)`() {
        val edge = 1_000_000L
        assertTrue(SonosParkRetry.retryAgain(RoomVerdict.NO_ANSWER, suspended = true, nowMs = edge + 60_000, edgeMs = edge))
        assertFalse("a definite verdict ends it", SonosParkRetry.retryAgain(RoomVerdict.OURS_LIVE, true, edge + 60_000, edge))
        assertFalse("no longer suspended", SonosParkRetry.retryAgain(RoomVerdict.NO_ANSWER, false, edge + 60_000, edge))
        assertFalse("past two hours", SonosParkRetry.retryAgain(RoomVerdict.NO_ANSWER, true, edge + SonosParkRetry.RETRY_FOR_MS, edge))
    }

    // -- the transport (R2) --

    @Test
    fun `a jump queued while the read ran looks its position up in the actor, none is NotInQueue (N6)`() = runBlocking {
        val r = rig()
        r.spk.queue += keys.map { FakeSpeaker.qTrack(it) }
        r.session.beginPlay(r.uid, Kind.SPOTIFY_SHARELINK)
        r.session.shareSet(target, keys.map { "spotify:track:$it" })
        r.session.shareRead(QueueRead(3, mapOf(1 to "spotify:track:$a", 2 to "spotify:track:$c", 3 to "spotify:track:$d"), "40"))
        r.session.played(queueUri(r.uid))
        val res = r.transport.queuePlay(null, 0.0, r.uid, listed = keys.map { "spotify:track:$it" }, index = 2)!!
        assertEquals(3, res.share!!.position)
        assertTrue(r.spk.log.contains("seektrack 3"))
        try {
            r.transport.queuePlay(null, 0.0, r.uid, listed = listOf("spotify:track:1FakeTrackX00000000009"), index = 0)
            throw AssertionError("no slot")
        } catch (_: NotInQueue) {
        }
    }

    // -- design 152 §1-§3: the rows Sonos can't play (flags 8240), read from the queue we already Browse --

    private fun jumps(r: ControllerRig) = r.spk.log.filter { it.startsWith("seektrack") }

    /** A share session of [listing] on a speaker queue of [queue] (TrackURIs, some of them dead rows), started at item 0. */
    private fun deadRows(queue: List<String>, listing: List<String>): ControllerRig {
        val r = ControllerRig().apply { spk.shareTracks = queue }
        r.c.load(spEntry, listing.map(::track), 0, 0, listed = listing)
        r.c.playTile()
        r.work.drain()
        return r
    }

    /** C, X (dead, not in our list), D, E - our list C, D, E. */
    private fun unlistedDead() = deadRows(listOf(FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(x), FakeSpeaker.qTrack(d), FakeSpeaker.qTrack(e)), listOf(c, d, e))

    @Test
    fun `d152 an unlisted dead row - the natural advance follows to D, done marked, no jump`() {
        val r = unlistedDead()
        r.at(1, c, "0:02:58")
        r.poll()
        r.c.takeAuto()
        r.advance(2_500)
        r.at(3, d, "0:00:00")
        r.poll()
        assertEquals(1, r.c.index)
        assertTrue("C done", r.c.takeAuto())
        assertEquals("nothing sent", listOf("seektrack 1"), jumps(r))
    }

    @Test
    fun `d152 an unlisted dead row - next from C goes to D's slot and then E, previous from D to C, a mash never plays D twice`() {
        val r = unlistedDead()
        r.at(1, c, "0:00:10")
        r.poll()
        r.c.stepTo(1, 0)
        r.work.drain()
        r.at(3, d, "0:00:01")
        r.poll()
        r.c.stepTo(2, 0)
        r.work.drain()
        assertEquals("C, D, then E - never D again", listOf("seektrack 1", "seektrack 3", "seektrack 4"), jumps(r))
        // previous from D within 5 s (the service's rule): C's slot, never the dead row's
        val p = unlistedDead()
        p.at(1, c, "0:00:10")
        p.poll()
        p.c.stepTo(1, 0)
        p.work.drain()
        p.at(3, d, "0:00:02")
        p.poll()
        p.c.stepTo(0, 0)
        p.work.drain()
        assertEquals("seektrack 1", jumps(p).last())
        assertEquals(0, p.c.index)
        // ... and over 5 s the service seeks D to 0
        val q = unlistedDead()
        q.at(1, c, "0:00:10")
        q.poll()
        q.c.stepTo(1, 0)
        q.work.drain()
        q.at(3, d, "0:00:20")
        q.poll()
        q.c.seek(0)
        q.work.drain()
        assertTrue(q.spk.log.any { it.startsWith("seek 0:00:00") })
        assertEquals(1, q.c.index)

        // a mash from C: the leading jump to D, the held want E - D once
        val m = unlistedDead()
        m.at(1, c, "0:00:10")
        m.poll()
        m.c.stepTo(1, 0)
        m.c.stepTo(2, 0)
        m.work.drain()
        assertEquals(listOf("seektrack 1", "seektrack 3", "seektrack 4"), jumps(m))
        assertEquals(2, m.c.index)
    }

    @Test
    fun `d152 an unlisted dead row - an adopt on D takes D`() {
        val r = ControllerRig()
        r.spk.queue += listOf(FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(x), FakeSpeaker.qTrack(d), FakeSpeaker.qTrack(e))
        r.at(3, d, "0:01:00")
        val live = runBlocking { r.transport.adoptLive(r.uid, Kind.SPOTIFY_SHARELINK, queueUri(r.uid), 1_500) { queueUri(r.uid) } }!!
        val listing = listOf(c, d, e)
        r.c.adopt(spEntry, listing.map(::track), 0, queueUri(r.uid), live, listed = listing)
        r.work.drain()
        assertEquals(1, r.c.index)
        assertTrue(r.spk.commands.isEmpty())
    }

    /** QA M1: C, D (dead, in our list), E - our list C, D, E. */
    private fun listedDead() = deadRows(listOf(FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(d), FakeSpeaker.qTrack(e)), listOf(c, d, e))

    @Test
    fun `d152 QA M1 a listed dead row - the natural advance to E sends no jump and marks C done, previous from E goes to C`() {
        val r = listedDead()
        r.at(1, c, "0:02:58")
        r.poll()
        r.c.takeAuto()
        r.advance(2_500)
        r.at(3, e, "0:00:00")
        r.poll()
        assertEquals(2, r.c.index)
        assertTrue("C done", r.c.takeAuto())
        assertEquals("never corrected to D (E would play twice)", listOf("seektrack 1"), jumps(r))
        assertFalse("no mode read for a correction", r.spk.log.contains("getplaymode"))
        // previous from E (the service's index - 1 is D): D has no slot, so C
        r.advance(1_000)
        r.at(3, e, "0:00:01")
        r.poll()
        r.c.stepTo(1, 0)
        r.work.drain()
        assertEquals("seektrack 1", jumps(r).last())
        assertEquals(0, r.c.index)
    }

    @Test
    fun `d152 QA M1 our last item followed only by dead rows of ours is the end of our list - paused, ended`() {
        val r = deadRows(listOf(FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(d), FakeSpeaker.qTrack(x)), listOf(c, d))
        r.at(1, c, "0:02:59")
        r.poll()
        assertTrue("paused at C's end", r.spk.commands.contains("pause"))
        assertTrue(r.c.takeEnded())
        assertEquals(listOf("seektrack 1"), jumps(r))
    }

    @Test
    fun `d152 the start's search matches the raw rows - a start on a listed dead row seeks to it and lands on the next`() {
        val r = ControllerRig()
        r.spk.shareTracks = listOf(FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(d), FakeSpeaker.qTrack(e))
        r.c.load(spEntry, listOf(c, d, e).map(::track), 1, 0, listed = listOf(c, d, e))
        r.c.playTile()
        r.work.drain()
        assertEquals("seektrack 2", jumps(r).last())
        r.at(3, e, "0:00:01")
        r.poll()
        assertEquals("landed on the row the map names", 2, r.c.index)
        assertTrue(r.c.showsPlaying(r.now))
    }

    /** A poll whose at-end timer is dropped (FakeWork would run it at once, whatever its delay). */
    private fun ControllerRig.pollQuiet() {
        val tick = runBlocking { transport.poll(probe) }
        c.onPoll(tick, session.snapshot)
        work.afters.clear()
        work.drain(afters = false)
    }

    @Test
    fun `d152 code QA M1 Til slutten with a listed dead next holds on the item after it, with only dead rows after it ends paused`() {
        val r = listedDead()
        var held = false
        r.c.holdAtEnd = { held = true }
        r.at(1, c, "0:02:59")
        r.poll()
        assertTrue(r.spk.commands.contains("pause"))
        assertTrue(held)
        assertEquals("E waits at 0, never the dead D", 2, r.c.index)
        r.c.playTile()
        r.work.drain()
        assertEquals("seektrack 3", jumps(r).last())
        assertNull("never Kan ikke spilles på Sonos", r.c.takeRefused())

        val end = deadRows(listOf(FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(d), FakeSpeaker.qTrack(x)), listOf(c, d))
        var endHeld = false
        end.c.holdAtEnd = { endHeld = true }
        end.at(1, c, "0:02:59")
        end.poll()
        assertTrue("our list's end: paused, ended", end.c.takeEnded())
        assertFalse("held() never runs there", endHeld)
    }

    @Test
    fun `d152 repeat all past dead rows - the at-end wrap and the natural boundary's correction go to the first item that plays`() {
        // the at-end timer: D is our last item, the queue goes on (X); A, our first, is dead
        val queue = listOf(FakeSpeaker.deadTrack(a), FakeSpeaker.qTrack(c), FakeSpeaker.qTrack(d), FakeSpeaker.qTrack(x))
        val r = ControllerRig().apply { spk.shareTracks = queue }
        r.c.repeat = Repeat.ALL
        r.c.load(spEntry, spItems, 2, 0, listed = keys)
        r.c.playTile()
        r.work.drain()
        r.at(3, d, "0:02:59")
        r.poll()
        assertEquals("C's slot, never the dead A's", "seektrack 2", jumps(r).last())
        assertEquals(1, r.c.index)

        // queueMoved: the timer missed, the speaker went on to X by itself - corrected to C
        val q = ControllerRig().apply { spk.shareTracks = queue }
        q.c.repeat = Repeat.ALL
        q.c.load(spEntry, spItems, 2, 0, listed = keys)
        q.c.playTile()
        q.work.drain()
        q.at(3, d, "0:02:58")
        q.pollQuiet()
        q.advance(2_500)
        q.at(4, x, "0:00:00")
        q.pollQuiet()
        assertEquals("seektrack 2", jumps(q).last())
    }

    @Test
    fun `d152 code QA L1 with the map untrusted the natural advance over a listed dead row is never corrected to it`() {
        val r = listedDead()
        r.at(1, c, "0:02:58")
        r.poll()
        r.spk.updateId += 5 // the Sonos app edited the queue
        r.c.onSocket(SocketEvent.Playback("${r.uid}:100", WsPlayback.PLAYING, 178_500, r.now, queueVersion = "99"))
        r.work.drain()
        assertTrue(r.host.logs.any { it.contains("untrusted") })
        r.advance(2_500)
        r.at(3, e, "0:00:00")
        r.poll()
        assertEquals(2, r.c.index)
        assertEquals("no correction to D (E would play twice)", listOf("seektrack 1"), jumps(r))
        assertFalse(r.spk.log.contains("getplaymode"))
    }

    // -- design 152 §2: a context's steps pass the dead rows --

    private fun deadContext(queue: List<String>, live: String): ControllerRig {
        val r = ControllerRig().apply { spk.shareTracks = queue }
        r.startContext(live)
        return r
    }

    @Test
    fun `d152 a context's next from C goes to D past the dead row in one jump and lands at once, previous back to C`() {
        val r = deadContext(listOf(FakeSpeaker.qTrack(a), FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(x), FakeSpeaker.qTrack(d)), c)
        r.at(2, c, "0:00:10")
        r.poll()
        r.c.stepContext(forward = true)
        r.work.drain()
        assertEquals("seektrack 4", jumps(r).last())
        r.at(4, d, "0:00:01")
        r.poll()
        assertEquals("landed at once: the next press counts from D", PlayPhase.READY, r.c.spec(r.now).phase)
        val sent = jumps(r).size
        r.c.stepContext(forward = true)
        r.work.drain()
        assertEquals("D is the last row: nothing", sent, jumps(r).size)
        r.advance(1_000)
        r.at(4, d, "0:00:02")
        r.poll()
        r.c.stepContext(forward = false)
        r.work.drain()
        assertEquals("never the dead row (Sonos would go back to D)", "seektrack 2", jumps(r).last())
    }

    @Test
    fun `d152 a context's dead rows at the end are nothing, the wrap passes a dead first row, an untrusted map steps ±1`() {
        val end = deadContext(listOf(FakeSpeaker.qTrack(a), FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(x), FakeSpeaker.deadTrack(d)), c)
        end.at(2, c, "0:00:10")
        end.poll()
        val sent = jumps(end).size
        end.c.stepContext(forward = true)
        end.work.drain()
        assertEquals(sent, jumps(end).size)
        assertTrue(end.host.logs.any { it.contains("past the queue's end") })

        val wrap = deadContext(listOf(FakeSpeaker.deadTrack(a), FakeSpeaker.qTrack(c), FakeSpeaker.qTrack(d)), d)
        wrap.c.repeat = Repeat.ALL
        wrap.at(3, d, "0:02:50")
        wrap.poll()
        wrap.advance(2_500)
        wrap.at(3, d, "0:02:52")
        wrap.poll()
        wrap.advance(10_000)
        wrap.at(3, d, "0:03:00", transport = "STOPPED")
        wrap.poll()
        assertEquals("the wrap to the first row that plays", "seektrack 2", jumps(wrap).last())

        val untrusted = deadContext(listOf(FakeSpeaker.qTrack(a), FakeSpeaker.qTrack(c), FakeSpeaker.deadTrack(x), FakeSpeaker.qTrack(d)), c)
        untrusted.at(2, c, "0:00:10")
        untrusted.poll()
        untrusted.spk.updateId += 5 // the Sonos app edited the queue
        untrusted.c.onSocket(SocketEvent.Playback("${untrusted.uid}:100", WsPlayback.PLAYING, 10_500, untrusted.now, queueVersion = "99"))
        untrusted.work.drain()
        untrusted.c.stepContext(forward = true)
        untrusted.work.drain()
        assertEquals("±1 as before", "seektrack 3", jumps(untrusted).last())
    }

    @Test
    fun `d152 a context's wrap with every row dead ends the session - nothing sent, our sleep timer cleared`() {
        val r = ControllerRig().apply { spk.shareTracks = listOf(FakeSpeaker.deadTrack(a), FakeSpeaker.deadTrack(d)) }
        r.suspendAtMs = r.wallMs + 3_600_000
        r.startContext(d)
        r.c.repeat = Repeat.ALL
        r.at(2, d, "0:02:50")
        r.poll()
        r.advance(2_500)
        r.at(2, d, "0:02:52")
        r.poll()
        r.advance(10_000)
        r.at(2, d, "0:03:00", transport = "STOPPED")
        r.poll()
        assertTrue(r.c.takeEnded())
        assertEquals("the start's only", listOf("seektrack 2"), jumps(r))
        assertTrue("our own sleep timer goes with it", r.spk.log.contains("sleeptimer "))
    }

    // -- design 152 §6 (vibb AM-123): a share start that never starts gets one re-jump --

    /** C started at 0:42 and landed. */
    private fun startedAt42(): ControllerRig {
        val r = rig()
        r.startShare(index = 1, startMs = 42_000)
        r.at(2, c, "0:00:42")
        r.poll()
        return r
    }

    private fun ControllerRig.frozenPoll(rel: String = "0:00:42") {
        advance(SonosController.STALL_FIRST_MS)
        at(2, this@SonosShareTest.c, rel)
        poll()
    }

    @Test
    fun `d152 AM-123 a start frozen at +4 s and +8 s gets one re-jump at its own start offset, a second freeze none`() {
        val r = startedAt42()
        r.frozenPoll()
        r.frozenPoll("0:00:43")
        assertEquals("the start's jump and one re-jump", listOf("seektrack 2", "seektrack 2"), jumps(r))
        assertEquals("both at the play's start offset, never 0", 2, r.spk.log.count { it.startsWith("seek 0:00:42") })
        assertTrue(r.spk.log.count { it.startsWith("mute true") } >= 2)
        r.frozenPoll()
        r.frozenPoll()
        assertEquals("once per generation", 2, jumps(r).size)
    }

    @Test
    fun `d152 code QA nit a first frozen look that comes late still gets its second look 4 s on, never a 1 s one`() {
        val r = startedAt42()
        r.advance(SonosController.STALL_SECOND_MS + 1_000) // the +4 s poll never came
        r.at(2, c, "0:00:42")
        r.poll()
        r.advance(1_000)
        r.poll()
        assertEquals("a 1 s look decides nothing", 1, jumps(r).size)
        r.advance(SonosController.STALL_FIRST_MS)
        r.poll()
        assertEquals("then the re-jump", 2, jumps(r).size)
    }

    @Test
    fun `d152 AM-123 a start that moves, or a pause in flight, gets no re-jump`() {
        val moving = startedAt42()
        moving.frozenPoll("0:00:46")
        moving.frozenPoll("0:00:50")
        assertEquals(1, jumps(moving).size)

        val paused = startedAt42()
        paused.frozenPoll()
        paused.c.pause()
        paused.frozenPoll()
        paused.work.drain()
        assertEquals(1, jumps(paused).size)
        assertEquals("pause", paused.spk.commands.last())

        // with the socket, a position that moved past the landing ends the watch at once
        val pushed = startedAt42()
        pushed.c.onSocket(SocketEvent.Playback("${pushed.uid}:100", WsPlayback.PLAYING, 44_000, pushed.now))
        pushed.frozenPoll()
        pushed.frozenPoll()
        assertEquals(1, jumps(pushed).size)
    }
}
