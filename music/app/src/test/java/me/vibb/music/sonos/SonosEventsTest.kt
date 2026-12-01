package me.vibb.music.sonos

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The event socket's reducer (design 53 §2.2, §3), replaying `src/test/resources/sonos/ws/` (the user's
 * capture of 2026-10-21 and the hand-written cases it couldn't show, its README): the handshake's order, our
 * player, the re-subscribe rule, `MOVED` as an event and never a connect, health, both state spellings, and
 * what is dropped.
 */
class SonosEventsTest {
    private val stua = "RINCON_00000000000001400"
    private val kjokken = "RINCON_00000000000001401"
    private val ip = "10.0.0.16"

    /** A fixture's messages, each as the text a speaker sends. */
    private fun messages(name: String): List<String> =
        (Json.parseToJsonElement(SonosFakes.fixture("ws/$name")) as JsonArray).map { it.toString() }

    private fun header(command: String): JsonObject = (Json.parseToJsonElement(command) as JsonArray)[0].jsonObject

    private fun what(command: String): String = header(command).let { h ->
        listOfNotNull(h["namespace"]?.jsonPrimitive?.content, h["command"]?.jsonPrimitive?.content, (h["groupId"] ?: h["householdId"])?.jsonPrimitive?.content).joinToString(" ")
    }

    private fun feed(plan: SonosEvents.Plan, text: String, at: Long = 1L): SonosEvents.Step = plan.receive(SonosEvents.parse(text)!!, at)

    /** The handshake through its last message; the steps in order. */
    private fun shaken(plan: SonosEvents.Plan = SonosEvents.Plan(stua, ip)): List<SonosEvents.Step> = messages("handshake.json").map { feed(plan, it) }

    @Test
    fun `the handshake - empty command, getGroups, subscribe then getPlaybackStatus and the metadata, then groups - healthy on the ack and the status`() {
        val plan = SonosEvents.Plan(stua, ip)
        val first = plan.start().single()
        assertEquals("[{\"cmdId\":\"vibb-1\"},{}]", first)
        val steps = shaken(plan)
        assertEquals(listOf("groups:1 getGroups Sonos_FAKEhousehold000000000000001"), steps[0].commands.map(::what))
        assertEquals(
            listOf(
                "playback:1 subscribe $stua:100", "playback:1 getPlaybackStatus $stua:100",
                "playbackMetadata:1 subscribe $stua:100", "playerVolume:1 subscribe", "groups:1 subscribe Sonos_FAKEhousehold000000000000001",
            ),
            steps[1].commands.map(::what),
        )
        assertEquals(stua, plan.playerId)
        assertTrue("every command carries a cmdId", (steps[0].commands + steps[1].commands).all { header(it)["cmdId"] != null })
        assertTrue("no groups event for the handshake's own reply", steps[1].events.isEmpty())
        assertEquals("the getPlaybackStatus reply is an event", listOf(SocketEvent.Playback("$stua:100", WsPlayback.IDLE, 0, 1L, itemId = "0", queueVersion = "33", playModes = WsPlayModes(repeat = true, repeatOne = false, shuffle = false, crossfade = false), previousPositionMs = 7020)), steps[3].events)
        assertTrue(plan.healthy)
        // the ack alone, or the status alone, is not health
        val noStatus = SonosEvents.Plan(stua, ip)
        messages("handshake.json").take(3).forEach { feed(noStatus, it) }
        assertFalse(noStatus.healthy)
    }

    @Test
    fun `our player by its id, else by the websocketUrl host we dialled - a URL is read, never connected to`() {
        val byHost = SonosEvents.Plan("RINCON_NOT_IN_THE_LIST", "10.0.0.17")
        shaken(byHost)
        assertEquals(kjokken, byHost.playerId)
        assertFalse("its group isn't the one subscribed in the replies", byHost.healthy)
        val nobody = SonosEvents.Plan("RINCON_NOT_IN_THE_LIST", "10.0.0.99")
        val steps = shaken(nobody)
        assertNull(nobody.playerId)
        assertTrue("no playback subscription for nobody", steps[1].commands.none { "playback:1" in what(it) })
        assertEquals("10.0.0.16", SonosEvents.wsHost("wss://10.0.0.16:1443/websocket/api"))
        assertEquals("fe80::1", SonosEvents.wsHost("wss://[fe80::1]:1443/websocket/api"))
        assertNull(SonosEvents.wsHost("https://10.0.0.16/"))
    }

    @Test
    fun `a groups event re-subscribes playback only for a changed group our player coordinates`() {
        val plan = SonosEvents.Plan(stua, ip)
        shaken(plan)
        val (joined, away, alone) = messages("groups_changed.json")
        val j = feed(plan, joined)
        assertEquals("Kjøkken joined, the id stayed: only the group's volume (design 152 §5.4)", listOf("groupVolume:1 subscribe $stua:100"), j.commands.map(::what))
        assertEquals(listOf(SocketEvent.Groups("$stua:100", stua, listOf(stua, kjokken), listOf(WsGroup("$stua:100", stua, listOf(stua, kjokken))))), j.events)
        assertTrue(plan.healthy)
        val a = feed(plan, away)
        assertTrue("grouped away: no subscribe to Kjøkken's group (it would only earn a MOVED)", a.commands.isEmpty())
        assertFalse("and not healthy: our uid coordinates no subscribed group", plan.healthy)
        assertEquals(kjokken, (a.events.single() as SocketEvent.Groups).ourCoordinatorId)
        val b = feed(plan, alone)
        assertEquals(
            "coordinating again, a new id",
            listOf("playback:1 subscribe $stua:104", "playback:1 getPlaybackStatus $stua:104", "playbackMetadata:1 subscribe $stua:104"),
            b.commands.map(::what),
        )
        assertFalse("not healthy until the new ack and status", plan.healthy)
    }

    @Test
    fun `MOVED is an event, never a connect, and our subscription is no longer healthy - UPDATED is nothing`() {
        val plan = SonosEvents.Plan(stua, ip)
        shaken(plan)
        val (moved, updated) = messages("moved.json")
        val m = feed(plan, moved)
        assertTrue("nothing sent, nothing dialled", m.commands.isEmpty())
        assertEquals(listOf(SocketEvent.Moved(kjokken)), m.events)
        assertFalse(plan.healthy)
        assertTrue(feed(plan, updated).events.isEmpty())
    }

    @Test
    fun `a subscribe answer is told by its response first - one carrying the status acks and is an event (qa-53a-code 7)`() {
        val plan = SonosEvents.Plan(stua, ip)
        val hs = messages("handshake.json")
        feed(plan, hs[0])
        feed(plan, hs[1])
        val answer = "[{\"namespace\":\"playback:1\",\"groupId\":\"$stua:100\",\"response\":\"subscribe\",\"success\":true," +
            "\"type\":\"playbackStatus\"},{\"playbackState\":\"PLAYBACK_STATE_PAUSED\",\"positionMillis\":5000}]"
        val step = feed(plan, answer, at = 7L)
        assertEquals(listOf(SocketEvent.Playback("$stua:100", WsPlayback.PAUSED, 5_000, 7L)), step.events)
        assertTrue("acked and the status read", plan.healthy)
    }

    @Test
    fun `a refused subscribe is not healthy, the connection stays for groups`() {
        val plan = SonosEvents.Plan(stua, ip)
        val hs = messages("handshake.json")
        feed(plan, hs[0])
        feed(plan, hs[1])
        feed(plan, messages("subscribe_refused.json").single())
        feed(plan, hs[3])
        assertFalse(plan.healthy)
        assertTrue("groups still arrive", feed(plan, messages("groups_changed.json")[0]).events.single() is SocketEvent.Groups)
    }

    @Test
    fun `playbackStatus - both spellings, our group only, unknown states and other types dropped`() {
        val plan = SonosEvents.Plan(stua, ip)
        shaken(plan)
        val events = messages("playback_events.json").mapIndexed { i, m -> feed(plan, m, at = 100L + i).events }
        assertEquals(SocketEvent.Playback("$stua:100", WsPlayback.PAUSED, 440_120, 100L, previousPositionMs = 439_900), events[0].single())
        assertEquals(WsPlayback.BUFFERING, (events[1].single() as SocketEvent.Playback).state)
        assertEquals("PLAYING without the prefix", WsPlayback.PLAYING, (events[2].single() as SocketEvent.Playback).state)
        assertEquals(WsPlayback.IDLE, (events[3].single() as SocketEvent.Playback).state)
        assertTrue("another group's status", events[4].isEmpty())
        assertEquals("metadataStatus: our DIDL's id only (design 53-d) - none in this one", listOf(SocketEvent.Metadata("$stua:100", null, 105L)), events[5])
        assertTrue("an unknown state", events[6].isEmpty())
        assertEquals(TransportState.TRANSITIONING, WsPlayback.BUFFERING.transport)
        assertEquals(TransportState.STOPPED, WsPlayback.IDLE.transport)
    }

    @Test
    fun `d53 the capture replayed whole - the handshake, the other groups' MOVED replies ignored, every state the controller sees, the IDLE at the end`() {
        val plan = SonosEvents.Plan(stua, ip)
        val steps = messages("capture_2026-10-21.json").mapIndexed { i, m -> feed(plan, m, at = i.toLong()) }
        assertEquals(58, steps.size)
        // (1) the empty command's answer is a globalError, but its header carries the household: the handshake goes on
        assertEquals(listOf("groups:1 getGroups Sonos_FAKEhousehold000000000000001"), steps[0].commands.map(::what))
        assertEquals(
            listOf(
                "playback:1 subscribe $stua:100", "playback:1 getPlaybackStatus $stua:100",
                "playbackMetadata:1 subscribe $stua:100", "playerVolume:1 subscribe", "groups:1 subscribe Sonos_FAKEhousehold000000000000001",
            ),
            steps[1].commands.map(::what),
        )
        assertTrue("nothing else is ever sent", steps.drop(2).all { it.commands.isEmpty() })
        val events = steps.flatMap { it.events }
        // (3) every other group's subscribe answered MOVED (the probe's --all): none is about our stream, none ends ours
        assertTrue(events.none { it is SocketEvent.Moved })
        assertTrue("healthy to the end", plan.healthy)
        assertEquals(
            "the one groups event (after the handshake's own reply)",
            listOf(SocketEvent.Groups("$stua:100", stua, listOf(stua), (events.single { it is SocketEvent.Groups } as SocketEvent.Groups).groups)),
            events.filterIsInstance<SocketEvent.Groups>(),
        )
        assertEquals(7, events.filterIsInstance<SocketEvent.Groups>().single().groups.size)
        // (2), (4), (5): the status after the subscribe's ack, the getPlaybackStatus reply, then each change; the
        // volume pushes are not read (the metadata's: design 53-d, below)
        val states = events.filterIsInstance<SocketEvent.Playback>().map { "${it.state} ${it.positionMs}" }
        assertEquals(
            listOf(
                "IDLE 0", "IDLE 0", "IDLE 0", // the subscribe's own push (§0.1 (f)), getPlaybackStatus, the queue's change
                "BUFFERING 0", "PLAYING 1186", // the play
                "PAUSED 9316", "BUFFERING 9316", "PLAYING 9877", // pause, then a resume through BUFFERING (§0.1 (b))
                "BUFFERING 60000", "PLAYING 60151", // a seek through BUFFERING
                "PLAYING 27", // next: the new item PLAYING at once
                "BUFFERING 0", "PLAYING 577", // previous
                "BUFFERING 90000", "PLAYING 90354", "BUFFERING 536000", "PLAYING 536188", // the muted seek, then near the end
                "IDLE 0", // the natural end - its position 0 (§0.1 (a)), no item
                "BUFFERING 0", "PLAYING 306", // the advance
                "IDLE 0", "IDLE 0", // the park
            ),
            states,
        )
        assertEquals("every event of our group", setOf("$stua:100"), events.filterIsInstance<SocketEvent.Playback>().map { it.groupId }.toSet())
    }

    @Test
    fun `d53d the capture - each play a new itemId, the natural end's IDLE none, our DIDL's id in the metadata of every play of ours`() {
        val plan = SonosEvents.Plan(stua, ip)
        val events = messages("capture_2026-10-21.json").flatMapIndexed { i, m -> feed(plan, m, at = i.toLong()).events }
        val items = events.filterIsInstance<SocketEvent.Playback>().map { "${it.state} ${it.itemId}" }
        assertEquals(
            listOf(
                "IDLE 0", "IDLE 0", "IDLE 0",
                "BUFFERING item-2", "PLAYING item-2", // the play: a new item
                "PAUSED item-2", "BUFFERING item-2", "PLAYING item-2", "BUFFERING item-2", "PLAYING item-2", // pause, resume, seek: the same
                "PLAYING item-1", // next: another
                "BUFFERING item-2", "PLAYING item-2", // previous: another again
                "BUFFERING item-2", "PLAYING item-2", "BUFFERING item-2", "PLAYING item-2",
                "IDLE null", // the natural end names no item
                "BUFFERING item-1", "PLAYING item-1", // the advance
                "IDLE null", "IDLE 0",
            ),
            items,
        )
        val metadata = events.filterIsInstance<SocketEvent.Metadata>()
        assertEquals(
            "the subscribe's own push (nothing playing), the play, next, previous, the advance, the park",
            listOf(null, OUR_OBJECT_ID, OUR_OBJECT_ID, OUR_OBJECT_ID, OUR_OBJECT_ID, null),
            metadata.map { it.objectId },
        )
        assertEquals(listOf(5L, 32L, 40L, 43L, 52L, 56L), metadata.map { it.at })
        // the metadata of a play of ours comes after its BUFFERING (the play, previous, the advance) or after its PLAYING (next)
        assertEquals(setOf("$stua:100"), metadata.map { it.groupId }.toSet())
    }

    @Test
    fun `d53d metadata of another group is no event (qa-53d-code 5)`() {
        val plan = SonosEvents.Plan(stua, ip)
        shaken(plan)
        val other = "[{\"namespace\":\"playbackMetadata:1\",\"groupId\":\"$kjokken:7\",\"type\":\"metadataStatus\"}," +
            "{\"container\":{\"id\":{\"objectId\":\"vibb-1\"}}}]"
        assertTrue(feed(plan, other).events.isEmpty())
        val ours = other.replace("$kjokken:7", "$stua:100")
        assertEquals(listOf(SocketEvent.Metadata("$stua:100", OUR_OBJECT_ID, 1L)), feed(plan, ours).events)
    }

    @Test
    fun `d53d our DIDL's item id is the one the hint looks for`() {
        val built = didl("https://podkast.example/ep1.mp3", "Episode 1", null, "Podden", null, null)
        assertTrue(built, "<item id=\"$OUR_OBJECT_ID\"" in built)
    }

    @Test
    fun `d53 a subscribe answer about another group or namespace never acks or ends ours (the capture's MOVED replies)`() {
        val plan = SonosEvents.Plan(stua, ip)
        val capture = messages("capture_2026-10-21.json")
        feed(plan, capture[0])
        feed(plan, capture[1])
        // the other groups' MOVED before our own ack: no ack from them, no event
        assertTrue(capture.slice(8..13).all { feed(plan, it).events.isEmpty() })
        feed(plan, capture[3])
        assertFalse("a status without our ack is no health", plan.healthy)
        feed(plan, capture[2])
        feed(plan, capture[3])
        assertTrue(plan.healthy)
        assertTrue("and after it: ours stands", capture.slice(14..25).all { feed(plan, it).events.isEmpty() } && plan.healthy)
    }

    @Test
    fun `d54 the Spotify queue capture - itemId, queueVersion, playModes, previousPositionMillis, the track, the next one and our playlist`() {
        val plan = SonosEvents.Plan(stua, ip)
        val events = messages("spotify_queue_2026-10-21.json").flatMapIndexed { i, m -> feed(plan, m, at = i.toLong()).events }
        assertTrue(plan.healthy)
        val status = events.filterIsInstance<SocketEvent.Playback>()
        assertEquals(
            listOf(
                "IDLE 0 37", "IDLE 0 37", // the subscribe's push and getPlaybackStatus: the household's old queue
                "IDLE item-2 39", "BUFFERING item-2 39", "PLAYING item-2 39", // our clear + add (37 -> 39), the start at 1
                "BUFFERING item-3 39", "PLAYING item-3 39", // the jump to 3
                "PAUSED item-3 39", "PAUSED item-6 39", "BUFFERING item-6 39", "PLAYING item-6 39", // pause, back to 2 paused, play
                "BUFFERING item-6 39", "PLAYING item-6 39", // the seek near the end
                "PLAYING item-3 39", // the speaker's own advance to 3: PLAYING with a new item, no BUFFERING
                "PLAYING item-3 39", // REPEAT_ALL: the version doesn't move with a play mode
                "IDLE 0 40", // the park's clear
            ),
            status.map { "${it.state} ${it.itemId} ${it.queueVersion}" },
        )
        val advance = status[13]
        assertEquals("previousPositionMillis past the old track's end", 230_998L, advance.previousPositionMs)
        assertEquals(4L, advance.positionMs)
        assertEquals(WsPlayModes(repeat = false, repeatOne = false, shuffle = false, crossfade = false), advance.playModes)
        assertEquals("REPEAT_ALL shows at once", true, status[14].playModes?.repeat)
        assertEquals("the household's parked queue repeated", true, status[0].playModes?.repeat)
        val meta = events.filterIsInstance<SocketEvent.Metadata>()
        val playlist = "spotify:playlist:0FakePlaylistKveld0001"
        assertEquals(listOf(null, playlist, playlist, playlist, playlist, playlist, playlist, playlist, null), meta.map { it.objectId })
        val tracks = "spotify:track:1FakeTrack"
        assertEquals(
            listOf(null, "${tracks}A00000000001", "${tracks}A00000000001", "${tracks}D00000000004", "${tracks}D00000000004", "${tracks}C00000000003", "${tracks}C00000000003", "${tracks}D00000000004", null),
            meta.map { it.track?.uri },
        )
        assertEquals("the queue's next", "${tracks}C00000000003", meta[1].nextUri)
        val first = meta[1].track!!
        assertEquals(listOf("Navn 12", "Navn 13"), listOf(first.name, first.artist))
        assertEquals(240_000L, first.durationMs)
        assertEquals("an empty item (IDLE, the park) is none", null, meta.last().track)
        assertFalse("printed without ids or titles", meta.joinToString().contains("Fake") || meta.joinToString().contains("Navn"))
    }

    @Test
    fun `d54 another service's track is no Spotify track, and absent fields are null`() {
        val plan = SonosEvents.Plan(stua, ip)
        shaken(plan)
        val radio = "[{\"namespace\":\"playbackMetadata:1\",\"groupId\":\"$stua:100\",\"type\":\"metadataStatus\"}," +
            "{\"container\":{\"id\":{\"objectId\":\"vibb-1\"}},\"currentItem\":{\"track\":{\"name\":\"Radio\",\"id\":{\"serviceId\":\"254\",\"objectId\":\"s1234\"}}}}]"
        val m = feed(plan, radio).events.single() as SocketEvent.Metadata
        assertNull(m.track)
        assertNull(m.nextUri)
        assertEquals(OUR_OBJECT_ID, m.objectId)
        val bare = "[{\"namespace\":\"playback:1\",\"groupId\":\"$stua:100\",\"type\":\"playbackStatus\"},{\"playbackState\":\"PLAYBACK_STATE_PLAYING\"}]"
        assertEquals(SocketEvent.Playback("$stua:100", WsPlayback.PLAYING, null, 1L), feed(plan, bare).events.single())
    }

    // -- design 152 §5.2, §5.4, §6 --

    @Test
    fun `d152 our player's volume - subscribed once it is known, at every connection, its answer before the early return, events read`() {
        val plan = SonosEvents.Plan(stua, ip)
        val steps = shaken(plan)
        assertEquals("once, in the handshake", 1, steps.flatMap { it.commands }.count { "playerVolume:1 subscribe" in what(it) })
        assertEquals(stua, header(steps[1].commands.single { "playerVolume" in it })["playerId"]?.jsonPrimitive?.content)
        assertTrue("not acknowledged yet", plan.volumeSubscribed.isEmpty())
        val (ack, five, zero, member, refused) = messages("player_volume.json")
        assertTrue(feed(plan, ack).events.isEmpty())
        assertEquals(setOf(stua), plan.volumeSubscribed)
        assertTrue("the volume is never part of health", plan.healthy)
        assertEquals(listOf(SocketEvent.Volume(stua, 5, muted = false, fixed = false, at = 3L)), feed(plan, five, at = 3L).events)
        assertEquals(0, (feed(plan, zero).events.single() as SocketEvent.Volume).volume)
        assertTrue("a player we never subscribed: dropped", feed(plan, member).events.isEmpty())
        assertTrue("an answer about a player we never asked: nothing", feed(plan, refused).events.none { it is SocketEvent.Volume })
        // a reconnect is a new plan: subscribed again
        assertEquals(1, shaken(SonosEvents.Plan(stua, ip)).flatMap { it.commands }.count { "playerVolume:1 subscribe" in what(it) })
    }

    @Test
    fun `d152 a refused volume subscribe leaves playback's health alone and is one line's fields`() {
        val plan = SonosEvents.Plan(stua, ip)
        shaken(plan)
        val refusal = "[{\"namespace\":\"playerVolume:1\",\"playerId\":\"$stua\",\"response\":\"subscribe\",\"success\":false,\"type\":\"globalError\",\"cmdId\":\"vibb-6\"}," +
            "{\"errorCode\":\"ERROR_UNSUPPORTED_NAMESPACE\"}]"
        val events = feed(plan, refusal).events
        assertTrue(plan.healthy)
        assertTrue(plan.volumeSubscribed.isEmpty())
        assertEquals(listOf(SocketEvent.Error("playerVolume:1", "subscribe", "ERROR_UNSUPPORTED_NAMESPACE")), events)
    }

    @Test
    fun `d152 §5_4 measured - a member's subscribe is refused once and never asked again, the group's volume read while grouped`() {
        // the other branch (a firmware that takes a member's id): every member asked once; the measured refusal ends it
        val plan = SonosEvents.Plan(stua, ip, memberVolumes = true)
        shaken(plan)
        val (joined, _, _) = messages("groups_changed.json")
        val j = feed(plan, joined)
        assertEquals(listOf("playerVolume:1 subscribe", "groupVolume:1 subscribe $stua:100"), j.commands.map(::what))
        assertEquals(kjokken, header(j.commands.first())["playerId"]?.jsonPrimitive?.content)
        val refused = messages("player_volume.json")[4]
        val r = feed(plan, refused)
        assertTrue("no retry", r.commands.isEmpty())
        assertTrue(r.events.single() is SocketEvent.Error)
        assertTrue("the next groups asks nothing again", feed(plan, joined).commands.isEmpty())
        assertFalse(kjokken in plan.volumeSubscribed)

        // the built branch (the default): no member is asked; the group's value is
        val built = SonosEvents.Plan(stua, ip)
        shaken(built)
        assertEquals(listOf("groupVolume:1 subscribe $stua:100"), feed(built, joined).commands.map(::what))
        val (ack, five, four, other) = messages("group_volume.json")
        assertTrue(feed(built, ack).events.isEmpty())
        assertEquals(listOf(SocketEvent.GroupVolume(5, 4L)), feed(built, five, at = 4L).events)
        assertEquals(4, (feed(built, four).events.single() as SocketEvent.GroupVolume).volume)
        assertTrue("another group's: dropped", feed(built, other).events.isEmpty())
        // a lone room subscribes none, and the capture's own groupVolume pushes (the probe's) are never read
        assertTrue(shaken().flatMap { it.commands }.none { "groupVolume" in what(it) })
        val lone = SonosEvents.Plan(stua, ip)
        val events = messages("capture_2026-10-21.json").flatMap { feed(lone, it).events }
        assertTrue(events.none { it is SocketEvent.GroupVolume || it is SocketEvent.Volume || it is SocketEvent.Error })
    }

    @Test
    fun `d152 AM-124 a playbackError of our group - codes, the http status, the current item yes or no - a URL reason is other`() {
        val plan = SonosEvents.Plan(stua, ip)
        shaken(plan)
        val (status, error, withUrl, other) = messages("playback_error.json")
        feed(plan, status)
        val e = feed(plan, error).events.single() as SocketEvent.Error
        assertEquals(SocketEvent.Error("playback:1", "playbackError", "ERROR_PLAYBACK_FAILED", playback = true, httpStatus = 403, reason = "ERROR_HTTP_403", currentItem = true), e)
        val u = feed(plan, withUrl).events.single() as SocketEvent.Error
        assertEquals("other", u.reason)
        assertEquals("another item than the current one", false, u.currentItem)
        assertFalse(u.toString().contains("https:") || u.toString().contains("FAKE"))
        assertTrue("another group's: dropped", feed(plan, other).events.isEmpty())
        // an answer to a command of ours that failed is one line too (the probe's own replies in the captures never are)
        val moved = messages("subscribe_refused.json").single()
        val m = SonosEvents.Plan(stua, ip)
        val hs = messages("handshake.json")
        feed(m, hs[0])
        feed(m, hs[1])
        assertEquals(listOf(SocketEvent.Error("playback:1", "subscribe", "ERROR_INVALID_OBJECT_ID")), feed(m, moved).events)
    }

    @Test
    fun `junk, another shape and an over-size message are dropped unread`() {
        assertNull(SonosEvents.parse("not json"))
        assertNull(SonosEvents.parse("{\"a\":1}"))
        assertNull(SonosEvents.parse("[{}, {}, {}]"))
        assertNull(SonosEvents.parse("[{}, 3]"))
        val big = "[{\"type\":\"groups\"},{\"pad\":\"" + "x".repeat(SonosEvents.MAX_MESSAGE_CHARS) + "\"}]"
        assertNull(SonosEvents.parse(big))
    }
}
