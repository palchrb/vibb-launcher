package com.kidslauncher.mdm.lock

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.ChromeWrite
import com.kidslauncher.mdm.server.LockTaskSetting
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.StatusBarLatch
import com.kidslauncher.mdm.server.UpdateFence
import com.kidslauncher.mdm.server.chromeWriteOrder
import com.kidslauncher.mdm.server.ruleClocksIn
import com.kidslauncher.mdm.server.statusBarAtShutdown
import com.kidslauncher.mdm.server.fallbackKioskPackages
import com.kidslauncher.mdm.server.lockTaskWhileLocked
import com.kidslauncher.mdm.server.unpinFeatures

private const val LOG_TAG = "LockTaskChrome"

/**
 * The one place that sets lock-task packages and features, the status bar and
 * `DISALLOW_CREATE_WINDOWS` (handy step 10). [AppEnforcer.apply] hands over the plan
 * ([applyPlan]); [PinLockRuntime] calls [refresh] when LOCKED begins or ends - fast single DPM
 * calls outside apply()'s lock, both synchronized here, and both through the pure
 * [lockTaskWhileLocked], so neither can undo the other. Since step 11 the update fence is an
 * input too ([UpdateFence.fenced], [fenceChanged]): the status bar is off while LOCKED or fenced. Design 166 part 1:
 * and, with the kiosk on, while a lock task runs or none has yet this boot ([BootHold], [atShutdown]).
 * Since design 17 a VoIP call's pinned package ([VoipCalls.pinnedPackage]) is one more input of the
 * kiosk-off lock list; [VoipCalls] calls [refresh] whenever it changes.
 * Debug builds only: `LockTaskDebug.adjust` puts the design 16d emulator override on top of the
 * computed setting right before the writes (src/debug, docs/testing/emulator.md §6e); in release it
 * returns the setting unchanged (src/release) - this object stays the only writer either way.
 * Design 16d decision 1: [healStatusBar] flips SYSTEM_INFO for a moment and [endStatusBarHeal]
 * writes the computed features back, so SystemUI gets lock task's status-bar flags again
 * ([statusBarHealFeatures]) - the same pass, only its lock-task features write differs.
 * Design 105 §2.2: the plan's rule clock pins ([EnforcementPlan.ruleClockPins]) and the screen ([screenChanged]) are
 * inputs too - the clocks are in the kiosk's list during a rule only while LOCKED or dark ([clockDark]).
 */
object LockTaskChrome {

    private data class Plan(
        val kioskPackages: Set<String>?,
        val features: Int,
        val restrictCreateWindows: Boolean,
        val recentsPin: String?,
        val ruleClockPins: Set<String> = emptySet(),
    )

    /** The last plan from apply() in this process (`null` until the first apply). Written under the monitor; read outside
     * it too ([hasPlan], [ruleClockPins]). */
    @Volatile
    private var plan: Plan? = null
    @Volatile
    private var helpers: Set<String>? = null
    /** The permission controller, pinned next to a VoIP call's app (design 17); resolved off the
     * main thread at init. */
    @Volatile
    private var voipHelpers: Set<String>? = null
    private val statusBar = StatusBarLatch()

    /** A status-bar heal's flip is up ([healStatusBar]) until a pass writes the computed features. */
    @Volatile
    private var healFlip: HealFlip? = null

    /** [applyPlan]'s helper lookups are numbered: resolved outside the monitor, only the newest is
     * kept (qa-16c-code #1). */
    private val helperTickets = java.util.concurrent.atomic.AtomicLong()
    private var helpersTicket = 0L

    /** The last LOCKED pass with the kiosk off had no kiosk-off helpers cached (it pinned our
     * package alone): a pass that may resolve them should follow ([PinLockRuntime]). */
    @Volatile
    var helpersMissing = false
        private set

    /**
     * The recents provider the kiosk pins (qa-16d-code #1): out of the list while LOCKED, back in on
     * the UNLOCKED edge. From the plan; before the first apply in this process from
     * [prefetchRecentsPin] (never resolved under the monitor). `null` = none or not known yet.
     */
    @Volatile
    private var recentsPin: String? = null
    @Volatile
    private var recentsPinKnown = false

    /** Design 105 §2.2: the last screen-on (elapsed realtime) - [ruleClocksIn]'s settle; `null` from a screen-off until
     * the next screen-on (code QA L1), and until [PinLockRuntime] notes the process's start. */
    @Volatile
    private var screenOnAtMs: Long? = null

    /** Design 105 (QA L3): the last plan's rule clock pins as stored ([storeClockPins]), for the passes before the first
     * apply in this process; read once. */
    @Volatile
    private var storedClockPins: Set<String>? = null

    /** Who holds a route window ([routeWindow]): design 98's Flymodus route, design 122's Bluetooth pairing window. */
    enum class RouteOwner { AIRPLANE, BT_PAIRING }

    /** Design 98 §2.2 step 4: Settings for a Flymodus turn-on's window - an input set and cleared
     * only by [com.kidslauncher.mdm.assistant.AirplaneRoute] through [routeWindow]. Design 122: the Bluetooth pairing
     * window ([com.kidslauncher.mdm.server.BtPairingWindow]) holds its own entry, so neither window's close ends the
     * other's. Never pinned while LOCKED. Under the monitor. */
    private val routePins = mutableMapOf<RouteOwner, String>()

    /** The package the open windows pin (both pin Settings), `null` = none. Under the monitor. */
    private val routePin: String? get() = routePins.values.firstOrNull()

    /** The window's close is in its first pass ([routeWindow]): Settings out, the shade still blocked. Under the monitor. */
    private var routeClosing = false

    /** [owner]'s window opens ([pkg]) or closes (`null`): one pass now - the last close two (Q99-H1: a pass writes the
     * features before the list, so the first takes Settings out with the shade still blocked, the second gives the shade
     * back; seen on the emulator, docs/testing/emulator.md §6am "Addendum"). Any thread but main. Only from a plan: a
     * pass without one reads the platform's list back and couldn't take Settings out again, so it opens nothing (returns
     * false - the route then refuses). */
    fun routeWindow(context: Context, pkg: String?, owner: RouteOwner = RouteOwner.AIRPLANE): Boolean = synchronized(this) {
        if (plan == null) {
            routePins.remove(owner)
            return false
        }
        val wasOpen = routePins.isNotEmpty()
        if (pkg == null) routePins.remove(owner) else routePins[owner] = pkg
        if (pkg == null && wasOpen && routePins.isEmpty()) {
            routeClosing = true
            try {
                applyNow(context)
            } finally {
                routeClosing = false
            }
        }
        applyNow(context)
        true
    }

    /**
     * Design 105 §2.2: the screen came on ([on], at [atMs], elapsed realtime) or went off (cleared, code QA L1) -
     * [PinLockRuntime]'s screen receiver and its start, main thread. Only notes it; the caller runs the passes (at a
     * screen-off at once, at every screen-on once [ALARM_SCREEN_SETTLE_MS] has passed - code QA M1).
     */
    fun screenChanged(on: Boolean, atMs: Long) {
        screenOnAtMs = if (on) atMs else null
    }

    /** Design 105 §3: the clocks a time rule keeps out of the kiosk's list while unlocked and lit - the plan's, before the
     * first apply the stored ones. The time-rule screen neither sends their ringing screen nor offers them as rows. */
    val ruleClockPins: Set<String>
        get() = plan?.ruleClockPins ?: storedPins()

    private fun storedPins(): Set<String> = storedClockPins ?: try {
        LauncherPreferences.mdm().ruleClockPins().orEmpty().split(',').filter { it.isNotBlank() }.toSet()
    } catch (e: Exception) {
        emptySet()
    }.also { storedClockPins = it }

    /** The plan's pins kept for a later process's first passes - written only when they changed. */
    private fun storeClockPins(pins: Set<String>) {
        if (pins == storedPins()) return
        storedClockPins = pins
        try {
            LauncherPreferences.mdm().ruleClockPins(pins.sorted().joinToString(","))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't store the rule clock pins", e)
        }
    }

    /** [ruleClocksIn] now: the screen off or not settled, or Android's keyguard locked. */
    private fun dark(context: Context): Boolean {
        val interactive = try {
            context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
        } catch (e: Exception) {
            true
        }
        val keyguardLocked = try {
            context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked ?: true
        } catch (e: Exception) {
            true
        }
        return ruleClocksIn(interactive, screenOnAtMs, SystemClock.elapsedRealtime(), keyguardLocked)
    }

    /** Whether the kiosk is on as far as we know (the plan, else the last pinned state). */
    val kioskOn: Boolean
        get() = plan?.let { it.kioskPackages != null } ?: LauncherPreferences.mdm().kioskEnabled()

    fun applyPlan(
        context: Context,
        kioskPackages: Set<String>?,
        features: Int,
        restrictCreateWindows: Boolean,
        recentsPin: String?,
        pinLockHelpers: () -> Set<String>,
        ruleClockPins: Set<String> = emptySet(),
    ) {
        // Resolved on apply's background thread whenever the kiosk is off, so the screen-off fast
        // path never has to query PackageManager - and before taking the monitor (qa-16c-code #1):
        // a LOCKED pass the lock waits for must never wait for PackageManager work.
        val ticket = helperTickets.incrementAndGet()
        // Also with the kiosk on, so a kiosk turned off has them cached.
        val resolved = runCatching(pinLockHelpers).getOrNull()
        synchronized(this) {
            plan = Plan(kioskPackages, features, restrictCreateWindows, recentsPin, ruleClockPins)
            storeClockPins(ruleClockPins)
            this.recentsPin = recentsPin
            recentsPinKnown = true
            if (resolved != null && ticket > helpersTicket) {
                helpers = resolved
                helpersTicket = ticket
            }
            applyNow(context)
        }
        // E7 M2: a resumed lock re-runs its entry check when this policy turned the kiosk or Android's face on or off
        // (AppEnforcer set the face just before) - not only at the next resume.
        PinLockRuntime.chromePassLanded()
    }

    /**
     * Design 150 §2.4 (code QA M1): [drop] leaves lock task's list and this process's plan at once - Aurora and the
     * package installer once its window is closed, without waiting for the next apply (a reboot mid-window keeps the
     * platform's list). Only while [anchor] is on the list (they are pinned together); never empties the list (an unpin
     * is [writeLockTask]'s ordered step) and never adds. Never throws.
     */
    fun dropPins(context: Context, anchor: String, drop: Set<String>) {
        synchronized(this) {
            plan = plan?.let { p -> if (p.kioskPackages?.contains(anchor) == true) p.copy(kioskPackages = p.kioskPackages - drop) else p }
            try {
                val dpm = dpm(context) ?: return
                val admin = admin(context)
                val pinned = dpm.getLockTaskPackages(admin)
                if (anchor !in pinned) return
                val kept = pinned.filterNot { it in drop }
                if (kept.isEmpty()) return
                dpm.setLockTaskPackages(admin, kept.toTypedArray())
                Log.i(LOG_TAG, "Dropped $drop from lock task's list")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't drop $drop from lock task's list", e)
            }
        }
    }

    /** Resolves the kiosk-off lock helpers ahead of the first screen-off (background thread). */
    fun prefetchHelpers(context: Context) {
        if (voipHelpers == null) {
            runCatching { com.kidslauncher.mdm.server.AppEnforcer.resolveVoipHelpers(context) }.getOrNull()
                ?.let { resolved -> synchronized(this) { if (voipHelpers == null) voipHelpers = resolved } }
        }
        if (helpers != null) return
        val resolved = runCatching { com.kidslauncher.mdm.server.AppEnforcer.resolvePinLockHelpers(context) }.getOrNull() ?: return
        synchronized(this) { if (helpers == null) helpers = resolved }
    }

    /** The kiosk's recents pin for the passes before the first apply in this process (background thread). */
    fun prefetchRecentsPin(context: Context) {
        if (recentsPinKnown) return
        val resolved = runCatching { com.kidslauncher.mdm.server.AppEnforcer.resolveRecentsPin(context) }.getOrNull() ?: return
        synchronized(this) {
            if (!recentsPinKnown) {
                recentsPin = resolved
                recentsPinKnown = true
            }
        }
    }

    /** A VoIP call's package to keep pinned while LOCKED with the kiosk off, plus its helpers
     * (cached - resolved outside the monitor, [prefetchHelpers]/[refresh]). */
    private fun voipPackages(): Set<String> {
        val pkg = VoipCalls.pinnedPackage ?: return emptySet()
        return setOf(pkg) + voipHelpers.orEmpty()
    }

    /**
     * After a LOCKED/not-LOCKED change, or a VoIP pin change. A LOCKED pass runs on the main thread
     * right after the lock's start, so the lock resumes only once the chrome is in place
     * (qa-16c-code #1) - then [resolveMissing] is false: no PackageManager work, a missing helper
     * set is left out ([helpersMissing]). Any other caller may resolve them first - outside the
     * monitor. Every pass reads the lock state under the monitor, so the newest one wins.
     */
    fun refresh(context: Context, resolveMissing: Boolean = true) {
        // Only what a LOCKED kiosk-off pass pins (the helpers, a VoIP call's permission controller).
        if (resolveMissing && PinLockRuntime.chromeLocked && !kioskOn) prefetchHelpers(context)
        synchronized(this) {
            if (plan == null) {
                // No apply in this process yet: the platform state is the base. The features are
                // only ever reduced from it while locked; an unlock asks for an apply to restore them.
                applyFallback(context)
            } else {
                applyNow(context)
            }
        }
    }

    /**
     * Design 16d decision 1: a status-bar heal's first write - this pass's lock-task features with
     * SYSTEM_INFO flipped ([statusBarHealFeatures]), only while something is pinned. The caller
     * waits [HealTrigger.flipMs] outside the monitor and then calls [endStatusBarHeal].
     * Returns whether the flip is up. Background thread.
     */
    fun healStatusBar(context: Context, trigger: HealTrigger): Boolean = synchronized(this) {
        if (plan == null) applyFallback(context, trigger) else applyNow(context, trigger)
    }

    /**
     * Design 59b R2 (code QA L1, [statusBarHealKind]'s DISABLE_TOGGLE): `setStatusBarDisabled` written off and on
     * again, at once, so SystemUI is sent DPM's disable flags anew - only while the pass wants the status bar off
     * (LOCKED, fenced, or design 166's boot hold: [statusBarWanted]). The "on" write is tried twice; if both fail the
     * latch is cleared and a normal pass runs, which writes it again (the shade must never stay open). Returns whether
     * both writes went through. Background thread; the screen off, or one of the process start's heals.
     */
    fun healStatusBarDisable(context: Context): Boolean = synchronized(this) {
        val dpm = dpm(context) ?: return false
        // The off write must never be the last one at the shutdown (code QA L2).
        if (BootCover.shuttingDown) return false
        if (currentPass(context)?.setting?.statusBarDisabled != true) return false
        val admin = admin(context)
        val off = try {
            dpm.setStatusBarDisabled(admin, false)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Status bar disable heal: the off write failed", e)
            false
        }
        if (!off) return false
        statusBar.invalidate()
        repeat(2) {
            try {
                if (dpm.setStatusBarDisabled(admin, true)) {
                    statusBar.written(true)
                    Log.i(LOG_TAG, "Status bar disable heal (no lock task): written off and on")
                    return true
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Status bar disable heal: the on write failed", e)
            }
        }
        if (plan == null) applyFallback(context) else applyNow(context)
        false
    }

    /** The heal's second write: a normal pass, unless one has written the features since. */
    fun endStatusBarHeal(context: Context) {
        if (healFlip != null) refresh(context)
    }

    /** The update fence went up or was released (qa-11-design.md #4): the next pass writes the
     * status bar whatever the latch remembers. Any thread. */
    fun fenceChanged(context: Context) {
        statusBar.invalidate()
        refresh(context)
    }

    private fun admin(context: Context) = ComponentName(context, MdmDeviceAdminReceiver::class.java)

    private fun dpm(context: Context): DevicePolicyManager? =
        context.getSystemService(DevicePolicyManager::class.java)?.takeIf { it.isDeviceOwnerApp(context.packageName) }

    /** The kiosk-off helpers for a LOCKED pass - the cache only, never resolved under the monitor. */
    private fun lockHelpers(locked: Boolean, kioskOn: Boolean): Set<String> {
        val wanted = locked && !kioskOn
        val cached = helpers
        helpersMissing = wanted && cached == null
        return if (wanted) cached.orEmpty() else emptySet()
    }

    /** A pass's computed setting, with the inputs [apply] needs. */
    private data class Pass(val setting: LockTaskSetting, val kioskOn: Boolean, val locked: Boolean)

    /** A pass from the plan; with [heal] only a heal's flip ([healStatusBar]) - whether it is up. */
    private fun applyNow(context: Context, heal: HealTrigger? = null): Boolean {
        val dpm = dpm(context) ?: return false
        val (setting, kioskOn, locked) = planPass(context) ?: return false
        return apply(context, dpm, setting, heal, kioskOn = kioskOn, locked = locked)
    }

    /** The setting from the plan (`null` before the first apply in this process). */
    private fun planPass(context: Context): Pass? {
        val current = plan ?: return null
        val locked = PinLockRuntime.chromeLocked
        val kioskOn = current.kioskPackages != null
        val setting = lockTaskWhileLocked(
            current.kioskPackages, current.features, current.restrictCreateWindows, locked, context.packageName,
            lockHelpers(locked, kioskOn),
            fenced = UpdateFence.fenced,
            voipPackages = if (locked && !kioskOn) voipPackages() else emptySet(),
            recentsPin = current.recentsPin,
            routePin = routePin,
            routeClosing = routeClosing,
            ruleClockPins = current.ruleClockPins,
            dark = current.ruleClockPins.isNotEmpty() && dark(context),
            lockTaskRunning = kioskOn && !locked && lockTaskRunning(context),
            lockTaskSeenThisBoot = !kioskOn || locked || BootHold.seenThisBoot(context),
        )
        return Pass(setting, kioskOn, locked)
    }

    /** A pass without a plan, from the platform's state ([fallbackPass]). */
    private fun applyFallback(context: Context, heal: HealTrigger? = null): Boolean {
        val dpm = dpm(context) ?: return false
        val (setting, kioskOn, locked) = fallbackPass(context, dpm)
        return apply(context, dpm, setting, heal, kioskOn = kioskOn, locked = locked)
    }

    /** The setting without a plan, from the platform's state ([healBase]: a heal's flip reads as its original). */
    private fun fallbackPass(context: Context, dpm: DevicePolicyManager): Pass {
        val admin = admin(context)
        val locked = PinLockRuntime.chromeLocked
        val kiosk = LauncherPreferences.mdm().kioskEnabled()
        val packages = try {
            dpm.getLockTaskPackages(admin).toSet()
        } catch (e: Exception) {
            emptySet()
        }
        val features = try {
            healBase(dpm.getLockTaskFeatures(admin), healFlip)
        } catch (e: Exception) {
            0
        }
        val createWindows = try {
            dpm.getUserRestrictions(admin).getBoolean(UserManager.DISALLOW_CREATE_WINDOWS)
        } catch (e: Exception) {
            false
        }
        // A LOCKED pass took the recents pin out; unlocked it goes back in (qa-16d-code #1).
        val pin = recentsPin
        // Design 105 (QA L3): the stored rule clock pins out unlocked and lit, in while LOCKED or dark.
        val clockPins = storedPins()
        val clocksIn = clockPins.isNotEmpty() && (locked || dark(context))
        val setting = lockTaskWhileLocked(
            if (kiosk) fallbackKioskPackages(packages, pin, features, clockPins, clocksIn) else null,
            features,
            // Unlocking without a plan keeps whatever is set; the apply that follows corrects it.
            restrictCreateWindows = createWindows,
            locked = locked,
            ownPackage = context.packageName,
            lockHelpers = lockHelpers(locked, kiosk),
            fenced = UpdateFence.fenced,
            voipPackages = if (locked && !kiosk) voipPackages() else emptySet(),
            recentsPin = pin,
            // Design 166 part 1: the kiosk-on case holds the status bar as a plan's pass does.
            lockTaskRunning = kiosk && !locked && lockTaskRunning(context),
            lockTaskSeenThisBoot = !kiosk || locked || BootHold.seenThisBoot(context),
        )
        return Pass(setting, kiosk, locked)
    }

    /** This pass's computed setting (from the plan, or without one from the platform). Under the monitor. */
    private fun currentPass(context: Context): Pass? {
        val dpm = dpm(context) ?: return null
        return planPass(context) ?: fallbackPass(context, dpm)
    }

    /**
     * Design 166 part 1 ([statusBarHealKind]'s `barDisabled`): whether a pass now wants the status bar disabled - LOCKED,
     * fenced, or the kiosk's boot hold. `false` when not the Device Owner. Background thread.
     */
    fun statusBarWanted(context: Context): Boolean = synchronized(this) {
        currentPass(context)?.setting?.statusBarDisabled == true
    }

    /**
     * Design 166 part 1: at `ACTION_SHUTDOWN` with the kiosk on, the status bar's stored disable is written `true`, so
     * the next boot starts held (Android re-applies the stored value at boot) even after a pass outside lock task wrote
     * `false`; the status bar then stays disabled from the shutdown until the boot's first lock task. Not under the
     * monitor: a pass running at the shutdown must not hold the broadcast up; a pass after it never writes `false` with
     * the kiosk on ([statusBarAtShutdown], [BootCover.shuttingDown], set first in the same receiver). From BootCover's
     * shutdown receiver.
     */
    fun atShutdown(context: Context) {
        val dpm = dpm(context) ?: return
        if (!LauncherPreferences.mdm().kioskEnabled()) return
        if (dpm.setStatusBarDisabled(admin(context), true)) {
            statusBar.written(true)
            Log.i(LOG_TAG, "Shutdown: the status bar held for the next boot")
        }
    }

    /**
     * Design 166 part 1 (emulator gate F2): at the boot's first lock task, an open notification shade collapsed - this
     * pass's lock-task features without NOTIFICATIONS ([shadeCollapseFeatures]), kept as a heal's flip ([healFlip]), so
     * a pass without a plan reads the original back; the caller waits [STATUS_BAR_HEAL_FLIP_MS] outside the monitor and
     * runs a pass, which writes the computed features again. Returns whether the flip is up. Background thread.
     */
    fun collapseShade(context: Context): Boolean = synchronized(this) {
        val dpm = dpm(context) ?: return false
        val pass = currentPass(context) ?: return false
        val setting = LockTaskDebug.adjust(context, pass.setting)
        val flipped = shadeCollapseFeatures(setting) ?: return false
        try {
            dpm.setLockTaskFeatures(admin(context), flipped)
            healFlip = HealFlip(setting.features, flipped)
            Log.i(LOG_TAG, "First lock task: lock-task features ${setting.features} -> $flipped written, back in $STATUS_BAR_HEAL_FLIP_MS ms")
            true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "First lock task: the shade collapse failed", e)
            false
        }
    }

    /** The status bar's value last written (`null` = unknown) - [BootHold.lockTaskStarted]'s pass check. */
    val statusBarLastWritten: Boolean? get() = statusBar.last

    /** Any lock task runs now; unreadable counts as running (the status bar then stays disabled). */
    fun lockTaskRunning(context: Context): Boolean = try {
        context.getSystemService(android.app.ActivityManager::class.java)?.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
    } catch (e: Exception) {
        true
    }

    /**
     * The writes in [chromeWriteOrder]: a LOCKED pass blocks the shade and overlays first. With
     * [heal], only the heal's flip of the lock-task features ([writeHealFlip]); returns whether it
     * is up (`false` for every other pass).
     */
    private fun apply(context: Context, dpm: DevicePolicyManager, computed: LockTaskSetting, heal: HealTrigger?, kioskOn: Boolean, locked: Boolean): Boolean {
        val setting = LockTaskDebug.adjust(context, computed)
        val admin = admin(context)
        if (heal != null) return writeHealFlip(dpm, admin, setting, heal)
        for (write in chromeWriteOrder(locked)) {
            when (write) {
                // Design 166 part 1 (code QA L2): never `false` with the kiosk on once the shutdown is under way.
                ChromeWrite.STATUS_BAR -> writeStatusBar(dpm, admin, statusBarAtShutdown(setting.statusBarDisabled, kioskOn, BootCover.shuttingDown))
                ChromeWrite.CREATE_WINDOWS -> writeCreateWindows(dpm, admin, setting.createWindowsBlocked)
                ChromeWrite.LOCK_TASK -> if (writeLockTask(context, dpm, admin, setting, kioskOn)) healFlip = null
            }
        }
        return false
    }

    /** Whether the features were written and verified (a heal's flip is gone then). */
    private fun writeLockTask(context: Context, dpm: DevicePolicyManager, admin: ComponentName, setting: LockTaskSetting, kioskOn: Boolean): Boolean {
        val mdm = LauncherPreferences.mdm()
        val packages = setting.packages
        if (packages == null) {
            // The app block goes first, in a write of its own ([unpinFeatures], emulator.md §6af):
            // emptying the list makes the system restart Home inside that very call, while lock task
            // still reads LOCKED and the old features still stand - with the block bit that start
            // became BlockedAppActivity, which locked the phone to "App is not available".
            val blockLifted = liftAppBlock(dpm, admin)
            // The stored switch goes off before the list is emptied too, not after: the Home the
            // system restarts in that call resumes while the call is still running, and with the
            // switch still on its reconcileKioskMode() asked for lock task with nothing allow-listed
            // - Android's screen-pinning request, in the middle of a pause (§6af, the second race).
            val wasOn = mdm.kioskEnabled()
            mdm.kioskEnabled(false)
            // Design 141 §3.1: Home, the lock-task root, stops lock task first - from the root that clears every other
            // locked task, a leftover BlockedAppActivity task (LAUNCHABLE_PRIV, which the emptying never removes)
            // included, so the emptying finds nothing locked and Home isn't restarted. After the switch: Home, resumed
            // by the clear of the task in front, must read it off. Only while LOCKED (HomeRootStop.stop).
            val stopAnswer = HomeRootStop.stop(context)
            // §3.4: no Home in this process with the screen on - Home is brought and the list waits for its root stop.
            if (HomeRootStop.step(context, stopAnswer) != UnpinStep.EMPTY) return false
            // §3.5: on 14 and 15 Home's stop is oneway - wait (bounded) for it to land, or the emptying can get there
            // first, remove Home's root task and leave a blocked task locked alone (emulator.md §6cg F1).
            HomeRootStop.settle(context)
            try {
                dpm.setLockTaskPackages(admin, emptyArray())
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to unpin kiosk state", e)
                // Still pinned: the switch and the block come back with it.
                if (wasOn) mdm.kioskEnabled(true)
                if (blockLifted != null) {
                    try {
                        dpm.setLockTaskFeatures(admin, blockLifted)
                    } catch (e2: Exception) {
                        Log.w(LOG_TAG, "Failed to put the app block back after a failed unpin", e2)
                    }
                }
            }
            // §3.3: lock task still on 1 s later and not ours - one retry, then a log line.
            HomeRootStop.afterUnpin(context, stopAnswer)
        } else if (!applyLockTaskFeaturesVerified(dpm, admin, setting.features)) {
            // Order matters (the boot-deadlock incident in CLAUDE.md): setLockTaskFeatures, which
            // carries the keyguard bit, must be verified *before* setLockTaskPackages ever pins
            // the device; a failure skips pinning this cycle - apply() re-runs and retries.
            // Without it the PIN lock can't enter lock task with the kiosk off and is only a
            // re-front until the next apply.
            Log.w(LOG_TAG, "Refusing to pin this cycle - lock task features never verified")
        } else {
            try {
                dpm.setLockTaskPackages(admin, packages.toTypedArray())
                mdm.kioskEnabled(kioskOn)
                // Design 141: a kiosk-on pass ends the kiosk-off spell (one bring of Home, the logs once per spell).
                if (kioskOn) HomeRootStop.kioskOn()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to pin lock-task packages", e)
            }
            return true
        }
        return false
    }

    /**
     * The unpin's first write: the platform's lock-task features without the app block, when it is
     * set. Returns the features as they were when that write went through (to put back if the unpin
     * then fails), else `null`. Never stops the unpin: without a lock-task policy the platform
     * throws, and there is nothing to lift then.
     */
    private fun liftAppBlock(dpm: DevicePolicyManager, admin: ComponentName): Int? =
        try {
            val current = dpm.getLockTaskFeatures(admin)
            unpinFeatures(current)?.let { without ->
                dpm.setLockTaskFeatures(admin, without)
                current
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't lift the app block before the unpin", e)
            null
        }

    /**
     * The heal's flip: only setLockTaskFeatures - the packages, the status bar and
     * `DISALLOW_CREATE_WINDOWS` stay as the last pass left them, and KEYGUARD stays set (only
     * SYSTEM_INFO changes). Nothing pinned: no heal.
     */
    private fun writeHealFlip(dpm: DevicePolicyManager, admin: ComponentName, setting: LockTaskSetting, trigger: HealTrigger): Boolean {
        val flipped = statusBarHealFeatures(setting) ?: return false
        return try {
            dpm.setLockTaskFeatures(admin, flipped)
            healFlip = HealFlip(setting.features, flipped)
            Log.i(LOG_TAG, "Status bar heal (${trigger.label}): lock-task features ${setting.features} -> $flipped written, back in ${trigger.flipMs} ms")
            true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Status bar heal (${trigger.label}) failed", e)
            false
        }
    }

    private fun writeStatusBar(dpm: DevicePolicyManager, admin: ComponentName, disabled: Boolean) {
        statusBar.toWrite(disabled)?.let { wanted ->
            try {
                // Blocks the shade and quick settings outside lock task: the lock's backstop and
                // the update fence's shade block.
                if (dpm.setStatusBarDisabled(admin, wanted)) {
                    statusBar.written(wanted)
                } else {
                    Log.w(LOG_TAG, "The platform refused setStatusBarDisabled($wanted)")
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to set the status bar state", e)
            }
        }
    }

    private fun writeCreateWindows(dpm: DevicePolicyManager, admin: ComponentName, blocked: Boolean) {
        try {
            if (blocked) {
                dpm.addUserRestriction(admin, UserManager.DISALLOW_CREATE_WINDOWS)
            } else {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_CREATE_WINDOWS)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set DISALLOW_CREATE_WINDOWS", e)
        }
    }

    /**
     * setLockTaskFeatures is a cheap Binder call - one immediate retry after a failed
     * write-then-verify is trivial insurance against a transient platform hiccup. Reads back
     * [DevicePolicyManager.getLockTaskFeatures] rather than trusting the setter not to throw, since
     * a silent mismatch is exactly what would otherwise let a device get pinned without the
     * keyguard bit actually applied.
     */
    private fun applyLockTaskFeaturesVerified(dpm: DevicePolicyManager, admin: ComponentName, features: Int): Boolean {
        repeat(2) { attempt ->
            try {
                dpm.setLockTaskFeatures(admin, features)
                if (dpm.getLockTaskFeatures(admin) == features) return true
                Log.w(LOG_TAG, "setLockTaskFeatures didn't verify on attempt ${attempt + 1} (wanted $features, got ${dpm.getLockTaskFeatures(admin)})")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "setLockTaskFeatures threw on attempt ${attempt + 1}", e)
            }
        }
        return false
    }

    /** Whether apply() has handed over a plan in this process. */
    val hasPlan: Boolean get() = plan != null
}
