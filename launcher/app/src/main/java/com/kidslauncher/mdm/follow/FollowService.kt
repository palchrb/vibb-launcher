package com.kidslauncher.mdm.follow

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.kidslauncher.mdm.FOLLOW_NOTIFICATION_ID
import com.kidslauncher.mdm.NOTIFICATION_CHANNEL_FOLLOW
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.createFollowChannel
import com.kidslauncher.mdm.places.WifiPlaces
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.server.LocateCommands
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.ui.ClockFormat
import com.kidslauncher.mdm.zones.StreamSpan
import com.kidslauncher.mdm.zones.ZoneSeries
import com.kidslauncher.mdm.zones.ZoneWatch
import com.kidslauncher.mdm.zones.toQueued
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

private const val LOG_TAG = "FollowService"
private const val EXTRA_ID = "session"
private const val EXTRA_LEFT_MS = "left_ms"
private const val ACTION_END = "com.kidslauncher.mdm.action.FOLLOW_END"
private const val ACTION_SEARCH = "com.kidslauncher.mdm.action.FOLLOW_SEARCH"

/** The session's end alarm and its no-fix alarm; not the other alarms' 7-13, the torch's 41, 59 or 116. */
private const val END_REQUEST_CODE = 42
private const val SEARCH_REQUEST_CODE = 43

/** A `searching` batch's wake lock: the call's 20 s and a little. */
private const val POST_WAKELOCK_MS = 25_000L

/** The no-fix alarm's receiver holds the CPU this long, until the handler has taken the search lock. */
private const val ALARM_WAKELOCK_MS = 10_000L

/**
 * Design 167 §6, D5-D10, D15: Følg's location foreground service (type `location`), started and stopped only by
 * [FollowSessions.apply] (the sync, the anchor's start) - never from a boot receiver. Fixes every 15 s from the fused
 * provider when present and on, else GPS; their callbacks drive the 30 s batches (a wake lock per drain, none for the
 * session). After 45 s without a fix a no-fix alarm (re-armed at every fix) takes a wake lock timed to the end, and an
 * empty `searching` batch goes every 30 s until the next fix releases it (code QA L1: a handler's delay alone doesn't
 * wake the CPU). Ends by its own exact alarm and by the callbacks' own check, on elapsed realtime (D2); by an `over`
 * answer for the running session (an earlier session's `over` never ends it, H1); or when the sync stops it. A stop
 * while a `startForegroundService` awaits its `onStartCommand` is left to that start, which decides from the current
 * state (M1). All its state lives on its own handler thread, the teardown too (M3). Its notification is the kid's calm
 * notice "Deler posisjon til 14:30". The stream is one of our own to the zone watch ([WifiPlaces.followOpened]), and no
 * moving series runs beside it. Location, switched on (or taken over, M2) by the service, goes back off after
 * ([FollowSessions.restoreLocation], the marker in between).
 */
class FollowService : Service() {
    companion object {
        @Volatile
        private var running: FollowService? = null

        /** The session the sync wants now (`null`: none) - what a queued start decides from (M1). */
        @Volatile
        private var wanted: Long? = null

        /** `startForegroundService` calls whose `onStartCommand` hasn't run yet ([followStopsNow]). */
        private val startsPending = AtomicInteger()

        private fun intent(context: Context, id: Long, leftMs: Long) =
            Intent(context, FollowService::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_LEFT_MS, leftMs)

        /** Starts (or switches to) session [id] with [leftMs] left. A refused start is logged; the next sync tries
         * again once. */
        fun start(context: Context, id: Long, leftMs: Long) {
            wanted = id
            startsPending.incrementAndGet()
            try {
                context.startForegroundService(intent(context.applicationContext, id, leftMs))
            } catch (e: Exception) {
                startsPending.decrementAndGet()
                Log.w(LOG_TAG, "The service wasn't started: ${e.javaClass.simpleName}")
            }
        }

        /** The running session's time left again (D2: read once per apply; the end never moves past the cap). */
        fun update(context: Context, id: Long, leftMs: Long) {
            running?.let { service -> service.handler.post { service.newEnd(id, leftMs) } }
        }

        /** No session wanted: stopped now, or - with a start pending - by that start (M1). */
        fun stop(context: Context) {
            wanted = null
            if (!followStopsNow(startsPending.get())) {
                Log.i(LOG_TAG, "Stop left to the pending start")
                return
            }
            try {
                context.stopService(Intent(context.applicationContext, FollowService::class.java))
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The service wasn't stopped: ${e.javaClass.simpleName}")
            }
        }

        /** The end alarm ([FollowEndReceiver]). */
        internal fun onEndAlarm() {
            running?.let { service -> service.handler.post { service.checkEnd() } }
        }

        /** The no-fix alarm (L1): the CPU held until the handler has the search lock. */
        internal fun onSearchAlarm() {
            val service = running ?: return
            service.wakeLock("kidslauncher:follow_alarm", ALARM_WAKELOCK_MS)
            service.handler.post { service.onSearchAlarmNow() }
        }
    }

    private val thread = HandlerThread("follow").apply { start() }
    internal val handler = Handler(thread.looper)
    private val posts = Executors.newSingleThreadExecutor()

    /** Set first in [onDestroy] (main thread); every path on the handler and the executor checks it (M3). */
    @Volatile
    private var destroyed = false

    // The session's state: read and written on the handler thread only.
    private var sessionId: Long? = null
    private var startedElapsedMs = 0L
    private var endElapsedMs = 0L
    private var lastFixElapsedMs: Long? = null
    private var lastBatchElapsedMs: Long? = null
    private var lastLocationRetryMs: Long? = null
    private var span: StreamSpan? = null
    private var listening = false
    /** When the current request went in, and since when the service waits for a provider (gate H1). */
    private var registeredElapsedMs = 0L
    private var waitingSince: Long? = null
    private val providerPoll = Runnable { listenWhenReady() }
    private var searchLock: PowerManager.WakeLock? = null

    private val listener = LocationListener { location -> onFix(location) }
    private val tick = object : Runnable {
        override fun run() {
            onTick()
            if (sessionId != null) handler.postDelayed(this, FOLLOW_BATCH_EVERY_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(EXTRA_ID, -1L) ?: -1L
        val left = intent?.getLongExtra(EXTRA_LEFT_MS, 0L) ?: 0L
        // A location permission must be held at startForeground with the location type (Android 14): the grants first.
        grantLocation()
        val answered = try {
            startForeground(
                FOLLOW_NOTIFICATION_ID,
                notice(System.currentTimeMillis() + left.coerceIn(0L, FOLLOW_CAP_MS)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
            true
        } catch (e: Exception) {
            // §8: logged, no retry loop; the next sync tries once more.
            Log.w(LOG_TAG, "startForeground refused: ${e.javaClass.simpleName}")
            false
        }
        if (intent != null) startsPending.updateAndGet { (it - 1).coerceAtLeast(0) }
        running = this
        val runs = answered && followStartRuns(wanted?.takeIf { it == id }, left, FollowSessions.ended(this))
        when {
            runs -> handler.post { begin(id, left) }
            // A newer start is queued: it decides.
            answered && wanted != null && wanted != id -> {}
            else -> handler.post { stopIfIdle("not wanted") }
        }
        return START_NOT_STICKY
    }

    private fun begin(id: Long, leftMs: Long) {
        if (destroyed) return
        if (sessionId == id) {
            newEnd(id, leftMs)
            return
        }
        if (sessionId != null) endSession()
        val now = SystemClock.elapsedRealtime()
        sessionId = id
        FollowSessions.runningId = id
        startedElapsedMs = now
        endElapsedMs = followEndElapsed(now, now, leftMs)
        lastFixElapsedMs = null
        lastBatchElapsedMs = null
        Log.i(LOG_TAG, "Følg started: session $id, ${(endElapsedMs - now) / 60_000} min")
        // D15: no moving series beside the session.
        ZoneSeries.stop(this)
        // M2: Location already on with nothing else needing it (another owner left it to the session): taken over.
        if (followAdoptsLocation(QuickControls.isLocationEnabled(this), FollowSessions.staysOnWithout(this), FollowSessions.markerSet(this))) {
            FollowSessions.markSwitchedOn(this, true)
            Log.i(LOG_TAG, "Location taken over by the session")
        }
        ensureLocationOn(force = true)
        listenWhenReady()
        armEnd()
        armSearch(now + FOLLOW_SEARCHING_AFTER_MS)
        showNotice()
        // Gate L2: an empty batch at once, so the PWA sees the phone is there before any fix.
        send(searching = false, hello = true)
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, FOLLOW_BATCH_EVERY_MS)
    }

    internal fun newEnd(id: Long, leftMs: Long) {
        if (destroyed || sessionId != id) return
        val before = endElapsedMs
        endElapsedMs = followEndElapsed(startedElapsedMs, SystemClock.elapsedRealtime(), leftMs)
        if (endElapsedMs != before) {
            armEnd()
            showNotice()
        }
        checkEnd()
    }

    private fun grantLocation() {
        try {
            val dpm = getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(packageName)) return
            val admin = ComponentName(this, MdmDeviceAdminReceiver::class.java)
            for (permission in listOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
                android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            )) {
                QuickControls.selfGrantPermission(this, dpm, admin, permission)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The location grants failed: ${e.javaClass.simpleName}")
        }
    }

    /** D9: Location on for the session; switched off by anyone, on again at most once a minute. The marker first (D10). */
    private fun ensureLocationOn(force: Boolean = false) {
        if (destroyed || sessionId == null || QuickControls.isLocationEnabled(this)) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastLocationRetryMs?.let { now - it < FOLLOW_LOCATION_RETRY_MS } == true) return
        lastLocationRetryMs = now
        try {
            val dpm = getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(packageName)) return
            FollowSessions.markSwitchedOn(this, true)
            QuickControls.setLocationEnabled(dpm, ComponentName(this, MdmDeviceAdminReceiver::class.java), true)
            Log.i(LOG_TAG, "Location on for the session")
            // A provider that was off when the request went in: ask again, once one is on (gate H1).
            if (listening) {
                stopListening()
                listenWhenReady()
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't switch Location on: ${e.javaClass.simpleName}")
        }
    }

    /** Gate H1: the request goes in once a provider reports enabled ([followListen]), polled every
     * [FOLLOW_PROVIDER_POLL_MS] for at most [FOLLOW_PROVIDER_WAIT_MS] after the switch. On the handler thread. */
    private fun listenWhenReady() {
        handler.removeCallbacks(providerPoll)
        if (destroyed || sessionId == null || listening) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        val now = SystemClock.elapsedRealtime()
        val since = waitingSince ?: now.also { waitingSince = it }
        fun on(provider: String) = try {
            lm.isProviderEnabled(provider)
        } catch (e: Exception) {
            false
        }
        val fusedPresent = try {
            lm.hasProvider(LocationManager.FUSED_PROVIDER)
        } catch (e: Exception) {
            false
        }
        when (followListen(QuickControls.isLocationEnabled(this), fusedPresent, on(LocationManager.FUSED_PROVIDER), on(LocationManager.GPS_PROVIDER), now - since)) {
            FollowListen.WAIT -> handler.postDelayed(providerPoll, FOLLOW_PROVIDER_POLL_MS)
            FollowListen.FUSED -> startListening(lm, LocationManager.FUSED_PROVIDER)
            FollowListen.GPS -> startListening(lm, LocationManager.GPS_PROVIDER)
        }
    }

    @Suppress("MissingPermission") // self-granted above; a refusal is caught
    private fun startListening(lm: LocationManager, provider: String) {
        waitingSince = null
        val request = LocationRequest.Builder(FOLLOW_FIX_INTERVAL_MS)
            .setMinUpdateIntervalMillis(FOLLOW_FIX_MIN_INTERVAL_MS)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .build()
        // D15: our own stream to the zone watch - its passive echoes are ours, it teaches nothing.
        span = WifiPlaces.followOpened((endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        try {
            lm.requestLocationUpdates(provider, request, java.util.concurrent.Executor { command -> handler.post(command) }, listener)
            listening = true
            registeredElapsedMs = SystemClock.elapsedRealtime()
            Log.i(LOG_TAG, "Fixes from $provider")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The fixes were refused: ${e.javaClass.simpleName}")
            span?.let(WifiPlaces::followClosed)
            span = null
        }
    }

    private fun stopListening() {
        handler.removeCallbacks(providerPoll)
        waitingSince = null
        if (listening) runCatching { getSystemService(LocationManager::class.java)?.removeUpdates(listener) }
        listening = false
        span?.let(WifiPlaces::followClosed)
        span = null
    }

    private fun onFix(location: Location) {
        if (destroyed) return
        val id = sessionId ?: return
        if (checkEnd()) return
        // A release build ignores a mock fix and counts it (design 64 decision 14).
        if (!ZoneWatch.accept(this, location)) return
        FollowSessions.enqueue(this, id, location.toQueued(LocateCommands.providerOf(location)))
        val now = SystemClock.elapsedRealtime()
        lastFixElapsedMs = now
        releaseSearchLock()
        armSearch(now + FOLLOW_SEARCHING_AFTER_MS)
        if (followBatchDue(now, lastBatchElapsedMs)) send(searching = false)
    }

    private fun onTick() {
        if (destroyed || sessionId == null || checkEnd()) return
        ensureLocationOn()
        val now = SystemClock.elapsedRealtime()
        // Gate H1's safety net: a request that brought no fix in 45 s is made again.
        if (followRelisten(listening, registeredElapsedMs, lastFixElapsedMs, now)) {
            Log.i(LOG_TAG, "No fix since the request: asking again")
            stopListening()
            listenWhenReady()
        }
        val searching = followSearching(now, lastFixElapsedMs, startedElapsedMs) &&
            FollowSessions.queue(this).fixes.none { it.session == sessionId }
        if (searching) holdSearchLock()
        if (followBatchDue(now, lastBatchElapsedMs)) send(searching)
    }

    private fun onSearchAlarmNow() {
        if (destroyed || sessionId == null) return
        if (followSearching(SystemClock.elapsedRealtime(), lastFixElapsedMs, startedElapsedMs)) holdSearchLock()
        onTick()
    }

    /** A batch now, off the handler: the queue drained (back to back while more wait), or an empty `searching` one. The
     * wake lock is taken here, before the handoff, and covers the whole drain (L5). */
    private fun send(searching: Boolean, hello: Boolean = false) {
        if (destroyed) return
        val id = sessionId ?: return
        // The start's empty batch (gate L2) leaves the cadence alone: the first fix still goes at once.
        if (!hello) lastBatchElapsedMs = SystemClock.elapsedRealtime()
        val app = applicationContext
        val wake = wakeLock("kidslauncher:follow_post", if (searching || hello) POST_WAKELOCK_MS else FOLLOW_DRAIN_WAKELOCK_MS)
        try {
            posts.execute {
                try {
                    val over = if (searching || hello) {
                        FollowSessions.post(app, id, emptyList(), searching = searching) == FollowPost.OVER
                    } else {
                        FollowSessions.drain(app, live = true, running = id) == id
                    }
                    // H1: only an `over` for this session ends it.
                    if (over) {
                        FollowSessions.markEnded(app, id)
                        handler.post { if (!destroyed && sessionId == id) end(why = "over") }
                    }
                } finally {
                    runCatching { wake?.takeIf { it.isHeld }?.release() }
                }
            }
        } catch (e: RejectedExecutionException) {
            // Shut down by the teardown meanwhile.
            runCatching { wake?.takeIf { it.isHeld }?.release() }
        }
    }

    /** The end reached (D2): true when the session ended now (or none runs). */
    internal fun checkEnd(): Boolean {
        if (destroyed || sessionId == null) return true
        if (SystemClock.elapsedRealtime() < endElapsedMs) return false
        end(why = "time")
        return true
    }

    /** The session is over (its time, an `over`): its id ended, the session torn down, the service stopped unless a
     * start is pending (M1) - that start then decides. */
    private fun end(why: String) {
        val id = sessionId ?: return
        Log.i(LOG_TAG, "Følg ended ($why): session $id")
        FollowSessions.markEnded(this, id)
        endSession()
        stopIfIdle(why)
    }

    /** Stops the service unless a foreground start is pending (M1). On the handler thread. */
    private fun stopIfIdle(why: String) {
        if (destroyed) return
        if (!followStopsNow(startsPending.get())) {
            Log.i(LOG_TAG, "Stop ($why) left to the pending start")
            return
        }
        if (sessionId != null) endSession()
        stopSelf()
    }

    /** The running session's own teardown, on the handler thread: no fixes, no alarms, no locks, Location back off
     * when the session switched it on (D10), the leftovers to the sync (D8). */
    private fun endSession() {
        val had = sessionId != null
        handler.removeCallbacks(tick)
        stopListening()
        releaseSearchLock()
        cancelAlarms()
        sessionId = null
        FollowSessions.runningId = null
        FollowNotice.changed(null)
        FollowSessions.restoreLocation(this, FollowSessions.staysOnWithout(this))
        if (had) SyncRunner.request(applicationContext, "follow_end")
    }

    private fun holdSearchLock() {
        if (searchLock?.isHeld == true) return
        val left = endElapsedMs - SystemClock.elapsedRealtime()
        if (left <= 0) return
        searchLock = wakeLock("kidslauncher:follow_search", left)
    }

    private fun releaseSearchLock() {
        runCatching { searchLock?.takeIf { it.isHeld }?.release() }
        searchLock = null
    }

    internal fun wakeLock(tag: String, timeoutMs: Long): PowerManager.WakeLock? = try {
        getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
            ?.apply { setReferenceCounted(false); acquire(timeoutMs) }
    } catch (e: Exception) {
        null
    }

    private fun alarmIntent(action: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
        this,
        code,
        Intent(this, FollowEndReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun arm(atElapsedMs: Long, pending: PendingIntent) {
        try {
            val alarms = getSystemService(AlarmManager::class.java) ?: return
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedMs, pending)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsedMs, pending)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't arm an alarm: ${e.javaClass.simpleName}")
        }
    }

    /** §9: the end as an exact while-idle alarm, beside the callbacks' own check. */
    private fun armEnd() = arm(endElapsedMs, alarmIntent(ACTION_END, END_REQUEST_CODE))

    /** L1: the no-fix alarm, 45 s after the start or the last fix (never past the end). */
    private fun armSearch(atElapsedMs: Long) {
        if (atElapsedMs < endElapsedMs) arm(atElapsedMs, alarmIntent(ACTION_SEARCH, SEARCH_REQUEST_CODE))
    }

    private fun cancelAlarms() {
        runCatching {
            getSystemService(AlarmManager::class.java)?.let { alarms ->
                alarms.cancel(alarmIntent(ACTION_END, END_REQUEST_CODE))
                alarms.cancel(alarmIntent(ACTION_SEARCH, SEARCH_REQUEST_CODE))
            }
        }
    }

    /** The end's wall time for the notice only (the phone's clock format); the end itself is elapsed realtime. */
    private fun endWallMs(): Long = System.currentTimeMillis() + (endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    private fun showNotice() {
        try {
            getSystemService(android.app.NotificationManager::class.java)?.notify(FOLLOW_NOTIFICATION_ID, notice(endWallMs()))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't update the notice: ${e.javaClass.simpleName}")
        }
        FollowNotice.changed(followNoticeEndMs(endWallMs()))
    }

    /** §6: one quiet line, no sound, no heads-up, no tap action, no buttons, public; ongoing while the session runs. */
    private fun notice(endWallMs: Long): Notification {
        createFollowChannel(this)
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_FOLLOW)
            .setSmallIcon(R.drawable.ic_stat_follow)
            // Gate L3: the minute shown is never before the server's end.
            .setContentTitle(getString(R.string.follow_notice, ClockFormat.formatClock(this, followNoticeEndMs(endWallMs))))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** M3: the teardown runs on the handler thread, after whatever callback is running there - never beside it. */
    override fun onDestroy() {
        destroyed = true
        if (running === this) running = null
        handler.removeCallbacksAndMessages(null)
        handler.post {
            if (sessionId != null) endSession() else FollowNotice.changed(null)
            posts.shutdown()
        }
        thread.quitSafely()
        super.onDestroy()
    }
}

/** Følg's alarms - the end and the no-fix one; our own explicit PendingIntents only (not exported). */
class FollowEndReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_END -> FollowService.onEndAlarm()
            ACTION_SEARCH -> FollowService.onSearchAlarm()
        }
    }
}

/** §6: the rule screen's line while a session runs - the end's wall time for the words, `null` none; memory only. */
object FollowNotice {
    @Volatile
    var endWallMs: Long? = null
        private set
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    internal fun changed(end: Long?) {
        endWallMs = end
        listeners.forEach { runCatching { it() } }
    }

    fun addListener(listener: () -> Unit) = listeners.add(listener)

    fun removeListener(listener: () -> Unit) = listeners.remove(listener)
}
