package me.vibb.music.playback

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.core.content.FileProvider
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.vibb.music.BuildConfig
import me.vibb.music.R
import me.vibb.music.bridge.Bridge
import me.vibb.music.bridge.LAUNCHER_PACKAGES
import me.vibb.music.bridge.LiveBridge
import me.vibb.music.bridge.NowPlayingKeys
import me.vibb.music.bridge.nowPlayingControls
import me.vibb.music.data.BookmarkRow
import me.vibb.music.data.DownloadRow
import me.vibb.music.data.NowPlayingRow
import me.vibb.music.data.PositionRow
import me.vibb.music.data.RepeatRow
import me.vibb.music.data.ShuffleRow
import me.vibb.music.data.Snapshot
import me.vibb.music.data.Store
import me.vibb.music.logic.CallAction
import me.vibb.music.logic.ForegroundHold
import me.vibb.music.logic.HOLD_CHECK_MS
import me.vibb.music.logic.HoldShown
import me.vibb.music.logic.HoldVerdict
import me.vibb.music.logic.ResumptionRefused
import me.vibb.music.logic.Unresumable
import me.vibb.music.logic.holdPressedAgain
import me.vibb.music.logic.holdResumptionAsked
import me.vibb.music.logic.holdResumptionSettled
import me.vibb.music.logic.holdStarted
import me.vibb.music.logic.holdVerdict
import me.vibb.music.logic.CallPause
import me.vibb.music.logic.ItemPosition
import me.vibb.music.logic.ItemRef
import me.vibb.music.logic.NetCaps
import me.vibb.music.logic.QueuePlan
import me.vibb.music.logic.TransportAction
import me.vibb.music.logic.callMode
import me.vibb.music.logic.callPauseStep
import me.vibb.music.logic.callTimerEnded
import me.vibb.music.logic.SleepEvent
import me.vibb.music.logic.sleepAtEndAfter
import me.vibb.music.logic.artOrCover
import me.vibb.music.logic.SESSION_ART_READERS
import me.vibb.music.logic.sessionArtAuthority
import me.vibb.music.logic.Repeat
import me.vibb.music.logic.canRepeat
import me.vibb.music.logic.canShuffle
import me.vibb.music.logic.moveOnIndex
import me.vibb.music.logic.coverTapAwaitsBook
import me.vibb.music.logic.coverTapPlan
import me.vibb.music.logic.scoped
import me.vibb.music.logic.MIX_KEY
import me.vibb.music.logic.MixRef
import me.vibb.music.logic.Run
import me.vibb.music.logic.RunEnd
import me.vibb.music.logic.afterRun
import me.vibb.music.logic.encodeMix
import me.vibb.music.logic.mixDropsSpotify
import me.vibb.music.logic.mixPlayableFrom
import me.vibb.music.logic.mixTapQueue
import me.vibb.music.logic.mixView
import me.vibb.music.logic.restoredMix
import me.vibb.music.logic.runEnd
import me.vibb.music.logic.segmentAt
import me.vibb.music.logic.toggledMix
import me.vibb.music.logic.failureMessage
import me.vibb.music.logic.NO_AUDIO
import me.vibb.music.logic.noAudioBooks
import me.vibb.music.logic.storytelCantMint
import me.vibb.music.logic.storytelFailureMessage
import me.vibb.music.logic.storytelMintBlocked
import me.vibb.music.logic.storytelPausesInPlace
import me.vibb.music.logic.storytelRecordsError
import me.vibb.music.storytel.StorytelAccount
import me.vibb.music.logic.finished
import me.vibb.music.logic.isSpotify
import me.vibb.music.logic.shuffleShown
import me.vibb.music.logic.isSpotifyContext
import me.vibb.music.logic.itemCacheKey
import me.vibb.music.logic.sealedCacheKey
import me.vibb.music.logic.nextAction
import me.vibb.music.logic.nowWindow
import me.vibb.music.logic.wantArtDelay
import me.vibb.music.logic.overlapStart
import me.vibb.music.logic.pickPlan
import me.vibb.music.logic.playAllowed
import me.vibb.music.logic.previousAction
import me.vibb.music.logic.publicOnly
import me.vibb.music.logic.heldAhead
import me.vibb.music.logic.heldItems
import me.vibb.music.logic.homePlan
import me.vibb.music.logic.resumeFrom
import me.vibb.music.logic.resumeOverlapMs
import me.vibb.music.logic.storedPlan
import me.vibb.music.logic.storedRowAwaitsBook
import me.vibb.music.logic.seekGate
import me.vibb.music.logic.smallArtMissing
import me.vibb.music.logic.SpotifyNote
import me.vibb.music.logic.spotifyDiagLogOn
import me.vibb.music.logic.spotifyNoteLine
import me.vibb.music.logic.spotifyInCall
import me.vibb.music.logic.spotifyNetworkLine
import me.vibb.music.logic.sourceId
import me.vibb.music.logic.streamAllowed
import me.vibb.music.logic.swipeTarget
import me.vibb.music.logic.toggledQueue
import me.vibb.music.logic.flippedQueue
import me.vibb.music.logic.withItemArt
import me.vibb.music.media.ItemTag
import me.vibb.music.media.MediaCache
import me.vibb.music.model.Entry
import me.vibb.music.model.PlayItem
import me.vibb.music.model.Source
import me.vibb.music.sonos.HandOverTiming
import me.vibb.music.sonos.PlayBodies
import me.vibb.music.sonos.RendererChoice
import me.vibb.music.sonos.SonosHome
import me.vibb.music.sonos.SonosLocks
import me.vibb.music.sonos.SonosRenderer
import me.vibb.music.sonos.RoomVerdict
import me.vibb.music.sonos.SonosSuspension
import me.vibb.music.sonos.SonosTail
import me.vibb.music.sonos.adoptIndex
import me.vibb.music.sonos.SonosParkRetry
import me.vibb.music.sonos.adoptPlan
import me.vibb.music.sonos.isQueueMarker
import me.vibb.music.sonos.shareBaselineOf
import me.vibb.music.sonos.Room
import me.vibb.music.sonos.SpeakerCache
import me.vibb.music.sonos.RoomsView
import me.vibb.music.sonos.allowedRooms
import me.vibb.music.sonos.groupAllowed
import me.vibb.music.sonos.joinOffered
import me.vibb.music.sonos.leaveOffered
import me.vibb.music.sonos.mustLeaveRoom
import me.vibb.music.sonos.roomMembers
import me.vibb.music.sonos.sessionAllowed
import me.vibb.music.sonos.ourLiveSession
import me.vibb.music.sonos.roomVerdict
import me.vibb.music.spotify.SpotifyRenderer
import me.vibb.music.sync.ArtWants
import me.vibb.music.sync.CacheThrough
import me.vibb.music.sync.ItemErrors
import me.vibb.music.sync.NewNotifier
import me.vibb.music.sync.Sync
import me.vibb.music.sync.netCaps
import me.vibb.music.ui.MainActivity
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The queue the player holds, in play order (or shuffled); the service's, read by [LocalRenderer.saveNow]. */
internal class Active(
    val entry: Entry,
    /**
     * The entry's playable items in the shown order (for shuffle off and the list), kept to [favourites]; a flip
     * reverses it (design 39 §3.3).
     */
    var order: List<PlayItem>,
    var items: List<PlayItem>,
    val positions: MutableMap<String, ItemPosition>,
    val copies: MutableSet<String>,
    val downloads: MutableMap<String, DownloadRow>,
    var shuffled: Boolean,
    /** Cover hash -> its ≤ 300 px copy: only copies that exist, made off the main thread (design
     * 27, QA H2); read and filled on the main thread. */
    val art: MutableMap<String, Uri>,
    /** The player's duration per item, once known (done marks don't depend on the listing's). */
    val durations: MutableMap<String, Long> = mutableMapOf(),
    /** Items whose cached bytes are stale (design 30 §1.6): they play plain http, no cache (`ItemTag.uncached`). */
    val uncached: MutableSet<String> = mutableSetOf(),
    /** Storytel books whose `no_audio` is within its day (design 158 D17, `noAudioBooks`): skipped, never minted again. */
    val noAudio: MutableSet<String> = mutableSetOf(),
    /** [order]'s direction (`Snapshot.shownNewestFirst`, design 39): a `FLIP_ORDER` to it already is nothing to do. */
    var shownNewestFirst: Boolean = false,
    /** The entry's repeat (design 49 §1.2, `Snapshot.repeatOf`): the renderer's through `setModes`; off ends the queue. */
    var repeat: Repeat = Repeat.OFF,
    /**
     * Where the current run of play-time failures began (qa-music-a-code 1): `onError`'s move-on stops once its lap is
     * back there (`moveOnIndex`'s origin); cleared when an item really plays (the 15 s save tick, or a natural end). A
     * new queue is a new [Active]: none.
     */
    var failRunFrom: Int? = null,
    /**
     * The queue's scope (design r8 §1.2): [order] holds only these keys, kept on every rebuild (restore, adopt, a room and
     * back). Since design r12 the keys of a favourites queue's run ([mix]); a stored r8 row restores with its own. Null:
     * the whole entry.
     */
    val favourites: Set<String>? = null,
) {
    /**
     * The favourites queue this queue is a run of (design r12 §3.3; the service's own [MixQueue], set by `startRun`):
     * the row writers store it and write no bookmark. Null: an entry's queue.
     */
    var mix: MixQueue? = null

    /**
     * Design 54 R2: on a room, a Spotify entry's listing - the keys of `Snapshot.visible` in the listing's own order,
     * never [order]'s direction or the favourites scope (the speaker's queue follows the link's order). Null for every
     * other queue.
     */
    var listed: List<String>? = null

    /** [favourites] as `NowPlayingRow.favourites` stores it. */
    fun storedScope(): String? = favourites?.joinToString("\n")

    /** [mix] as `NowPlayingRow.mix` stores it (the whole queue, whichever renderer). */
    fun storedMix(): String? = mix?.let { encodeMix(it.all) }
}

/**
 * The favourites queue (design r12 §3.2-§3.3): every heart at the tap, newest first (or shuffled), played as runs - the
 * consecutive refs of one entry, each an ordinary one-entry [Active] on its entry's renderer. Main thread only.
 */
internal class MixQueue(
    /** The tap's unshuffled view: shuffle off goes back to it ([toggledMix]). */
    var order: List<MixRef>,
    /** The queue fixed at the tap in play order (shuffled or not), whichever renderer holds it: `now_playing.mix`. */
    var all: List<MixRef>,
    var shuffled: Boolean,
    /** The queue's repeat (its own row, `MIX_KEY`): ALL wraps the queue, ONE repeats inside the run. */
    var repeat: Repeat,
) {
    /** [all] as this renderer holds it (a room leaves out own files and Spotify; back home they are in again). */
    var items: List<MixRef> = all

    /** The playing ref's index in [items], as the last run start or item change left it. */
    var index: Int = 0

    /** The run the renderer holds (its entry, its first index in [items], its keys). */
    var run: Run = Run("", 0, emptyList())

    /** Where a run of play-time failures across runs began ([mixPlayableFrom]'s origin); cleared by 15 s of play or an end. */
    var failRunFrom: Int? = null

    /** An account line ended Spotify for this queue (`mixDropsSpotify`): every Spotify ref is skipped until a new tap. */
    var spotifyOut: Boolean = false
}

/**
 * The one player (design 21 §4.6): Media3 ExoPlayer behind a [MediaSession] in a
 * [MediaSessionService] (FGS `mediaPlayback`, started only by a tap or a media command - QA #1).
 * Audio focus pauses for a call and resumes after it, becoming-noisy pauses, headset and AVRCP
 * buttons come through the session. The queue rules (logic/Queue.kt, Transport.kt, Bookmarks.kt)
 * are vibb's; this class wires them to the player:
 * - positions per item on pause, item change, every 15 s and when the task goes; a queue played to
 *   its end drops the bookmark and the partial positions (`clear_state`, done marks stay); the last
 *   queue is stored and comes back paused - its controls load it paused first;
 * - a cover tap on the entry already loaded continues it, as vibb's tile press (never restarts);
 * - an item that can't play now ("Ikke lastet ned - trenger Wi-Fi") is skipped, the queue moves on;
 * - a failed stream of a listed url goes into `item_errors` (21b §6), a broken copy is dropped so
 *   the next sync fetches it again;
 * - the sleep timer fades out over ~10 s and pauses; a manual pause cancels it;
 * - "Spill av på": the phone or a connected Bluetooth/wired output (`setPreferredAudioDevice`)
 *   until that device goes - or, for the phone, until headphones arrive; or a Sonos room.
 * Who plays is the [Renderer] (design 26a §0): the phone's [LocalRenderer] (the ExoPlayer), Spotify's
 * web player on the phone ([SpotifyRenderer], design 26c §5.10: a Spotify entry's) or a Sonos room's
 * [SonosRenderer], changed only by [attach]; the session wraps `KidPlayer(renderer.player)`.
 * Nothing here ever starts playback by itself.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val writer = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: Store
    private lateinit var renderer: Renderer

    /** The phone's player: the renderer unless a Sonos room plays, and where "Spill av på"'s output axis applies. */
    private lateinit var local: LocalRenderer

    /** The household: Wi-Fi, the speaker cache, the rooms, renderer.json (design 26a §2.1, §4.1). */
    private lateinit var home: SonosHome

    /** The wake and Wi-Fi locks a Sonos session holds while it plays (design 26a §6.3). */
    private lateinit var locks: SonosLocks

    /**
     * Spotify's web player on the phone (design 26c §5.10): made at the first Spotify start (never at a restore
     * of nothing Spotify: no page, no Connect device by itself), kept for the service's life, released in
     * [onDestroy]. A renderer like the others: only [attach] makes it the current one.
     */
    private var spotify: SpotifyRenderer? = null
    private var session: MediaSession? = null
    private val audio by lazy { getSystemService(AudioManager::class.java) }

    /**
     * Who plays is settled (design 26a §4.7, QA H5): every custom command and playback resumption
     * awaits it first, so a RESUME after a restart can never start the phone under a playing speaker
     * (vibb's double-playback trap, `sonos_renderer.py` check 2). Complete at once in onCreate when
     * renderer.json says the phone; else after [adopt]'s one classify of the stored room.
     */
    private val rendererReady = RendererGate()

    /**
     * One command at a time where the renderer matters (qa-26a-step3a-code M2): a switch suspends for
     * a hand-off and IO, and a pick or a play arriving meanwhile must neither switch twice nor start a
     * queue built for the other renderer. Uncontended it never suspends (the commands stay synchronous).
     */
    private val switching = Mutex()

    private var active: Active? = null
    private var lastIndex = -1
    private var sleepEndsAt: Long? = null
    private var sleepMinutes: Int? = null

    /** "Til slutten" (design 50 §1.2): the renderer pauses at the current item's end ([Renderer.pauseAtItemEnd]). */
    private var sleepAtEnd = false
    /** A pause the service makes itself (the sleep timer's end, a renderer switch): not the kid's, so it
     * never cancels the sleep timer. */
    private var selfPausing = false
    private var faultAt: Long? = null
    private var faultKey: String? = null
    private val faults = ArrayDeque<Long>()
    /** An [Output.key]; null = the system's routing. */
    private var chosenOutput: String? = null

    /**
     * The parent's room scope as the library last said (design 26a §5.5; null = every room): the
     * sheet's rows and the renderer's belt read it, and the speaker cache's prune keeps its rooms. The decisions (the
     * switch, the leave) read the library itself.
     */
    @Volatile private var roomScope: List<String>? = null
        set(value) {
            field = value
            home.roomScope = value
        }

    override fun onCreate() {
        super.onCreate()
        store = Store.get(this)
        home = SonosHome(this)
        HandOverTiming.sink = SonosHome::handOver
        locks = SonosLocks(this)
        attach(LocalRenderer(this, store, scope, writer) { active }.also { local = it })
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN, MainActivity.OPEN_PLAYER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, KidPlayer(renderer.player)).setCallback(callback).setSessionActivity(open).build()
        // 2026-11-04: off a secure lock screen (VISIBILITY_SECRET) - the launcher's lock tile reads the session.
        setMediaNotificationProvider(SecretMediaNotification(DefaultMediaNotificationProvider.Builder(this).build().also { it.setSmallIcon(R.drawable.ic_stat_vibb_music) }))
        audio.registerAudioDeviceCallback(deviceCallback, handler)
        PlayerHub.position = { renderer.positionMs() }
        LiveBridge.acquire(this)
        PlayerHub.suspendStop = { scope.launch { suspendStop() } }
        PlayerHub.capChanged = {
            (renderer as? SonosRenderer)?.let {
                it.controller.capChanged()
                // design 54 R2: the managed config may have moved the edge - the speaker's sleep timer follows it
                it.edgeChanged()
            }
        }
        modeInCall = callMode(audio.mode)
        audio.addOnModeChangedListener(mainExecutor, modeListener)
        // Design 26a §4.7: the phone settles at once; a room only after one classify of it (adopt).
        val choice = home.choice()
        scope.launch {
            try {
                // the scope before anything shows a room or adopts one (qa-26a-step3c-code L7)
                roomScope = allowedRoomsNow()
                publish()
                if (startupLook(choice)) adopt(choice)
            } finally {
                rendererReady.settle()
            }
        }
        // Design 26a §5.5, qa-26a-step3c-code M1: the household's groups changed (the sheet's
        // refresh, a scan, the scope's watch below) - the sheet again, and a session on a room whose
        // group now holds a forbidden room leaves it.
        scope.launch {
            home.rooms.state.collect { view ->
                // design 53 §2.8: the renderer hears the grouping first - a room grouped in from outside is accepted (Q4)
                // and capped before anything judges it, and the label follows - then the sheet and the scope's look
                (renderer as? SonosRenderer)?.topology(view.rooms)
                groupSettled(view)
                publish()
                if (renderer is SonosRenderer) leaveIfNotAllowed()
            }
        }
        // Design 26a §5.5: a new room scope (the sync applied a library) narrows the sheet, and a
        // session on a room it dropped is stopped - bookmark first - and comes home paused.
        scope.launch {
            store.libraries().map { it?.sonosRooms }.distinctUntilChanged().flowOn(Dispatchers.IO).collect { rooms ->
                roomScope = rooms
                publish()
                leaveIfNotAllowed()
            }
        }
        // M1: while a session plays on a room under a limited scope, the household's groups are read
        // every [SCOPE_WATCH_MS] (one GetZoneGroupState, never a discovery round), so a forbidden room
        // an adult groups into ours is noticed. Design 53 §2.8: the group watch - whatever the scope while
        // the room's event socket isn't healthy (grouping done outside the app is followed without it too).
        scope.launch {
            while (true) {
                delay(SCOPE_WATCH_MS)
                val sonos = renderer as? SonosRenderer ?: continue
                if (sonos.showsPlaying && (roomScope != null || !sonos.socketHealthy)) withContext(Dispatchers.IO) { home.rooms.refreshQuietly() }
            }
        }
        // A picture landing (the sync copied it) refreshes the current item's artwork (QA M5/H2).
        scope.launch { store.coversVersion.collect { refreshArt() } }
        // Design 26c §5.2: a parsed library with no Spotify entry (the phone unbound, the parent removed them): the
        // web player's page, its cookies and storage, the account marker and the token go - also for a page an
        // earlier run left on disk (its marker). An unreadable library keeps everything (qa-21-step2-code H1).
        scope.launch {
            store.libraries().map { lib -> lib != null && lib.entries.none { isSpotify(it) } }.distinctUntilChanged().flowOn(Dispatchers.IO).collect { none ->
                if (none && (spotify != null || withContext(Dispatchers.IO) { SpotifyRenderer.pageAccountFile(this@PlaybackService).exists() })) {
                    spotifyRenderer().forget()
                }
            }
        }
        // qa-26c-emu-music-code N1: the Spotify entries as listed now, for the session's play of a flipped entry
        scope.launch {
            store.libraries().map { lib -> lib?.entries?.filter { isSpotify(it) }?.associateBy { it.id }.orEmpty() }.distinctUntilChanged()
                .flowOn(Dispatchers.IO).collect { spotifyEntriesNow = it }
        }
        // Design 26c §5.9 (qa-26c-step6-code L4): a parsed library drops the live-track rows of entries no longer in
        // context mode (gone, or listed again) - a flip back to context months later starts from Spotify's top
        scope.launch {
            store.libraries().map { lib -> lib?.entries?.filter { isSpotifyContext(it) }?.map { it.key }?.toSet() }.distinctUntilChanged()
                .flowOn(Dispatchers.IO).collect { keys -> if (keys != null) withContext(writer) { store.pruneSpotifyContexts(keys) } }
        }
        publish()
    }

    /** [leaveDisallowedRoom] once the renderer is settled, under the switch lock. */
    private suspend fun leaveIfNotAllowed() {
        rendererReady.await()
        switching.withLock { leaveDisallowedRoom() }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    // --- the media button's foreground hold (compat-fix-1; logic/ForegroundHold.kt) ---

    /** Set while the service holds the foreground for a media button press; null otherwise. Main thread only. */
    private var hold: ForegroundHold? = null
    private val holdCheck = Runnable { checkHold() }

    /**
     * A media button (`KidMediaButtonReceiver`'s foreground start, or Media3's own notification buttons) while not in the
     * foreground: into the foreground at once - Media3's notification if it is up, else a silent placeholder in its
     * place - so no path can miss Android's deadline; [checkHold] lets go.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) holdForeground()
        return super.onStartCommand(intent, flags, startId)
    }

    private fun holdForeground() {
        val now = SystemClock.elapsedRealtime()
        val current = hold
        // Already in the foreground (0: not; the NONE constant is deprecated): this start is answered.
        val inForeground = foregroundServiceType != 0
        // QA L2: a second press during the hold after Media3 left the foreground is a start to answer too.
        if (!inForeground && !enterForeground()) return
        hold = if (current != null) holdPressedAgain(current, now) else if (inForeground) return else holdStarted(now)
        lookAtHold(HOLD_CHECK_MS)
    }

    /** Into the foreground with Media3's notification if it is up, else the placeholder. False when Android refuses (a
     * plain start from the background: nothing is owed; anything else is logged, QA L3). */
    private fun enterForeground(): Boolean = try {
        startForeground(MEDIA_NOTIFICATION_ID, mediaNotificationUp() ?: holdPlaceholder(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        true
    } catch (e: Exception) {
        // Android's refusal of a start from the background: a fixed line since 2026-11-26 (it was silent), always on
        if (e is android.app.ForegroundServiceStartNotAllowedException) {
            Log.i(TAG, "No foreground hold: a start from the background not allowed")
        } else {
            Log.w(TAG, "No foreground hold: ${e.javaClass.simpleName}")
        }
        false
    }

    /** A resumption asked during the hold: counted, and heard when [future] settles. */
    private fun holdOn(future: ListenableFuture<MediaSession.MediaItemsWithStartPosition>) {
        val current = hold ?: return
        hold = holdResumptionAsked(current)
        future.addListener({ resumptionSettled(future) }, mainExecutor)
    }

    /** A resumption the hold counted settled: [future] failed with a [ResumptionRefused], or gave items. */
    private fun resumptionSettled(future: ListenableFuture<MediaSession.MediaItemsWithStartPosition>) {
        val current = hold ?: return
        val refused = try {
            future.get()
            null
        } catch (e: Exception) {
            ((e as? java.util.concurrent.ExecutionException)?.cause as? ResumptionRefused)?.why ?: Unresumable.NOTHING
        }
        hold = holdResumptionSettled(current, refused, SystemClock.elapsedRealtime())
        lookAtHold(0)
    }

    private fun lookAtHold(delayMs: Long) {
        handler.removeCallbacks(holdCheck)
        handler.postDelayed(holdCheck, delayMs)
    }

    private fun checkHold() {
        val verdict = holdVerdict(hold, holdShown(), playingNow(), SystemClock.elapsedRealtime())
        if (verdict != HoldVerdict.WAIT) hold = null
        when (verdict) {
            HoldVerdict.WAIT -> lookAtHold(HOLD_CHECK_MS)
            HoldVerdict.DONE -> Unit
            HoldVerdict.RELEASE_DETACH -> stopForeground(STOP_FOREGROUND_DETACH)
            HoldVerdict.RELEASE_STOP -> {
                // QA L3: a placeholder Media3 detached first is no longer the foreground one - cancelled by its id.
                val placeholder = holdShown() == HoldShown.PLACEHOLDER
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (placeholder) getSystemService(NotificationManager::class.java)?.cancel(MEDIA_NOTIFICATION_ID)
                stopSelf()
            }
        }
    }

    /** The player plays, or buffers to play. */
    private fun playingNow(): Boolean {
        val p = session?.player ?: return false
        return p.playWhenReady && (p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_READY)
    }

    private fun activeMediaNotification(): android.service.notification.StatusBarNotification? = try {
        getSystemService(NotificationManager::class.java)?.activeNotifications?.firstOrNull { it.id == MEDIA_NOTIFICATION_ID }
    } catch (e: Exception) {
        null
    }

    /** Media3's notification when it is up now (not the hold's placeholder). */
    private fun mediaNotificationUp(): Notification? =
        activeMediaNotification()?.notification?.takeUnless { it.extras.getBoolean(EXTRA_HOLD_PLACEHOLDER) }

    private fun holdShown(): HoldShown {
        val n = activeMediaNotification()?.notification ?: return HoldShown.NONE
        return if (n.extras.getBoolean(EXTRA_HOLD_PLACEHOLDER)) HoldShown.PLACEHOLDER else HoldShown.MEDIA
    }

    /** The hold's placeholder: Media3's channel and id (its own notification replaces it), silent, off the lock screen. */
    private fun holdPlaceholder(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(MEDIA_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(MEDIA_CHANNEL_ID, getString(androidx.media3.session.R.string.default_notification_channel_name), NotificationManager.IMPORTANCE_LOW),
            )
        }
        return Notification.Builder(this, MEDIA_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_vibb_music)
            .setColor(getColor(R.color.vibb_night))
            .setContentTitle(getString(R.string.app_name))
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addExtras(Bundle().apply { putBoolean(EXTRA_HOLD_PLACEHOLDER, true) })
            .build()
    }

    /**
     * The task swiped away: the place is saved; Media3 then pauses every player and stops the service
     * unless one plays (a playing Sonos room plays on, as the phone does), and [onDestroy] does the
     * speaker's full stop (design 26a §6.2).
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        renderer.saveNow(force = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val sonos = renderer as? SonosRenderer
        // the phone's place now; a room's after its live classify, below
        if (sonos == null) renderer.saveNow(force = true)
        handler.removeCallbacksAndMessages(null)
        audio.unregisterAudioDeviceCallback(deviceCallback)
        audio.removeOnModeChangedListener(modeListener)
        PlayerHub.position = null
        PlayerHub.suspendStop = null
        PlayerHub.capChanged = null
        PlayerHub.mutableState.value = PlayerHub.State()
        // Not null (that is a queue's end): Home keeps showing it paused (qa-21-step3-code L3).
        reportNowPlaying(forcePaused = true)
        LiveBridge.release(this)
        session?.release()
        session = null
        if (renderer !== local) local.release()
        // Spotify's web player (design 26c §5.10): its page destroyed, its locks and focus let go (the current one's below)
        spotify?.let { if (it !== renderer) it.release() }
        if (sonos != null) {
            // the dead service hears nothing more (qa-26a-step3b-code L1); the place now, from the last
            // poll (its age term capped at 5 s), and the live second's again in the hand-off
            sonos.onEvent = null
            sonos.saveNow(force = true)
            // Design 26a §6.2 (vibb `_sonos_on_term`: box off = music off): the full stop - the live
            // classify, the bookmark at that second, Stop if ours - goes on after the service, and the
            // speaker, the household and the writer are let go after it. A crash skips this: the speaker
            // plays on until the next start adopts it or a suspension edge stops it.
            // Process-wide (SonosTail, L2): a suspension's standalone path and the next service's adopt wait for it.
            val tail = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            SonosTail.started(
                tail.launch {
                    try {
                        handOff(sonos)
                    } finally {
                        sonos.release()
                        home.release()
                        writer.close()
                        tail.cancel()
                    }
                },
            )
        } else {
            renderer.release()
            home.release()
            writer.close()
            locks.releaseAll()
        }
        // The player is gone, its periods with it (design 30 §1.6). Nothing is settled here - the scope
        // ends now - the next sync's catch-up does it.
        PlayerHub.hold(emptySet(), loaded = true)
        scope.cancel()
        super.onDestroy()
    }

    /**
     * The one place the renderer changes (design 26a §0, §4.6), from [onCreate] (no old one, no session
     * yet) and from step 3's switch. The old renderer is saved (force: the bookmark flush) and paused
     * BEFORE it is detached, so its own events (the pause: a save, the 15 s tick dropped) are still
     * handled while it is [renderer]; the pause is the service's own, so the sleep timer stays. Then
     * only [next] reports to the service, and the session wraps it in [KidPlayer]. `next.player` must
     * live on the main looper (`MediaSession.setPlayer` checks the application looper).
     */
    private fun attach(next: Renderer) {
        if (::renderer.isInitialized) {
            val old = renderer
            old.saveNow(force = true)
            selfPausing = true
            old.pause()
            selfPausing = false
            old.cancelFade()
            old.pauseAtItemEnd(null)
            old.onEvent = null
            // design 26c §5.10, qa-26c-step5b-code M1: a detached web player owns nothing - a play from the account's
            // other app is paused at once, never focus or locks (the session no longer shows it)
            if (old === spotify) spotify?.detached()
        }
        next.onEvent = { onRendererEvent(it) }
        renderer = next
        session?.setPlayer(KidPlayer(next.player))
        // a sleep timer runs on: its fade is the new renderer's
        if (sleepEndsAt != null) {
            handler.removeCallbacks(sleepTick)
            handler.post(sleepTick)
        }
        // so does "Til slutten" (design 50 §1.2): the new renderer pauses at its item's end
        if (sleepAtEnd) next.pauseAtItemEnd { sleepAtEndReached() }
    }

    /** This app is suspended now (a time rule, design 21 step 4): nothing may start playing. */
    private fun suspendedNow(): Boolean = try {
        packageManager.isPackageSuspended
    } catch (e: Exception) {
        false
    }

    /** Previous/next follow vibb (wrapping, the long-form rule) for every controller - the app, the
     * notification, headset and Bluetooth buttons. Play is refused while the app is suspended
     * (qa-21-step4-code M1: the launcher's lock view, a headset's play button). */
    private inner class KidPlayer(player: Player) : ForwardingPlayer(player) {
        private val extra = listOf(
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )

        /** Only our own commands change shuffle and repeat (design 49 §1.3): Room stays the truth. */
        private val refused = listOf(Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE)

        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .removeAll(Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE)
            .build()
        override fun isCommandAvailable(command: Int): Boolean = command !in refused && (command in extra || super.isCommandAvailable(command))

        // r12 emulator round E-1: controllers hear these commands, never the wrapped player's (KidCommands.kt)
        private val listeners = KidListeners { availableCommands }
        override fun addListener(listener: Player.Listener) = super.addListener(listeners.wrap(listener))
        override fun removeListener(listener: Player.Listener) = super.removeListener(listeners.unwrap(listener))

        // the launcher, Bluetooth, the notification: refused (Commands.SHUFFLE / REPEAT are the app's own)
        override fun setRepeatMode(repeatMode: Int) = Unit
        override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) = Unit
        // design r12 §3.4: a favourites queue steps across its runs
        override fun hasNextMediaItem(): Boolean = (mixOf(active)?.items?.size ?: mediaItemCount) > 1
        override fun hasPreviousMediaItem(): Boolean = (mixOf(active)?.items?.size ?: mediaItemCount) > 1
        override fun seekToNext() = skipNext()
        override fun seekToNextMediaItem() = skipNext()
        override fun seekToPrevious() = skipPrevious()
        override fun seekToPreviousMediaItem() = skipPrevious()
        override fun play() {
            if (playAllowed(suspendedNow()) && !restartIfStale()) super.play()
        }
        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady && playAllowed(suspendedNow()) && restartIfStale()) return
            if (!playWhenReady || playAllowed(suspendedNow())) super.setPlayWhenReady(playWhenReady)
        }
    }

    /** The library's Spotify entries now, by id (main thread; N5's rule for the plays that don't pass `playEntry`). */
    private var spotifyEntriesNow: Map<Long, Entry> = emptyMap()

    /**
     * A play from the bar, the notification, a headset or the lock (the session's play, qa-26c-emu-music-code N1) of a loaded
     * Spotify entry the library now lists another way (`loadedPlayStale`: list <-> context): its new queue starts, as a
     * cover tap's does - `playEntry` under the switch lock - and the old queue isn't resumed. True when it went that way.
     */
    private fun restartIfStale(): Boolean {
        val a = active ?: return false
        if (renderer.itemCount() == 0 || !loadedPlayStale(a.entry, spotifyEntriesNow[a.entry.id])) return false
        val m = mixOf(a)
        if (m != null) {
            // design r12 §3.9: a favourites run whose entry changed mode - its track keys are gone, so its refs drop
            // and the queue moves on from there (never the entry's own queue)
            // (qa-r12-music-code Q-5: past the queue's end only with repeat all, and no "Ikke lastet ned" for a ref that is
            // simply gone)
            mixLater(moves = false) {
                if (active === a && mix === m) mixMoveOn(m, mixIndexNow(m, a), play = true, wrap = m.repeat == Repeat.ALL, origin = null, quiet = true)
            }
            return true
        }
        scope.launch {
            rendererReady.await()
            switching.withLock { playEntry(a.entry.id) }
        }
        return true
    }

    private val callback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (controller.packageName in LAUNCHER_PACKAGES && Bridge.sameSigner(this@PlaybackService, controller.packageName)) {
                // the launcher's call rule only (design 26a §6.7, qa-26a-step3b-code H1)
                val calls = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().apply { Commands.LAUNCHER.forEach { add(it) } }.build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(calls)
                    .setAvailablePlayerCommands(foreignPlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS, trusted = true)).build()
            }
            // S-L2: another app never sets the queue's items; the system UI, Bluetooth or an app with notification
            // access (trusted) read what plays, any other app gets the transport only
            if (controller.packageName != packageName) {
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailablePlayerCommands(foreignPlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS, controller.isTrusted)).build()
            }
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().apply { Commands.ALL.forEach { add(it) } }.build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(commands).build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            // OUTPUT to a Sonos room starts the speaker: a play too (design 26a §3.3), read from its argument here.
            val toRoom = customCommand.customAction == Commands.OUTPUT && Output.sonosUid(args.getString(Commands.ARG_OUTPUT)) != null
            if ((customCommand.customAction in Commands.PLAYS || toRoom) && !playAllowed(suspendedNow())) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            // the room hand-over's timing (design 54 "Hand-over timing"): a play for a room starts the timeline - measurement only
            // (qa-music-r13-code Q-9: a swipe and a play before the queue loaded too - every command a tap's switch waits for)
            val roomPlay = toRoom || (customCommand.customAction in Commands.PLAYS + Commands.MOVES - Commands.ROOM_JOIN && renderer is SonosRenderer)
            val timeline = if (roomPlay) HandOverTiming.tap(customCommand.customAction.substringAfterLast('.')) else null
            if ((Commands.ALL + Commands.LAUNCHER).none { it.customAction == customCommand.customAction }) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            // Design 53 §2.6, §2.12: grouping runs beside the switch lock - a join or a drag never waits behind a hand-off
            if (customCommand.customAction in Commands.GROUPING) return grouping(customCommand.customAction, args)
            // A tap's switch shows on the screens until this has run (PlayerHub.State.waiting, logic/Switch.kt).
            val moves = customCommand.customAction in Commands.MOVES
            if (moves) waitingMoves(+1)
            // Main.immediate: with the renderer settled this runs at once, as before step 2.
            scope.launch {
                rendererReady.await()
                switching.withLock {
                    if (timeline != null) {
                        // the play this command makes continues its tap's timeline (qa-music-r13-code Q-1)
                        HandOverTiming.running(timeline)
                        HandOverTiming.step("the service runs it (the renderer settled, the switch lock held)", timeline)
                    }
                    // a room still recorded after an unanswered look: one more look before the phone plays (M1)
                    if (customCommand.customAction in Commands.PLAYS) lookAgainBeforePlaying()
                    when (customCommand.customAction) {
                        Commands.PLAY_ENTRY -> playEntry(args.getLong(Commands.ARG_ENTRY))
                        Commands.PLAY_FAVOURITES -> playFavourites()
                        Commands.PLAY_ITEM -> if (args.getBoolean(Commands.ARG_IN_FAVOURITES)) {
                            playFavourite(args.getLong(Commands.ARG_ENTRY), MixRef(args.getString(Commands.ARG_ENTRY_KEY).orEmpty(), args.getString(Commands.ARG_KEY).orEmpty()))
                        } else {
                            playItem(args.getLong(Commands.ARG_ENTRY), args.getString(Commands.ARG_KEY).orEmpty())
                        }
                        Commands.RESUME -> resumeLast()
                        Commands.RESTORE -> restoreThen(args.getString(Commands.ARG_THEN), args.getLong(Commands.ARG_POSITION), args)
                        Commands.SKIP_TO -> skipTo(args)
                        Commands.SHUFFLE -> toggleShuffle()
                        Commands.REPEAT -> toggleRepeat()
                        Commands.FLIP_ORDER -> flipOrder(args.getString(Commands.ARG_ENTRY_KEY), args.getBoolean(Commands.ARG_NEWEST_FIRST))
                        Commands.SLEEP -> if (args.getBoolean(Commands.ARG_AT_END)) setSleepAtEnd() else setSleep(args.getInt(Commands.ARG_MINUTES))
                        Commands.OUTPUT -> output(args.getString(Commands.ARG_OUTPUT) ?: Output.PHONE_KEY)
                        Commands.ROOMS_REFRESH -> {
                            // design 53 §2.7, §2.12: on a room, after the refresh the other rows' transports ("Spiller noe
                            // annet") and our group's volumes - once per opening, never on a timer
                            val sonos = renderer as? SonosRenderer
                            sonos?.controller?.readVolumes()
                            // the uid read on main (qa-53b-code 12); the last opening's busy lines never shown again (9)
                            val ours = sonos?.uid
                            home.rooms.clearBusy()
                            launch(Dispatchers.IO) {
                                home.rooms.refresh()
                                if (ours != null) home.rooms.lookBusy(ours)
                            }
                        }
                        Commands.ROOMS_RESCAN -> home.rooms.rescanInBackground()
                        Commands.CALL_HOLD -> launcherCall(true)
                        Commands.CALL_RELEASE -> launcherCall(false)
                    }
                    // its play has gone out (or none came): a later play is no longer this tap's (a newer tap's mark stays)
                    if (timeline != null) HandOverTiming.finished(timeline)
                }
            }.invokeOnCompletion { if (moves) waitingMoves(-1) }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /**
         * Media items from a controller (S-L2): refused for every app but ours, whatever commands it holds - a legacy
         * controller's playFromUri lands here too. The app's own screens never send any (they play by custom command).
         */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> =
            if (mayChangeItems(controller.packageName, packageName)) super.onAddMediaItems(mediaSession, controller, mediaItems)
            else Futures.immediateFailedFuture(UnsupportedOperationException("media items from another app"))

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
            if (mayChangeItems(controller.packageName, packageName)) super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            else Futures.immediateFailedFuture(UnsupportedOperationException("media items from another app"))

        /**
         * A play button with nothing loaded (Bluetooth after a restart): the stored queue, at its place. Every refusal is a
         * [ResumptionRefused]; the media button's foreground hold hears how it settled (compat-fix-1).
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (!playAllowed(suspendedNow())) return Futures.immediateFailedFuture<MediaSession.MediaItemsWithStartPosition>(ResumptionRefused(Unresumable.SUSPENDED)).also { holdOn(it) }
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                rendererReady.await()
                switching.withLock {
                    lookAgainBeforePlaying()
                    if (!renderer.kind.onPhone) {
                        // Design 26a §4.7: on Sonos a Bluetooth play button starts the speaker - the queue it
                        // holds, else the stored one, gated (playAllowed above; the controller's mayPlay before
                        // anything is sent) - and hands the session no local items.
                        resumeLast()
                        future.setException(ResumptionRefused(Unresumable.ON_ROOM))
                        return@launch
                    }
                    val restored = restore()
                    if (restored == Restored.NotOnPhone) {
                        // the kid's book isn't on the phone (design 26b §5.6, qa-26b-step4b-code M1): "Ikke lastet
                        // ned", nothing starts, the stored queue stays resumable
                        future.setException(ResumptionRefused(Unresumable.NOT_ON_PHONE))
                    } else if (restored !is Restored.Queue) {
                        Resumable.set(this@PlaybackService, false)
                        future.setException(ResumptionRefused(Unresumable.NOTHING))
                    } else if (isSpotify(restored.active.entry)) {
                        // Design 26c §5.10 (QA H2): a stored Spotify queue takes the room's shape - the web player
                        // attached and the stored queue started through start (gated: playAllowed above, the
                        // renderer's own belt and the network gate), the session handed no local items
                        val (a, index, pos) = restored
                        start(a, QueuePlan(a.items.map { it.key }, index, pos))
                        future.setException(ResumptionRefused(Unresumable.ON_SPOTIFY))
                    } else {
                        val (a, index, pos) = restored
                        // the phone's own player takes Media3's items (never Spotify's web player)
                        usePhoneRenderer(a.entry)
                        active = a
                        applyModes(a)
                        mix = a.mix
                        lastIndex = index
                        clearFault()
                        renderer.setAudioAttributes(audioAttributes(speech = a.entry.resume))
                        future.set(MediaSession.MediaItemsWithStartPosition(a.items.map { mediaItem(a, it) }, index, pos))
                        // the session sets the items on the main thread: the queue's claims end after that (design 30 §1.6)
                        handler.post { updateHeld(loaded = true) }
                    }
                }
            }
            return future.also { holdOn(it) }
        }
    }

    // --- starting a queue ---

    /**
     * The snapshot for a renderer (design 26b §3.2, §5.6; vibb `PREFER_REMOTE`, passed explicitly - 26a
     * §9): [remote] true for a Sonos room (every Storytel book: the speaker fetches it from the CDN),
     * false for the phone (a Storytel book with its copy only). Each call site names its renderer.
     */
    private suspend fun load(remote: Boolean): Pair<Snapshot, List<DownloadRow>> = withContext(Dispatchers.IO) { store.snapshot().forRenderer(remote) to store.db.downloads() }

    /** The queue for whoever plays now (design 26b §5.6's first row). */
    private suspend fun loadForRenderer(): Pair<Snapshot, List<DownloadRow>> = load(remote = !renderer.kind.onPhone)

    /**
     * The queue of [keys] as renderer [kind] plays it. A Sonos room gets only what a speaker can play
     * (design 26a §4.2, `PlayBodies.speakerPlayable`: own files, withdrawn items, HLS outside an NRK
     * series and a public entry's private addresses drop out) - the renderer passed explicitly, never
     * read from a global (§9). The renderer never filters (`Renderer.currentIndex`).
     *
     * On the phone (design 30 §1.6, L4) the item at [start] of [keys] and its next are claimed as held
     * before the rows are read again - a sync can no longer delete them under the new queue - and an
     * NRK/RSS item whose cached bytes are stale (`staleThrough`) plays uncached, its row gone.
     *
     * [favourites]: the queue's scope (design r8 §1.2; since r12 a favourites run's keys), null for the whole entry - the
     * one guard: [keys] outside it drop (the re-plans over the whole order - adopt, phone <-> room - start at index 0, the
     * current item, which is in it), and its order (shuffle, the flip, a room's reorder) holds only those items.
     */
    private suspend fun activeFor(
        snap: Snapshot,
        rows: List<DownloadRow>,
        entry: Entry,
        keys: List<String>,
        shuffled: Boolean,
        kind: RendererKind,
        favourites: Set<String>?,
        start: Int = 0,
    ): Active? {
        val order = scoped(snap.order(entry), favourites)
        val byKey = order.associateBy { it.key }
        val items = keys.mapNotNull { byKey[it] }.filter { kind.onPhone || PlayBodies.speakerPlayable(entry, it) }
        if (items.isEmpty()) return null
        var entryRows = rows.filter { it.entryId == entry.id }
        var copies = snap.onPhone[entry.id].orEmpty().toMutableSet()
        var stale = emptySet<String>()
        var claimed = false
        try {
            if (claimsQueue(kind, entry)) {
                val before = PlayerHub.heldLocal
                PlayerHub.claim(heldItems(entry.id, keys, start, start + 1))
                claimed = true
                val through = entry.source == Source.NRK || entry.source == Source.RSS
                val fresh = CacheThrough.queueRows(this, entry, if (through) items else emptyList(), before)
                entryRows = fresh.rows
                stale = fresh.stale
                copies = entryRows.filter { it.done }.map { it.itemKey }.toMutableSet()
            }
            // The entry's cover is made now; an item's own picture only where its small copy exists - the
            // rest when it becomes current (refreshArt), never a decode per queue item up front (QA H2).
            val art = withContext(writer) {
                val map = HashMap<String, Uri>()
                entry.cover?.let { c -> artwork(c)?.let { map[c] = it } }
                for (hash in order.mapNotNull { it.artHash }.toSet()) smallArt(hash).takeIf { it.isFile }?.let { map[hash] = Uri.fromFile(it) }
                map
            }
            // design 158 D17: a book Storytel refused today isn't minted again on the phone
            val noAudio = if (kind.onPhone && entry.source == Source.STORYTEL) {
                withContext(Dispatchers.IO) {
                    // the account's state read afresh (code QA M2): a stale `none`/`refused` never blocks this queue
                    val (state, until) = StorytelAccount.get(this@PlaybackService).stateUntil()
                    store.recordStorytelState(state, until)
                    val errors = store.db.itemErrors().filter { it.entryId == entry.id }.associate { it.itemKey to (it.error to it.at) }
                    noAudioBooks(errors, System.currentTimeMillis())
                }
            } else {
                emptySet()
            }
            return Active(
                entry, order, items,
                snap.positions[entry.key].orEmpty().toMutableMap(),
                copies,
                entryRows.filter { it.done }.associateBy { it.itemKey }.toMutableMap(),
                shuffled,
                art,
                uncached = stale.toMutableSet(),
                noAudio = noAudio.toMutableSet(),
                shownNewestFirst = snap.shownNewestFirst(entry),
                repeat = snap.repeatOf(entry),
                favourites = favourites,
            ).also { if (!kind.onPhone && entry.source == Source.SPOTIFY) it.listed = snap.visible(entry).map { i -> i.key } }
        } catch (e: Throwable) {
            // A queue that never loads ends its claims (qa-30-s3b-code L6): a claimed progressive item would
            // otherwise stay busy - never fetched - until the next queue loads.
            if (claimed) updateHeld(loaded = true)
            throw e
        }
    }

    /**
     * [plan] of [entry] on the renderer [kind]: on a Sonos room only the speaker-playable items, the
     * plan's start moved with them (§4.2); nothing left is "Kan ikke spilles på Sonos" and nothing
     * changes (vibb's `nothing-remote-playable`: the renderer stays).
     */
    private suspend fun queueFor(
        snap: Snapshot,
        rows: List<DownloadRow>,
        entry: Entry,
        plan: QueuePlan,
        shuffled: Boolean,
        kind: RendererKind,
        favourites: Set<String>?,
    ): Pair<Active, QueuePlan>? {
        val p = if (!kind.onPhone) {
            val byKey = snap.order(entry).associateBy { it.key }
            val dropped = plan.keys.mapNotNull { k -> byKey[k]?.let { PlayBodies.speakerDropReason(entry, it) } }
            if (dropped.isNotEmpty()) SonosHome.log("sonos: ${dropped.size} item(s) a speaker can't play left out (${dropped.distinct().joinToString()})")
            PlayBodies.speakerPlan(plan) { k -> byKey[k]?.let { PlayBodies.speakerPlayable(entry, it) } == true } ?: run {
                PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.CANT_PLAY_ON_SONOS)
                return null
            }
        } else {
            plan
        }
        val a = activeFor(snap, rows, entry, p.keys, shuffled, kind, favourites, p.startIndex) ?: return null
        return a to p
    }

    /**
     * A cover tap. On the loaded entry it unpauses (vibb's tile press) - not while a favourites queue plays one of its
     * items (design r12 §0: a tap on that entry's own tile starts the entry, it never unpauses the run).
     */
    private suspend fun playEntry(entryId: Long) {
        val current = active
        if (current != null && current.entry.id == entryId && renderer.itemCount() > 0) {
            if (mix == null) {
                // a Spotify entry the library now lists another way (list <-> context, N5) starts its new queue instead
                val now = if (isSpotify(current.entry)) withContext(Dispatchers.IO) { store.library()?.entries?.firstOrNull { it.id == entryId } } else null
                if (!loadedPlayStale(current.entry, now)) {
                    renderer.play() // a tile press on the loaded entry unpauses it and never restarts it (vibb)
                    return
                }
                spotifyLog("web player: the entry's mode changed under its play - its new queue starts")
            }
            // a new queue of the loaded entry: its place lands before the plan reads it (design r8 §1.1, R8-6)
            renderer.saveNow(force = true)
        }
        val (snap, rows) = loadForRenderer()
        if (awaitsBook(snap, entryId) { entry, copies, listed, playable -> coverTapAwaitsBook(entry, snap.bookmarks[entry.key], copies, listed, playable) }) return
        val entry = snap.entries.firstOrNull { it.id == entryId } ?: return
        val shuffle = canShuffle(entry) && entry.key in snap.shuffle
        val plan = coverTapPlan(snap.order(entry).map { it.key }, entry.resume, snap.bookmarks[entry.key], shuffle) ?: return
        val (a, p) = queueFor(snap, rows, entry, plan, shuffle, queueKind(renderer.kind, entry), favourites = null) ?: return
        start(a, p, newChoice = true)
    }

    /**
     * A pick from an entry's list, Nytt or search: the whole entry from that row (a favourites queue playing is left; the
     * favourites list's own pick is [playFavourite]).
     */
    private suspend fun playItem(entryId: Long, key: String) {
        renderer.saveNow()
        val (snap, rows) = loadForRenderer()
        val entry = snap.entries.firstOrNull { it.id == entryId } ?: return
        val shuffle = canShuffle(entry) && entry.key in snap.shuffle
        val current = active?.takeIf { it.entry.id == entryId && it.shuffled && it.mix == null }?.items?.map { it.key }
        val plan = pickPlan(snap.order(entry).map { it.key }, key, entry.resume, snap.positions[entry.key]?.get(key), if (shuffle) current else null) ?: return
        val (a, p) = queueFor(snap, rows, entry, plan, shuffle, queueKind(renderer.kind, entry), favourites = null) ?: return
        start(a, p, newChoice = true)
    }

    private suspend fun resumeLast() {
        val current = active
        if (current != null && renderer.itemCount() > 0) {
            // RESUME (Home's card) of a Spotify entry the library now lists another way: its new queue (N1 of the QA) -
            // never inside a favourites queue (design r12 §3.7: it plays on; a stale run moves on at play, restartIfStale)
            if (isSpotify(current.entry) && mix == null) return playEntry(current.entry.id)
            // a stale favourites run moves on, as the session's play does (qa-r12-music-code Q-5)
            if (!restartIfStale()) renderer.play()
            return
        }
        val (a, index, pos) = restore() as? Restored.Queue ?: return
        start(a, QueuePlan(a.items.map { it.key }, index, pos))
    }

    // --- the favourites queue (design r12 §3.3-§3.5): runs of one entry, stepped across by the service ---

    /** The favourites queue the loaded run belongs to; null for an entry's queue ([start] sets it from the queue's own). */
    private var mix: MixQueue? = null

    /** [a]'s favourites queue when [a] is the run loaded now; null for an entry's queue. */
    private fun mixOf(a: Active?): MixQueue? = a?.mix?.takeIf { it === mix && a === active }

    /** The renderer's repeat for a run of [m]: only ONE is the run's own; ALL wraps the queue, which the service does. */
    private fun runRepeat(m: MixQueue): Repeat = if (m.repeat == Repeat.ONE) Repeat.ONE else Repeat.OFF

    /** The index in [m]'s queue of what its run [a] plays now. */
    private fun mixIndexNow(m: MixQueue, a: Active): Int {
        val key = a.items.getOrNull(renderer.currentIndex())?.key ?: return m.index
        val at = m.run.keys.indexOf(key)
        return if (at >= 0) m.run.from + at else m.index
    }

    /** Ref [index] of [m] as an index of the loaded run [a] (the renderer's queue); null outside the run. */
    private fun runIndexOf(a: Active, m: MixQueue, index: Int): Int? {
        val ref = m.items.getOrNull(index) ?: return null
        if (index !in m.run.from until m.run.end || ref.entryKey != a.entry.key) return null
        return a.items.indexOfFirst { it.key == ref.itemKey }.takeIf { it >= 0 }
    }

    /**
     * Can ref `i` of [m] play now on this renderer ([snap]: its view, [Snapshot.holds])? Its entry still listed, the
     * item in the view, and the renderer's gate (`itemPlayable`: on the phone a copy, else the streaming gate; Spotify
     * the network; a room always) - never a Spotify ref once an account line dropped Spotify for this queue.
     */
    private fun mixPlayable(snap: Snapshot, m: MixQueue): (Int) -> Boolean {
        val caps = netCaps(this)
        val streamMobileData = store.streamMobileData
        val storytelState = store.storytelState
        val kind = renderer.kind
        return { i ->
            val ref = m.items[i]
            val entry = snap.entryByKey(ref.entryKey)
            val item = entry?.let { e -> snap.visible(e).firstOrNull { it.key == ref.itemKey } }
            // a run's own queue skips a `no_audio` book (`playable`); here the account's state alone (design 158 D17)
            entry != null && item != null && snap.holds(ref) && !(m.spotifyOut && isSpotify(entry)) &&
                itemPlayable(
                    kind, entry, item, item.fileId != null || snap.hasCopy(entry.id, item.key), caps, streamMobileData,
                    storytelMintBlocked(entry, storytelState, noAudio = false),
                )
        }
    }

    /** Nothing of the favourites this renderer can play now: why, and nothing changes (design r12 §3.9). */
    private fun favouritesNothingPlays() {
        PlayerHub.mutableMessages.tryEmit(if (renderer.kind.onPhone) PlayerHub.Message.NOT_DOWNLOADED else PlayerHub.Message.CANT_PLAY_ON_SONOS)
        publish()
    }

    /**
     * `PLAY_FAVOURITES` (design r12 §3.1, §3.7): the "Favoritter" tile. The loaded favourites queue unpauses (the
     * same-tile rule, vibb's tile press); else a new queue of the hearts now, in this renderer's view, from its first ref
     * that can play now - its own place when its entry resumes. Nothing to play: why, the current queue stays.
     */
    private suspend fun playFavourites() {
        val loaded = mixOf(active)
        if (loaded != null && renderer.itemCount() > 0) {
            // a stale run moves on first, as the session's play does (qa-r12-music-code Q-5)
            if (!restartIfStale()) renderer.play()
            return
        }
        if (active != null && renderer.itemCount() > 0) renderer.saveNow(force = true)
        val (snap, rows) = loadForRenderer()
        val order = snap.favouritesOrder()
        val view = mixView(order) { snap.holds(it) }
        if (!renderer.kind.onPhone && view.size < order.size) SonosHome.log("sonos: favourites - ${order.size - view.size} of ${order.size} a speaker can't play left out")
        val shuffled = MIX_KEY in snap.shuffle
        val queue = mixTapQueue(view, shuffled) ?: return favouritesNothingPlays()
        val m = MixQueue(view, queue, shuffled, snap.repeat[MIX_KEY] ?: Repeat.OFF)
        val first = mixPlayableFrom(queue.size, 0, forward = true, wrap = false, origin = null, mixPlayable(snap, m)) ?: return favouritesNothingPlays()
        if (first != 0) PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
        if (!startRun(m, first, play = true, newChoice = true, loaded = snap to rows)) publish()
    }

    /**
     * A pick in the favourites list (design r12 §3.2): that item inside the loaded - else the stored - favourites queue,
     * from its own place, a new pick ("Til slutten" ends). A ref no longer in the queue plays its whole entry, as any pick.
     */
    private suspend fun playFavourite(entryId: Long, ref: MixRef) {
        if (mixOf(active) == null && (active == null || renderer.itemCount() == 0)) {
            val restored = restore() as? Restored.Queue
            if (restored?.active?.mix != null) start(restored.active, QueuePlan(restored.active.items.map { it.key }, restored.index, restored.posMs), play = false)
        }
        val a = active
        val m = mixOf(a)
        val target = m?.items?.indexOf(ref) ?: -1
        if (a == null || m == null || target < 0) return playItem(entryId, ref.itemKey)
        renderer.saveNow()
        startRun(m, target, play = true, newChoice = true)
    }

    /**
     * Ref [index] of [m] as a run (design r12 §3.4): the consecutive refs of its entry ([segmentAt]) as that entry's
     * queue through the existing seam - `queueFor` (a room's speaker plan, the claims) with the run's keys as its scope,
     * then [start] (the renderer the entry needs, `attach` saving and pausing the old one). It starts at [posMs], else
     * the ref's own place when its entry resumes; [play] as a step leaves it (paused stays paused). True when it loaded.
     */
    private suspend fun startRun(
        m: MixQueue,
        index: Int,
        play: Boolean,
        newChoice: Boolean = false,
        posMs: Long? = null,
        loaded: Pair<Snapshot, List<DownloadRow>>? = null,
    ): Boolean {
        val (snap, rows) = loaded ?: loadForRenderer()
        val ref = m.items.getOrNull(index) ?: return false
        val entry = snap.entryByKey(ref.entryKey) ?: return false
        val run = segmentAt(m.items, index, single = roomShareRef(entry, room = !renderer.kind.onPhone))
        val plan = QueuePlan(run.keys, index - run.from, posMs ?: startPos(entry, snap.positions[entry.key]?.get(ref.itemKey)))
        val (a, p) = queueFor(snap, rows, entry, plan, shuffled = false, queueKind(renderer.kind, entry), run.keys.toSet()) ?: return false
        a.mix = m
        a.repeat = runRepeat(m)
        // a run that loads paused: an ExoPlayer that ran into ENDED keeps playWhenReady, and its next load would sound -
        // the service's own pause first (qa-r12-music-code Q-6; never read as the kid's, so no timer is cancelled)
        if (!play && renderer.kind.onPhone && renderer.player.playWhenReady) selfPause()
        // the run is the queue's only once start took it (qa-r12-music-code Q-3: a refused start leaves the old one)
        val (oldRun, oldIndex) = m.run to m.index
        m.run = run
        m.index = index
        start(a, p, play, newChoice)
        if (active === a) return true
        m.run = oldRun
        m.index = oldIndex
        return false
    }

    /** Design 54 R2 (r12 §3.5): on a room a Spotify favourite is a run of one - one share link per track. */
    private fun roomShareRef(entry: Entry, room: Boolean): Boolean = room && isSpotify(entry)

    /** The service's own pause (a move-on, a held run): never the kid's, so the sleep timer and "Til slutten" stay. */
    private fun selfPause() {
        selfPausing = true
        renderer.pause()
        selfPausing = false
    }

    /**
     * A run of [m] ended by itself (design r12 §3.4: the renderer's `Ended`, or "Til slutten" at its last item - [held]):
     * the next run, launched under the switch lock, only while that run is still what is loaded (a newer queue, a step
     * or another end that got there first wins).
     */
    private fun runEnded(a: Active, m: MixQueue, held: Boolean) = mixLater(moves = false) {
        if (active !== a || mix !== m) return@mixLater
        m.failRunFrom = null
        mixMoveOn(m, afterRun(m.items, m.run, m.repeat), play = !held, wrap = m.repeat == Repeat.ALL, origin = null)
    }

    /**
     * Nothing after the current item of the run [a] can play now (a gated item, a failure): paused here - the web
     * player's move-on without a step, so nothing is sent - and the queue moves on past the run, as at its end.
     */
    private fun mixPastRun(a: Active, m: MixQueue, play: Boolean) {
        // the service's own pause (qa-r12-music-code Q-1): a USER pause would cancel the sleep timer while the queue goes on
        selfPause()
        mixLater(moves = false) {
            if (active !== a || mix !== m) return@mixLater
            mixMoveOn(m, afterRun(m.items, m.run, m.repeat), play, wrap = m.repeat == Repeat.ALL, origin = m.failRunFrom)
        }
    }

    /**
     * From ref [from] on (null: past the queue's end) the first that can play now ([mixPlayableFrom]: one lap, wrapping
     * with [wrap], never back to [origin]) starts as its run, playing with [play] - a skipped ref says "Ikke lastet ned"
     * once; none is the queue's end ([mixEnded]).
     */
    private suspend fun mixMoveOn(m: MixQueue, from: Int?, play: Boolean, wrap: Boolean, origin: Int?, quiet: Boolean = false) {
        val (snap, rows) = loadForRenderer()
        if (mix !== m) return
        val playable = mixPlayable(snap, m)
        // a ref the gate let through but whose start refused (a stale copy, qa-r12-music-code Q-3) is passed like any ref
        // that can't play - one lap at most - never the queue's end for one refused item
        val refused = mutableSetOf<Int>()
        var said = quiet
        while (true) {
            val target = from?.let { mixPlayableFrom(m.items.size, it, forward = true, wrap = wrap, origin = origin) { i -> i !in refused && playable(i) } }
            when (val end = runEnd(target, heldBySleep = !play)) {
                RunEnd.End -> break
                is RunEnd.Next -> {
                    if (end.index != from && !said) {
                        PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
                        said = true
                    }
                    // the next favourite is the queue's own advance, the kid's start: never while the app is suspended
                    if (startRun(m, end.index, end.play && playAllowed(suspendedNow()), loaded = snap to rows)) return
                    if (mix !== m) return
                    refused += end.index
                }
            }
        }
        mixEnded()
    }

    /**
     * The favourites queue played to its end (design r12 §3.2): only the stored queue goes - no bookmark moved, no place
     * cleared (vibb's `clear_state` is one entry's end; a mix of many ending says nothing about them). Done marks stay.
     */
    private fun mixEnded() {
        endSleepAtEnd(SleepEvent.QUEUE_ENDED)
        mix = null
        active = null
        lastIndex = -1
        Resumable.set(this, false)
        scope.launch(writer) { store.db.clearNowPlaying() }
        renderer.clear()
        publish()
    }

    /** Next or previous over the favourites queue (design r12 §3.4): vibb's wrap and 5 s restart at the queue's index. */
    private suspend fun mixStep(forward: Boolean) {
        val a = active ?: return
        val m = mixOf(a) ?: return
        val at = mixIndexNow(m, a)
        val action = if (forward) {
            nextAction(at, m.items.size)
        } else {
            previousAction(at, m.items.size, renderer.positionMs(), renderer.durationMs() ?: a.items.getOrNull(renderer.currentIndex())?.durationMs)
        }
        when (action) {
            TransportAction.Restart -> renderer.seekTo(0L)
            is TransportAction.GoTo -> mixGoTo(a, m, action.index, forward)
            TransportAction.Stay -> Unit
        }
    }

    /**
     * To ref [target] of [m] in the step's direction ([forward]): inside the run a seek as `goTo` does, outside it a new
     * run - the play state kept (a paused player stays paused, design 27's swipe), from 0 on a playing room (`stepTo`'s
     * rule). A ref that can't play now is skipped in the step's direction ("Ikke lastet ned"); none: the line, it stays.
     */
    private suspend fun mixGoTo(a: Active, m: MixQueue, target: Int, forward: Boolean) {
        renderer.saveNow()
        val play = renderer.player.playWhenReady
        val inRun = runIndexOf(a, m, target)
        if (inRun != null && playable(a, inRun)) return seekInRun(a, inRun)
        val (snap, rows) = loadForRenderer()
        if (active !== a || mix !== m) return
        val found = mixPlayableFrom(m.items.size, target, forward, wrap = true, origin = mixIndexNow(m, a), mixPlayable(snap, m)) ?: run {
            PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
            return
        }
        if (found != target) PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
        runIndexOf(a, m, found)?.let { return seekInRun(a, it) }
        val fromZero = !renderer.kind.onPhone && renderer.showsPlaying
        startRun(m, found, play && playAllowed(suspendedNow()), posMs = if (fromZero) 0L else null, loaded = snap to rows)
    }

    private fun seekInRun(a: Active, index: Int) {
        renderer.seekTo(index, startPos(a, index))
        if (renderer.player.playbackState == Player.STATE_IDLE) renderer.prepare()
    }

    /**
     * A favourites step from the session (the notification, the lock tile, a headset - [KidPlayer]) or a run's own end:
     * it may need IO (the snapshot, the claims), so it runs under the switch lock; [moves]: the screens' hold lasts until
     * it has run (`PlayerHub.State.waiting`). With the lock free it runs at once, so a step inside the run is synchronous.
     */
    private fun mixLater(moves: Boolean, step: suspend () -> Unit) {
        if (moves) waitingMoves(+1)
        scope.launch {
            rendererReady.await()
            switching.withLock { step() }
        }.invokeOnCompletion { if (moves) waitingMoves(-1) }
    }

    /** Shuffle toggled on a favourites queue (design r12 §3.2): the whole queue, the playing item plays on as its run's first. */
    private fun toggleMixShuffle(a: Active, m: MixQueue) {
        val index = renderer.currentIndex().coerceIn(a.items.indices)
        val current = MixRef(a.entry.key, a.items[index].key)
        val on = !m.shuffled
        val held = m.items.toSet()
        m.all = toggledMix(m.order, m.all, current, on)
        m.items = m.all.filter { it in held || it == current }
        m.shuffled = on
        // the run goes on as far as the new queue keeps this entry's items next to it (the rest of it is a later run)
        val at = m.items.indexOf(current)
        val byKey = a.order.associateBy { it.key }
        val follow = m.items.drop(at + 1).takeWhile { it.entryKey == a.entry.key && it.itemKey in byKey }.mapNotNull { byKey[it.itemKey] }
        renderer.reorder(index, follow.map { mediaItem(a, it) })
        a.items = listOf(a.items[index]) + follow
        m.run = Run(a.entry.key, at, a.items.map { it.key })
        m.index = at
        lastIndex = 0
        scope.launch(writer) { store.db.upsertShuffle(ShuffleRow(MIX_KEY, on)) }
        renderer.saveNow()
        publish()
    }

    /**
     * A favourites queue brought back - a restart, an adopt ([stored]: `now_playing.mix`; [items]: this renderer's view
     * of it) - with its own shuffle and repeat. The tap's unshuffled view isn't stored: the hearts' order now, kept to
     * the stored refs.
     */
    private fun mixQueueOf(snap: Snapshot, stored: List<MixRef>, items: List<MixRef>): MixQueue {
        val shuffled = MIX_KEY in snap.shuffle
        val storedSet = stored.toSet()
        val order = if (shuffled) snap.favouritesOrder().filter { it in storedSet } else stored
        return MixQueue(order, stored, shuffled, snap.repeat[MIX_KEY] ?: Repeat.OFF).also { it.items = items }
    }

    /**
     * The stored favourites queue (design r12 §3.7): kept to this renderer's view, at the row's run item ([restoredMix]:
     * the row's place when it survived, else the next surviving ref's own) - its run loaded as [restore] hands it on. A
     * Storytel book not on the phone is not in the phone's view: the queue goes on at the next favourite, never waits.
     */
    private suspend fun restoreMix(snap: Snapshot, rows: List<DownloadRow>, row: NowPlayingRow, stored: List<MixRef>, current: MixRef?): Restored {
        val restored = restoredMix(stored, current) { snap.holds(it) } ?: return Restored.Empty
        val m = mixQueueOf(snap, stored, restored.queue)
        val ref = restored.queue[restored.index]
        val entry = snap.entryByKey(ref.entryKey) ?: return Restored.Empty
        val run = segmentAt(m.items, restored.index, single = roomShareRef(entry, room = !renderer.kind.onPhone))
        val pos = if (restored.same) row.posMs else startPos(entry, snap.positions[entry.key]?.get(ref.itemKey))
        val plan = QueuePlan(run.keys, restored.index - run.from, pos)
        val (a, p) = queueFor(snap, rows, entry, plan, shuffled = false, queueKind(renderer.kind, entry), run.keys.toSet()) ?: return Restored.Empty
        a.mix = m
        a.repeat = runRepeat(m)
        m.run = run
        m.index = restored.index
        return Restored.Queue(a, p.startIndex, p.startPosMs)
    }

    /**
     * "Spill av på" a room, or coming home, with a favourites queue (design r12 §3.5): [m] kept to the new renderer's
     * view ([snap]'s, `restoredMix` from [current] - the playing item, its place [currentPosMs] when it is in the view,
     * else the next ref the renderer holds from its own place) and that run started, playing with [play]. False: nothing
     * of the queue plays there (the caller says why).
     */
    private suspend fun mixOnRenderer(m: MixQueue, current: MixRef?, currentPosMs: Long, snap: Snapshot, rows: List<DownloadRow>, play: Boolean): Boolean {
        val restored = restoredMix(m.all, current) { snap.holds(it) } ?: return false
        m.items = restored.queue
        val pos = if (restored.same) currentPosMs else null
        return startRun(m, restored.index, play, posMs = pos, loaded = snap to rows)
    }

    /**
     * The player's controls before play after a restart: the stored queue loaded paused, then the
     * action. One at a time (design 27 QA L10: two quick swipes on a restored queue load it once, then
     * skip in order): every custom command runs under [switching], which main's own `restoring` lock
     * did before the merge with design 26a.
     */
    private suspend fun restoreThen(then: String?, positionMs: Long, args: Bundle) {
        if (active == null || renderer.itemCount() == 0) {
            val (a, index, pos) = restore() as? Restored.Queue ?: return
            start(a, QueuePlan(a.items.map { it.key }, index, pos), play = false)
        }
        when (then) {
            // design r12 §3.4: inside a command a favourites step runs in place
            Commands.THEN_NEXT -> if (mixOf(active) != null) mixStep(forward = true) else skipNext()
            Commands.THEN_PREVIOUS -> if (mixOf(active) != null) mixStep(forward = false) else skipPrevious()
            Commands.THEN_SEEK -> renderer.seekTo(positionMs)
            Commands.THEN_SHUFFLE -> toggleShuffle()
            Commands.THEN_REPEAT -> toggleRepeat()
            Commands.THEN_SKIP_TO -> skipTo(args)
        }
        publish()
    }

    /** What [restore] found: the stored queue, nothing, or a stored book that isn't on the phone. */
    private sealed interface Restored {
        data class Queue(val active: Active, val index: Int, val posMs: Long) : Restored

        data object Empty : Restored

        data object NotOnPhone : Restored
    }

    /**
     * The stored queue (21 §4.4: back after a restart, paused until a tap). Its current item a Storytel
     * book that isn't on the phone (heard on a room): nothing starts and "Ikke lastet ned" - never the
     * next book there, never a moved bookmark (design 26b §5.6, qa-26b-step4b-code M1) - for RESUME,
     * `restoreThen` and a headset's play alike. An r8 row comes back with its scope (design r8 §1.1); a favourites queue
     * around its run ([restoreMix]).
     */
    private suspend fun restore(): Restored {
        val row = withContext(Dispatchers.IO) { store.db.nowPlaying() } ?: return Restored.Empty
        val (snap, rows) = loadForRenderer()
        snap.storedFavourites(row)?.let { (stored, current) -> return restoreMix(snap, rows, row, stored, current) }
        val stored = row.keys.split('\n').filter { it.isNotEmpty() }
        if (awaitsBook(snap, row.entryId) { entry, copies, listed, playable -> storedRowAwaitsBook(entry, stored, row.index, copies, listed, playable) }) return Restored.NotOnPhone
        val entry = snap.entries.firstOrNull { it.id == row.entryId } ?: return Restored.Empty
        val plan = storedPlan(stored, row.index, row.posMs, snap.order(entry).map { it.key }.toSet()) { startPos(entry, snap.positions[entry.key]?.get(it)) } ?: return Restored.Empty
        val (a, p) = queueFor(snap, rows, entry, plan, row.shuffled, queueKind(renderer.kind, entry), row.scope()) ?: return Restored.Empty
        return Restored.Queue(a, p.startIndex, p.startPosMs)
    }

    /**
     * The kid's place in [entryId] is a Storytel book the phone hasn't got and can't stream now ([rule] over the entry,
     * its copies, every listed key and whether a key can play on this renderer - a room always, so it never waits):
     * says "Ikke lastet ned" and is true; nothing is started or saved (design 26b §5.6, design 158 D18).
     */
    private fun awaitsBook(
        snap: Snapshot, entryId: Long, rule: (Entry, Set<String>, List<String>, (String) -> Boolean) -> Boolean,
    ): Boolean {
        val entry = snap.library?.entries?.firstOrNull { it.id == entryId } ?: return false
        val caps = netCaps(this)
        val streamMobileData = store.streamMobileData
        val blocked = storytelMintBlocked(entry, store.storytelState, noAudio = false)
        val copies = snap.onPhone[entry.id].orEmpty()
        val playable = { key: String ->
            val item = snap.item(entry.id, key)
            item != null && itemPlayable(renderer.kind, entry, item, key in copies, caps, streamMobileData, blocked)
        }
        if (!rule(entry, copies, snap.listed[entry.id].orEmpty().map { it.key }, playable)) return false
        PlayerHub.mutableMessages.tryEmit(storytelWaitMessage())
        publish()
        return true
    }

    /**
     * [a] from [plan] on whoever plays: the phone's renderer for the entry ([usePhoneRenderer], design 26c
     * §5.10), or the room. An item that can't play now moves the start on to the next that can ("Ikke lastet
     * ned"); a Spotify entry the network gate refuses (§5.10, QA H1) is loaded paused at its place - the
     * player and its tile carry the renderer's line, "trenger Wi-Fi" or "trenger internett" - and never moves
     * to another item or says NOT_DOWNLOADED. Loading never touches the network or the web player (§5.4).
     */
    private fun start(a: Active, plan: QueuePlan, play: Boolean = true, newChoice: Boolean = false) {
        renderer.saveNow()
        // the kid's new pick ends "Til slutten" (design 50 §1.2, code QA 1) - a cover tap or a list pick; a step, the
        // stored queue's first play, a playback resumption and an output switch load a queue but keep it
        if (newChoice) endSleepAtEnd(SleepEvent.NEW_QUEUE)
        clearFault()
        var index = plan.startIndex.coerceIn(a.items.indices)
        var pos = plan.startPosMs
        val first = playableFrom(a, index, forward = true, wrap = true)
        if (first != index && storytelWaitsAt(a, index)) {
            // design 158 D18: a Storytel book that can't stream now starts nothing - never another book
            if (play) PlayerHub.mutableMessages.tryEmit(storytelWaitMessage())
            updateHeld(loaded = true)
            return
        }
        if (first == null && !isSpotify(a.entry)) {
            if (play) PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
            updateHeld(loaded = true) // the queue's claims end: it never loads
            return
        }
        if (first != null && first != index) {
            if (play) PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
            index = first
            pos = startPos(a, index)
        }
        // the old renderer saves its own place and pauses before the queue changes (attach)
        usePhoneRenderer(a.entry)
        active = a
        applyModes(a)
        // a favourites run carries its queue (design r12 §3.3); every other queue leaves it
        mix = a.mix
        lastIndex = index
        renderer.setAudioAttributes(audioAttributes(speech = a.entry.resume))
        // Loaded paused: the wake mode goes between prepare and play, as before step 2.
        renderer.load(a.items.map { mediaItem(a, it) }, index, pos, playNow = false)
        updateHeld(loaded = true)
        wakeModeFor(a, index)
        if (play && (first != null || !refuseSpotify())) {
            renderer.play()
            startedPlaying(a, index)
        }
        publish()
        wantArtSoon()
    }

    /**
     * The phone's renderer for [entry] (design 26c §5.10, "Which renderer"): Spotify's web player for a Spotify
     * entry, the phone's own player for every other ([phoneRendererFor]); a room keeps its SonosRenderer (its
     * queue never holds a Spotify item, §4.2). The change goes through [attach] (the old one saved with force
     * and paused first), and the phone's ExoPlayer stands down for the web player as it does for a room (§5.6,
     * QA L1: a paused Exo keeps its audio focus).
     */
    private fun usePhoneRenderer(entry: Entry) {
        if (!renderer.kind.onPhone) return
        val next = if (phoneRendererFor(entry) == RendererKind.SPOTIFY) spotifyRenderer() else local
        if (next === renderer) return
        attach(next)
        if (next !== local) local.standDown()
    }

    /** Spotify's web player, made once and kept (design 26c §5.10; qa-26c-step5a-code: the log is debug-only). */
    private fun spotifyRenderer(): SpotifyRenderer = spotify ?: SpotifyRenderer.create(
        this, store, scope, writer,
        // its queue only while it renders: a detached web player's late events never write another entry's place
        queue = { active.takeIf { renderer === spotify } },
        // a changed word is news for the parent (`reauthorize`: "log in again"): the report is written again and handed to
        // the launcher - not a whole sync (qa-26c-6l-fixes-code L1) - so its next sync, "Sync now" too, carries it (§6l A, F7)
        outcome = { word ->
            scope.launch(writer) { if (store.recordSpotifyOutcome(word, System.currentTimeMillis())) reportSpotifyWord() }
        },
        log = ::spotifyLog,
        note = ::spotifyNote,
    ).apply { inCall = spotifyInCall(launcherInCall, modeInCall) }.also { spotify = it }

    /** The report with the web player's new word, to the launcher (§6l A F7; a failure waits for the next sync's). */
    private suspend fun reportSpotifyWord() {
        try {
            Sync.writeReport(this)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the next sync's report carries the word
        }
    }

    /**
     * The web player's log (design 26c §7.1, qa-26c-step5a-code L8): fixed words from the renderer, the host and the
     * locks - never a token, an account or device id, a uri or a state. A debug build always writes it; a release only
     * while the parent's diagnostic log runs (Device › Advanced, 2026-11-01: `spotifyDiagLogOn`, the managed config's
     * `spotify_diag_until`), and otherwise nothing at all.
     */
    private fun spotifyLog(message: String) {
        if (spotifyDiagLogOn(BuildConfig.DEBUG, PlayerHub.spotifyDiagUntilS, System.currentTimeMillis())) Log.d(SPOTIFY_LOG_TAG, message)
    }

    /**
     * The web player's always-on lines (2026-11-26, the first play after the page's idle close that sat paused): at info,
     * a release build's too, without the diagnostic log - rare (a start, a pause of ours we didn't ask for), and built
     * here from numbers and yes/no only ([SpotifyNote]): never a string of the renderer's, so never a secret (§7.1).
     */
    private fun spotifyNote(note: SpotifyNote) {
        val importance = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
        Log.i(SPOTIFY_LOG_TAG, spotifyNoteLine(note, importance, serviceForeground = foregroundServiceType != 0))
    }

    /**
     * A Spotify entry the network gate refuses now (design 26c §5.10): the web player paused with the gate's line
     * and its word (`SpotifyRenderer.refused`); false when the gate lets it stream after all.
     */
    private fun refuseSpotify(): Boolean {
        val line = spotifyNetworkLine(netCaps(this), store.streamMobileData) ?: return false
        (renderer as? SpotifyRenderer)?.refused(line)
        publish()
        return true
    }

    /** Where item [index] starts when the queue jumps to it: its own position when resume is on. */
    private fun startPos(a: Active, index: Int): Long = startPos(a.entry, a.positions[a.items[index].key])

    private fun startPos(entry: Entry, position: ItemPosition?): Long = if (entry.resume) seekGate(resumeFrom(position)) else 0

    private fun hasCopy(a: Active, item: PlayItem) = item.fileId != null || item.key in a.copies

    private fun playable(a: Active, index: Int, caps: NetCaps? = netCaps(this), streamMobileData: Boolean = store.streamMobileData): Boolean {
        // A speaker fetches by itself and its queue holds only what it can play (§4.2): the phone's gate is the phone's;
        // a Spotify item's is the network alone (design 26c §5.10, QA H1: never GONE). Both obey design 30's streaming
        // switch, never the downloads one.
        val item = a.items[index]
        // design 158 D17: a Storytel book without a copy streams unless its mint is blocked (the login, `no_audio` today)
        val blocked = storytelMintBlocked(a.entry, store.storytelState, item.key in a.noAudio)
        return itemPlayable(renderer.kind, a.entry, item, hasCopy(a, item), caps, streamMobileData, blocked)
    }

    /**
     * Does a Storytel queue on the phone wait at item [index] that can't play now (design 158 D18): a book without a copy
     * the gate or the account won't stream - never moved past to another book. A book Storytel refused today
     * (`no_audio`) can't play at all: the queue moves on past it (D21).
     */
    private fun storytelWaitsAt(a: Active, index: Int): Boolean =
        a.entry.source == Source.STORYTEL && renderer.kind.onPhone && a.mix == null &&
            a.items.getOrNull(index)?.key?.let { it !in a.noAudio } == true

    /**
     * What the kid reads where a Storytel book waits (design 158 D17, code QA L1): "Kan ikke spilles nå" when the gate is
     * open and the login can't mint (Wi-Fi wouldn't help), else "Ikke lastet ned - trenger Wi-Fi".
     */
    private fun storytelWaitMessage(): PlayerHub.Message =
        if (streamAllowed(netCaps(this), store.streamMobileData) && storytelCantMint(store.storytelState)) {
            PlayerHub.Message.CANT_PLAY
        } else {
            PlayerHub.Message.NOT_DOWNLOADED
        }

    /** The item a Storytel wait just spoke for (code QA nit): its load's own failure says nothing more. */
    private var waitedOn: String? = null

    /** The first index from [index] on (or back) that can play now; null when none. A Spotify entry: [index] or null (§5.10). */
    private fun playableFrom(a: Active, index: Int, forward: Boolean, wrap: Boolean): Int? {
        val caps = netCaps(this)
        val streamMobileData = store.streamMobileData
        return playableIndex(a.entry, a.items.size, index, forward, wrap) { playable(a, it, caps, streamMobileData) }
    }

    /**
     * The move-on past item [from] that can't play (design 49 §1.4, [moveOnIndex]): the next playable item; with repeat
     * all it wraps, one lap at most and never back to [from] - nothing playable in a lap is null (the caller pauses).
     */
    private fun moveOnFrom(a: Active, from: Int): Int? {
        val caps = netCaps(this)
        val streamMobileData = store.streamMobileData
        return moveOnIndex(a.items.size, from, a.repeat, a.failRunFrom) { playable(a, it, caps, streamMobileData) }
    }

    /** A copy plays without holding Wi-Fi awake; a stream needs it (qa-21-step2-code L18). A no-op on Spotify's web
     * player (its own locks, design 26c §5.7) and on a room. */
    private fun wakeModeFor(a: Active, index: Int) {
        val item = a.items.getOrNull(index) ?: return
        renderer.setWakeMode(if (hasCopy(a, item)) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
        prefetchStorytel(a, index)
    }

    /**
     * Design 158 D22 (QA M4): the Storytel JWT kept warm off main while a Storytel queue plays on the phone - at its load,
     * at each move to a book without a copy and on the 15 s save tick - so a seek an hour into a stream, or the next
     * book's open, finds a JWT and mints at once (`prefetchIfDue` asks only when it is due).
     */
    private fun prefetchStorytel(a: Active, index: Int) {
        if (a.entry.source != Source.STORYTEL || !renderer.kind.onPhone) return
        // only when the current or the next book streams (code QA L2): copies alone ask nothing, offline too
        val streams = listOf(index, index + 1).mapNotNull { a.items.getOrNull(it) }.any { !hasCopy(a, it) }
        if (!streams) return
        val app = applicationContext
        scope.launch(Dispatchers.IO) { runCatching { StorytelAccount.get(app).prefetchIfDue() } }
    }

    private fun mediaItem(a: Active, item: PlayItem): MediaItem {
        val b = MediaItem.Builder().setMediaId("${a.entry.id}/${item.key}")
        val download = a.downloads[item.key]
        if (item.fileId != null) {
            b.setUri(Uri.fromFile(store.ownFile(item.fileId)))
            b.setTag(ItemTag(null, false, false))
        } else if (isSpotify(a.entry)) {
            // Design 26c §5.10: the web player plays it by its Spotify uri - no ItemTag, no cache key, no url.
            // Only SpotifyRenderer ever loads it (usePhoneRenderer; a room's queue drops it, §4.2; playback
            // resumption never hands it to the session), so it never reaches ItemMediaSourceFactory.
            spotifyItemUri(a.entry, item.key)?.let { b.setUri(it) }
        } else if (a.entry.source == Source.STORYTEL) {
            // The copy first, else a stream (design 158 D19, D20): its uri is the source id (no network scheme, never a
            // minted URL - the stream mints at each open), its cache key the sealed one (design 117 §6): a copy's spans
            // play from the phone, its holes stream, and nothing is written.
            val cacheKey = download?.cacheKey ?: sealedCacheKey(a.entry.key, item.key)
            b.setUri(sourceId(a.entry, item)).setCustomCacheKey(cacheKey)
            b.setTag(ItemTag(cacheKey, hls = false, publicOnly = true))
        } else {
            // A copy plays from what was fetched (also when the source withdrew the episode).
            val url = download?.url ?: item.url.orEmpty()
            val hls = download?.hls ?: item.hls
            val cacheKey = itemCacheKey(a.entry.key, item.key)
            val uncached = item.key in a.uncached
            b.setUri(url)
            // An uncached item (design 30 §1.6) has no cache key: no request of it names the stale copy's key,
            // so the length guard has no stored length to trip on again.
            if (!uncached) b.setCustomCacheKey(cacheKey)
            // A public entry's audio never comes from a private address (21b §2.7). What streams is written
            // as it plays (design 30 §1.4: the sink decides at each open), unless its cached bytes are stale (§1.6).
            val through = a.entry.source == Source.NRK || a.entry.source == Source.RSS
            b.setTag(ItemTag(cacheKey, hls, publicOnly(a.entry), through = through, uncached = uncached, ref = ItemRef(a.entry.id, item.key)))
            if (hls) {
                b.setMimeType(MimeTypes.APPLICATION_M3U8)
                download?.variant?.let { b.setStreamKeys(listOf(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, it))) }
            }
        }
        val meta = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(a.entry.name)
            .setAlbumTitle(a.entry.name)
            .setIsPlayable(true)
            .setIsBrowsable(false)
        artUri(a, item)?.let { meta.setArtworkUri(it) }
        item.durationMs?.let { meta.setDurationMs(it) }
        return b.setMediaMetadata(meta.build()).build()
    }

    /**
     * The item's own picture when its small copy exists, else the entry's cover ([artOrCover]); main
     * thread. A copy the prune deleted counts as missing (QA L8): the series cover shows, never nothing.
     */
    private fun artFile(a: Active, item: PlayItem): File? = artOrCover(item, a.entry) { hasCopy(a, it) }?.let { a.art[it] }?.path?.let(::File)

    /**
     * The item's picture as the media session hands it over (2026-11-01): the small copy - checked to be there now
     * ([artFile]: [hasCopy] at every build and at every item change's [refreshArt]) - as a `content://` URI with
     * SystemUI's read grant ([sessionArtUri]), never the `file://` path SystemUI can't open (ENOENT in its logcat).
     */
    private fun artUri(a: Active, item: PlayItem): Uri? = artFile(a, item)?.takeIf { it.isFile }?.let(::sessionArtUri)

    /**
     * [file] (a small copy under `Store.smallArtDir`) through the manifest's FileProvider, read-granted to
     * [SESSION_ART_READERS]; when the provider can't name it, the file's own URI (as before 2026-11-01: our
     * notification still shows it, SystemUI falls back to the session's bitmap). Why not `artworkData`: the bytes would
     * ride on every queue item's metadata through the session's Binder (an entry's cover on each of hundreds of items);
     * a URI is a few bytes, and Media3's own bitmap loader reads it in this process for the notification.
     */
    private fun sessionArtUri(file: File): Uri {
        sessionArt[file.path]?.let { return it }
        val uri = runCatching { FileProvider.getUriForFile(this, sessionArtAuthority(packageName), file) }.getOrNull() ?: return Uri.fromFile(file)
        // a grant lasts until a reboot: once per picture and process (an entry's cover is every item's)
        for (reader in SESSION_ART_READERS) runCatching { grantUriPermission(reader, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        sessionArt[file.path] = uri
        return uri
    }

    /**
     * [sessionArtUri]'s URIs by the small copy's path, granted (main thread). It stays small: one entry per picture the
     * player handed over in this process (the small copies are a few hundred at most), gone with the process.
     */
    private val sessionArt = HashMap<String, Uri>()

    private fun hasCopy(a: Active, hash: String): Boolean = a.art[hash]?.path?.let { File(it).isFile } == true

    private fun smallArt(hash: String) = File(store.smallArtDir, "$hash.jpg")

    /**
     * The current item's picture landed after its queue was built (design 27, QA H2): its small copy
     * is made off the main thread, then the item's metadata is swapped in place
     * (`Renderer.replaceItem`: on the phone `replaceMediaItem`, the same source so playback goes on;
     * on a Sonos room only the session player's item, no SOAP) - the notification, the lock's tile
     * and Home's card show it - and the launcher's snapshot gets it too.
     */
    private fun refreshArt() {
        val a = active ?: return
        val queued = a.items.getOrNull(renderer.currentIndex()) ?: return
        scope.launch {
            // The item's art as the store has it now: a listing applied during the queue may have given
            // it a picture its queued copy doesn't know (QA L7). Own files' art comes with the library.
            val fresh = if (queued.fileId != null) queued.artHash else withContext(writer) { store.db.itemArt(a.entry.id, queued.key) }
            if (active !== a) return@launch
            val item = if (fresh == queued.artHash) queued else queued.copy(artHash = fresh)
            if (item !== queued) a.items = withItemArt(a.items, item.key, fresh)
            val missing = smallArtMissing(listOf(item.artHash, a.entry.cover)) { hasCopy(a, it) }
            val made = withContext(writer) { missing.filter { store.coverFile(it).isFile }.mapNotNull { h -> artwork(h)?.let { h to it } } }
            if (active !== a) return@launch
            a.art.putAll(made)
            missing.filter { h -> made.none { it.first == h } }.forEach { a.art.remove(it) }
            val uri = artUri(a, item)
            val mediaId = "${a.entry.id}/${item.key}"
            // through the renderer (design 26a): on a Sonos room the session's player shows the same art
            val index = (0 until renderer.itemCount()).firstOrNull { renderer.itemAt(it)?.mediaId == mediaId } ?: return@launch
            val old = renderer.itemAt(index) ?: return@launch
            if (old.mediaMetadata.artworkUri != uri) {
                // The series cover when the item's copy went and nothing replaces it (QA L8).
                renderer.replaceItem(index, old.buildUpon().setMediaMetadata(old.mediaMetadata.buildUpon().setArtworkUri(uri).build()).build())
            }
            reportNowPlaying(refresh = true)
        }
    }

    /** A ≤ 300 px copy of a cover, for the media notification and the launcher's media views (off the main thread). */
    private fun artwork(hash: String): Uri? {
        val small = smallArt(hash)
        if (!small.isFile) {
            val src = store.coverFile(hash).takeIf { it.exists() } ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src.path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
            val bitmap = BitmapFactory.decodeFile(src.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scaled = if (maxOf(bitmap.width, bitmap.height) > 300) Bitmap.createScaledBitmap(bitmap, 300, 300 * bitmap.height / bitmap.width, true) else bitmap
            small.parentFile?.mkdirs()
            runCatching { small.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) } }.onFailure { small.delete(); return null }
        }
        return Uri.fromFile(small)
    }

    // --- episode pictures (design 27 §2.2) ---

    private val wantArtTick = Runnable { sendWantArt() }

    /** When [sendWantArt] last ran (`SystemClock.elapsedRealtime`), null before the first. */
    private var wantArtAt: Long? = null

    /**
     * A queue start or an item change: the want set goes to the launcher at once (the user, 2026-10-19: the playing
     * episode's picture comes now), a run of skips coalesced to one more send at the end of `WANT_ART_GAP_MS`
     * ([wantArtDelay]).
     */
    private fun wantArtSoon() {
        handler.removeCallbacks(wantArtTick)
        handler.postDelayed(wantArtTick, wantArtDelay(wantArtAt, android.os.SystemClock.elapsedRealtime()))
    }

    /** The pictures shown (the current item and its neighbours) are noted, and the want set sent when
     * its `now` list has something missing that it didn't ask for last time (LiveBridge.wantArt). */
    private fun sendWantArt() {
        val a = active ?: return
        wantArtAt = android.os.SystemClock.elapsedRealtime()
        val shown = nowWindow(a.items, renderer.currentIndex(), reach = 1).map { it.artHash }
        scope.launch {
            val want = withContext(writer) {
                store.noteShown(shown)
                ArtWants.compute(this@PlaybackService)
            }
            LiveBridge.wantArt(want.now, want.later)
        }
    }

    // --- transport ---

    /**
     * `SKIP_TO` (a swipe, design 27 §3.2): as next or previous, but to the item picked - never a
     * restart; an unplayable one skips on in the swipe's direction (goTo), paused stays paused. Only
     * for the entry loaded. The target is an index of `Active.items`, the renderer's queue - on a
     * Sonos room the speaker-playable items - and goes through [goTo] -> `renderer.seekTo` (a room's
     * `stepTo`: from 0 while playing, design 26a §4.3), never ExoPlayer directly.
     */
    private suspend fun skipTo(args: Bundle) {
        val a = active ?: return
        if (renderer.itemCount() == 0) return
        val m = mixOf(a)
        if (m != null) {
            // design r12 §3.9: a swipe over a favourites queue - by (entry, key) in the queue, inside the run or a new run
            val target = m.items.indexOf(MixRef(args.getString(Commands.ARG_ENTRY_KEY).orEmpty(), args.getString(Commands.ARG_KEY).orEmpty()))
            if (target >= 0 && target != mixIndexNow(m, a)) mixGoTo(a, m, target, args.getBoolean(Commands.ARG_FORWARD, true))
            return
        }
        val loaded = a.entry.id == args.getLong(Commands.ARG_ENTRY, -1)
        val target = swipeTarget(loaded, a.items.map { it.key }, renderer.currentIndex(), args.getString(Commands.ARG_KEY).orEmpty()) ?: return
        goTo(a, target, args.getBoolean(Commands.ARG_FORWARD, true))
    }

    private fun skipNext() {
        val a = active ?: return
        // design r12 §3.4: over a favourites queue the step may leave the run - under the switch lock, the screens held
        if (mixOf(a) != null) return mixLater(moves = true) { mixStep(forward = true) }
        // a Spotify context (design 26c §5.9): the web player's next - Spotify's order - never the one item's rules
        if (stepsOnWebPlayer(a.entry)) return stepOnWebPlayer(forward = true)
        // design 151 §3 B: a room on a row our list doesn't name steps from that row, never index + 1
        renderer.stepFrom(forward = true)?.let { return goTo(a, it, forward = true) }
        when (val action = nextAction(renderer.currentIndex(), renderer.itemCount())) {
            is TransportAction.GoTo -> goTo(a, action.index, forward = true)
            else -> Unit
        }
    }

    private fun skipPrevious() {
        val a = active ?: return
        if (mixOf(a) != null) return mixLater(moves = true) { mixStep(forward = false) }
        if (stepsOnWebPlayer(a.entry)) return stepOnWebPlayer(forward = false)
        val duration = renderer.durationMs() ?: a.items.getOrNull(renderer.currentIndex())?.durationMs
        when (val action = previousAction(renderer.currentIndex(), renderer.itemCount(), renderer.positionMs(), duration)) {
            TransportAction.Restart -> renderer.seekTo(0L)
            // design 151 §3 B: from a row our list doesn't name, the item before that row
            is TransportAction.GoTo -> goTo(a, renderer.stepFrom(forward = false) ?: action.index, forward = false)
            TransportAction.Stay -> Unit
        }
    }

    /** Next or previous in a Spotify context (design 26c §5.9): the SDK's, gated as every step (the network line). */
    private fun stepOnWebPlayer(forward: Boolean) {
        // design 54 §2.12 (round 54-a2'): on a room the context steps in the speaker's own queue (±1)
        (renderer as? SonosRenderer)?.let { return it.stepContext(forward) }
        val web = renderer as? SpotifyRenderer ?: return
        if (!web.stepsInContext) return
        if (refuseSpotify()) {
            PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.STAYED)
            return
        }
        web.step(forward)
    }

    private fun goTo(a: Active, index: Int, forward: Boolean) {
        renderer.saveNow()
        val target = playableFrom(a, index, forward, wrap = true) ?: run {
            // design 26c §5.10: Spotify's gate is the network, not the item - its line, no jump, never NOT_DOWNLOADED;
            // the screens drop the step they showed at once (§6l A, F3)
            if (isSpotify(a.entry)) {
                refuseSpotify()
                PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.STAYED)
            } else {
                PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
            }
            return
        }
        if (target != index) PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
        renderer.seekTo(target, startPos(a, target))
        if (renderer.player.playbackState == Player.STATE_IDLE) renderer.prepare()
    }

    // --- shuffle, sleep, outputs ---

    private fun toggleShuffle() {
        val a = active ?: return
        if (!shuffleShown(a.entry, onRoom = !renderer.kind.onPhone)) return
        mixOf(a)?.let { return toggleMixShuffle(a, it) }
        val on = !a.shuffled
        if (isSpotifyContext(a.entry)) {
            // a playlist context (design 49 §1.7): Spotify's own shuffle - one synthetic item, no order of ours
            a.shuffled = on
        } else {
            val index = renderer.currentIndex().coerceIn(a.items.indices)
            val current = a.items[index]
            val byKey = a.order.associateBy { it.key }
            val items = toggledQueue(a.order.map { it.key }, current.key, on).mapNotNull { byKey[it] }
            // Keep the current item playing, the new order after it (every renderer: Spotify's list mode re-feeds its
            // tracker and marks its window stale, design 49 §1.6).
            renderer.reorder(index, items.drop(1).map { mediaItem(a, it) })
            a.items = items
            a.shuffled = on
            lastIndex = 0
        }
        applyModes(a)
        val entryKey = a.entry.key
        scope.launch(writer) { store.db.upsertShuffle(ShuffleRow(entryKey, on)) }
        renderer.saveNow()
        publish()
    }

    /**
     * The repeat button (design 49 §1.2-§1.3): off -> all -> one for the loaded entry, remembered in Room's `repeat`
     * (never synced or reported) and handed to the renderer, which repeats by its own means. Not a play: nothing starts.
     */
    private fun toggleRepeat() {
        val a = active ?: return
        if (!canRepeat(a.entry)) return
        mixOf(a)?.let { m ->
            // design r12 §3.2: the favourites queue's own repeat (`MIX_KEY`); the run repeats only ONE itself, ALL is ours
            m.repeat = m.repeat.next()
            a.repeat = runRepeat(m)
            applyModes(a)
            val word = m.repeat.word
            scope.launch(writer) { store.db.upsertRepeat(RepeatRow(MIX_KEY, word)) }
            publish()
            return
        }
        val next = a.repeat.next()
        a.repeat = next
        applyModes(a)
        val entryKey = a.entry.key
        scope.launch(writer) { store.db.upsertRepeat(RepeatRow(entryKey, next.word)) }
        publish()
    }

    /** The loaded queue's shuffle and repeat to the renderer (before every load, after a toggle, at an adopt). */
    private fun applyModes(a: Active) = renderer.setModes(a.shuffled, a.repeat)

    /**
     * The kid's order flip (design 39 §3.3), after the list wrote its row (`Store.setFlip`, which also flipped the
     * stored queue): for the loaded entry only, never while shuffled, the order goes the [newestFirst] way and the
     * queue becomes its own keys in it from the current item ([flippedQueue]: a room's speaker-playable queue stays
     * that, qa-39-design M1), which plays on. The renderer reorders (the phone, a Sonos room, Spotify's list mode).
     */
    private fun flipOrder(entryKey: String?, newestFirst: Boolean) {
        val a = active ?: return
        // a favourites queue's order is the hearts' (design r12 §3.7): no flip there
        if (a.entry.key != entryKey || a.shuffled || a.mix != null || a.shownNewestFirst == newestFirst || renderer.itemCount() == 0) return
        val index = renderer.currentIndex().coerceIn(a.items.indices)
        val current = a.items[index]
        a.order = a.order.asReversed().toList()
        a.shownNewestFirst = newestFirst
        val byKey = a.order.associateBy { it.key }
        val items = flippedQueue(a.order.map { it.key }, a.items.map { it.key }, current.key).mapNotNull { byKey[it] }
        renderer.reorder(index, items.drop(1).map { mediaItem(a, it) })
        a.items = items
        lastIndex = 0
        renderer.saveNow()
        publish()
    }

    private fun setSleep(minutes: Int) {
        handler.removeCallbacks(sleepTick)
        renderer.cancelFade()
        endSleepAtEnd(SleepEvent.TIMER_SET)
        if (minutes <= 0) {
            sleepEndsAt = null
            sleepMinutes = null
        } else {
            sleepEndsAt = SystemClock.elapsedRealtime() + minutes * 60_000L
            sleepMinutes = minutes
            handler.post(sleepTick)
        }
        publish()
    }

    /** The timer's end: the renderer's own fade and pause ([Renderer.fadeOutAndPause]: the phone 10 s, a Sonos room 3 s). */
    private val sleepTick = object : Runnable {
        override fun run() {
            val end = sleepEndsAt ?: return
            val left = end - SystemClock.elapsedRealtime()
            if (left > renderer.fadeMs) {
                handler.postDelayed(this, minOf(left - renderer.fadeMs, 30_000))
                return
            }
            renderer.fadeOutAndPause { sleepEnded() }
        }
    }

    /**
     * "Til slutten" (design 50 §1.2, the sheet's fourth choice): the minute timer off, the renderer pauses at the end of
     * the item that plays then, with its own fade ([Renderer.pauseAtItemEnd]); [sleepAtEndReached] after that pause.
     */
    private fun setSleepAtEnd() {
        handler.removeCallbacks(sleepTick)
        renderer.cancelFade()
        sleepEndsAt = null
        sleepMinutes = null
        sleepAtEnd = true
        renderer.pauseAtItemEnd { sleepAtEndReached() }
        publish()
    }

    /** [event] may end "Til slutten" ([sleepAtEndAfter]); then the renderer is told. */
    private fun endSleepAtEnd(event: SleepEvent) {
        if (!sleepAtEnd) return
        sleepAtEnd = sleepAtEndAfter(true, event)
        if (!sleepAtEnd) renderer.pauseAtItemEnd(null)
    }

    /**
     * The pause "Til slutten" caused: like the minute timer's end (a call's pause is not undone after it). At a
     * favourites run's last item on the phone (its own player, the web player) the next favourite then waits at its start,
     * paused (design r12 §3.4); a room reaches the run's end through `queueEnded` instead.
     */
    private fun sleepAtEndReached() {
        sleepAtEnd = sleepAtEndAfter(sleepAtEnd, SleepEvent.ITEM_END_PAUSE)
        callPause = callTimerEnded(callPause)
        renderer.saveNow()
        publish()
        val a = active ?: return
        val m = mixOf(a) ?: return
        if (renderer.kind.onPhone && m.repeat != Repeat.ONE && renderer.currentIndex() >= renderer.itemCount() - 1) {
            a.items.getOrNull(renderer.currentIndex())?.let { markDone(a, it) }
            runEnded(a, m, held = true)
        }
    }

    private fun sleepEnded() {
        // a pause held for a call is not undone after the timer's end (qa-26a-step3b-code H1)
        callPause = callTimerEnded(callPause)
        sleepEndsAt = null
        sleepMinutes = null
        renderer.saveNow()
        publish()
    }

    private fun outputKind(type: Int): OutputKind? = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> OutputKind.BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> OutputKind.WIRED
        else -> null
    }

    private fun outputs(): List<Output> = listOf(Output.PHONE) + audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .mapNotNull { d -> outputKind(d.type)?.let { Output(Output.deviceKey(d.id), it, d.productName?.toString()?.takeIf { n -> n.isNotBlank() }) } }
        .distinctBy { it.kind to it.name }

    private fun setOutput(key: String) {
        val devices = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val device = if (key == Output.PHONE_KEY) {
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        } else {
            Output.deviceId(key)?.let { id -> devices.firstOrNull { it.id == id } }
        }
        // Canonical keys only ("dev:07" names device 7 but would never match its key again).
        chosenOutput = when {
            device == null -> null
            key == Output.PHONE_KEY -> key
            else -> Output.deviceKey(device.id)
        }
        local.setPreferredAudioDevice(device)
        publish()
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            // Headphones arriving while the phone's speaker is chosen take the sound, as the system
            // would route it (qa-21-step2-code M3): a story never stays loud by an old choice.
            if (chosenOutput == Output.PHONE_KEY && addedDevices.any { outputKind(it.type) != null }) {
                chosenOutput = null
                local.setPreferredAudioDevice(null)
            }
            webPlayerOutputChanged(addedDevices)
            publish()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            // The chosen device went: back to system routing.
            if (removedDevices.any { Output.deviceKey(it.id) == chosenOutput }) {
                chosenOutput = null
                local.setPreferredAudioDevice(null)
            }
            webPlayerOutputChanged(removedDevices)
            publish()
        }
    }

    /**
     * Design 120 R5 (revision 2): a headset's output came or went under the web player - its player may have died with
     * the old route (vibb's `_go_output_rebuild`; 2026-11-20, the first Bluetooth pairing on the Jelly Star), so the
     * renderer looks for a state and recycles it once if none comes.
     */
    private fun webPlayerOutputChanged(devices: Array<out AudioDeviceInfo>) {
        if (renderer !== spotify || devices.none { it.isSink && outputKind(it.type) != null }) return
        spotify?.outputChanged()
    }

    // --- events ---

    private val saveTick = object : Runnable {
        override fun run() {
            // 15 s of real play (the tick starts when it plays): a run of failures ends here (qa-music-a-code 1) - not at
            // the first isPlaying, which an item that fails on its first frames may give too
            active?.failRunFrom = null
            mix?.failRunFrom = null
            renderer.saveNow()
            // The launcher's snapshot keeps the place too, so Home is right after a crash or a
            // dead battery (qa-21-step4-code L4).
            reportNowPlaying(refresh = true)
            // The held window moves with the position (design 30 §1.6, qa-30-s3b-code L5: HELD_AHEAD_MS).
            updateHeld()
            active?.let { prefetchStorytel(it, renderer.currentIndex()) }
            handler.postDelayed(this, 15_000)
        }
    }

    /** The renderer's events (the local one's are ExoPlayer's `Player.Listener` callbacks, in order). */
    private fun onRendererEvent(event: RendererEvent) {
        when (event) {
            is RendererEvent.ItemChanged -> onItemChanged(event.index, event.auto)
            RendererEvent.Ready -> {
                // design 50 §1.2 (code QA 8): carried by a step onto an item with no duration (live) it could never end
                if (sleepAtEnd && renderer.kind == RendererKind.LOCAL && renderer.durationMs() == null) {
                    endSleepAtEnd(SleepEvent.NO_DURATION)
                    publish()
                }
                active?.let { a ->
                    val item = a.items.getOrNull(renderer.currentIndex())
                    val duration = renderer.durationMs()
                    // never a Spotify context's (design 26c §5.9): the web player's is the live track's, the item is never done
                    if (item != null && duration != null && keepsDuration(a.entry, item.key)) a.durations[item.key] = duration
                }
            }
            RendererEvent.Ended -> queueEnded()
            is RendererEvent.Paused -> {
                when (event.cause) {
                    PauseCause.FAULT -> markFault()
                    PauseCause.USER -> if (!selfPausing && (sleepEndsAt != null || sleepAtEnd)) setSleep(0)
                    PauseCause.OTHER -> Unit
                }
                renderer.saveNow()
            }
            RendererEvent.Resumed -> {
                applyOverlap()
                active?.let { a -> if (renderer.currentIndex() in a.items.indices) startedPlaying(a, renderer.currentIndex()) }
            }
            RendererEvent.Interrupted -> {
                markFault()
                renderer.saveNow()
            }
            RendererEvent.InterruptionEnded -> if (renderer.player.playWhenReady) applyOverlap()
            is RendererEvent.IsPlaying -> {
                onIsPlayingChanged(event.playing)
                if (callPause.inCall) callStep()
            }
            is RendererEvent.Error -> onError(event.code, event.gated, event.noNetwork, event.lost)
            is RendererEvent.Lost -> scope.launch { lost(event.askAdult, event.noContact) }
            RendererEvent.StateChanged -> {
                publish()
                mixSpotifyLine()
            }
        }
    }

    /**
     * Design r12 §3.4: a favourites run on the web player stopped on an account line (`mixDropsSpotify`: an adult's
     * matter, no Widevine) - "Kan ikke spilles nå" once, Spotify is out for the rest of this queue and it moves on as at a
     * run's end. The network's lines, "elsewhere" and "stopped" pause as on any queue; a new tap tries Spotify again.
     */
    private fun mixSpotifyLine() {
        val a = active ?: return
        val m = mixOf(a) ?: return
        if (renderer !== spotify || m.spotifyOut || !mixDropsSpotify(renderer.rendererState)) return
        m.spotifyOut = true
        PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.CANT_PLAY)
        mixLater(moves = false) {
            if (active === a && mix === m) mixMoveOn(m, afterRun(m.items, m.run, m.repeat), play = true, wrap = m.repeat == Repeat.ALL, origin = null)
        }
    }

    private fun onItemChanged(index: Int, auto: Boolean) {
        val a = active ?: return
        if (index !in a.items.indices) return
        val previous = a.items.getOrNull(lastIndex)
        if (auto && previous != null && lastIndex != index) {
            markDone(a, previous)
            a.failRunFrom = null // an item played to its end: no run of failures (qa-music-a-code 1)
            mixOf(a)?.failRunFrom = null
        }
        lastIndex = index
        waitedOn = null
        mixOf(a)?.let { it.index = mixIndexNow(it, a) }
        wakeModeFor(a, index)
        wantArtSoon()
        refreshArt()
        if (isSpotify(a.entry)) {
            // Design 26c §5.10: a load or a step was gated before it; Spotify's own advance on a network the gate
            // refuses now (mobile data not allowed, roaming) pauses with the line - never moved on.
            if (auto && !playable(a, index)) refuseSpotify()
        } else if (!playable(a, index)) {
            if (storytelWaitsAt(a, index)) {
                // design 158 D18: the next book can't stream now - paused there, never a later book with a copy
                PlayerHub.mutableMessages.tryEmit(storytelWaitMessage())
                waitedOn = "${a.entry.id}/${a.items[index].key}"
                renderer.pause()
                saveBookmark(a, index)
                return
            }
            // The queue moves on (21 §4.2's one line beyond the mockup).
            PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
            val nextIndex = moveOnFrom(a, index)
            val m = mixOf(a)
            if (nextIndex != null) {
                renderer.seekTo(nextIndex, startPos(a, nextIndex))
            } else if (m != null) {
                // design r12 §3.4: nothing after it in the run - the favourites queue moves on past the run
                mixPastRun(a, m, play = true)
            } else {
                renderer.pause()
                // The bookmark moves on to the item that plays next, not back to the finished one.
                saveBookmark(a, index)
            }
            return
        }
        if (resumesOnAdvance(auto, renderer.kind)) {
            // A natural advance resumes an item heard before (vibb: in-session jumps resume too); on a
            // speaker the next item starts at 0 (vibb `_sonos_poller`, design 26a §4.3), and on Spotify
            // where Spotify starts it - nothing is sent (design 26c §5.10, QA M4).
            val pos = startPos(a, index)
            if (pos > 0) renderer.seekTo(index, pos)
        }
        if (renderer.player.playWhenReady) startedPlaying(a, index)
        renderer.saveNow()
    }

    // --- calls (design 26a §6.7) ---

    private var callPause = CallPause()

    /** The renderer we paused for the call: only it is played again. */
    private var callRenderer: Renderer? = null

    /** The launcher says a call rings or is up (CALL_HOLD) / is over (CALL_RELEASE). */
    private var launcherInCall = false

    /** The audio mode says a system call rings or is up: the backstop on a Sonos room. */
    private var modeInCall = false

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        modeInCall = callMode(mode)
        // the web player hears a system call by the mode too (emulator round 2026-10-14 N3)
        spotify?.inCall = spotifyInCall(launcherInCall, modeInCall)
        callStep()
    }

    private fun launcherCall(inCall: Boolean) {
        launcherInCall = inCall
        // the web player starts nothing during a call (qa-26c-6l-fixes-code L2), as the phone's own player's refused focus
        spotify?.inCall = spotifyInCall(launcherInCall, modeInCall)
        callStep()
    }

    /**
     * The call rule's step ([callPauseStep]): the launcher's hold for every renderer, the audio mode
     * only while a Sonos room renders (the phone's own player pauses for a system call through its
     * audio focus; a room holds none). The pause is the service's own ([selfPausing]: the sleep timer
     * runs on); the resume asks `playAllowed`, goes only to the renderer we paused, and through its
     * player's play - the same entry point as the session's play (qa-26a-step3b-code L7).
     */
    private fun callStep() {
        val r = renderer
        val inCall = callOn(launcherInCall, modeInCall, r.kind)
        if (callRenderer != null && callRenderer !== r) {
            // the renderer changed under the call: nothing of ours to play again
            callPause = CallPause(inCall = callPause.inCall)
            callRenderer = null
        }
        // a web player the WebView paused (the ring's focus loss can beat CALL_HOLD) still wants to play: the call rule's
        // to pause and play again (qa-26c-6l-fixes-code M1) - only a fresh hold: an old one is another app that took the audio
        // for good, never started again by a call's end (qa-26c-emu-music-code M1)
        val playing = r.showsPlaying || (r as? SpotifyRenderer)?.heldRecently() == true
        // a Spotify line is a paused web player; a room's four mean the speaker isn't ours to count (design 26c §5.8)
        val paused = pausedForCall(playing, r.itemCount(), r.rendererState)
        val (next, action) = callPauseStep(callPause, inCall, playing, paused, playAllowed(suspendedNow()))
        callPause = next
        when (action) {
            CallAction.PAUSE -> {
                callRenderer = r
                selfPausing = true
                r.pause()
                selfPausing = false
            }
            CallAction.PLAY -> if (callRenderer === r) r.player.play()
            CallAction.NONE -> Unit
        }
        if (!next.pausedByCall) callRenderer = null
    }

    private fun onIsPlayingChanged(isPlaying: Boolean) {
        handler.removeCallbacks(saveTick)
        if (!isPlaying) return
        handler.postDelayed(saveTick, 15_000)
        // It plays: an earlier failure of this item is history (qa-21-step2-code L9).
        val a = active ?: return
        val item = a.items.getOrNull(renderer.currentIndex()) ?: return
        if (item.fileId == null) {
            val entryId = a.entry.id
            scope.launch(writer) { store.db.deleteItemError(entryId, item.key) }
        }
        markPlayed(a, item)
    }

    /**
     * The current item failed. Design 30 §1.6: [gated] - the streaming gate refused the network (a copy's
     * holes, an item that turned not playable) - is "Ikke lastet ned - trenger Wi-Fi" with no item error;
     * an `http_416` on the phone for an item without a done copy - the length guard's changed source, or
     * the server's own - drops the row and plays the item on uncached from where it was ([playOnUncached]).
     * [noNetwork]: a name that couldn't be looked up says "Trenger internett" ([failureMessage]); the item error is kept.
     * [lost] (design 117 §6): a sealed book whose key is lost - "Ikke lastet ned" (it will be fetched again), no item
     * error, the copy no longer counted here, and a sync asked for at once, whose check drops the row (§7).
     */
    private fun onError(code: String, gated: Boolean = false, noNetwork: Boolean = false, lost: Boolean = false) {
        val a = active ?: return
        val index = renderer.currentIndex()
        val item = a.items.getOrNull(index) ?: return
        val entryId = a.entry.id
        val copy = a.downloads[item.key]
        if (code == "http_416" && !gated && copy == null && item.url != null && item.key !in a.uncached &&
            renderer.kind == RendererKind.LOCAL && a.entry.source != Source.STORYTEL
        ) {
            playOnUncached(a, index, item)
            return
        }
        // Design 158 D18, D21 (QA M5): a Storytel book failing on the phone without its done copy pauses at its place -
        // the gate, the network, a 5xx after Media3's retries, the JWT, the account - so the bookmark never jumps to a
        // later book with a copy; only a book that itself can't play (`no_audio`, a fresh URL refused) moves on.
        // Code QA M1: every failure on the phone's own player but a done copy's `bad_media` (dropped below) - a lost key
        // keeps its bookkeeping and pauses too, and a done copy that hit the gate offline pauses, never moves on.
        if (a.entry.source == Source.STORYTEL && renderer.kind == RendererKind.LOCAL && !(copy != null && code == "bad_media")) {
            if (lost) {
                a.copies -= item.key
                a.downloads -= item.key
                Sync.nudge(this, settleS = 0)
            } else if (storytelRecordsError(code, gated)) {
                scope.launch(writer) { ItemErrors.record(this@PlaybackService, entryId, item.key, code) }
            }
            if (code == NO_AUDIO) a.noAudio += item.key
            val spoken = waitedOn == "$entryId/${item.key}"
            waitedOn = null
            if (!spoken) PlayerHub.mutableMessages.tryEmit(storytelFailureMessage(code, gated || lost))
            renderer.saveNow()
            if (lost || storytelPausesInPlace(code, gated)) {
                renderer.pause()
                return
            }
            moveOnAfterError(a, index)
            return
        }
        when {
            item.fileId != null || gated -> Unit
            lost -> {
                a.copies -= item.key
                a.downloads -= item.key
                Sync.nudge(this, settleS = 0)
            }
            copy != null -> if (code == "bad_media") {
                // A copy that isn't playable media: drop it, so the next sync fetches it again.
                a.copies -= item.key
                a.downloads -= item.key
                scope.launch(writer) {
                    MediaCache.remove(this@PlaybackService, copy.cacheKey, copy.hls)
                    store.db.deleteDownload(entryId, item.key)
                }
            }
            // a listed url's stream, or a Spotify track the account can't play (`unplayable`, design 26c §5.8); only
            // the record goes to the writer - the move-on below stays synchronous on the main thread (§5.10: the
            // web player reads the seekTo/prepare/play made inside its Error("unplayable") as its own move-on)
            recordsItemError(a.entry, hasUrl = item.url != null) ->
                scope.launch(writer) { ItemErrors.record(this@PlaybackService, entryId, item.key, code) }
        }
        // Spotify's offline isn't the item's (its gate is the network, §5.10): always "Kan ikke spilles" - its web
        // player never reports `gated` (that is the phone's own player's streaming gate, design 30 §1.6)
        val offline = gated || lost ||
            !isSpotify(a.entry) && copy == null && item.fileId == null && !streamAllowed(netCaps(this@PlaybackService), store.streamMobileData)
        PlayerHub.mutableMessages.tryEmit(failureMessage(offline, noNetwork))
        renderer.saveNow()
        moveOnAfterError(a, index)
    }

    /** `onError`'s move-on past the failed item [index] of [a]: the next playable, the next run, or paused here. */
    private fun moveOnAfterError(a: Active, index: Int) {
        if (a.failRunFrom == null) a.failRunFrom = index // the run's first failure: its lap ends back here
        val m = mixOf(a)
        if (m != null && m.failRunFrom == null) m.failRunFrom = mixIndexNow(m, a)
        val nextIndex = moveOnFrom(a, index)
        if (nextIndex != null) {
            renderer.seekTo(nextIndex, startPos(a, nextIndex))
            renderer.prepare()
            renderer.play()
        } else if (m != null) {
            // design r12 §3.4: past the run's last item - paused here (the web player's move-on without a step: nothing
            // sent), then the next run, launched (it attaches another renderer)
            mixPastRun(a, m, play = true)
        } else {
            // Nothing after it can play now: stay here, paused (a tap on play tries again).
            renderer.pause()
        }
    }

    /**
     * The source of [item] changed under its partial (design 30 §1.6): its row goes (the bytes become
     * orphans, swept once the player lets go), and it is replaced in place by a plain http source
     * (`ItemTag.uncached`) at the position it failed at, the play state as it was; no item error.
     */
    private fun playOnUncached(a: Active, index: Int, item: PlayItem) {
        val pos = renderer.positionMs()
        val entryId = a.entry.id
        a.uncached += item.key
        scope.launch(writer) { store.db.deleteDownload(entryId, item.key) }
        // The queue loaded again, never `replaceItem` (qa-30-s3b-code H1): Media3's replaceMediaItem keeps the
        // media source whenever `canUpdateMediaItem` says yes - it compares the uri (and for progressive the
        // cache key, for HLS the stream keys), never the tag - so the item would stay on the cache-backed source
        // and trip the guard again. A load builds every source anew; the play state stays as it was.
        renderer.load(a.items.map { mediaItem(a, it) }, index, pos, playNow = false)
    }

    /** An item started: it leaves Nytt (21 §4.5), and on the phone it is played (design 30 §1.5). */
    private fun startedPlaying(a: Active, index: Int) {
        // design 151 (qa L4): a room on a row our list doesn't name - the index is only a place, that item wasn't heard
        if (renderer.offQueue) return
        val entryId = a.entry.id
        val key = a.items[index].key
        // `playedFromTray` as one statement: a read and a replace here would race the sync's tray
        // write and bring the row back (design 29 §1.6, QA M3).
        scope.launch(writer) {
            if (store.db.deleteNews(entryId, key) > 0) NewNotifier.update(this@PlaybackService, store.snapshot())
        }
        markPlayed(a, a.items[index])
    }

    /**
     * The phone's own player started [item] (design 30 §1.5): its row's `playedAt`, so outside the keep
     * set it stays as a played extra. Only an existing row - the sink made it for a stream, the job for a
     * copy - and never by the current depth (an item played at depth 0 has its row pruned anyway); never a
     * Storytel book (never streamed, never an extra) or an own file, never on a Sonos room (nothing passes
     * through the phone's cache). Also when it really plays ([onIsPlayingChanged]): a stream's sink makes
     * its row only at its first open, after the start.
     */
    private fun markPlayed(a: Active, item: PlayItem) {
        if (renderer.kind != RendererKind.LOCAL || item.fileId != null || a.entry.source == Source.STORYTEL) return
        val entryId = a.entry.id
        val now = System.currentTimeMillis()
        scope.launch(writer) { store.db.markPlayed(entryId, item.key, now) }
    }

    private fun markDone(a: Active, item: PlayItem) {
        val rec = finished(a.durations[item.key], item.durationMs) ?: return
        a.positions[item.key] = rec
        val entryKey = a.entry.key
        scope.launch(writer) { store.db.upsertPosition(PositionRow(entryKey, item.key, rec.posMs, rec.done, System.currentTimeMillis())) }
    }

    /** The queue played to its end (vibb `clear_state`): the last item is done, the bookmark and the
     * partial positions go, the done marks stay. A scoped queue (an r8 row's) clears only its own items' partial
     * positions (design r8 §1.1): a half-heard episode outside it keeps its place. A favourites run's end is no queue's
     * end (design r12 §3.4): its last item is done and the next run starts ([runEnded]) - nothing is cleared. */
    private fun queueEnded() {
        val ran = active
        val m = mixOf(ran)
        if (ran != null && m != null) {
            ran.items.getOrNull(renderer.currentIndex())?.takeIf { keepsDuration(ran.entry, it.key) }?.let { markDone(ran, it) }
            // a room at a run's last item sends Stop and Ended with "Til slutten" still on: that is its item-end pause
            val held = sleepAtEnd
            if (held) {
                // the renderer's own "Til slutten" disarmed first (design r12 §3.4, qa-r12-music-code Q-2): a room keeps
                // its hold and its ramp armed past its Stop, and would stop the next run's first item again
                renderer.pauseAtItemEnd(null)
                sleepAtEndReached()
            }
            runEnded(ran, m, held)
            return
        }
        endSleepAtEnd(SleepEvent.QUEUE_ENDED)
        val a = active ?: return
        // a Spotify context's item is never done (design 26c §5.9): its end drops its place and its live track only
        a.items.getOrNull(renderer.currentIndex())?.takeIf { keepsDuration(a.entry, it.key) }?.let { markDone(a, it) }
        active = null
        mix = null
        lastIndex = -1
        Resumable.set(this, false)
        val entryKey = a.entry.key
        val context = isSpotifyContext(a.entry)
        val held = a.favourites?.let { a.items.map { it.key } }
        scope.launch(writer) {
            store.db.deleteBookmark(entryKey)
            if (held == null) store.db.clearPartialPositions(entryKey) else store.db.clearPartialPositionsOf(entryKey, held)
            store.db.clearNowPlaying()
            if (context) store.recordSpotifyContext(entryKey, null)
        }
        renderer.clear()
        publish()
    }

    private fun markFault() {
        val now = SystemClock.elapsedRealtime()
        if (faultAt == null) {
            faultAt = now
            faultKey = active?.items?.getOrNull(renderer.currentIndex())?.key
        }
        faults.addLast(now)
        while (faults.size > 10) faults.removeFirst()
    }

    private fun clearFault() {
        faultAt = null
        faultKey = null
    }

    /** Back up a beat after an outage (vibb's resume overlap): only on the item that was
     * interrupted, never after a tap that started something else. */
    private fun applyOverlap() {
        val at = faultAt ?: return
        val key = faultKey
        clearFault()
        val a = active ?: return
        if (a.items.getOrNull(renderer.currentIndex())?.key != key) return
        val now = SystemClock.elapsedRealtime()
        val overlap = resumeOverlapMs(music = !a.entry.resume, goneMs = now - at, recentFaults = faults.count { now - it < 60_000 })
        if (overlap > 0) renderer.seekTo(overlapStart(renderer.positionMs(), overlap))
    }

    /**
     * The bookmark (and the stored queue) on item [index] at its start, its own position untouched. A favourites run
     * moves no bookmark (design r12 §3.2): only its stored queue.
     */
    private fun saveBookmark(a: Active, index: Int) {
        val item = a.items.getOrNull(index) ?: return
        val now = System.currentTimeMillis()
        val mark = BookmarkRow(a.entry.key, item.key, 0, now).takeIf { a.mix == null }
        val queue = NowPlayingRow(0, a.entry.id, a.items.joinToString("\n") { it.key }, index, 0, a.durations[item.key] ?: item.durationMs, a.shuffled, now, a.storedScope(), a.storedMix())
        Resumable.set(this, true)
        scope.launch(writer) {
            mark?.let { store.db.upsertBookmark(it) }
            store.db.upsertNowPlaying(queue)
        }
    }

    private var sentNowPlaying: Triple<Long?, String?, Boolean>? = null

    /**
     * What plays, to the launcher (21 §4.6 `setNowPlaying`: Home and the lock, never the server):
     * on play/pause and item change, null at a queue's end; with [refresh] (the 15 s position save
     * while playing) the position again. Art at most 64 KB.
     */
    private fun reportNowPlaying(forcePaused: Boolean = false, refresh: Boolean = false) {
        val a = active
        val item = a?.items?.getOrNull(renderer.currentIndex())
        // the same predicate as the play button (§3.3): on Sonos grouped away, taken over or stale is not playing
        val playing = !forcePaused && renderer.showsPlaying
        // a Spotify context's item carries its live track's title (design 26c §5.9: the web player swaps it in place)
        val live = if (a != null && isSpotifyContext(a.entry)) renderer.itemAt(renderer.currentIndex())?.mediaMetadata?.title?.toString() else null
        val title = live ?: item?.title
        val key = Triple(a?.entry?.id, item?.key?.let { "$it\n$title" }, playing)
        if (key == sentNowPlaying && !refresh) return
        sentNowPlaying = key
        if (a == null || item == null) {
            LiveBridge.setNowPlaying(null)
            return
        }
        // The item's own picture once its copy is on the phone, else the entry's cover (artOrCover):
        // every report looks again, so Home's card and the lock's tile get a late picture (design 27).
        val art = artFile(a, item)
            ?.takeIf { it.isFile && it.length() <= 64 * 1024 }?.let { runCatching { it.readBytes() }.getOrNull() }
        LiveBridge.setNowPlaying(
            Bundle().apply {
                putString(NowPlayingKeys.ENTRY, a.entry.name)
                putString(NowPlayingKeys.ITEM, title)
                putLong(NowPlayingKeys.POSITION_MS, renderer.positionMs())
                putLong(NowPlayingKeys.DURATION_MS, renderer.durationMs() ?: a.durations[item.key] ?: item.durationMs ?: 0)
                putBoolean(NowPlayingKeys.PLAYING, playing)
                art?.let { putByteArray(NowPlayingKeys.ART, it) }
                // design 50 §1.1: the lock tile's pair is the player's decision, never the kind
                putString(NowPlayingKeys.CONTROLS, nowPlayingControls(a.entry))
            },
        )
    }

    private fun publish() {
        updateHeld()
        reportNowPlaying()
        val a = active
        val outputs = outputs()
        val chosen = outputs.firstOrNull { it.key == chosenOutput }
        val routed = outputs.firstOrNull { it.kind == OutputKind.BLUETOOTH || it.kind == OutputKind.WIRED }
        // the web player's sound is Android's to route (design 26c §5.6): the sheet ticks where it really goes (2026-11-20)
        val output = renderer.room
            ?: if (renderer === spotify) webPlayerOutput(chosen, routed) else chosen ?: routed ?: Output.PHONE
        // design 53 §2.7, §2.12: the room's grouping state (none while the phone renders)
        val sonos = renderer as? SonosRenderer
        val now = SystemClock.elapsedRealtime()
        if (sonos == null) {
            groupPending.clear()
            groupFailed.clear()
        }
        groupPending.values.removeAll { now >= it.until }
        groupFailed.values.removeAll { now >= it }
        // design r12 §3.7: a favourites queue - entryId, keys and index stay the run's (the claims, the art, a tile's line)
        val m = mixOf(a)
        PlayerHub.mutableState.value = PlayerHub.State(
            live = a != null && renderer.itemCount() > 0,
            entryId = a?.entry?.id,
            keys = a?.items?.map { it.key }.orEmpty(),
            index = renderer.currentIndex(),
            shuffled = a?.shuffled ?: false,
            repeat = a?.repeat ?: Repeat.OFF,
            favouritesQueue = m?.items,
            favouritesIndex = if (m != null && a != null) mixIndexNow(m, a) else 0,
            favouritesShuffled = m?.shuffled ?: false,
            favouritesRepeat = m?.repeat ?: Repeat.OFF,
            playing = renderer.showsPlaying,
            durationMs = renderer.durationMs() ?: a?.items?.getOrNull(renderer.currentIndex())?.durationMs,
            sleepEndsAt = sleepEndsAt,
            sleepMinutes = sleepMinutes,
            sleepAtEnd = sleepAtEnd,
            outputs = outputs,
            output = output,
            webPlayer = renderer === spotify,
            rendererState = renderer.rendererState,
            // a room taking our play, or the web player's start on the phone (qa-music-r13-code Q-3)
            connecting = sonos?.controller?.connecting(now) == true || (renderer === spotify && spotify?.starting == true),
            // only the rooms the parent allows (design 26a §5.5): a group by its coordinator - and our own row with the
            // rooms the kids grouped into it by hand (design 53 §2.8, Q4); only the current Wi-Fi's household (2026-11-21)
            rooms = allowedRooms(home.rooms.state.value.forSheet(), roomScope, sonos?.uid, sonos?.accepted.orEmpty()),
            waiting = waitingMoves.get() > 0,
            roomLive = sonos?.controller?.liveSession(now) == true,
            groupPending = groupPending.keys.toSet(),
            groupFailed = groupFailed.keys.toSet(),
            roomVolumes = sonos?.controller?.roomVolumes().orEmpty(),
            groupVolume = sonos?.controller?.groupVolume(),
        )
        groupExpiry(now)
    }

    // --- grouping in "Spill av på" (design 53 §2.6-§2.12) ---

    /** A "+" (a row's uid; done when it shows in our group) or "−" (a member's; done when it no longer does) that went out. */
    private class GroupWait(val join: Boolean, val until: Long)

    private val groupPending = mutableMapOf<String, GroupWait>()

    /** A verb that got no answer: its row or member (uid -> until), "Fikk ikke kontakt med X - er den på?". */
    private val groupFailed = mutableMapOf<String, Long>()
    private var groupExpiryAt: Long? = null

    /** The next pending or failure mark to run out republishes the sheet then (one posted look at a time). */
    private fun groupExpiry(now: Long) {
        val next = (groupPending.values.map { it.until } + groupFailed.values).minOrNull() ?: return
        if (groupExpiryAt?.let { it <= next } == true) return
        groupExpiryAt = next
        handler.postDelayed({
            groupExpiryAt = null
            publish()
        }, (next - now).coerceAtLeast(0) + 1)
    }

    /** The topology shows a verb's effect: its Spinner goes (design 53 §2.7). */
    private fun groupSettled(view: RoomsView) {
        val sonos = renderer as? SonosRenderer ?: return
        val ours = roomMembers(view.rooms, sonos.uid)
        groupPending.entries.removeAll { (uid, w) -> if (w.join) uid in ours else uid !in ours || ours.size < 2 }
    }

    /**
     * [Commands.GROUPING] (design 53 §2.6, §2.12): beside the switch lock, once the renderer is settled; each checks its
     * own gates now and again in its job. Answered at once, as every custom command - pending and failed are published state.
     */
    private fun grouping(action: String, args: Bundle): ListenableFuture<SessionResult> {
        scope.launch {
            rendererReady.await()
            groupCommand(action, args)
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    /** ROOM_JOIN, ROOM_LEAVE, ROOM_VOLUME (design 53 §2.7, §2.12): only while a room renders. */
    private fun groupCommand(action: String, args: Bundle) {
        val sonos = renderer as? SonosRenderer ?: return
        val uid = args.getString(Commands.ARG_OUTPUT) ?: return
        when (action) {
            Commands.ROOM_JOIN -> roomJoin(sonos, uid)
            Commands.ROOM_LEAVE -> roomLeave(sonos, uid)
            Commands.ROOM_VOLUME -> {
                val volume = args.getInt(Commands.ARG_VOLUME)
                if (args.getBoolean(Commands.ARG_GROUP)) sonos.controller.setGroupVolume(volume, args.getLong(Commands.ARG_DRAG)) else sonos.controller.setRoomVolume(uid, volume)
            }
        }
        publish()
    }

    /**
     * "+" (design 53 §2.7): every room of the row [row] joins our coordinator - a play: `playAllowed` (the command's gate,
     * again here and before each room), the scope (every member of the row allowed - the app's own join never adds a
     * room outside it), the offered rule, and never a row that holds our uid. The job runs beside the switch lock and off
     * our actor ([GroupVerbs]); it captures our coordinator and the controller's generation and asks them again, with
     * the gates, before each room: a follow, a switch, a new play or a release ends it with the rest unsent (N2).
     */
    private fun roomJoin(sonos: SonosRenderer, row: String) {
        val c = sonos.controller
        // a row of the sheet: the current Wi-Fi's household only (2026-11-21)
        val view = home.rooms.state.value.forSheet()
        val ours = c.uid
        val now = SystemClock.elapsedRealtime()
        val target = view.rooms.firstOrNull { it.uid == row }
        if (target == null || !joinOffered(view, ours, c.liveSession(now), roomScope, row) || !playAllowed(suspendedNow())) {
            SonosHome.log("sonos: a join of $row refused - not offered, not allowed or already ours")
            return
        }
        val gen = c.generationNow
        val still: suspend () -> Boolean = {
            withContext(Dispatchers.Main) {
                renderer === sonos && !c.closed && c.uid == ours && c.generationNow == gen && playAllowed(suspendedNow()) &&
                    c.liveSession(SystemClock.elapsedRealtime())
            }
        }
        val cap = Bridge.config(this).volumeCapPct
        groupFailed.remove(row)
        groupPending[row] = GroupWait(join = true, until = now + GROUP_PENDING_MS)
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                home.verbs.join(ours, target.members, cap, still, joining = { u -> withContext(Dispatchers.Main) { c.joining(u) } })
            }
            c.joinDone(target.members)
            if (out.failed.isNotEmpty() || out.stopped) groupPending.remove(row)
            if (out.failed.isNotEmpty()) groupFailed[row] = SystemClock.elapsedRealtime() + GROUP_FAILED_MS
            publish()
            withContext(Dispatchers.IO) { home.rooms.refreshQuietly() }
        }
    }

    /**
     * "−" (design 53 §2.7): [member] leaves our group - only a member as the topology has it now, of a group of two or
     * more (a "−" never leaves nothing playing: Q2), while grouping is offered. Our own coordinator in our actor (it
     * orders against our plays; the follow takes the stream to the first remaining member), any other on [GroupVerbs].
     */
    private fun roomLeave(sonos: SonosRenderer, member: String) {
        val c = sonos.controller
        val view = home.rooms.state.value
        val members = roomMembers(view.rooms, c.uid)
        if (!leaveOffered(view, c.uid, c.liveSession(SystemClock.elapsedRealtime()), member)) {
            SonosHome.log("sonos: a leave of $member refused - not a member of our group now")
            return
        }
        groupFailed.remove(member)
        groupPending[member] = GroupWait(join = false, until = SystemClock.elapsedRealtime() + GROUP_PENDING_MS)
        val done = { ok: Boolean ->
            if (!ok) {
                groupPending.remove(member)
                groupFailed[member] = SystemClock.elapsedRealtime() + GROUP_FAILED_MS
            }
            publish()
            scope.launch(Dispatchers.IO) { home.rooms.refreshQuietly() }
            Unit
        }
        if (member == c.uid) {
            if (!c.leaveGroup(members.firstOrNull { it != member }, done)) {
                // refused (the session ended meanwhile): nothing was sent - no no-contact line (qa-53b-code 11)
                SonosHome.log("sonos: a leave of our coordinator refused - no session of ours")
                groupPending.remove(member)
                publish()
            }
        } else {
            scope.launch { done(withContext(Dispatchers.IO) { home.verbs.leave(member) }) }
        }
    }

    /**
     * The held set from the player's timeline (design 30 §1.6): on the phone the current item and the next
     * one ExoPlayer would play; nothing on a Sonos room or with nothing loaded. Main thread, at every
     * [publish] (every item and timeline change goes through it) and after a load ([loaded]: the new queue's
     * claims end). An item that leaves the set is settled on IO, never on [writer] (§1.5); a settled one
     * is on the phone at once, in this queue too.
     */
    private fun updateHeld(loaded: Boolean = false) {
        val a = active
        val held = if (a == null || renderer.kind != RendererKind.LOCAL || renderer.itemCount() == 0) {
            emptySet()
        } else {
            // The current item, the next, and with short items what ExoPlayer may have opened after it (L5).
            val current = renderer.currentIndex()
            val length = { i: Int -> a.items.getOrNull(i)?.let { a.durations[it.key] ?: it.durationMs } }
            val remaining = length(current)?.let { (it - renderer.positionMs()).coerceAtLeast(0) }
            heldItems(a.entry.id, a.items.map { it.key }, heldAhead(current, renderer.player.nextMediaItemIndex, a.items.size, remaining, length))
        }
        for (ref in PlayerHub.hold(held, loaded)) {
            scope.launch(Dispatchers.IO) {
                val done = CacheThrough.settle(this@PlaybackService, ref) ?: return@launch
                withContext(Dispatchers.Main) {
                    active?.takeIf { it.entry.id == ref.entryId }?.let { q ->
                        q.copies += ref.itemKey
                        q.downloads[ref.itemKey] = done
                    }
                }
            }
        }
    }

    /** [Commands.MOVES] accepted and not yet run (a command's end, a cancel too: invokeOnCompletion). */
    private val waitingMoves = AtomicInteger()

    private fun waitingMoves(delta: Int) {
        val waiting = waitingMoves.addAndGet(delta) > 0
        PlayerHub.mutableState.update { it.copy(waiting = waiting) }
    }

    // --- the renderer: the phone or a Sonos room (design 26a §4.6) ---

    /** A room's renderer; its holds on the service's locks are its own (qa-26a-step3b-code L4). */
    private fun sonosRenderer(uid: String, name: String?): SonosRenderer {
        val owner = Any()
        return SonosRenderer(
            this, home, store, scope, writer, { active }, uid, name,
            onArmedPlaying = { locks.hold(owner, it) },
            // design 53 §2.8 (Q4): a room the kids grouped into the session by hand never makes its plays refused
            roomAllowed = { uid, accepted -> sessionAllowed(roomScope, home.rooms.state.value.rooms, uid, accepted) },
            // M1: the session followed its stream to another coordinator - is that room allowed?
            onFollowed = { scope.launch { leaveIfNotAllowed() } },
        )
    }

    /** When the stored room was last looked at (elapsed; [lookAtRoom]). */
    private var lastRoomLook = Long.MIN_VALUE / 2

    /** Adopt at start ([lookAtRoom] under the switch lock). */
    private suspend fun adopt(choice: RendererChoice) = switching.withLock { lookAtRoom(choice) }

    /**
     * The look at the room renderer.json names (design 26a §4.7, vibb `_sonos_poller`'s
     * reconciliation): a destroyed service's stop finished first ([SonosTail]), then one classify of
     * the room in its actor ([SonosController.LIVE_BUDGET_MS]) and [roomVerdict]:
     * - our stream playing or paused -> adopted with zero transport commands: the stored entry's
     *   queue rebuilt ([adoptPlan]: the stored order and shuffle, the speaker-playable filter, the
     *   index by uri), the room the session's player; with no built uri stored yet, the speaker's own
     *   when it plays an item of the stored entry. Ours but its item gone from the library: one Stop
     *   (box off = music off) and the phone;
     * - a definite other answer (foreign, empty, stopped) -> renderer.json back to the phone;
     * - no answer (no Wi-Fi, unreachable, late) -> the phone renders, but the room stays recorded:
     *   the next start, the next play ([lookAgainBeforePlaying]) and the suspension look again
     *   (qa-26a-step3b-code M1: a transient never orphans a speaker playing our stream).
     * Nothing ever starts here; the bar comes back paused from the stored row unless the room plays on.
     */
    private suspend fun lookAtRoom(choice: RendererChoice) {
        SonosTail.join()
        lastRoomLook = SystemClock.elapsedRealtime()
        val uid = choice.uid ?: return
        // a room is looked at before the phone plays - its own player or Spotify's web player (design 26c §5.10)
        if (!renderer.kind.onPhone) return
        // the room's view (design 26b §5.6, QA H2): a Storytel book that isn't on the phone plays there too -
        // the phone's view would lose it, and the look would stop the kid's book (stopUnadopted)
        val (snap, rows) = load(remote = true)
        val entry = snap.entries.firstOrNull { it.id == choice.entryId }
        val order = entry?.let { snap.order(it) }.orEmpty()
        val ofEntry: (String) -> Boolean = { u -> entry != null && adoptIndex(entry, order, u) != null }
        val sonos = sonosRenderer(uid, choice.name)
        // design 54 §2.9 (R2, QA-2): a share link's look classifies with the persisted baseline and goes on with the stored
        // queue marker - never the live TrackURI, which would make it a one-track url session
        val marker = isQueueMarker(choice.uri)
        val share = shareBaselineOf(choice, entry, entry?.let { snap.visible(it).map { i -> i.key } }.orEmpty())
        // ours: the session goes on with the live TrackURI (vibb posts `snap.uri` to /adopt; design 26b §5.3) -
        // for a Storytel book the signed URL the speaker holds, which the stored marker only names
        val live = withTimeoutOrNull(ADOPT_MS) {
            sonos.probe(choice.uri.orEmpty(), share) { f -> if (ourLiveSession(choice, f, ofEntry)) (if (marker) choice.uri else f.uri?.takeIf { it.isNotEmpty() }) else null }
        }
        val verdict = roomVerdict(choice, live, ofEntry)
        // the item from the live track (design 54 §2.9); the session's uri is the marker
        val liveUri = live?.uri?.takeIf { verdict == RoomVerdict.OURS_LIVE }.orEmpty()
        val uri = if (marker && verdict == RoomVerdict.OURS_LIVE) choice.uri.orEmpty() else liveUri
        val queue = if (verdict == RoomVerdict.OURS_LIVE && entry != null) adoptedQueue(snap, rows, entry, liveUri, choice.itemKey) else null
        if (queue == null || live == null || !renderer.kind.onPhone) {
            if (verdict == RoomVerdict.OURS_LIVE) sonos.stopUnadopted()
            sonos.release()
            if (verdict == RoomVerdict.NO_ANSWER) {
                SonosHome.log("sonos: no answer from ${choice.name?.let(SonosHome::name) ?: uid} - the phone renders, the room stays recorded and is looked at again")
                return
            }
            SonosHome.log("sonos: no live session of ours on ${choice.name?.let(SonosHome::name) ?: uid} ($verdict) - the phone renders, nothing starts")
            withContext(writer) { home.write(RendererChoice.local(home.choice())) }
            return
        }
        val (a, index, mapped) = queue
        // renderer.json through storedUri on both branches (design 26b §5.3, QA M1): the stored built uri kept,
        // or with none stored yet the live one; a Storytel book's marker either way, never the signed URL
        val adopted = choice.adopted(a.entry, a.items[index].key, uri)
        if (adopted != choice) withContext(writer) { home.write(adopted) }
        attach(sonos)
        active = a
        applyModes(a)
        mix = a.mix
        lastIndex = index
        // design 53 §2.9: the adopt's baseline is the first fresh topology after it (the controller asks for it), nothing sent
        sonos.adopt(a.items.map { mediaItem(a, it) }, index, uri, live, mapped)
        publish()
        // a room the parent's scope no longer allows: adopted only to be bookmarked and stopped (§5.5)
        leaveDisallowedRoom()
    }

    /** The parent's room scope now, from the library (design 26a §5.5; null = every room). */
    private suspend fun allowedRoomsNow(): List<String>? = withContext(Dispatchers.IO) { store.library() }?.sonosRooms

    /** The household's rows as the speaker cache has them now (the groups: who sounds with whom). */
    private suspend fun roomsNow(): List<Room> = withContext(Dispatchers.IO) { SpeakerCache.rooms(home.cache.load()) }

    /**
     * Design 26a §5.5: a session on a room the parent's scope doesn't allow as the household is
     * grouped now (the sync applied a library that dropped it, adopt found our stream there, a
     * forbidden room was grouped into ours, the stream migrated to a forbidden coordinator) leaves it -
     * the hand-off (the live classify, the bookmark at that second, the ours-gated Stop) - and the phone
     * takes the queue, paused, as when a start fails. Nothing starts. Called under the switch lock.
     */
    private suspend fun leaveDisallowedRoom() {
        val sonos = renderer as? SonosRenderer ?: return
        // design 53 §2.8 (Q4): a room the kids grouped in by hand is respected, whatever the scope
        if (!mustLeaveRoom(sonos.uid, roomsNow(), allowedRoomsNow(), sonos.accepted)) return
        SonosHome.log("sonos: ${sonos.uid} isn't allowed on this phone (now) - bookmark, stop, the phone (paused)")
        PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.ROOM_NOT_ALLOWED)
        handOff(sonos)
        comeHome(sonos, play = false, quiet = true)
    }

    /**
     * The stored entry's queue on a room ([adoptPlan]) and the index of [uri] in it, and whether that item is mapped;
     * null when it can't be rebuilt. Design 54 R2 (QA-4): an ours Spotify queue track our list doesn't name is adopted at
     * [storedItem] (else the first) with the unmapped look - never stopped.
     */
    private suspend fun adoptedQueue(snap: Snapshot, rows: List<DownloadRow>, entry: Entry, uri: String, storedItem: String? = null): Triple<Active, Int, Boolean>? {
        val row = withContext(Dispatchers.IO) { store.db.nowPlaying() }?.takeIf { it.entryId == entry.id }
        val stored = row?.keys?.split('\n')?.filter { it.isNotEmpty() }
        val favourites = row?.scope()
        val plan = adoptPlan(entry, snap.order(entry), stored, row?.shuffled == true, uri, storedItem) ?: return null
        val a = activeFor(snap, rows, entry, plan.keys, plan.shuffled, RendererKind.SONOS, favourites) ?: return null
        if (a.items.map { it.key } != plan.keys) return null
        // design r12 §3.5: the stored row is a favourites run's - the queue comes back around it, in the room's view
        row?.let { snap.storedFavourites(it) }?.let { (storedMix, _) ->
            val current = MixRef(entry.key, plan.keys[plan.index])
            val restored = restoredMix(storedMix, current) { snap.holds(it) }?.takeIf { it.same }
            val m = if (restored != null) {
                mixQueueOf(snap, storedMix, restored.queue).also {
                    it.index = restored.index
                    it.run = segmentAt(it.items, restored.index, single = roomShareRef(entry, room = true))
                }
            } else {
                // only around the adopted item itself; else the room plays on as a favourites queue of that run alone -
                // still one, so no bookmark moves and its end clears nothing (qa-r12-music-code Q-4)
                val refs = plan.keys.map { MixRef(entry.key, it) }
                MixQueue(refs, refs, shuffled = false, repeat = Repeat.OFF).also {
                    it.index = plan.index
                    it.run = Run(entry.key, 0, plan.keys)
                }
            }
            a.mix = m
            a.repeat = runRepeat(m)
        }
        return Triple(a, plan.index, plan.mapped)
    }

    /**
     * A room still recorded after an unanswered look (M1): before the phone plays, one more look -
     * at most every [ROOM_LOOK_MS] - so Home's RESUME never starts the phone under our stream still
     * playing there (§4.7's trap). Nothing recorded: nothing to do.
     */
    private suspend fun lookAgainBeforePlaying() {
        if (!renderer.kind.onPhone || SystemClock.elapsedRealtime() - lastRoomLook < ROOM_LOOK_MS) return
        val choice = withContext(writer) { home.choice() }
        if (choice.sonos) lookAtRoom(choice)
    }

    /**
     * The launcher suspended the app (a time rule; design 26a §6.1), with the service up: on a room,
     * the hand-off with the park - one live classify (a stood-down session's too), the bookmark, and
     * for our stream playing or paused Stop and the speaker's own queue as its source - then the
     * phone, paused (renderer.json back to it). On the phone: the pause, as before.
     */
    private suspend fun suspendStop() {
        rendererReady.await()
        switching.withLock {
            // Design 26c §5.7 (QA L11): Spotify's page goes whatever the state - the bookmark with force, the pause,
            // the page destroyed - so no Connect device "Vibb" exists while the app is suspended
            spotify?.suspended()
            val sonos = renderer as? SonosRenderer
            if (sonos == null) {
                if (renderer !== spotify) renderer.pause()
                // a room still recorded after an unanswered look (M1): the standalone look, stop and park
                if (withContext(writer) { home.choice() }.sonos) SonosSuspension.standalone(this@PlaybackService)
                return@withLock
            }
            val parked = withTimeoutOrNull(HANDOFF_MS) { sonos.park() } ?: run {
                SonosHome.log("sonos: the suspension's stop took too long - Stop queued, the bookmark from the last poll")
                sonos.abandon()
                null
            }
            // design 54 §2.9 item 3 (R2): a park with no answer keeps the room recorded and is retried (sonos-park-retry)
            val noAnswer = parked == null || sonos.parkNoAnswer
            val choice = withContext(writer) { home.choice() }
            comeHome(sonos, play = false)
            if (noAnswer && choice.sonos) {
                withContext(writer) { home.write(choice) }
                SonosParkRetry.schedule(this@PlaybackService)
            }
        }
    }

    /** "Spill av på": a room is a switch to the speaker (gated as a play); the phone or a headset first comes home. */
    private suspend fun output(key: String) {
        val uid = Output.sonosUid(key)
        if (uid != null) return toRoom(uid)
        if (!renderer.kind.onPhone) toPhone(resume = null)
        setOutput(key)
    }

    /**
     * Phone -> room, or room -> room (`_renderer_to_sonos`, 1625-1667): the place first (the phone's
     * position flushed; the old room's live bookmark and its Stop), the speaker-playable queue (nothing
     * left: "Kan ikke spilles på Sonos", nothing changes), renderer.json before the first SOAP, the
     * session on the speaker, then the start at the saved place. With no queue the stored one comes
     * back first, as RESUME does (QA ambiguity 4). The room we're on is the same-tile rule. A "Favoritter"
     * queue keeps its scope (design r8 §1.2): a room gets every hearted book of a Storytel series.
     */
    private suspend fun toRoom(uid: String) {
        val old = renderer
        // The room we're on is the same-tile rule - first (design 53 §2.8, Q4): a room the kids grouped into it by hand
        // never makes a tap on our own row refused; the controller's belt (`sessionAllowed`) still gates its play.
        if (old is SonosRenderer && old.uid == uid) {
            old.play()
            publish()
            return
        }
        // The parent's room scope (design 26a §5.5): a room outside it is refused before anything moves.
        if (!groupAllowed(allowedRoomsNow(), roomsNow(), uid)) {
            SonosHome.log("sonos: $uid (or a room grouped with it) isn't allowed on this phone - refused")
            PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.ROOM_NOT_ALLOWED)
            publish()
            return
        }
        // 2026-11-21: a room of another household than this Wi-Fi's is refused as an unreachable one ("Kan ikke spilles
        // på Sonos") - before anything moves; the sheet looks again
        if (withContext(Dispatchers.IO) { home.rooms.elsewhere(uid) }) {
            SonosHome.log("sonos: $uid isn't in this Wi-Fi's household - refused")
            PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.CANT_PLAY_ON_SONOS)
            publish()
            scope.launch(Dispatchers.IO) { home.rooms.refresh() }
            return
        }
        val name = withContext(Dispatchers.IO) { home.label(uid) }
        val current = active?.takeIf { old.itemCount() > 0 }?.let { a0 -> a0.items.getOrNull(old.currentIndex())?.let { a0 to it } }
        if (old is SonosRenderer) handOff(old) else old.saveNow(force = true)
        // the room's view (design 26b §5.6, QA H2): every Storytel book, downloaded or not
        val (snap, rows) = load(remote = true)
        if (renderer !== old) return // changed under us (the switch lock makes this a belt)
        // design r12 §3.5: a favourites queue - the loaded one, else the stored one - goes on in the room's view
        val mixPlace = if (current != null) {
            val (a0, item) = current
            mixOf(a0)?.let { Triple(it, MixRef(a0.entry.key, item.key), resumeFrom(a0.positions[item.key])) }
        } else {
            withContext(Dispatchers.IO) { store.db.nowPlaying() }?.let { row ->
                snap.storedFavourites(row)?.let { (stored, cur) -> Triple(mixQueueOf(snap, stored, stored), cur, row.posMs) }
            }
        }
        if (mixPlace != null) return mixToRoom(old, uid, name, mixPlace, snap, rows)
        val place = if (current != null) {
            val (a0, item) = current
            if (a0.entry.source == Source.STORYTEL) {
                // the phone's queue holds only the downloaded books: the room re-plans over the series' remote
                // order at the current book and place (design 26b §5.6), or it would skip the others and end early
                Triple(a0.entry, homePlan(snap.order(a0.entry).map { it.key }, item.key, resumeFrom(a0.positions[item.key])), a0.favourites)
            } else {
                // by key: refreshArt may have replaced the items with copies meanwhile (a late picture,
                // `withItemArt`), and an object lookup would start item 0 (qa-26a-merge27-code L1)
                Triple(a0.entry, QueuePlan(a0.items.map { it.key }, a0.items.indexOfFirst { it.key == item.key }, resumeFrom(a0.positions[item.key])), a0.favourites)
            }
        } else {
            withContext(Dispatchers.IO) { store.db.nowPlaying() }?.let { row ->
                val entry = snap.entries.firstOrNull { it.id == row.entryId } ?: return@let null
                val stored = row.keys.split('\n').filter { it.isNotEmpty() }
                storedPlan(stored, row.index, row.posMs, snap.order(entry).map { it.key }.toSet()) { 0 }?.let { Triple(entry, it, row.scope()) }
            }
        }
        val queue = place?.let { (entry, plan, favourites) -> queueFor(snap, rows, entry, plan, shuffled = false, RendererKind.SONOS, favourites)?.let { entry to it } }
        if (place != null && queue == null) {
            // nothing a speaker can play: the phone stays (an old room is already stopped: back home, paused)
            if (old is SonosRenderer) comeHome(old, play = false)
            publish()
            return
        }
        withContext(writer) {
            val ramp = home.choice()
            home.write(
                RendererChoice(
                    RendererChoice.SONOS, uid, name, queue?.first?.id, queue?.second?.let { (a, p) -> a.items.getOrNull(p.startIndex)?.key },
                    volume = ramp.volume, volumeUid = ramp.volumeUid,
                ),
            )
        }
        if (renderer !== old) return
        attach(sonosRenderer(uid, name))
        // the phone's player stands down to IDLE: a paused Exo keeps its audio focus (§6.7)
        if (old is SonosRenderer) old.release() else local.standDown()
        if (queue == null) {
            active = null
            lastIndex = -1
        } else {
            val (a, p) = queue.second
            start(a, p)
        }
        publish()
    }

    /**
     * Phone -> room (or room -> room) with a favourites queue (design r12 §3.5): its refs a speaker can play, from the
     * playing item (or, an own file or a Spotify track playing, the next one the room holds); nothing left: "Kan ikke
     * spilles på Sonos" and nothing changes. renderer.json before the first SOAP, as [toRoom].
     */
    private suspend fun mixToRoom(old: Renderer, uid: String, name: String?, place: Triple<MixQueue, MixRef?, Long>, snap: Snapshot, rows: List<DownloadRow>) {
        val (m, current, posMs) = place
        val restored = restoredMix(m.all, current) { snap.holds(it) }
        if (restored == null) {
            PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.CANT_PLAY_ON_SONOS)
            if (old is SonosRenderer) comeHome(old, play = false)
            publish()
            return
        }
        val first = restored.queue[restored.index]
        if (m.all.size > restored.queue.size) SonosHome.log("sonos: favourites - ${m.all.size - restored.queue.size} of ${m.all.size} a speaker can't play left out")
        withContext(writer) {
            val ramp = home.choice()
            home.write(RendererChoice(RendererChoice.SONOS, uid, name, snap.entryByKey(first.entryKey)?.id, first.itemKey, volume = ramp.volume, volumeUid = ramp.volumeUid))
        }
        if (renderer !== old) return
        attach(sonosRenderer(uid, name))
        if (old is SonosRenderer) old.release() else local.standDown()
        if (!mixOnRenderer(m, current, posMs, snap, rows, play = true)) {
            active = null
            mix = null
            lastIndex = -1
        }
        publish()
    }

    /**
     * Room -> phone (`_renderer_to_box`, 1669-1708): the live classify, the bookmark and the Stop
     * (ours-gated), renderer.json back to the phone, the phone's player, and the queue on the phone
     * from that bookmark - playing on only if the speaker was PLAYING (a paused speaker comes home
     * paused, design 26a §9), or as [resume] says.
     */
    private suspend fun toPhone(resume: Boolean?) {
        val sonos = renderer as? SonosRenderer ?: return
        val wasPlaying = handOff(sonos)
        // the switch is the kid's own tap; still nothing starts while the app is suspended
        comeHome(sonos, (resume ?: wasPlaying) && playAllowed(suspendedNow()))
    }

    /**
     * The phone takes over from [sonos] (the switch home, a lost start, the suspension, the room scope):
     * the queue on the phone from the hand-off's bookmark, playing on only with [play]. A Storytel book
     * that isn't on the phone (heard on the room) starts nothing: the phone stays paused with "Ikke lastet
     * ned" - never another book from 0 (design 26b §5.6, §9; [quiet] when the caller already said why).
     */
    private suspend fun comeHome(sonos: SonosRenderer, play: Boolean, quiet: Boolean = false) {
        if (renderer !== sonos) {
            // another switch already moved on: this room is only to be let go (M2)
            sonos.release()
            return
        }
        val a0 = active?.takeIf { sonos.itemCount() > 0 }
        val item = a0?.items?.getOrNull(sonos.currentIndex())
        val m0 = mixOf(a0)
        withContext(writer) { home.write(RendererChoice.local(home.choice())) }
        if (renderer !== sonos) return
        attach(local)
        sonos.release()
        active = null
        lastIndex = -1
        if (a0 == null || item == null) {
            publish()
            return
        }
        // the phone's view (design 26b §5.6): it is the phone
        val (snap, rows) = load(remote = false)
        if (renderer !== local) return
        if (m0 != null) {
            // design r12 §3.5: the favourites queue in the phone's view (own files and Spotify back in) from the room's
            // item - a book heard on the room and not on the phone: the next favourite, "Ikke lastet ned" once (a
            // favourites queue has no series to wait for)
            val ref = MixRef(a0.entry.key, item.key)
            if (!snap.holds(ref) && !quiet) PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
            if (!mixOnRenderer(m0, ref, resumeFrom(a0.positions[item.key]), snap, rows, play)) {
                mix = null
                publish()
            }
            return
        }
        val order = snap.order(a0.entry).map { it.key }
        if (a0.entry.source == Source.STORYTEL && item.key !in order) {
            if (!quiet) PlayerHub.mutableMessages.tryEmit(PlayerHub.Message.NOT_DOWNLOADED)
            publish()
            return
        }
        val plan = homePlan(order, item.key, resumeFrom(a0.positions[item.key]))
        // the phone's renderer for the entry (design 26c §5.10): start attaches it - a Spotify entry that played on the
        // room as a share link (design 54 §2.10) comes home to the web player at its item and place, else the phone's own
        val a = activeFor(snap, rows, a0.entry, plan.keys, shuffled = false, phoneRendererFor(a0.entry), a0.favourites, plan.startIndex)
        if (a == null) {
            publish()
            return
        }
        start(a, plan, play = play)
    }

    /**
     * The hand-off within [HANDOFF_MS]; past it (the actor busy with a hushed play or the ramp) the
     * last bookmark and an ours-gated Stop queued behind the busy actor, which the release drains (M1).
     */
    private suspend fun handOff(sonos: SonosRenderer): Boolean =
        withTimeoutOrNull(HANDOFF_MS) { sonos.handOff() } ?: run {
            SonosHome.log("sonos: the hand-off took too long - Stop queued, the bookmark from the last poll")
            sonos.abandon()
            false
        }

    /**
     * A start on the speaker failed (§4.2): back to the phone, paused, and one topology refresh for the sheet. [askAdult]
     * (design 54 §2.13): the speaker refused a share link - "Kan ikke spilles på Sonos – spør en voksen". [noContact]
     * (design 152 §6, AM-122): the room didn't answer - "Fikk ikke kontakt med <rom> - er den på?" with its name.
     */
    private suspend fun lost(askAdult: Boolean, noContact: String?) = switching.withLock {
        val sonos = renderer as? SonosRenderer ?: return@withLock
        PlayerHub.mutableMessages.tryEmit(
            when {
                askAdult -> PlayerHub.Message.SONOS_ASK_ADULT
                noContact != null -> PlayerHub.Message.RoomNoContact(noContact)
                else -> PlayerHub.Message.CANT_PLAY_ON_SONOS
            },
        )
        // anything of ours still on the speaker (a superseded play that landed) is stopped, ours-gated
        handOff(sonos)
        comeHome(sonos, play = false, quiet = true)
        withContext(Dispatchers.IO) { home.rooms.refresh() }
    }

    internal companion object {
        /**
         * The hand-off is a 1.5 s classify, a bookmark and a Stop (2 s connect + 5 s read at worst), but it
         * queues behind what the actor holds: a hushed play's settled seek (up to 8 s), the 3 s ramp, a
         * poll - and since design 26b a Storytel play's mint (up to 10 s, `SonosController.MINT_BUDGET_MS`)
         * before its hushed play: 15 s -> 25 s (§5.1). Past this the switch goes on and the Stop stays
         * queued (`abandon`). The suspension receiver's `goAsync` budget (`MusicApp.SUSPEND_BUDGET_MS`, 9 s)
         * is shorter (design 26b §13 M6): with the service up the receiver finishes at 9 s and the
         * service's own `suspendStop` runs on in its scope (26a's path) - and a play queued before the
         * suspension never sounds after it, because its job's token (`playAllowed`, the generation, the
         * renderer's `closed`) is checked again after the mint, before `SetAVTransportURI`.
         * `SonosTail.MAX_MS` and `logic/Switch.kt`'s `SWITCH_WAIT_MAX_MS` move with it.
         */
        const val HANDOFF_MS = 25_000L

        /** Adopt's look at start: the Wi-Fi wait, the 1.5 s classify and the actor's start, with room. */
        const val ADOPT_MS = 4_000L

        /** A recorded room is looked at again before a play at most this often (the cabin case: no speaker answers). */
        const val ROOM_LOOK_MS = 15_000L

        /**
         * How often the household's groups are read while a session plays under a limited room scope (§5.5, M1) - and,
         * since design 53 §2.8, whatever the scope while the room's event socket isn't healthy (the group watch).
         */
        const val SCOPE_WATCH_MS = 60_000L

        /** Design 53 §2.7: a "+" or "−" shows its Spinner until the topology shows it or this passes. */
        const val GROUP_PENDING_MS = 8_000L

        /** ... and a verb that got no answer its no-contact line until the next tap on it or this passes. */
        const val GROUP_FAILED_MS = 30_000L

        /** The web player's debug log (design 26c §7.1; a debug build only). */
        const val SPOTIFY_LOG_TAG = "VibbSpotify"

        /** Media3's notification id and channel: the media button's hold puts its placeholder there (compat-fix-1). */
        const val MEDIA_NOTIFICATION_ID = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
        const val MEDIA_CHANNEL_ID = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID

        /** The media button hold's one log line: a foreground start Android refused for another reason than the
         * background (a broken manifest, a wrong type - QA L3). */
        const val TAG = "VibbPlayback"

        /** Marks the hold's placeholder, so the hold knows it from Media3's notification. */
        const val EXTRA_HOLD_PLACEHOLDER = "me.vibb.music.HOLD_PLACEHOLDER"
    }
}
