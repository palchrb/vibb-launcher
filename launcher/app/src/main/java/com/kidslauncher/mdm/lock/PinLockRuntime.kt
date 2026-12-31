package com.kidslauncher.mdm.lock

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.calls.OngoingCalls
import com.kidslauncher.mdm.play.PlayRuntime
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.PinHash
import com.kidslauncher.mdm.server.dto.KidLock
import com.kidslauncher.mdm.server.dto.LockStateReport
import com.kidslauncher.mdm.server.dto.VoipRang
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.reevaluateLockReasonFromCache
import com.kidslauncher.mdm.timerules.ScreenTimeTracker
import com.kidslauncher.mdm.timerules.TimeRulesRuntime
import com.kidslauncher.mdm.ui.LockActivity
import com.kidslauncher.mdm.server.emergencyFrontPackages
import com.kidslauncher.mdm.server.emergencySosPackage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val LOG_TAG = "PinLock"

/** Design 105 §2.2: the screen-on's clock pass runs this long past [ALARM_SCREEN_SETTLE_MS], so it reads the screen lit. */
private const val CLOCK_SETTLE_PASS_MARGIN_MS = 100L

/**
 * [PinLockRuntime.verifyCommandPin]'s check (design 59 §3.5, Q59-1), outside the object so the JVM test runs it: the
 * PIN against [kidLock]'s own hash and salt - the fresh policy's -, exactly its length in digits. Counts no try. This
 * file stays the only `PinHash.verify(` caller for the kid's PIN (`ParentPinCallersTest`).
 */
internal fun commandPinVerifies(kidLock: KidLock, pin: String): Boolean {
    val cfg = KidLockConfig(kidLock.pinHash, kidLock.pinSalt, kidPinLength(kidLock.pinLength), kidLock.pinRev)
    return cfg.usable && commandPinShape(pin, cfg.length) && PinHash.verify(pin, cfg.hashHex, cfg.saltHex)
}

/**
 * The lock's runtime (step 10's, since design 132 only Android's face - [AndroidLock]): the glue around the pure [step]
 * state machine. Holds the mode in memory (main thread), the screen receiver - registered process-wide from
 * `Application` (QA 10 #4), not by the anchor service - the face's re-front rule and the status report. Only ever runs
 * after the first unlock: nothing here is direct-boot-aware.
 */
object PinLockRuntime {

    @Volatile
    var mode: LockMode = LockMode.DISABLED
        private set

    /** LOCKED: the lock-task/status-bar chrome is the locked one ([LockTaskChrome]). */
    val chromeLocked: Boolean get() = mode == LockMode.LOCKED

    @Volatile
    private var inactive: LockInactive? = LockInactive.NO_PIN


    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var initialized = false

    /** PinLockActivity is resumed. */
    @Volatile
    var lockResumed = false
        private set

    /** Design 59: the live lock's own unlock after Android's keyguard went (`USER_PRESENT`), so a glance row's
     * target opens; set by `PinLockActivity` while it exists. Main thread. */
    var androidUnlockHook: (() -> Unit)? = null

    /** Screen-offs in this process (main thread): Android's verdict captures it, and one that comes back after a
     * screen-off is dropped (design 24 QA #4). */
    @Volatile
    var screenOffs = 0
        private set

    /** This process's lock mode is decided ([decide], design 16c) - before that Home treats the
     * state as unknown ([homeShowsContent]). */
    @Volatile
    var decided = false
        private set

    /** The lock was active when this process started ([decide]). */
    private var startActive = false

    /** HomeActivity has resumed in this process (16c): our Home is up, the boot's start of it
     * isn't needed ([bootHomeAction]). */
    @Volatile
    var homeShown = false
        private set

    private val modeListeners = mutableListOf<() -> Unit>()
    /** Told on the main thread after a chrome pass ([chromePassLanded]) - the lock enters lock task
     * once its package is pinned (kiosk off), and follows a policy's kiosk or face change. */
    private val chromeListeners = mutableListOf<() -> Unit>()

    /**
     * The runtime's chrome passes ([LockTaskChrome.refresh]) other than the LOCKED edge's
     * ([refreshChromeNow]), off the main thread (16c): each is ~8 DPM binder calls that persist
     * the policy file, and it waits for any apply() pass holding [LockTaskChrome]. One at a time,
     * in order; each reads the mode under the monitor when it runs, so the newest state wins.
     */
    private val chromeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "lock-chrome").apply { isDaemon = true }
    }
    private var refrontAttempt = 0
    private var yielding: String? = null
    @Volatile
    private var exemptYields = 0
    @Volatile
    private var emergencyFlowUntilElapsed = 0L
    /** The last screen-on (elapsed ms) and a probable Emergency SOS's end ([sosGestureLikely]). Main thread. */
    private var lastScreenOnElapsed: Long? = null
    private var sosFlowUntilElapsed = 0L

    /** (4i) The last `ACTION_POWER_CONNECTED` or `ACTION_POWER_DISCONNECTED` (elapsed ms; `null` = none in this process):
     * its own wake is no SOS gesture ([sosScreenOn]), and its own look ([powerLook]) reads the glance after it. Main thread. */
    private var powerChangedAt: Long? = null

    /** (4i) The last screen-off (elapsed ms): a screen-off after a power change's wake ends its tag ([powerWokeScreen]).
     * Main thread. */
    private var lastScreenOffElapsed: Long? = null

    /** PLAN 1o: this screen-on is a power change's own wake ([powerWakeTag]) - set at the screen-on or by a later stamp,
     * never cleared by one; `false` from the screen-off. The SOS rule ([sosScreenOn]) and the look read it. Main thread. */
    private var screenOnPowerWake = false

    /** Design 59d N1, E7's L2: the mark was set and not logged yet - the next check logs it if it yields to it
     * ([sosMarkLogDue]). Main thread. */
    private var sosMarkUnlogged = false

    /** Our resumed activities other than the lock (bug 25b-H). Main thread. */
    private var ownOthersResumed = 0

    // ---- design 144: what is in front, from the usage events ([FrontReads], [frontLossStep]) -----------------------

    /** Our activities resumed now by our own lifecycle (class names; §7.2's `OURS`). Main thread. */
    private val ownResumed = mutableSetOf<String>()

    /** §7.8's loop bound and ceiling (with the access on; a new one at the screen-off and `USER_PRESENT`). Main thread. */
    private var loopBound = LoopBound()

    /** §7.5's emergency set, the system part ([emergencyFrontPackages]), resolved off the main thread. */
    @Volatile
    private var emergencyPackages: Set<String> = emptySet()

    /** §7.5: the front kept from our own callbacks with Android open ([keptFrontOf]); `null` = unknown. Main thread. */
    var keptFront: KeptFront? = null
        private set

    /** The kept front's reads run until this (elapsed; `0` = none). Main thread. */
    private var keptReadsUntil = 0L

    /** The last screen-off broadcast's stamp (wall): the follow-up read's fence (§7.5). Main thread. */
    private var screenOffCastAt = 0L

    /** §7.2: the last check read `NOTHING` once - a re-front asks one more read and goes only if it still says so. */
    private var nothingOnce = false

    /** The pending check's sequence: a read's answer for an older check is dropped. Main thread. */
    private var checkSeq = 0

    /** QA L3: the quick re-reads taken for this loss ([QUICK_READ_MS], at most [QUICK_READS_MAX]). Main thread. */
    private var quickReads = 0

    /** The front last logged (a line only when it changes), and the poll's reads since the glance left. Main thread. */
    private var frontLogged: String? = null
    private var pollReads = 0
    private var pollSince = 0L

    /** §7.11 (risk 8): the screen-on (its screen-off count) of this VoIP call's reopen, and no more reopens once a
     * settled read said nothing after it. Main thread. */
    private var voipReopenOffs: Int? = null
    private var voipNoMoreReopen = false

    // ---- design 59b §3: the face's loss rule ([androidLossStep]) ----------------------------------------------------

    /** The face's re-front counts - per screen-on (new at the screen-off and `USER_PRESENT`) and the power change's own
     * budget ([FaceRefronts], glance-replug; a resume, pause or stop never zeroes them, unlike [refrontAttempt]). Main
     * thread. */
    private var faceRefronts = FaceRefronts()

    /** What the glance last lost the front to ("paused"/"stopped"), for the re-front's log line. Main thread. */
    private var androidLossWhy = "lost the front"

    /** The last of our own starts ([noteOwnStart], elapsed; `null` = none). Any thread. */
    @Volatile
    private var ownStartAt: Long? = null

    /** The open ask for Android's PIN pad and the last answer or close of one (`PinLockActivity`, [noteAndroidAsk];
     * elapsed). Main thread. */
    private var androidAskAt: Long? = null
    private var androidAnsweredAt: Long? = null

    /** qa-59b-code B-3: a *cancelled* ask's start (elapsed) - the pad's Emergency button may hide the bouncer with a
     * cancel, and Android's Emergency dialer then stops the glance: still ours for [ANDROID_ASK_OPEN_MS] from the ask.
     * Cleared by a new ask and the screen-off. Main thread. */
    private var androidCancelledAskAt: Long? = null

    /** qa-59b-code B-3: the pending re-front check was scheduled by a fresh pause or stop of the glance (consumed by the
     * check). Main thread. */
    private var androidLossPending = false

    /** qa-59b-code B-5: the face already waited once for `USER_PRESENT` with Android open ([RefrontAction.AndroidWait]).
     * Main thread. */
    private var androidWaited = false

    /**
     * Design 59b §3 step 3 (Q59b-8): one of our own starts - an activity of ours ([startOwn]) or a call app's intent sent
     * from the lock (`VoipCalls.send`) - so the face's loss rule doesn't cover it. The one stamping point.
     */
    fun noteOwnStart(why: String) {
        ownStartAt = SystemClock.elapsedRealtime()
        if (AndroidLock.faceOn) Log.d(ANDROID_LOCK_TAG, "own start: $why")
    }

    /** Every start of one of our own screens over the glance (InCallActivity, VoipWakeActivity, the time-rule screen) goes
     * through here ([noteOwnStart]) - the glance's own start in [show] is the one exception (a source test). */
    fun startOwn(context: Context, intent: Intent, why: String) {
        noteOwnStart(why)
        context.startActivity(intent)
    }

    /** `PinLockActivity`'s ask for Android's PIN pad opened ([open]) or closed (answered, recovered, dropped). Main thread. */
    fun noteAndroidAsk(open: Boolean, cancelled: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (open) {
            androidAskAt = now
            androidCancelledAskAt = null
        } else {
            if (androidAskAt != null) {
                androidAnsweredAt = now
                // B-3: a cancel (the pad's Emergency button) stays ours for the ask's whole window.
                if (cancelled) androidCancelledAskAt = androidAskAt
            }
            androidAskAt = null
        }
    }
    private val ownScreens = object : android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: android.app.Activity) {
            ownResumed += activity.javaClass.name
            if (activity !is PinLockActivity) {
                ownOthersResumed++
                // Design 144 §7.5: one of our screens back in front - the kept front goes.
                keptFrontCleared()
            }
        }

        override fun onActivityPaused(activity: android.app.Activity) {
            ownResumed -= activity.javaClass.name
            if (activity !is PinLockActivity) {
                ownOthersResumed = (ownOthersResumed - 1).coerceAtLeast(0)
                // Design 144 §7.5: Home or another of our screens paused with Android open - what comes over it is kept.
                ownScreenLeft(activity.applicationContext)
            }
        }

        override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
        override fun onActivityStarted(activity: android.app.Activity) {}
        override fun onActivityStopped(activity: android.app.Activity) {}
        override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
        override fun onActivityDestroyed(activity: android.app.Activity) {}
    }
    private var emergencyCallSeen = false
    private var rememberedAlarmMs: Long? = null
    private var callsSeen = false
    /** This process healed the status bar at a screen-on ([HealTrigger.FIRST_SCREEN_ON]). Main thread. */
    private var screenOnHealed = false
    /** The last [HealTrigger.LOCK_RESUMED] heal (elapsed ms). Main thread. */
    private var lockResumedHealAt: Long? = null

    /** The last [HealTrigger.SYSTEM_HOME] heal (elapsed ms). Main thread. */
    private var systemHomeHealAt: Long? = null

    /** Design 59d §8.16: the last gesture ask marked ([gestureAskDue]; elapsed ms), whether the lock's resume still has
     * to take it ([takeGestureAsk]), and the last notice that came ([noticeCame]). Main thread. */
    private var gestureAskAt: Long? = null
    private var gestureAskPending = false
    private var gestureAskOffs = 0
    private var lastNoticeElapsed: Long? = null

    /** A screen-off heal ran since the lock last resumed (main thread, bug 25b-C). */
    private var screenOffHealed = false

    /** Design 32 step 1 item 4: the lock is the top task since its last lock-up ([lockOnTopAfter],
     * best effort) - the next screen-off doesn't start it again. Main thread. */
    private var lockOnTop = false

    /** The ScreenOn backstop's start onto the lock on top (elapsed), and its new-intent pause held
     * ([newIntentPauseKept]). Main thread. */
    private var backstopOntoTopAt: Long? = null
    private var newIntentPauseHeld = false

    fun addModeListener(listener: () -> Unit) { modeListeners += listener }
    fun removeModeListener(listener: () -> Unit) { modeListeners -= listener }
    fun addChromeListener(listener: () -> Unit) { chromeListeners += listener }
    fun removeChromeListener(listener: () -> Unit) { chromeListeners -= listener }

    // ---- start-up -------------------------------------------------------------------------

    /**
     * Design 16c: this process's lock mode, decided first thing in the unlocked setup (one small
     * preferences file) - before any activity of ours exists. The stock launcher's hand-over at
     * boot queues our Home's start ahead of [init]'s posted ProcessStart, and that Home saw the
     * lock DISABLED and showed the contacts and apps. Fail closed: LOCKED when the last apply left
     * the lock active. [init]'s ProcessStart does the rest (show, chrome, camera). Main thread.
     */
    fun decide(context: Context) {
        if (decided) return
        val app = context.applicationContext
        startActive = lockActiveAtStart({
            Log.e(LOG_TAG, "Lock state unreadable - starting LOCKED", it)
        }) {
            PinLockStore.active(app) && PinLockStore.guard(app).trippedAtMs == null
        }
        // Design 59 §3.1 (Q59-2, L-4): every CE start stores the boot count; with Android's lock as the gate the
        // boot's first CE start is UNLOCKED (CE unlocked = the Child PIN was typed), every later start LOCKED.
        // Unreadable: LOCKED when active.
        startAndroidBoot = try {
            val boot = com.kidslauncher.mdm.server.BootClock.bootCount()
            val stored = PinLockStore.swapAndroidBoot(app, boot)
            val face = startActive && AndroidLock.deviceSecure(app)
            AndroidLock.atProcessStart(face, firstCeStart(boot, stored))
            processStartUnlocked(face, boot, stored)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Android's lock state unreadable at the start - LOCKED when active", e)
            false
        }
        mode = step(LockMode.DISABLED, LockEvent.ProcessStart(startActive, interactive = false, androidBoot = startAndroidBoot)).mode
        decided = true
        Log.i(LOG_TAG, "Process start: $mode (decided before any screen${if (startAndroidBoot) ", the boot's first unlock of Android's lock" else ""})")
    }

    /** Design 59: this process is the boot's first CE start with Android's lock as the gate ([processStartUnlocked]). */
    private var startAndroidBoot = false

    /** For Home while [decided] is false (16c): the stored lock state or the cached policy says a
     * kid PIN is set. Unreadable counts as set. */
    fun pinSetStored(context: Context): Boolean = try {
        val app = context.applicationContext
        PinLockStore.active(app) ||
            (com.kidslauncher.mdm.server.cachedPolicy() as? com.kidslauncher.mdm.server.CachedPolicy.Ok)?.policy?.kidLock != null
    } catch (e: Exception) {
        true
    }

    /** HomeActivity resumed (16c, [homeShown]). */
    fun onHomeResumed() {
        homeShown = true
    }

    /**
     * From `Application.initRest` (CE storage is unlocked). Starts LOCKED when the last apply left
     * the lock active - a killed or crashed process fails closed - and shows the lock at once when
     * the screen is on (QA 10 #4). Registers the screen receiver for the whole process.
     */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext
        appContext = app
        processStartElapsed = SystemClock.elapsedRealtime()
        // Design 105 (code QA L1): a start with the screen on counts as settled; off, the first screen-on notes it.
        if (interactive(app)) LockTaskChrome.screenChanged(on = true, processStartElapsed - ALARM_SCREEN_SETTLE_MS)
        // Bug 25b-H: one of our own screens in front (Home, the time-rule screen) is never the SOS.
        (app as? android.app.Application)?.registerActivityLifecycleCallbacks(ownScreens)
        // Design 141 §3.3: our resumed activity, for the kiosk end's retry.
        (app as? android.app.Application)?.let(HomeRootStop::init)
        decide(app)
        // Design 166 part 1 (code QA M2): a process that starts unlocked starts the boot hold's bound now.
        if (!KeyguardCover.keyguardLockedNow(app)) BootHold.unlocked(app)
        // Design 132 (QA L5): the own lock's stored keys go once, before the first apply.
        try {
            PinLockStore.dropOldKeys(app)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The own lock's stored keys couldn't be removed", e)
        }
        val active = startActive
        inactive = try {
            PinLockStore.inactive(app)?.let { wire -> LockInactive.entries.firstOrNull { it.wire == wire } }
        } catch (e: Exception) {
            null
        }
        ContextCompat.registerReceiver(
            app,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Design 144 §7.2: screen events before this count as paired (no broadcast of ours could pair them).
        FrontReads.started()
        // Design 59 (the run's bug 1): SystemUI sends USER_PRESENT from its own uid, and a NOT_EXPORTED receiver
        // only hears system_server, root and us (AOSP BroadcastSkipPolicy) - so it never reached the filter above.
        // Its own receiver, EXPORTED for this one action: USER_PRESENT is a <protected-broadcast> (frameworks/base
        // core/res/AndroidManifest.xml), so no app can send it.
        ContextCompat.registerReceiver(
            app,
            userPresentReceiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_EXPORTED,
        )
        // (4i): a plug-in's or unplug's own wake is no SOS gesture, and the glance is looked at once after it (protected
        // broadcasts, system_server's - not deliverable to a manifest receiver since Android 8, so registered here).
        ContextCompat.registerReceiver(
            app,
            powerReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Design 16d decision 1: one more status-bar heal when the boot is complete (a protected
        // broadcast; it reaches a registered receiver started before it is sent).
        ContextCompat.registerReceiver(
            app,
            bootCompletedReceiver,
            IntentFilter(Intent.ACTION_BOOT_COMPLETED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        OngoingCalls.addListener(callsListener)
        // Design 144 §7.2: a wall-clock change starts the fold again (protected broadcasts).
        ContextCompat.registerReceiver(
            app,
            clockReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        watchCallState(app)
        // Design 17: a VoIP call's stored exemption keeps its package pinned from the first chrome
        // refresh on, until the notification listener reports again (QA #4).
        VoipCalls.init(app)
        // Off the main thread: the clock app for the alarm exemption, and the kiosk-off lock
        // helpers, so a screen-off never waits for PackageManager (qa-10-code #7).
        CoroutineScope(Dispatchers.IO).launch {
            systemClocks = ClockApp.systemClocks(app)
            ClockApp.refresh(app)
            // Revision R3: a ring already up at the start was read before the clock set was known.
            handler.post { com.kidslauncher.mdm.badges.AlarmNoticeReader.clocksKnown() }
            LockTaskChrome.prefetchHelpers(app)
            LockTaskChrome.prefetchRecentsPin(app)
            // Design 166 part 1 (code QA L3): the boot hold's stamp read off main, before a main-thread pass needs it.
            BootHold.warm(app)
            sosPackage = runCatching { emergencySosPackage(app) }.getOrNull()
            // Design 144 §7.5: the emergency set, and usage access as it is now.
            emergencyPackages = runCatching { emergencyFrontPackages(app) }.getOrDefault(emptySet())
            // QA L4: the resolved set, once per process (an everyday system app that declares an emergency action
            // would join it - the Jelly check).
            Log.i(ANDROID_LOCK_TAG, "emergency set: ${emergencyPackages.sorted().joinToString()}")
            FrontReads.refreshAccess(app)
            // Round 7 §3: the parent's switch from the cached policy (never over a sync's).
            noticeWakeFromCache()
            // Design 59 §3.2: the restart line goes at the boot's first CE start (the face was set in decide).
            AndroidLock.atBootStart(app)
        }
        // After Application.onCreate returns (an activity start from inside it is too early).
        handler.post {
            // Design 16b: a boot cover still enabled hands over first (so the typed HOME start
            // below resolves to HomeActivity only), and the shutdown receiver re-arms it.
            try {
                BootCover.init(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Boot cover init failed", e)
            }
            // Design 16 (A, QA #2/#6): the first start of a boot brings our Home to the front -
            // before the CE unlock a direct-boot-aware stock launcher was Home. Home roots lock
            // task (kiosk on) and shows the lock; the lock's own start is then a 1 s fallback.
            // 16c: when the system already brought our Home up in this process, the lock goes up
            // now, in this pass (a second Home start gave no resume, so it waited for the fallback).
            val homeFirst = try {
                BootHome.startIfDue(app, lockActive = active, homeShown = homeShown)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Boot Home check failed", e)
                false
            }
            // The gate's B-1: the reads' switch and usage access before the start's own gate reads them.
            frontReadsAtStart(app)
            // Counted from DISABLED, the process's real start ([decide] only set the mode early),
            // so a LOCKED start refreshes the chrome and the camera lock once, as before.
            dispatch(
                app,
                LockEvent.ProcessStart(active, interactive(app), ourCall(), systemCall(app), homeFirst = homeFirst, voip = VoipCalls.phase, androidBoot = startAndroidBoot),
                from = LockMode.DISABLED,
            )
            // The chrome of a lock that was LOCKED when the process died is still set; an inactive
            // lock must not leave it behind either. Same for the camera lock: released
            // (idempotently). LOCKED did both in the dispatch.
            if (!chromeLocked) {
                refreshChrome(app)
                CameraLock.onLockChanged(app)
            }
            // Design 16d decision 1: SystemUI can lose lock task's status-bar flags at boot (the
            // shade and Quick Settings opened over the lock) - heal them several times after the
            // start, past quickstep's start-up.
            for (delay in STATUS_BAR_HEALS_AFTER_START_MS) {
                handler.postDelayed({ healStatusBar(app, HealTrigger.PROCESS_START) }, delay)
            }
        }
    }

    // ---- events ---------------------------------------------------------------------------

    /** [from]: the mode the change effects count from - the current one, except for ProcessStart. */
    private fun dispatch(context: Context, event: LockEvent, from: LockMode = mode) {
        val before = from
        val result = step(mode, event)
        mode = result.mode
        val lockedEdge = before != LockMode.LOCKED && result.mode == LockMode.LOCKED
        // Design 59 §3.3: a USER_PRESENT counts only since our lock last went LOCKED - every edge, every screen-off,
        // every remote lock (a mark left from an earlier wake never opens a later one).
        if (result.mode == LockMode.LOCKED && (lockedEdge || event is LockEvent.ScreenOff || event is LockEvent.RemoteLock)) {
            AndroidLock.lockedAgain()
        }
        // The lock's start first, so its window covers the screen at once; then, on the LOCKED
        // edge, the chrome on this thread before anything else - the lock resumes only after this
        // returns, so the shade, overlays and Overview are blocked no later than the lock is up
        // (qa-16c-code #1; status bar first, no PackageManager work). Every other chrome change
        // runs on its own thread ([refreshChrome]).
        // Design 32 step 1: a screen-off's starts are the lock-up's ([lockUp]) - Home under the lock
        // while dark, or nothing when the lock is on top already. The ScreenOn backstop belongs to
        // the same lock-up ([lockOnTopAfter]).
        if (event is LockEvent.ScreenOff) {
            lockUpAtScreenOff(context, event, result, before)
        } else if (result.showLock) {
            // Design 144 §7.5: every start asks the one input (a wake's read reaches the paired wake; with Android open
            // the last hour; a process start that can't settle relocks Android instead).
            val need = if (event is LockEvent.ScreenOn) FrontNeed.WAKE else FrontNeed.NOW
            // QA H1: RemoteLock too - with Android open and the read in doubt Android locks instead.
            val relock = event is LockEvent.ProcessStart || event is LockEvent.RemoteLock
            gatedStart(context, event.javaClass.simpleName, need, relockIfRefused = relock) {
                show(context, wake = WakeKind.VOIP.takeIf { result.wake }, ask = lockAsk(event), sameLockUp = event is LockEvent.ScreenOn)
            }
        } else if (screenOnUnshown(event, result.showLock)) {
            // qa-32-s1-code M1: the lock isn't resumed and nothing starts it (a system-dialer or VoIP
            // call came over the sleep-stopped lock) - nobody knows what is on top now.
            lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.SCREEN_ON_UNSHOWN)
        }
        if (lockedEdge) refreshChromeNow(context)
        // Design 102 §3.3 (R2-M4): the PIN lock ends a Wi-Fi sign-in window that is open (it can't be opened while LOCKED).
        if (lockedEdge) com.kidslauncher.mdm.portal.PortalRuntime.closeWindow(context, "lock")
        // Home was started first (design 16): the re-front check shows the lock if Home didn't.
        if (result.showLockLater) {
            refrontAttempt = 0
            cancelRefrontCheck()
            handler.postDelayed(refrontCheck, LOCK_FALLBACK_MS)
        }
        if (before != result.mode) {
            Log.i(LOG_TAG, "$before -> ${result.mode} on $event")
            // Design 59d §8.16 (Q-2): a gesture's mark dies with the lock state it was made in.
            gestureAskPending = false
            if ((before == LockMode.LOCKED) != (result.mode == LockMode.LOCKED)) {
                // Design 32: unlocked (or switched off) - the next lock-up starts the lock again.
                if (result.mode != LockMode.LOCKED) lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.UNLOCKED)
                // Design 144 §7.11: the VoIP reopen's marks live while LOCKED.
                if (result.mode != LockMode.LOCKED) {
                    voipReopenOffs = null
                    voipNoMoreReopen = false
                }
                if (!lockedEdge) refreshChrome(context)
                // The camera gesture must not open a camera over the lock (background thread).
                CameraLock.onLockChanged(context)
                if (result.mode != LockMode.LOCKED && !LockTaskChrome.hasPlan) requestApply(context)
                // Design 59d step A: what waited for Android's unlock (Home, the time-rule screen) goes now - posted, so
                // the glance's own leave comes first.
                if (result.mode != LockMode.LOCKED) {
                    val app = context.applicationContext
                    handler.post { KeyguardCover.runAfterUnlock(app, "our lock left LOCKED") }
                }
            }
            modeListeners.toList().forEach { it() }
            // A ring that began unlocked rings once the phone locks; unlocking stops it (#5).
            syncVoipRinger(context)
        }
        // Something exempt is in front (qa-16-17-code #1): the re-front loop yields to it and brings
        // the lock back after it.
        if (result.recheck && !lockResumed) {
            refrontAttempt = 0
            cancelRefrontCheck()
            handler.postDelayed(refrontCheck, refrontDelayMs(0))
        }
        // Our call screen at once (showWhenLocked).
        if (result.showCall) showCall(context)
        // Design 17: the VoIP app's call screen back over the lock (sent from the resumed lock), only while the lock and
        // the VoIP call are still there (L5).
        if (result.showVoipCall && mode == LockMode.LOCKED && !ourCall() && VoipCalls.phase == VoipPhase.IN_CALL) {
            // Design 59b §4 (Q59b-9): only a call (IN_COMMUNICATION) - never a ring that flipped to IN_CALL.
            // Design 144 §7.11 (risk 8): with the access on and Android locked, at most once per call per screen-on, and
            // none once a settled read said nothing after it - the glance stays, the call goes on.
            val reads = frontOn()
            val androidLocked = reads && AndroidLock.androidLocked(context)
            if (!VoipCalls.inCommunication(context)) {
                AndroidLock.note(context, "VoIP IN_CALL without IN_COMMUNICATION - no call screen sent")
            } else if (!voipReopenAllowed(reads, androidLocked, voipReopenOffs == screenOffs, voipNoMoreReopen)) {
                Log.i(ANDROID_LOCK_TAG, "VoIP call screen: not reopened (once per screen-on)")
            } else if (!VoipCalls.reopenCall(context)) {
                Log.i(LOG_TAG, "No VoIP call screen to bring back")
            } else if (androidLocked) {
                voipReopenOffs = screenOffs
            }
        }
        // LOCKED but not shown (the system dialer's call): the re-front loop waits for it to end.
        if (result.mode == LockMode.LOCKED && !result.showLock && !result.showLockLater && !lockResumed && before != LockMode.LOCKED) {
            refrontAttempt = 0
            cancelRefrontCheck()
            handler.postDelayed(refrontCheck, refrontDelayMs(0))
        }
        if (result.recheckTimeRules) afterUnlock(context)
    }

    /**
     * Design 32 step 1: the screen-off's lock-up, planned by [lockUpStarts] and carried out by [lockUp]. A call is
     * ours, Telecom's (the event's reads, no new binder calls before the start) or VoIP.
     */
    private fun lockUpAtScreenOff(context: Context, event: LockEvent.ScreenOff, result: LockStep, before: LockMode) {
        val callLive = event.ourCall || event.systemCall || event.voip != VoipPhase.NONE
        val interactive = interactive(context)
        // The keyguard read (a binder call) only as the face: it feeds sawLocked (S3-3).
        val cover = AndroidLock.faceOn
        val kg = cover && KeyguardCover.keyguardLockedNow(context)
        // S3-3: Android read locked since this screen-off - an open read at the next resume is then an unlock, so
        // the wait for USER_PRESENT is the longer one (a fingerprint from dark).
        if (kg && AndroidLock.faceOn) AndroidLock.sawLocked(screenOffs)
        // Design 59d step C, design 132: the lock alone whatever kg read (kg still feeds sawLocked above).
        var start = lockUpStarts(result.showLock, lockOnTop, callLive, interactive)
        // Design 144 §7.5 (the design QA's M6): still synchronous and first - field reads only, no binder call.
        val reads = frontOn()
        var followUp = false
        var skipped: String? = null
        var darkRetry = false
        if (reads && start != LockUpStart.NONE && result.mode == LockMode.LOCKED && !lockResumed) {
            if (before == LockMode.LOCKED) {
                // A cover over the keyguard at the screen-off: the fold in memory, kept fresh by the poll - a stale one is
                // in doubt, one stopped at this screen-off's own off event is read as it stands (QA M2, the gate's A-1).
                val front = frontAtLockUp(FrontReads.latest, System.currentTimeMillis(), FrontOurs(context.packageName, ownResumed.toSet()), emergencyNow(context))
                if (!glanceStartAllowed(front, guards = false, androidLocked = true, emergency = emergencyNow(context))) {
                    skipped = "front $front"
                    start = LockUpStart.NONE
                    // The gate's A-1: in doubt, or a cover - read again in the dark ([lockUpInDark]).
                    darkRetry = front.kind == FrontKind.UNSETTLED || front.kind == FrontKind.COVER
                }
            } else if (lockUpSkipsForKept(keptFront, emergencyNow(context))) {
                // Android open: the front kept from our own callbacks (Home, our screens) is a screen of the emergency set.
                skipped = "kept front ${keptFront?.pkg}/${keptFront?.cls}"
                start = LockUpStart.NONE
            } else {
                followUp = true
            }
        }
        lockUp(context, start, lockAsk(event))
        skipped?.let { Log.i(ANDROID_LOCK_TAG, "lock-up skipped: $it") }
        AndroidLock.note(context, "screen-off, lock-up $start")
        if (result.mode == LockMode.LOCKED) Log.i(LOG_TAG, "Lock-up at screen-off: $start (call=$callLive, interactive=$interactive, cover=$cover, kg=$kg)")
        // §7.5: what none of our callbacks sees (an alert, the power menu's SOS over another app) - the follow-up read,
        // fenced at the screen-off, on the executor; an emergency-set cover makes the glance step aside.
        if (followUp && start != LockUpStart.NONE) handler.post { lockUpFollowUp(context.applicationContext, screenOffCastAt, 0) }
        if (darkRetry) {
            val ask = lockAsk(event)
            val castAt = screenOffCastAt
            handler.postDelayed({ lockUpInDark(context.applicationContext, castAt, ask) }, FRONT_POLL_MS)
        }
    }

    /**
     * The gate's A-1: the LOCKED lock-up was skipped (in doubt, or for a cover), so the next wake would show Android's
     * lock until its read. While still dark, read every [FRONT_POLL_MS] ([lockUpDarkRetry]): once the off event is
     * paired and a stopped cover's quiet time is over, `NOTHING` starts the glance in the dark, as today's lock-up would
     * have; a cover still up (not stopped while lit - it may survive the dark, 14's SOS countdown), ours, or
     * [LOCK_UP_DARK_RETRY_MS] past our screen-off leave it to the wake's read. Main thread.
     */
    private fun lockUpInDark(app: Context, castAt: Long, ask: LockAsk) {
        if (!lockUpInDarkDue(app, castAt)) return
        FrontReads.read(app) { state ->
            if (!lockUpInDarkDue(app, castAt)) return@read
            val now = System.currentTimeMillis()
            val front = frontNow(state, FrontNeed.NOW, now, FrontOurs(app.packageName, ownResumed.toSet()), emergencyNow(app))
            when (lockUpDarkRetry(front, state.fold, now - castAt)) {
                DarkRetry.START -> {
                    val callLive = ourCall() || systemCall(app) || VoipCalls.phase != VoipPhase.NONE
                    val guards = alarmNow(app) || emergencyFlowNow(telecomInCall(app))
                    if (callLive || !glanceStartAllowed(front, guards = guards, androidLocked = true, emergency = emergencyNow(app))) {
                        Log.i(ANDROID_LOCK_TAG, "lock-up in the dark: front $front, a guard open - left")
                        return@read
                    }
                    lockUp(app, LockUpStart.LOCK, ask)
                    Log.i(ANDROID_LOCK_TAG, "lock-up in the dark: front $front - the glance")
                }
                DarkRetry.AGAIN -> handler.postDelayed({ lockUpInDark(app, castAt, ask) }, FRONT_POLL_MS)
                DarkRetry.DONE -> Log.i(ANDROID_LOCK_TAG, "lock-up in the dark: front $front - left")
            }
        }
    }

    /** [lockUpInDark] still applies: the same dark ([castAt]), still LOCKED and dark, the reads on, and nothing of ours
     * on top since (a notice wake, a VoIP card, the glance resumed). Main thread. */
    private fun lockUpInDarkDue(app: Context, castAt: Long): Boolean =
        mode == LockMode.LOCKED && castAt == screenOffCastAt && !interactive(app) && !lockResumed && !lockOnTop && frontOn()

    /** §7.5's follow-up read after the lock-up with Android open: the front at the paired screen-off event
     * ([frontAtDark]); unsettled, read again every [FRONT_POLL_MS] up to [SCREEN_PAIR_MS] past the fence; an
     * emergency-set cover -> the glance steps aside ([stepAsideAfterLockUp]). Main thread. */
    private fun lockUpFollowUp(app: Context, castAt: Long, tries: Int) {
        FrontReads.read(app) { st ->
            if (mode != LockMode.LOCKED || castAt != screenOffCastAt) return@read
            val front = frontAtDark(st, castAt, FrontOurs(app.packageName), emergencyNow(app))
            when {
                stepAsideAfterLockUp(front, emergencyNow(app)) -> {
                    val aside = stepAsideHook?.invoke() == true
                    lockOnTop = false
                    Log.i(ANDROID_LOCK_TAG, "lock-up: step aside for $front (${if (aside) "done" else "no glance to move"})")
                }
                front.kind == FrontKind.UNSETTLED && (tries + 1) * FRONT_POLL_MS <= SCREEN_PAIR_MS + 500L ->
                    handler.postDelayed({ lockUpFollowUp(app, castAt, tries + 1) }, FRONT_POLL_MS)
                front.kind == FrontKind.UNSETTLED -> Log.i(ANDROID_LOCK_TAG, "lock-up: follow-up read unsettled - the glance stays")
                else -> Unit
            }
        }
    }

    /** `PinLockActivity`'s step aside (`moveTaskToBack`), set while it exists (design 144 §7.5). Main thread. */
    var stepAsideHook: (() -> Boolean)? = null

    /**
     * Every lock-up at a screen-off, in one place (design 32 step 1 item 1, QA L6): the lock alone, on this thread,
     * before anything else of the screen-off (bug 25b-B). The lock is then the top task ([lockOnTop]).
     */
    private fun lockUp(context: Context, start: LockUpStart, ask: LockAsk) {
        if (start == LockUpStart.NONE) return
        // Round 7 §3: no notice wake in the first 2 s after a lock-up ([noticeWakeAllowed]).
        lockUpAtElapsed = SystemClock.elapsedRealtime()
        if (show(context, ask = ask, fromLockUp = true)) lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.LOCK_UP)
    }

    /**
     * The LOCKED edge's chrome pass, here on the main thread before the lock resumes
     * (qa-16c-code #1): cached helpers only - when none were cached yet (a process start with the
     * kiosk off, before the prefetch), our package is pinned alone and a pass on the chrome thread
     * adds them.
     */
    private fun refreshChromeNow(context: Context) {
        val app = context.applicationContext
        try {
            LockTaskChrome.refresh(app, resolveMissing = false)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Lock chrome change failed", e)
        }
        if (LockTaskChrome.helpersMissing) refreshChrome(app)
    }

    /**
     * A chrome pass for the current mode on [chromeExecutor] (16c - the unlock, a DISABLED start,
     * the helpers' follow-up), then the [chromeListeners] on the main thread.
     */
    private fun refreshChrome(context: Context) {
        val app = context.applicationContext
        chromeExecutor.execute {
            try {
                LockTaskChrome.refresh(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Lock chrome change failed", e)
            }
            chromePassLanded()
        }
    }

    /** A chrome pass on [chromeExecutor], then the [chromeListeners] (design 141: Home's root stop at the kiosk's end, and
     * the pass that follows a bring of Home, [HomeRootStop.step]). Any thread. */
    fun requestChromePass(context: Context) = refreshChrome(context)

    /**
     * Design 166 part 1 (emulator gate F2): the boot's first lock task's pass ([BootHold]) - an open notification shade
     * collapsed first ([LockTaskChrome.collapseShade], a moment without the NOTIFICATIONS feature, waited outside the
     * monitor), then [refreshChrome]'s pass, queued behind it on the same thread, which writes the computed features
     * back. Any thread.
     */
    fun firstLockTaskPass(context: Context) {
        val app = context.applicationContext
        chromeExecutor.execute {
            try {
                if (LockTaskChrome.collapseShade(app)) Thread.sleep(STATUS_BAR_HEAL_FLIP_MS)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "First lock task's shade collapse failed", e)
            }
        }
        refreshChrome(app)
    }

    /** Tells the [chromeListeners] on the main thread that a chrome pass landed: [refreshChrome]'s, or a policy's
     * (`LockTaskChrome.applyPlan` - the lock's entry check follows a kiosk or face change at once, E7 M2). Any thread. */
    fun chromePassLanded() {
        handler.post { chromeListeners.toList().forEach { it() } }
    }

    /**
     * Design 16d decision 1: a status-bar heal on the chrome thread, after any pass queued before it -
     * [LockTaskChrome.healStatusBar] flips SYSTEM_INFO, then [HealTrigger.flipMs] outside the
     * monitor (a LOCKED edge's pass may run meanwhile and write the features itself), then
     * [LockTaskChrome.endStatusBarHeal] writes the computed features back.
     */
    private fun healStatusBar(context: Context, trigger: HealTrigger) {
        val app = context.applicationContext
        chromeExecutor.execute {
            try {
                // Without lock task the flip reaches nothing (E7 L3); while the pass wants the status bar disabled, DPM's
                // own disable is written off and on instead - still dark, or at the process start (59b R2, code QA L1;
                // design 166 part 1).
                val running = lockTaskRunning(app)
                when (statusBarHealKind(trigger, !running && LockTaskChrome.statusBarWanted(app), running, interactive(app))) {
                    StatusBarHeal.FLIP -> if (LockTaskChrome.healStatusBar(app, trigger)) {
                        Thread.sleep(trigger.flipMs)
                        LockTaskChrome.endStatusBarHeal(app)
                    }
                    StatusBarHeal.DISABLE_TOGGLE -> LockTaskChrome.healStatusBarDisable(app)
                    StatusBarHeal.NONE -> Unit
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Status bar heal (${trigger.label}) failed", e)
            }
        }
    }

    /**
     * Design 59d §8.9 (a): Home got an intent ([HomeActivity.onNewIntent]; [broughtByUs] = ours, `HomeFront.EXTRA_BROUGHT`).
     * The system's Home while LOCKED with the screen on means the home gesture got through - lock task's flags are out of
     * sync in SystemUI ([systemHomeHealDue]) - so the status bar is healed now, and the lock's resume that follows needn't
     * heal again. Home's locked resume shows the lock as before. Main thread.
     */
    fun homeIntent(context: Context, broughtByUs: Boolean) {
        val now = SystemClock.elapsedRealtime()
        // Design 59d §8.16 (§8.9's option (b)): the lock this Home start brings back asks for the unlock at once - where no
        // heal can help (no navigation bar of SystemUI's: Quickstep never hears that Home is disabled), the swipe becomes
        // "a flash, then the pad". Decided before the heal, which waits 5 s between its own runs.
        // Q-9: the cheap reads first - Telecom's binder call only for a candidate.
        if (mode == LockMode.LOCKED && !broughtByUs && gestureAskDue(
                locked = mode == LockMode.LOCKED,
                interactive = interactive(context),
                broughtByUs = broughtByUs,
                lockWasUp = PinLockActivity.instances > 0,
                callLive = callLiveNow(context),
                lastScreenOnElapsedMs = lastScreenOnElapsed,
                lastNoticeElapsedMs = lastNoticeElapsed,
                lastAskElapsedMs = gestureAskAt,
                nowElapsedMs = now,
            )
        ) {
            gestureAskAt = now
            gestureAskOffs = screenOffs
            gestureAskPending = true
            Log.i(LOG_TAG, "The system's Home while LOCKED: the lock asks for the unlock when it is back")
        }
        if (!systemHomeHealDue(mode == LockMode.LOCKED, interactive(context), broughtByUs, systemHomeHealAt, now, lockTaskRunning(context))) return
        systemHomeHealAt = now
        lockResumedHealAt = now
        Log.i(LOG_TAG, "The system's Home while LOCKED (a home gesture got through): lock task's flags healed")
        healStatusBar(context, HealTrigger.SYSTEM_HOME)
    }

    /** Design 59d §8.16: whether the lock's resume asks for the unlock now - the gesture ask [homeIntent] marked, taken
     * once and only within [GESTURE_ASK_WINDOW_MS] ([gestureAskTaken]). Main thread. */
    fun takeGestureAsk(context: Context): Boolean {
        if (!gestureAskPending) return false
        gestureAskPending = false
        return gestureAskTaken(gestureAskAt, gestureAskOffs, screenOffs, interactive(context), callLiveNow(context), SystemClock.elapsedRealtime())
    }

    private val bootCompletedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BOOT_COMPLETED) healStatusBar(context, HealTrigger.BOOT_COMPLETED)
        }
    }

    /** Our call screen in front of the lock (inside the lock task - our package is pinned). */
    private fun showCall(context: Context) {
        try {
            startOwn(context, com.kidslauncher.mdm.calls.InCallActivity.intent(context), "the call screen")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't bring the call screen to the front", e)
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    /** Design 105 §2.2: the screen-on's pass once the settle is over ([LockTaskChrome.screenChanged]) - it reads the lock
     * and the screen as they are then; posted at every screen-on and run only while a rule keeps clocks out (code QA M1:
     * a rule applied inside the settle). */
    private val clockSettlePass = Runnable {
        val app = appContext ?: return@Runnable
        if (LockTaskChrome.ruleClockPins.isNotEmpty()) refreshChrome(app)
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val app = context.applicationContext
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                screenOffs++
                lastScreenOffElapsed = SystemClock.elapsedRealtime()
                screenOnPowerWake = false
                // Design 59d §8.16 (Q-2): a gesture's mark dies with its screen-on.
                gestureAskPending = false
                // Design 59b §3: the face's re-front cap is per screen-on; an ask dies with the screen-off.
                faceRefronts = FaceRefronts()
                androidAskAt = null
                androidCancelledAskAt = null
                androidWaited = false
                // Design 144 §7.2: our broadcast's stamp (a field; the pairing's list is written after the lock-up).
                screenOffCastAt = System.currentTimeMillis()
                // The lock-up first ([lockUp]). This broadcast comes after the display is off, and the
                // lock can't draw while dark: it is drawn only after the next screen-on (design 32).
                rememberAlarm(app)
                // The power button silences a VoIP ring on a ringing lock; a ring that began
                // unlocked starts ringing at this screen-off instead (qa-16-17-code #5).
                if (screenOffSilencesRing(mode == LockMode.LOCKED, VoipCalls.phase == VoipPhase.RINGING)) {
                    silencedRing = VoipCalls.ringId
                }
                dispatch(app, LockEvent.ScreenOff(ourCall(), systemCall(app), VoipCalls.phase))
                FrontReads.screenCast(on = false, atMs = screenOffCastAt)
                // Design 144 §7.8: the loop bound and its ceiling are per screen-on.
                loopBound = LoopBound()
                endPoll("the screen went off")
                // Design 105 §2.2: a rule's clocks are back in the kiosk's list while dark - one pass now (a LOCKED edge's
                // pass above already added them; LOCKED keeps them in).
                handler.removeCallbacks(clockSettlePass)
                LockTaskChrome.screenChanged(on = false, SystemClock.elapsedRealtime())
                if (LockTaskChrome.ruleClockPins.isNotEmpty() && !chromeLocked) refreshChromeNow(app)
                // Design 59 §3.3: as Android's face, Android must be locked under the glance - checked once it slept.
                handler.removeCallbacks(androidSleepCheck)
                if (AndroidLock.faceOn && mode == LockMode.LOCKED) handler.postDelayed(androidSleepCheck, ANDROID_SLEEP_CHECK_MS)
                syncVoipRinger(app)
                ScreenTimeTracker.update(app)
                // Bug 25b-B: the rest waits until the lock just started has had the main thread for
                // its first frame - the activity's creation runs only after this receiver returns.
                handler.removeCallbacks(screenOffWork)
                handler.postDelayed(screenOffWork, SCREEN_OFF_WORK_DELAY_MS)
            } else {
                // Design 59: as Android's face, USER_PRESENT is [userPresentReceiver]'s (should it ever come here too).
                if (intent.action == Intent.ACTION_USER_PRESENT && AndroidLock.faceOn) return
                // A wake before the sleep check: the glance's resume decides (59 §3.3).
                if (intent.action == Intent.ACTION_SCREEN_ON) handler.removeCallbacks(androidSleepCheck)
                // First, synchronously: end the Play update window before anything else (QA
                // step 7 #8); the full re-apply follows in the background.
                // Back on before the screen-off's deferred work ran: it is dropped (the screen-on's
                // own re-checks follow; a status-bar heal now would be visible).
                handler.removeCallbacks(screenOffWork)
                if (intent.action == Intent.ACTION_SCREEN_ON) {
                    // Design 144 §7.2: our broadcast for the pairing, and the wake the next wake read must reach.
                    FrontReads.screenCast(on = true, atMs = System.currentTimeMillis())
                    FrontReads.refreshAccess(app)
                    lastScreenOnElapsed = SystemClock.elapsedRealtime()
                    // PLAN 1o: a new screen-on's tag - from the last stamp; later stamps may set it, none clears it.
                    screenOnPowerWake = powerWakeTag(false, powerChangedAt, lastScreenOnElapsed, lastScreenOffElapsed)
                    // Design 105 §2.2: lit past the settle, a rule's clocks leave the list again unless LOCKED by then.
                    handler.removeCallbacks(clockSettlePass)
                    LockTaskChrome.screenChanged(on = true, SystemClock.elapsedRealtime())
                    handler.postDelayed(clockSettlePass, ALARM_SCREEN_SETTLE_MS + CLOCK_SETTLE_PASS_MARGIN_MS)
                    // Design 59b §6: one line per screen-on with the keyguard read (the screen-off has its lock-up's).
                    AndroidLock.note(app, "screen-on")
                    // E7's M1: the re-send cap is per screen-on - a power press always brings a ringing alarm's screen back.
                    com.kidslauncher.mdm.badges.AlarmNoticeReader.screenOn()
                    // Gap closed 2026-11-02 (code QA L6): the resumed lock looks for a still-ringing alarm's screen now.
                    screenOnListeners.toList().forEach { listener -> runCatching { listener() } }
                    // Design 75: the lock's weather pulled now when its answer is stale (in the background).
                    com.kidslauncher.mdm.weather.WeatherPull.atScreenOn(app)
                    PlayRuntime.suspendStoreAtScreenOn(app)
                    // Design 156 §5: a login mode past its end never shows Chrome after a wake (its alarm is inexact).
                    com.kidslauncher.mdm.logins.LoginWindow.modeScreenOn(app)
                    // Design 150 §2.4: outside Aurora's window, what is open (the install restrictions, Aurora) closes
                    // here - read first, so nothing is written in the usual case.
                    com.kidslauncher.mdm.play.AuroraStore.closeNow(app)
                    // No self-update commit while someone uses the phone (step 11).
                    com.kidslauncher.mdm.server.SelfUpdate.onScreenOn(app)
                }
                // Design 19: a command stream that is down or went silent while the phone slept
                // reconnects now - a lift or a lock matters most while the phone is in use.
                com.kidslauncher.mdm.server.CommandListenerService.checkStream("screen")
                // F3C-2: Telecom's own calls have no listener - a boot Home waiting for a call looks again.
                BootHome.callMayHaveEnded(app)
                // May start the time-rule screen - the PIN lock then goes above it. A parent-PIN
                // window that ended in the phone's sleep locks again now (design 24b).
                TimeRulesRuntime.recheck(app, com.kidslauncher.mdm.server.RelockTrigger.SCREEN_ON)
                // Design 59d step C (§8.5): face and lockOnTop read here, not stored - a new process has lockOnTop false.
                dispatch(app, LockEvent.ScreenOn(lockResumed, ourCall(), systemCall(app), VoipCalls.phase, face = AndroidLock.faceOn, lockOnTop = lockOnTop))
                // Design 16d decision 1: the boot's first screen-on heals the status bar once more.
                if (intent.action == Intent.ACTION_SCREEN_ON && !screenOnHealed) {
                    screenOnHealed = true
                    healStatusBar(app, HealTrigger.FIRST_SCREEN_ON)
                }
            }
        }
    }

    /**
     * Design 59 §3.3, [FaceTrigger.SLEEP_CHECK]: [ANDROID_SLEEP_CHECK_MS] after a screen-off while LOCKED and still
     * dark, Android's keyguard must be locked under the glance - else RELOCK (`lockNow`). Main thread.
     */
    private val androidSleepCheck = Runnable {
        val app = appContext ?: return@Runnable
        if (!AndroidLock.faceOn || mode != LockMode.LOCKED || interactive(app)) return@Runnable
        when (AndroidLock.step(app, FaceTrigger.SLEEP_CHECK)) {
            FaceStep.RELOCK -> AndroidLock.relock(app, "the sleep check")
            FaceStep.STAY -> AndroidLock.sawLocked(screenOffs)
            else -> Unit
        }
    }

    /**
     * Design 59 (the run's bug 1): `USER_PRESENT`, registered EXPORTED for that action alone - SystemUI sends it.
     * As Android's face: the mark ([AndroidLock.userPresent]),
     * then [FaceTrigger.USER_PRESENT] - Android open: the glance leaves, through the live lock (a row's target
     * opens, an open ask's answer first) or, with none, here. Main thread.
     */
    private val userPresentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_PRESENT) return
            // Design 166 part 1 (code QA M2): the boot hold's bound counts from the first unlock.
            BootHold.unlocked(context.applicationContext)
            // Design 105 (code QA L1): Android's keyguard is gone - a rule's clocks leave the list (whatever the face).
            if (LockTaskChrome.ruleClockPins.isNotEmpty()) refreshChrome(context.applicationContext)
            // Design 161 D21: every unlock reaches the kid's Monday notice (it counts the due days first, off this thread).
            com.kidslauncher.mdm.timerules.ScreenUseHistory.onUnlock(context.applicationContext)
            if (!AndroidLock.faceOn) return
            val app = context.applicationContext
            // S3-2: Android's keyguard is done only with the screen on - a late broadcast after a screen-off (it
            // rides the background queue) never marks the next wake.
            if (!interactive(app)) return
            AndroidLock.userPresent()
            // Design 59b §3: Android open - the face's re-front count starts again (design 144 §7.8: the loop bound too).
            faceRefronts = FaceRefronts()
            loopBound = LoopBound()
            androidWaited = false
            AndroidLock.note(app, "USER_PRESENT")
            if (mode != LockMode.LOCKED) return
            if (AndroidLock.step(app, FaceTrigger.USER_PRESENT) != FaceStep.LEAVE) return
            val hook = androidUnlockHook
            if (hook != null) hook() else dispatch(app, LockEvent.Unlocked(screenOffs, screenOffs))
        }
    }

    /**
     * The screen-off's work that the lock doesn't need first (bug 25b-B), [SCREEN_OFF_WORK_DELAY_MS]
     * after it; dropped if the screen came back on meanwhile ([screenOffWorkDue]).
     */
    private val screenOffWork = Runnable {
        val app = appContext ?: return@Runnable
        if (!screenOffWorkDue(interactive(app))) return@Runnable
        // Step 11: a screen-off may end the update fence in the new build, and starts the
        // wait for the self-update window.
        com.kidslauncher.mdm.server.UpdateFence.onFront(app)
        com.kidslauncher.mdm.server.SelfUpdate.onScreenOff(app)
        // The nightly Play update window opens when the screen goes off inside it.
        try {
            reevaluateLockReasonFromCache(app)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Re-check at screen off failed", e)
        }
        // Design 16d decision 1: lock task's status-bar flags sent to SystemUI again while
        // the screen is off - a SystemUI or quickstep restart isn't visible to an app.
        healStatusBar(app, HealTrigger.SCREEN_OFF)
        // The lock-up after the next screen-on needs no visible heal of its own (bug 25b-C).
        screenOffHealed = true
    }

    /**
     * A call is live - ours, a VoIP call, or one the system dialer shows (qa-25b-25f M1): the
     * camera stays enabled by policy then, even while LOCKED (a video call answered from the
     * lock). Written on the main thread at each call event, read by CameraLock's thread.
     */
    @Volatile
    var callForCamera = false
        private set

    private fun updateCallForCamera(context: Context, telecom: Boolean) {
        val now = cameraCallActive(ourCall(), VoipCalls.phase != VoipPhase.NONE, telecom)
        if (now == callForCamera) return
        callForCamera = now
        CameraLock.onLockChanged(context.applicationContext)
    }

    private val callsListener: () -> Unit = {
        val ctx = appContext
        val any = OngoingCalls.hasLiveCall
        if (ctx != null) updateCallForCamera(ctx, telecomInCall(ctx))
        if (ctx != null && callsSeen && !any) dispatch(ctx, LockEvent.CallsEnded(interactive(ctx)))
        callsSeen = any
        // F3C-2: a boot Home start declined for a call comes at its end.
        if (ctx != null && !any) BootHome.callMayHaveEnded(ctx)
    }

    /**
     * From [VoipCalls] (main thread): a VoIP ring began - the lock wakes, rings and shows its card;
     * the exemption ended - the lock comes back, as after a phone call (design 17).
     */
    fun onVoipPhase(context: Context, before: VoipPhase, after: VoipPhase) {
        val app = context.applicationContext
        // Another call (emergency included), the emergency flow or a ringing alarm always win
        // (qa-16-17-code #1): no card and no wake over them, and the lock doesn't come back over them.
        val telecom = telecomInCall(app)
        updateCallForCamera(app, telecom)
        // Design 59's prototype: a VoIP call over Android's keyguard (its call screen shows only if showWhenLocked).
        if (AndroidLock.faceOn) AndroidLock.note(app, "VoIP $before -> $after (${VoipCalls.ringingPackage ?: "-"})")
        val ours = ourCall()
        val emergency = emergencyFlowNow(telecom)
        val alarm = alarmNow(app)
        if (after != VoipPhase.RINGING) handler.removeCallbacks(voipGrace)
        if (after == VoipPhase.RINGING && before != VoipPhase.RINGING) {
            // Design 59b §4: as Android's face with Android locked, the ring's full-screen intent is the platform's - no
            // lock-up or wake of ours; the grace's timer decides after VOIP_PLATFORM_GRACE_MS (N4).
            val platform = voipPlatformRing(AndroidLock.refrontHeld(app), VoipCalls.ringHasFullScreen)
            voipPlatformRingId = if (platform) VoipCalls.ringId else null
            dispatch(app, LockEvent.VoipRinging(ours, !ours && telecom, emergency, alarm, platformRing = platform))
            handler.removeCallbacks(voipGrace)
            if (platform) handler.postDelayed(voipGrace, VOIP_PLATFORM_GRACE_MS)
        }
        if (after == VoipPhase.NONE && before != VoipPhase.NONE) {
            // Design 144 §7.11: the reopen's marks are this call's.
            voipReopenOffs = null
            voipNoMoreReopen = false
            dispatch(app, LockEvent.VoipEnded(interactive(app), ours, !ours && telecom, emergency, alarm))
            BootHome.callMayHaveEnded(app)
        }
    }

    /** The ring the power button (or Avvis) silenced ([VoipCalls.ringId]). */
    private var silencedRing: Long? = null

    /** The ring Avvis dismissed: the card stays hidden for it (qa-16-17-code #3). */
    private var dismissedRing: Long? = null

    val voipRingDismissed: Boolean get() = VoipCalls.ringId != null && VoipCalls.ringId == dismissedRing

    /** Avvis on the card: this ring's card goes and it stays silent, whatever the decline did. */
    fun dismissVoipRing(context: Context) {
        dismissedRing = VoipCalls.ringId
        silencedRing = VoipCalls.ringId
        syncVoipRinger(context)
    }

    /** The ring Svar silenced, and this ring's silence before it (qa-17b-code #1). */
    private var answeredRing: Long? = null
    private var silencedBeforeAnswer: Long? = null

    /** Svar on the card went out (17b QA #6): after the answer action this ring is silent - the app
     * cancels its ring only once the call is joined, seconds later; after the app's own ring screen
     * it rings on ([answerSilences], qa-17b-code #1). */
    fun answeredVoipRing(context: Context, sent: VoipAnswerSent) {
        if (!answerSilences(sent)) return
        val ring = VoipCalls.ringId ?: return
        answeredRing = ring
        silencedBeforeAnswer = silencedRing
        silencedRing = ring
        syncVoipRinger(context)
    }

    /** Svar's start was refused (the lock never left the front): the ring is as before Svar. */
    fun voipAnswerRefused(context: Context) {
        silencedRing = silenceAfterRefusedAnswer(silencedRing, answeredRing, silencedBeforeAnswer)
        answeredRing = null
        syncVoipRinger(context)
    }

    /** The lock's try at the app's own ring screen (design 17b), one per ring. */
    private var voipFsiTry: VoipFsiTry? = null

    /** Design 59b §4: the ring ([VoipCalls.ringId]) whose full-screen intent is the platform's ([voipPlatformRing]);
     * `null` = none. Main thread. */
    private var voipPlatformRingId: Long? = null

    /** The glance's last pause (elapsed; `null` = none in this process) - "resumed since the ring's first sight". */
    private var lockPausedAt: Long? = null

    /**
     * Design 59b §4 (N4): the platform ring's grace timer, posted at the ringing edge and dropped when the ring ends -
     * [voipRingStep] after [VOIP_PLATFORM_GRACE_MS]: the one heads-up send, "the platform had its turn" (the card), or,
     * still dark, the wake and the card. Main thread.
     */
    private val voipGrace: Runnable = Runnable {
        val app = appContext ?: return@Runnable
        val ringId = VoipCalls.ringId
        if (ringId == null || ringId != voipPlatformRingId) return@Runnable
        val now = SystemClock.elapsedRealtime()
        val grace = voipRingStep(
            ringId = ringId,
            locked = mode == LockMode.LOCKED,
            dismissed = voipRingDismissed,
            otherScreen = voipOtherScreen(app),
            hasFullScreen = VoipCalls.ringHasFullScreen,
            last = voipFsiTry,
            resumedSinceRing = lockResumed && (lockPausedAt ?: Long.MIN_VALUE) < ringId,
            interactive = interactive(app),
            androidLocked = AndroidLock.refrontHeld(app),
            nowElapsedMs = now,
        )
        when (grace.act) {
            VoipGraceAct.NONE -> Unit
            VoipGraceAct.WAIT -> handler.postDelayed(voipGrace, grace.waitMs)
            VoipGraceAct.SEND -> {
                val sent = VoipCalls.showRingScreen(app)
                voipFsiTry = VoipFsiTry(ringId, now, sent)
                Log.i(ANDROID_LOCK_TAG, "VoIP ring: the heads-up case - the app's ring screen ${if (sent) "sent" else "couldn't be sent: the card"}")
                if (sent) handler.postDelayed({ VoipCalls.changed() }, VOIP_FSI_CHECK_MS)
            }
            VoipGraceAct.PLATFORM -> {
                voipFsiTry = VoipFsiTry(ringId, now, sent = false)
                Log.i(ANDROID_LOCK_TAG, "VoIP ring: the platform had its turn - the card from here")
            }
            VoipGraceAct.WAKE -> {
                voipFsiTry = VoipFsiTry(ringId, now, sent = false)
                Log.i(ANDROID_LOCK_TAG, "VoIP ring: still dark after the grace - the wake and the card")
                gatedStart(app, "VoipRinging's wake") { show(app, wake = WakeKind.VOIP) }
            }
        }
        // The glance renders the ring again (the card after PLATFORM or WAKE).
        if (grace.act != VoipGraceAct.WAIT && grace.act != VoipGraceAct.NONE) VoipCalls.changed()
    }

    /** Another call (ours or Telecom's, emergency included) or the emergency dialer flow is on: no
     * VoIP intent is ever sent ([VoipCalls] checks it at every send, 17b QA #5). */
    fun voipCallOrEmergency(context: Context): Boolean {
        val telecom = telecomInCall(context.applicationContext)
        return ourCall() || telecom || emergencyFlowNow(telecom)
    }

    /** ... or a ringing alarm: no card, no ring screen and no ring (qa-16-17-code #1, 17b QA #5). */
    fun voipOtherScreen(context: Context): Boolean = voipCallOrEmergency(context) || alarmNow(context.applicationContext)

    /** What the lock shows for the current ring ([voipRingUi]). Main thread. */
    fun voipRingUiNow(context: Context): VoipRingUi {
        val ringId = VoipCalls.ringId ?: return VoipRingUi.NONE
        return voipRingUi(
            ringId = ringId,
            locked = mode == LockMode.LOCKED,
            dismissed = voipRingDismissed,
            otherScreen = voipOtherScreen(context),
            hasFullScreen = VoipCalls.ringHasFullScreen,
            last = voipFsiTry,
            nowElapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    /** The lock left the front: the heads-up send's ring screen came up (59b §4) - a later resume in the same ring shows
     * the card, never a second try. */
    fun voipLockLeft() = notePause(wakeCovered = false)

    /** [VoipWakeActivity] paused: [covered] = before it finished itself (something came over it -
     * SystemUI's own launch of the app's full-screen intent, qa-17b-code #5). */
    fun voipWakePaused(covered: Boolean) {
        notePause(wakeCovered = covered)
    }

    private fun notePause(wakeCovered: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val isTry = pauseIsTry(wakeCovered)
        val next = voipTryAfterPause(voipFsiTry, VoipCalls.ringId, isTry, now)
        if (next != null && next.ringId != voipFsiTry?.ringId) Log.i(LOG_TAG, "The VoIP ring screen came up without our send")
        voipFsiTry = next
    }

    /** The lock's own ring on or off ([voipRingWanted]); on every VoIP evaluation (also the 2 s
     * poll while it rings) and every lock-mode change. Main thread. */
    fun syncVoipRinger(context: Context) {
        val app = context.applicationContext
        val ringing = VoipCalls.phase == VoipPhase.RINGING
        val wanted = ringing && voipRingWanted(
            ringing = true,
            locked = mode == LockMode.LOCKED,
            silenced = VoipCalls.ringId != null && VoipCalls.ringId == silencedRing,
            otherCall = ourCall() || telecomInCall(app),
            emergencyFlow = emergencyFlowNow(telecomInCall(app)),
            alarmRinging = alarmNow(app),
            callService = VoipCalls.ringCallServiceUp,
        )
        if (wanted) VoipRinger.start(app) else if (VoipRinger.active) VoipRinger.stop(app)
        // Design r7 §1.1.3: a ring that began LOCKED, or during which the phone locked.
        VoipCalls.noteRingWhileLocked(app, locked = mode == LockMode.LOCKED)
    }

    /** The emergency flow as the re-front check sees it: tapped < 2 min ago, until its call ended. */
    private fun emergencyFlowNow(telecom: Boolean): Boolean {
        if (emergencyFlowUntilElapsed > 0L && telecom) emergencyCallSeen = true
        return SystemClock.elapsedRealtime() < emergencyFlowUntilElapsed && !(emergencyCallSeen && !telecom)
    }

    /** A clock app's alarm is probably ringing ([alarmRingingNow]): its ringing notification is up (bug 2026-11-02,
     * a2 - the yield lasts while it rings, bounded by [ALARM_NOTICE_MAX_MS]), or the window after its time. */
    private fun alarmNow(context: Context): Boolean {
        rememberAlarm(context)
        return alarmRingingNow(
            com.kidslauncher.mdm.badges.AlarmNoticeReader.ringing(clockPackages()), rememberedAlarmMs, System.currentTimeMillis(),
            alarmsSilenced = com.kidslauncher.mdm.timerules.ZenRuleRuntime.silencesAlarms(),
        )
    }

    /** The key of the alarm screen last re-sent, until [alarmScreenCheck] looked (code QA L2). Main thread. */
    private var alarmScreenSentKey: String? = null

    /** Told at every screen-on (the lock re-arms its alarm-screen check there instead of polling in the dark, code QA
     * L6). Main thread. */
    private val screenOnListeners = mutableListOf<() -> Unit>()

    fun addScreenOnListener(listener: () -> Unit) { if (listener !in screenOnListeners) screenOnListeners += listener }
    fun removeScreenOnListener(listener: () -> Unit) { screenOnListeners -= listener }

    /**
     * Gap closed 2026-11-02: the resumed lock, settled [ALARM_SCREEN_SETTLE_MS], brings a still-ringing alarm's screen
     * back over itself ([alarmScreenStep], [com.kidslauncher.mdm.badges.AlarmNoticeReader.screenKey]) - the kid pressed
     * power while it rang and the screen-off's lock-up covered it. Sent from [context], the visible lock; one of our own
     * starts for the face's loss rule. The screen that comes up is yielded to ([AlarmNotices.resent]); Stop or Snooze
     * brings the lock back. [typing]: always false since design 132 (no keypad). E7's M1: [timeRuleScreen] - the resumed time-rule screen
     * asks, in charge while not LOCKED (after a PIN unlock the alarm may still ring); no yield there, so no check.
     * Returns the step taken - [AlarmScreenStep.SEND] only when it went (the PIN lock then runs [alarmScreenCheck] after
     * [ALARM_SCREEN_CHECK_MS]). Main thread.
     */
    fun sendAlarmScreen(context: Context, typing: Boolean, timeRuleScreen: Boolean = false): AlarmScreenStep {
        val app = context.applicationContext
        val reader = com.kidslauncher.mdm.badges.AlarmNoticeReader
        val telecom = telecomInCall(app)
        // Design 105 §3: the time-rule screen never sends a screen a rule keeps out of the kiosk's list (it is refused).
        val clocks = if (timeRuleScreen) pinnedClocks() else clockPackages()
        // The PIN lock's send opens the yield, so it keeps to the yield's bound (E7 code QA 2); past it the PIN, then the
        // time-rule screen, reaches the ringing screen.
        val key = reader.screenKey(clocks, inYield = !timeRuleScreen, timeRule = timeRuleScreen)
        // The PIN lock while LOCKED, the time-rule screen while not (LOCKED, the PIN lock is above it).
        val inCharge = if (timeRuleScreen) mode != LockMode.LOCKED else mode == LockMode.LOCKED
        val step = alarmScreenStep(
            key, inCharge, interactive(app), ourCall() || telecom || emergencyFlowNow(telecom),
            typing = typing, coverWaits = false,
            alarmsSilenced = com.kidslauncher.mdm.timerules.ZenRuleRuntime.silencesAlarms(),
        )
        if (step != AlarmScreenStep.SEND || key == null) return step
        noteOwnStart("the ringing alarm's screen")
        val sent = reader.sendScreen(context, key, clocks)
        Log.i(LOG_TAG, if (sent) "The ringing alarm's screen sent again" else "The ringing alarm's screen couldn't be sent")
        if (!timeRuleScreen) alarmScreenSentKey = key.takeIf { sent } else if (sent) reader.sentFromTimeRule(key)
        return if (sent) AlarmScreenStep.SEND else AlarmScreenStep.NONE
    }

    /** E7's M1: the time-rule screen's alarm row - an allowed clock's alarm rings, its screen kept, not silenced by a
     * silent rule ([alarmRingingNow]'s rule: nobody hears it). Main thread. */
    fun alarmToStop(): Boolean = !com.kidslauncher.mdm.timerules.ZenRuleRuntime.silencesAlarms() &&
        com.kidslauncher.mdm.badges.AlarmNoticeReader.openable(pinnedClocks())

    /** Design 105 §3: the clocks a rule keeps out of the kiosk's list while unlocked ([LockTaskChrome.ruleClockPins]) -
     * none while LOCKED, which pins them. */
    fun unpinnedClocks(): Set<String> = if (mode == LockMode.LOCKED) emptySet() else LockTaskChrome.ruleClockPins

    /** The lock's clock apps less [unpinnedClocks]: the ones whose ringing screen the time-rule screen may send or open. */
    private fun pinnedClocks(): Set<String> = clockPackages() - unpinnedClocks()

    /** Design 105 §3: the time-rule screen's alarm buttons - a ringing alarm of a clock a rule keeps out of the list, its
     * non-activity actions; null = none (no row, also while a silent rule silences alarms). Main thread. */
    fun alarmStops(): com.kidslauncher.mdm.badges.AlarmNoticeReader.AlarmStops? =
        if (com.kidslauncher.mdm.timerules.ZenRuleRuntime.silencesAlarms()) {
            null
        } else {
            com.kidslauncher.mdm.badges.AlarmNoticeReader.stops(clockPackages() intersect unpinnedClocks())
        }

    /** Design 105 §3: the kid tapped the alarm row's button [index] for [key] ([alarmStops]) - its Dismiss or Snooze sent,
     * never an activity. Main thread. */
    fun stopRingingAlarm(context: Context, key: String, index: Int) {
        val sent = com.kidslauncher.mdm.badges.AlarmNoticeReader.sendStop(context, key, index, clockPackages())
        Log.i(LOG_TAG, if (sent) "The ringing alarm's action sent from its row" else "The ringing alarm's action couldn't be sent")
    }

    /** E7's M1: the kid tapped the alarm row - the ringing screen, uncapped (a tap can't loop), from [context], the
     * visible time-rule screen; the screen's own send then skips that ring (E7b's L1). Main thread. */
    fun openRingingAlarm(context: Context) {
        val reader = com.kidslauncher.mdm.badges.AlarmNoticeReader
        val clocks = pinnedClocks()
        val key = reader.screenKey(clocks, capped = false) ?: return
        noteOwnStart("the ringing alarm's screen")
        val sent = reader.sendScreen(context, key, clocks)
        if (sent) reader.sentFromTimeRule(key)
        Log.i(LOG_TAG, if (sent) "The ringing alarm's screen opened from its row" else "The ringing alarm's screen couldn't be sent")
    }

    /** [ALARM_SCREEN_CHECK_MS] after a re-send (code QA L2, as 17b's check): the lock still in front means nothing came
     * up - that ring's yield closes again ([com.kidslauncher.mdm.badges.AlarmNoticeReader.sendCameToNothing]). The
     * lock's pause drops the check (it left the front: the screen came). Main thread. */
    fun alarmScreenCheck() {
        val key = alarmScreenSentKey ?: return
        alarmScreenSentKey = null
        if (!lockResumed) return
        com.kidslauncher.mdm.badges.AlarmNoticeReader.sendCameToNothing(key)
        Log.i(LOG_TAG, "The ringing alarm's screen didn't come up: its yield closes")
    }

    // ---- the notice wake (launcher round 7 §3) ------------------------------------------------

    /** The parent's "Wake the screen for a notification" (`launcher_ui.lock_wake_on_notification`),
     * from the cached policy at process start and every accepted sync ([noticeWakeSwitch]). */
    @Volatile
    var noticeWakeOn = false
        private set

    /** A sync's value arrived: the cache read at process start never overwrites it. */
    @Volatile
    private var noticeWakeFresh = false

    /** This process's start, the last lock-up and the last notice wakes (elapsed). Main thread. */
    private var processStartElapsed = 0L
    private var lockUpAtElapsed: Long? = null
    private var noticeWakes: List<Long> = emptyList()

    /** A proximity read is running: a second notice meanwhile is the same wake. Main thread. */
    private var proximityReading = false

    /** After every accepted sync (`MdmSyncWorker`): the switch as the parent set it now. */
    fun noticeWakeSwitch(ui: com.kidslauncher.mdm.server.dto.LauncherUi?) {
        noticeWakeFresh = true
        setNoticeWake(ui?.lockWakeOnNotification == true)
        setNoticeAlert(noticeAlertOf(ui?.lockNoticeAlert))
        setFrontReads(ui?.lockFrontReads == true)
    }

    /** Design 144 §7.14: the parent's off switch (`launcher_ui.lock_front_reads`; missing = off, today's path). */
    private fun setFrontReads(on: Boolean) {
        if (on != FrontReads.switchOn) Log.i(ANDROID_LOCK_TAG, "front reads: ${if (on) "on" else "off"}")
        FrontReads.switchOn = on
        appContext?.let { FrontReads.refreshAccess(it) }
    }

    /**
     * The gate's B-1: on main, right before `ProcessStart`'s dispatch - the cached policy's `lock_front_reads` (unless a
     * sync came first, [frontSwitchAtStart]) and usage access as it is now. Read only off the main thread, they came
     * 18-24 ms after the start on 16 (§6cr), which then took today's path over the emergency dialer. The cached policy is
     * decoded once and memoised (`cachedPolicy`); the start-up path decodes it on main already. Main thread.
     */
    private fun frontReadsAtStart(app: Context) {
        val cached = try {
            (com.kidslauncher.mdm.server.cachedPolicy() as? com.kidslauncher.mdm.server.CachedPolicy.Ok)?.policy?.launcherUi?.lockFrontReads
        } catch (e: Exception) {
            null
        }
        val on = frontSwitchAtStart(noticeWakeFresh, FrontReads.switchOn, cached)
        if (on != FrontReads.switchOn) Log.i(ANDROID_LOCK_TAG, "front reads: ${if (on) "on" else "off"}")
        FrontReads.switchOn = on
        FrontReads.refreshAccessNow(app)
    }

    /** Process start (off the main thread): the `Ok` cached policy's switch, unless a sync came first. */
    private fun noticeWakeFromCache() {
        val ui = try {
            (com.kidslauncher.mdm.server.cachedPolicy() as? com.kidslauncher.mdm.server.CachedPolicy.Ok)?.policy?.launcherUi
        } catch (e: Exception) {
            null
        }
        if (!noticeWakeFresh) setNoticeWake(ui?.lockWakeOnNotification == true)
        if (!noticeWakeFresh) setNoticeAlert(noticeAlertOf(ui?.lockNoticeAlert))
        if (!noticeWakeFresh) setFrontReads(ui?.lockFrontReads == true)
    }

    private fun setNoticeWake(on: Boolean) {
        if (on != noticeWakeOn) Log.i(LOG_TAG, "Notice wake: ${if (on) "on" else "off"}")
        noticeWakeOn = on
    }

    /** The parent's Av / Vibrer / Lyd (`launcher_ui.lock_notice_alert`, design 130; design 82 W3's buzz switch before
     * it), read where the wake's switch is ([noticeWakeSwitch], [noticeWakeFromCache]). */
    @Volatile
    var noticeAlert = NoticeAlert.OFF
        private set

    /** The last notice buzz or sound (elapsed; `null` = none in this process): one gap for both. Main thread. */
    private var noticeBuzzAt: Long? = null

    /** The notice sound's own thread (code QA M1: the ringtone's lookup and player setup read storage and the media
     * server, never on the main thread). [noticeRingtone] and [noticeFocus] are touched on it alone. */
    private val noticeSoundHandler: Handler by lazy {
        Handler(android.os.HandlerThread("notice-sound").apply { start() }.looper)
    }

    /** The token of the pending release ([noticeSoundRelease]) on [noticeSoundHandler]. */
    private val noticeSoundReleaseToken = Any()

    /** The playing notice sound, kept until it is released (a collected [android.media.Ringtone] could cut its
     * player short). The notice-sound thread alone. */
    private var noticeRingtone: android.media.Ringtone? = null

    /** The transient focus held while the notice sound plays (code QA L2). The notice-sound thread alone. */
    private var noticeFocus: android.media.AudioFocusRequest? = null

    private fun setNoticeAlert(alert: NoticeAlert) {
        if (alert != noticeAlert) Log.i(LOG_TAG, "Notice alert: ${alert.name.lowercase()}")
        noticeAlert = alert
    }

    /**
     * Design 82 W3 and design 130: one short buzz, or Android's notification sound once, for a notice that came - when
     * [noticeBuzzAllowed] says so; [noticeAlertAction] picks which by the ringer. Apart from the wake: neither its
     * switch, the lit screen nor the proximity read is asked (a pocket is where a buzz matters, and there the screen
     * never lights). `USAGE_NOTIFICATION` for both, so Android's own vibration settings, the notification volume and
     * Do Not Disturb apply. Carries nothing about the notice. Never throws. Main thread.
     * Code QA L3: what is in memory answers first - the choice, the lock's mode, the gap - before anything is read
     * from the system (the ringer, the filter); [busy] is [noticeCame]'s one read, shared with the wake's gate
     * ([noticeUpdated] reads its own: it has no wake).
     */
    private fun noticeBuzz(app: Context, now: Long, busy: NoticeBusy) {
        val alert = noticeAlert
        if (alert == NoticeAlert.OFF) return
        if (mode != LockMode.LOCKED) return
        val sinceLast = noticeBuzzAt?.let { now - it }
        if (!noticeBuzzGapOver(sinceLast)) return
        try {
            val ringerMode = app.getSystemService(AudioManager::class.java)?.ringerMode
            val allowed = noticeBuzzAllowed(
                switchOn = true,
                mode = mode,
                busy = busy,
                ringerMode = ringerMode,
                interruptionFilter = app.getSystemService(android.app.NotificationManager::class.java)?.currentInterruptionFilter,
                ruleSilent = com.kidslauncher.mdm.timerules.ZenRuleRuntime.ruleSilent(),
                sinceLastBuzzMs = sinceLast,
            )
            val action = noticeAlertAction(alert, ringerMode)
            if (!allowed || action == NoticeAlertAction.NONE) return
            noticeBuzzAt = now
            if (action == NoticeAlertAction.SOUND) {
                noticeSound(app)
                return
            }
            val vibrator = app.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator ?: return
            vibrator.vibrate(
                android.os.VibrationEffect.createOneShot(NOTICE_BUZZ_MS, android.os.VibrationEffect.DEFAULT_AMPLITUDE),
                android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_NOTIFICATION),
            )
            Log.i(LOG_TAG, "Notice buzz")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Notice buzz failed", e)
        }
    }

    /**
     * Design 130: Android's default notification sound once (`Settings.System.DEFAULT_NOTIFICATION_URI`), with
     * `USAGE_NOTIFICATION` attributes set before `play()` and a transient focus that lets music duck (code QA L2). A
     * default of "None" gives no ringtone: nothing plays. The one before is released first, and each is released
     * [NOTICE_SOUND_RELEASE_MS] after it started (code QA L1: a notification sound is shorter). The work runs on
     * [noticeSoundHandler] (code QA M1); [noticeBuzz] has stamped the gap on the main thread already. Never throws.
     */
    private fun noticeSound(app: Context) {
        noticeSoundHandler.post {
            try {
                noticeSoundRelease(app)
                val ringtone = android.media.RingtoneManager.getRingtone(app, android.provider.Settings.System.DEFAULT_NOTIFICATION_URI)
                    ?: return@post
                val attributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                ringtone.audioAttributes = attributes
                val focus = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes)
                    .build()
                app.getSystemService(AudioManager::class.java)?.requestAudioFocus(focus)
                noticeFocus = focus
                noticeRingtone = ringtone
                ringtone.play()
                Log.i(LOG_TAG, "Notice sound")
                noticeSoundHandler.postDelayed({ noticeSoundRelease(app) }, noticeSoundReleaseToken, NOTICE_SOUND_RELEASE_MS)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Notice sound failed", e)
                noticeSoundRelease(app)
            }
        }
    }

    /** Stops the notice sound (which frees its player) and gives its focus back. The notice-sound thread alone;
     * never throws. */
    private fun noticeSoundRelease(app: Context) {
        noticeSoundHandler.removeCallbacksAndMessages(noticeSoundReleaseToken)
        try {
            noticeRingtone?.stop()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Notice sound stop failed", e)
        }
        noticeRingtone = null
        noticeFocus?.let { focus ->
            try {
                app.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(focus)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Notice sound focus failed", e)
            }
        }
        noticeFocus = null
    }

    /**
     * A message more came in a row the lock already shows - our own thread's (`SmsNotifier`, `smsPostBuzzes`) or an
     * app's (`GlanceStore.putPosted`, `glanceRowGrew`): the buzz alone (design 82 W3, the user on 2026-11-10: one buzz
     * for every new message). Never the wake, which stays a gained row's ([noticeCame]) - nothing of the wake is
     * read or written here. What is in memory answers before Telecom and the alarm are read for [NoticeBusy] (code QA
     * L3); [noticeBuzz] asks it again with the rest. Carries nothing about the notice. Main thread.
     */
    fun noticeUpdated() {
        val app = appContext ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (noticeAlert == NoticeAlert.OFF || mode != LockMode.LOCKED || !noticeBuzzGapOver(noticeBuzzAt?.let { now - it })) return
            noticeBuzz(app, now, noticeBusy(app, now))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Notice buzz failed", e)
        }
    }

    /** What keeps the screen dark for a notice now ([NoticeBusy]). Main thread. */
    private fun noticeBusy(app: Context, now: Long): NoticeBusy {
        val telecom = telecomInCall(app)
        return NoticeBusy(
            ourCall = ourCall(),
            systemCall = telecom,
            voip = VoipCalls.phase != VoipPhase.NONE,
            emergencyFlow = emergencyFlowNow(telecom),
            alarm = alarmNow(app),
            sinceProcessStartMs = now - processStartElapsed,
        )
    }

    private fun noticeAllowed(app: Context, now: Long, near: Boolean?, busy: NoticeBusy = noticeBusy(app, now)): Boolean = noticeWakeAllowed(
        switchOn = noticeWakeOn,
        mode = mode,
        interactive = interactive(app),
        busy = busy,
        sinceLastLockUpMs = lockUpAtElapsed?.let { now - it },
        sinceLastWakeMs = noticeWakes.lastOrNull()?.let { now - it },
        wakesThisHour = wakesInHour(noticeWakes, now).size,
        near = near,
    )

    /**
     * A row came on the lock's glance page (`GlanceReader.posted`) or our missed-call notice alerted
     * (`MissedCallNotifier`, posted here), or our SMS notification's post alerted (`SmsNotifier`, design 77 §6.8): wake the screen on the lock when [noticeWakeAllowed] says so.
     * Carries nothing about the notice - only that one came. The proximity read comes first (300 ms,
     * near = no wake). Before it, and whatever the wake does, the buzz ([noticeBuzz], design 82 W3). Main thread.
     */
    fun noticeCame() {
        // Design 59d §8.16: a notice this recent makes a system Home start no gesture of the kid's.
        lastNoticeElapsed = SystemClock.elapsedRealtime()
        val app = appContext ?: return
        try {
            val cameAt = SystemClock.elapsedRealtime()
            // One read of what the phone is busy with (Telecom, the alarm), for the buzz and the wake's first gate.
            val busy = noticeBusy(app, cameAt)
            // Design 82 W3: decided before the wake's returns - a dark screen in a pocket still buzzes.
            noticeBuzz(app, cameAt, busy)
            if (proximityReading || !noticeAllowed(app, cameAt, near = false, busy = busy)) return
            proximityReading = true
            NoticeProximity.read(app, handler) { near ->
                proximityReading = false
                val now = SystemClock.elapsedRealtime()
                if (!noticeAllowed(app, now, near)) {
                    if (near == true) Log.i(LOG_TAG, "Notice wake: the phone is in a pocket")
                    return@read
                }
                // Design 59d step E: the phone's own screen timeout ends the wake (no lockNow of ours). Design 144 §7.5:
                // never over a cover up before the dark - the hourly budget is charged only by a wake that went (QA H2).
                gatedStart(app, "the notice wake") {
                    noticeWakes = wakesAfter(noticeWakes, SystemClock.elapsedRealtime())
                    Log.i(LOG_TAG, "Notice wake (proximity=${near ?: "unknown"})")
                    show(app, wake = WakeKind.NOTICE)
                }
            }
        } catch (e: Exception) {
            proximityReading = false
            Log.w(LOG_TAG, "Notice wake failed", e)
        }
    }

    /** A time-rule screen was just started over everything: the PIN lock goes on top (QA 10 #4:
     * the time rules are never suppressed by the PIN lock). */
    fun afterTimeRuleShown(context: Context) = onMain { dispatch(context.applicationContext, LockEvent.TimeRuleShown) }

    // ---- configuration (from AppEnforcer.apply, background thread) ------------------------

    /**
     * Decides whether the lock is active (design 132: Android's face - a Child PIN, managed, Android's credential) and
     * writes Android's keyguard ([KeyguardCover]). Re-checked on every apply; an override or pause doesn't switch the
     * lock off.
     */
    fun configure(context: Context, dpm: DevicePolicyManager, admin: ComponentName, policy: PolicyResponse?, managed: Boolean) {
        val app = context.applicationContext
        // A Child PIN in the policy (a cached policy's hash is redacted: still a Child PIN). Nothing of it is stored.
        val kidPin = policy?.kidLock != null
        // Design 59 first: the token and the owned flag.
        AndroidLock.configure(app, dpm, admin, managed)
        val deviceSecure = try {
            app.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
        } catch (e: Exception) {
            false
        }
        // The crash guard re-arms at a sync at most once every 10 minutes.
        val guard = guardRearm(PinLockStore.guard(app), System.currentTimeMillis())
        PinLockStore.saveGuard(app, guard)
        // The face, then the one keyguard writer ([KeyguardCover]): ANDROID on a managed phone with a credential (a
        // fallback apply too), else UNTOUCHED - `setKeyguardDisabled(false)` either way. The camera lock follows what the
        // write read back.
        AndroidLock.face(app, dpm, admin, managed, kidPin, deviceSecure)
        KeyguardCover.configure(app, dpm, admin, managed, kidPin, deviceSecure, guard.trippedAtMs != null)
        AndroidLock.afterKeyguard(app)
        val (active, why) = lockActivation(
            managed = managed,
            hasKidPin = kidPin,
            deviceSecure = deviceSecure,
            guardTripped = guard.trippedAtMs != null,
        )
        if (active != PinLockStore.active(app) || why != inactive) PinLockStore.saveConfig(app, active, why)
        inactive = why
        if (why != null && why != LockInactive.NO_PIN) Log.i(LOG_TAG, "Lock state: active=$active, $why")
        onMain { dispatch(app, LockEvent.Configured(active)) }
    }

    /** The crash guard tripped in PinLockActivity.onCreate: the lock is off until a sync re-arms it. */
    fun guardTripped(context: Context) {
        val app = context.applicationContext
        Log.w(LOG_TAG, "PinLockActivity crashed repeatedly - lock off until the next sync (crash guard)")
        inactive = LockInactive.CRASH_GUARD
        // Design 59 (Q59-2): Android's lock now - SystemUI's face with the PIN, never open.
        AndroidLock.crashGuardTripped(app)
        PinLockStore.saveConfig(app, active = false, inactive = LockInactive.CRASH_GUARD)
        onMain { dispatch(app, LockEvent.Configured(false)) }
        requestSync(app, "pin_lock_crash_guard")
    }

    // ---- showing the lock, re-front -------------------------------------------------------

    /**
     * After Home was brought to the front by an update (step 11, qa-11-design.md #9): the lock
     * goes on top when LOCKED. Home's resume shows it (and, with the kiosk on, roots lock task
     * first - design 16 QA #2), so this is the [LOCK_FALLBACK_MS] backstop: delayed, a
     * ProcessStart still queued in this new process goes first.
     */
    fun showIfLocked(context: Context) {
        val app = context.applicationContext
        handler.postDelayed({ if (mode == LockMode.LOCKED && !lockResumed) gatedStart(app, "showIfLocked") { show(app) } }, LOCK_FALLBACK_MS)
    }

    /** Home's resume while LOCKED shows the glance (design 16), through the one input (design 144 §7.5). Main thread. */
    fun showFromHome(context: Context) {
        val app = context.applicationContext
        gatedStart(app, "Home's locked resume") { show(context, ask = LockAsk.BOOT) }
    }

    /** The lock is active - in memory, else as the last apply stored it (a receiver in a new
     * process can run before its ProcessStart). */
    fun activeOrStored(context: Context): Boolean =
        mode != LockMode.DISABLED || PinLockStore.active(context.applicationContext)

    /**
     * [wake]: turn the screen on for it - a VoIP ring (design 17, [WakeKind.VOIP]) or a notice the
     * parent's switch wakes for (round 7 §3, [WakeKind.NOTICE]); `null` = no wake. The lock itself never sets
     * turn-screen-on - an existing, stopped lock would learn it only after its start, and a left-over
     * bit would wake a later start in a pocket (qa-16-17-code #2): a fresh [VoipWakeActivity], whose
     * manifest says `turnScreenOn`, goes on top of it in its task and finishes itself. The wake window
     * is only ever started here, right after the lock's own start - never alone (design 32 §7: over a
     * task that isn't the lock it would light a live app on a LOCKED phone).
     *
     * [ask]: no longer held (design 132: the boot mark of design 16e is gone). `false` when the start threw
     * (qa-32-s1-code L4): the lock-up then marks no lock on top that never came.
     *
     * Design 32 (QA L6): every start but [lockUp]'s own ([fromLockUp]) clears [lockOnTop] here, so no
     * call site can forget it - except the ScreenOn backstop of the same lock-up ([sameLockUp]).
     *
     * [noUserAction] (design 59b §3 step 5, the face's re-front only): `FLAG_ACTIVITY_NO_USER_ACTION` - the covered app
     * gets no user-leave hint (no PiP, no Element hang-up).
     */
    fun show(
        context: Context,
        wake: WakeKind? = null,
        ask: LockAsk = LockAsk.AT_ONCE,
        sameLockUp: Boolean = false,
        fromLockUp: Boolean = false,
        noUserAction: Boolean = false,
    ): Boolean {
        if (!fromLockUp) {
            // The backstop's start onto the lock on top: its new-intent pause keeps the mark.
            backstopOntoTopAt = if (sameLockUp && lockOnTop) SystemClock.elapsedRealtime() else null
            newIntentPauseHeld = false
            lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.START, sameLockUp = sameLockUp)
        }
        var started = false
        try {
            context.startActivity(
                // No open animation (bug 25b-B): started while the display sleeps, the lock's
                // transition otherwise played at the next screen-on - Home (its last, unlocked
                // frame) first, the lock sliding in over it. Started with the screen on (a double
                // press that cancels the screen-off fade, design 32 §12), the black splash and
                // Shell's default close of the app the kid was in remain: the lock's own task is a
                // task change, and no public option overrides its transition (qa-32-s2-code M1).
                Intent(context, PinLockActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .addFlags(if (noUserAction) Intent.FLAG_ACTIVITY_NO_USER_ACTION else 0),
            )
            started = true
            when (wake) {
                WakeKind.VOIP -> startOwn(context, VoipWakeActivity.intent(context, WakeKind.VOIP), "the VoIP wake")
                // No voipWakePaused bookkeeping for a notice (17b's try detection stays the ring's).
                WakeKind.NOTICE -> startOwn(context, VoipWakeActivity.intent(context, WakeKind.NOTICE), "the notice wake")
                null -> Unit
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't start the lock screen", e)
        }
        // Design 144 §7.6, the confirm (K7): with the access on and the screen lit, the glance must resume within
        // CONFIRM_MS; a start that threw goes the same way at once.
        if (!fromLockUp && frontOn()) {
            handler.removeCallbacks(confirmCheck)
            handler.postDelayed(confirmCheck, if (started) CONFIRM_MS else 0L)
        }
        return started
    }

    /** Design 144 §7.6: the confirm after our start - the glance didn't resume: counted in the loop bound, then the rule
     * on a fresh read (`NOTHING` -> one more start; a cover -> left; unsettled -> read again, the poll). Main thread. */
    private val confirmCheck = Runnable {
        val app = appContext ?: return@Runnable
        if (lockResumed || mode != LockMode.LOCKED || !interactive(app) || !frontOn()) return@Runnable
        Log.i(ANDROID_LOCK_TAG, "confirm: no resume, again")
        loopBound = loopBound.lost(SystemClock.elapsedRealtime())
        refrontAttempt = 0
        cancelRefrontCheck()
        markAndroidLoss()
        handler.post(refrontCheck)
    }

    private val refrontCheck = Runnable { startRefrontCheck() }

    /** Drops the pending check and any read in flight for it. Main thread. */
    private fun cancelRefrontCheck() {
        handler.removeCallbacks(refrontCheck)
        checkSeq++
    }

    /** Design 144: with the access on, the check runs on a fresh read ([FrontReads]); else at once, as today. */
    private fun startRefrontCheck() {
        val app = appContext ?: return
        if (!frontOn()) {
            runRefrontCheck()
            return
        }
        val seq = ++checkSeq
        val need = if (androidLossPending) FrontNeed.LOSS else FrontNeed.NOW
        FrontReads.read(app, need) { state ->
            if (seq != checkSeq) return@read
            pollReads++
            val front = frontFrom(state, need)
            // QA L3: unsettled only for the one more read with nothing new (a blocked start) - that read soon.
            if (front.kind == FrontKind.UNSETTLED && quickReads < QUICK_READS_MAX && frontOneQuietReadShort(state)) {
                quickReads++
                handler.postDelayed(refrontCheck, QUICK_READ_MS)
                return@read
            }
            runRefrontCheck(front)
        }
    }

    /** Whether the reads run now (design 144 §7.14: the switch, usage access, the glance as the face). */
    private fun frontOn(): Boolean = frontReadsOn(FrontReads.switchOn, FrontReads.accessGranted, AndroidLock.faceOn)

    /** §7.2's front from a read's [state] for [need], with our own lifecycle's facts now. Main thread. */
    private fun frontFrom(state: FrontReadState, need: FrontNeed): Front {
        val app = appContext ?: return Front.UNSETTLED
        return frontNow(state, need, System.currentTimeMillis(), FrontOurs(app.packageName, ownResumed.toSet()), emergencyNow(app))
    }

    /** §7.5's emergency set now: the system part, and a clock whose ringing alarm's full-screen intent is posted. */
    private fun emergencyNow(context: Context): Set<String> {
        val clocks = clockPackages()
        return if (com.kidslauncher.mdm.badges.AlarmNoticeReader.ringing(clocks)) emergencyPackages + clocks else emergencyPackages
    }

    /**
     * Design 144 §7.5: every start of the glance but the screen-off's lock-up and the rule's own re-front asks the one
     * input ([glanceStartAllowed]) - on a fresh read ([need]; with Android open the last hour). Without the access, or
     * with the glance resumed, [start] runs at once (today's gate). Refused: with Android locked and the screen on the
     * poll brings the glance once a read settles; with Android open and the read in doubt [relockIfRefused] locks Android
     * instead (its PIN secures it, the wake's read decides; QA H1/M4, [relockOnRefusal]). With the screen off right after
     * this screen-off's lock-up put the glance on top, no read (QA H2, [darkStartWithoutRead]). Main thread.
     */
    private fun gatedStart(context: Context, why: String, need: FrontNeed = FrontNeed.NOW, relockIfRefused: Boolean = false, start: () -> Unit) {
        val app = context.applicationContext
        if (!frontOn() || lockResumed || darkStartWithoutRead(interactive(app), lockOnTop)) {
            start()
            return
        }
        val androidLocked = AndroidLock.androidLocked(app)
        FrontReads.read(app, need, deep = !androidLocked) { state ->
            if (mode != LockMode.LOCKED) return@read
            if (lockResumed || darkStartWithoutRead(interactive(app), lockOnTop)) {
                start()
                return@read
            }
            val front = frontFrom(state, need)
            // QA L2: the guards §7.5 lists that a start site's own gate may not hold (a ringing alarm, the emergency flow).
            val telecom = telecomInCall(app)
            val guards = alarmNow(app) || emergencyFlowNow(telecom)
            if (glanceStartAllowed(front, guards = guards, androidLocked = androidLocked, emergency = emergencyNow(app))) {
                start()
                return@read
            }
            Log.i(ANDROID_LOCK_TAG, "start skipped ($why): front $front${if (guards) ", a guard open" else ""}")
            when {
                relockOnRefusal(front, androidLocked, relockIfRefused) -> AndroidLock.relock(app, "$why, the front $front")
                androidLocked && interactive(app) -> {
                    refrontAttempt = 0
                    cancelRefrontCheck()
                    markAndroidLoss()
                    handler.post(refrontCheck)
                }
                else -> Unit
            }
        }
    }

    /** §7.5: Home or another of our screens paused with Android open and the screen lit - read every [FRONT_POLL_MS]
     * until a screen not ours is the newest, [KEPT_FRONT_MAX_MS] at most; that front is what the lock-up reads. */
    private fun ownScreenLeft(context: Context) {
        if (!frontOn() || mode == LockMode.LOCKED || !interactive(context)) return
        keptFront = null
        keptReadsUntil = SystemClock.elapsedRealtime() + KEPT_FRONT_MAX_MS
        handler.removeCallbacks(keptRead)
        handler.post(keptRead)
    }

    private fun keptFrontCleared() {
        keptFront = null
        keptReadsUntil = 0L
        handler.removeCallbacks(keptRead)
    }

    private val keptRead: Runnable = Runnable {
        val app = appContext ?: return@Runnable
        if (keptReadsUntil == 0L) return@Runnable
        FrontReads.read(app) { state ->
            if (keptReadsUntil == 0L) return@read
            val kept = keptFrontOf(state.fold, app.packageName)
            when {
                kept != null -> {
                    keptFront = kept
                    keptReadsUntil = 0L
                    Log.i(ANDROID_LOCK_TAG, "kept front: ${kept.pkg}/${kept.cls}")
                }
                SystemClock.elapsedRealtime() < keptReadsUntil -> handler.postDelayed(keptRead, FRONT_POLL_MS)
                else -> {
                    keptReadsUntil = 0L
                    Log.i(ANDROID_LOCK_TAG, "kept front: unknown after ${KEPT_FRONT_MAX_MS / 1000} s")
                }
            }
        }
    }

    /** The poll's summary line once it ends (the glance back, the screen off, Android open). Main thread. */
    private fun endPoll(why: String) {
        if (pollReads > 0) {
            val secs = (SystemClock.elapsedRealtime() - pollSince) / 1000.0
            Log.i(ANDROID_LOCK_TAG, "poll: $pollReads reads, ${"%.1f".format(java.util.Locale.ROOT, secs)} s ($why)")
        }
        pollReads = 0
        frontLogged = null
        nothingOnce = false
    }

    /**
     * Design 144 §7.3: the glance's window focus - the instant trigger for what only windows do (the pad, the power menu,
     * the assistant, a crash dialog, a SystemUI restart's keyguard): lost while resumed -> a read and a line naming
     * what is in front; back -> the rule at once. `PinLockActivity.onWindowFocusChanged`. Main thread.
     */
    fun glanceFocus(context: Context, hasFocus: Boolean, resumed: Boolean) {
        if (!frontOn() || mode != LockMode.LOCKED) return
        val app = context.applicationContext
        if (!hasFocus) {
            if (!resumed) return
            FrontReads.read(app) { state ->
                val front = frontFrom(state, FrontNeed.NOW)
                Log.i(ANDROID_LOCK_TAG, "focus: lost (${if (front.kind == FrontKind.OURS) "none" else front.toString()})")
            }
        } else {
            Log.i(ANDROID_LOCK_TAG, "focus: back")
            if (!lockResumed) {
                refrontAttempt = 0
                cancelRefrontCheck()
                handler.post(refrontCheck)
            }
        }
    }

    /** Design 144 §7.3: `onTopResumedActivityChanged(false)` may come before the pause when another activity takes the
     * top - the read starts there. Main thread. */
    fun glanceTopLost(context: Context) {
        if (!frontOn() || mode != LockMode.LOCKED) return
        FrontReads.read(context.applicationContext) { }
    }

    /** A wall-clock change (design 144 §7.2): the fold starts again. */
    private val clockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            FrontReads.reset()
        }
    }

    /**
     * Design 144 §7.4 (rev 6's M1): the system dialer's call end is a push - `TelephonyCallback`'s IDLE runs the rule
     * when the check yields to Telecom's call (the default SIM only; the 2 s re-read of `isInManagedCall` covers the
     * rest). Without READ_PHONE_STATE nothing is registered (the re-read stays).
     */
    private fun watchCallState(app: Context) {
        val telephony = app.getSystemService(android.telephony.TelephonyManager::class.java) ?: return
        val callback = object : android.telephony.TelephonyCallback(), android.telephony.TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                if (state != android.telephony.TelephonyManager.CALL_STATE_IDLE || yielding != "system_call" || !frontOn()) return
                Log.i(ANDROID_LOCK_TAG, "call state: idle - the rule runs")
                refrontAttempt = 0
                cancelRefrontCheck()
                handler.post(refrontCheck)
            }
        }
        try {
            telephony.registerTelephonyCallback(app.mainExecutor, callback)
        } catch (e: Exception) {
            Log.w(ANDROID_LOCK_TAG, "Can't watch the call state: ${e.javaClass.simpleName}")
        }
    }

    /** (4i) `ACTION_POWER_CONNECTED`/`DISCONNECTED`: stamped, and the change's own look ([powerLook]) once,
     * [POWER_RECHECK_MS] later - each change its own (PLAN 1o's code QA L2: a re-plug no longer cancels the unplug's
     * look). Main thread. */
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_POWER_CONNECTED && intent.action != Intent.ACTION_POWER_DISCONNECTED) return
            val now = SystemClock.elapsedRealtime()
            powerChangedAt = now
            // PLAN 1o: the screen-on this change woke stays the change's wake through a later change (a re-plug after an
            // unplug's wake); a screen-off ends the tag.
            screenOnPowerWake = powerWakeTag(screenOnPowerWake, now, lastScreenOnElapsed, lastScreenOffElapsed)
            // glance-replug: the loss this change causes has a re-front budget of its own (the owner's third plug-in on
            // one screen-on met the cap of the two before it).
            faceRefronts = faceRefronts.powerChanged(now)
            handler.postDelayed({ powerLook(now) }, POWER_RECHECK_MS)
            // Design 148 (A): unlocked, a blocked start over Home after this change brings Home back.
            UsbHome.powerChanged(context, now)
        }
    }

    /**
     * (4i) The charging glimpse: the glance lost the front around a plug-in or unplug (Android's `BlockedAppActivity` over
     * it) - a probable-SOS mark the change's own wake set ends (any other mark wins), and the re-front check runs now as
     * a fresh loss: the same rule as any loss ([refrontAction]), so the kid's PIN pad, the exempt screens and the cap all
     * hold. A yield's pending recheck is replaced by this check (which reposts its own). [powerAt] is this change's
     * stamp, not the latest one. The look trusts the screen-on's tag ([screenOnPowerWake]): a tagged screen-on never sets
     * a mark ([sosScreenOn] is `null` for it), so a mark with the tag set is one set before a late stamp tagged the
     * screen-on - the change's own wake's, cleared here. A new way to set a mark must keep that. Main thread.
     */
    private fun powerLook(powerAt: Long) {
        val app = appContext ?: return
        // Design 144 §7.9 row 10: with the access on, a stamp that arrived only ends the SOS window's wait (§7.7) - the
        // rule runs now; no mark to clear.
        if (frontOn()) {
            if (yielding == "sos_window" && screenOnPowerWake && chromeLocked && !lockResumed) {
                AndroidLock.note(app, "power changed")
                refrontAttempt = 0
                cancelRefrontCheck()
                handler.post(refrontCheck)
            }
            return
        }
        val wake = screenOnPowerWake
        val marked = SystemClock.elapsedRealtime() < sosFlowUntilElapsed
        val step = powerRecheck(chromeLocked, lockResumed, powerAt, lockPausedAt, powerWake = wake, sosMarked = marked)
        if (!step.freshLoss) return
        if (step.clearSosMark) {
            sosFlowUntilElapsed = 0L
            sosMarkUnlogged = false
        }
        AndroidLock.note(app, "power changed")
        refrontAttempt = 0
        cancelRefrontCheck()
        markAndroidLoss()
        runRefrontCheck()
    }

    fun onLockResumed(context: Context) {
        lockResumed = true
        // A pause's new intent comes before the resume: a held pause without one stays cleared.
        newIntentPauseHeld = false
        refrontAttempt = 0
        // Back in front after the alarm: its exemption ends now (qa-10-code #4) - the ringing notifications' too (a2).
        rememberedAlarmMs = alarmAfterResume(rememberedAlarmMs, yielding)
        com.kidslauncher.mdm.badges.AlarmNoticeReader.lockResumed(yielding)
        // Revision R2: a re-send whose screen came and went with no "alarm" yield - that ring's yield closes.
        alarmSendSpentAtResume(alarmScreenSentKey, yielding)?.let { com.kidslauncher.mdm.badges.AlarmNoticeReader.sendCameToNothing(it) }
        alarmScreenSentKey = null
        yielding = null
        sosFlowUntilElapsed = 0L
        sosMarkUnlogged = false
        // Back after a call the system dialer showed: the camera policy follows (qa-25b-25f M1).
        updateCallForCamera(context, telecomInCall(context))
        cancelRefrontCheck()
        handler.removeCallbacks(confirmCheck)
        androidLossPending = false
        androidWaited = false
        // Design 144 §7.8: the loop bound times how long the glance holds; the poll ends.
        loopBound = loopBound.resumed(SystemClock.elapsedRealtime())
        endPoll("the glance resumed")
        // During our call, the call screen goes back on top (qa-10-code #1).
        dispatch(context.applicationContext, LockEvent.LockResumed(ourCall(), VoipCalls.phase))
        // qa-16d-code #2: a desync that begins with the screen on (a quickstep restart, the lock back
        // after a call, an alarm or a yield) is healed when the lock resumes - at most once a minute.
        val now = SystemClock.elapsedRealtime()
        val afterScreenOffHeal = screenOffHealed
        screenOffHealed = false
        if (lockResumedHealDue(lockResumedHealAt, now, afterScreenOffHeal)) {
            lockResumedHealAt = now
            healStatusBar(context, HealTrigger.LOCK_RESUMED)
        }
    }

    /** PinLockActivity.onPause: while LOCKED the lock may have lost the front to Recents, which only
     * pauses it - the re-front check runs after [PAUSE_REFRONT_MS] (bug 25b-A). */
    fun onLockPaused(finishing: Boolean = false) {
        lockResumed = false
        if (!finishing) {
            appContext?.let { AndroidLock.note(it, "the glance paused") }
            androidLossWhy = "the glance paused"
            lockPausedAt = SystemClock.elapsedRealtime()
        }
        // Design 32: the sleep's own pause keeps the lock on top; an interactive one doesn't - unless
        // it is the backstop's new-intent delivery ([newIntentPauseKept]; the new intent decides).
        val wasOnTop = lockOnTop
        lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.PAUSE, interactive = interactiveOrUnknown())
        newIntentPauseHeld = !lockOnTop && newIntentPauseKept(wasOnTop, backstopOntoTopAt, SystemClock.elapsedRealtime())
        if (!pauseStartsRefront(chromeLocked, finishing)) return
        // Design 144 §7.3: with the access on, a read at once and the check on it - the events name what came (rows 7,
        // 12 and 15's 700 ms not used); the loop bound judges the last re-front.
        if (frontOn()) {
            frontLoss(System.currentTimeMillis())
            return
        }
        // The rc.2 run's R1: as Android's face a pause just after a screen-on (the SOS gesture's activity starting; a cold
        // one stops the glance only after ~1 s) is a probable SOS at once - never re-fronted over before its stop.
        val pausedNow = SystemClock.elapsedRealtime()
        val ours = androidLossOurs(androidAskAt ?: androidCancelledAskAt, androidAnsweredAt, ownStartAt, ownOthersResumed > 0, pausedNow)
        if (sosMarkAtPause(ours, sosScreenOn(lastScreenOnElapsed, screenOnPowerWake), pausedNow, sosPackage != null)) noteProbableSos(pausedNow)
        refrontAttempt = 0
        cancelRefrontCheck()
        // Just after a screen-on the stop that marks Emergency SOS may still come (bug 25b-H).
        markAndroidLoss()
        handler.postDelayed(refrontCheck, pauseRefrontDelayMs(sosScreenOn(lastScreenOnElapsed, screenOnPowerWake), SystemClock.elapsedRealtime()))
    }

    /** PinLockActivity.onStop: unless it's a configuration change or the finish after an unlock,
     * the lock lost the front - bring it back ([refrontAction]). */
    fun onLockStopped(changingConfigurations: Boolean, finishing: Boolean) {
        lockResumed = false
        // Design 59's prototype: an interactive stop is something over the glance - with Android's keyguard
        // locked only a showWhenLocked window, or the keyguard un-occluded (SystemUI's own lock face).
        if (!finishing) {
            appContext?.let { AndroidLock.note(it, "the glance stopped") }
            androidLossWhy = "the glance stopped"
        }
        newIntentPauseHeld = false
        backstopOntoTopAt = null
        lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.STOP, interactive = interactiveOrUnknown())
        if (!stopStartsRefront(chromeLocked, changingConfigurations, finishing)) return
        // Design 144: the pause started the reads (a stop with no pause of ours seen starts them here).
        if (frontOn()) {
            if (lockPausedAt == null) frontLoss(System.currentTimeMillis()) else if (!androidLossPending && yielding == null) {
                refrontAttempt = 0
                cancelRefrontCheck()
                markAndroidLoss()
                handler.post(refrontCheck)
            }
            return
        }
        noteProbableSos(SystemClock.elapsedRealtime())
        refrontAttempt = 0
        cancelRefrontCheck()
        // As quick as the pause's check (bug 25b-A): whatever came over the lock - Recents, a
        // SystemUI restart, an app - is covered again within PAUSE_REFRONT_MS.
        markAndroidLoss()
        handler.postDelayed(refrontCheck, PAUSE_REFRONT_MS)
    }

    /** Design 144 §7.3: the glance lost the front at [atWall] - the loss read reaches its PAUSED, the loop bound judges
     * the last re-front, the check runs on a read at once and polls from there. Main thread. */
    private fun frontLoss(atWall: Long) {
        FrontReads.loss(atWall)
        quickReads = 0
        loopBound = loopBound.lost(SystemClock.elapsedRealtime())
        if (pollReads == 0) pollSince = SystemClock.elapsedRealtime()
        nothingOnce = false
        refrontAttempt = 0
        cancelRefrontCheck()
        markAndroidLoss()
        handler.post(refrontCheck)
    }

    /** qa-59b-code B-3/B-5: the check just scheduled is a fresh loss of the front; a new loss waits for USER_PRESENT anew. */
    private fun markAndroidLoss() {
        androidLossPending = true
        androidWaited = false
    }

    /** PinLockActivity.onDestroy: the next screen-off starts the lock again (design 32). */
    fun onLockDestroyed() {
        newIntentPauseHeld = false
        backstopOntoTopAt = null
        lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.DESTROY)
    }

    /** PinLockActivity.onNewIntent (design 32): after the backstop's new-intent pause the lock is still
     * the top task ([newIntentPauseKept]). Main thread. */
    fun onLockNewIntent() {
        lockOnTop = lockOnTopAfter(lockOnTop, LockTopEvent.NEW_INTENT, sameLockUp = newIntentPauseHeld)
        newIntentPauseHeld = false
        backstopOntoTopAt = null
    }

    /** The Emergency SOS app ([emergencySosPackage]), resolved off the main thread - at init and by
     * every `apply()` (qa-25b-25f L3: no PackageManager work at a lock stop). `null` = none or not yet. */
    @Volatile
    var sosPackage: String? = null

    /** The lock left the front: probably the Emergency SOS gesture ([sosGestureLikely], bug 25b-H)? Marked silently: the
     * line waits for a check that yields to it ([sosMarkLogDue] - design 59d N1, E7's L2), so neither the wake's own
     * pause/resume pair nor an alarm's screen coming up just after a screen-on logs a probable SOS. */
    private fun noteProbableSos(leftFrontAt: Long) {
        val app = appContext ?: return
        // A stop at the screen-off is no SOS (the gesture's presses keep the screen on).
        if (sosFlowUntilElapsed > 0L || !interactive(app)) return
        val now = SystemClock.elapsedRealtime()
        if (!sosGestureLikely(sosScreenOn(lastScreenOnElapsed, screenOnPowerWake), leftFrontAt, sosAppPresent = sosPackage != null)) return
        sosFlowUntilElapsed = now + SOS_FLOW_MS
        sosMarkUnlogged = true
    }

    /** The check ([refrontAction]); [front] is the read's (design 144 §7.2; [Front.NO_ACCESS]: today's rows). Main thread. */
    private fun runRefrontCheck(front: Front = Front.NO_ACCESS) {
        val context = appContext ?: return
        val telecom = telecomInCall(context)
        updateCallForCamera(context, telecom)
        val now = SystemClock.elapsedRealtime()
        val reads = front.kind != FrontKind.NO_ACCESS
        if (reads) logFront(front)
        val inputs = RefrontInputs(
            locked = chromeLocked,
            lockResumed = lockResumed,
            interactive = interactive(context),
            ourCall = OngoingCalls.hasLiveCall,
            telecomInCall = telecom,
            emergencyFlow = emergencyFlowNow(telecom),
            alarmRinging = alarmNow(context),
            voipCall = VoipCalls.phase != VoipPhase.NONE,
            // Design 144 row 7: SOS by timing only without the access (the events name SOS).
            sosFlow = !reads && sosFlowNow(sosFlowUntilElapsed, now, ownOthersResumed > 0),
            // Design 59b §3 (P59-3): the face's loss rule - Android locked under it, or open with USER_PRESENT (no binder
            // call without the face, or with the glance in front).
            android = if (chromeLocked && !lockResumed) AndroidLock.loss(context) else null,
            // Design 144 §7.9 row 14: with the access the cancelled ask's 2 min end at a read with nothing in front (its
            // emergency dialer stopped).
            androidOurs = androidLossOurs(
                androidAskAt ?: androidCancelledAskAt.takeUnless { reads && front.kind == FrontKind.NOTHING },
                androidAnsweredAt, ownStartAt, ownOthersResumed > 0, now,
            ),
            androidFreshLoss = androidLossPending,
            androidWaited = androidWaited,
            front = front,
            loopAllows = loopBound.allows(),
            sosWindowWaitMs = if (reads) sosWindowWaitMs(lastScreenOnElapsed, screenOnPowerWake, now) else 0L,
        )
        androidLossPending = false
        // Design 144 §7.2: a re-front asks one more read and goes only if it still says nothing.
        if (reads && front.kind == FrontKind.NOTHING && !nothingOnce && refrontAction(inputs, refrontAttempt) is RefrontAction.Refront) {
            nothingOnce = true
            handler.post(refrontCheck)
            return
        }
        if (front.kind != FrontKind.NOTHING) nothingOnce = false
        // §7.11 (risk 8): a settled read said nothing after the VoIP call screen's reopen - no more reopens while LOCKED.
        if (reads && front.kind == FrontKind.NOTHING && voipReopenOffs != null && !voipNoMoreReopen) {
            voipNoMoreReopen = true
            Log.i(ANDROID_LOCK_TAG, "VoIP call screen: nothing in front after its reopen - no more reopens while locked")
        }
        // Design 59b §3 step 6, glance-replug: the face's count and cap for this loss - the screen-on's, or the power change's
        // budget when the loss is the change's.
        val (action, refronts) = faceRefrontStep(inputs, faceRefronts, lockPausedAt, refrontAttempt)
        faceRefronts = refronts
        // Design 59d N1, E7's L2: a mark is logged only by a check that yields to it (no resume, no alarm or call first).
        if (sosMarkLogDue(sosMarkUnlogged, action)) Log.i(LOG_TAG, SOS_MARK_LINE)
        sosMarkUnlogged = false
        // qa-25b-25f H1: the mark ends on anything but its own yield; while it runs, only our
        // package, the helpers and the SOS app stay in lock task.
        val sos = sosMarkKept(action)
        if (!sos) sosFlowUntilElapsed = 0L
        when (action) {
            RefrontAction.Stop -> {
                // Design 144 §7.8: the loop bound or its ceiling stopped it - Android's lock until the screen goes off.
                if (reads && front.kind == FrontKind.NOTHING) loopBound.reached()?.let { Log.i(ANDROID_LOCK_TAG, it) }
                if (reads) endPoll("stopped")
                yielding = null
            }
            is RefrontAction.Yield -> {
                if (yielding != action.reason) {
                    exemptYields++
                    Log.i(LOG_TAG, "Lock yields to an exempt screen: ${action.reason}")
                }
                yielding = action.reason
                refrontAttempt = 0
                handler.postDelayed(refrontCheck, action.recheckMs)
            }
            is RefrontAction.Refront -> {
                // Design 144 §7.4: a guard a quiet read ended early - the resume ends its yield as after it.
                yielding = action.endedGuard
                refrontAttempt++
                if (reads) {
                    // Design 144 §7.8: counted for the loop bound; the confirm (in show) follows, no recheck of its own.
                    loopBound = loopBound.refronted(now)
                    nothingOnce = false
                    Log.i(ANDROID_LOCK_TAG, "re-front #${loopBound.total} (front: nothing; $androidLossWhy${action.endedGuard?.let { ", the $it guard ended" } ?: ""})")
                    show(context, ask = LockAsk.BOOT, noUserAction = true)
                    return
                }
                // Design 59b §3: the face's re-front, counted for the cap.
                if (action.noUserAction) {
                    val power = if (faceRefronts.powerCovers(lockPausedAt)) " of the power change" else ""
                    Log.i(ANDROID_LOCK_TAG, "re-front #${faceRefronts.forLoss(lockPausedAt).first}$power ($androidLossWhy)")
                }
                if (show(context, ask = LockAsk.BOOT, noUserAction = action.noUserAction)) Log.i(LOG_TAG, "Re-fronting the lock (#$refrontAttempt)")
                handler.postDelayed(refrontCheck, action.nextCheckMs)
            }
            RefrontAction.AndroidWait -> {
                // B-5: Android open with no USER_PRESENT yet - one wait for it, then the RELOCK backstop.
                yielding = null
                androidWaited = true
                handler.postDelayed(refrontCheck, ANDROID_ANSWER_WAIT_MS)
            }
            RefrontAction.AndroidLeave -> {
                // Design 59b §2 (Q59b-6): the kid unlocked Android - the glance's USER_PRESENT leave (no Home), or with no
                // glance the runtime's own.
                yielding = null
                val hook = androidUnlockHook
                if (hook != null) hook() else dispatch(context, LockEvent.Unlocked(screenOffs, screenOffs))
            }
        }
    }

    /** Design 144 §7.11's log: `front: <what>` when it changes (the package and class for a cover), `front: unsettled
     * (<n> reads)`. Events are held for one check, never stored or sent (139 D11). */
    private fun logFront(front: Front) {
        val line = if (front.kind == FrontKind.UNSETTLED) "unsettled" else front.toString()
        if (line == frontLogged) return
        frontLogged = line
        Log.i(ANDROID_LOCK_TAG, if (front.kind == FrontKind.UNSETTLED) "front: unsettled ($pollReads reads)" else "front: $line")
    }

    /** Design 144 §7.5: a rule boundary's time-rule screen waits while the front kept with Android open is a screen of
     * the emergency set ([lockUpSkipsForKept]); its next re-check (Home, the screen-on) brings it. Main thread. */
    fun timeRuleStartHeld(context: Context): Boolean {
        if (!frontOn() || mode == LockMode.LOCKED) return false
        val held = lockUpSkipsForKept(keptFront, emergencyNow(context.applicationContext))
        if (held) Log.i(ANDROID_LOCK_TAG, "time-rule screen held: kept front ${keptFront?.pkg}/${keptFront?.cls}")
        return held
    }

    /** "Emergency call" was tapped on the lock less than [EMERGENCY_FLOW_MS] ago (the self-update
     * waits, step 11). */
    val emergencyFlowActive: Boolean
        get() = emergencyFlowUntilElapsed > 0L && SystemClock.elapsedRealtime() < emergencyFlowUntilElapsed

    /** "Emergency call" on the lock was tapped: the dialer/Telecom screens are left alone. */
    fun emergencyFlowStarted() {
        emergencyFlowUntilElapsed = SystemClock.elapsedRealtime() + EMERGENCY_FLOW_MS
        emergencyCallSeen = false
        // A VoIP ring stops at once (qa-16-17-code #1).
        appContext?.let { syncVoipRinger(it) }
    }

    /** The system clock apps (resolved off the main thread at init, [ClockApp.systemClocks]: every system handler of
     * `SHOW_ALARMS`, never the next alarm's creator - qa-r6-b-code L8) - their alarms open the alarm exemption
     * (qa-10-code #4), as do the pinned clock app's ([clockPackages]). */
    @Volatile
    private var systemClocks: Set<String> = emptySet()

    /** The clock apps whose alarms show over the lock and under the glance page's date (design 42
     * §1.2): the system clock app and Fossify Clock while its signer is verified. Read-only. */
    fun clockPackages(): Set<String> = lockClockPackages(systemClocks, ClockApp.verified)

    private fun rememberAlarm(context: Context) {
        val next = try {
            context.getSystemService(AlarmManager::class.java)?.nextAlarmClock
        } catch (e: Exception) {
            null
        }
        rememberedAlarmMs = rememberAlarm(
            rememberedAlarmMs, next?.triggerTime, next?.showIntent?.creatorPackage, clockPackages(), System.currentTimeMillis(),
        )
    }

    // ---- unlocking ------------------------------------------------------------------------

    /**
     * Design 59 §3.5 (Q59-1): `set_kid_pin`'s PIN against the **fresh** policy's [kidLock] - not the applied config,
     * which still holds the old PIN until this sync's apply. No failure counted: the command is no kid's try. Exactly the policy's length in digits ([commandPinShape]). Background thread (PBKDF2).
     */
    fun verifyCommandPin(kidLock: KidLock, pin: String): Boolean = commandPinVerifies(kidLock, pin)

    /** Android's verdict came at [checkedAt] screen-offs (main thread). After a screen-off since, nothing opens. */
    fun unlocked(context: Context, checkedAt: Int) =
        dispatch(context.applicationContext, LockEvent.Unlocked(checkedAt, screenOffs))

    /** After an unlock: the time-rule screen comes up if a rule is on (it was never suppressed), marked as the
     * unlock's - with one usable thing it opens that at once (PLAN 2026-11-02, `LockActivity.onResume`). */
    private fun afterUnlock(context: Context) {
        try {
            TimeRulesRuntime.recheck(context)
            if (LauncherPreferences.mdm().lockReason() != LockReason.NONE && !OngoingCalls.hasLiveCall) {
                LockActivity.markUnlock()
                LockActivity.start(context)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Time-rule check after unlock failed", e)
        }
    }

    // ---- remote lock, report ---------------------------------------------------------------

    /** The server's `lock` command: our lock when it's active (then the caller still turns the
     * screen off). Returns whether our lock took it. */
    fun lockNow(context: Context): Boolean {
        if (mode == LockMode.DISABLED) return false
        val app = context.applicationContext
        onMain { dispatch(app, LockEvent.RemoteLock(ourCall(), systemCall(app), VoipCalls.phase)) }
        return true
    }

    /** `lock_state` for the status report: never unlock times or PIN material - design 59's gate names its PIN by
     * the server's rev only ([AndroidLock.report]). Resets the count of exempt-screen yields; the relocks go only once
     * the report landed ([AndroidLock.relocksReported]). */
    fun report(context: Context): LockStateReport {
        val app = context.applicationContext
        val yields = exemptYields
        exemptYields = 0
        val android = AndroidLock.report(app)
        return LockStateReport(
            active = mode != LockMode.DISABLED,
            inactive = inactive?.wire,
            locked = mode == LockMode.LOCKED,
            exemptYields = yields,
            voipFsiDenied = VoipCalls.fsiDenied,
            voipRang = VoipCalls.rangReport(app).map { VoipRang(it.packageName, it.lastAtMs) },
            keyguard = android.keyguard,
            pinRev = android.pinRev,
            resetToken = android.resetToken,
            keyguardRelocks = android.relocks,
        )
    }

    // ---- helpers --------------------------------------------------------------------------

    private fun interactive(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isInteractive == true

    /** Any lock task runs now (kiosk, the lock's own); unreadable = running - the heals then keep today's path. */
    private fun lockTaskRunning(context: Context): Boolean = try {
        context.getSystemService(android.app.ActivityManager::class.java)?.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
    } catch (e: Exception) {
        true
    }

    /** [interactive], with no context yet counting as interactive - [lockOnTop] is then cleared. */
    private fun interactiveOrUnknown(): Boolean = appContext?.let { interactive(it) } ?: true

    /** A call is live - ours, Telecom's or a VoIP phase other than NONE: unlocking doesn't land on
     * Home over it ([lockLeave], design 32 QA L2). Main thread. */
    fun callLiveNow(context: Context): Boolean =
        ourCall() || telecomInCall(context.applicationContext) || VoipCalls.phase != VoipPhase.NONE

    /** A call the system dialer may show: Telecom's managed calls only - a self-managed app's
     * call (WhatsApp, Signal, a game) never holds the lock open (design 17 QA #7, [managedCallActive]).
     * Without READ_PHONE_STATE a telephony call still sets the audio mode. */
    private fun telecomInCall(context: Context): Boolean {
        val managed = try {
            context.getSystemService(TelecomManager::class.java)?.isInManagedCall
        } catch (e: Exception) {
            null
        }
        val audioMode = try {
            context.getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            AudioManager.MODE_NORMAL
        }
        return managedCallActive(managed, audioMode)
    }

    private fun ourCall(): Boolean = OngoingCalls.hasLiveCall

    /** A call only the system dialer shows (our in-call UI couldn't be bound, or our dialer role
     * isn't held) - Telecom binds our UI for emergency calls too. */
    private fun systemCall(context: Context): Boolean = !ourCall() && telecomInCall(context)

    private fun requestApply(context: Context) {
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                com.kidslauncher.mdm.server.AppEnforcer.applyCurrent(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Apply after unlock failed", e)
            }
        }
    }

    private fun requestSync(context: Context, reason: String) {
        try {
            com.kidslauncher.mdm.push.SyncRunner.request(context, reason)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't request a sync", e)
        }
    }
}
