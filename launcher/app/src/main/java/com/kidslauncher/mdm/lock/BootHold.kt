package com.kidslauncher.mdm.lock

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

private const val LOG_TAG = "BootHold"

/** Design 166 part 1 (code QA M2): the boot hold's upper bound, from the first unlock this process saw. */
const val BOOT_HOLD_BOUND_MS = 10 * 60_000L

/** The bound's re-check while the hold stands past it (the keyguard locked, a call live). */
const val BOOT_HOLD_RECHECK_MS = 60_000L

/** Code QA M3/L1: on 14 and 15 `startLockTask` is oneway - the lock-task state is read this long after it. */
const val LOCK_TASK_START_SETTLE_MS = 300L

/**
 * Design 166 part 1, the boot hold: whether this boot has seen a lock task yet ([seenThisBoot]), an input of every chrome
 * pass ([com.kidslauncher.mdm.server.lockTaskWhileLocked]'s `lockTaskSeenThisBoot`). Until then, with the kiosk on, the
 * status bar stays disabled, so the lock screen after a restart has no pull-down or Quick Settings.
 * - Home's `reconcileKioskMode` tells [lockTaskStarted] at every lock-task start it makes (and at a resume that finds
 *   one running before this process stamped): the boot count is stamped once per process, and a chrome pass follows
 *   the first, or any start while the last written value isn't `true` (code QA M3), so the stored value is `true` again
 *   inside the kiosk and a hard cut boots held.
 * - A self-update holds it again ([forget], from the update fence's commit path; code QA M1): the new process holds
 *   until its own first lock task.
 * - The bound (code QA M2, [bootHoldExpired]): [BOOT_HOLD_BOUND_MS] after the first unlock this process saw
 *   ([unlocked]), with the kiosk on, still no lock task this boot, no call live and the keyguard gone, the hold ends
 *   ([release]): a kiosk whose lock task never starts falls back to the status bar of before part 1.
 * Device-protected prefs, like the boot's other stamps.
 */
object BootHold {
    private const val PREFS = "boot_hold"
    private const val KEY_BOOT = "lock_task_boot"

    private val main = Handler(Looper.getMainLooper())

    /** Stamped (or released) in this process (a boot count that can't be read falls back to this alone). */
    @Volatile
    var seenInProcess = false
        private set

    /** The first unlock this process saw (elapsed realtime); the bound counts from it. Main thread. */
    private var unlockedAtMs: Long? = null

    /** Any thread. */
    fun seenThisBoot(context: Context): Boolean {
        if (seenInProcess) return true
        return lockTaskSeenThisBoot(stored(context), BootCoverGuard.bootCount(context)).also { if (it) seenInProcess = true }
    }

    /** Code QA L3: the prefs loaded off the main thread at the process start. */
    fun warm(context: Context) {
        seenThisBoot(context)
    }

    /**
     * Home started lock task, or found it running before this process stamped. On 14 and 15 the start is oneway, so the
     * state is read [LOCK_TASK_START_SETTLE_MS] later ([lockTaskStartIsOneway]). Main thread.
     */
    fun lockTaskStarted(context: Context) {
        val app = context.applicationContext
        if (lockTaskStartIsOneway(Build.VERSION.SDK_INT)) {
            main.postDelayed({ afterStart(app) }, LOCK_TASK_START_SETTLE_MS)
        } else {
            afterStart(app)
        }
    }

    private fun afterStart(app: Context) {
        if (!LockTaskChrome.lockTaskRunning(app)) return
        val stamp = stamp(app)
        when {
            // Emulator gate F2: the boot's first lock task collapses a shade left open over it, then the pass.
            stamp == Stamp.BOOT -> PinLockRuntime.firstLockTaskPass(app)
            lockTaskStartPassDue(stamp != Stamp.NONE, LockTaskChrome.statusBarLastWritten) -> PinLockRuntime.requestChromePass(app)
        }
    }

    /** What a lock-task start stamped: nothing new, the process's first, or the boot's first. */
    private enum class Stamp { NONE, PROCESS, BOOT }

    /** This boot's stamp, once per process. */
    private fun stamp(app: Context): Stamp {
        if (seenInProcess) return Stamp.NONE
        seenInProcess = true
        val boot = BootCoverGuard.bootCount(app)
        if (lockTaskSeenThisBoot(stored(app), boot)) return Stamp.PROCESS
        write(app, boot)
        Log.i(LOG_TAG, "First lock task of boot $boot")
        return Stamp.BOOT
    }

    /**
     * Code QA M1: right before a self-update's commit - the stored stamp goes, so the new process holds the status bar
     * until its own first lock task. This process keeps its own [seenInProcess] (a commit that fails changes nothing
     * here). Never throws.
     */
    fun forget(context: Context) {
        try {
            prefs(context).edit().remove(KEY_BOOT).commit()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't clear the boot's stamp: ${e.javaClass.simpleName}")
        }
    }

    /** The keyguard is gone (`USER_PRESENT`, or the process started unlocked): the bound starts, once. Main thread. */
    fun unlocked(context: Context) {
        if (seenInProcess || unlockedAtMs != null) return
        unlockedAtMs = SystemClock.elapsedRealtime()
        val app = context.applicationContext
        main.postDelayed({ checkBound(app) }, BOOT_HOLD_BOUND_MS)
    }

    private fun checkBound(app: Context) {
        if (seenInProcess) return
        val expired = try {
            bootHoldExpired(
                kioskOn = LockTaskChrome.kioskOn,
                seenThisBoot = seenThisBoot(app),
                callLive = BootHome.callLive(app),
                keyguardLocked = KeyguardCover.keyguardLockedNow(app),
                unlockedAtMs = unlockedAtMs,
                nowMs = SystemClock.elapsedRealtime(),
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Boot hold bound check failed: ${e.javaClass.simpleName}")
            false
        }
        if (expired) {
            release(app)
        } else if (!seenInProcess) {
            main.postDelayed({ checkBound(app) }, BOOT_HOLD_RECHECK_MS)
        }
    }

    /** The bound passed: this boot counts as seen, and a chrome pass gives the status bar back. */
    private fun release(app: Context) {
        seenInProcess = true
        val boot = BootCoverGuard.bootCount(app)
        write(app, boot)
        Log.i(LOG_TAG, "boot hold released: no lock task 10 min after the unlock")
        PinLockRuntime.requestChromePass(app)
    }

    private fun write(app: Context, boot: Int) {
        if (boot < 0) return
        try {
            prefs(app).edit().putInt(KEY_BOOT, boot).apply()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't stamp the boot: ${e.javaClass.simpleName}")
        }
    }

    private fun stored(context: Context): Int = try {
        prefs(context).getInt(KEY_BOOT, -1)
    } catch (e: Exception) {
        -1
    }

    private fun prefs(context: Context) =
        context.applicationContext.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Design 166 part 1: the [stampedBoot] is this [boot] (`-1` = none, or the count unreadable - then never). */
fun lockTaskSeenThisBoot(stampedBoot: Int, boot: Int): Boolean = boot >= 0 && stampedBoot == boot

/** Code QA L1: `startLockTask` is oneway on 14 and 15 (as the stop, [stopIsOneway]); synchronous from 16. */
fun lockTaskStartIsOneway(sdk: Int): Boolean = sdk < 36

/**
 * Code QA M3: a chrome pass after a lock-task start - after this process's [first] stamp, or whenever the status bar's
 * [lastWritten] value isn't `true` (`null` = unknown), so the stored value is `true` again inside the kiosk.
 */
fun lockTaskStartPassDue(first: Boolean, lastWritten: Boolean?): Boolean = first || lastWritten != true

/**
 * Code QA M2: the boot hold ends [BOOT_HOLD_BOUND_MS] after the first unlock this process saw ([unlockedAtMs], `null` =
 * none yet) - with the kiosk on, no lock task this boot yet, no call live and the keyguard gone.
 */
fun bootHoldExpired(
    kioskOn: Boolean,
    seenThisBoot: Boolean,
    callLive: Boolean,
    keyguardLocked: Boolean,
    unlockedAtMs: Long?,
    nowMs: Long,
): Boolean =
    kioskOn && !seenThisBoot && !callLive && !keyguardLocked && unlockedAtMs != null && nowMs - unlockedAtMs >= BOOT_HOLD_BOUND_MS
