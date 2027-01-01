package com.kidslauncher.mdm.zones

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.kidslauncher.mdm.places.AttemptPath
import com.kidslauncher.mdm.places.SlotRun
import com.kidslauncher.mdm.places.PlacesSlot
import com.kidslauncher.mdm.places.WifiPlaces
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.server.LocateCommands
import com.kidslauncher.mdm.server.MIN_LOCATION_INTERVAL_MINUTES
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.server.TrustedClock
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.server.dto.LocationPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val LOG_TAG = "ZoneWatch"
private const val ACTION_CHECK = "com.kidslauncher.mdm.action.ZONE_CHECK"

/** The series' next check; not the fences' 8, the confirm's 9, BackstopAlarm's 7, the update
 * fence's 11, the self-update's 12 or the torch's 41. */
private const val CHECK_REQUEST_CODE = 10

/** A check holds the CPU at most this long: design 159 D5 - over the places attempt's [SERIES_ATTEMPT_MS] and the
 * bookkeeping (the balanced fix's 15 s with the network provider on). */
private const val CHECK_WAKELOCK_MS = 75_000L

/** Design 159 D2: the places attempt of a check is bounded here (a timeout is no fix). */
private const val SERIES_ATTEMPT_MS = 70_000L

/**
 * The moving series (design 64 §4.5): a significant-motion fire while the policy has zones - not
 * within [SERIES_COOLDOWN_MS] of the last series' end - or a fence crossing (at once) starts checks
 * every [nextCheckDelay] (the time to the nearest boundary at 15 m/s, 3..30 min), at most
 * [SERIES_CHECKS_PER_DAY] a local day ([seriesMayStart], the budget in `ZoneWatch`;
 * qa-design-64-step2-code F-2). A check's fix (design 159 D1): with the `network` provider on one balanced fused fix
 * (`LocateCommands.seriesFix`: Wi-Fi/cell, no GPS); off, the Wi-Fi places' attempt on the heartbeat's path (own
 * routers, the Apple lookups when online, GPS beside them) in the places slot ([PlacesSlot], busy: no check) - not when
 * the heartbeat is due within 2 min ([heartbeatSoon]). A fix the server can use is sent now - promoted to the reported
 * fix and queued, so it rides the report the sync it asks for makes: surely on the other side of a boundary than the
 * reported fix ([checkVerdict], F-1), with the crossing's confirming GPS fix 2 min later; or one the server's own rule
 * would start or confirm a pending side with ([newsOf], the mirror; design 159 D6), once per zone, series and kind (a
 * start, a confirm, a settle of an unknown side: G1, code QA M1). Else it
 * only goes to the kept slot when fresh (a due heartbeat's `KEPT` reports it, Q-1). The series ends after an hour, 20
 * checks, the day's budget, or when the sensor fired no more within twice the last delay ([seriesEnd]). The phone
 * decides nothing: the server's rule on the fixes does. State in memory only (a new process starts no series until the
 * next fire); every motion fire is handled on the series' IO scope, never the sensor callback's main thread (F-4).
 */
object ZoneSeries {
    private var series: CheckSeries? = null

    /** When the last series ended (elapsed), for the cooldown; `null` = none in this process. */
    private var lastEndedAtMs: Long? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** [block] on the series' IO scope, every exception caught - the motion fire's work (F-4). */
    fun launch(block: () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The moving series failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        CHECK_REQUEST_CODE,
        Intent(context, ZoneCheckReceiver::class.java).setAction(ACTION_CHECK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** A motion fire (from [MotionGate]) or a fence crossing ([fromFence]): tell the running series,
     * or start one when [seriesMayStart] lets it. Off the main thread ([launch]). */
    fun onMotion(context: Context, fromFence: Boolean = false) {
        // Design 167 D15: no series while a Følg session runs.
        if (com.kidslauncher.mdm.follow.FollowSessions.live) return
        val app = context.applicationContext
        val zones = ZoneWatch.watchedZones()
        val first = nextCheckDelay(LocateCommands.newestKnown(), zones, System.currentTimeMillis()) ?: return
        val now = SystemClock.elapsedRealtime()
        val left = ZoneWatch.checksLeftToday(app)
        val started = synchronized(this) {
            val before = series
            if (before == null && !seriesMayStart(fromFence, now, lastEndedAtMs, left)) return
            series = seriesOnMotion(before, now, first)
            before == null
        }
        if (started) {
            Log.i(LOG_TAG, "Moving series: started, first check in ${first / 1000} s")
            arm(app, first)
        }
    }

    /** The check's alarm ([ZoneCheckReceiver]). */
    internal fun onAlarm(context: Context) {
        val app = context.applicationContext
        val now = SystemClock.elapsedRealtime()
        val running = synchronized(this) { series } ?: return
        val zones = ZoneWatch.watchedZones()
        val end = when {
            com.kidslauncher.mdm.follow.FollowSessions.live -> SeriesEnd.FOLLOW
            zones.isEmpty() -> SeriesEnd.COUNT
            else -> seriesEnd(running, now, ZoneWatch.checksLeftToday(app))
        }
        if (end != null) {
            synchronized(this) {
                series = null
                lastEndedAtMs = now
            }
            Log.i(LOG_TAG, "Moving series: ended ($end) after ${running.checks} check(s)")
            return
        }
        ZoneWatch.spendCheck(app)
        val wakeLock = wakeLock(app)
        scope.launch {
            try {
                check(app, zones)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "A series check failed: ${e.javaClass.simpleName}")
            } finally {
                val next = nextCheckDelay(LocateCommands.newestKnown(), zones, System.currentTimeMillis()) ?: CHECK_MAX_DELAY_MS
                val still = synchronized(this@ZoneSeries) {
                    series?.let { series = seriesAfterCheck(it, next) } != null
                }
                if (still) arm(app, next)
                try {
                    wakeLock?.takeIf { it.isHeld }?.release()
                } catch (e: Exception) {
                    // Released by its timeout.
                }
            }
        }
    }

    private suspend fun check(context: Context, zones: List<com.kidslauncher.mdm.server.dto.PolicyZone>) {
        // Compared with the reported fix: the server knows that one's side.
        val previous = LocateCommands.cachedQueued()
        val requestedAt = System.currentTimeMillis()
        val motionAtStart = MotionGate.snapshot(context)
        val firesAtStart = motionAtStart.fires
        val (location, ask) = checkFix(context, previous, requestedAt, motionAtStart) ?: return
        val fix = location.toQueued(LocateCommands.providerOf(location))
        // Design 159 D4: genuinely fresh, as the sync's - never a 2-min fallback, a cell fix, an unchecked Wi-Fi fix or a
        // renewal.
        val fresh = freshOwnFix(location.time, requestedAt) && ask?.notFresh != true && ask?.renewed != true
        val sideChanged = checkVerdict(previous, fix, zones)
        // Design 159 D6: what the server's own rule (the mirror) would act on, once per zone per series.
        val newer = previous == null || fix.timeMs > previous.timeMs
        val news = if (sideChanged == CheckVerdict.KEEP && newer) newsOf(ZoneWatch.mirror(context), zones, fix, newsSent()) else null
        val verdict = if (news != null) CheckVerdict.NEWS else sideChanged
        // Since when the phone is still compares with the last fresh fix, whatever was reported; design 159 D8: so does
        // the moving car (the checks come at most CHECK_MAX_DELAY_MS apart).
        val previousFresh = ZoneWatch.lastFreshFix(context)
        // Kept for the heartbeat (Q-1) only when fresh; a fix that is sent becomes the reported fix at once.
        if (seriesKeeps(verdict, fresh)) LocateCommands.keepFix(context, location)
        if (fresh) ZoneWatch.stampFreshFix(context, fix)
        val pair = news?.let { " pair=${it.pair.wire}" + if (it.zones.isEmpty()) " settle" else "" }.orEmpty()
        Log.i(LOG_TAG, "Series check: $verdict$pair places=${fix.provider} fresh=${if (fresh) "yes" else "no"}")
        if (verdict != CheckVerdict.SIDE_CHANGED && fresh) {
            val moving = fixMoving(if (location.hasSpeed()) location.speed else null, fix, previousFresh, CHECK_MAX_DELAY_MS)
            MotionGate.afterTry(context, firesAtStart, location.time, heartbeat = false, nowMs = requestedAt, moving = moving)
            // Since when the phone is still: a fix on the move, not at the last fresh fix's place or with no trusted sensor
            // (none, or D7's distrust) starts it.
            MotionGate.afterFreshFix(context, firesAtStart, location.trustedTimeMs(), moving, placeAgainst(previousFresh, fix), noSensor = !(MotionGate.hasSensor(context) && ZoneWatch.motionTrusted(context)))
            // Design 159 D4: the places' fix may be the vouch now - design 134's print follows it, never on the move.
            if (ask != null) com.kidslauncher.mdm.places.WifiPlaces.afterFreshFix(context, ask, fix, moving)
        }
        if (verdict == CheckVerdict.KEEP) return
        // A side change is motion (F-3): no `still` until the confirm's fix arms the gate again.
        if (verdict == CheckVerdict.SIDE_CHANGED) MotionGate.markMoved()
        LocateCommands.promoteKept(context)
        ZoneWatch.enqueue(context, fix)
        SyncRunner.request(context, "zone_check")
        if (verdict == CheckVerdict.SIDE_CHANGED || news?.pair == NewsPair.START) ZoneWatch.armConfirm(context)
        // Design 159 G1, code QA M1: spent per zone and kind - a start, a confirm, a settle.
        if (news != null) synchronized(this) { series = series?.let { it.copy(newsSent = it.newsSent + news) } }
    }

    private fun newsSent(): NewsSent = synchronized(this) { series?.newsSent ?: NewsSent() }

    /**
     * Design 159 D1-D3a: the check's fix and, from the Wi-Fi places, the attempt's [WifiPlaces.Ask]; `null` (logged) for
     * none. Location off: none. The `network` provider on: today's balanced fused fix. Off: the places' attempt on the
     * heartbeat's path, in the places slot (busy: none) within [SERIES_ATTEMPT_MS] - unless the heartbeat is due within
     * 2 min ([heartbeatSoon]).
     */
    private suspend fun checkFix(context: Context, previous: QueuedFix?, requestedAt: Long, motion: MotionSnapshot): Pair<Location, WifiPlaces.Ask?>? {
        if (!QuickControls.isLocationEnabled(context)) {
            Log.i(LOG_TAG, "Series check: no fix places")
            return null
        }
        val lm = context.getSystemService(LocationManager::class.java) ?: run {
            Log.i(LOG_TAG, "Series check: no fix places")
            return null
        }
        if (!WifiPlaces.networkOff(lm)) {
            val fused = LocateCommands.seriesFix(context) ?: run {
                // Said in the log, so a trip can be read back.
                Log.i(LOG_TAG, "Series check: no fix")
                return null
            }
            return fused to null
        }
        val policy = currentPolicyDecision().policy
        val intervalMs = (policy?.locationPolicy ?: LocationPolicy()).intervalMinutes.coerceAtLeast(MIN_LOCATION_INTERVAL_MINUTES) * 60_000L
        if (heartbeatSoon(ZoneWatch.lastBeatMs(context), intervalMs, requestedAt)) {
            Log.i(LOG_TAG, "Series check: heartbeat due")
            return null
        }
        // As the sync builds them: C9.3's last fresh fix (the reported one while it is the last fresh) and the vouch.
        val lastFresh = previous?.takeIf { it.timeMs == ZoneWatch.lastFreshFixMs(context) }
        val ask = WifiPlaces.Ask(
            motion.motion,
            motion.movedAtElapsedMs,
            lastFresh = lastFresh?.let { LocateCommands.asLastFresh(it) },
            vouchFix = if (ZoneWatch.stillOn(context, policy)) ZoneWatch.lastFreshFix(context) else null,
        )
        val held = PlacesSlot.places.tryWithSlot {
            withTimeoutOrNull(SERIES_ATTEMPT_MS) {
                SlotRun(WifiPlaces.attempt(context, lm, AttemptPath.HEARTBEAT, ask) { ZoneWatch.accept(context, it) })
            }
        } ?: run {
            Log.i(LOG_TAG, "Series check: busy")
            return null
        }
        TrustedClock.readGnss(context)
        val attempted = held.value ?: run {
            Log.i(LOG_TAG, "Series check: timeout")
            return null
        }
        val location = attempted.value ?: run {
            Log.i(LOG_TAG, "Series check: no fix places")
            return null
        }
        LocateCommands.stampSeriesFetch(context)
        return location to ask
    }

    private fun arm(context: Context, delayMs: Long) {
        try {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            val at = SystemClock.elapsedRealtime() + delayMs
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pendingIntent(context))
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pendingIntent(context))
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't arm the series check: ${e.javaClass.simpleName}")
        }
    }

    private fun wakeLock(context: Context): PowerManager.WakeLock? = try {
        context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kidslauncher:zone_check")
            ?.apply { setReferenceCounted(false); acquire(CHECK_WAKELOCK_MS) }
    } catch (e: Exception) {
        null
    }

    /** No zones watched any more (Regularly ended, the last zone deleted, not managed): the series
     * and its alarm go. */
    fun stop(context: Context) {
        val had = synchronized(this) {
            series.also {
                series = null
                if (it != null) lastEndedAtMs = SystemClock.elapsedRealtime()
            }
        } != null
        if (!had) return
        try {
            context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context.applicationContext))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't cancel the series check: ${e.javaClass.simpleName}")
        }
    }
}

/** The series' check alarm - our own explicit PendingIntent only (not exported). */
class ZoneCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CHECK) return
        ZoneSeries.onAlarm(context)
    }
}
