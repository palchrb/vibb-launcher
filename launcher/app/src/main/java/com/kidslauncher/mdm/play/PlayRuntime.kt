package com.kidslauncher.mdm.play

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.kidslauncher.mdm.INSTALL_MODE_NOTIFICATION_ID
import com.kidslauncher.mdm.NOTIFICATION_CHANNEL_INSTALL_MODE
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.BootClock
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.ParentPin
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.TrustedClock
import com.kidslauncher.mdm.server.WindowStart
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.server.dto.InstallModeReport
import com.kidslauncher.mdm.timerules.TimeRuleAlarm
import com.kidslauncher.mdm.timerules.TimeRulesRuntime
import java.time.Instant

import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val LOG_TAG = "PlayRuntime"
private const val PREFS = "play_state"
private const val UNTIL = "install_mode_until"
private const val ELAPSED = "install_mode_elapsed_start"
private const val BOOT = "install_mode_boot"
private const val STORE = "install_mode_store"
private const val ACTION_END_INSTALL_MODE = "com.kidslauncher.mdm.action.END_INSTALL_MODE"

/**
 * The Android side of [PlayPolicy.kt]'s rules (handy step 7): install mode's window (CE prefs
 * `play_state`, `commit()`), the nightly update window from the clock and the screen, and the
 * edges the time-rule alarm must wake for. [AppEnforcer.apply] takes [state]; a change of
 * [PlayState.key] makes `reevaluateLockReasonFromCache` re-apply (screen on/off, the boundary
 * alarm), like a time-rule lock change.
 */
object PlayRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The stored window and its store (design 150 §2.3: one window, Play's or Aurora's); `null` without one. */
    private fun storedWindow(context: Context): Pair<InstallStore, WindowStart>? {
        val p = prefs(context)
        if (!p.contains(UNTIL)) return null
        val store = InstallStore.of(p.getString(STORE, null)) ?: return null
        return store to WindowStart(p.getLong(UNTIL, 0L), p.getLong(ELAPSED, 0L), p.getInt(BOOT, -1))
    }

    /** The store whose window is open now - it ends by itself after 15 minutes by every clock, and on reboot. */
    fun installStore(context: Context): InstallStore? = storedWindow(context)?.takeIf { (_, start) ->
        installModeActive(start, System.currentTimeMillis(), SystemClock.elapsedRealtime(), BootClock.bootCount())
    }?.first

    /** Play's install mode is on. */
    fun installModeActive(context: Context): Boolean = installStore(context) == InstallStore.PLAY

    /** Design 150 §2.3: Aurora's by-hand window is on. */
    fun auroraModeActive(context: Context): Boolean = installStore(context) == InstallStore.AURORA

    /** Whether the drawer may list the Play Store (design 28): install mode, or the override or
     * the pause open. Home's grid also asks [playPackageOnHome] with [installModeActive]. */
    fun storeListable(context: Context): Boolean = playStoreListable(installModeActive(context), overrideActive())

    /** The open window's end, when [store]'s (any store's for `null`). */
    fun windowUntil(context: Context, store: InstallStore? = null): Long? {
        val (stored, start) = storedWindow(context) ?: return null
        return start.untilWallMs.takeIf { (store == null || stored == store) && installStore(context) == stored }
    }

    /** Play's install mode's end, while it is on (the status report's `install_mode`). */
    fun installModeUntil(context: Context): Long? = windowUntil(context, InstallStore.PLAY)

    fun installModeReport(context: Context): InstallModeReport? = installModeUntil(context)?.let { InstallModeReport(it) }

    /** Whether the platform let us suspend the Play Store the last time we tried (`null` = never
     * tried). It refuses for the package verifier, which Play is on GMS phones (step 9 B4). */
    fun storeSuspendable(context: Context): Boolean? {
        val prefs = context.getSharedPreferences(SUSPENDABLE_PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(SUSPENDABLE_KEY)) prefs.getBoolean(SUSPENDABLE_KEY, true) else null
    }

    fun recordStoreSuspendable(context: Context, suspendable: Boolean) {
        val prefs = context.getSharedPreferences(SUSPENDABLE_PREFS, Context.MODE_PRIVATE)
        if (storeSuspendable(context) != suspendable) prefs.edit().putBoolean(SUSPENDABLE_KEY, suspendable).apply()
    }

    private const val SUSPENDABLE_PREFS = "play_store_state"
    private const val SUSPENDABLE_KEY = "suspendable"

    private fun minuteOfDay(): Int = TrustedClock.localNow().let { it.hour * 60 + it.minute }

    private fun screenInteractive(context: Context): Boolean = try {
        context.getSystemService(PowerManager::class.java)?.isInteractive != false
    } catch (e: Exception) {
        true
    }

    fun updateWindowActive(context: Context): Boolean = updateWindowActive(minuteOfDay(), screenInteractive(context))

    fun state(context: Context): PlayState = installStore(context).let { store ->
        PlayState(
            installMode = store == InstallStore.PLAY,
            updateWindow = updateWindowActive(context),
            auroraMode = store == InstallStore.AURORA,
        )
    }

    private fun playStoreInstalled(context: Context): Boolean = try {
        context.packageManager.getApplicationInfo(PLAY_STORE, PackageManager.MATCH_UNINSTALLED_PACKAGES).enabled
    } catch (e: Exception) {
        false
    }

    /** The next install-mode end (either store's) or update-window edge, for the boundary alarm; `null` when the
     * phone isn't managed or has no Play Store (no wakeups for nothing). */
    fun nextEdge(context: Context): Instant? {
        val managed = currentPolicyDecision().policy?.allowlist != null
        val edges = mutableListOf<Instant>()
        // Install mode is a window on the wall clock bounded by elapsed realtime: its end moved onto the decisions'
        // clock, as the update window's edges are.
        windowUntil(context)?.let { edges += Instant.ofEpochMilli(it - System.currentTimeMillis() + TrustedClock.nowMs()) }
        if (managed && playStoreInstalled(context)) {
            val minutes = DEFAULT_UPDATE_WINDOW.minutesToNextEdge(minuteOfDay())
            val startOfMinute = TrustedClock.nowMs() / 60_000L * 60_000L
            edges += Instant.ofEpochMilli(startOfMinute + minutes * 60_000L)
        }
        return edges.minOrNull()
    }

    /**
     * Screen on while the enforced plan has the update window open: suspend the Play Store right
     * here, synchronously (one Binder call), instead of waiting for the background apply that may
     * queue behind a running sync (QA step 7 #8). Not during install mode; the re-check's full
     * apply follows and agrees. Design 119 code QA M1: the login role's Chrome, unhidden for the
     * window's updates, is hidden again here too (install mode or not).
     */
    fun suspendStoreAtScreenOn(context: Context) {
        val enforced = AppEnforcer.lastEnforcedPlayState ?: return
        if (!enforced.updateWindow) return
        try {
            val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            if (currentPolicyDecision().policy?.allowlist == null) return
            if (overrideActive()) return
            val admin = android.content.ComponentName(context, com.kidslauncher.mdm.server.MdmDeviceAdminReceiver::class.java)
            if (AppEnforcer.lastChromeUpdateUnhidden) {
                com.kidslauncher.mdm.logins.LoginWindow.chromeAppeared(context, dpm, admin, updateWindow = false)
            }
            if (installModeActive(context)) return
            dpm.setPackagesSuspended(admin, arrayOf(PLAY_STORE), true)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't suspend the Play Store at screen on", e)
        }
    }

    // Install mode

    private fun overrideActive() = OfflineOverride.isActive() || RestrictionsPause.isActive()

    /** Whether [store]'s window may start now (the PIN is asked afterwards, by the caller). Aurora's needs the update
     * store verified (design 150 §2.1); one store at a time. */
    fun canStart(context: Context, store: InstallStore = InstallStore.PLAY): InstallModeStart {
        val pin = ParentPin.status(context)
        val policy = currentPolicyDecision().policy
        val lock = TimeRulesRuntime.currentLock(context, policy, overrideActive())
        val open = installStore(context)
        return canStartInstallMode(
            appsManaged = policy?.allowlist != null && !overrideActive(),
            pinConfigured = pin.configured,
            pinLockedOut = pin.lockoutMs > 0L,
            timeLocked = lock.locked,
            storeReady = when (store) {
                InstallStore.PLAY -> playStoreInstalled(context)
                InstallStore.AURORA -> AuroraStore.verified(context, policy?.allowlist)
            },
            otherOpen = open != null && open != store,
        )
    }

    /** Starts [store]'s window from [start] - called only by [ParentPin.check] after a correct PIN
     * (asked once [canStart] said OK) and its committed `unlocked` event (design 24 §2). Pins and
     * unsuspends the store (in the background; Aurora's also lifts the install restrictions, design 150 §2.3), then
     * opens it. Any thread. */
    fun startInstallMode(context: Context, start: WindowStart, store: InstallStore) {
        val app = context.applicationContext
        prefs(app).edit()
            .putLong(UNTIL, start.untilWallMs)
            .putLong(ELAPSED, start.elapsedStartMs)
            .putInt(BOOT, start.bootCount)
            .putString(STORE, store.wire)
            .commit()
        Log.i(LOG_TAG, "Install mode (${store.wire}) on until ${Date(start.untilWallMs)}")
        showNotification(app, start.untilWallMs, store)
        scope.launch {
            // Never let an exception reach the crash handler (it would end the call path too).
            try {
                AppEnforcer.applyCurrent(app)
                TimeRuleAlarm.schedule(app)
                // Only once the apply kept the window (Aurora's ends there when it no longer verifies).
                if (installStore(app) == store) {
                    val launch = app.packageManager.getLaunchIntentForPackage(store.packageName)
                    if (launch != null) app.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                // The server logs it (status `install_mode`).
                SyncRunner.request(app, "install_mode")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Starting install mode failed", e)
            }
        }
    }

    /** "End now" (Settings, the notification, the PWA's "Lås igjen"). Expiry and reboot end it by themselves. Aurora's
     * closes here first, before the apply (design 150 §2.4). */
    fun endInstallMode(context: Context) {
        val app = context.applicationContext
        prefs(app).edit().clear().commit()
        AuroraStore.closeNow(app)
        scope.launch {
            try {
                AppEnforcer.applyCurrent(app)
                onInstallModeEnded(app)
                TimeRuleAlarm.schedule(app)
                SyncRunner.request(app, "install_mode_end")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Ending install mode failed", e)
            }
        }
    }

    /** Ends install mode without touching the screen (a time-rule lock began; the lock screen
     * comes up by itself). Any thread. */
    fun cancelInstallMode(context: Context) {
        val app = context.applicationContext
        prefs(app).edit().clear().commit()
        try {
            app.getSystemService(NotificationManager::class.java)?.cancel(INSTALL_MODE_NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't cancel the install-mode notification", e)
        }
    }

    /**
     * After an apply that no longer pins the Play Store: tidy up and bring Home to the front
     * (AOSP finishes tasks that lock task no longer allows - a device check). Background thread;
     * a device owner that is HOME may start activities from the background.
     */
    fun onInstallModeEnded(context: Context) {
        val app = context.applicationContext
        if (installStore(app) == null) prefs(app).edit().clear().commit()
        try {
            app.getSystemService(NotificationManager::class.java)?.cancel(INSTALL_MODE_NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't cancel the install-mode notification", e)
        }
        // A typed HOME start (design 16, QA #1) - as Android's face after its unlock (59d step A).
        com.kidslauncher.mdm.lock.HomeFront.bringAfterUnlock(app, "install mode ended")
    }

    private fun showNotification(context: Context, untilMs: Long, store: InstallStore) {
        try {
            val end = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, InstallModeReceiver::class.java).setAction(ACTION_END_INSTALL_MODE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val time = com.kidslauncher.mdm.ui.ClockFormat.formatUntil(context, untilMs)
            val title = when (store) {
                InstallStore.PLAY -> R.string.notification_install_mode_title
                InstallStore.AURORA -> R.string.notification_aurora_mode_title
            }
            val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_INSTALL_MODE)
                .setSmallIcon(R.drawable.ic_stat_vibb)
                .setContentTitle(context.getString(title, time))
                .setContentText(context.getString(R.string.notification_install_mode_text))
                .setOngoing(true)
                .setSilent(true)
                .setTimeoutAfter(INSTALL_MODE_DURATION_MS)
                .addAction(0, context.getString(R.string.notification_install_mode_end), end)
                .build()
            context.getSystemService(NotificationManager::class.java)?.notify(INSTALL_MODE_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't show the install-mode notification", e)
        }
    }
}

/** "End now" on the install-mode notification - our own explicit PendingIntent only. */
class InstallModeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_END_INSTALL_MODE) return
        PlayRuntime.endInstallMode(context)
    }
}
