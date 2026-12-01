package me.vibb.music.sonos

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.vibb.music.logic.logCode
import me.vibb.music.logic.logWord

/*
 * The speaker's local event socket, the pure half (design 53 §2.2): the messages, the handshake and
 * what each message means for the session. Ours (GPL-3.0 or later), written from the measurements of
 * `scripts/sonos-ws-probe.py` and `scripts/sonos-play-test.py` on the user's speakers (design 53 §0.1);
 * the sonos-websocket library was read for the handshake, not copied. vibb polls only (§6). Events
 * only: every command still goes over UPnP, and nothing here decides "ours", the advance or a
 * bookmark - an event re-bases the bar, confirms our own verb and wakes a poll. Android-free;
 * SonosEventsTest replays `src/test/resources/sonos/ws/`.
 */

/** A `playbackStatus`'s `playbackState` (`PLAYBACK_STATE_PLAYING` or `PLAYING`). */
enum class WsPlayback {
    BUFFERING,
    PLAYING,
    PAUSED,
    IDLE,
    ;

    /**
     * The UPnP state it stands for (§2.3): PLAYING, PAUSED and IDLE are states; BUFFERING is
     * TRANSITIONING - never a state of its own (G1-d).
     */
    val transport: TransportState
        get() = when (this) {
            PLAYING -> TransportState.PLAYING
            PAUSED -> TransportState.PAUSED_PLAYBACK
            IDLE -> TransportState.STOPPED
            BUFFERING -> TransportState.TRANSITIONING
        }

    companion object {
        fun parse(raw: String?): WsPlayback? {
            val s = raw?.removePrefix("PLAYBACK_STATE_") ?: return null
            return entries.firstOrNull { it.name == s }
        }
    }
}

/**
 * The item id of every DIDL we send (`Didl.kt`'s `<item id="vibb-1" ...>`, vibb's), which the speaker shows as
 * `metadataStatus`'s `container.id.objectId` for our own direct-URI plays (captured 2026-10-21, design 53-d). A hint
 * only: an absent or other id is no evidence, and UPnP's TrackURI stays the verdict (`SonosController.onSocket`).
 */
const val OUR_OBJECT_ID = "vibb-1"

/** One group of a `groups` message. */
data class WsGroup(val id: String, val coordinatorId: String, val playerIds: List<String>)

/** A `playbackStatus`'s `playModes` (design 54 §2.6: a mode we didn't set is followed, never corrected). */
data class WsPlayModes(val repeat: Boolean, val repeatOne: Boolean, val shuffle: Boolean, val crossfade: Boolean)

/**
 * A `metadataStatus`'s Spotify track (design 54 §2.5, §2.8, §2.12): its uri (`spotify:track:<id>`), name, artist and
 * duration - a cross-check of UPnP's, and the title of an unmapped track or a context's live one. Printed without
 * them (design 54 §2.14).
 */
data class WsTrack(val uri: String, val name: String?, val artist: String?, val durationMs: Long?) {
    override fun toString(): String = "WsTrack(${uri.substringBeforeLast(':')}, durationMs=$durationMs)"
}

/**
 * What the socket tells the controller, compact, stamped at receipt ([Playback.at]: the elapsed
 * clock). Never a URL: a `websocketUrl` is read for its player id only and never dialled.
 */
sealed interface SocketEvent {
    /**
     * A `playbackStatus` of the group we subscribed (also the `getPlaybackStatus` reply); [itemId] is the speaker's
     * queue item (a new one with every `SetAVTransportURI`; none at the natural end's IDLE) - design 53-d's "new item".
     * Design 54 §2.5: [queueVersion] (moves only when the queue is edited, §0.3), [playModes] and
     * [previousPositionMs] - cross-checks and wakes only; `previousItemId` is another id space and never read.
     */
    data class Playback(
        val groupId: String,
        val state: WsPlayback,
        val positionMs: Long?,
        val at: Long,
        val itemId: String? = null,
        val queueVersion: String? = null,
        val playModes: WsPlayModes? = null,
        val previousPositionMs: Long? = null,
    ) : SocketEvent

    /**
     * A `metadataStatus` of the group we subscribed: its `container.id.objectId` (design 53-d: our DIDL's item id,
     * [OUR_OBJECT_ID], for a play of ours; design 54: `spotify:playlist:<id>` for a share link's queue) - and, only for
     * a Spotify track (service 9 or a `spotify:` object id, design 54 §2.5), the current [track] and the [nextUri]. Never
     * a picture. Printed without ids or titles (design 54 §2.14).
     */
    data class Metadata(
        val groupId: String,
        val objectId: String?,
        val at: Long,
        val track: WsTrack? = null,
        val nextUri: String? = null,
    ) : SocketEvent {
        override fun toString(): String =
            "Metadata(groupId=$groupId, objectId=${objectId?.substringBeforeLast(':')}, at=$at, track=$track, next=${nextUri != null})"
    }

    /** A `groups` event after the handshake: the group holding our player, and every group. */
    data class Groups(val ourGroupId: String?, val ourCoordinatorId: String?, val members: List<String>, val groups: List<WsGroup>) : SocketEvent

    /** `groupCoordinatorChanged` `GROUP_STATUS_MOVED`: the group now coordinated by [playerId]. */
    data class Moved(val playerId: String?) : SocketEvent

    /** Healthy (open, our group's playback subscribed and its status read, live) or not. */
    data class Health(val healthy: Boolean) : SocketEvent

    /**
     * Design 152 §5.2: a `playerVolume` of a player we subscribed - [room] is our uid for our own player, else the
     * member's player id - stamped at receipt ([at]). [muted] is ignored (our hush mutes at every play); [fixed] logged.
     */
    data class Volume(val room: String, val volume: Int, val muted: Boolean, val fixed: Boolean, val at: Long) : SocketEvent

    /**
     * Design 152 §5.4 (the owner's measurement, 2026-12-01): a `groupVolume` of our group while grouped - the group's value,
     * pushed at the subscribe and at every member's change (10-40 ms). The members' own values aren't pushed (a member's
     * `playerVolume:1` is refused on the coordinator's socket): one differing from the mean we know makes them read.
     */
    data class GroupVolume(val volume: Int, val at: Long) : SocketEvent

    /**
     * Design 152 §6 (AM-124): a `playbackError` of our subscribed group ([playback] true), or any answer to a command of
     * ours with `success: false` - its [namespace] and [command]. Every field is already safe for a release line
     * (`logCode`, `logWord`): [errorCode] and [reason] a code or "other", [httpStatus] a number, [currentItem] whether the
     * error's item is the group's current one (null: the error names none). Never an id, a URL or free text.
     */
    data class Error(
        val namespace: String,
        val command: String,
        val errorCode: String,
        val playback: Boolean = false,
        val httpStatus: Int? = null,
        val reason: String? = null,
        val currentItem: Boolean? = null,
    ) : SocketEvent
}

/**
 * Design 152 §5.4: the members' `playerVolume:1` on our coordinator's socket. Measured 2026-12-01 on the owner's speakers
 * (two grouped): refused for a member's player id, accepted for the coordinator's own. So the refused branch is built -
 * members keep their reads under §5.3's verdict, no subscription is sent for them, and `groupVolume:1` tells when to read
 * them ([SocketEvent.GroupVolume]). True subscribes every member of our group at each `groups` (the other branch, should
 * a firmware accept it); one line to switch.
 */
const val MEMBER_VOLUME_PUSH = false

/** One message: `[header, body]`. */
class WsMessage(val header: JsonObject, val body: JsonObject) {
    fun str(key: String): String? = (header[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    fun bodyStr(key: String): String? = (body[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}

object SonosEvents {
    /** Messages above this are dropped unread (a household's `groups` is a few KB). */
    const val MAX_MESSAGE_CHARS = 64 * 1024

    /** Every `cmdId` we send starts so (design 152 §6: an answer to one of ours is told by it). */
    private const val CMD_PREFIX = "vibb-"

    private val JSON = Json { ignoreUnknownKeys = true }

    /** `[header, body]`, both objects, or null: junk, another shape, over [MAX_MESSAGE_CHARS]. */
    fun parse(text: String): WsMessage? {
        if (text.length > MAX_MESSAGE_CHARS) return null
        val root = runCatching { JSON.parseToJsonElement(text) }.getOrNull() as? JsonArray ?: return null
        if (root.size != 2) return null
        val header = root[0] as? JsonObject ?: return null
        val body = root[1] as? JsonObject ?: return null
        return WsMessage(header, body)
    }

    /** One command as text: `[header + cmdId, body]` (`sonos-ws-probe.py`'s `command`). */
    fun command(cmdId: String, namespace: String?, command: String?, idKey: String? = null, id: String? = null): String =
        buildJsonArray {
            add(
                buildJsonObject {
                    if (namespace != null) put("namespace", namespace)
                    if (command != null) put("command", command)
                    if (idKey != null && id != null) put(idKey, id)
                    put("cmdId", cmdId)
                },
            )
            add(JsonObject(emptyMap()))
        }.toString()

    /** A non-negative millisecond value of [body], or null. */
    private fun millis(body: JsonObject, key: String): Long? = (body[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }

    /** The string at [path] under [element] (objects only), or null. */
    private fun text(element: JsonElement?, vararg path: String): String? {
        var e = element
        for (k in path) e = (e as? JsonObject)?.get(k)
        return (e as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }

    /**
     * A queue item's track when it is Spotify's (design 54 §2.5): `track.id.serviceId` 9 or a `spotify:` object id; its
     * uri, `name`, `artist.name` and `durationMillis`. Anything else (another service, no id) is null.
     */
    private fun spotifyTrack(item: JsonElement?): WsTrack? {
        val track = (item as? JsonObject)?.get("track") as? JsonObject ?: return null
        val uri = text(track, "id", "objectId") ?: return null
        if (text(track, "id", "serviceId") != "9" && !uri.startsWith("spotify:")) return null
        return WsTrack(uri, text(track, "name"), text(track, "artist", "name"), millis(track, "durationMillis"))
    }

    /** The host of a player's `websocketUrl` (`wss`, then `<ip>:1443/...`), for matching only - never dialled. */
    fun wsHost(url: String?): String? {
        val rest = url?.takeIf { it.startsWith("wss:") }?.substringAfter("//", "")?.takeIf { it.isNotEmpty() } ?: return null
        return if (rest.startsWith("[")) rest.substringAfter('[').substringBefore(']') else rest.substringBefore('/').substringBefore(':')
    }

    private fun groupsOf(body: JsonObject): List<WsGroup> = (body["groups"] as? JsonArray).orEmpty().mapNotNull { g ->
        val o = g as? JsonObject ?: return@mapNotNull null
        val id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val coordinator = (o["coordinatorId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val players = (o["playerIds"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        WsGroup(id, coordinator, players)
    }

    /** (id, websocketUrl) of each player. */
    private fun playersOf(body: JsonObject): List<Pair<String, String?>> = (body["players"] as? JsonArray).orEmpty().mapNotNull { p ->
        val o = p as? JsonObject ?: return@mapNotNull null
        val id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        id to (o["websocketUrl"] as? JsonPrimitive)?.contentOrNull
    }

    /** What one message asks of the socket: [commands] to send (in order) and [events] for the controller. */
    data class Step(val commands: List<String> = emptyList(), val events: List<SocketEvent> = emptyList())

    /**
     * The handshake and the subscriptions of one connection (`sonos-ws-probe.py`'s order): the empty
     * command -> the `householdId` -> `groups:1 getGroups` -> our player (the `players[]` entry whose
     * `id` is [uid], else whose `websocketUrl` host is the [ip] we dialled) -> the group it coordinates
     * -> `playback:1 subscribe` and `getPlaybackStatus` (its reply is an event), `playbackMetadata:1 subscribe`
     * (design 53-d: our DIDL's id as an early hint), design 152 §5.2's `playerVolume:1 subscribe` for our player (at every
     * connection, once the player is known; §5.4: the members' too only with [MEMBER_VOLUME_PUSH]), then `groups:1
     * subscribe`. A later `groups` re-subscribes playback only for a group our player coordinates
     * whose id changed (grouped away it would only earn a `MOVED`); our player coordinating none, a
     * refused subscribe or a `MOVED` for it leaves the connection open for `groups` but not [healthy].
     * The volume is extra: never part of [healthy]. Not thread-safe: one connection's reader thread owns it.
     */
    class Plan(private val uid: String, private val ip: String, private val memberVolumes: Boolean = MEMBER_VOLUME_PUSH) {
        private var n = 0
        private var household: String? = null
        private var player: String? = null
        private var groupsSeen = false

        /** The playback group we subscribed, its ack and its first status. */
        private var subscribed: String? = null
        private var acked = false
        private var status = false

        /** Design 152 §5.2: the players whose `playerVolume:1` we asked for, and those the speaker acknowledged. */
        private val volumeAsked = mutableSetOf<String>()
        private val volumeAcked = mutableSetOf<String>()

        /** The last `itemId` of our group (AM-124: whether an error is about the current item). */
        private var lastItem: String? = null

        /** Design 152 §5.4: the group whose `groupVolume:1` we subscribed (our coordinated group while grouped), and its ack. */
        private var groupVolumeOf: String? = null
        private var groupVolumeAcked = false

        /** Design 152 §5.4: our group's volume is pushed - subscribed for the group we coordinate now and acknowledged. */
        val groupVolumeSubscribed: Boolean get() = groupVolumeOf != null && groupVolumeAcked

        /** The player id the speaker gave our uid (null until `getGroups` answered). */
        val playerId: String? get() = player

        /** Our coordinator's playback is subscribed, acknowledged and its status read. */
        val healthy: Boolean get() = subscribed != null && acked && status

        /** Design 152 §5.2: the rooms whose volume push is acknowledged on this connection - our [uid] for our own player. */
        val volumeSubscribed: Set<String> get() = volumeAcked.map(::room).toSet()

        /** A player id as the controller names the room: our uid for our own player. */
        private fun room(playerId: String): String = if (playerId == player) uid else playerId

        private fun next(): String = "$CMD_PREFIX${++n}"

        /** The first command: an empty one, which answers with the household id. */
        fun start(): List<String> = listOf(command(next(), null, null))

        fun receive(m: WsMessage, at: Long): Step {
            if (household == null) {
                val hh = m.str("householdId") ?: return Step()
                household = hh
                return Step(commands = listOf(command(next(), "groups:1", "getGroups", "householdId", hh)))
            }
            val step = route(m, at)
            // design 152 §6 (AM-124): an answer to a command of ours that failed - one safe line's fields
            val refused = refusal(m) ?: return step
            return step.copy(events = step.events + refused)
        }

        private fun route(m: WsMessage, at: Long): Step {
            val type = m.str("type")
            // design 152 §5.2: the volume subscription's answer before the early return below - an ack, or a refusal
            // (logged through [refusal]); it never touches the playback's health
            if (m.str("response") == "subscribe" && m.str("namespace") == "playerVolume:1") return volumeAnswer(m, type, at)
            // design 152 §5.4: the group volume's answer (a refusal is logged through [refusal]); a value it carries counts
            if (m.str("response") == "subscribe" && m.str("namespace") == "groupVolume:1") return groupVolumeAnswer(m, type, at)
            // a subscribe's answer is told by its `response` first (qa-53a-code 7). Captured 2026-10-21 (design 53 §5
            // check 1): an ack is `type: none` with an empty body, the status follows as its own `playbackStatus`; a MOVED
            // is the subscribe's own reply (`success: false`, `type: groupCoordinatorChanged`). Only the answer about OUR
            // playback subscription counts - one for another namespace or another group says nothing of ours, and must
            // never end it (the probe's --all subscribed every group: each other one answered MOVED)
            if (m.str("response") == "subscribe" && m.str("namespace") != "groups:1") {
                val gid = m.str("groupId")
                if (m.str("namespace") != "playback:1" || (gid != null && gid != subscribed)) return Step()
                val ok = (m.header["success"] as? JsonPrimitive)?.booleanOrNull != false
                if (ok) acked = true
                if (!ok) subscribed = null
                return when (type) {
                    "playbackStatus" -> playback(m, at)
                    "groupCoordinatorChanged" -> coordinatorChanged(m)
                    else -> Step()
                }
            }
            return when (type) {
                "groups" -> groups(m)
                "playbackStatus" -> playback(m, at)
                "metadataStatus" -> metadata(m, at)
                "groupCoordinatorChanged" -> coordinatorChanged(m)
                "playerVolume" -> volume(m, at)
                "groupVolume" -> groupVolume(m, at)
                "playbackError" -> playbackError(m)
                else -> Step()
            }
        }

        /** Design 152 §5.4: `groupVolume:1 subscribe`'s answer for the group we asked about: acknowledged or not. */
        private fun groupVolumeAnswer(m: WsMessage, type: String?, at: Long): Step {
            if (m.str("groupId") != groupVolumeOf || groupVolumeOf == null) return Step()
            groupVolumeAcked = (m.header["success"] as? JsonPrimitive)?.booleanOrNull != false
            return if (groupVolumeAcked && type == "groupVolume") groupVolume(m, at) else Step()
        }

        /** Design 152 §5.4: a `groupVolume` of the group we subscribed it for - its value (0..100). */
        private fun groupVolume(m: WsMessage, at: Long): Step {
            val gid = m.str("groupId") ?: return Step()
            if (gid != groupVolumeOf) return Step()
            val v = (m.body["volume"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 0..100 }?.toInt() ?: return Step()
            return Step(events = listOf(SocketEvent.GroupVolume(v, at)))
        }

        /** Design 152 §5.2: `playerVolume:1 subscribe`'s answer for a player we asked about: acknowledged or not. */
        private fun volumeAnswer(m: WsMessage, type: String?, at: Long): Step {
            val p = m.str("playerId")?.takeIf { it in volumeAsked } ?: return Step()
            val ok = (m.header["success"] as? JsonPrimitive)?.booleanOrNull != false
            if (ok) volumeAcked += p else volumeAcked -= p
            return if (ok && type == "playerVolume") volume(m, at) else Step()
        }

        /** Design 152 §5.2: a `playerVolume` of a player we subscribed: its volume (0..100), muted and fixed. */
        private fun volume(m: WsMessage, at: Long): Step {
            val p = m.str("playerId")?.takeIf { it in volumeAsked } ?: return Step()
            val v = (m.body["volume"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 0..100 }?.toInt() ?: return Step()
            fun flag(k: String) = (m.body[k] as? JsonPrimitive)?.booleanOrNull == true
            return Step(events = listOf(SocketEvent.Volume(room(p), v, flag("muted"), flag("fixed"), at)))
        }

        /**
         * Design 152 §6 (AM-124): a `playbackError` of our subscribed group - its `errorCode` and `reason` as codes, its
         * `httpStatus` as a number, its `itemId` only as "the current item: yes/no".
         */
        private fun playbackError(m: WsMessage): Step {
            if (m.str("groupId") != subscribed || subscribed == null) return Step()
            val item = m.bodyStr("itemId")
            val http = (m.body["httpStatus"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            return Step(
                events = listOf(
                    SocketEvent.Error(
                        "playback:1", "playbackError", logCode(m.bodyStr("errorCode")), playback = true, httpStatus = http,
                        reason = logCode(m.bodyStr("reason")), currentItem = item?.let { it == lastItem },
                    ),
                ),
            )
        }

        /** Design 152 §6 (AM-124): an answer with `success: false` to a command of ours (our `cmdId`s): namespace, command and code. */
        private fun refusal(m: WsMessage): SocketEvent.Error? {
            if ((m.header["success"] as? JsonPrimitive)?.booleanOrNull != false) return null
            if (m.str("cmdId")?.startsWith(CMD_PREFIX) != true) return null
            return SocketEvent.Error(logWord(m.str("namespace")), logWord(m.str("response")), logCode(m.bodyStr("errorCode")))
        }

        /** Design 152 §5.2 (§5.4 with [memberVolumes]): `playerVolume:1 subscribe` for each of [players] not asked yet on this connection. */
        private fun subscribeVolumes(players: List<String>): List<String> = players.filter { it !in volumeAsked }.map { p ->
            volumeAsked += p
            command(next(), "playerVolume:1", "subscribe", "playerId", p)
        }

        private fun groups(m: WsMessage): Step {
            val groups = groupsOf(m.body)
            if (player == null) {
                val players = playersOf(m.body)
                player = players.firstOrNull { it.first == uid }?.first ?: players.firstOrNull { wsHost(it.second) == ip }?.first
            }
            val me = player
            val mine = me?.let { p -> groups.firstOrNull { p in it.playerIds } }
            val commands = mutableListOf<String>()
            val coordinated = mine?.takeIf { it.coordinatorId == me }
            if (coordinated == null) {
                subscribed = null
            } else if (coordinated.id != subscribed) {
                subscribed = coordinated.id
                acked = false
                status = false
                commands += command(next(), "playback:1", "subscribe", "groupId", coordinated.id)
                commands += command(next(), "playback:1", "getPlaybackStatus", "groupId", coordinated.id)
                // design 53-d: the metadata only for our DIDL's item id (an early "ours" hint); its answers say nothing of health
                commands += command(next(), "playbackMetadata:1", "subscribe", "groupId", coordinated.id)
            }
            // design 152 §5.2: our player's volume, once it is known (§5.4: and every member of our group, when switched on)
            if (me != null) commands += subscribeVolumes(listOf(me) + if (memberVolumes) mine?.playerIds.orEmpty() else emptyList())
            // design 152 §5.4 (measured 2026-12-01): the group's volume while our coordinated group has members - once per id
            val grouped = coordinated?.takeIf { it.playerIds.size > 1 }
            if (grouped == null) {
                groupVolumeOf = null
                groupVolumeAcked = false
            } else if (grouped.id != groupVolumeOf) {
                groupVolumeOf = grouped.id
                groupVolumeAcked = false
                commands += command(next(), "groupVolume:1", "subscribe", "groupId", grouped.id)
            }
            val first = !groupsSeen
            if (first) {
                groupsSeen = true
                commands += command(next(), "groups:1", "subscribe", "householdId", household)
            }
            val events = if (first) emptyList() else listOf(SocketEvent.Groups(mine?.id, mine?.coordinatorId, mine?.playerIds.orEmpty(), groups))
            return Step(commands, events)
        }

        private fun playback(m: WsMessage, at: Long): Step {
            val gid = m.str("groupId") ?: return Step()
            if (gid != subscribed) return Step() // another group's (none subscribed): not ours to read
            val state = WsPlayback.parse(m.bodyStr("playbackState")) ?: return Step()
            status = true
            m.bodyStr("itemId")?.let { lastItem = it }
            val pos = millis(m.body, "positionMillis")
            val modes = (m.body["playModes"] as? JsonObject)?.let { o ->
                fun flag(k: String) = (o[k] as? JsonPrimitive)?.booleanOrNull == true
                WsPlayModes(flag("repeat"), flag("repeatOne"), flag("shuffle"), flag("crossfade"))
            }
            return Step(
                events = listOf(
                    SocketEvent.Playback(
                        gid, state, pos, at, m.bodyStr("itemId"),
                        queueVersion = m.bodyStr("queueVersion"), playModes = modes, previousPositionMs = millis(m.body, "previousPositionMillis"),
                    ),
                ),
            )
        }

        /**
         * Our group's `metadataStatus`: `container.id.objectId` (design 53-d), and for a Spotify track (design 54 §2.5)
         * `currentItem`'s uri, name, artist and duration and `nextItem`'s uri. Never a picture.
         */
        private fun metadata(m: WsMessage, at: Long): Step {
            val gid = m.str("groupId") ?: return Step()
            if (gid != subscribed || m.str("namespace") != "playbackMetadata:1") return Step()
            val id = text(m.body["container"], "id", "objectId")
            val current = spotifyTrack(m.body["currentItem"])
            val next = spotifyTrack(m.body["nextItem"])?.uri
            return Step(events = listOf(SocketEvent.Metadata(gid, id, at, current, next)))
        }

        private fun coordinatorChanged(m: WsMessage): Step {
            if (m.bodyStr("groupStatus") != "GROUP_STATUS_MOVED") return Step()
            val gid = m.str("groupId")
            if (gid == null || gid == subscribed) subscribed = null
            // the new coordinator's websocketUrl is never connected to: its player id only
            return Step(events = listOf(SocketEvent.Moved(m.bodyStr("playerId"))))
        }
    }
}
