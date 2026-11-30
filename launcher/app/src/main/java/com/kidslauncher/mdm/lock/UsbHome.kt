package com.kidslauncher.mdm.lock

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.RestrictionsPause

private const val LOG_TAG = "UsbHome"

/**
 * Design 148 (A): Home over Android's `BlockedAppActivity` right after a power change while unlocked ([usbHomeStep]).
 * Two triggers, either order (the power broadcast can reach us ~0.5 s after Home's pause, `RefrontPolicy.kt` (4i)):
 * Home's pause and the power change; each starts a chain of reads (144's [FrontReads], on its executor) every
 * [USB_HOME_READ_PACE_MS] until the rule says start or done. A newer trigger or Home's resume ends a running chain.
 * Main thread.
 */
object UsbHome {
    private val main = Handler(Looper.getMainLooper())

    private var powerAt: Long? = null
    private var startsSpent = 0
    private var homeResumed = false
    private var homePausedAt: Long? = null

    /** The running chain; a read or a post of an older one is dropped. */
    private var chain = 0

    /** The running chain's trigger (wall ms): only a read that ran since counts ([usbHomeRead], code QA L1). */
    private var chainSince = 0L

    /** `ACTION_POWER_CONNECTED`/`DISCONNECTED` reached us at [atMs] (elapsed): a new budget of starts, unless it is
     * the same plug-in episode ([usbHomeStartsAfterPower]). */
    fun powerChanged(context: Context, atMs: Long) {
        startsSpent = usbHomeStartsAfterPower(powerAt, startsSpent, atMs)
        powerAt = atMs
        look(context)
    }

    fun homePaused(context: Context) {
        homeResumed = false
        homePausedAt = SystemClock.elapsedRealtime()
        look(context)
    }

    fun homeResumed() {
        homeResumed = true
        chain++
    }

    private fun look(context: Context) {
        val app = context.applicationContext
        val mine = ++chain
        chainSince = System.currentTimeMillis()
        // No read outside the window (every Home pause comes here).
        if (step(app, UsbHomeRead.NOT_YET) == UsbHomeStep.READ_AGAIN) read(app, mine)
    }

    private fun read(app: Context, mine: Int) {
        FrontReads.read(app) { state ->
            if (mine != chain) return@read
            val found = usbHomeRead(state, app.packageName, chainSince)
            when (step(app, found)) {
                UsbHomeStep.START -> {
                    startsSpent++
                    chain++
                    Log.i(LOG_TAG, "BlockedAppActivity over Home after a power change: Home over it ($startsSpent/$USB_HOME_STARTS_MAX)")
                    HomeFront.bring(app, "over BlockedAppActivity after a power change", noAnimation = true)
                }
                UsbHomeStep.READ_AGAIN -> main.postDelayed({ if (mine == chain) read(app, mine) }, USB_HOME_READ_PACE_MS)
                UsbHomeStep.DONE -> if (found == UsbHomeRead.BLOCKED && startsSpent >= USB_HOME_STARTS_MAX) {
                    Log.i(LOG_TAG, "BlockedAppActivity over Home again: left ($USB_HOME_STARTS_MAX starts this plug-in)")
                }
            }
        }
    }

    private fun step(app: Context, read: UsbHomeRead): UsbHomeStep {
        // The window first: no preference read or binder call for an ordinary Home pause (code QA nit).
        if (!usbHomeWindow(homeResumed, homePausedAt, powerAt)) return UsbHomeStep.DONE
        return usbHomeStep(
            locked = PinLockRuntime.mode == LockMode.LOCKED,
            kioskOn = LauncherPreferences.mdm().kioskEnabled() && !RestrictionsPause.isActive(),
            interactive = app.getSystemService(PowerManager::class.java)?.isInteractive == true,
            homeResumed = homeResumed,
            homePausedAt = homePausedAt,
            powerAt = powerAt,
            startsSpent = startsSpent,
            nowMs = SystemClock.elapsedRealtime(),
            read = read,
        )
    }
}
