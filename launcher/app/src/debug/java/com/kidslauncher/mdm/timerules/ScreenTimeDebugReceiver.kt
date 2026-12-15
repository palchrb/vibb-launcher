package com.kidslauncher.mdm.timerules

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug build only (src/debug, design 161 §12's emulator rows): `--es do oldest` reads `queryEvents(0, now)` and logs
 * the oldest event's time (E5, how far back Android keeps them); `--es do monday` makes the kid's notice read today as
 * this week's Monday until the process ends (E6), `--es do count` counts the due days now. Logcat `ScreenTimeDebug`.
 * Exported for `adb shell am broadcast -n ...` but guarded by DUMP (shell has it, apps don't).
 */
class ScreenTimeDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                when (intent.getStringExtra("do")) {
                    "oldest" -> {
                        val events = ScreenUseHistory.readChecked(app, 0, System.currentTimeMillis())
                        val oldest = events?.minOfOrNull { it.timeMs }
                        Log.i(TAG, "oldest event: ${oldest?.let { java.time.Instant.ofEpochMilli(it) }} of ${events?.size} events")
                    }
                    "monday" -> {
                        ScreenUseHistory.debugMonday = true
                        Log.i(TAG, "the kid's notice reads today as Monday")
                    }
                    "count" -> {
                        ScreenUseHistory.countDue(app)
                        Log.i(TAG, "counted: ${ScreenUseHistory.read(app).days.map { "${it.day.day}=${it.day.totalS}" }}")
                    }
                    else -> Log.w(TAG, "--es do oldest|monday|count")
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    private companion object {
        const val TAG = "ScreenTimeDebug"
    }
}
