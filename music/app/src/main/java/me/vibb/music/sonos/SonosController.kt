package me.vibb.music.sonos

import kotlinx.coroutines.CancellationException
import me.vibb.music.BuildConfig
import me.vibb.music.logic.Repeat
import me.vibb.music.logic.RoomVolumeState
import me.vibb.music.logic.SonosAnchor
import me.vibb.music.logic.SonosMeasure
import me.vibb.music.logic.VOLUME_HOLD_MS
import me.vibb.music.logic.VolumeAt
import me.vibb.music.logic.VolumeVerdict
import me.vibb.music.logic.advanceIndex
import me.vibb.music.logic.contextStep
import me.vibb.music.logic.groupVolumeDiffers
import me.vibb.music.logic.holdEnd
import me.vibb.music.logic.ownVolumeBase
import me.vibb.music.logic.volumeBase
import me.vibb.music.logic.volumeFact
import me.vibb.music.logic.durationByConsumableId
import me.vibb.music.logic.groupMean
import me.vibb.music.logic.groupMove
import me.vibb.music.logic.groupStep
import me.vibb.music.logic.logFailure
import me.vibb.music.logic.logName
import me.vibb.music.logic.MASH_HOLD_MAX_MS
import me.vibb.music.logic.MASH_QUIET_MS
import me.vibb.music.logic.mashDelay
import me.vibb.music.logic.mashLeading
import me.vibb.music.logic.sonosAnchor
import me.vibb.music.logic.sonosMintCode
import me.vibb.music.logic.AtEnd
import me.vibb.music.logic.Boundary
import me.vibb.music.logic.QueueMap
import me.vibb.music.logic.QueueRead
import me.vibb.music.logic.Retarget
import me.vibb.music.logic.VersionCheck
import me.vibb.music.logic.VersionSource
import me.vibb.music.logic.anchorNearEnd
import me.vibb.music.logic.atEndAction
import me.vibb.music.logic.atEndDelayMs
import me.vibb.music.logic.boundary
import me.vibb.music.logic.foreignPlayMode
import me.vibb.music.logic.foreignPlayModes
import me.vibb.music.logic.itemIndexOf
import me.vibb.music.logic.listedIndexOf
import me.vibb.music.logic.shareLanded
import me.vibb.music.logic.sleepTimerFor
import me.vibb.music.logic.trackSpotifyUri
import me.vibb.music.logic.unmappedTitle
import me.vibb.music.logic.versionCheck
import me.vibb.music.logic.isSpotifyContext
import me.vibb.music.model.Source
import me.vibb.music.spotify.spotifyTarget
import me.vibb.music.spotify.uriOf
import me.vibb.music.model.Entry
import me.vibb.music.model.PlayItem
import me.vibb.music.playback.PauseCause
import me.vibb.music.playback.RendererState
import me.vibb.music.storytel.Mint
import me.vibb.music.storytel.StorytelEndpoints
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The controller side of a Sonos session, ported from palchrb/vibb `pi/daemon.py` (the `_sonos_*`
 * fields and methods: `_sonos_position`, `_sonos_bookmark_now`, `_sonos_play_entry`, `sonos_step` and
 * its worker, `seek` and `_sonos_seek_worker`, `_sonos_command`, `pause`, `unpause`, `play`'s same-tile
 * shortcut, `_sonos_stream_moved`, `_sonos_poller`'s tick, `_renderer_to_box`'s first half, and
 * `status`'s renderer fields; `_sonos_body`'s Storytel branch and `_sonos_known_duration`; MIT
 * License, Copyright (c) 2026 palchrb), reimplemented in Kotlin under the GPL-3.0 (or later) - see
 * NOTICE.md. Design 26a §3.2, §4.2-§4.6, §4.8, §5.2; design 26b §5.1-§5.4 (Storytel on a room).
 *
 * Main-thread state (design 26a §0, QA M2): every method runs on the main thread and returns at once;
 * the SOAP goes through [SonosWork] (the actor) and its result comes back to the main thread in the
 * order the actor ran it. Intent is expressed through the optimistic fields (optTr, optPos, pending),
 * exactly as vibb's daemon does against its sidecar. Pure: the clock, the actor and the bookmark
 * store are injected, so SonosControllerTest drives it with a recording speaker.
 *
 * Positions: the snapshot holds what the speaker MEASURED (plus the duration carry). A seek's target,
 * the pause freeze and the extrapolation are display facts kept beside it, so the bookmark - the
 * only write, [bookmarkNow] - can never persist a guess (QA H3).
 *
 * Design 53 (round 53-a, ours): the speaker's event socket ([onSocket]) confirms our own verbs, re-bases
 * the bar ([sonosAnchor], display only) and wakes confirm polls; every decision - ours, the advance,
 * the follow, grouped away, the bookmark - stays a poll's.
 *
 * Design 53-b (§2.6-§2.9, §2.12, ours): the household's grouping ([topology]: the joiners accepted and capped once,
 * the label, the follow's candidate and the advance guard after a group change), our own "−" on our coordinator
 * ([leaveGroup]) and the group's volume (every room by the same delta, each clamped; [memberVolumes] off the actor).
 */

/** The actor (design 26a §0): SOAP in order on one IO consumer, results back on the main thread. */
interface SonosWork {
    /** Run [job] after everything queued before it; [then] runs on the main thread with its result. */
    fun <T> submit(job: suspend () -> T, then: (Result<T>) -> Unit)

    /** [block] on the main thread after [delayMs] (the seek spacing). */
    fun after(delayMs: Long, block: () -> Unit)
}

/** Where a bookmark goes (`Bookmarks.save`: the item's position, the entry's bookmark, the stored queue). */
interface SonosStore {
    /** The saved place of [itemKey] in ms (vibb's `episode_pos`: 0 when unknown or done). */
    fun savedPosMs(itemKey: String): Long

    /**
     * Persist [posMs] of item [index] ([itemKey]); [durationMs] decides "heard to the end" and is the
     * speaker's own measurement or null; [shownDurationMs] is only for the stored now-playing row.
     * With [force] the write lands before this returns.
     */
    fun save(index: Int, itemKey: String, posMs: Long, durationMs: Long?, shownDurationMs: Long?, force: Boolean)

    /**
     * Design 53-d (qa-53d-code 1): a store bound to the queue the service holds now - a live bookmark that lands after
     * a new pick still writes the old item's place (its position and its entry's bookmark; the stored queue's row only
     * while that queue is still the service's).
     */
    fun pin(): SonosStore = this
}

/**
 * A Storytel book's signed CDN URL, minted at the last moment (design 26b §4.2's one signature:
 * `StorytelAccount.mint`, interruptible on IO). Called only inside a play's actor job; never throws but
 * for its caller's cancellation, which a room's actor never does (qa-26b-merge-code Low 1).
 */
fun interface StorytelMinter {
    suspend fun mint(cid: String, timeoutMs: Long, deadlineMs: Long): Mint
}

/**
 * A Storytel play that got no URL (design 26b §5.1): [code] is [sonosMintCode]'s (`no_audio`,
 * `http_<n>`, `network`, `storytel_off`, `login_refused`, `login_failed`) or `address` (a minted URL
 * a speaker mustn't fetch). 1b's failed play: nothing was sent, no volume touched. No URL in the message.
 */
class StorytelUnavailable(val code: String) : SonosException("storytel url unavailable: $code")

/** What the controller tells its renderer. */
interface SonosHost {
    /** The state moved: refresh the player and report (on the main thread; maybe inside a player handler). */
    fun changed()

    /**
     * A play landed: renderer.json learns the built uri (what a later adopt compares against) - for a
     * Storytel book its marker, never the signed URL ([me.vibb.music.logic.storedUri], design 26b §5.3).
     */
    fun played(itemKey: String, uri: String) {}

    /**
     * Migration follow: renderer.json gets the new room (after the adopt, never before), and the uri
     * the adopt went out with for the item [itemKey] (through `storedUri`, as [played]).
     */
    fun followed(uid: String, name: String?, itemKey: String?, uri: String) {}

    /**
     * A Storytel play got no URL (design 26b §5.1): `no_audio` is the book's item error, under the entry
     * the play was sent for ([entryId], captured at submit - never the service's current one; qa L3).
     */
    fun storytelUnavailable(entryId: Long, itemKey: String, code: String) {}

    /**
     * Design 54 §2.9 (N3): a share link's play landed or its queue was read - renderer.json keeps the target and the
     * queue's `UpdateID`, the next look's baseline.
     */
    fun shared(target: String, updateId: String?) {}

    /**
     * Design 54 §2.12: a context's live track on the room - [uri] and [title] through the store's port the web player
     * reads (`spotify_context.json`); [force]: written before this returns (a hand-off, QA-6).
     */
    fun contextTrack(entryKey: String, uri: String, title: String, force: Boolean) {}

    /** The sleep ramp runs from [volume] (null: it ended, the volume is back). */
    fun ramp(volume: Int?) {}

    /**
     * Whether the phone must stay awake for this session (design 26a §6.3): the wake lock and the
     * Wi-Fi lock are held while true. True on every refresh while it holds, false once when it ends
     * ([SonosController.armedPlaying] defines it).
     */
    fun armedPlaying(playing: Boolean) {}

    /** A `groups` or `MOVED` event (design 53 §2.8): the household's topology is to be read again (debounced). */
    fun groupsChanged() {}

    fun log(message: String) {}
}

/**
 * Design 53 §2.9 (QA 53-4): the rooms in our group's [members] the controller didn't know ([known]: what a start
 * capped, an adopt's or a follow's baseline, our own joins) - joined from outside the app. One rule for the cap and
 * for Q4's acceptance.
 */
fun joiners(known: Set<String>, members: List<String>, ourUid: String): List<String> = members.filter { it != ourUid && it !in known }.distinct()

/** The player's phase (Media3's playback states; mapped in SonosRenderer). */
enum class PlayPhase { IDLE, BUFFERING, READY, ENDED }

/**
 * What the player shows (design 26a §3.2's state table): [positionMs] at [anchorAt]; while [moving]
 * it advances with the clock from there (at most [MAX_EXTRAPOLATE_MS]), never past [durationMs].
 */
data class SonosSpec(
    val phase: PlayPhase,
    val playWhenReady: Boolean,
    val index: Int,
    val positionMs: Long,
    val anchorAt: Long,
    val moving: Boolean,
    val durationMs: Long?,
) {
    fun positionAt(nowMs: Long): Long {
        val p = if (moving) positionMs + (nowMs - anchorAt).coerceIn(0, MAX_EXTRAPOLATE_MS) else positionMs
        return durationMs?.let { p.coerceAtMost(it) } ?: p
    }

    companion object {
        /**
         * vibb never extrapolates past ~60 s of staleness (`_sonos_position`). Design 53-d: under a healthy socket the
         * polls are [SonosSession.POLL_SLOW_MS] apart, so the cap is that plus the freshness slack - a stale snapshot
         * already stops the bar (`position`), the cap never cuts in between two slow polls.
         */
        const val MAX_EXTRAPOLATE_MS = SonosSession.POLL_SLOW_MS + Fields.FRESH_SLACK_MS
    }
}

/** Why a play went out: a start's failure reverts the renderer (§4.2); a step's or an advance's is dropped. */
enum class PlayWhy { START, STEP, ADVANCE }

class SonosController(
    private val transport: SonosTransport,
    private val work: SonosWork,
    private val store: SonosStore,
    private val elapsedMs: () -> Long,
    uid: String,
    name: String?,
    private val host: SonosHost,
    /** The ramp's waits (the actor's clock). */
    private val sleep: suspend (Long) -> Unit,
    /** A volume to put back with the next play: a sleep ramp the process didn't live to finish (§5.2). */
    private var restoreVolume: Int? = null,
    /**
     * Whether anything may start playing now (`playAllowed`: not while the launcher has suspended the
     * app). Every play the controller sends asks first - a skip, an advance, a start (qa-26a-step3a-code H1).
     */
    private val mayPlay: () -> Boolean = { true },
    /**
     * The parent's volume cap in force, 1..99 % (the launcher's `volume_cap_pct`, read live), or
     * null: our own `SetVolume`s never go above it (design 26a §5.3).
     */
    private val cap: () -> Int? = { null },
    /**
     * The uids that sound when [uid] plays (its row's members, the coordinator first; [uid] alone for a
     * room on its own): a start caps them all (design 26a §5.3, qa-26a-corrections M2), a resume hushes them all (AM-129).
     */
    private val members: (String) -> List<String> = { listOf(it) },
    /** A Storytel book's URL, minted inside its play's actor job (design 26b §5.1). */
    private val minter: StorytelMinter = StorytelMinter { _, _, _ -> Mint.NotConfigured },
    /** Design 26b §4.6 (d): the debug switch's fake on 10.0.2.2 may hand the speaker a private literal. */
    private val privateMintAllowed: () -> Boolean = { StorytelEndpoints.privateMintAllowed() },
    /** The speaker's event socket (design 53 §2.2): its health and the liveness rule's hooks. */
    private val events: SonosEventLink = SonosEventLink.NONE,
    /** Wake the poller now: a confirm poll (design 53 §2.3). */
    private val wakePoll: () -> Unit = {},
    /** Our group's other rooms' volumes (design 53 §2.12): set latest-wins and read off our actor. */
    private val memberVolumes: MemberVolumes = MemberVolumes.NONE,
    /**
     * Design 54 §2.9 item 4 (R1.10): the next instant the launcher suspends the music app, epoch ms (the managed config's
     * `suspend_at_s` x 1000; 0 = none) - the speaker's own sleep timer runs to it. Read in the actor's jobs.
     */
    private val suspendAt: () -> Long = { 0L },
    /** The wall clock (epoch ms) the edge is compared with. */
    private val wallMs: () -> Long = System::currentTimeMillis,
) {
    /**
     * The room: the uid we command (a group by its coordinator), and its label. Migration follow moves
     * them. Volatile: a play job behind a mint reads it off the main thread through [mayPlay] (the scope's belt).
     */
    @Volatile
    var uid: String = uid
        private set
    var name: String? = name
        private set

    var entry: Entry? = null
        private set

    /** The queue as the service holds it (`Active.items`, already speaker-playable): never filtered here. */
    var items: List<PlayItem> = emptyList()
        private set

    /** The current index (optimistic while a step is in flight). */
    var index: Int = 0
        private set

    /** A play went out for this queue and no stop, disarm or hand-off since: the speaker is ours to drive. */
    var session: Boolean = false
        private set

    /**
     * After a hand-off or a release: nothing is sent or written any more. Volatile: a play job checks
     * it off the main thread after its mint (design 26b §5.1, M6).
     */
    @Volatile
    var closed: Boolean = false
        private set

    // Not yet started (a queue loaded paused, or an item picked while the speaker isn't playing): where it starts.
    private var startPosMs = 0L
    private var deliberateStart = false

    /** The next play starts [index] at [startPosMs] (not the speaker's own item from its bookmark). */
    private var startPending = false

    /**
     * Bumped by everything that supersedes a play in flight (a load, a clear, a step, a new play): a
     * result of an older generation only says what the speaker now holds (qa-26a-step3a-code H2).
     * Written on the main thread only; an [AtomicLong] so a play job behind a mint reads it on IO (the
     * job's token, design 26b §5.1, M6).
     */
    private val generation = AtomicLong()
    private var gen: Long
        get() = generation.get()
        set(value) = generation.set(value)

    /** A play of ours went out to this uid and succeeded, and no Stop, hand-off or disarm since. */
    var ownsSpeaker: Boolean = false
        private set

    /** The last snapshot: measured values only, plus the duration carry. */
    var snap: Fields? = null
        private set
    private var durFromListing = false

    /** The snapshot is the seed of our own play (nothing measured yet). */
    private var seeded = false
    private var lastOursRel: Double? = null
    private var lastOursDur: Double? = null

    private class Opt(val state: TransportState, val at: Long)

    private class OptPos(val s: Double, val at: Long, val uri: String?)

    /**
     * A play in flight. Design 54 §2.5: a share link's lands on its queue [position] and Spotify [track] (null: a start
     * item not found in the queue, N4), not on the uri ([share]). [startS]: where the play starts (design 152 §6, AM-123:
     * a re-jump goes there again).
     */
    private class Pending(
        val itemKey: String,
        var at: Long,
        var uri: String?,
        val share: Boolean = false,
        var track: String? = null,
        var position: Int? = null,
        val startS: Double = 0.0,
    )

    /**
     * The item actually on the speaker (of entry [entryId]): what the bookmark is about. Design 54: a share link's is the
     * queue's [position] and its Spotify [track] ([uri] the TrackURI once a poll named it); [index] -1 for a track our
     * listing doesn't name (the unmapped look: no bookmark, no advance of ours).
     */
    private class Playing(val entryId: Long?, val index: Int, val itemKey: String, val uri: String, val track: String? = null, val position: Int? = null) {
        /** The speaker's snapshot [s] is this item: by the uri, or for a share link by its queue position and track. */
        fun on(s: Fields): Boolean =
            if (track != null || position != null) trackSpotifyUri(s.uri) == track && track != null && (s.trackNo == null || position == null || s.trackNo == position)
            else normUri(s.uri) == normUri(uri)
    }

    private var optTr: Opt? = null
    private var optPos: OptPos? = null
    private var frozen: OptPos? = null
    private var pending: Pending? = null
    private var playing: Playing? = null
    private var bmHold: BmHold? = null
    private var seekAt = FAR_PAST

    private var stepWant: Int? = null
    private var stepping = false

    /** The held want's start (a seek while it is held, design 151 §4.3), and where it came from (§3 B). */
    private var stepStartS = 0.0
    private var stepFrom: StepFrom? = null

    /** [stepFrom]'s answer, until the [stepTo] it was asked for (the service's next or previous). */
    private var stepAsked: StepFrom? = null

    /** Design 151 §4: the mash - the last press, the first press held since the last send, the hold timer's token. */
    private var pressAt = FAR_PAST
    private var heldSince: Long? = null
    private var mashToken = 0

    /**
     * Design 151 §3 B: a step from the unmapped look - [forward] from queue [position] (the speaker's polled row) to our
     * item [target]; the step's actor job reads `Track` once more and goes from where the speaker is then.
     */
    private class StepFrom(val forward: Boolean, val position: Int, val target: Int)
    private var seekWant: Double? = null
    private var seeking = false
    private var endsNear = 0
    private var adopting = false
    private var fade: AtomicBoolean? = null

    /**
     * "Til slutten" (design 50 §1.2): set, the episode's natural end holds at the next item at 0 - as [advance]'s
     * branch for a play that isn't allowed - and this runs once (then it is cleared). Main thread.
     */
    var holdAtEnd: (() -> Unit)? = null
        set(value) {
            field = value
            // design 54 §2.7: on a share link "Til slutten" is the at-end timer's (dur - pos - 400 ms), armed now
            if (share) rearmAtEnd()
        }

    /**
     * Design 152 §5.3: our own SetVolumes as they went out, stamped in the actor (and the members' sender) right before
     * each - the transport's, the process's one ([OwnVolumes]). Only this controller's count: a set of an earlier
     * renderer, or from before a follow, is older than [ownSince]; a member's dropped base older than its [ownVoid].
     */
    private val own: OwnVolumes get() = transport.own
    private var ownSince = transport.own.seq
    private val ownVoid = mutableMapOf<String, Long>()

    /** A press of ours not yet sent (§5.3 `queued`): its value, the last set's order and the time when it was pressed. */
    private class Queued(val value: Int, val seq: Long, val at: Long)

    /** Per room: the press still waiting in the actor or the members' sender (today's `volOpts` until it goes out). */
    private val queued = mutableMapOf<String, Queued>()

    /** Per room: what the speaker said of its volume (§5.3: the value taken by time, the hold's last in-between one). */
    private val volState = mutableMapOf<String, RoomVolumeState>()

    /** The aux read last handed to the verdict (its time: each read once). */
    private var auxFedAt: Long? = null

    /** A room's `fixed` volume (a line out) logged once. */
    private var fixedLogged = false

    /** Our coordinator's own last set (the lone room's slider and keys): a press not yet sent, else the last that went out. */
    val volOpt: Int? get() = queuedOf(uid) ?: sentOf(uid)?.value

    /** The "Begge"/"Alle" drag in progress (§2.12): its id and the volumes when it began (a drag back restores the balance). */
    private var dragId: Long? = null
    private var dragBase: Map<String, Int> = emptyMap()

    /** The system's slider on a group (§2.12, qa-53b-code 6): the volumes when this slide began, and its last event. */
    private var deviceBase: Map<String, Int> = emptyMap()
    private var deviceAt = FAR_PAST

    /** Per room: bumped by each own set, so a read started before it never replaces it (qa-53b-code 3). */
    private val volGen = mutableMapOf<String, Int>()

    /** Rooms whose last read got no answer: the group's keys don't wait for them again (qa-53b-code 4). */
    private val unread = mutableSetOf<String>()

    // -- design 53-b: the group (§2.6-§2.9) --

    /** Our group's members as the topology last said, coordinator first ([uid] alone while it is no row's coordinator). */
    var groupMembers: List<String> = listOf(uid)
        private set

    /** §2.9 `knownMembers`: the rooms a start capped, the baseline of an adopt or a follow, our own joins - never a joiner. */
    private val knownMembers = mutableSetOf<String>()

    /** No baseline yet (a renderer before its first start), or one owed by an adopt: the next fresh topology is it. */
    private var baselined = false
    private var baselinePending = false

    /** Known rooms that left our group, and when (a follow takes them back: they moved with our stream). */
    private val knownLeft = mutableMapOf<String, Long>()

    /** The rooms our own "+" job is joining now (known though the topology doesn't show them yet; qa-53b-code 13). */
    private val joiningNow = mutableSetOf<String>()

    /**
     * §2.8 (Q4) `acceptedRooms`: the rooms grouped into our session from outside the app during this renderer's life -
     * respected whatever the scope ([sessionAllowed]). Read off the main thread by the scope's belt ([mayPlay]).
     */
    @Volatile
    var accepted: Set<String> = emptySet()
        private set

    /** When an accepted room left our group (it stays accepted for [ACCEPTED_GRACE_MS]: our stream may have followed it). */
    private val acceptedLeft = mutableMapOf<String, Long>()

    /** §2.8's advance guard: our group changed (a `groups` event, a topology, our "−" on our coordinator). */
    private var groupChangedAt = FAR_PAST

    /** The last playWhenReady the player showed: held through a transient (§3.2). */
    private var heldPwr = false
    private var autoFlag = false

    /** The loaded entry's repeat (design 49 §1.9, the service's through `SonosRenderer.setModes`): [advance] wraps or replays. */
    var repeat: Repeat = Repeat.OFF

    /** The queue played to its end on the speaker (the player shows ENDED until a new load). */
    var ended: Boolean = false
        private set
    private var endedFlag = false
    private var lost: Exception? = null
    private var refused: Exception? = null
    private var wasArmedPlaying = false

    /** Our last verb or play: its fast-poll window keeps the locks (§6.3). */
    private var verbAt = FAR_PAST

    // -- design 53: the event socket and the display anchor --

    /** What the bar shows ([sonosAnchor]): re-based by every measurement of ours, display only. */
    private var anchor: SonosAnchor? = null

    /** The socket's last state of our group and when it came (the liveness and disagreement rules). */
    private var wsState: WsPlayback? = null
    private var wsAt = FAR_PAST

    /** A socket state that passed the anchor's gate: the effective transport until a newer poll. */
    private var wsTr: Opt? = null

    /** An IDLE, or a BUFFERING we didn't cause, came since the last ours poll: no socket measurement counts. */
    private var wsBlocked = false

    /** The generation an IDLE asked a confirm poll for. */
    private var idleGen: Long? = null

    /** The socket's last `itemId` of our group (design 53-d: a new one is a new item on the speaker). */
    private var wsItem: String? = null

    /**
     * Design 53-d: a change the socket showed that we didn't cause and the last poll didn't show - [state] (null for a
     * new item: UPnP's TrackURI must change from [fromUri]); polled every [CONFIRM_EVERY_MS] until UPnP agrees or
     * [CONFIRM_UNTIL_MS] after the event.
     */
    private class Confirm(val gen: Long, val state: TransportState?, val newItem: Boolean, val fromUri: String?, val at: Long, val fromTrack: Int? = null) {
        /**
         * A poll that shows it: the state itself, or another TrackURI than before (a takeover, grouped away, a moved
         * stream) - or for a share link's new item another queue position (design 54 N6: a duplicate at the next
         * position has the same uri).
         */
        fun seenIn(s: Fields): Boolean =
            normUri(s.uri) != normUri(fromUri) || (newItem && fromTrack != null && s.trackNo != fromTrack) ||
                (!newItem && state != null && !s.transitioning && s.transport == state)
    }

    private var confirm: Confirm? = null

    /**
     * Design 53-d: our play's early "ours" hint - when it went out and the socket's item then; [meta] once our DIDL's
     * id ([OUR_OBJECT_ID]) came since, [applied] once a parked event of the new item re-based the bar with it.
     */
    private class Early(val sentAt: Long, val itemBefore: String?) {
        var meta = false
        var applied = false
    }

    private var early: Early? = null

    /** The takeover race (§2.3): that generation's one STOPPED near the end decides nothing. */
    private var skipAdvance: Long? = null

    /** An event that came while our answered play settled: the poll that sees it land applies it. */
    private var parked: SocketEvent.Playback? = null
    private var lastWakeAt = FAR_PAST
    private var wakeQueued = false
    private var disagreements = 0

    /** The store as the last [bookmarkNow] found it (qa-53d-code 1: the old queue's, for a live bookmark after a new pick). */
    private var pinned: SonosStore? = null

    /** Key presses waiting for a GetVolume read (qa-53d-code 2): their summed delta. */
    private var keyDelta: Int? = null

    /**
     * Design 152 §6 (AM-123): a share play or jump of ours that landed, watched at +4 s and +8 s for a start that never
     * starts; [rejumpGen] the generation its one re-jump went out for.
     */
    private class Stall(val gen: Long, val uid: String, val position: Int, val landRelS: Double, val startS: Double, val at: Long, val verbAt: Long) {
        var frozenOnce = false
        var frozenAt: Long? = null
    }

    private var stall: Stall? = null
    private var rejumpGen: Long? = null

    /** The last non-forced bookmark from a poll: at most every [BOOKMARK_MIN_MS], unless the transport changed. */
    private var bmAt = FAR_PAST
    private var bmTr: TransportState? = null
    private var bmStream: String? = null

    // -- design 54: a Spotify link in the speaker's own queue (main thread) --

    /** The loaded entry's listing keys in the listing's own order (`Active.listed`): a share link on this room; else null. */
    private var shareKeys: List<String>? = null

    /** A favourites run of one Spotify track (design 54 R2, r12 §3.5): its transfer is `PlayBodies.shareOne`. */
    private var shareOne = false

    /** The loaded entry plays as a share link on this room (design 54 §2.1). */
    private val share: Boolean get() = shareKeys != null

    /**
     * Design 54 §2.12 (round 54-a2'): a context entry on this room - no listing, one synthetic item titled by the live
     * track; [contextTrack] the live track the store holds (`spotify_context.json`), where a start resumes.
     */
    private var shareContext = false
    private var contextTrack: String? = null

    /** The live track (uri, title) last handed to the store (written on a change only, §2.12). */
    private var contextRecorded: Pair<String, String>? = null

    /** A context's step (§2.12): the queue position a press went to, the next press counts from it until it lands. */
    private var ctxBase: Int? = null
    private var ctxWant: Int? = null

    /** A seek while a context's want is held (design 151 §4.3, qa L5): the held jump starts there. */
    private var ctxStartS = 0.0
    private var ctxStepping = false

    /**
     * The map of the last transfer that landed (design 54 §2.3): its entry and room, the target, our listing's track uris
     * now ([listed]) and at the transfer ([readListed]: "the listing changed since the read"), the read and its slots.
     * [reading]: the rest of the queue is still being read (N6: a jump then looks its position up in the actor).
     * [trusted]: the queue's version hasn't moved since by an edit not ours.
     */
    private class QMap(val entryId: Long, var uid: String, val target: String, var listed: List<String>, var read: QueueRead, val readListed: List<String>) {
        var map = QueueMap(listed, read)
        var reading = !read.complete
        var trusted = true

        /** The socket's version a re-read of the `UpdateID` was asked for (N5: once per version). */
        var versionAsked: String? = null

        fun relist(uris: List<String>) {
            listed = uris
            map = QueueMap(uris, read)
        }

        fun reread(r: QueueRead) {
            read = r
            map = QueueMap(listed, r)
            reading = false
        }
    }

    private var qmap: QMap? = null

    /** The unmapped look (Q6, §2.8): the speaker's title for a track of our queue our list doesn't name; null otherwise. */
    var unmappedShown: String? = null
        private set

    /** The socket's `itemId` `playing` was confirmed with (§2.5's pairing): a measurement of another item never counts. */
    private var pairedItem: String? = null

    /** When the socket's `itemId` last changed (the boundary's time, §2.5 step 3); taken by the next confirmed change. */
    private var itemChangedAt: Long? = null

    /** The socket's last play modes (§2.6: a mode we didn't set is followed) and its last Spotify track (the titles). */
    private var wsModes: WsPlayModes? = null
    private var wsTrack: WsTrack? = null

    /** The container last handed to the share classify (§2.5 (a)). */
    private var containerFed: String? = null

    /** The belt's last Pause (§2.9: one per generation and track). */
    private var beltKey: String? = null

    /** qa-54a2-code M3: a takeover cleared our sleep timer (once per play). */
    private var sleepCleared = false

    /** The at-end timer's arming (§2.7): a newer arming, a load or a play voids an older one. */
    private var atEndToken = 0L

    // -- what the renderer reads --

    /** True once per natural advance: the next index change is an automatic one. */
    fun takeAuto(): Boolean = autoFlag.also { autoFlag = false }

    /** True once when the queue played to its end. */
    fun takeEnded(): Boolean = endedFlag.also { endedFlag = false }

    /** A start that failed (once): the renderer reports it and the service goes back to the phone. */
    fun takeLost(): Exception? = lost.also { lost = null }

    /**
     * Once, when a start was refused while our session on this uid plays on: why - "Kan ikke spilles på Sonos", or for a
     * [ShareRefused] "... - spør en voksen" (design 54 §2.13, R2).
     */
    fun takeRefused(): Exception? = refused.also { refused = null }

    private fun opt(now: Long): Opt? = optTr?.takeIf { now - it.at <= SETTLE_MS }

    /**
     * The transport the screens should believe: our own verb's while it is held, else a socket state
     * newer than the last poll (a pause from the Sonos app shows at once, design 53 §2.3), else the
     * speaker's as polled.
     */
    fun effectiveTransport(now: Long): TransportState? = opt(now)?.state ?: wsNewer()?.state ?: snap?.transport

    private fun wsNewer(): Opt? = wsTr?.takeIf { it.at > (snap?.measuredAt ?: FAR_PAST) || awaited(it.state) }

    /**
     * Design 53-d: a PLAYING or PAUSED from the socket we didn't cause that UPnP doesn't show yet (a [confirm] still
     * open: it lags 0.3-2.6 s) - a confirm poll still reading the old state doesn't take the screen back. Once a
     * poll shows it, or the confirm's window ends without one showing it, the poll's word is the speaker's again.
     */
    private fun awaited(state: TransportState): Boolean = confirm?.let { it.gen == gen && !it.newItem && it.state == state } ?: false

    /** The socket's last word is BUFFERING, newer than the last poll: the phase only (§2.3), never the transport. */
    private fun wsBuffering(): Boolean = wsState == WsPlayback.BUFFERING && wsAt > (snap?.measuredAt ?: FAR_PAST)

    /**
     * `status()`'s `playing` (design 26a §3.3): a fresh snapshot, PLAYING, reachable, ours. What the
     * play button, `setNowPlaying` and screen time read; a stale snapshot is not playing.
     */
    fun showsPlaying(now: Long): Boolean {
        val s = snap ?: return false
        return session && s.fresh(now) && effectiveTransport(now) == TransportState.PLAYING && s.reachable && s.ours
    }

    /** `status()`'s `renderer_state`, in its precedence (daemon.py `status`, sonos_grouped.py check 2). */
    fun rendererState(now: Long): RendererState? {
        if (!session) return null
        val s = snap ?: return null
        if (seeded || pending != null) return null
        if (!s.fresh(now)) return RendererState.UNREACHABLE
        return when {
            s.groupedAway -> RendererState.GROUPED_AWAY
            !s.ours && s.foreignUri != null -> RendererState.TAKEN_OVER
            s.lostSession -> RendererState.LOST_SESSION
            else -> null
        }
    }

    /**
     * A play of ours is on its way to the room (PLAN "Connecting…", 2026-10-25): sent and not yet PLAYING - while the kid
     * wants it playing, the player's phase BUFFERING because of our play: its settle (`pending`, from the tap until a
     * poll sees our stream or [SETTLE_MS]; not once the early hint showed the new item on the socket), or after the
     * landing the speaker's TRANSITIONING of our stream within [SETTLE_MS] of the play. Display only - the player's line
     * in place of the time row; it reads the hand-over's state and changes none of it. A failed or dropped play ends the
     * settle, and the existing failure line or message takes over; a rebuffer long after our play is not a hand-over.
     */
    fun connecting(now: Long): Boolean {
        if (closed || !session) return false
        val spec = spec(now)
        if (spec.phase != PlayPhase.BUFFERING || !spec.playWhenReady) return false
        if (pending != null) return true
        val s = snap ?: return false
        return s.reachable && s.fresh(now) && s.ours && s.transitioning && now - playAnsweredAt <= SETTLE_MS
    }

    /** When the last play of ours was answered ([connecting]'s window after the landing; display only). */
    private var playAnsweredAt = FAR_PAST

    /** The volume the slider shows: the room's base (design 152 §5.3); on a group the mean of its rooms (design 53 §2.12). */
    fun deviceVolume(): Int = (groupVolume() ?: volumeOf(uid) ?: 0).coerceIn(0, 100)

    /** Our coordinator plays with other rooms (the topology's view). */
    fun grouped(): Boolean = groupMembers.size > 1

    /** What the app knows of each member's volume (§2.12): each room's base (design 152 §5.3). */
    fun roomVolumes(): Map<String, Int> = groupMembers.mapNotNull { u -> volumeOf(u)?.let { u to it } }.toMap()

    /** The group's value (§2.12): the mean of its rooms' known volumes, two or more of them; null for a lone room. */
    fun groupVolume(): Int? = roomVolumes().takeIf { grouped() && it.size >= 2 }?.let { groupMean(it.values) }

    /**
     * Design 152 §5.3, the base of room [u] - every reader goes through it (the slider, the keys, the group mean,
     * "Begge"/"Alle", the cap): a press not yet sent; during a hold our set; else the newest of our set and the
     * speaker's value by time ([volumeBase]). Our coordinator's last snapshot value when nothing else is known.
     */
    private fun volumeOf(u: String): Int? {
        val now = elapsedMs()
        return volumeBase(queuedOf(u), sentOf(u), settled(u, now), now) ?: (if (u == uid) snap?.volume else null)
    }

    /** §5.3: our last set of [u] as it went out during this controller's life (never one before it, a follow or a drop). */
    private fun sentOf(u: String): VolumeAt? = own.of(u)?.takeIf { it.seq > maxOf(ownSince, ownVoid[u] ?: Long.MIN_VALUE) }?.volumeAt

    /** §5.3 `queued`: a press of [u] until its value went out after it (then [sentOf] is the base). */
    private fun queuedOf(u: String): Int? {
        val q = queued[u] ?: return null
        val s = own.of(u)
        if (s != null && s.seq > q.seq && s.value == q.value) {
            queued.remove(u)
            return null
        }
        return q.value
    }

    /** §5.3: room [u]'s state with a hold that ended taken (an outside change made inside it is never lost). */
    private fun settled(u: String, now: Long): RoomVolumeState {
        val st = volState[u] ?: RoomVolumeState()
        val sent = sentOf(u)
        val end = holdEnd(st, sent, now) ?: return st
        volState[u] = end.state
        if (end.outside) outsideVolume(u, sent?.value, end.state.seen?.value)
        return end.state
    }

    /**
     * Design 152 §5.3: one value the speaker said of room [u] at [at] - an event (its receipt), the aux read or the read
     * before a key press (the actor's time), a member's read (its start) - through the one verdict ([volumeFact]).
     */
    private fun volumeSeen(u: String, value: Int, at: Long) {
        val now = elapsedMs()
        val st = settled(u, now)
        val sent = sentOf(u)
        val from = volumeBase(null, sent, st, at)
        val f = volumeFact(st, sent, value, at)
        volState[u] = f.state
        if (f.verdict == VolumeVerdict.BETWEEN && sent != null) {
            // the hold's end (one timer): what it last saw is taken then, unless something confirmed our set
            work.after((sent.at + VOLUME_HOLD_MS - now).coerceAtLeast(0)) {
                if (closed) return@after
                settled(u, elapsedMs())
                host.changed()
            }
        }
        if (f.outside) outsideVolume(u, from, f.state.seen?.value)
    }

    /**
     * Design 152 §5.3: room [u]'s volume was changed outside the app (the Sonos app, the speaker's buttons) - logged as
     * numbers only. On our coordinator while grouped (QA L5): with the group's volume pushed (`groupVolume:1`) the members
     * are left alone - the owner measured (2026-12-01) that a change on the coordinator alone leaves them as they were,
     * and a member's change shows in the group's value ([groupVolumeEvent], code QA L3). Without it, the members'
     * unconfirmed bases (a press not yet sent, our last set, a read) go unless the push covers them, and they are read now.
     */
    private fun outsideVolume(u: String, from: Int?, to: Int?) {
        host.log("sonos: ${if (u == uid) "the room's" else "a grouped room's"} volume changed outside the app (${from ?: "?"} -> ${to ?: "?"})")
        if (u != uid || !grouped() || events.groupVolumeSubscribed) return
        val live = events.volumeSubscribed
        val stale = groupMembers.filter { it != uid && it !in live }
        for (m in stale) {
            queued.remove(m)
            ownVoid[m] = own.seq
            volState.remove(m)
            unread.remove(m)
        }
        if (stale.isNotEmpty() && session) readNow(stale) { host.changed() }
    }

    /** Why the player stopped wanting to play: ours or the speaker's own pause is USER (the sleep timer ends). */
    fun pauseCause(now: Long): PauseCause =
        if (effectiveTransport(now) == TransportState.PAUSED_PLAYBACK && snap?.ours == true) PauseCause.USER else PauseCause.OTHER

    /**
     * `_sonos_position` (§4.3): a held seek target wins while <= 12 s old and on the same uri, then the
     * pause freeze; otherwise the measured position of OUR stream - plus the one age term while it
     * plays - clamped to the duration. A fresh snapshot of a stream that isn't ours (grouped away,
     * taken over, lost) shows no position and no duration ([hidesPosition], vibb `status`'s
     * ours-gated position, `sonos_grouped.py` check 2: a member's RelTime is the coordinator's); a
     * stale one keeps the last ours values. Before a start: where it will start.
     */
    fun spec(now: Long): SonosSpec {
        val idx = index
        if (items.isEmpty()) return SonosSpec(if (ended) PlayPhase.ENDED else PlayPhase.IDLE, false, 0, 0, now, false, null)
        val listed = items.getOrNull(idx)?.durationMs
        if (!session) {
            val shown = if (startPending) startPosMs else ((lastOursRel ?: 0.0) * 1000).toLong()
            return SonosSpec(if (ended) PlayPhase.ENDED else PlayPhase.IDLE, false, idx, shown, now, false, currentDurS()?.let { (it * 1000).toLong() } ?: listed)
        }
        val s = snap
        val tr = effectiveTransport(now)
        val hidden = hidesPosition(now)
        val dur = if (hidden) null else if (startPending) listed else currentDurS()?.let { (it * 1000).toLong() } ?: listed
        val (pos, anchor, moving) = if (hidden) Triple(0L, now, false) else position(now)
        fun spec(phase: PlayPhase, pwr: Boolean) = SonosSpec(phase, pwr, idx, pos, anchor, moving && pwr, dur)
        val p = pending
        return when {
            // a play in flight: the speaker may still report the old track (its settle window)
            // design 53-d: our DIDL's id and the new item's event on the socket - READY before UPnP confirms (display only)
            p != null -> spec(if (early?.applied == true) PlayPhase.READY else PlayPhase.BUFFERING, opt(now)?.state?.let { it == TransportState.PLAYING } ?: heldPwr)
            s == null -> spec(PlayPhase.BUFFERING, heldPwr)
            // the first failed polls are a transient: BUFFERING keeps the FGS (one failure must never read IDLE)
            !s.reachable -> if (s.failedPolls <= TRANSIENT_FAILURES) spec(PlayPhase.BUFFERING, heldPwr) else spec(PlayPhase.READY, false)
            // the socket's BUFFERING is TRANSITIONING (design 53 §2.3): the phase, never the transport or playWhenReady
            s.transitioning || (wsBuffering() && s.fresh(now) && s.ours) -> spec(PlayPhase.BUFFERING, heldPwr)
            !s.fresh(now) -> spec(PlayPhase.READY, false)
            !s.ours -> spec(PlayPhase.READY, false)
            tr == TransportState.PLAYING -> spec(PlayPhase.READY, true)
            else -> spec(PlayPhase.READY, false)
        }
    }

    /**
     * The speaker answers, just now, with a stream that isn't ours (and no play of ours is settling):
     * its position belongs to someone else's stream - never painted under our title (vibb `status`).
     */
    fun hidesPosition(now: Long): Boolean {
        val s = snap ?: return false
        return session && !startPending && pending == null && !seeded && s.reachable && s.fresh(now) && !s.ours
    }

    /** Called by the renderer after each refresh: the playWhenReady it showed (held through transients). */
    fun shown(spec: SonosSpec) {
        heldPwr = spec.playWhenReady
        lockFor(armedPlaying(spec, elapsedMs()))
    }

    /**
     * The wake and Wi-Fi locks' rule (design 26a §6.3, QA H1): an FGS keeps the network in Doze but
     * not the CPU, and the poller (every bookmark) needs both. True while a session of ours is
     * driven and - the player shows it playing (PLAYING, or held through the first failed polls,
     * §3.2), or a play, a step or a seek is in flight, or we sent a verb or a play less than
     * [SonosSession.VERB_FAST_MS] ago (the window the session polls fast in, so the pause or resume
     * is confirmed; the tail's fast window is PLAYING's own). False when it shows paused (once the
     * verb window is over), stopped, ended, unreachable past the transient, disarmed, handed off or
     * closed - the switch home and the release say so at once.
     */
    fun armedPlaying(spec: SonosSpec, now: Long): Boolean =
        !closed && session && (spec.playWhenReady || pending != null || stepping || seeking || now - verbAt < SonosSession.VERB_FAST_MS)

    /** True is re-asserted on every refresh (the holder renews its timeout only on these, qa-26a-step3b-code L3); false once, on the change. */
    private fun lockFor(want: Boolean) {
        if (!want && !wasArmedPlaying) return
        wasArmedPlaying = want
        host.armedPlaying(want)
    }

    private fun currentDurS(): Double? {
        val s = snap ?: return lastOursDur
        return if (s.ours) s.durS?.takeIf { it > 0 } ?: lastOursDur else lastOursDur
    }

    /** (position ms at anchor, anchor, moving). */
    private fun position(now: Long): Triple<Long, Long, Boolean> {
        if (startPending) return Triple(startPosMs, now, false) // an item picked while the speaker holds another
        val s = snap
        optPos?.let { o -> if (now - o.at <= SEEK_HOLD_MS && o.uri == s?.uri) return Triple((o.s * 1000).toLong(), now, false) }
        frozen?.let { f -> if (opt(now)?.state == TransportState.PAUSED_PLAYBACK) return Triple((f.s * 1000).toLong(), now, false) }
        // design 53 §2.4: the anchor every measurement of ours re-bases (a poll's RelTime + 0.5 s, an event's exact
        // position); a play or a step in flight keeps the old one until its seed (the speaker may still play the old item)
        val a = anchor
        val last = a?.posMs ?: ((lastOursRel ?: 0.0) * 1000).toLong()
        if (s == null || !s.ours || a == null) return Triple(last, now, false)
        if (!s.fresh(now)) return Triple(a.posMs, now, false)
        val o = opt(now)
        return when {
            // one age term from the measurement's own instant (vibb summed two clocks across its process split)
            a.moving && o?.state != TransportState.PAUSED_PLAYBACK -> Triple(a.posMs, a.at, true)
            // our resume while the speaker still reads PAUSED: it plays from our verb on
            !a.moving && o?.state == TransportState.PLAYING -> Triple(a.posMs, maxOf(o.at, a.at), true)
            else -> Triple(a.posMs, now, false)
        }
    }

    /** What the anchor is about: the generation, the item on the speaker and its uri, the last deliberate seek or start. */
    private fun anchorKey(): String = "$gen|${playing?.itemKey}|${playing?.uri?.let(::normUri)}|$seekAt"

    /**
     * A measurement of our stream re-bases the anchor ([sonosAnchor]); [poll]: `RelTime` truncates, so
     * its display value is half a second on (display only, never a [Fields] value the bookmark reads).
     */
    private fun measure(posMs: Long, at: Long, moving: Boolean, poll: Boolean, seed: Boolean = false) {
        // a seed is no measurement: its own key, so the first real one after a play is taken at once
        val key = if (seed) anchorKey() + "|seed" else anchorKey()
        anchor = sonosAnchor(anchor, SonosMeasure(if (poll) posMs + POLL_HALF_MS else posMs, at, moving, key))
    }

    // -- the queue --

    /**
     * A new queue (`Active.items` - the speaker-playable ones; §4.2), started by [play]. [startMs] is
     * where it starts; starting below the item's saved place is a deliberate restart (QA L4: the
     * regression guard must not keep the old bookmark against the kid's own choice).
     */
    fun load(entry: Entry, items: List<PlayItem>, startIndex: Int, startMs: Long, listed: List<String>? = null, one: Boolean = false, contextTrack: String? = null) {
        if (closed) return
        // qa-53d-code 1: the old item's place from a live read when the last measurement is old (the service already
        // switched its queue, so the store the last bookmarkNow saw)
        pinned?.let { bookmarkLiveFirst(it) }
        val same = this.entry?.id == entry.id
        this.entry = entry
        this.items = items
        // design 54 R2: a Spotify entry on a room is a share link - its listing's keys (a favourites run: its one track)
        shareContext = entry.source == Source.SPOTIFY && isSpotifyContext(entry) && !one
        this.contextTrack = contextTrack?.takeIf { shareContext }
        contextRecorded = null
        ctxBase = null
        ctxWant = null
        shareKeys = if (shareContext) emptyList() else if (entry.source == Source.SPOTIFY) (if (one) items.map { it.key } else listed ?: items.map { it.key }) else null
        shareOne = one
        // §2.3: a load of the same entry keeps the read, its slots rebuilt for the listing now - re-read, never re-added
        // (qa-54a2-code M1: only a map of this entry's own target - never a heart's one-track map)
        qmap = qmap?.takeIf { same && share && !one && it.target == shareTarget() }?.also { it.relist(listedUris()) }
        unmappedShown = null
        atEndToken++
        index = if (items.isEmpty()) 0 else startIndex.coerceIn(items.indices)
        startPosMs = startMs.coerceAtLeast(0)
        deliberateStart = items.getOrNull(index)?.let { startPosMs < store.savedPosMs(it.key) } ?: false
        startPending = true
        gen++
        session = false
        // what the speaker holds stays known (a failed start must not lose it); its index is this queue's
        playing = playing?.let { p -> Playing(p.entryId, if (p.entryId == entry.id) items.indexOfFirst { it.key == p.itemKey } else -1, p.itemKey, p.uri, p.track, p.position) }
        // design 54 (qa-54a2-code L6): a share link's item from its queue position through the map, not the key's first copy
        if (share) mappedIndex(playing?.position, playing?.track)?.let { i -> playing = playing?.let { Playing(it.entryId, i, items[i].key, it.uri, it.track, it.position) } }
        pending = null
        optTr = null
        optPos = null
        frozen = null
        bmHold = null
        dropHeld()
        seekWant = null
        endsNear = 0
        ended = false
        endedFlag = false
        anchor = null
        forgetEvents()
        host.changed()
    }

    /** Shuffle on Sonos keeps the current item playing; [after] follow it (the service's order). */
    fun reorder(keep: Int, after: List<PlayItem>) {
        val current = items.getOrNull(keep) ?: return
        items = listOf(current) + after
        index = 0
        playing = playing?.let { Playing(it.entryId, if (it.index >= 0) 0 else -1, it.itemKey, it.uri, it.track, it.position) }
        // design 151 §4 (qa L1): a held want is an index of the old order - the kept item is now 0, any other want goes
        stepAsked = null
        stepFrom = null
        stepWant?.let { w ->
            if (w == keep) {
                stepWant = 0
            } else {
                dropHeld()
                if (!stepping) pending = null
            }
        }
        host.changed()
    }

    /** The queue is over (the service's `queueEnded`, or a clear): nothing more to show. */
    fun clear() {
        items = emptyList()
        qmap = null
        unmappedShown = null
        atEndToken++
        index = 0
        gen++
        session = false
        startPending = false
        playing = null
        pending = null
        optTr = null
        dropHeld()
        anchor = null
        forgetEvents()
        host.changed()
    }

    /**
     * A session found alive at start (design 26a §4.7, `_sonos_poller`'s adopt-on-start): the
     * transport has adopted it (bookkeeping, zero transport commands) and [live] is its one classify.
     * The queue is the stored entry's, speaker-playable, at [idx] (the item whose uri the speaker
     * plays); the duration comes from the listing when the speaker reports none (durFromListing:
     * it never decides "heard to the end"). Nothing is sent: a playing speaker plays on, a paused
     * one stays paused.
     */
    fun adopt(
        entry: Entry,
        items: List<PlayItem>,
        idx: Int,
        uri: String,
        live: Fields,
        listed: List<String>? = null,
        one: Boolean = false,
        mapped: Boolean = true,
        contextTrack: String? = null,
    ) {
        if (closed || idx !in items.indices) return
        this.entry = entry
        this.items = items
        index = idx
        gen++
        startPending = false
        session = true
        ownsSpeaker = true
        ended = false
        shareContext = entry.source == Source.SPOTIFY && isSpotifyContext(entry) && !one
        this.contextTrack = contextTrack?.takeIf { shareContext }
        contextRecorded = null
        ctxBase = null
        ctxWant = null
        shareKeys = if (shareContext) emptyList() else if (entry.source == Source.SPOTIFY) (if (one) items.map { it.key } else listed ?: items.map { it.key }) else null
        shareOne = one
        qmap = null
        // design 54 §2.9: a share session's item is the live track (found from its uri, its index corrected from Track
        // once learnQueue has read the slots); one our list doesn't name keeps the stored item with the unmapped look
        playing = if (share) {
            // a context's one item is always the live track's (§2.12)
            val m = mapped || shareContext
            Playing(entry.id, if (m) idx else -1, if (m) items[idx].key else "", live.uri.orEmpty(), live.trackSpotifyUri, live.trackNo)
        } else {
            Playing(entry.id, idx, items[idx].key, uri)
        }
        unmappedShown = if (share && !mapped && !shareContext) live.trackTitle.orEmpty() else null
        pending = null
        optTr = null
        optPos = null
        frozen = null
        bmHold = null
        dropHeld()
        seekWant = null
        endsNear = 0
        anchor = null
        forgetEvents()
        // design 53 §2.9: the first fresh topology after the adopt is the baseline - nothing sent, volumes left as the
        // household set them; read now (qa-53b-code 2: never the cache as an earlier process left it)
        baselinePending = true
        host.groupsChanged()
        accept(live)
        pairedItem = null
        host.log("sonos: adopted a live session on start [${idx + 1}/${items.size}] ${if (share) "" else logName(items[idx].title, BuildConfig.DEBUG)}")
        // design 54 §2.9: the map from adoptLive's read (reads only) - its baseline only now the adopt kept the session
        if (share) learn()
        host.changed()
    }

    // -- verbs (§4.5) --

    /**
     * The player's play (playpause's resume side, `_sonos_command`): not ours-and-live -> a full start
     * from the bookmark (a STOPPED speaker has no position to resume from, so a bare resume would
     * restart the track at 0); PAUSED -> one resume; PLAYING -> nothing.
     */
    fun playPause() {
        if (closed || items.isEmpty()) return
        if (!session || startPending) return start()
        val now = elapsedMs()
        // design 151 §4.3: a want the mash holds goes now (the last intent wins)
        if (wantHeld) {
            flushHeld()
            host.changed()
            return
        }
        if (pending != null) {
            // a play in flight is the answer - unless a pause went after it: the last intent wins (L3)
            if (opt(now)?.state == TransportState.PAUSED_PLAYBACK) resume(fallback = false)
            host.changed()
            return
        }
        val s = snap
        val live = s != null && s.fresh(now) && s.ours && (effectiveTransport(now)?.live == true)
        when {
            !live -> restart()
            effectiveTransport(now) == TransportState.PAUSED_PLAYBACK -> resume(fallback = false)
            else -> Unit
        }
        host.changed()
    }

    /**
     * A tap on the loaded entry (`play()`'s same-tile shortcut, sonos_same_tile.py): only a steady
     * live session of ours - fresh, ours, its item known, nothing settling - is trusted: PLAYING ->
     * nothing is sent, PAUSED -> one resume. Anything else (stale, grouped away, a press in flight)
     * is a full start to OUR OWN uid, never the coordinator: the transfer is the heal.
     */
    fun playTile() {
        if (closed || items.isEmpty()) return
        if (!session || startPending) return start()
        // design 151 §4.3: a want the mash holds goes now - the tile never transfers over it
        if (wantHeld) {
            flushHeld()
            host.changed()
            return
        }
        val now = elapsedMs()
        val s = snap
        val settling = pending != null || opt(now) != null
        // design 54 §2.4: a share link's tap with the map untrusted is the re-sync - the transfer heals, never swallowed
        val steady = s != null && s.fresh(now) && s.ours && !seeded && !settling && playing?.index == index && (!share || mapTrusted())
        when {
            steady && s!!.transport == TransportState.PLAYING -> Unit
            steady && s!!.transport == TransportState.PAUSED_PLAYBACK -> resume(fallback = true)
            else -> restart()
        }
        host.changed()
    }

    /**
     * The first play of a loaded queue, or of an item picked while the speaker wasn't playing, at its
     * planned place; after a session (a stop, a disarm) a full start from the bookmark.
     */
    private fun start() {
        if (startPending) playIndex(index, startPosMs / 1000.0, deliberateStart, PlayWhy.START) else restart()
        host.changed()
    }

    /** A full start of the current item from its saved place (`sonos_start_target`'s bookmark). */
    private fun restart() {
        val item = items.getOrNull(index) ?: return
        // design 54 §2.4: for a share link always a transfer (the heal)
        playIndex(index, store.savedPosMs(item.key) / 1000.0, deliberate = false, PlayWhy.START, transfer = share)
    }

    /** One resume; [fallback]: a refusal falls through to the full start - the transfer is the heal (same tile, L2). */
    private fun resume(fallback: Boolean) {
        if (!mayPlay()) return host.log("sonos: resume refused - playing isn't allowed now")
        val now = elapsedMs()
        // the liveness rule (design 53 §2.2, N3): a resume on a confirmed PAUSED owes an event
        val owes = socketAgrees(TransportState.PAUSED_PLAYBACK, now)
        verbAt = now
        optTr = Opt(TransportState.PLAYING, now)
        frozen = null
        val target = uid
        val g = gen
        work.submit({ transport.resume(target) }) { r ->
            r.exceptionOrNull()?.let {
                host.log("sonos: resume failed (${failureReason(it)})")
                optTr = null
                if (fallback && g == gen && !closed) restart()
            }
            if (owes && r.getOrNull() == true) events.owed(now, elapsedMs())
            host.changed()
        }
    }

    /**
     * `pause()`: ours-gated on the raw snapshot (grouped away or taken over, the speaker carries
     * someone else's stream and is not ours to pause); the bookmark first, then the verb, with the
     * extrapolated position frozen for the screen only.
     */
    fun pause() {
        if (closed || !session) return
        // design 151 §4.3: a want the mash holds isn't sent - it waits for the next play; the pause goes to what plays
        val inFlight = stepBusy
        if (wantHeld) holdForPlay()
        // a play in flight is ours: its pause follows it through the actor
        if (pending == null && !inFlight && snap?.ours != true) return
        val now = elapsedMs()
        bookmarkNow(force = false)
        // the liveness rule (design 53 §2.2, N3): a pause on a confirmed PLAYING owes an event; one while paused doesn't
        val owes = pending == null && socketAgrees(TransportState.PLAYING, now)
        if (effectiveTransport(now) == TransportState.PLAYING) {
            frozen = OptPos(spec(now).positionAt(now) / 1000.0, now, snap?.uri)
        }
        optTr = Opt(TransportState.PAUSED_PLAYBACK, now)
        verbAt = now
        val target = uid
        work.submit({ transport.pause(target) }) { r ->
            r.exceptionOrNull()?.let {
                host.log("sonos: pause failed (${failureReason(it)})")
                optTr = null
                frozen = null
            }
            if (owes && r.getOrNull() == true) events.owed(now, elapsedMs())
            host.changed()
        }
        host.changed()
    }

    /**
     * The socket and a fresh ours poll agree on the state ([tr] when given) - the liveness rule owes an
     * event only for a verb against a confirmed state (design 53 §2.2, revision check N3).
     */
    private fun socketAgrees(tr: TransportState?, now: Long): Boolean {
        val ws = wsState ?: return false
        val s = snap ?: return false
        if (!events.healthy || ws == WsPlayback.BUFFERING || !s.fresh(now) || !s.ours || s.transitioning) return false
        return ws.transport == s.transport && (tr == null || s.transport == tr)
    }

    /** The player's stop: the bookmark, then Stop when the stream is ours; the session is over. */
    fun stop() {
        if (closed || !session) return
        bookmarkNow(force = true)
        bookmarkLiveFirst(store)
        val ours = snap?.ours == true
        endSession()
        ownsSpeaker = false
        if (ours) {
            val target = uid
            work.submit({ transport.stop(target) }) { r ->
                r.exceptionOrNull()?.let { host.log("sonos: stop failed (${failureReason(it)})") }
                host.changed()
            }
        }
        host.changed()
    }

    private fun endSession() {
        session = false
        pending = null
        optTr = null
        optPos = null
        frozen = null
        dropHeld()
        seekWant = null
        forgetEvents()
    }

    /** What the socket said before this play, load or end (design 53 §2.3): never carried across one. */
    private fun forgetEvents() {
        wsTr = null
        wsBlocked = false
        idleGen = null
        skipAdvance = null
        parked = null
        confirm = null
        early = null
    }

    /**
     * `seek` (§4.5): an absolute target clamped short of the end (`SEEK_TAIL_S`); no duration (a live
     * stream, a stale snapshot) refuses it. Coalesced, latest wins, 0.7 s between SOAPs; the target is
     * held for the screen ([optPos]) and never written into the snapshot or the bookmark. A deliberate
     * seek releases the refused-seek hold and opens the regression guard.
     */
    fun seek(ms: Long) {
        if (closed || items.isEmpty()) return
        val now = elapsedMs()
        if (!session || startPending) {
            startPosMs = ms.coerceAtLeast(0)
            deliberateStart = items.getOrNull(index)?.let { startPosMs < store.savedPosMs(it.key) } ?: false
            startPending = true
            host.changed()
            return
        }
        // design 151 §4.3: a want the mash holds goes now, from that start (clamped by its listed duration)
        stepWant?.let { want ->
            val durS = items.getOrNull(want)?.durationMs?.let { it / 1000.0 }
            stepStartS = if (durS == null) 0.0 else (ms / 1000.0).coerceAtMost(durS - SEEK_TAIL_S).coerceAtLeast(0.0)
            flushHeld()
            host.changed()
            return
        }
        if (ctxWant != null) {
            // qa L5: never a seek of the track in flight - the held jump goes now and starts there
            ctxStartS = (ms / 1000.0).coerceAtLeast(0.0)
            flushHeld()
            host.changed()
            return
        }
        val s = snap?.takeIf { it.fresh(now) } ?: return host.log("seek refused: nothing fresh")
        val dur = currentDurS() ?: return host.log("seek refused: live (no duration)")
        val target = (ms / 1000.0).coerceAtMost(dur - SEEK_TAIL_S).coerceAtLeast(0.0)
        seekWant = target
        optPos = OptPos(target, now, s.uri)
        frozen = null
        bmHold = null
        seekAt = now
        verbAt = now
        if (!seeking) {
            seeking = true
            seekNext()
        }
        host.changed()
    }

    private fun seekNext() {
        val want = seekWant
        if (want == null || closed || !session) {
            seeking = false
            seekWant = null
            return
        }
        seekWant = null
        val target = uid
        work.submit({ transport.seek(want, target) }) { r ->
            r.exceptionOrNull()?.let { host.log("sonos: seek failed (${failureReason(it)}) - the poller re-reads the truth") }
            // pace outside the actor; latest-wins keeps the final target
            work.after(SEEK_SPACING_MS) { seekNext() }
        }
    }

    /**
     * Another item (`sonos_step`, §4.5): while the speaker plays, the index flips at once
     * (optimistic) and one worker plays the LATEST wanted index from 0 (`playIndex(want, 0,
     * deliberate)`), a mash costing one play per settled want. While it doesn't play (paused,
     * stopped, stale, before a start) or nothing may play, a skip only moves where the next play
     * starts ([ms]): a skip on a paused phone stays paused too, and a headset's "next" after a time
     * rule must not start the speaker (qa-26a-step3a-code H1).
     */
    fun stepTo(idx: Int, ms: Long) {
        val asked = stepAsked.also { stepAsked = null }
        if (closed || idx !in items.indices) return
        val now = elapsedMs()
        if (!session || effectiveTransport(now) != TransportState.PLAYING || !mayPlay()) {
            gen++
            index = idx
            startPosMs = ms.coerceAtLeast(0)
            deliberateStart = startPosMs < store.savedPosMs(items[idx].key)
            startPending = true
            dropHeld()
            pending = null
            optPos = null
            frozen = null
            host.changed()
            return
        }
        // qa-53d-code 1: under the slow check the last measurement may be a minute old - the old item's place first
        bookmarkLiveFirst(store)
        gen++
        pending = Pending(items[idx].key, now, null)
        // design 151 §4.2: the leading press plays at once; later ones are held and coalesce (latest wins)
        val leading = mashLeading(now, pressAt, busy = stepBusy || wantHeld)
        pressAt = now
        stepWant = idx
        stepStartS = 0.0
        // qa nit a: an answer whose step never came (the service's goTo returned early) is stale once the row moved
        stepFrom = asked?.takeIf { it.target == idx && it.position == playing?.position }
        index = idx
        endsNear = 0
        optPos = null
        frozen = null
        pressed(leading, now)
        host.changed()
    }

    /** A step's or a context step's press (design 151 §4.2): [leading] sends now, else the want is held. */
    private fun pressed(leading: Boolean, now: Long) {
        flushNow = false
        if (leading) return sendHeld()
        if (heldSince == null) heldSince = now
        stepSoon()
    }

    private val stepBusy: Boolean get() = stepping || ctxStepping
    private val wantHeld: Boolean get() = stepWant != null || ctxWant != null

    /**
     * Design 151 §4.2: the held want goes once nothing is in flight and [MASH_QUIET_MS] passed since the latest press, or
     * [MASH_HOLD_MAX_MS] since the first held one - one timer ([mashToken]); a press in flight waits for its landing,
     * which looks again.
     */
    private fun stepSoon() {
        if (stepBusy || !wantHeld) return
        val wait = if (flushNow) 0L else mashDelay(elapsedMs(), pressAt, heldSince, leading = false)
        if (wait <= 0) return sendHeld()
        val token = ++mashToken
        work.after(wait) { if (token == mashToken) sendHeld() }
    }

    private fun sendHeld() {
        if (stepBusy) return
        heldSince = null
        flushNow = false
        mashToken++
        if (ctxWant != null) ctxNext() else stepNext()
    }

    /** Play, the tile or a seek while a want is held (§4.3): it goes now, or at the landing of the play in flight. */
    private fun flushHeld() {
        flushNow = true
        stepSoon()
    }

    /** [flushHeld]'s want goes without the quiet - that want only: a press after it keeps the quiet rule (qa nit c). */
    private var flushNow = false

    /** No want any more (§4.3: a load, a stop, a step while not playing, the session's end): the timer dropped. */
    private fun dropHeld() {
        stepWant = null
        stepStartS = 0.0
        stepFrom = null
        ctxWant = null
        ctxStartS = 0.0
        heldSince = null
        flushNow = false
        mashToken++
    }

    /**
     * A pause while a want is held (§4.3): not sent - its pending dropped, the index on it at 0 for the next play (a
     * context's want just goes); the pause goes to what plays.
     */
    private fun holdForPlay() {
        val want = stepWant
        if (want != null && want in items.indices) {
            index = want
            startPosMs = 0
            deliberateStart = 0 < store.savedPosMs(items[want].key)
            startPending = true
        }
        if (ctxWant != null) ctxBase = null
        pending = null
        dropHeld()
    }

    private fun stepNext() {
        val want = stepWant
        if (want == null || closed || !session) {
            stepping = false
            dropHeld()
            return
        }
        val start = stepStartS
        val from = stepFrom
        stepWant = null
        stepStartS = 0.0
        stepFrom = null
        stepping = true
        // MUST NOT wedge: whatever happens, the play's done looks at the next want (vibb field 2026-09-01)
        playIndex(want, start, deliberate = true, PlayWhy.STEP, from = from) {
            stepping = false
            stepSoon()
        }
    }

    /**
     * Design 151 §3 B: next or previous while the speaker plays a row of our share link's queue our list doesn't name
     * (the unmapped look): our item whose slot comes first after the row, or last before it (past the ends, the usual
     * wrap) - the step then goes from where the speaker really is, never `index` ± 1. Null for every other case (a press
     * in flight, a context, a heart's one track, no trusted map read whole): the service's own rule.
     */
    fun stepFrom(forward: Boolean): Int? {
        stepAsked = null
        if (closed || !share || shareContext || shareOne || pending != null || unmappedShown == null) return null
        val p = playing?.takeIf { it.index < 0 }?.position ?: return null
        val m = qmap?.takeIf { it.entryId == entry?.id && it.uid == uid && it.trusted && !it.reading } ?: return null
        val itemKeys = items.map { it.key }
        val keys = shareKeys.orEmpty()
        val li = m.map.stepListed(p, forward) { itemIndexOf(itemKeys, keys, it) != null } ?: return null
        val idx = itemIndexOf(itemKeys, keys, li) ?: return null
        stepAsked = StepFrom(forward, p, idx)
        return idx
    }

    /** The unmapped look holds and no press is in flight: our [index] is a place near the speaker's row, not what plays. */
    val unmappedNow: Boolean get() = unmappedShown != null && playing?.index == -1 && pending == null

    /**
     * `_sonos_play_entry` (§4.2): the body built ONCE, the play in the actor; on success the index is
     * confirmed (unless a newer press is on the screen), pending and optTr hold against the old track's
     * polls, the snapshot is seeded at the start position (shown, never bookmarked), and a refused
     * start-seek arms the bounded hold. A deliberate restart stamps [seekAt].
     */
    private fun playIndex(idx: Int, startS: Double, deliberate: Boolean, why: PlayWhy, transfer: Boolean = false, from: StepFrom? = null, done: () -> Unit = {}) {
        if (!mayPlay()) {
            host.log("sonos: a play refused - playing isn't allowed now")
            // design 151 §4.2 (qa M1): a held step refused at its send - its pending (never answered) would hold the
            // poll at the settle; the want waits for the next play at its place, as a dropped play does
            if (why == PlayWhy.STEP && pending?.let { it.uri == null } == true) dropped(idx, startS, deliberate)
            done()
            return
        }
        // design 54 R2 (QA-3): a share link branches before PlayBodies.build, which refuses Spotify
        if (share) return playShareIndex(idx, startS, deliberate, why, done, transfer, from)
        val e = entry
        val item = items.getOrNull(idx)
        // art = null: the phone holds only hashes (a listing's `art`, the library's `cover`) the server serves
        // to the phone's bearer - no http URL a speaker could fetch, so vibb's http-only rule yields nothing
        // (design 53 §0.3, §2.1)
        val body = if (e != null && item != null) PlayBodies.build(e, item, uid, startS, art = null) else null
        if (body == null || item == null) {
            host.log("sonos: nothing a speaker can play at ${idx + 1}")
            failed(why, SonosException("nothing-remote-playable"))
            done()
            return
        }
        val now = elapsedMs()
        val g = ++gen
        val entryId = e?.id
        startPending = false
        session = true
        ended = false
        verbAt = now
        if (deliberate) seekAt = now
        index = idx
        // the liveness rule (design 53 §2.2, N3): a new item against a state the socket and the poll agree on owes an event
        val owes = socketAgrees(null, now)
        pending = Pending(item.key, now, null)
        optTr = Opt(TransportState.PLAYING, now)
        optPos = null
        frozen = null
        bmHold = null
        endsNear = 0
        forgetEvents()
        early = Early(now, wsItem)
        val volume = restoreVolume
        // a session's start brings a louder speaker down to the parent's cap before Play (§5.3); a
        // step or an advance inside the session never does (a louder volume set elsewhere stays)
        val startCap = if (why == PlayWhy.START) cap()?.takeIf { it in 1..99 } else null
        // the ramp's leftover is our own set: never above the cap either
        val restore = volume?.let { volumeTarget(it, startCap ?: cap()) }
        val target = uid
        val group = if (why == PlayWhy.START) members(target) else null
        // the rooms that sound: a resume hushes each (AM-129), a start caps each (capRow: only with a cap)
        val room = group ?: members(target)
        // design 53 §2.9: a start's rooms are known (capped now, or no cap in force); a room its list missed (the rows
        // not loaded yet) is a joiner when it first shows, and capped then
        group?.let { baseline(it, accept = false) }
        val cid = body.mint
        // The job's token (design 26b §5.1, M6; qa-26b-step4b-code L1, L2): a Storytel play is the kid's latest
        // want or nothing (the generation too); every play - an NRK/RSS one queued behind a mint included - only
        // while not released and playing is allowed. Asked before the job's work and again right before
        // SetAVTransportURI (inside transport.play); a dropped job is null, with nothing sent.
        val gate: () -> Boolean = if (cid != null) ({ stillWanted(g) }) else ({ !closed && mayPlay() })
        // the hand-over's timing (design 54 "Hand-over timing"): measurement only
        // (qa-music-r13-code Q-1: the job carries its own timeline - a superseded job's lines never read as the next tap's)
        val timeline = HandOverTiming.play("the play queued for the room's actor [$why, ${if (cid != null) "storytel" else body.kind.wire}]")
        work.submit<PlayResult?>({
            if (!gate()) return@submit null
            HandOverTiming.enter(timeline)
            HandOverTiming.step("the actor runs the play", timeline)
            var b = body
            if (cid != null) {
                // a job superseded while it queued never mints; one superseded during the mint sends nothing
                b = body.copy(uri = mintFor(cid), mint = null)
                if (!gate()) return@submit null
                HandOverTiming.step("the Storytel URL minted", timeline)
            }
            var result = transport.play(b, startCap, room, gate) ?: return@submit null
            if (restore != null) {
                try {
                    transport.volume(restore, target)
                    // what the speaker holds now (below the cap it may have been brought to, L1)
                    result = result.copy(volume = restore, restored = true)
                } catch (_: SonosException) {
                    // best effort: the next play tries again
                }
            }
            result
        }) { r ->
            try {
                (r.exceptionOrNull() as? StorytelUnavailable)?.let { u -> entryId?.let { host.storytelUnavailable(it, item.key, u.code) } }
                if (closed) {
                    Unit
                } else if (g != gen) {
                    // superseded (a newer load, step or play): only what the speaker holds now
                    HandOverTiming.step("a superseded play's answer on main", timeline)
                    r.onSuccess { res ->
                        if (res == null) return@onSuccess // dropped by its token: nothing went out
                        playing = Playing(entryId, if (entry?.id == entryId) items.indexOfFirst { it.key == item.key } else -1, item.key, res.uri)
                        ownsSpeaker = true
                        if (res.restored) restoredBy(volume)
                    }
                    r.onFailure { host.log("sonos: a superseded play failed (${failureReason(it)})") }
                } else {
                    r.fold({ res ->
                        if (res == null) {
                            HandOverTiming.step("the play dropped by its token", timeline)
                            dropped(idx, startS, deliberate)
                        } else {
                            played(idx, item, res, startS, volume)
                            HandOverTiming.step("the play's answer on main - it settles until a poll sees our stream (the seed shows)", timeline)
                            if (owes) events.owed(now, elapsedMs())
                        }
                    }, {
                        HandOverTiming.step("the play failed (${failureReason(it)})", timeline)
                        failed(why, it)
                    })
                }
            } catch (t: Exception) {
                host.log("sonos: play result failed (${failureReason(t)})")
            } finally {
                done()
                host.changed()
            }
        }
    }

    /**
     * The job's token, read on IO by a play job behind a mint (design 26b §5.1, M6): no release or
     * hand-off since ([closed]), nothing newer pressed (the [generation] it was queued at), and playing
     * still allowed ([mayPlay]: `playAllowed(suspendedNow())` and the room scope's belt, both safe off main).
     */
    private fun stillWanted(g: Long): Boolean = !closed && generation.get() == g && mayPlay()

    /**
     * The late mint (design 26b §5.1, vibb `_sonos_body`'s Storytel branch): one URL per play, the asset
     * call within [MINT_TIMEOUT_MS] (vibb's `timeout=6`), the whole mint - the wait for the server's JWT
     * included (design 58 §5.1: at most 4 s) - within [MINT_BUDGET_MS]; a [Mint.Url] (already `StorytelApi.mintedUrl`'s canonical
     * form) only through [PlayBodies.mintedDropReason]. Anything else is [StorytelUnavailable]: 1b's failed
     * play - nothing is sent and no volume touched (the cap and the hush are inside `transport.play`).
     * Never another exception (vibb `storytel_sonos.py` 4); the actor never cancels a job, so a
     * cancellation here is the actor's own end and goes on up.
     */
    private suspend fun mintFor(cid: String): String {
        val mint = try {
            minter.mint(cid, MINT_TIMEOUT_MS, elapsedMs() + MINT_BUDGET_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Mint.Unreachable("minter")
        }
        val url = (mint as? Mint.Url)?.url ?: throw StorytelUnavailable(sonosMintCode(mint) ?: "network")
        PlayBodies.mintedDropReason(url, privateMintAllowed())?.let { why ->
            host.log("sonos: the minted URL for $cid can't go to a speaker ($why)")
            throw StorytelUnavailable("address")
        }
        return url
    }

    /**
     * A play of the current generation its token dropped (design 26b §5.1; qa-26b-step4b-code L2): playing
     * stopped being allowed while it queued or minted (a time rule's suspension). Nothing went out - no
     * failed-play path, no refusal: the item waits for the next play at its place, as a skip that may
     * not play does.
     */
    private fun dropped(idx: Int, startS: Double, deliberate: Boolean) {
        host.log("sonos: a play dropped before SetAVTransportURI - playing isn't allowed now")
        pending = null
        optTr = null
        playAnsweredAt = FAR_PAST // the connecting line ends with it (qa-music-r13-code Q-2)
        index = idx
        startPosMs = (startS * 1000).toLong()
        deliberateStart = deliberate
        startPending = true
        if (!ownsSpeaker) session = false
    }

    private fun restoredBy(volume: Int?) {
        if (volume != null && restoreVolume == volume) {
            restoreVolume = null
            host.ramp(null)
        }
    }

    /*
     * A play's own volume sets (the start cap, a ramp's leftover put back) are the base of the next key press through
     * [OwnVolumes] (design 152 §5.3): recorded in the play job as they went out, so a press sent after them stands.
     */

    private fun played(
        idx: Int,
        item: PlayItem,
        res: PlayResult,
        startS: Double,
        restored: Int?,
        share: Boolean = false,
        track: String? = null,
        position: Int? = null,
    ) {
        val now = elapsedMs()
        if (res.restored) restoredBy(restored)
        index = idx // the current generation: nothing newer was pressed
        ownsSpeaker = true
        playing = Playing(entry?.id, idx, item.key, res.uri, track, position)
        pending = Pending(item.key, now, res.uri, share, track, position, startS)
        playAnsweredAt = now
        // a pause pressed while the play was in flight went out after it: that intent stands
        if (optTr?.state != TransportState.PAUSED_PLAYBACK) optTr = Opt(TransportState.PLAYING, now)
        val listed = item.durationMs?.let { it / 1000.0 }
        snap = Fields(
            armed = true, uid = res.uid, kind = transport.session.kind, seq = -1, measuredAt = now,
            reachable = true, transport = TransportState.PLAYING, relS = startS, durS = listed, uri = res.uri, ours = true,
            volume = res.volume ?: snap?.volume, trackNo = position, trackSpotifyUri = track,
        )
        durFromListing = listed != null
        seeded = true
        lastOursRel = startS
        lastOursDur = listed
        // the seed's anchor: a new key (a play), so the bar jumps to the start at once (design 53 §2.4)
        measure((startS * 1000).toLong(), now, moving = true, poll = false, seed = true)
        if (startS >= 5 && !res.sought && (!share || track != null)) {
            bmHold = BmHold(item.key, startS, now)
            host.log("sonos: seek refused - playing from the top, bookmark held at ${startS.toInt()}s")
        }
        host.played(item.key, res.uri)
        if (share) {
            sleepCleared = false
            pairedItem = null
            itemChangedAt = null
            unmappedShown = null
            beltKey = null
            qmap?.let { host.shared(it.target, it.read.updateId) }
            // design 54 §2.14: no title of a Spotify item in a release line
            host.log("sonos: playing [${idx + 1}/${items.size}] at queue position ${position ?: "?"}${if (track == null) " (the start item isn't in the queue)" else ""}")
        } else {
            host.log("sonos: playing [${idx + 1}/${items.size}] ${logName(item.title, BuildConfig.DEBUG)}")
        }
    }

    /**
     * A play of the current generation failed. The first start on this room is lost (the service goes
     * back to the phone); while a session of ours lives on this uid a failed start is refused like a
     * failed step - "Kan ikke spilles på Sonos", the index back on what the speaker plays, the renderer
     * stays (vibb keeps the renderer and warns; qa-26a-step3a-code H2). A lost step is a shrug, a dead
     * coalescer is a brick.
     */
    private fun failed(why: PlayWhy, e: Throwable) {
        host.log("sonos: play failed (${logFailure(e, BuildConfig.DEBUG)}) [$why]")
        pending = null
        optTr = null
        // the connecting line ends with it: an earlier play's answer never keeps it for a TRANSITIONING snapshot (Q-2)
        playAnsweredAt = FAR_PAST
        val ours = ownsSpeaker && snap?.ours == true
        if (why == PlayWhy.START && !ours) {
            endSession()
            lost = (e as? Exception) ?: SonosException(e.toString())
            return
        }
        if (why == PlayWhy.START) refused = (e as? Exception) ?: SonosException(e.toString())
        session = true
        val back = playing?.takeIf { it.entryId == entry?.id && it.index in items.indices }
        if (stepWant == null && back != null) {
            index = back.index
            startPending = false
        } else if (back == null) {
            // the speaker holds another entry's item: the next play starts this one at its place
            startPending = true
        }
    }

    // -- the poll (§4.3) --

    /**
     * One poll's snapshot, on the main thread (`_sonos_poller`'s tick). In order: the settle window
     * of a play in flight, the duration carry, the optimistic transport and position, migration
     * follow (before the ours-gate: the migration window IS a not-ours window), the gate `fresh &&
     * ours`, the bookmark and the end-of-episode advance. One guard for the whole tick: a tick that
     * throws never stops the next one.
     */
    fun onPoll(tick: Tick, fields: Fields) {
        if (closed) return
        try {
            auxVolume(fields)
            pollTick(tick, fields)
        } catch (e: Exception) {
            host.log("sonos poll tick failed: ${logFailure(e, BuildConfig.DEBUG)}")
        }
        host.changed()
    }

    /** Design 152 §5.3: the poll's aux read (60 s; the read before a key press too) into the verdict, each read once, at its time. */
    private fun auxVolume(f: Fields) {
        if (f.uid != uid) return
        val at = f.volumeAt ?: return
        val v = f.volumeSeen ?: return
        if (at == auxFedAt) return
        auxFedAt = at
        volumeSeen(uid, v, at)
    }

    private fun pollTick(tick: Tick, polled: Fields) {
        if (tick == Tick.Idle || !session) return
        if (polled.uid != uid) return // a snapshot of a session we no longer drive (a re-pick, a follow)
        val now = elapsedMs()
        val p = pending
        if (p != null) {
            // design 54 §2.5, R2 (QA-7): a share link lands on its queue position and track - or a later track the map names
            val landed = p.uri != null && polled.reachable && polled.ours &&
                if (p.share) {
                    shareLanded(true, p.position, p.track, polled.trackNo, polled.trackSpotifyUri) { no, t -> qmap?.map?.verifies(no, t) == true }
                } else {
                    normUri(polled.uri) == normUri(p.uri)
                }
            HandOverTiming.step(
                "a settle poll: ${if (polled.reachable) polled.transport else "no answer"}${if (polled.transitioning) " (transitioning)" else ""}, " +
                    when {
                        p.uri == null -> "the play not answered yet"
                        landed -> "our stream - landed"
                        now - p.at > SETTLE_MS -> "not ours - the settle ran out"
                        else -> "still the old stream"
                    },
            )
            if (landed || (p.uri != null && now - p.at > SETTLE_MS)) {
                pending = null
                early = null
                if (landed && p.share) {
                    pairedItem = wsItem
                    itemChangedAt = null
                    watchStart(polled, p, now)
                }
                // design 53 §2.3: an event parked while our play settled counts once this poll saw the play land
                parked?.let { e ->
                    parked = null
                    if (landed) playback(e, now)
                }
            } else {
                return // settle: the speaker may still report the PREVIOUS track; the seed stands
            }
        }
        if (tick == Tick.Disarmed || !polled.armed) {
            accept(polled)
            endSession()
            ownsSpeaker = false
            host.log("sonos: the session stood down")
            clearSleepTimer()
            return
        }
        // design 54 §2.5: the previous track's anchor and duration, before this poll re-bases them (the boundary's verdict)
        val before = anchor
        val beforeDurS = currentDurS()
        accept(polled)
        confirmed(polled, now)
        val s = snap ?: return
        // the hand-over's timing: the polls after the landing (the landing poll's line is above), until the first PLAYING
        // one of our stream
        if (s.reachable && s.ours && s.transport == TransportState.PLAYING && !s.transitioning) {
            HandOverTiming.first(POLL_PLAYING, "the first PLAYING poll of our stream")
        } else if (p == null) {
            HandOverTiming.until(POLL_PLAYING, "a poll: ${if (s.reachable) s.transport else "no answer"}${if (s.transitioning) " (transitioning)" else ""}, ours: ${s.ours}")
        }
        optTr?.let { o -> if (s.transport == o.state || now - o.at > SETTLE_MS) optTr = null }
        if (optTr == null) frozen = null
        optPos?.let { o ->
            val rel = s.relS
            val landed = rel != null && abs(rel - o.s) <= SEEK_TOL_S
            if (landed || now - o.at > SEEK_HOLD_MS || o.uri != s.uri) optPos = null
        }
        if (follow(s, now)) return
        // qa-54a2-code M3: a share session taken over (another stream, a replaced queue): our sleep timer goes, once
        if (share && s.fresh(now) && s.reachable && !s.ours && s.foreignUri != null && !sleepCleared) {
            sleepCleared = true
            clearSleepTimer()
        }
        if (!s.fresh(now) || !s.ours) return // foreign, hijacked or old data: observe, never act
        // an ours poll: the socket's measurements count again (design 53 §2.3)
        wsBlocked = false
        agreement(s, now)
        val shareSession = share && s.kind == Kind.SPOTIFY_SHARELINK
        if (shareSession) stallCheck(s, now)
        if (shareSession) shareTick(s, before, beforeDurS, now)
        val rel = s.relS
        val dur = s.durS
        if (rel != null && s.transport?.live == true) {
            // design 53 §2.4: the extra polls (confirm, 1 s) write at most every BOOKMARK_MIN_MS - a changed transport
            // (a pause from the Sonos app) at once: that pause point is the bookmark that matters most; and another
            // stream (a new item, a follow's uri) is another bookmark
            val stream = playing?.let { "${it.itemKey}|${normUri(it.uri)}" }
            if (now - bmAt >= BOOKMARK_MIN_MS || s.transport != bmTr || stream != bmStream) {
                bmAt = now
                bmTr = s.transport
                bmStream = stream
                bookmarkNow(force = false)
            }
            endsNear = if (dur != null && dur > 0 && rel > dur - ENDS_NEAR_S) endsNear + 1 else 0
        }
        // design 54 N1b: a share link's queue end is near by the anchor too (a healthy socket polls no tail)
        val nearEnd = endsNear > 0 || (shareSession && anchorNearEnd(before, beforeDurS?.let { (it * 1000).toLong() }, s.measuredAt ?: now, ENDS_NEAR_S))
        if (s.transport == TransportState.STOPPED && nearEnd && playing != null) {
            // design 53 §2.8: right after a group change of ours the stream may have moved (an old coordinator may keep
            // its TrackURI): the probe, with the candidate, decides first - the advance only once no coordinator carries it
            if (now - groupChangedAt < SETTLE_MS && !s.probeMissed) {
                host.log("sonos: the end right after a group change - the probe looks first")
                work.after(SonosSession.MIGRATE_SPACING_MS) { if (!closed) wakePoll() }
                return
            }
            endsNear = 0
            idleGen = null
            if (skipAdvance == gen) {
                // the takeover race (design 53 §2.3): someone started a stream on our room at the episode's end
                skipAdvance = null
                host.log("sonos: the end was followed by a stream we didn't start - no advance")
            } else {
                advance()
            }
            return
        }
        // our own stream plays or pauses again: the takeover skip is over
        if (s.transport?.live == true && !s.transitioning) {
            skipAdvance = null
            // qa-53d-code 3: the IDLE is decided too - unless its own confirm still waits for UPnP's STOPPED
            if (confirm?.state != TransportState.STOPPED) idleGen = null
        }
    }

    /**
     * Design 53-d (generalising 53-a's IDLE recheck, qa-53a-code 4): a poll that doesn't show the change [confirm]
     * waits for asks again [CONFIRM_EVERY_MS] later (through [wake]'s once-a-second limit) while that stays within
     * [CONFIRM_UNTIL_MS] of the event - UPnP lags the socket by 0.3-2.6 s (design 53 §0.1). One that shows it, a
     * TrackURI other than the one before (a takeover, grouped away, a moved stream), a failed poll, a newer play or
     * the window's end ends it - then the normal cadence.
     */
    private fun confirmed(s: Fields, now: Long) {
        val c = confirm ?: return
        if (c.gen != gen || !s.reachable || c.seenIn(s)) {
            confirm = null
            return
        }
        if (now - c.at + CONFIRM_EVERY_MS <= CONFIRM_UNTIL_MS) {
            HandOverTiming.step("a confirm poll (53-d) doesn't show the socket's change yet - another in ${CONFIRM_EVERY_MS} ms")
            work.after(CONFIRM_EVERY_MS) { if (!closed && confirm === c) wake(immediate = false, elapsedMs()) }
        } else {
            confirm = null
            // an IDLE UPnP never showed: no poll decided it, so the takeover race is over (qa-53a-code 4)
            if (c.state == TransportState.STOPPED && idleGen == gen) idleGen = null
        }
    }

    /**
     * The disagreement rule (design 53 §2.2): two ours polls in a row that see PLAYING against the
     * socket's PAUSED or IDLE (or the reverse), each [DISAGREE_AFTER_MS] or more after the socket's
     * last event - it missed a change made outside the app: dead.
     */
    private fun agreement(s: Fields, now: Long) {
        val ws = wsState
        val polled = s.transport
        val differs = events.healthy && ws != null && !s.transitioning && now - wsAt >= DISAGREE_AFTER_MS &&
            ((polled == TransportState.PLAYING && (ws == WsPlayback.PAUSED || ws == WsPlayback.IDLE)) ||
                ((polled == TransportState.PAUSED_PLAYBACK || polled == TransportState.STOPPED) && ws == WsPlayback.PLAYING))
        disagreements = if (differs) disagreements + 1 else 0
        // design 53-d: under a healthy socket the next regular poll may be a minute away - the second look comes
        // DISAGREE_AFTER_MS later, so a socket that stopped pushing is closed in seconds, not two slow polls
        if (disagreements == 1) work.after(DISAGREE_AFTER_MS) { if (!closed) wake(immediate = false, elapsedMs()) }
        if (disagreements >= 2) {
            disagreements = 0
            host.log("sonos: two polls disagree with the socket ($polled vs $ws) - closing it")
            events.disagreed()
        }
    }

    // -- the event socket (design 53 §2.3; main thread) --

    /**
     * One event of the speaker's socket. It never starts, stops or writes anything: it confirms our
     * own verb, re-bases the bar, and wakes a confirm poll - the poll still decides ours, the advance,
     * the follow and grouped away, only sooner.
     */
    fun onSocket(e: SocketEvent) {
        if (closed) return
        try {
            val now = elapsedMs()
            when (e) {
                is SocketEvent.Playback -> {
                    val before = wsItem
                    wsState = e.state
                    wsAt = e.at
                    e.itemId?.let { wsItem = it }
                    // design 54 §2.5: the boundary's time, the modes a correction reads, the queue's version (trust)
                    if (e.itemId != null && before != null && e.itemId != before) itemChangedAt = e.at
                    e.playModes?.let { wsModes = it }
                    if (session && share) e.queueVersion?.let { shareVersion(it) }
                    // design 152 §6 (AM-123): a position that moved past the landing's ends the watch for a frozen start
                    stall?.let { st -> if (e.state == WsPlayback.PLAYING && (e.positionMs ?: 0) > (st.landRelS * 1000).toLong() + 1_000) stall = null }
                    // design 53-d: a newer state supersedes a state still being confirmed (ours or not)
                    confirm?.let { c -> if (!c.newItem && e.state != WsPlayback.BUFFERING && e.state.transport != c.state) confirm = null }
                    if (session) {
                        // the hand-over's timing: the socket's events until its first PLAYING
                        if (e.state == WsPlayback.PLAYING) {
                            HandOverTiming.first(WS_PLAYING, "the first PLAYING socket event${if (pending != null) " (parked: the play still settles)" else ""}")
                        } else {
                            HandOverTiming.until(WS_PLAYING, "a socket event: ${e.state}")
                        }
                        wake(immediate = e.state == WsPlayback.IDLE, now)
                        // decided before playback(), which may settle our verb
                        val caused = causedByUs(e, now)
                        playback(e, now)
                        if (!caused) confirmFor(e, before, now)
                    }
                }
                is SocketEvent.Metadata -> if (session) {
                    metadata(e)
                    if (share) shareMetadata(e)
                }
                is SocketEvent.Moved -> if (session) {
                    // design 53 §2.8: our uid coordinates no subscribed group now - its new coordinator may carry our stream
                    wake(immediate = true, now)
                    host.groupsChanged()
                    followSoon(e.playerId)
                }
                is SocketEvent.Groups -> if (session) {
                    wake(immediate = false, now)
                    groups(e)
                }
                is SocketEvent.Volume -> volumeEvent(e)
                is SocketEvent.GroupVolume -> groupVolumeEvent(e)
                is SocketEvent.Error -> socketError(e, now)
                is SocketEvent.Health -> if (e.healthy) {
                    HandOverTiming.first("ws-healthy", "the event socket healthy")
                } else {
                    // a socket that went away says nothing more: polling alone, as before it
                    wsState = null
                    wsTr = null
                    wsBlocked = false
                    parked = null
                    disagreements = 0
                    wsItem = null
                    wsModes = null
                    wsTrack = null
                    itemChangedAt = null
                    confirm = null
                    // design 53-d: the slow check was the socket's - today's cadence from a poll now
                    if (session) wake(immediate = true, now)
                }
            }
        } catch (x: Exception) {
            host.log("sonos socket event failed: $x")
        }
        host.changed()
    }

    /**
     * Design 152 §5.2-§5.3: the speaker's own volume of our room (or, with the members' push, a member's) - into the one
     * verdict at its receipt. `muted` is ignored (our hush mutes at every play); `fixed` is logged once.
     */
    private fun volumeEvent(e: SocketEvent.Volume) {
        if (e.room != uid && e.room !in groupMembers) return
        if (e.fixed && !fixedLogged) {
            fixedLogged = true
            host.log("sonos: a room's volume is fixed (a line out)")
        }
        volumeSeen(e.room, e.volume, e.at)
    }

    /**
     * Design 152 §5.4 (the owner's measurement, 2026-12-01: a member's `playerVolume:1` is refused on our coordinator's
     * socket, `groupVolume:1` is pushed at every member's change): the group's value off the mean of what we know
     * ([groupVolumeDiffers]) makes the members' volumes stale - one read of them, debounced over a burst
     * ([GROUP_READ_DEBOUNCE_MS]); never while a set of ours is still in its hold (our own move's steps on their way) -
     * the last value seen then is looked at once more when the hold ends (code QA L2: a change made inside it is never
     * lost); [recheck] is that look, which never waits again.
     */
    private fun groupVolumeEvent(e: SocketEvent.GroupVolume, recheck: Boolean = false) {
        if (!session || !grouped()) return
        val now = elapsedMs()
        var holdEnds: Long? = null
        for (u in groupMembers) {
            if (queuedOf(u) != null) holdEnds = maxOf(holdEnds ?: now, now + VOLUME_HOLD_MS)
            sentOf(u)?.takeIf { now - it.at < VOLUME_HOLD_MS }?.let { holdEnds = maxOf(holdEnds ?: now, it.at + VOLUME_HOLD_MS) }
        }
        val ends = holdEnds
        if (ends != null) {
            if (recheck) return
            val first = groupHeld == null
            groupHeld = e
            if (first) {
                work.after((ends - now).coerceAtLeast(0)) {
                    val held = groupHeld ?: return@after
                    groupHeld = null
                    if (!closed) groupVolumeEvent(held, recheck = true)
                }
            }
            return
        }
        if (!groupVolumeDiffers(e.volume, roomVolumes().values)) return
        val token = ++groupReadToken
        work.after(GROUP_READ_DEBOUNCE_MS) {
            if (closed || token != groupReadToken || !grouped()) return@after
            val members = groupMembers.filter { it != uid }
            unread -= members.toSet()
            host.log("sonos: the group's volume moved outside the app - its rooms read again")
            readNow(members) { host.changed() }
        }
    }

    /** [groupVolumeEvent]'s debounce: only the burst's last event reads. */
    private var groupReadToken = 0

    /** The last group value that came during our own hold (code QA L2): looked at once when the hold ends. */
    private var groupHeld: SocketEvent.GroupVolume? = null

    /**
     * Design 152 §6 (vibb AM-124, QA L3): a `playbackError` of our group - one line and a confirm poll; any other answer
     * of ours that failed - one line. Codes and numbers only (the event carries nothing else).
     */
    private fun socketError(e: SocketEvent.Error, now: Long) {
        if (e.playback) {
            val item = when (e.currentItem) {
                true -> "yes"
                false -> "no"
                null -> "none named"
            }
            host.log("sonos socket: playbackError ${e.errorCode} (http ${e.httpStatus ?: "none"}, reason ${e.reason ?: "none"}, the current item: $item)")
            if (session) wake(immediate = true, now)
        } else {
            host.log("sonos socket: ${e.namespace} ${e.command} refused (${e.errorCode})")
        }
    }

    /** A confirm poll, at most once per [EVENT_WAKE_MIN_MS] (an IDLE or a `MOVED` at once), never while the last poll failed. */
    private fun wake(immediate: Boolean, now: Long) {
        if (snap?.reachable == false) return // the UNREACHABLE backoff stands
        val wait = EVENT_WAKE_MIN_MS - (now - lastWakeAt)
        if (immediate || wait <= 0) {
            lastWakeAt = now
            wakePoll()
            return
        }
        if (wakeQueued) return
        wakeQueued = true
        work.after(wait) {
            wakeQueued = false
            if (!closed && session && snap?.reachable != false) {
                lastWakeAt = elapsedMs()
                wakePoll()
            }
        }
    }

    /**
     * Design 53-d: an event of our own making - a play of ours settling, our verb's own state while it is held, or a
     * BUFFERING within [SETTLE_MS] of a verb of ours. Those are confirmed by the verb window's polls, as before.
     */
    private fun causedByUs(e: SocketEvent.Playback, now: Long): Boolean =
        pending != null || (now - verbAt <= SETTLE_MS && (e.state == WsPlayback.BUFFERING || opt(now)?.state == e.state.transport))

    /**
     * Design 53-d: a change we didn't cause that the last poll doesn't show - a state (PLAYING, PAUSED, IDLE) or a new
     * item (another `itemId`: UPnP's TrackURI must change) - is polled for until UPnP agrees ([confirmed]). A BUFFERING
     * of the same item is a phase: its state follows in the next event.
     */
    private fun confirmFor(e: SocketEvent.Playback, before: String?, now: Long) {
        val newItem = e.itemId != null && before != null && e.itemId != before
        val state = e.state.transport.takeIf { e.state != WsPlayback.BUFFERING }
        if (!newItem && state == null) return
        val s = snap
        if (!newItem && s != null && s.reachable && !s.transitioning && s.transport == state) return
        confirm = Confirm(gen, state, newItem, s?.uri, now, s?.trackNo)
    }

    /** Design 53-d: our DIDL's id on the socket since our play went out - the early hint ([earlyHint]). */
    private fun metadata(e: SocketEvent.Metadata) {
        val h = early ?: return
        if (pending == null || e.objectId != OUR_OBJECT_ID || e.at < h.sentAt) return
        h.meta = true
        earlyHint()
    }

    /**
     * Design 53-d: the early "ours" hint. While our answered play settles, our DIDL's id ([OUR_OBJECT_ID]) on the
     * socket since it went out and a parked PLAYING or PAUSED of a new item (another `itemId` than the speaker had
     * when it went out) re-base the bar on that event's exact position and show READY - display only. `pending`
     * stays until a poll sees our TrackURI (or [SETTLE_MS]): UPnP is the verdict for ours, the bookmark, the advance
     * and every gate. An absent or other id is no evidence of anything.
     */
    private fun earlyHint() {
        val h = early ?: return
        val p = pending ?: return
        val e = parked ?: return
        if (!h.meta || p.uri == null) return
        if (e.state != WsPlayback.PLAYING && e.state != WsPlayback.PAUSED) return
        val item = e.itemId ?: return
        if (item == h.itemBefore) return
        val pos = e.positionMs ?: return
        if (!h.applied) {
            host.log("sonos: our DIDL's id on the socket - the bar from its event before UPnP confirms")
            HandOverTiming.step("the early hint: our DIDL's id and the new item on the socket (the player shows ready)")
        }
        h.applied = true
        measure(pos, e.at, moving = e.state == WsPlayback.PLAYING, poll = false)
    }

    /**
     * A `playbackStatus` of our group (§2.3): BUFFERING is TRANSITIONING - the phase only; our own
     * verb wins until it settles; outside it PLAYING and PAUSED are the effective transport and a
     * measurement, under one gate: the snapshot fresh and ours, no play settling, no IDLE and no
     * BUFFERING we didn't cause since the last ours poll. While our answered play settles the event
     * is parked (the landing poll applies it); before the play answered it is the old track's, dropped.
     */
    private fun playback(e: SocketEvent.Playback, now: Long) {
        val p = pending
        if (p != null) {
            if (p.uri != null) {
                parked = e
                earlyHint()
            }
            return
        }
        val ours = now - verbAt <= SETTLE_MS
        val s = snap
        val open = s != null && s.fresh(now) && s.ours
        when (e.state) {
            WsPlayback.IDLE -> {
                // the end, a takeover, a stop: the confirm poll decides (pollTick's STOPPED near the end)
                wsBlocked = true
                idleGen = gen
            }
            WsPlayback.BUFFERING -> {
                if (!ours) {
                    wsBlocked = true
                    if (idleGen == gen) skipAdvance = gen
                }
                // at most the anchor stops moving, at the extrapolated value - not under a verb of ours (a resume's
                // start, a seek: the verb's intent and the seek hold show meanwhile)
                val a = anchor
                if (open && a != null && a.moving && opt(now) == null) anchor = a.copy(posMs = a.positionAt(e.at), at = e.at, moving = false)
            }
            WsPlayback.PLAYING, WsPlayback.PAUSED -> {
                if (e.state == WsPlayback.PLAYING && !ours && idleGen == gen) skipAdvance = gen
                val tr = e.state.transport
                val o = opt(now)
                if (o != null && o.state != tr) return // our own verb wins until SETTLE_MS or a poll decides
                if (!open || wsBlocked) return
                if (o != null) {
                    // confirmed: the button settles now. Our resume's bar already ran from the tap (position()):
                    // the anchor takes that motion first, so the event re-bases within the second, never a step
                    // back by the command's latency (qa-53a-code 3)
                    val a = anchor
                    if (tr == TransportState.PLAYING && a != null && !a.moving) anchor = a.copy(at = maxOf(o.at, a.at), moving = true)
                    optTr = null
                    frozen = null
                }
                wsTr = Opt(tr, e.at)
                // design 54 §2.5's pairing: a measurement of another queue item than the one `playing` was confirmed with
                // never re-bases the old track's bar (the new track's 0:00 before UPnP shows it)
                if (share && pairedItem != null && e.itemId != null && e.itemId != pairedItem) return
                val pos = e.positionMs ?: return
                // the seek hold ends on an exact position near its target - never on a BUFFERING's pre-seek one
                optPos?.let { if (abs(pos - (it.s * 1000).toLong()) <= SEEK_EVENT_TOL_MS) optPos = null }
                measure(pos, e.at, moving = e.state == WsPlayback.PLAYING, poll = false)
            }
        }
    }

    /**
     * A measured snapshot becomes the controller's, with the duration carry (4398-4406): a falsy
     * duration (a Sonos reports 0:00 for an extension-less url until buffered) takes the listing's for
     * OUR item, flagged so it never decides "heard to the end", else the previous value - only for the
     * same uri: a length dragged across a track change destroys bookmarks.
     */
    private fun accept(polled: Fields) {
        var s = polled
        var fromListing = false
        if (s.durS == null || s.durS == 0.0) {
            // design 26b §5.4, vibb's "authoritative first" (`_sonos_known_duration`): a Storytel book's length
            // by the snapshot's consumableId - exact, also for a stream we didn't start (an adopt, the speaker's
            // own Play); flagged like every listing length (never decides "heard to the end")
            val known = entry?.let { durationByConsumableId(it, s.uri, items) }
            val listed = known ?: playing?.takeIf { s.ours }?.let { pl -> items.getOrNull(pl.index)?.takeIf { it.key == pl.itemKey }?.durationMs }
            val prev = snap
            if (listed != null) {
                s = s.copy(durS = listed / 1000.0)
                fromListing = true
            } else if (prev != null && (prev.durS ?: 0.0) > 0 && !prev.uri.isNullOrEmpty() && prev.uri == s.uri) {
                s = s.copy(durS = prev.durS)
                fromListing = durFromListing
            }
        }
        snap = s
        durFromListing = fromListing
        seeded = false
        if (s.ours && s.relS != null) {
            lastOursRel = s.relS
            lastOursDur = s.durS?.takeIf { it > 0 } ?: lastOursDur
            // the bar's anchor (design 53 §2.4), at the instant the speaker measured it (GetPositionInfo's return)
            // design 53-d: a poll still reading the state before a PLAYING or PAUSED the socket showed (a confirm open)
            // is older news than that event - it doesn't move the bar back
            val lagging = confirm?.let { it.gen == gen && (it.state == TransportState.PLAYING || it.state == TransportState.PAUSED_PLAYBACK) && !it.seenIn(s) } ?: false
            if (s.reachable && !lagging) measure((s.relS * 1000).toLong(), s.measuredAt ?: elapsedMs(), moving = s.transport == TransportState.PLAYING, poll = true)
        }
    }

    /**
     * `_sonos_stream_moved` (§4.8): our stream now plays on a promoted coordinator. Adopt FIRST (zero
     * transport commands), then the identity (renderer.json): a failed adopt changes nothing and the
     * hint, still published, retries next tick. A hint for the uid we have, a snapshot of another
     * session, or a stale one is a no-op.
     */
    private fun follow(s: Fields, now: Long): Boolean {
        val mv = s.streamMoved ?: return false
        if (mv.uid.isEmpty() || mv.uid == uid || s.uid != uid || !s.fresh(now) || adopting) return false
        adopting = true
        val kind = s.kind ?: Kind.URL
        // design 54 §2.9: a share session follows with the new coordinator's queue marker, never `Moved.uri`
        val followUri = if (kind == Kind.SPOTIFY_SHARELINK) queueUri(mv.uid) else mv.uri
        work.submit({ transport.adopt(mv.uid, kind, followUri) }) { r ->
            adopting = false
            r.onSuccess {
                uid = mv.uid
                name = mv.name
                // new speaker, new volume world (design 152 §5.3: an old session's value never outranks a fresh read)
                queued.clear()
                volState.clear()
                ownVoid.clear()
                ownSince = own.seq
                auxFedAt = null
                unread.clear()
                // design 53 §2.9 (qa-53b-code 2, 8): the stream's group moved with it - its rooms stay known and accepted
                // as they were (also those the topology already showed gone with it); only a room neither known nor
                // accepted is a joiner at the next topology, read now
                groupMembers = listOf(mv.uid)
                knownMembers += knownLeft.keys
                knownLeft.clear()
                host.groupsChanged()
                playing = playing?.let { Playing(it.entryId, it.index, it.itemKey, if (kind == Kind.SPOTIFY_SHARELINK) it.uri else mv.uri, it.track, it.position) }
                host.followed(mv.uid, mv.name, playing?.itemKey, followUri)
                host.log("sonos: stream moved to ${logName(mv.name, BuildConfig.DEBUG)} (${mv.uid}) - following")
                if (kind == Kind.SPOTIFY_SHARELINK && share) {
                    // the slots kept, the version read again on the new coordinator (D13); our sleep timer goes with us
                    qmap?.uid = mv.uid
                    learn()
                    syncSleepTimer()
                }
            }
            r.onFailure { host.log("sonos: adopt failed (${failureReason(it)}) - retried next tick") }
            host.changed()
        }
        return true
    }

    /**
     * The episode ran off its end (STOPPED right after the tail): the next item at 0 (the service
     * marks the finished one done on the automatic change), or at the queue's end a Stop and the
     * service's `queueEnded`. A stop far from the end is a human and stays stopped. With the entry's
     * repeat (design 49 §1.9, [advanceIndex]) all wraps to the first item and one plays the same item
     * again, both through the same gated path (a new URI set + Play behind [mayPlay]); such a start
     * at 0 is deliberate, so the bookmark's regression guard takes it.
     */
    private fun advance() {
        val cur = playing?.takeIf { it.index >= 0 && it.entryId == entry?.id } ?: return
        // design 152 §1.3: a share link's next is the next item that has a slot
        val next = slottedNext(cur.index)
        if (next != null) {
            val again = next <= cur.index
            host.log(if (again) "sonos: episode ended - repeat" else "sonos: episode ended - next")
            // the same item again is no item change (as the phone's REASON_REPEAT: no done mark)
            if (next != cur.index) autoFlag = true
            // "Til slutten" (design 50 §1.2) is checked first: it beats a repeat's wrap or replay (49)
            val held = holdAtEnd
            if (mayPlay() && held == null) {
                playIndex(next, 0.0, deliberate = again, PlayWhy.ADVANCE)
            } else {
                // nothing may play now, or "Til slutten" ends here: the next item waits for a play, at 0
                gen++
                index = next
                startPosMs = 0
                deliberateStart = again
                startPending = true
                if (held != null) {
                    host.log("sonos: episode ended - held for the sleep timer")
                    holdAtEnd = null
                    held()
                }
            }
        } else {
            host.log("sonos: queue finished - stop")
            endSession()
            ownsSpeaker = false
            ended = true
            endedFlag = true
            val target = uid
            work.submit({ transport.stop(target) }) { r ->
                r.exceptionOrNull()?.let { host.log("sonos: stop failed (${failureReason(it)})") }
                host.changed()
            }
        }
    }

    // -- design 54: a Spotify link in the speaker's own queue (§2.2-§2.11; main thread) --

    /** Our listing's track uris in the listing's own order (`uriOf`), the speaker's queue order; never logged. */
    private fun listedUris(): List<String> {
        if (shareContext) return listOfNotNull(contextTrack)
        val kind = spotifyTarget(entry?.target)?.kind ?: return emptyList()
        return shareKeys.orEmpty().map { uriOf(kind, it) }
    }

    /** What a transfer of the loaded entry adds: its canonical target, or for a favourites run its one track's uri. */
    private fun shareTarget(): String? = if (shareOne) listedUris().firstOrNull() else spotifyTarget(entry?.target)?.target

    /** The map is this entry's and this room's and trusted (§2.4): a step, a pick, the advance jump; else a transfer. */
    private fun mapTrusted(): Boolean = qmap?.let { it.entryId == entry?.id && it.uid == uid && it.trusted } == true

    /** Our item [i]'s queue position through the map's slots, or null. */
    private fun slotOfItem(m: QMap, i: Int): Int? = listedIndexOf(items.map { it.key }, shareKeys.orEmpty(), i)?.let { m.map.slotOf(it) }

    /** From our item [from] in the step's direction the first the speaker's queue holds (`playableIndex`'s rule; no wrap). */
    private fun slottedFrom(m: QMap, from: Int, forward: Boolean): Int? {
        val range = if (forward) from until items.size else from downTo 0
        return range.firstOrNull { slotOfItem(m, it) != null }
    }

    /** The list's map of this entry and room, trusted and read whole: its slots say which items the queue holds (design 152 §1). */
    private fun wholeMap(): QMap? = qmap?.takeIf { share && !shareContext && it.entryId == entry?.id && it.uid == uid && it.trusted && !it.reading }

    /**
     * Design 152 §1.3: our next item after [cur] that plays, with repeat all the wrap to the first one that does; null
     * past the end. With a map read whole and trusted: the next that has a slot (a dead row, or an item the queue lacks,
     * is passed). While the read runs or the map is untrusted (code QA L1): the next whose read rows aren't all dead
     * ([deadOnly]) - an item not read yet plays. Without a map: [advanceIndex]'s.
     */
    private fun slottedNext(cur: Int, rep: Repeat = repeat): Int? {
        val n = advanceIndex(cur, items.size, rep) ?: return null
        if (n == cur) return n // repeat one: the same item
        val m = wholeMap()
        val plays: (Int) -> Boolean = if (m != null) ({ i -> slotOfItem(m, i) != null }) else ({ i -> !deadOnly(i) })
        if (n > cur) (n until items.size).firstOrNull(plays)?.let { return it }
        return if (rep == Repeat.ALL) items.indices.firstOrNull(plays) else null
    }

    /**
     * Design 152 (code QA L1): our item [i]'s rows in this entry's and room's read - trusted or not, whole or not - are
     * all dead rows (at least one read). Sonos plays the row after it: never a target of ours.
     */
    private fun deadOnly(i: Int): Boolean {
        val m = qmap?.takeIf { share && !shareContext && it.entryId == entry?.id && it.uid == uid } ?: return false
        val li = listedIndexOf(items.map { it.key }, shareKeys.orEmpty(), i) ?: return false
        val uri = m.listed.getOrNull(li) ?: return false
        val rows = m.read.tracks.filterValues { it == uri }.keys
        val dead = m.read.dead
        return rows.isNotEmpty() && rows.all { it in dead }
    }

    /**
     * `_sonos_play_entry` for a share link (design 54 §2.2-§2.4): with the map trusted for this entry and room - also
     * while its read still runs (N6) - a jump within the speaker's queue (`queuePlay`: hushed, the cap on a START, no
     * clear, no add); else, or with [transfer] (the tile's heal), the transfer: the whole link into the speaker's queue
     * (`playShare`, its sleep timer to the edge). An item with no slot: a step or our advance skips it in its direction,
     * a pick of an item added since the read is one transfer, any other pick is refused ("Kan ikke spilles på Sonos").
     * The map of every transfer that landed is taken, generation or not (§2.3).
     */
    private fun playShareIndex(idx: Int, startS: Double, deliberate: Boolean, why: PlayWhy, done: () -> Unit, transfer: Boolean, from: StepFrom? = null) {
        val e = entry
        val item = items.getOrNull(idx)
        val keys = shareKeys
        if (e == null || item == null || keys == null) {
            failed(why, SonosException("nothing-remote-playable"))
            done()
            return
        }
        val uris = listedUris()
        // §2.12: a context has no listing - its live track (when the store holds one) is what the start looks for
        val li = if (shareContext) (if (uris.isEmpty()) null else 0) else listedIndexOf(items.map { it.key }, keys, idx)
        // a context jumps only for our own advance (repeat all: position 1 after the end); a start resumes by a transfer
        val m = qmap?.takeIf {
            !transfer && !shareOne && it.entryId == e.id && it.uid == uid && it.trusted && (!shareContext || (why == PlayWhy.ADVANCE && !it.reading))
        }
        var position: Int? = null
        if (shareContext && m != null) {
            // design 152 §2.2: the wrap goes to the first row that isn't dead; every row dead - nothing more, the end
            position = contextStep(0, forward = true, length = m.read.length, dead = m.read.dead)
            if (position == null) {
                host.log("sonos: share - every row of the context's queue is dead: the end")
                // our list's end on a queue (code QA nit): ended, and our own sleep timer goes with it
                endPaused()
                done()
                return
            }
        }
        if (m != null && !m.reading && !shareContext) {
            position = slotOfItem(m, idx)
            if (position == null) {
                if (why != PlayWhy.START) {
                    val from = playing?.index?.takeIf { it >= 0 } ?: index
                    val other = slottedFrom(m, idx, forward = idx >= from)
                    if (other != null && other != idx) return playShareIndex(other, 0.0, deliberate, why, done, transfer = false)
                } else if (m.listed != m.readListed) {
                    host.log("sonos: share - a pick of an item added since the read: one transfer")
                    return playShareIndex(idx, startS, deliberate, why, done, transfer = true)
                }
                host.log("sonos: share - item ${idx + 1} isn't in the speaker's queue")
                failed(why, NotInQueue("no slot"))
                done()
                return
            }
        }
        val jump = m != null
        val hintS = item.durationMs?.let { it / 1000.0 }
        val body = when {
            jump -> null
            shareOne -> PlayBodies.shareOne(e, item.key, uid, startS, hintS)
            // §2.12: no listing - the live track alone, found with findInQueue (not found: position 1, no seek)
            shareContext -> PlayBodies.share(e, emptyList(), null, uid, startS, hintS)?.copy(listed = uris, trackIndex = li)
            else -> PlayBodies.share(e, keys, li, uid, startS, hintS)
        }
        if (!jump && body == null) {
            // qa-54a2-code L5: refused by kind - "Kan ikke spilles på Sonos", never "spør en voksen"
            failed(why, SonosException("no share type"))
            done()
            return
        }
        // qa-54a2-code L4: a context's jump (repeat all to position 1) lands on the position alone
        val track = if (shareContext && jump) null else li?.let { uris.getOrNull(it) }
        // design 151 §3 B: a step from the unmapped look reads `Track` once more in its job - when the speaker moved on
        // since the poll (a dead row it skipped), the step goes from there: a next never replays the song it moved to
        val queue = items
        val map = m?.map
        val queueKeys = queue.map { it.key }
        val retarget: ((Int?, Double?) -> Retarget?)? = if (map == null || from == null || position == null || shareContext) {
            null
        } else {
            val accept = { j: Int -> itemIndexOf(queueKeys, keys, j) != null }
            val re = { live: Int?, liveRelS: Double? -> map.retarget(position, from.position, live, liveRelS, from.forward, accept) }
            re
        }
        val now = elapsedMs()
        val g = ++gen
        startPending = false
        session = true
        ended = false
        verbAt = now
        if (deliberate) seekAt = now
        index = idx
        val owes = socketAgrees(null, now)
        pending = Pending(item.key, now, null, share = true, track = track, position = position)
        optTr = Opt(TransportState.PLAYING, now)
        optPos = null
        frozen = null
        bmHold = null
        endsNear = 0
        atEndToken++
        forgetEvents()
        val volume = restoreVolume
        val startCap = if (why == PlayWhy.START) cap()?.takeIf { it in 1..99 } else null
        val restore = volume?.let { volumeTarget(it, startCap ?: cap()) }
        val target = uid
        val group = if (why == PlayWhy.START) members(target) else null
        // the rooms that sound: a resume hushes each (AM-129), a start caps each (capRow: only with a cap)
        val room = group ?: members(target)
        group?.let { baseline(it, accept = false) }
        val gate: () -> Boolean = { !closed && mayPlay() }
        val timeline = HandOverTiming.play("the play queued for the room's actor [$why, ${Kind.SPOTIFY_SHARELINK.wire}${if (jump) ", a jump" else ""}]")
        work.submit<PlayResult?>({
            if (!gate()) return@submit null
            HandOverTiming.enter(timeline)
            HandOverTiming.step("the actor runs the play", timeline)
            var result = (
                if (jump) {
                    transport.queuePlay(position, startS, target, startCap, room, hintS, uris, li, gate, retarget)
                } else {
                    // §2.9 item 4: the speaker's own sleep timer to the edge, read now
                    transport.playShare(body!!, startCap, room, sleepTimerFor(suspendAt(), wallMs()), gate)
                }
                ) ?: return@submit null
            if (restore != null && result.share?.played != false) {
                try {
                    transport.volume(restore, target)
                    result = result.copy(volume = restore, restored = true)
                } catch (_: SonosException) {
                    // best effort: the next play tries again
                }
            }
            result
        }) { r ->
            try {
                val res = r.getOrNull()
                val start = res?.share
                // §2.3: a transfer that landed replaced the speaker's queue - its map is taken, generation or not
                if (!jump && start != null && body != null && !closed) takeMap(e.id, res.uid, body.uri, uris, start.read)
                // §3 B: the actor's read moved the step - it landed on the item at that position, as a landing corrects
                val movedLi = start?.position?.takeIf { retarget != null && it != position }?.let { map?.itemAt(it) }
                val landedIdx = movedLi?.let { itemIndexOf(queueKeys, keys, it) } ?: idx
                val landedItem = queue.getOrNull(landedIdx) ?: item
                val landedTrack = if (start?.found == false) null else movedLi?.let { uris.getOrNull(it) } ?: track
                if (movedLi != null) host.log("sonos: share - the speaker had moved on: the step went from there [${landedIdx + 1}/${queue.size}]")
                if (closed) {
                    Unit
                } else if (g != gen) {
                    HandOverTiming.step("a superseded play's answer on main", timeline)
                    if (res != null && start?.played != false) {
                        playing = Playing(e.id, if (entry?.id == e.id) items.indexOfFirst { it.key == landedItem.key } else -1, landedItem.key, res.uri, landedTrack, start?.position)
                        ownsSpeaker = true
                        if (res.restored) restoredBy(volume)
                    }
                    r.onFailure { host.log("sonos: a superseded play failed (${failureReason(it)})") }
                } else {
                    r.fold({
                        if (res == null || start?.played == false) {
                            HandOverTiming.step("the play dropped by its token", timeline)
                            dropped(idx, startS, deliberate)
                        } else {
                            played(landedIdx, landedItem, res, startS, volume, share = true, track = landedTrack, position = start?.position)
                            HandOverTiming.step("the play's answer on main - it settles until a poll sees our stream (the seed shows)", timeline)
                            if (owes && res.sent) events.owed(now, elapsedMs())
                        }
                    }, { x ->
                        HandOverTiming.step("the play failed (${failureReason(x)})", timeline)
                        // §2.4: a refused jump - untrusted, the index stays on what plays; the next press heals
                        if (jump && x !is NotInQueue) qmap?.let { untrust(it, "a jump was refused") }
                        failed(why, x)
                    })
                }
            } catch (t: Exception) {
                host.log("sonos: play result failed (${failureReason(t)})")
            } finally {
                done()
                host.changed()
            }
        }
    }

    /** §2.3: the map of a transfer that landed; the rest of the queue read as its own actor job, off the hush. */
    private fun takeMap(entryId: Long, at: String, target: String, uris: List<String>, read: QueueRead) {
        val m = QMap(entryId, at, target, uris, read, uris)
        qmap = m
        if (m.reading) readRest(m)
    }

    /** §2.2 step 12: `readQueue` - the full map; a read that fails leaves the map untrusted (the next press transfers). */
    private fun readRest(m: QMap) {
        work.submit({ transport.readQueue(m.uid, m.read) }) { r ->
            if (qmap !== m || closed) return@submit
            m.reading = false
            val read = r.getOrNull()
            if (read != null) {
                m.reread(read)
                host.shared(m.target, read.updateId)
                host.log("sonos: share - the queue read: ${m.map.slots.count { it != null }} of ${m.listed.size} items in it")
            } else {
                r.exceptionOrNull()?.let { untrust(m, "the queue couldn't be read (${failureReason(it)})") }
            }
            host.changed()
        }
    }

    /**
     * Design 54 §2.9: adopt's (and a follow's) read - reads only. It becomes the session's baseline (`shareBaseline`) and
     * the map, trusted; then the index from `Track` through the slots (a duplicate, or an item `adoptIndex` named first).
     */
    private fun learn() {
        val e = entry ?: return
        val target = shareTarget() ?: return
        val g = gen
        val at = uid
        val uris = listedUris()
        work.submit({ transport.learnQueue(at)?.also { transport.shareBaseline(target, uris, it) } }) { r ->
            if (closed || g != gen || at != uid) return@submit
            val read = r.getOrNull()
            if (read == null) {
                host.log("sonos: share - the adopted queue couldn't be read (${r.exceptionOrNull()?.let(::failureReason) ?: "no session"}) - the next press transfers")
                return@submit
            }
            qmap = QMap(e.id, at, target, uris, read, uris).also { it.reading = false }
            host.shared(target, read.updateId)
            fixIndexFromTrack()
            host.changed()
        }
    }

    /** Our item at queue [position] through the map's slot, verified by its [track]; null when the map can't say. */
    private fun mappedIndex(position: Int?, track: String?): Int? {
        val m = qmap?.takeIf { it.uid == uid } ?: return null
        val li = position?.let { m.map.itemAt(it) }?.takeIf { m.map.verifies(position, track) } ?: return null
        return itemIndexOf(items.map { it.key }, shareKeys.orEmpty(), li)
    }

    /** The playing item's index from the snapshot's `Track` through the slots (verified by its uri). */
    private fun fixIndexFromTrack() {
        val m = qmap ?: return
        val s = snap ?: return
        val no = s.trackNo ?: return
        val li = m.map.itemAt(no)?.takeIf { m.map.verifies(no, s.trackSpotifyUri) } ?: return
        val idx = itemIndexOf(items.map { it.key }, shareKeys.orEmpty(), li) ?: return
        if (playing?.index == idx && playing?.position == no) return
        index = idx
        playing = Playing(entry?.id, idx, items[idx].key, s.uri.orEmpty(), s.trackSpotifyUri, no)
        unmappedShown = null
    }

    /** §2.3: the queue was edited outside the app - healed only by the next explicit press, by a transfer. */
    private fun untrust(m: QMap, why: String) {
        if (!m.trusted) return
        m.trusted = false
        host.log("sonos: share - the map is untrusted ($why): the next press transfers")
    }

    /**
     * N5: the socket's `queueVersion` against the read's, the same source only. Moved: untrusted. The read lacks that
     * source: the `UpdateID` read once more (one `BrowseMetadata`), never a mismatch. While the read runs: nothing.
     */
    private fun shareVersion(v: String) {
        val m = qmap?.takeIf { it.uid == uid && !it.reading && it.trusted } ?: return
        when (versionCheck(m.read, VersionSource.SOCKET, v)) {
            VersionCheck.SAME -> Unit
            VersionCheck.MOVED -> untrust(m, "the queue's version moved")
            VersionCheck.REREAD -> {
                if (m.versionAsked == v) return
                m.versionAsked = v
                val target = uid
                work.submit({ transport.queueVersion(target) }) { r ->
                    if (qmap !== m) return@submit
                    val u = r.getOrNull() ?: return@submit
                    if (m.read.updateId != null && u != m.read.updateId) untrust(m, "the queue's UpdateID moved") else m.read = m.read.copy(socketVersion = v)
                }
            }
        }
    }

    /** §2.5 (a) and §2.8: the socket's container into the share classify (on a change), and its track for the titles. */
    private fun shareMetadata(e: SocketEvent.Metadata) {
        wsTrack = e.track
        if (e.objectId != containerFed) {
            containerFed = e.objectId
            val id = e.objectId
            work.submit({ transport.shareContainer(id) }) {}
        }
        val pl = playing
        val t = e.track
        if (unmappedShown != null && pl != null && pl.index < 0 && t != null && t.uri == pl.track) {
            unmappedTitle(t.name, t.artist)?.let { unmappedShown = it }
        }
        // §2.12: a context's title from the socket's metadata, once it names the live track
        if (shareContext && session && pl != null && t != null && t.uri == pl.track) unmappedTitle(t.name, t.artist)?.let { recordContext(t.uri, it, force = false) }
    }

    /** The unmapped look's title (§2.8): the socket's `name — artist` for that track, else `TrackMetaData`'s. */
    private fun shownTitle(track: String?, s: Fields): String =
        wsTrack?.takeIf { it.uri == track }?.let { unmappedTitle(it.name, it.artist) } ?: s.trackTitle.orEmpty()

    /**
     * §2.5's `pollTick` for a share link, after the ours gate: (1) the belt - an ours PLAYING poll while playing isn't
     * allowed is one Pause; (3) a track change of the speaker's own - the polled `Track` or track isn't `playing`'s, no
     * play of ours pending - is [queueMoved]; then the at-end timer is armed from this measurement (§2.7). The queue's
     * end (2) is the STOPPED-near-the-end rule after it (the anchor counts, N1b).
     */
    private fun shareTick(s: Fields, before: SonosAnchor?, beforeDurS: Double?, now: Long) {
        if (s.transport == TransportState.PLAYING && !s.transitioning && !mayPlay()) belt(s)
        val pl = playing
        val no = s.trackNo
        // qa-54a2-code L1: an adopt (or a socket that came back) left nothing paired - this poll confirms the item playing
        if (pairedItem == null && pending == null && itemChangedAt == null && pl != null && pl.on(s)) pairedItem = wsItem
        if (pl != null && no != null && pending == null && s.transport?.live == true && !s.transitioning && (no != pl.position || s.trackSpotifyUri != pl.track)) {
            queueMoved(s, pl, before, beforeDurS, now)
        }
        armAtEnd(s, now)
    }

    /**
     * Design 152 §6 (vibb AM-123, QA L2): a share play or jump of ours landed (list or context) on [polled] - watched by
     * polls at +[STALL_FIRST_MS] and +[STALL_SECOND_MS] for a start that never starts. Once per generation.
     */
    private fun watchStart(polled: Fields, p: Pending, now: Long) {
        val no = polled.trackNo ?: return
        if (rejumpGen == gen) return
        stall = Stall(gen, uid, no, polled.relS ?: p.startS, p.startS, now, verbAt)
        val g = gen
        for (ms in listOf(STALL_FIRST_MS, STALL_SECOND_MS)) work.after(ms) { if (!closed && stall?.gen == g) wake(immediate = true, elapsedMs()) }
    }

    /**
     * Design 152 §6 (AM-123): frozen is the same `Track`, PLAYING or TRANSITIONING, and `RelTime` not past the landing's
     * + 1 s (its resolution) - at a poll from +4 s and again at one from +8 s: then one re-jump ([rejump]). Anything else
     * (it moves, another track, a newer play, the watch's end) ends the watch.
     */
    private fun stallCheck(s: Fields, now: Long) {
        val st = stall ?: return
        // the give-up counts from the first frozen look (code QA nit: one that came late still gets its second look)
        if (st.gen != gen || st.uid != uid || pending != null || now - (st.frozenAt ?: st.at) > STALL_GIVE_UP_MS) {
            stall = null
            return
        }
        val age = now - st.at
        if (age < STALL_FIRST_MS) return
        val frozen = s.trackNo == st.position && (s.transport == TransportState.PLAYING || s.transitioning) && (s.relS ?: 0.0) <= st.landRelS + 1.0
        if (!frozen) {
            stall = null
            return
        }
        if (!st.frozenOnce || age < STALL_SECOND_MS) {
            st.frozenOnce = true
            st.frozenAt = now
            // the first frozen look came at +8 s or later (the +4 s poll missed): the second one is asked for 4 s on
            if (age >= STALL_SECOND_MS) {
                val g = gen
                work.after(STALL_FIRST_MS) { if (!closed && stall === st && gen == g) wake(immediate = true, elapsedMs()) }
            }
            return
        }
        // the two looks at least STALL_FIRST_MS apart (a 1 s display poll right after a late first one doesn't decide)
        if (now - (st.frozenAt ?: st.at) < STALL_FIRST_MS) return
        stall = null
        rejump(st)
    }

    /**
     * Design 152 §6 (AM-123, QA M4): one `queuePlay` of the frozen position at the play's own start offset (a resume's
     * place, not 0), hushed as any jump, gated by [mayPlay] - only while the screens still believe PLAYING, no verb of
     * ours since the landing (a pause doesn't bump the generation), the same room and generation and no play in flight.
     * The cost: a slow real buffer (over 8 s) gets one restart at the same place.
     */
    private fun rejump(st: Stall) {
        val now = elapsedMs()
        if (closed || !session || effectiveTransport(now) != TransportState.PLAYING || verbAt != st.verbAt) return
        if (uid != st.uid || gen != st.gen || pending != null || !mayPlay()) return
        rejumpGen = gen
        verbAt = now
        host.log("sonos: share - the start never started at position ${st.position}: one re-jump at ${st.startS.toInt()}s")
        val target = uid
        val g = gen
        val room = members(target)
        work.submit({ transport.queuePlay(st.position, st.startS, target, members = room, gate = { !closed && mayPlay() && generation.get() == g }) }) { r ->
            r.exceptionOrNull()?.let { host.log("sonos: share - the re-jump failed (${failureReason(it)})") }
            host.changed()
        }
    }

    /**
     * §2.5 step 3, `queueMoved`: `index` and `playing` follow the map's item at `Track` (verified by its uri; trusted and
     * not verified -> untrusted, then the occurrence nearest the expected one); not mapped -> the unmapped look, the
     * index stays. Natural (the anchor) or pressed: natural marks the finished item done and is corrected toward our next
     * when it isn't (§2.6, only on the anchor's verdict and with no mode we didn't set); "Til slutten" and the belt pause
     * at it; past our last item it pauses and ends; a pressed one is followed as it is. The sleep timer follows the edge.
     */
    private fun queueMoved(s: Fields, prev: Playing, before: SonosAnchor?, beforeDurS: Double?, now: Long) {
        if (shareContext) return contextMoved(s, prev, before, beforeDurS, now)
        val no = s.trackNo ?: return
        val track = s.trackSpotifyUri
        val keys = shareKeys.orEmpty()
        val itemKeys = items.map { it.key }
        val m = qmap?.takeIf { it.entryId == entry?.id && it.uid == uid }
        var li = m?.map?.itemAt(no)
        if (m != null && li != null && !m.map.verifies(no, track)) {
            untrust(m, "the speaker's track isn't the map's")
            li = null
        }
        if (li == null && m != null && !m.trusted && track != null) {
            val expected = prev.index.takeIf { it >= 0 }?.let { listedIndexOf(itemKeys, keys, it) }?.plus(1) ?: 0
            li = m.map.nearest(track, expected)
        }
        val idx = li?.let { itemIndexOf(itemKeys, keys, it) }
        val changeAt = itemChangedAt ?: s.measuredAt ?: now
        itemChangedAt = null
        // a start whose item wasn't in the queue (N4) or an unmapped track: no verdict of ours - followed as pressed
        val b = if (prev.track == null || prev.index < 0) Boundary.PRESSED else boundary(before, beforeDurS?.let { (it * 1000).toLong() }, changeAt, endsNear > 0)
        // design 152 §1.3 (QA M1): our next is the next item that has a slot - a listed dead row is passed, never corrected to
        val ourNext = prev.index.takeIf { it >= 0 }?.let { slottedNext(it) }
        endsNear = 0
        if (idx != null) {
            if (b.natural && prev.index >= 0 && idx != prev.index) autoFlag = true
            index = idx
            playing = Playing(entry?.id, idx, items[idx].key, s.uri.orEmpty(), track, no)
            unmappedShown = null
        } else {
            playing = Playing(entry?.id, -1, "", s.uri.orEmpty(), track, no)
            unmappedShown = shownTitle(track, s)
            // design 151 §3 B: the index (where the speaker's title shows) on our item whose slot comes last before the
            // row - the first one when none; next and previous then go from the row itself ([stepFrom])
            m?.map?.let { map ->
                val accept = { j: Int -> itemIndexOf(itemKeys, keys, j) != null }
                val before = map.before(no, accept) ?: map.after(0, accept)
                before?.let { itemIndexOf(itemKeys, keys, it) }?.let { index = it }
            }
        }
        pairedItem = wsItem
        // the bar is the new track's from this poll on (a new item jumps, design 53 §2.4)
        s.relS?.let { measure((it * 1000).toLong(), s.measuredAt ?: now, moving = s.transport == TransportState.PLAYING, poll = true) }
        host.log("sonos: share - the queue moved on (${b.name.lowercase()}) to position $no${if (idx == null) ", a track our list doesn't name" else " [${idx + 1}/${items.size}]"}")
        val hint = idx?.let { items[it].durationMs }?.let { it / 1000.0 }
        work.submit({ transport.cadenceHint(hint) }) {}
        val held = holdAtEnd
        when {
            b.natural && prev.index >= 0 && held != null -> {
                // §2.7: "Til slutten" seen at a natural boundary - Pause at once, our next waits at 0; past our last item
                // the queue ends paused and the service's queueEnded holds it (qa-54a2-code H1: never held() there,
                // which would read as the end of the run and start the next favourite)
                pauseNow("Til slutten at the boundary")
                if (ourNext == null) {
                    endPaused()
                } else {
                    holdAt(prev.index, ourNext)
                    holdAtEnd = null
                    held()
                }
            }
            !mayPlay() -> belt(s)
            b.natural && prev.index >= 0 && ourNext == null -> {
                // past our last item into a track after it (the at-end timer was missed): Pause, ended - never a Stop
                pauseNow("past our last item")
                endPaused()
            }
            b.correctable && ourNext != null && idx != ourNext -> {
                // qa-54a2-code L3: the correction ends on our next - a done mark only when that is another item
                autoFlag = ourNext != prev.index
                correct(ourNext)
            }
        }
        syncSleepTimer()
    }

    /**
     * §2.12, a context's track change: the one item is the live track - its uri and title written through the store's
     * port on a change only (`spotify_context.json`, the web player's), the bar and the bookmark the new track's, never a
     * done mark or a correction (no order of ours). "Til slutten" at a natural boundary pauses; the belt as everywhere.
     */
    private fun contextMoved(s: Fields, prev: Playing, before: SonosAnchor?, beforeDurS: Double?, now: Long) {
        val no = s.trackNo ?: return
        val track = s.trackSpotifyUri
        val changeAt = itemChangedAt ?: s.measuredAt ?: now
        itemChangedAt = null
        val b = if (prev.track == null) Boundary.PRESSED else boundary(before, beforeDurS?.let { (it * 1000).toLong() }, changeAt, endsNear > 0)
        endsNear = 0
        ctxBase = null
        index = 0
        playing = Playing(entry?.id, 0, items.firstOrNull()?.key.orEmpty(), s.uri.orEmpty(), track, no)
        pairedItem = wsItem
        s.relS?.let { measure((it * 1000).toLong(), s.measuredAt ?: now, moving = s.transport == TransportState.PLAYING, poll = true) }
        track?.let { recordContext(it, shownTitle(it, s), force = false) }
        host.log("sonos: share - the context moved on (${b.name.lowercase()}) to position $no")
        val held = holdAtEnd
        when {
            b.natural && held != null -> {
                pauseNow("Til slutten at the boundary")
                holdAtEnd = null
                held()
            }
            !mayPlay() -> belt(s)
        }
        syncSleepTimer()
    }

    /** §2.12: the context's live track to the store (its port), on a change only - or [force]d at a hand-off (QA-6). */
    private fun recordContext(track: String, title: String, force: Boolean) {
        val e = entry ?: return
        if (!force && contextRecorded == track to title) return
        contextRecorded = track to title
        contextTrack = track
        host.contextTrack(e.key, track, title, force)
    }

    /**
     * §2.12, a context's next or previous on a room (`stepsOnWebPlayer`'s rule for both renderers): a jump to the queue's
     * `Track` ± 1 (gated, coalesced - one jump per settled want), previous more than 5 s in restarts at 0; past the
     * queue's ends nothing. Only while it plays.
     */
    fun stepContext(forward: Boolean) {
        if (closed || !shareContext || !session) return
        val now = elapsedMs()
        if (effectiveTransport(now) != TransportState.PLAYING || !mayPlay()) return host.log("sonos: share - a context step while not playing: nothing")
        if (!forward && ctxBase == null && spec(now).positionAt(now) > CONTEXT_RESTART_MS) return seek(0)
        val from = ctxBase ?: playing?.position ?: snap?.trackNo ?: return
        val length = qmap?.takeIf { it.uid == uid }?.read?.length
        // design 152 §2.1: the first position that way that isn't a dead row (from a trusted map only, §2.3; else ±1)
        val to = contextStep(from, forward, length, contextDead()) ?: return host.log("sonos: share - a context step past the queue's end: nothing")
        // design 151 §4.2: the leading press jumps at once; later ones are held and coalesce, as the list's steps
        val leading = mashLeading(now, pressAt, busy = stepBusy || wantHeld)
        pressAt = now
        ctxBase = to
        ctxWant = to
        ctxStartS = 0.0
        gen++
        pending = Pending(items.firstOrNull()?.key.orEmpty(), now, null, share = true, track = null, position = to)
        optTr = Opt(TransportState.PLAYING, now)
        optPos = null
        frozen = null
        bmHold = null
        verbAt = now
        seekAt = now
        endsNear = 0
        atEndToken++
        pressed(leading, now)
        host.changed()
    }

    /**
     * Design 152 §2.3 (QA L1): the dead rows a context's steps pass - only from a map trusted for this entry and room (an
     * outside edit untrusts it: ±1 again); a position not read yet counts as playable.
     */
    private fun contextDead(): Set<Int> = qmap?.takeIf { it.entryId == entry?.id && it.uid == uid && it.trusted }?.read?.dead.orEmpty()

    private fun ctxNext() {
        val want = ctxWant
        if (want == null || closed || !session) {
            ctxStepping = false
            ctxWant = null
            return
        }
        val startS = ctxStartS
        ctxWant = null
        ctxStartS = 0.0
        ctxStepping = true
        val g = gen
        val target = uid
        val room = members(target)
        work.submit({ transport.queuePlay(want, startS, target, members = room, gate = { !closed && mayPlay() }) }) { r ->
            try {
                val res = r.getOrNull()
                if (!closed && g == gen) {
                    if (res != null) {
                        pending = Pending(items.firstOrNull()?.key.orEmpty(), elapsedMs(), res.uri, share = true, track = null, position = want, startS = startS)
                        ownsSpeaker = true
                    } else {
                        r.exceptionOrNull()?.let { host.log("sonos: share - a context step failed (${failureReason(it)})") }
                        pending = null
                        optTr = null
                        ctxBase = null
                    }
                }
            } finally {
                // MUST NOT wedge: the next want is looked at whatever happened (vibb field 2026-09-01)
                ctxStepping = false
                stepSoon()
                host.changed()
            }
        }
    }

    /** "Til slutten" (design 50) held: our [next] item waits at 0. */
    private fun holdAt(cur: Int, next: Int) {
        if (next != cur) autoFlag = true
        gen++
        index = next
        startPosMs = 0
        deliberateStart = next <= cur
        startPending = true
    }

    /** §2.9's belt: one Pause per generation and track while playing isn't allowed (the time rule, the room scope). */
    private fun belt(s: Fields) {
        val key = "$gen|${s.trackNo}"
        if (beltKey == key) return
        beltKey = key
        pauseNow("playing isn't allowed now (the belt)")
    }

    /** Our own Pause of the speaker's queue (the belt, "Til slutten", our list's end). */
    private fun pauseNow(why: String) {
        val now = elapsedMs()
        host.log("sonos: share - $why: Pause")
        if (effectiveTransport(now) == TransportState.PLAYING) frozen = OptPos(spec(now).positionAt(now) / 1000.0, now, snap?.uri)
        optTr = Opt(TransportState.PAUSED_PLAYBACK, now)
        verbAt = now
        atEndToken++
        val target = uid
        work.submit({ transport.pause(target) }) { r ->
            r.exceptionOrNull()?.let {
                host.log("sonos: pause failed (${failureReason(it)})")
                optTr = null
                frozen = null
            }
            host.changed()
        }
    }

    /** Our list played to its end on a queue that goes on: paused there, the service's `queueEnded` (§2.7). */
    private fun endPaused() {
        ended = true
        endedFlag = true
        endSession()
        ownsSpeaker = false
        clearSleepTimer()
    }

    /**
     * qa-54a2-code M3: our session ended without a Stop of ours (our list's end paused, stood down, taken over) - the
     * speaker's sleep timer goes with it, only while it is still ours, so it never stops the family's music later.
     */
    private fun clearSleepTimer() {
        if (closed || !share) return
        val target = uid
        work.submit({ transport.sleepTimer(null, target) }) { r ->
            r.exceptionOrNull()?.let { host.log("sonos: the speaker's sleep timer not cleared (${failureReason(it)})") }
        }
    }

    /**
     * §2.6, the correction: our [next] at 0 by one jump (`PlayWhy.ADVANCE`, gated) - but first the mode: the socket's
     * last `playModes`, else one `GetTransportSettings`; a mode we didn't set (shuffle, repeat from the Sonos app) is
     * followed, never corrected.
     */
    private fun correct(next: Int) {
        val g = gen
        val at = playing?.position
        val modes = wsModes
        if (events.healthy && modes != null) {
            if (foreignPlayModes(modes.repeat, modes.repeatOne, modes.shuffle)) return host.log("sonos: share - a play mode we didn't set: followed, not corrected")
            host.log("sonos: share - the speaker's next isn't ours: corrected")
            return playIndex(next, 0.0, deliberate = false, PlayWhy.ADVANCE)
        }
        val target = uid
        work.submit({ transport.playMode(target) }) { r ->
            if (closed || g != gen || playing?.position != at) return@submit
            if (foreignPlayMode(r.getOrNull())) {
                host.log("sonos: share - a play mode we didn't set: followed, not corrected")
            } else {
                host.log("sonos: share - the speaker's next isn't ours: corrected")
                playIndex(next, 0.0, deliberate = false, PlayWhy.ADVANCE)
            }
            host.changed()
        }
    }

    /**
     * §2.7, the at-end timer: on a PLAYING measurement of a mapped track while an action is armed ("Til slutten", repeat
     * one, our last item with a queue position after it), `after(dur - pos - 400 ms)`; each measurement arms it anew,
     * and it fires only for the same generation and queue position, the speaker still playing.
     */
    private fun armAtEnd(s: Fields, now: Long) {
        val token = ++atEndToken
        val pl = playing ?: return
        if (closed || !session || pending != null || pl.index < 0 || s.transport != TransportState.PLAYING || s.transitioning || !s.ours || !pl.on(s)) return
        val slot = pl.position ?: return
        // a context's end is the queue's own (STOPPED near the end): only "Til slutten" and repeat one arm here (§2.12)
        val length = if (shareContext) slot else qmap?.takeIf { it.uid == uid }?.read?.length ?: slot
        // design 152 §1.3: our last item is the last that has a slot - only dead rows of ours after it is our list's end
        val ourLast = slottedNext(pl.index, Repeat.OFF) == null
        if (atEndAction(holdAtEnd != null, repeat, ourLast, slot < length) == AtEnd.NONE) return
        val durMs = s.durS?.let { (it * 1000).toLong() }?.takeIf { it > 0 } ?: return
        val posMs = ((s.relS ?: return) * 1000).toLong() + (now - (s.measuredAt ?: now)).coerceAtLeast(0)
        val g = gen
        work.after(atEndDelayMs(durMs, posMs)) {
            if (closed || atEndToken != token || g != gen || playing?.position != slot) return@after
            if (effectiveTransport(elapsedMs()) != TransportState.PLAYING) return@after
            atEnd(atEndAction(holdAtEnd != null, repeat, ourLast, slot < length))
            host.changed()
        }
    }

    /** The modes or "Til slutten" changed: the at-end timer from the last measurement (§2.7). */
    private fun rearmAtEnd() {
        val s = snap ?: return
        if (s.kind == Kind.SPOTIFY_SHARELINK && s.fresh(elapsedMs())) armAtEnd(s, elapsedMs()) else atEndToken++
    }

    /** `SonosRenderer.setModes` (§2.7): the at-end action for repeat one and repeat all re-armed. */
    fun modesChanged() {
        if (share) rearmAtEnd()
    }

    private fun atEnd(action: AtEnd) {
        val cur = playing?.takeIf { it.index >= 0 } ?: return
        when (action) {
            AtEnd.NONE -> Unit
            AtEnd.REPEAT_ONE -> if (mayPlay()) {
                host.log("sonos: share - repeat one: the track again")
                val now = elapsedMs()
                seekAt = now
                verbAt = now
                bmHold = null
                val target = uid
                work.submit({ transport.seek(0.0, target) }) { r ->
                    r.exceptionOrNull()?.let { host.log("sonos: seek failed (${failureReason(it)})") }
                    host.changed()
                }
            }
            AtEnd.WRAP -> if (mayPlay()) {
                host.log("sonos: share - the end of our list: repeat all from the first")
                autoFlag = true
                // design 152 §1.3: the first item that has a slot (a dead first row is passed)
                playIndex(wholeMap()?.let { slottedFrom(it, 0, forward = true) } ?: 0, 0.0, deliberate = true, PlayWhy.ADVANCE)
            }
            AtEnd.HOLD, AtEnd.END -> {
                bookmarkNow(force = true)
                pauseNow(if (action == AtEnd.HOLD) "Til slutten" else "the end of our list")
                if (shareContext) {
                    // §2.12: a context's next is the speaker's queue's own - it waits there, paused
                    holdAtEnd?.let {
                        holdAtEnd = null
                        it()
                    }
                } else if (action == AtEnd.HOLD) {
                    // qa-54a2-code H1: our last item ends paused (the service's queueEnded holds), never held() there;
                    // design 152 (code QA M1): the next that plays - a listed dead row is never held on
                    val next = slottedNext(cur.index)
                    if (next == null) {
                        endPaused()
                    } else {
                        holdAt(cur.index, next)
                        holdAtEnd?.let {
                            holdAtEnd = null
                            it()
                        }
                    }
                } else {
                    endPaused()
                }
            }
        }
    }

    /** §2.9 item 4: the speaker's sleep timer to the edge - set, re-set past 30 s, or our own cleared (the transport decides). */
    private fun syncSleepTimer() {
        if (closed || !session) return
        val target = uid
        work.submit({ transport.syncSleepTimer(suspendAt(), wallMs(), target) }) { r ->
            r.exceptionOrNull()?.let { host.log("sonos: the speaker's sleep timer not set (${failureReason(it)})") }
        }
    }

    /**
     * The managed config changed (`BRIDGE_CHANGED`, design 54 R2): a lift, a parent's answer, the override or a new
     * policy moved the edge - the speaker's sleep timer follows it while our share session plays.
     */
    fun edgeChanged() {
        if (!closed && session && share) syncSleepTimer()
    }

    // -- the bookmark (§4.4) --

    /**
     * `_sonos_bookmark_now`: the one write of a Sonos position (`Renderer.saveNow`). The item actually
     * on the speaker, a measured position of OUR stream (the seed of our own play is not measured),
     * not STOPPED (after a Stop the transport reads 0:00); then SonosBookmarks' hold and regression
     * guard; the duration only when the speaker measured it.
     */
    fun bookmarkNow(force: Boolean) {
        if (closed) return
        pinned = store.pin()
        val s = snap ?: return
        val pl = playing?.takeIf { it.index >= 0 && it.entryId == entry?.id } ?: return
        if (seeded || !s.ours || !pl.on(s)) return
        val now = elapsedMs()
        // the one age term, at most BOOKMARK_AGE_MAX_MS (vibb added only the sidecar's <= 5 s; qa L4)
        val age = s.measuredAt?.takeIf { s.fresh(now) }?.let { (now - it).coerceAtMost(BOOKMARK_AGE_MAX_MS) } ?: 0L
        val input = BookmarkInput(pl.itemKey, s.ours, s.transport, s.relS, s.durS, durFromListing, age)
        val verdict = SonosBookmarks.decide(input, bmHold, store.savedPosMs(pl.itemKey) / 1000.0, seekAt, now)
        bmHold = verdict.hold
        val w = verdict.write
        if (w == null) {
            if (verdict.why != "nothing measured") host.log("sonos: bookmark not written: ${verdict.why}")
            return
        }
        val shown = s.durS?.takeIf { it > 0 }?.let { (it * 1000).toLong() }
        store.save(pl.index, w.itemKey, w.posMs, w.durationMs, shown, force)
    }

    /**
     * Design 53-d (qa-53d-code 1): before a step, a new pick or the player's stop replaces our item, its place from one
     * live read when the last measurement is older than [LIVE_BOOKMARK_AFTER_MS] - under the slow check it can be a
     * minute old. The read goes into the actor ahead of the play or the Stop (one GetPositionInfo + GetTransportInfo,
     * the hand-off's [SonosTransport.liveRefresh]); its result is bookmarked for that item with `force` through [to] -
     * never through `live()`, which would end a play's settle (`pending`), and never into the controller's snapshot.
     */
    private fun bookmarkLiveFirst(to: SonosStore) {
        if (closed || !session || !ownsSpeaker || seeded || pending != null) return
        val s = snap ?: return
        val pl = playing?.takeIf { it.index >= 0 && it.entryId == entry?.id } ?: return
        if (!s.ours || s.transport?.live != true || !pl.on(s)) return
        val at = s.measuredAt ?: return
        if (elapsedMs() - at <= LIVE_BOOKMARK_AFTER_MS) return
        val hold = bmHold?.takeIf { it.itemKey == pl.itemKey }
        val sought = seekAt
        val target = uid
        work.submit({ transport.liveRefresh(LIVE_BUDGET_MS) }) { r ->
            r.getOrNull()?.let { f -> if (f.uid == target) bookmarkLive(f, pl, hold, sought, to) }
        }
    }

    /** One live read's place of [pl] ([bookmarkLiveFirst]): the same measured-only rules as [bookmarkNow]. */
    private fun bookmarkLive(f: Fields, pl: Playing, hold: BmHold?, seekAtMs: Long, to: SonosStore) {
        if (closed || !f.reachable || !f.ours || !pl.on(f)) return
        val now = elapsedMs()
        val age = f.measuredAt?.let { (now - it).coerceIn(0, BOOKMARK_AGE_MAX_MS) } ?: 0L
        // the speaker's own duration only (a live read carries no listing's)
        val input = BookmarkInput(pl.itemKey, true, f.transport, f.relS, f.durS, false, age)
        val verdict = SonosBookmarks.decide(input, hold, to.savedPosMs(pl.itemKey) / 1000.0, seekAtMs, now)
        val w = verdict.write ?: return host.log("sonos: live bookmark not written: ${verdict.why}")
        val shown = f.durS?.takeIf { it > 0 }?.let { (it * 1000).toLong() }
        to.save(pl.index, w.itemKey, w.posMs, w.durationMs, shown, force = true)
    }

    // -- switching (§4.6) --

    /**
     * The way off this speaker (`_renderer_to_box`'s first half; room -> room's old room; the service
     * going, vibb `_sonos_on_term`): one live classify within [LIVE_BUDGET_MS] (any failure keeps the
     * snapshot we have), the bookmark at that exact second, then Stop - ours-gated - to this uid.
     * [then] gets whether the speaker was PLAYING (the phone carries on only then). Nothing is sent
     * or written by this controller afterwards.
     *
     * With [park] (the suspension edge, design 26a §6.1) the look also reads a session that stood
     * down (a speaker paused for ten minutes is still ours to stop), the gate is ours AND playing or
     * paused, and the Stop is [SonosTransport.park]: Stop, then the speaker's own queue as its source.
     */
    fun handOff(park: Boolean = false, then: (wasPlaying: Boolean) -> Unit) {
        if (closed) return then(false)
        if (!park && !session && !ownsSpeaker) {
            closed = true
            lockFor(false)
            return then(false)
        }
        work.submit({ transport.liveRefresh(LIVE_BUDGET_MS, armedOnly = !park) }) { r ->
            val looked = r.getOrNull() != null
            val wasPlaying = try {
                r.getOrNull()?.let { live(it, anyArmed = park) }
                bookmarkNow(force = true)
                // design 54 §2.12 (QA-6): a context's live track written before the web player reads it - forced
                if (shareContext) snap?.takeIf { it.ours }?.trackSpotifyUri?.let { t -> recordContext(t, shownTitle(t, snap!!), force = true) }
                val s = snap
                // our own verb's intent counts (a pause pressed just before the switch, the live read failed; L5)
                s != null && s.ours && s.reachable && effectiveTransport(elapsedMs()) == TransportState.PLAYING
            } catch (e: Exception) {
                host.log("sonos: hand-off bookkeeping failed (${failureReason(e)})")
                false
            }
            val ours = if (park) parkGate() else snap?.ours == true || pending != null
            endSession()
            ownsSpeaker = false
            closed = true
            lockFor(false)
            val target = uid
            if (ours) {
                work.submit({ if (park) transport.park(target) else transport.stop(target) }) { stopped ->
                    stopped.exceptionOrNull()?.let { host.log("sonos: stop failed (${failureReason(it)}) - the speaker may play on") }
                    // design 54 §2.9 item 3: a park that didn't go out is no answer - retried
                    if (park) parkNoAnswer = stopped.getOrNull() != true
                    then(wasPlaying)
                }
            } else {
                // not ours by a look that answered is definite; by the last poll alone (the look failed) it is no answer
                if (park) parkNoAnswer = !looked
                then(wasPlaying)
            }
        }
    }

    /** The last park ([handOff] with `park`) got no answer (design 54 §2.9 item 3: the room stays recorded, retried). */
    var parkNoAnswer: Boolean = false
        private set

    /** §6.1's gate: our stream, playing or paused (a play of ours in flight counts) - never a speaker someone else uses. */
    private fun parkGate(): Boolean {
        if (pending != null) return true
        val s = snap ?: return false
        // qa-54a2-code M2: our share link's queue stopped (its end, the kid's Stop) is parked too - its clear keeps the
        // speaker's own Play button from playing the kid's playlist during the rule (as suspensionStop's OURS_STOPPED)
        return s.ours && (s.transport?.live == true || (s.kind == Kind.SPOTIFY_SHARELINK && s.transport == TransportState.STOPPED))
    }

    /** `_sonos_refresh_live`: a live snapshot replaces ours only when armed (or [anyArmed]) and measured. */
    private fun live(f: Fields, anyArmed: Boolean = false) {
        if ((!f.armed && !anyArmed) || f.relS == null || f.uid != uid || !f.reachable) return
        pending = null
        accept(f)
    }

    /**
     * A hand-off that didn't finish in time (the actor was busy: a hushed play, the ramp): the bookmark
     * from the last measured snapshot, and a Stop queued behind whatever the actor holds - ours-gated
     * (our stream on the speaker, or a play of ours in flight). The renderer's release drains the actor,
     * so the Stop still goes out (qa-26a-step3a-code M1).
     */
    fun abandon() {
        if (closed) return
        bookmarkNow(force = true)
        val ours = (ownsSpeaker && snap?.ours == true) || pending != null
        endSession()
        ownsSpeaker = false
        closed = true
        lockFor(false)
        if (ours) {
            val target = uid
            work.submit({ transport.stop(target) }) { r -> r.exceptionOrNull()?.let { host.log("sonos: stop failed (${failureReason(it)})") } }
        }
    }

    /** No more SOAP and no more writes (the renderer is going); the locks go with it. */
    fun close() {
        closed = true
        fade?.set(true)
        endSession()
        lockFor(false)
    }

    // -- grouping (design 53 §2.6-§2.9; main thread) --

    /** The session is live: fresh, ours, PLAYING or PAUSED - grouping is offered (§2.7; a paused one counts, N4). */
    fun liveSession(now: Long): Boolean {
        val s = snap ?: return false
        return session && !closed && s.fresh(now) && s.ours && s.reachable && effectiveTransport(now)?.live == true
    }

    /** The controller's generation now (a "+" job captures it and ends when it moved: a play, a step, a load). */
    val generationNow: Long get() = generation.get()

    /** The label follows the household (§2.8): "Stua + Kjøkken" as it happens, the room's own name alone. */
    fun relabel(label: String?) {
        if (closed || label == null || label == name) return
        name = label
        host.changed()
    }

    /**
     * The household's grouping as the topology says it now (the service's rooms.state collector, before its sheet and
     * its scope's look; §2.8-§2.9): our group's [members], coordinator first ([uid] alone while it is no row's
     * coordinator). The baseline an adopt or a follow owes takes them with nothing sent. Afterwards a room that wasn't
     * known joined from outside the app ([joiners]): accepted whatever the scope (Q4) and, while a session of ours
     * plays, capped once when louder - through our actor. A room that left is forgotten (an accepted one after
     * [ACCEPTED_GRACE_MS]: our stream may have moved to it). A change opens §2.8's advance guard and reads the volumes.
     */
    fun topology(members: List<String>) {
        if (closed) return
        val now = elapsedMs()
        val before = groupMembers
        groupMembers = members.ifEmpty { listOf(uid) }
        val changed = before.toSet() != groupMembers.toSet()
        for (u in accepted) if (u !in groupMembers) acceptedLeft.getOrPut(u) { now } else acceptedLeft.remove(u)
        val stale = acceptedLeft.filterValues { now - it >= ACCEPTED_GRACE_MS }.keys
        if (stale.isNotEmpty()) {
            accepted = accepted - stale
            acceptedLeft.keys.removeAll(stale)
        }
        if (baselinePending) {
            baseline(groupMembers, accept = true)
        } else if (baselined) {
            // a room that left is forgotten (joining again is a new join) - but remembered for the grace, in case our
            // stream follows it (a follow keeps what the old group's rooms were); our own joins in flight stay known
            for (u in knownMembers) if (u !in groupMembers && u !in joiningNow) knownLeft[u] = now
            knownMembers.retainAll(groupMembers.toSet() + joiningNow)
            for (u in groupMembers) knownLeft.remove(u)
            knownLeft.values.removeAll { now - it >= ACCEPTED_GRACE_MS }
            val outside = joiners(knownMembers, groupMembers, uid)
            // Q4 is about a running session going on: a room grouped in while nothing of ours plays is no joiner yet - the
            // next start's members cap it and the scope judges it then (qa-53b-code 1)
            if (outside.isNotEmpty() && session) {
                host.log("sonos: ${outside.size} room(s) joined our group from outside - accepted")
                accepted = accepted + outside
                knownMembers += outside
                capJoiners(outside)
            }
        }
        if (changed && session) {
            groupChanged(now)
            readVolumes()
        }
    }

    /** The baseline (§2.9): [members] known; with [accept] (an adopt) the app put none of them there. */
    private fun baseline(members: List<String>, accept: Boolean) {
        baselined = true
        baselinePending = false
        knownMembers.clear()
        knownMembers += members
        knownLeft.clear()
        if (accept) accepted = accepted + members.filter { it != uid }
    }

    /**
     * Our own "+" (§2.7): [room] joins by the app's hand - known, never counted (or capped again) as a joiner from
     * outside, also when a topology comes between this and its join ([joinDone] ends it).
     */
    fun joining(room: String) {
        knownMembers += room
        joiningNow += room
    }

    /** Our "+" job ended: its rooms are known only while the topology shows them. */
    fun joinDone(rooms: Collection<String>) {
        joiningNow -= rooms.toSet()
    }

    /** §2.9: joiners louder than the cap brought down to it once, through our actor; each set is our own. */
    private fun capJoiners(rooms: List<String>) {
        val c = cap()?.takeIf { it in 1..99 } ?: return
        work.submit({ transport.capMembers(rooms, c) }) { r ->
            // design 152 §5.3: each set is recorded as ours as it went out (OwnVolumes); a read started before it says nothing
            r.getOrNull()?.let { set -> if (!closed) set.keys.forEach { u -> volGen[u] = (volGen[u] ?: 0) + 1 } }
            r.exceptionOrNull()?.let { host.log("sonos: a joiner's cap failed (${failureReason(it)})") }
            host.changed()
        }
    }

    /**
     * "−" on our own coordinator (§2.6-§2.7): `BecomeCoordinatorOfStandaloneGroup` in our actor (ordered against our
     * plays). Sonos moves the stream to a remaining member; the follow takes it - the poll burst, [candidate] (the
     * first remaining member) asked first by the probe, and the advance guard's window. [then] hears whether the
     * speaker took it. False when nothing was sent (no session of ours: refused, [then] never runs; qa-53b-code 11).
     */
    fun leaveGroup(candidate: String?, then: (Boolean) -> Unit): Boolean {
        if (closed || !session) return false
        val target = uid
        work.submit({ transport.leave(target) }) { r ->
            val ok = r.getOrNull() == true
            r.exceptionOrNull()?.let { host.log("sonos: leaving the group failed (${failureReason(it)})") }
            if (ok && !closed) {
                host.log("sonos: our coordinator left its group - following the stream")
                followSoon(candidate)
            }
            then(ok)
            host.changed()
        }
        return true
    }

    /**
     * §2.8 case 3: our stream may now play on another coordinator - [candidate] (a `MOVED`'s player, a `groups`
     * event's, our "−"'s first member) to the probe through the actor, the advance guard's window, and the poll burst:
     * now, +[BURST_FIRST_MS], +[BURST_SECOND_MS]. The ours-gate (`sameStream`) still decides; nothing is sent.
     */
    private fun followSoon(candidate: String?) {
        groupChanged(elapsedMs())
        if (candidate != null && candidate != uid) work.submit({ transport.hint(candidate) }) {}
        burstPoll()
        work.after(BURST_FIRST_MS) { burstPoll() }
        work.after(BURST_SECOND_MS) { burstPoll() }
    }

    private fun burstPoll() {
        if (!closed && session && snap?.reachable != false) wakePoll()
    }

    /** §2.8's advance guard opens (and the session's probe takes a kept TrackURI) for [SETTLE_MS]. */
    private fun groupChanged(at: Long) {
        groupChangedAt = at
        work.submit({ transport.groupChanged(at) }) {}
    }

    /**
     * A `groups` event (§2.8): the topology is read again (debounced, the renderer's); our group's members changing
     * open the advance guard; and when our former members are now held by another coordinator - our coordinator left
     * them (case 3, if no `MOVED` reached us) or they left us - that coordinator is the follow's candidate.
     */
    private fun groups(e: SocketEvent.Groups) {
        host.groupsChanged()
        val former = groupMembers.filter { it != uid }
        val holder = e.groups.firstOrNull { g -> g.coordinatorId != uid && uid !in g.playerIds && g.playerIds.any { it in former } }
        if (holder != null) {
            followSoon(holder.coordinatorId)
        } else if (e.members.isNotEmpty() && e.members.toSet() != groupMembers.toSet()) {
            groupChanged(elapsedMs())
        }
    }

    // -- volume (§5.3) --

    /**
     * `SetVolume` of our own (the slider, a key press): clamped 0..100 and to the parent's cap in
     * force ([volumeTarget]); the base of the next press. A volume set from elsewhere (the Sonos
     * app, the speaker's buttons) during a session is never pulled down: only what we send is clamped
     * (vibb never fights an external change). A session's start is the one exception: a louder
     * speaker is set to the cap once, before Play ([SonosTransport.capVolume], §5.3). Design 152 §5.3: the press is
     * `queued` until the actor sends it, then the set as it went out ([OwnVolumes]) is the base.
     */
    fun setVolume(volume: Int) {
        if (closed) return
        val v = volumeTarget(volume, cap())
        val q = Queued(v, own.seq, elapsedMs())
        queued[uid] = q
        val target = uid
        work.submit({ transport.volume(v, target) }) { r ->
            r.exceptionOrNull()?.let { host.log("sonos: volume failed (${failureReason(it)})") }
            // sent (its OwnVolumes entry is the base now), refused or dropped: no longer a press on its way
            if (queued[target] === q) queued.remove(target)
            host.changed()
        }
        host.changed()
    }

    /**
     * The player's and the system's slider (`setDeviceVolume`): a lone room as [setVolume]; on a group (design 53
     * §2.12) the value is the new mean - like "Begge", the same delta to every room from the volumes as they were when
     * this slide began (its first event after [DEVICE_SLIDE_GAP_MS] without one; qa-53b-code 6), each clamped
     * ([groupMove]), so sliding back restores the balance.
     */
    fun setDeviceVolume(volume: Int) {
        if (closed) return
        if (!groupLive()) return setVolume(volume)
        val now = elapsedMs()
        val fresh = now - deviceAt > DEVICE_SLIDE_GAP_MS
        deviceAt = now
        withRoomVolumes {
            if (fresh || deviceBase.isEmpty()) deviceBase = roomVolumes()
            setRooms(groupMove(deviceBase, volume, cap()))
        }
    }

    /**
     * [block] with the volumes the app knows - at once, or after one read of those it doesn't (§2.12). A room that
     * didn't answer that read isn't asked again before every press, and the known rooms move without it: one
     * switched-off member never disables the group's keys (qa-53b-code 4).
     */
    private fun withRoomVolumes(block: () -> Unit) {
        val unknown = groupMembers.filter { volumeOf(it) == null && it !in unread }
        if (unknown.isEmpty()) return block()
        readNow(unknown) { if (!closed && groupLive()) block() }
    }

    /** One read of [rooms] (§2.12), absorbed; the rooms that didn't answer are remembered as unread until the next read. */
    private fun readNow(rooms: List<String>, then: () -> Unit) {
        val gens = rooms.associateWith { volGen[it] ?: 0 }
        // design 152 §5.3: a read counts from its start - a set of ours sent after it started outranks it
        val at = elapsedMs()
        memberVolumes.read(rooms) { read ->
            absorb(read, gens, at)
            unread -= read.keys
            unread += rooms.filter { it !in read }
            then()
        }
    }

    /**
     * A volume key: the room's base ([volumeOf], design 152 §5.3: a press on its way, our set, or a newer value the
     * speaker said - a parent's turn-down in the Sonos app is the base, never stepped back up from), else 50 (vibb), +-
     * [delta]. A press up on a speaker already at or above the cap sends nothing: it would be pulled
     * down by an "up" (and the cap forbids going higher). On a group (design 53 §2.12) every room moves by
     * [delta] from its own base ([groupStep]) - the rooms' volumes read first while one is unknown.
     */
    fun adjustVolume(delta: Int) {
        if (closed) return
        if (groupLive()) return withRoomVolumes { setRooms(groupStep(roomVolumes(), delta, cap())) }
        if (volumeStale()) {
            // qa-53d-code 2, design 152 §5.3: the room's newest value is old and no live push covers it (the slow check
            // reads it every ~12 min) - read it first
            keyDelta?.let {
                keyDelta = it + delta
                return
            }
            keyDelta = delta
            val target = uid
            work.submit({ transport.readVolume(target) }) { r ->
                val d = keyDelta ?: return@submit
                keyDelta = null
                r.getOrNull()?.let { volumeSeen(target, it.value, it.at) }
                r.exceptionOrNull()?.let { host.log("sonos: volume read failed (${failureReason(it)})") }
                if (!closed) stepVolume(volumeOf(uid) ?: 50, d)
            }
            return
        }
        stepVolume(volumeOf(uid) ?: 50, delta)
    }

    private fun stepVolume(base: Int, delta: Int) {
        val c = cap()?.takeIf { it in 1..99 }
        if (delta > 0 && c != null && base >= c) return host.log("sonos: volume at the cap ($c) - up ignored")
        setVolume(base + delta)
    }

    /**
     * Design 152 §5.3 (qa-53d-code 2): our room's newest value - a press, our set, a value the speaker said, a read - is
     * older than [SonosSession.AUX_MIN_MS], or there is none, and no live push covers it (acknowledged, socket open).
     */
    private fun volumeStale(): Boolean {
        if (uid in events.volumeSubscribed) return false
        val st = volState[uid]
        val newest = listOfNotNull(queued[uid]?.at, sentOf(uid)?.at, st?.seen?.at, st?.held?.at, snap?.volumeAt).maxOrNull() ?: return true
        return elapsedMs() - newest > SonosSession.AUX_MIN_MS
    }

    /**
     * One room's own slider in the sheet's group block (§2.12): that room only, clamped like every set of ours. Not
     * while the session isn't ours to drive.
     */
    fun setRoomVolume(room: String, volume: Int) {
        if (closed || !groupLive() || room !in groupMembers) return
        setRooms(mapOf(room to volumeTarget(volume, cap())))
    }

    /**
     * The "Begge"/"Alle" slider (§2.12): every room by the same delta from the volumes as they were when this drag
     * ([drag], the view model's id of it) began - so dragging back restores the balance - each clamped ([groupMove]).
     */
    fun setGroupVolume(mean: Int, drag: Long) {
        if (closed || !groupLive()) return
        if (dragId != drag) {
            dragId = drag
            dragBase = roomVolumes()
        }
        // the known rooms move (one unreadable member never disables the slider; qa-53b-code 4)
        if (dragBase.size < 2) return host.log("sonos: a group drag before two rooms' volumes are known - ignored")
        setRooms(groupMove(dragBase, mean, cap()))
    }

    /** Our session drives a group (§2.12's group rules apply): a session of ours, the topology's group. */
    private fun groupLive(): Boolean = session && grouped() && snap?.ours == true

    /**
     * Each room to its volume (§2.12): our coordinator through our actor ([setVolume]), every other member through
     * [memberVolumes] (latest-wins, off our actor). A room already at its target gets nothing, and nothing is ever sent
     * above the cap: a raise leaves a room at or above it where it is (`roomMove`), so such a target is no set of ours -
     * sending it back would set a stale read's value and record a louder volume set elsewhere as our own (qa-53b-code 3).
     */
    private fun setRooms(targets: Map<String, Int>) {
        val c = cap()?.takeIf { it in 1..99 }
        for ((u, v) in targets) {
            if (volumeOf(u) == v || (c != null && v > c)) continue
            if (u == uid) {
                setVolume(v)
            } else {
                ownMemberSet(u, v)
                memberVolumes.set(u, v)
            }
        }
        host.changed()
    }

    /**
     * Our own set of a member: its base while it waits in the members' sender (design 152 §5.3 `queued`; the sender
     * records it as it goes out), and a newer generation than any read already under way (§2.12).
     */
    private fun ownMemberSet(u: String, v: Int) {
        queued[u] = Queued(v, own.seq, elapsedMs())
        volGen[u] = (volGen[u] ?: 0) + 1
    }

    /**
     * The members' volumes as read (§2.12), each through the one verdict (design 152 §5.3) at the read's start [at] - a
     * value other than our own last set, past its hold, is the room's (the Sonos app changed it since, and that volume
     * is never pulled down by the cap, 26a §5.3) - but only a read that started after that room's last own set
     * ([gens], the generation at its start): an older one says nothing of the set (qa-53b-code 3).
     */
    private fun absorb(read: Map<String, Int>, gens: Map<String, Int>, at: Long) {
        for ((u, v) in read) {
            if ((volGen[u] ?: 0) != (gens[u] ?: 0)) continue
            volumeSeen(u, v, at)
        }
    }

    /** The members' volumes read now (§2.12: the sheet opening, the group's members changing). */
    fun readVolumes() {
        if (closed || !grouped()) return
        readNow(groupMembers) { host.changed() }
    }

    /**
     * The managed config changed (the restrictions broadcast; design 26a §5.3, qa-26a-corrections M1):
     * the cap in force went below our own last set (the override or the pause ended after the keys
     * turned the room up) - one `SetVolume` of the cap. A volume nobody of ours set (the Sonos app's,
     * [volOpt] null) or one at or below the cap is left alone: vibb never fights an external change.
     * Per room since design 53 §2.12: each room of the group whose own last set by us is above it. Design 152 §5.3: a
     * room whose base is our own set ([ownVolumeBase]) - a raise the speaker's buttons made since is never pulled down,
     * our own raise over an override's cap always is when the override ends.
     */
    fun capChanged() {
        if (closed || !session) return
        val c = cap()?.takeIf { it in 1..99 } ?: return
        val now = elapsedMs()
        val over = (listOf(uid) + groupMembers).distinct()
            .mapNotNull { u -> ownVolumeBase(queuedOf(u), sentOf(u), settled(u, now), now)?.takeIf { it > c }?.let { u to it } }.toMap()
        if (over.isEmpty()) return
        host.log("sonos: the cap went down to $c - our own ${over.size} louder set(s) follow it")
        setRooms(over.mapValues { c })
    }

    // -- the sleep timer's end (§5.2) --

    /**
     * Three `SetVolume` steps (2/3, 1/3, 0 of the volume we last read) 1 s apart, Pause, then the
     * volume put back so the next play isn't silent - one actor job, cancelled by [cancelFade] (the
     * volume is restored at once). [done] runs on the main thread when it is over. Nothing of ours
     * playing: just [done].
     *
     * A group (design 53-b, the user, 2026-10-21: "den bør slå av alle grouped høyttalere"): every other member
     * whose volume the app knows steps down with our coordinator from its own volume - through [memberVolumes]
     * (latest-wins, off our actor: a switched-off member never delays the Pause), never above the cap - and gets
     * its own pre-fade volume back after the Pause (which stops the whole group), as the coordinator does. Reads
     * during the ramp say nothing of the rooms' volumes (their generation is bumped at both ends).
     */
    fun fadeOutAndPause(done: () -> Unit) {
        val now = elapsedMs()
        val s = snap
        if (closed || !session || s == null || !s.ours || effectiveTransport(now) != TransportState.PLAYING) return done()
        if (volumeStale()) {
            // qa-53d-code 2, design 152 §5.3: the ramp's base - and what it puts back after the Pause - is read first when
            // the room's newest value is old and no push covers it: a parent's turn-down at bedtime is never undone
            fade?.set(true)
            val reading = AtomicBoolean(false)
            fade = reading
            val target = uid
            work.submit({ transport.readVolume(target) }) { r ->
                if (fade === reading) fade = null
                r.getOrNull()?.let { volumeSeen(target, it.value, it.at) }
                r.exceptionOrNull()?.let { host.log("sonos: volume read failed (${failureReason(it)})") }
                // a pause or a new timer meanwhile cancelled it: no ramp, no end reported (as a cancelled ramp)
                if (!reading.get()) fadeFrom(done)
            }
            return
        }
        fadeFrom(done)
    }

    private fun fadeFrom(done: () -> Unit) {
        val now = elapsedMs()
        val s = snap
        if (closed || !session || s == null || !s.ours || effectiveTransport(now) != TransportState.PLAYING) return done()
        val base = volumeOf(uid) ?: s.volume
        if (base == null) {
            pause()
            return done()
        }
        fade?.set(true)
        val cancel = AtomicBoolean(false)
        fade = cancel
        verbAt = now
        bookmarkNow(force = false)
        host.ramp(base)
        val target = uid
        val others = if (grouped()) roomVolumes().filterKeys { it != target } else emptyMap()
        others.keys.forEach { volGen[it] = (volGen[it] ?: 0) + 1 }
        val c = cap()?.takeIf { it in 1..99 }
        val members = memberVolumes
        work.submit({
            var paused = false
            try {
                for (f in listOf(2.0 / 3, 1.0 / 3, 0.0)) {
                    if (cancel.get()) break
                    for ((u, b) in others) members.set(u, volumeTarget((b * f).roundToInt(), c))
                    transport.volume((base * f).roundToInt(), target)
                    sleep(RAMP_STEP_MS)
                }
                if (!cancel.get()) paused = transport.pause(target)
            } finally {
                for ((u, b) in others) members.set(u, b)
                transport.volume(base, target)
            }
            paused
        }) { r ->
            others.keys.forEach { volGen[it] = (volGen[it] ?: 0) + 1 }
            if (fade === cancel) fade = null
            host.ramp(null)
            r.exceptionOrNull()?.let { host.log("sonos: sleep fade failed (${failureReason(it)})") }
            if (r.getOrNull() == true) {
                val at = elapsedMs()
                frozen = OptPos(spec(at).positionAt(at) / 1000.0, at, snap?.uri)
                optTr = Opt(TransportState.PAUSED_PLAYBACK, at)
            }
            // a cancelled ramp (a pause, a new timer) never reports the timer's end (qa-26a-step3a-code M3)
            if (!cancel.get()) done()
            host.changed()
        }
    }

    /** A pause or a new timer during the ramp: stop stepping and put the volume back. */
    fun cancelFade() {
        fade?.set(true)
    }

    companion object {
        /** Design 54 §2.12 (vibb's `sonos_step`): a context's previous more than this far in restarts the track at 0. */
        const val CONTEXT_RESTART_MS = 5_000L

        /** `pending`/`optTr` hold against stale polls until confirmed or this passes (QA A, 4408-4420). */
        const val SETTLE_MS = 8_000L

        /** Design 152 §5.4: a burst of `groupVolume` events (10-40 ms apart) reads the members once, this long after its last. */
        const val GROUP_READ_DEBOUNCE_MS = 300L

        /** Design 152 §6 (AM-123): a share start's landing is looked at again by polls at +4 s and +8 s ... */
        const val STALL_FIRST_MS = 4_000L
        const val STALL_SECOND_MS = 8_000L

        /** ... and the watch ends unanswered this long after the landing (no poll came to decide it). */
        const val STALL_GIVE_UP_MS = 30_000L

        /** [HandOverTiming]'s once-lines: the first PLAYING poll and socket event of a hand-over. */
        private const val POLL_PLAYING = "poll-playing"
        private const val WS_PLAYING = "ws-playing"

        /** `SONOS_SEEK_TOL_S`, `SONOS_SEEK_HOLD_S`, `SONOS_SEEK_SPACING_S`, `SEEK_TAIL_S`. */
        const val SEEK_TOL_S = 6.0
        const val SEEK_HOLD_MS = 12_000L
        const val SEEK_SPACING_MS = 700L
        const val SEEK_TAIL_S = 5.0

        /** The tail that makes a following STOPPED an episode's natural end. */
        const val ENDS_NEAR_S = 20.0

        /** The state table's transient: the first failed polls read BUFFERING (§3.2). */
        const val TRANSIENT_FAILURES = 3

        /** The bookmark's age term at most (vibb's sidecar measurement lag; design 26a §9). */
        const val BOOKMARK_AGE_MAX_MS = 5_000L

        /** Design 53 §2.4: a poll's non-forced bookmark at most this often (the confirm and 1 s polls), unless the transport changed. */
        const val BOOKMARK_MIN_MS = 5_000L

        /** Design 53 §2.3: an event wakes a confirm poll at most this often (an IDLE or a `MOVED` at once). */
        const val EVENT_WAKE_MIN_MS = 1_000L

        /**
         * Design 53-d (53-a's IDLE recheck, generalised): a confirm poll that doesn't show the change an event we
         * didn't cause showed asks once more after this ...
         */
        const val CONFIRM_EVERY_MS = 1_000L

        /** ... while the next one stays within this of the event: the UPnP lag measured (0.3-2.6 s), then the normal cadence. */
        const val CONFIRM_UNTIL_MS = 4_000L

        /** The seek hold ends on a PLAYING or PAUSED event this close to the target (the socket's position is exact). */
        const val SEEK_EVENT_TOL_MS = 1_000L

        /** `RelTime` truncates: a poll's display anchor is half a second on (design 53 §2.4, display only). */
        const val POLL_HALF_MS = 500L

        /** The disagreement rule: a poll counts against the socket only this long after its last event. */
        const val DISAGREE_AFTER_MS = 3_000L

        /**
         * Design 53-d (qa-53d-code 1): a step, a new pick or the player's stop reads the old item's place live first when
         * the last measurement is older than this (today's cruise: without the slow check it rarely is).
         */
        const val LIVE_BOOKMARK_AFTER_MS = SonosSession.POLL_CRUISE_MS

        /** The live classify of a switch home (`/state?live=1`, 1021-1039). */
        const val LIVE_BUDGET_MS = 1_500L

        /** Design 53 §2.8: the poll burst after a group change that may have moved our stream - now, then these. */
        const val BURST_FIRST_MS = 1_500L
        const val BURST_SECOND_MS = 3_500L

        /** The system's slider on a group: a gap this long between its events starts a new slide (a new base). */
        const val DEVICE_SLIDE_GAP_MS = 1_000L

        /** An accepted room that left our group stays accepted this long (the probe's window: our stream may follow it). */
        const val ACCEPTED_GRACE_MS = SonosSession.MIGRATE_WINDOW_MS

        /** The sleep ramp's step (§5.2). */
        const val RAMP_STEP_MS = 1_000L

        /** A Storytel mint on a room (design 26b §5.1): the asset call (vibb `asset_url(id, timeout=6)`). */
        const val MINT_TIMEOUT_MS = 6_000L

        /**
         * ... and the whole mint, the wait for the server's JWT included. Every job behind it in the
         * room's actor - a poll, a pause, a volume key, a hand-off - waits up to this long (the actor is
         * serial and never cancels a job): accepted, as the hand-off's budget (`HANDOFF_MS`) and the
         * actor's drain (`SonosActor.DRAIN_MS`) cover it (design 26b §5.1, the merge's 4b list).
         */
        const val MINT_BUDGET_MS = 10_000L

        private const val FAR_PAST = -1_000_000_000_000L
    }
}
