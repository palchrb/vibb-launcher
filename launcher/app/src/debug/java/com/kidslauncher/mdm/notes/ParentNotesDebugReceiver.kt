package com.kidslauncher.mdm.notes

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug build only (src/debug, design 162 §13's E2): `--es at 2026-12-17T05:59` moves the notes' clock to that local
 * time today-or-given (the store's [ParentNotesStore.now] only - the glance and Kalender redraw), `--es at now` puts it
 * back. Logcat `ParentNotesDebug`. Exported for `adb shell am broadcast -n ...` but guarded by DUMP (shell has it, apps
 * don't).
 */
class ParentNotesDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val at = intent.getStringExtra("at")
        NotesDebugClock.offset = when (at) {
            null, "now" -> 0L
            else -> try {
                java.time.LocalDateTime.parse(at).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() - System.currentTimeMillis()
            } catch (e: Exception) {
                Log.w(TAG, "--es at YYYY-MM-DDTHH:MM|now")
                return
            }
        }
        Log.i(TAG, "notes' clock offset ${NotesDebugClock.offset} ms")
        ParentNotesStore.policyChanged()
    }

    private companion object {
        const val TAG = "ParentNotesDebug"
    }
}
