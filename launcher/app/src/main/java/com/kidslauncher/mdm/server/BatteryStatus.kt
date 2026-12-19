package com.kidslauncher.mdm.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.server.dto.BatteryReport

private const val LOG_TAG = "BatteryStatus"

/** [SyncRunner.request]'s reason for Android's battery-low and battery-okay edges. */
const val BATTERY_SYNC_REASON = "battery"

/** Design 164 B-D1: [SyncRunner.request]'s reason for the power and saver edges. */
const val POWER_SYNC_REASON = "power"

/** B-D1: the charger in or out, battery saver on or off - none of them reaches a manifest receiver. */
val POWER_EDGE_ACTIONS = setOf(
    Intent.ACTION_POWER_CONNECTED,
    Intent.ACTION_POWER_DISCONNECTED,
    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED,
)

/** B-D1 (code QA L4): the edge's wake lock covers the settle (capped at the burst's cap) and this much more. */
private const val POWER_EDGE_WAKE_SLACK_MS = 5_000L

/** Design 35 §2.5 (step 3): the battery in the status report, and a report at once on Android's
 * battery-low edge, so the parent's "Battery low" arrives within seconds. Capability `battery_v1`. */
object BatteryStatus {
    /** The reading at every status report, from the sticky `ACTION_BATTERY_CHANGED` (no receiver is
     * registered for it); `null` - left out of the report - when there is none or it can't be read. */
    fun report(context: Context): BatteryReport? = try {
        ContextCompat.registerReceiver(
            context, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )?.let {
            BatteryReport.of(
                level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
                status = it.getIntExtra(BatteryManager.EXTRA_STATUS, -1),
                plugged = it.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
                low = it.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false),
            )
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Battery unreadable: ${e.javaClass.simpleName}")
        null
    }

    /**
     * From `Application.initRest`, once per process: `ACTION_BATTERY_LOW`/`ACTION_BATTERY_OKAY`
     * (neither reaches a manifest receiver since Android 8; a not-exported receiver still gets the
     * system's broadcasts) request a sync, whose report carries the new `low` - and, at the low
     * edge, one fresh position (`LowBatteryFix`, 2026-10-25). While the process
     * isn't running (killed, or before the first unlock - `initRest` runs after it) the edge is
     * lost, and the next report (the backstop, a nudge, process start) carries the sticky state.
     * Design 164 B-D1: the same receiver takes the charger's and battery saver's edges ([POWER_EDGE_ACTIONS]) through
     * [PowerEdgeGate] - one sync after a 20 s settle, at most one per 3 min - so the plug-in reaches the parent within
     * about half a minute; they don't go to `LowBatteryFix` (its episode is the low edge's). A timed partial wake lock
     * covers the settle (code QA L4: a plug-in with the screen off still reports on time), released when the sync is
     * requested; battery saver's edge is skipped within 3 min of a low/okay sync (code QA L5).
     * Everything is caught: a receiver fault must never take the home process (and the call path)
     * down.
     */
    fun watch(app: Context) {
        val gate = PowerEdgeGate()
        val main = Handler(Looper.getMainLooper())
        val wake = try {
            app.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kidslauncher:power_edge")
                ?.apply { setReferenceCounted(false) }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "No wake lock for the power edges: ${e.javaClass.simpleName}")
            null
        }
        lateinit var fire: Runnable
        fire = Runnable {
            val now = SystemClock.elapsedRealtime()
            if (gate.onTimer(now)) {
                try {
                    SyncRunner.request(app, POWER_SYNC_REASON)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Couldn't request a sync: ${e.javaClass.simpleName}")
                }
                // SyncRunner holds its own wake lock from here.
                try {
                    wake?.takeIf { it.isHeld }?.release()
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Couldn't release the wake lock: ${e.javaClass.simpleName}")
                }
            } else {
                gate.dueIn(now)?.let { main.postDelayed(fire, it) }
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                // B-D1: a power or saver edge - one debounced sync, on this (the main) thread's handler.
                if (intent?.action in POWER_EDGE_ACTIONS) {
                    try {
                        val now = SystemClock.elapsedRealtime()
                        val saver = intent?.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED
                        val at = gate.onEdge(now, saver)
                        Log.i(LOG_TAG, "Power edge ${intent?.action?.substringAfterLast('.')}${if (at == null) ": with the low/okay sync" else ""}")
                        if (at != null) {
                            main.removeCallbacks(fire)
                            main.postDelayed(fire, at - now)
                            wake?.acquire(minOf(at - now, POWER_EDGE_BURST_CAP_MS) + POWER_EDGE_WAKE_SLACK_MS)
                        }
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Couldn't take the power edge: ${e.javaClass.simpleName}")
                    }
                    return
                }
                // 2026-10-25: the low edge asks that sync for one fix (LowBatteryFix); it catches.
                LowBatteryFix.onBatteryEdge(app, intent?.action)
                gate.onBatterySync(SystemClock.elapsedRealtime())
                try {
                    SyncRunner.request(app, BATTERY_SYNC_REASON)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Couldn't request a sync: ${e.javaClass.simpleName}")
                }
            }
        }
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
                POWER_EDGE_ACTIONS.forEach(::addAction)
            }
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't watch the battery: ${e.javaClass.simpleName}")
        }
    }
}
