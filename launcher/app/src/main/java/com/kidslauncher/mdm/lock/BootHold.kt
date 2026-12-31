package com.kidslauncher.mdm.lock

import android.content.Context
import android.util.Log

private const val LOG_TAG = "BootHold"

/**
 * Design 166 part 1, the boot hold: whether this boot has seen a lock task yet ([seenThisBoot]), an input of every chrome
 * pass ([com.kidslauncher.mdm.server.lockTaskWhileLocked]'s `lockTaskSeenThisBoot`). Until then, with the kiosk on, the
 * status bar stays disabled, so the lock screen after a restart has no pull-down or Quick Settings. Home's
 * `reconcileKioskMode` stamps the boot count when it sees lock task running ([lockTaskSeen]); a chrome pass follows the
 * stamp. Device-protected prefs, like the boot's other stamps. Any thread.
 */
object BootHold {
    private const val PREFS = "boot_hold"
    private const val KEY_BOOT = "lock_task_boot"

    /** Stamped in this process (a boot count that can't be read falls back to this alone). */
    @Volatile
    var seenInProcess = false
        private set

    fun seenThisBoot(context: Context): Boolean {
        if (seenInProcess) return true
        val stored = try {
            prefs(context).getInt(KEY_BOOT, -1)
        } catch (e: Exception) {
            -1
        }
        return lockTaskSeenThisBoot(stored, BootCoverGuard.bootCount(context)).also { if (it) seenInProcess = true }
    }

    /** A lock task runs (Home's `reconcileKioskMode` saw it): stamps this boot once, then a chrome pass. Main thread. */
    fun lockTaskSeen(context: Context) {
        if (seenInProcess) return
        val boot = BootCoverGuard.bootCount(context)
        val stored = try {
            prefs(context).getInt(KEY_BOOT, -1)
        } catch (e: Exception) {
            -1
        }
        seenInProcess = true
        if (lockTaskSeenThisBoot(stored, boot)) return
        if (boot >= 0) {
            try {
                prefs(context).edit().putInt(KEY_BOOT, boot).apply()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't stamp the boot's first lock task: ${e.javaClass.simpleName}")
            }
        }
        Log.i(LOG_TAG, "First lock task of boot $boot")
        PinLockRuntime.requestChromePass(context)
    }

    private fun prefs(context: Context) =
        context.applicationContext.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Design 166 part 1: the [stampedBoot] is this [boot] (`-1` = none, or the count unreadable - then never). */
fun lockTaskSeenThisBoot(stampedBoot: Int, boot: Int): Boolean = boot >= 0 && stampedBoot == boot
