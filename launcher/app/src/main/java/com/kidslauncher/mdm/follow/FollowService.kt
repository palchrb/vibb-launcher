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

private const val LOG_TAG = "FollowService"
private const val EXTRA_ID = "session"
private const val EXTRA_LEFT_MS = "left_ms"
private const val ACTION_END = "com.kidslauncher.mdm.action.FOLLOW_END"

/** The session's end alarm; not the other alarms' 7-12 or the torch's 41. */
private const val END_REQUEST_CODE = 13

/** A batch's short wake lock: the call's 20 s and a little. */
private const val POST_WAKELOCK_MS = 25_000L

/**
 * Design 167 §6, D5-D10, D15: Følg's location foreground service (type `location`), started and stopped only by
 * [FollowSessions.apply] (the sync, the anchor's start) - never from a boot receiver. Fixes every 15 s from the fused
 * provider when present and on, else GPS; their callbacks drive the 30 s batches (a short wake lock per post, none for
 * the session); after 45 s without a fix an empty `searching` batch every 30 s under a timed wake lock, which the next
 * fix releases. Ends by its own exact alarm and by the callbacks' own check, on elapsed realtime (D2); by an `over`
 * answer; or when the sync stops it. Its notification is the kid's calm notice "Deler posisjon til 14:30". The stream is
 * one of our own to the zone watch ([WifiPlaces.followOpened]), and no moving series runs beside it. Location, switched
 * on by the service, goes back off after ([FollowSessions.restoreLocation], the marker in between).
 */
class FollowService : Service() {
    companion object {
        @Volatile
        private var running: FollowService? = null

        private fun intent(context: Context, id: Long, leftMs: Long) =
            Intent(context, FollowService::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_LEFT_MS, leftMs)

        /** Starts (or switches to) session [id] with [leftMs] left. A refused start is logged; the next sync tries
         * again once. */
        fun start(context: Context, id: Long, leftMs: Long) {
            try {
                context.startForegroundService(intent(context.applicationContext, id, leftMs))
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The service wasn't started: ${e.javaClass.simpleName}")
            }
        }

        /** The running session's time left again (D2: read once per apply; the end never moves past the cap). */
        fun update(context: Context, id: Long, leftMs: Long) {
            running?.let { service -> service.handler.post { service.newEnd(id, leftMs) } }
        }

        fun stop(context: Context) {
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
    }

    private val thread = HandlerThread("follow").apply { start() }
    internal val handler = Handler(thread.looper)
    private val posts = Executors.newSingleThreadExecutor()

    private var sessionId: Long? = null
    private var startedElapsedMs = 0L
    private var endElapsedMs = 0L
    private var lastFixElapsedMs: Long? = null
    private var lastBatchElapsedMs: Long? = null
    private var lastLocationRetryMs: Long? = null
    private var span: StreamSpan? = null
    private var listening = false
    private var ending = false
    private var searchLock: PowerManager.WakeLock? = null

    private val listener = LocationListener { location -> onFix(location) }
    private val tick = object : Runnable {
        override fun run() {
            onTick()
            handler.postDelayed(this, FOLLOW_BATCH_EVERY_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(EXTRA_ID, -1L) ?: -1L
        val left = intent?.getLongExtra(EXTRA_LEFT_MS, 0L) ?: 0L
        // A location permission must be held at startForeground with the location type (Android 14): the grants first.
        grantLocation()
        try {
            startForeground(
                FOLLOW_NOTIFICATION_ID,
                notice(System.currentTimeMillis() + left.coerceIn(0L, FOLLOW_CAP_MS)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } catch (e: Exception) {
            // §8: logged, no retry loop; the next sync tries once more.
            Log.w(LOG_TAG, "startForeground refused: ${e.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        running = this
        if (id < 0 || left <= 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        handler.post { begin(id, left) }
        return START_NOT_STICKY
    }

    private fun begin(id: Long, leftMs: Long) {
        if (sessionId == id) {
            newEnd(id, leftMs)
            return
        }
        if (sessionId != null) stopListening()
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
        ensureLocationOn(force = true)
        startListening()
        armEnd()
        showNotice()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, FOLLOW_BATCH_EVERY_MS)
    }

    internal fun newEnd(id: Long, leftMs: Long) {
        if (sessionId != id) return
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
        if (QuickControls.isLocationEnabled(this)) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastLocationRetryMs?.let { now - it < FOLLOW_LOCATION_RETRY_MS } == true) return
        lastLocationRetryMs = now
        try {
            val dpm = getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(packageName)) return
            FollowSessions.markSwitchedOn(this, true)
            QuickControls.setLocationEnabled(dpm, ComponentName(this, MdmDeviceAdminReceiver::class.java), true)
            Log.i(LOG_TAG, "Location on for the session")
            // A provider that was off when the request went in: ask again.
            if (listening) {
                stopListening()
                startListening()
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't switch Location on: ${e.javaClass.simpleName}")
        }
    }

    @Suppress("MissingPermission") // self-granted above; a refusal is caught
    private fun startListening() {
        val lm = getSystemService(LocationManager::class.java) ?: return
        val provider = if (lm.hasProvider(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) {
            LocationManager.FUSED_PROVIDER
        } else {
            LocationManager.GPS_PROVIDER
        }
        val request = LocationRequest.Builder(FOLLOW_FIX_INTERVAL_MS)
            .setMinUpdateIntervalMillis(FOLLOW_FIX_MIN_INTERVAL_MS)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .build()
        // D15: our own stream to the zone watch - its passive echoes are ours, it teaches nothing.
        span = WifiPlaces.followOpened((endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        try {
            lm.requestLocationUpdates(provider, request, java.util.concurrent.Executor { command -> handler.post(command) }, listener)
            listening = true
            Log.i(LOG_TAG, "Fixes from $provider")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The fixes were refused: ${e.javaClass.simpleName}")
            span?.let(WifiPlaces::followClosed)
            span = null
        }
    }

    private fun stopListening() {
        if (listening) runCatching { getSystemService(LocationManager::class.java)?.removeUpdates(listener) }
        listening = false
        span?.let(WifiPlaces::followClosed)
        span = null
    }

    private fun onFix(location: Location) {
        val id = sessionId ?: return
        if (checkEnd()) return
        // A release build ignores a mock fix and counts it (design 64 decision 14).
        if (!ZoneWatch.accept(this, location)) return
        FollowSessions.enqueue(this, id, location.toQueued(LocateCommands.providerOf(location)))
        lastFixElapsedMs = SystemClock.elapsedRealtime()
        releaseSearchLock()
        if (followBatchDue(SystemClock.elapsedRealtime(), lastBatchElapsedMs)) send(searching = false)
    }

    private fun onTick() {
        if (sessionId == null || checkEnd()) return
        ensureLocationOn()
        val now = SystemClock.elapsedRealtime()
        val searching = followSearching(now, lastFixElapsedMs, startedElapsedMs) &&
            FollowSessions.queue(this).fixes.none { it.session == sessionId }
        if (searching) holdSearchLock()
        if (followBatchDue(now, lastBatchElapsedMs)) send(searching)
    }

    /** A batch now, off the handler: the queue drained (back to back while more wait), or an empty `searching` one. */
    private fun send(searching: Boolean) {
        val id = sessionId ?: return
        lastBatchElapsedMs = SystemClock.elapsedRealtime()
        val app = applicationContext
        posts.execute {
            val wake = wakeLock("kidslauncher:follow_post", POST_WAKELOCK_MS)
            try {
                val outcome = if (searching) {
                    FollowSessions.post(app, id, emptyList(), searching = true)
                } else {
                    FollowSessions.drain(app, live = true)
                }
                if (outcome == FollowPost.OVER) {
                    FollowSessions.markEnded(app, id)
                    handler.post { if (sessionId == id) end(markEnded = true, why = "over") }
                }
            } finally {
                runCatching { wake?.takeIf { it.isHeld }?.release() }
            }
        }
    }

    /** The end reached (D2): true when the session ended now. */
    internal fun checkEnd(): Boolean {
        if (sessionId == null) return true
        if (SystemClock.elapsedRealtime() < endElapsedMs) return false
        end(markEnded = true, why = "time")
        return true
    }

    private fun end(markEnded: Boolean, why: String) {
        if (ending) return
        ending = true
        val id = sessionId
        Log.i(LOG_TAG, "Følg ended ($why): session $id")
        if (markEnded && id != null) FollowSessions.markEnded(this, id)
        stopSelf()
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

    private fun wakeLock(tag: String, timeoutMs: Long): PowerManager.WakeLock? = try {
        getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
            ?.apply { setReferenceCounted(false); acquire(timeoutMs) }
    } catch (e: Exception) {
        null
    }

    private fun endIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        END_REQUEST_CODE,
        Intent(this, FollowEndReceiver::class.java).setAction(ACTION_END),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** §9: the end as an exact while-idle alarm, beside the callbacks' own check. */
    private fun armEnd() {
        try {
            val alarms = getSystemService(AlarmManager::class.java) ?: return
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, endElapsedMs, endIntent())
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, endElapsedMs, endIntent())
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't arm the end: ${e.javaClass.simpleName}")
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
        FollowNotice.changed(endWallMs())
    }

    /** §6: one quiet line, no sound, no heads-up, no tap action, no buttons, public; ongoing while the session runs. */
    private fun notice(endWallMs: Long): Notification {
        createFollowChannel(this)
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_FOLLOW)
            .setSmallIcon(R.drawable.ic_stat_follow)
            .setContentTitle(getString(R.string.follow_notice, ClockFormat.formatClock(this, endWallMs)))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        if (running === this) running = null
        handler.removeCallbacksAndMessages(null)
        stopListening()
        releaseSearchLock()
        runCatching { getSystemService(AlarmManager::class.java)?.cancel(endIntent()) }
        val had = sessionId != null
        sessionId = null
        FollowSessions.runningId = null
        FollowNotice.changed(null)
        // D10: Location back off when the session switched it on and nothing else needs it on.
        FollowSessions.restoreLocation(this, FollowSessions.staysOnWithout(this))
        posts.shutdown()
        thread.quitSafely()
        // D8: the sync posts what is left in the queue.
        if (had) SyncRunner.request(applicationContext, "follow_end")
        super.onDestroy()
    }
}

/** The session's end alarm - our own explicit PendingIntent only (not exported). */
class FollowEndReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_END) return
        FollowService.onEndAlarm()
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
