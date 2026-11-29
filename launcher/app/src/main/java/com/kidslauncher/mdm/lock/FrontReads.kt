package com.kidslauncher.mdm.lock

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.kidslauncher.mdm.timerules.UsageAccess
import java.util.concurrent.Executors

/**
 * Design 144 §7.2/§7.11: the reads of the usage events, on their own executor (never on main, rev 4 §7.3) - one in
 * flight, the requests that come meanwhile served by the next one. Each read folds the new events ([frontAfterRead])
 * and hands the state to the main thread, where the front is taken with our own lifecycle's facts ([frontNow]). The
 * events are held for the fold only: never stored or sent (139 D11). Without usage access a read answers
 * [FrontReadState] unchanged and [accessGranted] false: the caller's front is [Front.NO_ACCESS].
 */
object FrontReads {
    private const val TAG = ANDROID_LOCK_TAG

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "front-read").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    /** The parent's switch (`launcher_ui.lock_front_reads`, §7.14): from the cached policy at start and every sync. */
    @Volatile
    var switchOn = false

    /** Usage access as the last read (or [refreshAccess]) found it; `null` = not read yet. */
    @Volatile
    var accessGranted: Boolean? = null
        private set

    /** The fold as the executor keeps it (the executor alone writes it). */
    @Volatile
    private var state = FrontReadState()

    /** The latest state handed to main ([read]'s callbacks; main thread). */
    var latest: FrontReadState = FrontReadState()
        private set

    /** Our own screen broadcasts (wall ms), the last hour: the pairing (§7.2). Guarded by itself. */
    private val casts = ArrayDeque<ScreenCast>()

    /** When our screen receiver started (wall ms): screen events before it count as paired (a new process). */
    @Volatile
    private var castsSince = System.currentTimeMillis()

    private class Request(val need: FrontNeed, val deep: Boolean, val done: (FrontReadState) -> Unit)

    private val pending = mutableListOf<Request>()
    private var inFlight = false

    /** The screen receiver is registered (process start). */
    fun started() {
        castsSince = System.currentTimeMillis()
    }

    /** One of our own `ACTION_SCREEN_ON`/`OFF` came (main thread, at once in the receiver). */
    fun screenCast(on: Boolean, atMs: Long) {
        val now = atMs
        synchronized(casts) {
            casts.addLast(ScreenCast(on, now))
            while (casts.isNotEmpty() && now - casts.first().atMs > FRONT_DEEP_MS + SCREEN_PAIR_MS) casts.removeFirst()
            while (casts.size > 400) casts.removeFirst()
        }
        if (on) executor.execute { state = state.copy(wakeCastAt = now) }
    }

    /** The glance lost the front at [atWall] (its pause; a stop with no pause seen): the loss read reaches its PAUSED. */
    fun loss(atWall: Long) {
        executor.execute { state = state.copy(lossAt = atWall, quietReads = 0) }
    }

    /** A wall-clock change: the fold starts again (§7.2). */
    fun reset() {
        executor.execute { state = FrontReadState(lossAt = state.lossAt) }
    }

    /** Usage access read again (off the main thread). */
    fun refreshAccess(context: Context) {
        val app = context.applicationContext
        executor.execute { accessGranted = UsageAccess.granted(app) }
    }

    /**
     * A read for [need] ([deep]: Android open, §7.5 - the last hour folded afresh); [done] gets the state on the main
     * thread. Coalesced: one read in flight, the requests meanwhile ride the next.
     */
    fun read(context: Context, need: FrontNeed = FrontNeed.NOW, deep: Boolean = false, done: (FrontReadState) -> Unit) {
        val app = context.applicationContext
        val start: Boolean
        synchronized(pending) {
            pending += Request(need, deep, done)
            start = !inFlight
            if (start) inFlight = true
        }
        if (start) executor.execute { runReads(app) }
    }

    private fun runReads(app: Context) {
        while (true) {
            val batch: List<Request>
            synchronized(pending) {
                if (pending.isEmpty()) {
                    inFlight = false
                    return
                }
                batch = pending.toList()
                pending.clear()
            }
            val next = try {
                readOnce(app, batch.any { it.deep })
            } catch (e: Exception) {
                Log.w(TAG, "front: the read failed", e)
                state
            }
            state = next
            main.post {
                latest = next
                batch.forEach { runCatching { it.done(next) }.onFailure { e -> Log.w(TAG, "front: a read's callback failed", e) } }
            }
        }
    }

    private fun readOnce(app: Context, deep: Boolean): FrontReadState {
        val granted = UsageAccess.granted(app)
        accessGranted = granted
        if (granted != true) return state
        val usm = app.getSystemService(UsageStatsManager::class.java) ?: return state
        val now = System.currentTimeMillis()
        val from = frontQueryStart(state, now, deep)
        val events = mutableListOf<FrontEvent>()
        val stream = usm.queryEvents(from, now + FRONT_FUTURE_MS) ?: return state
        val event = UsageEvents.Event()
        while (stream.hasNextEvent()) {
            stream.getNextEvent(event)
            val kind = when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> FrontEventKind.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED -> FrontEventKind.PAUSED
                UsageEvents.Event.ACTIVITY_STOPPED -> FrontEventKind.STOPPED
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> FrontEventKind.SCREEN_OFF
                UsageEvents.Event.SCREEN_INTERACTIVE -> FrontEventKind.SCREEN_ON
                else -> null
            } ?: continue
            events += FrontEvent(kind, event.timeStamp, event.packageName.orEmpty(), event.className.orEmpty())
        }
        val snapshot = synchronized(casts) { casts.toList() }
        return frontAfterRead(state, events, snapshot, castsSince, System.currentTimeMillis(), deep)
    }
}
