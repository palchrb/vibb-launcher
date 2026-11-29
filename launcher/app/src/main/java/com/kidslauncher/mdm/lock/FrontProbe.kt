package com.kidslauncher.mdm.lock

import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import com.kidslauncher.mdm.BuildConfig
import com.kidslauncher.mdm.server.ACTION_LAUNCH_EMERGENCY

/**
 * Design 144 rev 3's measurement probe - debug builds only, never merged (reverted on its branch after the run).
 * At each trigger (the glance's pause, stop, resume; a screen-on; `am broadcast -a me.vibb.probe.FRONT --ei seconds N`)
 * it polls `queryEvents(now - 15 s, now + 1 s)` on its own thread - every 20 ms for the first second, then every 50 ms,
 * for 3 s (or N s) - and logs each new event once: `E <type> <pkg>/<class> st=<stamp - trigger> seen=<read - trigger>
 * lag=<read - stamp> q=<query ms>`, stamps converted to elapsed realtime. It logs Telecom, telephony, keyguard and
 * power state at each change (`S ...`), and every notification post/removal's package, category and full-screen flag
 * (`N ...`, no text). Tag `FrontProbe`.
 */
object FrontProbe {
    private const val TAG = "FrontProbe"
    private const val ACTION = "me.vibb.probe.FRONT"
    private val thread by lazy { HandlerThread("front-probe").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }

    /** The glance now resumed (main thread), for the step-aside probe. */
    @Volatile
    var glanceRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    // Probe thread only.
    private var anchor = 0L
    private var anchorWhy = ""
    private var until = 0L
    private var running = false
    private var lastState = ""
    private val seen = LinkedHashMap<String, Long>()
    private var app: Context? = null
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val act = intent.getStringExtra("act")
            if (act == "back" || act == "finish") {
                // Design 144 rev 4 (M4): can the glance step aside so WM resumes what it covered?
                val glance = glanceRef?.get()
                if (glance == null) {
                    Log.i(TAG, "M $act: no glance")
                } else if (act == "back") {
                    PinLockRuntime.probeHold()
                    val moved = glance.moveTaskToBack(true)
                    Log.i(TAG, "M back: moveTaskToBack=$moved el=${SystemClock.elapsedRealtime()}")
                } else {
                    PinLockRuntime.probeHold()
                    glance.finish()
                    Log.i(TAG, "M finish: isFinishing=${glance.isFinishing} el=${SystemClock.elapsedRealtime()}")
                }
                return
            }
            if (act == "hold") {
                // Design 144 rev 10 (E10, E21): no lock-up and no re-front for N s, so a cover stays in front.
                PinLockRuntime.probeHold(intent.getIntExtra("seconds", 60) * 1000L, lockUp = true)
                Log.i(TAG, "M hold ${intent.getIntExtra("seconds", 60)} s el=${SystemClock.elapsedRealtime()}")
                return
            }
            if (act == "ga") {
                // Design 144 rev 10 (E19): the power menu under the kiosk's lock task needs GLOBAL_ACTIONS.
                try {
                    val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                    val admin = android.content.ComponentName(context, com.kidslauncher.mdm.server.MdmDeviceAdminReceiver::class.java)
                    val now = dpm.getLockTaskFeatures(admin)
                    dpm.setLockTaskFeatures(admin, now or android.app.admin.DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS)
                    Log.i(TAG, "M ga: $now -> ${dpm.getLockTaskFeatures(admin)}")
                } catch (e: Exception) {
                    Log.i(TAG, "M ga refused: ${e.javaClass.simpleName}: ${e.message}")
                }
                return
            }
            if (act == "glance") {
                // Design 144 rev 10 (E19): start the glance now (over whatever is in front).
                try {
                    val start = Intent(context, PinLockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    PinLockRuntime.startOwn(context, start, "probe glance")
                    Log.i(TAG, "M glance start sent el=${SystemClock.elapsedRealtime()}")
                } catch (e: Exception) {
                    Log.i(TAG, "M glance start refused: ${e.javaClass.simpleName}: ${e.message}")
                }
                return
            }
            if (act == "sos") {
                // Can the launcher itself bring a covered SOS screen back (design 144 rev 3 §5)?
                val start = Intent(ACTION_LAUNCH_EMERGENCY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                intent.getStringExtra("pkg")?.let { start.setPackage(it) }
                try {
                    PinLockRuntime.startOwn(context, start, "probe sos")
                    Log.i(TAG, "M sos start sent pkg=${start.`package`} el=${SystemClock.elapsedRealtime()}")
                } catch (e: Exception) {
                    Log.i(TAG, "M sos start refused: ${e.javaClass.simpleName}: ${e.message}")
                }
                return
            }
            trigger(context, "broadcast ${intent.getStringExtra("why") ?: ""}", intent.getIntExtra("seconds", 3) * 1000L)
        }
    }

    fun init(context: Context) {
        if (!BuildConfig.DEBUG || registered) return
        registered = true
        app = context.applicationContext
        try {
            context.applicationContext.registerReceiver(receiver, IntentFilter(ACTION), Context.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            Log.w(TAG, "receiver: ${e.javaClass.simpleName}")
        }
    }

    /** Any thread. */
    fun trigger(context: Context, why: String, durationMs: Long = 3_000L) {
        if (!BuildConfig.DEBUG) return
        init(context)
        val at = SystemClock.elapsedRealtime()
        Log.i(TAG, "T $why el=$at w=${System.currentTimeMillis()}")
        handler.post {
            anchor = at
            anchorWhy = why
            until = maxOf(until, at + durationMs)
            if (!running) {
                running = true
                poll(first = true)
            }
        }
    }

    /** A plain mark (the glance's focus, top-resumed) - no session. */
    fun mark(what: String) {
        if (!BuildConfig.DEBUG) return
        Log.i(TAG, "M $what el=${SystemClock.elapsedRealtime()} w=${System.currentTimeMillis()}")
    }

    fun notification(sbn: StatusBarNotification, posted: Boolean) {
        if (!BuildConfig.DEBUG) return
        val n = sbn.notification
        val el = SystemClock.elapsedRealtime()
        val ago = System.currentTimeMillis() - sbn.postTime
        Log.i(
            TAG,
            "N ${if (posted) "posted" else "removed"} ${sbn.packageName} cat=${n?.category} fsi=${n?.fullScreenIntent != null} " +
                "ongoing=${sbn.isOngoing} ch=${n?.channelId} el=$el postAgo=$ago",
        )
    }

    private fun poll(first: Boolean = false) {
        val context = app ?: run { running = false; return }
        val t0 = SystemClock.elapsedRealtime()
        val offset = System.currentTimeMillis() - t0
        var count = 0
        val fresh = ArrayList<String>()
        try {
            val usm = context.getSystemService(UsageStatsManager::class.java)
            val wall = t0 + offset
            val events = usm?.queryEvents(wall - 15_000L, wall + 1_000L)
            val t1 = SystemClock.elapsedRealtime()
            val e = UsageEvents.Event()
            val same = HashMap<String, Int>()
            while (events != null && events.hasNextEvent()) {
                events.getNextEvent(e)
                count++
                val stampEl = e.timeStamp - offset
                val base = "${e.timeStamp}|${e.eventType}|${e.packageName}|${e.className}"
                val nth = (same[base] ?: 0) + 1
                same[base] = nth
                val key = "$base#$nth"
                if (seen.containsKey(key)) continue
                seen[key] = stampEl
                // The first read of a session shows only the last 3 s before its trigger.
                if (first && stampEl < anchor - 10_000L) continue
                fresh += "E ${typeName(e.eventType)} ${e.packageName}/${e.className ?: "-"} st=${stampEl - anchor} " +
                    "seen=${t1 - anchor} lag=${t1 - stampEl} q=${t1 - t0} el=$stampEl rd=$t1"
            }
            for (line in fresh) Log.i(TAG, line)
            if (count == 0 && first) Log.i(TAG, "E none (q=${t1 - t0}, access=${com.kidslauncher.mdm.timerules.UsageAccess.granted(context)})")
        } catch (e: Exception) {
            Log.w(TAG, "read: ${e.javaClass.simpleName}: ${e.message}")
        }
        val state = state(context)
        if (state != lastState) {
            lastState = state
            Log.i(TAG, "S +${SystemClock.elapsedRealtime() - anchor} ($anchorWhy) $state el=${SystemClock.elapsedRealtime()}")
        }
        val cut = t0 - 60_000L
        val iter = seen.entries.iterator()
        while (iter.hasNext()) if (iter.next().value < cut) iter.remove() else break
        val now = SystemClock.elapsedRealtime()
        if (now >= until) {
            running = false
            Log.i(TAG, "end ($anchorWhy) +${now - anchor}")
            return
        }
        handler.postDelayed({ poll() }, if (now - anchor < 1_000L) 20L else 50L)
    }

    @Suppress("DEPRECATION")
    private fun state(context: Context): String {
        val telecom = context.getSystemService(TelecomManager::class.java)
        val inCall = try { telecom?.isInCall } catch (e: Exception) { null }
        val managed = try { telecom?.isInManagedCall } catch (e: Exception) { null }
        val callState = try {
            context.getSystemService(TelephonyManager::class.java)?.callStateForSubscription
        } catch (e: Exception) {
            null
        }
        val km = context.getSystemService(KeyguardManager::class.java)
        val pm = context.getSystemService(PowerManager::class.java)
        val audio = try { context.getSystemService(AudioManager::class.java)?.mode } catch (e: Exception) { null }
        return "inCall=$inCall managed=$managed callState=$callState audio=$audio kgLocked=${km?.isKeyguardLocked} " +
            "devLocked=${km?.isDeviceLocked} interactive=${pm?.isInteractive}"
    }

    private fun typeName(type: Int): String = when (type) {
        UsageEvents.Event.ACTIVITY_RESUMED -> "RESUMED"
        UsageEvents.Event.ACTIVITY_PAUSED -> "PAUSED"
        UsageEvents.Event.ACTIVITY_STOPPED -> "STOPPED"
        UsageEvents.Event.SCREEN_INTERACTIVE -> "SCREEN_ON"
        UsageEvents.Event.SCREEN_NON_INTERACTIVE -> "SCREEN_OFF"
        UsageEvents.Event.KEYGUARD_SHOWN -> "KEYGUARD_SHOWN"
        UsageEvents.Event.KEYGUARD_HIDDEN -> "KEYGUARD_HIDDEN"
        UsageEvents.Event.FOREGROUND_SERVICE_START -> "FGS_START"
        UsageEvents.Event.FOREGROUND_SERVICE_STOP -> "FGS_STOP"
        UsageEvents.Event.USER_INTERACTION -> "USER_INTERACTION"
        UsageEvents.Event.CONFIGURATION_CHANGE -> "CONFIG"
        UsageEvents.Event.SHORTCUT_INVOCATION -> "SHORTCUT"
        UsageEvents.Event.STANDBY_BUCKET_CHANGED -> "BUCKET"
        else -> "type$type"
    }
}
