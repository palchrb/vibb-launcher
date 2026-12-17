package com.kidslauncher.mdm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.os.Build
import android.os.Build.VERSION_CODES
import android.os.UserHandle
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import androidx.preference.PreferenceManager
import com.kidslauncher.mdm.apps.AbstractAppInfo
import com.kidslauncher.mdm.apps.AbstractDetailedAppInfo
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.CommandListenerService
import com.kidslauncher.mdm.server.KidVpnService
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.preferences.firstLaunchResetDue
import com.kidslauncher.mdm.preferences.resetPreferences
import com.kidslauncher.mdm.ui.home.nextAppLoad
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.system.exitProcess


class Application : android.app.Application() {
    companion object {
        /** For KidAppComponentFactory; set first thing in onCreate. */
        @Volatile
        var instance: Application? = null
            private set

        /** §6bv finding 2: the unlocked setup's second part waits for an idle main thread at most this long. */
        const val RULES_STEP_LATEST_MS = 2_000L
    }

    val apps = MutableLiveData<List<AbstractDetailedAppInfo>>()

    private val profileAvailabilityBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // TODO: only update specific apps
            // use Intent.EXTRA_USER
            loadApps()
        }
    }

    /** Design 42: the catalog's clock app installed, updated or removed - its signer is checked again
     * off the main thread (`ClockApp.verified`: its timer on the lock, its alarm over the lock). */
    private fun clockAppChanged(packageName: String?) {
        if (packageName != com.kidslauncher.mdm.lock.ClockApp.PACKAGE) return
        CoroutineScope(Dispatchers.IO).launch { com.kidslauncher.mdm.lock.ClockApp.refresh(this@Application) }
    }

    // TODO: only update specific apps
    private val launcherAppsCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(p0: String?, p1: UserHandle?) {
            if (p0 == com.kidslauncher.mdm.assistant.SETTINGS_PACKAGE && (com.kidslauncher.mdm.assistant.AirplaneRoute.inFlight || com.kidslauncher.mdm.server.BtPairingWindow.inFlight)) return
            evictIcons(p0)
            loadApps(listOfNotNull(p0))
            clockAppChanged(p0)
        }

        override fun onPackageAdded(p0: String?, p1: UserHandle?) {
            // Design 98 §2.2 step 4: Settings unhidden for a Flymodus turn-on's second is the route's, not an install; design
            // 122: so is Settings unhidden for a Bluetooth pairing window.
            if (p0 == com.kidslauncher.mdm.assistant.SETTINGS_PACKAGE && (com.kidslauncher.mdm.assistant.AirplaneRoute.inFlight || com.kidslauncher.mdm.server.BtPairingWindow.inFlight)) return
            evictIcons(p0)
            loadApps(listOfNotNull(p0))
            clockAppChanged(p0)
            // Reacts to this specific install immediately (no network round-trip, no waiting on
            // the next sync) - see AppEnforcer.enforceOnNewPackage's own doc comment. Called back
            // on the main thread by default; AppEnforcer.enforceOnNewPackage does DevicePolicyManager
            // Binder calls, which don't belong there (see the ANR this app already hit once from a
            // similar main-thread AppEnforcer call in SettingsFragmentLauncher).
            p0?.let { packageName ->
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        // Design 24b (fix round QA Low 3): a block set or cleared by this install
                        // first - enforceOnNewPackage reads it.
                        val relockBlock = com.kidslauncher.mdm.server.WindowRelock.onPackageInstalled(this@Application, packageName)
                        val blocked = AppEnforcer.enforceOnNewPackage(this@Application, packageName) || relockBlock
                        // A new app the parent hasn't allowed (e.g. from Play): report it now, so
                        // the device page lists it for allowlisting (handy step 7). The music app
                        // gets its managed config and library at once (design 21 §3).
                        val music = packageName in com.kidslauncher.mdm.music.MUSIC_PACKAGES
                        if (blocked || music) com.kidslauncher.mdm.push.SyncRunner.request(this@Application, "package_added")
                    } catch (e: Exception) {
                        android.util.Log.w("Application", "New-package enforcement failed for $packageName", e)
                    }
                }
            }
        }

        override fun onPackageChanged(p0: String?, p1: UserHandle?) {
            if (p0 == com.kidslauncher.mdm.assistant.SETTINGS_PACKAGE && (com.kidslauncher.mdm.assistant.AirplaneRoute.inFlight || com.kidslauncher.mdm.server.BtPairingWindow.inFlight)) return
            evictIcons(p0)
            loadApps(listOfNotNull(p0))
            clockAppChanged(p0)
            // An update (a replaced package) lands here: design 24b's install check (fix round QA
            // Low 3), and a re-apply when it set or cleared a block.
            p0?.let { packageName ->
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        // Design 68, 127: an update that adds a permission the parent switched off, or such an app
                        // reinstalled, is denied before its start.
                        AppEnforcer.enforceAccessOnPackage(this@Application, packageName)
                        // The music app updated (a catalog install, Play, adb): it syncs and reports now.
                        com.kidslauncher.mdm.music.musicNudgeOnChange(packageName) { com.kidslauncher.mdm.music.MusicTrust.trusted(this@Application, it) }?.let {
                            com.kidslauncher.mdm.music.MusicSync.nudge(this@Application, it)
                        }
                        if (com.kidslauncher.mdm.server.WindowRelock.onPackageInstalled(this@Application, packageName)) {
                            AppEnforcer.applyCurrent(this@Application)
                            // The block set or cleared reaches the device page now (relock_blocks).
                            com.kidslauncher.mdm.push.SyncRunner.request(this@Application, "relock_block")
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("Application", "Install check failed for $packageName", e)
                    }
                }
            }
        }

        override fun onPackagesAvailable(p0: Array<out String>?, p1: UserHandle?, p2: Boolean) {
            // TODO
        }

        // The PIN lock's camera lock suspends/unsuspends at every screen-off and unlock; the app
        // list doesn't change for it (AppFilter counts those cameras as usable), so no reload.
        override fun onPackagesSuspended(packageNames: Array<out String>?, user: UserHandle?) {
            // Vibb music's card and lock view look the app's state up again (design 21 step 4).
            com.kidslauncher.mdm.music.MusicSessions.packagesChanged(packageNames?.toList())
            if (com.kidslauncher.mdm.lock.CameraLock.ownChange(packageNames?.toList())) return
            loadApps(packageNames?.toList().orEmpty())
        }

        override fun onPackagesUnsuspended(packageNames: Array<out String>?, user: UserHandle?) {
            com.kidslauncher.mdm.music.MusicSessions.packagesChanged(packageNames?.toList())
            if (com.kidslauncher.mdm.lock.CameraLock.ownChange(packageNames?.toList())) return
            loadApps(packageNames?.toList().orEmpty())
        }

        override fun onPackagesUnavailable(p0: Array<out String>?, p1: UserHandle?, p2: Boolean) {
            // TODO
        }

        override fun onPackageLoadingProgressChanged(
            packageName: String,
            user: UserHandle,
            progress: Float
        ) {
            // TODO
        }

        override fun onShortcutsChanged(
            packageName: String,
            shortcuts: MutableList<ShortcutInfo>,
            user: UserHandle
        ) {
            // TODO
        }
    }

    private var customAppNames: HashMap<AbstractAppInfo, String>? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, pref ->
        if (pref == getString(R.string.settings_apps_custom_names_key)) {
            customAppNames = LauncherPreferences.apps().customNames()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Design 77 D8, QA L1: the isolated MMS parse process (`:mmsparse`) - untrusted bytes are read there, so nothing
        // of ours runs next to them: no rules, preferences, enforcement or crash reports. `instance` stays null, so the
        // component factory sets nothing up either.
        if (android.os.Process.isIsolated()) return
        // The boot cover's own process (design 16b, QA #10): nothing else runs there - no call
        // path, no preferences, no enforcement, no crash reports of ours - only its crash counter
        // (device-protected storage), installed first so a crash anywhere in that process counts
        // (qa-16b-code #2). `instance` stays null, so KidAppComponentFactory runs no unlocked
        // setup there either.
        if (com.kidslauncher.mdm.lock.isBootCoverProcess(getProcessName())) {
            com.kidslauncher.mdm.lock.BootCoverGuard.install(this)
            return
        }
        // Design 102 §3.1: the Wi-Fi sign-in window's own process (`:portal`), bound to the portal's network - nothing of
        // the main process's start-up runs there (Q102-M2): no lock runtime, receivers, alarms, assistant set-up or
        // preferences. Its WebView keeps its own data directory. `instance` stays null.
        if (com.kidslauncher.mdm.portal.isPortalProcess(getProcessName())) {
            com.kidslauncher.mdm.portal.preparePortalProcess()
            return
        }
        // Design 119b (code QA L1): the Custom Tabs stub's own process (`:cts`) - any app may open sessions there, so
        // nothing of ours runs next to them. The stub needs nothing; `instance` stays null.
        if (com.kidslauncher.mdm.logins.isCustomTabsStubProcess(getProcessName())) return
        instance = this
        // First, and on its own: the call services (screening, redirection, in-call) run in this
        // process and read the rules from memory. If anything below throws, they must still have
        // the real rules - and CallPolicyStore starts fail-closed, never open (QA #10). Before the
        // first unlock after a reboot this reads the device-protected copy (task 15).
        com.kidslauncher.mdm.calls.CallPolicyStore.refresh(this)
        // Before anything can ask whether an override/pause is active - see server.BootClock.
        // Guarded like everything below: an exception here must not take the call services down
        // with the process (QA step 2 #2). Without it every override/pause window counts as over.
        try {
            com.kidslauncher.mdm.server.BootClock.init(this)
        } catch (e: Exception) {
            android.util.Log.e("Application", "BootClock.init failed", e)
        }
        // The decisions' clock (time rules keep their own clock): its first read of a boot, before anything else asks.
        try {
            com.kidslauncher.mdm.server.TrustedClock.init(this)
        } catch (e: Exception) {
            android.util.Log.e("Application", "TrustedClock.init failed", e)
        }
        // Design 119 §4.4 (L5): a login window this process didn't open (a restart, a reboot) ends - Chrome hidden.
        com.kidslauncher.mdm.logins.LoginWindow.atProcessStart(this)
        // Design 24b §3: a boot the launcher didn't see (safe mode, a start cut short) - early, so a
        // crash later in onCreate doesn't make the next start look like one. Never throws.
        com.kidslauncher.mdm.server.BootWitness.record(this)
        // Design 38 §4.3: this boot's start for the parent ("Anna was turned on"), right after the
        // witness and in direct boot too (device-protected prefs). Never throws.
        com.kidslauncher.mdm.server.PowerEvents.recordBoot(this)
        // A call notification a dead process left behind (emulator run 2026-10-06): posted to the
        // main thread so a bind that is already queued (onCallAdded) goes first.
        try {
            val app = this
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    com.kidslauncher.mdm.calls.OngoingCalls.reconcileAtStart(app)
                } catch (e: Exception) {
                    android.util.Log.w("Application", "Call UI reconcile failed", e)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("Application", "Call UI reconcile not scheduled", e)
        }
        // TODO  Error: Invalid resource ID 0x00000000.
        // DynamicColors.applyToActivitiesIfAvailable(this)

        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            // Handy's PIN lock crash guard (step 10): only crashes while the lock screen exists, and only the
            // lock's own (security review S-L2: a frame in the lock's package).
            if (com.kidslauncher.mdm.lock.PinLockActivity.instances > 0 && com.kidslauncher.mdm.lock.lockCrash(throwable)) {
                try {
                    com.kidslauncher.mdm.lock.PinLockStore.recordCrash(this@Application)
                } catch (t: Throwable) {
                    // Never let the guard stop the crash report.
                }
            }
            // Recorded for the server (cleanup 2026-10-06) - no crash screen, notification, share
            // or email on the phone.
            com.kidslauncher.mdm.crash.CrashReports.record(this@Application, throwable)
            exitProcess(1)
        }

        // Before the first unlock (only our direct-boot-aware call components can have started the
        // process) credential-encrypted storage can't be read: everything else - preferences,
        // enforcement, kiosk, services, tsnet - waits for the unlock. Nothing here may start lock
        // task or an activity before unlock (the BFU lockout incidents in CLAUDE.md).
        if (com.kidslauncher.mdm.calls.CallPolicyStore.userUnlocked(this)) {
            setupSteps.ensure(rulesNow = true) { initUnlocked() }
        } else {
            android.util.Log.i("Application", "Started before the first unlock: call path only")
            deferUntilUnlocked()
        }
    }

    /** The languages the notification channels were last named in; null until the unlocked setup has named them. */
    private var channelLocales: android.os.LocaleList? = null

    /**
     * Design 78 §5.3 (L3, the emulator pass of 2026-11-11): the channels are named from this context in the
     * unlocked setup. On a boot whose stored record has lost the launcher's languages, and when the process was
     * alive before the unlock, the languages `LauncherLocales.atUnlockedStart` asks for reach the process only
     * after that - as a configuration change, not as `ACTION_LOCALE_CHANGED` (that is the phone's language) - and
     * the names stayed in the phone's language until the next process start. Name them again when the languages
     * differ from the ones they were read in; creating a channel again only updates its name. A change of the
     * phone's language comes the same way. The night-mode and language calls are not touched.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val named = channelLocales ?: return
        val now = newConfig.locales
        if (now == named) return
        channelLocales = now
        try {
            createNotificationChannels(this)
            android.util.Log.i("Application", "Notification channels named again: ${now.toLanguageTags()}")
        } catch (e: Exception) {
            android.util.Log.w("Application", "The notification channels weren't named again", e)
        }
        // Snarveier's channel and panel follow too (design 99, C99-L1): its channel is created apart from the others.
        com.kidslauncher.mdm.shortcuts.ShortcutsRuntime.languageChanged(this)
    }

    /** Design 59 F3: when the unlocked setup began (elapsed realtime) - the unlock reaching this process; `BootHome`
     * logs its Home start against it. */
    @Volatile
    var unlockedAtElapsed: Long? = null
        private set
    private var unlockReceiver: BroadcastReceiver? = null

    /**
     * The setup that needs credential-encrypted storage; runs once per process, on the main thread.
     * An exception from it used to reach the handler above and kill the process - taking the call
     * screening/in-call services with it, so calls would ring unscreened (screening times out
     * open, Telecom falls back to the preloaded dialer). Now it's reported and the process stays up.
     */
    private fun initUnlocked() {
        unlockedAtElapsed = android.os.SystemClock.elapsedRealtime()
        unlockReceiver?.let { runCatching { unregisterReceiver(it) } }
        unlockReceiver = null
        // First, on its own (design 16c): the PIN lock's mode for this process, before anything
        // else can fail and before any activity of ours exists - Home renders nothing while it
        // says LOCKED. One small preferences file; showing the lock comes later (PinLockRuntime.init).
        try {
            com.kidslauncher.mdm.lock.PinLockRuntime.decide(this)
        } catch (e: Exception) {
            android.util.Log.e("Application", "PIN lock state unreadable - Home stays dark while a PIN may be set", e)
        }
        // Design 59 §3.9: the boot's first CE start (decide's boot-count test) stamps this boot's start with the
        // unlock, before the anchor's first sync can send it. Never throws.
        com.kidslauncher.mdm.server.PowerEvents.recordUnlock(this, com.kidslauncher.mdm.lock.AndroidLock.firstCeStartOfBoot)
        // Design 78 §5.4 as §12 (revision 3) leaves it: the kid's look is read from its store at every unlocked
        // start, the first run included - before any page of this process can open - and nothing is asked of the
        // system (one small prefs file). Guarded on its own: with `kid_look` unreadable the pages stay night,
        // nothing else.
        try {
            com.kidslauncher.mdm.ui.look.PageLook.atUnlockedStart(this)
        } catch (e: Exception) {
            android.util.Log.e("Application", "The kid's look wasn't read", e)
        }
        // Design 78 §5.3 (2026-11-11): the launcher's language is asked for again here. Built when the app had a
        // night mode of its own, which made Android write the app's record to disk without the languages - a reboot
        // then brought the launcher back in the phone's language. That night mode is gone (§12, revision 3); the ask
        // stays as built until it is decided as its own item (§12.9 point 2). A refusal is caught inside and repaired
        // at Home's resume. Nothing while a call is live (Home's resume asks then). Outside "Unlocked setup took"
        // (the head that design 59 F3's recipe reads - LauncherPreferences.init and initRest), with a line of its
        // own: the default prefs, at most one Telecom call and one binder call.
        val languageStart = android.os.SystemClock.elapsedRealtime()
        try {
            com.kidslauncher.mdm.ui.LauncherLocales.atUnlockedStart(this)
        } catch (e: Exception) {
            android.util.Log.e("Application", "The launcher's language wasn't asked for", e)
        }
        android.util.Log.i("Application", "The launcher's language took ${android.os.SystemClock.elapsedRealtime() - languageStart} ms")
        val setupStart = android.os.SystemClock.elapsedRealtime()
        try {
            LauncherPreferences.init(PreferenceManager.getDefaultSharedPreferences(this), this.resources)
            initRest()
        } catch (e: Exception) {
            android.util.Log.e("Application", "Setup failed, continuing", e)
            com.kidslauncher.mdm.crash.CrashReports.record(this, e)
        }
        // Design 150 §2.4 (code QA M1): a reboot inside Aurora's by-hand window left the install restrictions lifted,
        // Aurora unsuspended and pinned with the package installer - closed here, at CE storage's first read (the
        // stored window reads closed by the boot count), not at the first apply. After LauncherPreferences.init: the
        // close reads the offline override through it, and before it threw (emulator.md §6cw, G3). Off the main
        // thread; never throws.
        Thread({ com.kidslauncher.mdm.play.AuroraStore.closeNow(this, ceReadable = true) }, "aurora-close").start()
        // Design 59 F3: the main thread's share of the gap between the unlock and our Home (the boot's Home start
        // is posted behind this) - the timing recipe in the design reads this line (with the rules' line below).
        android.util.Log.i("Application", "Unlocked setup took ${android.os.SystemClock.elapsedRealtime() - setupStart} ms")
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * The rc.5 gate (`docs/testing/emulator.md` §6bv finding 2): a process alive before the first unlock ran the whole
     * unlocked setup inside the create of the first component the unlock brought (on a slow Android 16 boot a content
     * provider's install, at 73 % CPU pressure: over 20 s on the main thread, so the always-on VPN service's create and
     * the notification listener's bind, queued meanwhile, timed out - `executing service`, the process killed). There
     * the part from the time rules' boot re-check on ([initRules]) waits for the main thread's next idle moment (an
     * `IdleHandler`: every create and bind the system queued runs first), at most [RULES_STEP_LATEST_MS]: a service or
     * provider is created with the first part only (the call rules, the preferences, the channels, the rules' runtimes);
     * an activity or a receiver still has it all before its create ([ensureUnlockedInit]'s `rulesNow`,
     * [com.kidslauncher.mdm.calls.DirectBootComponents.unlockedRulesBefore]). A process started unlocked runs it all at
     * once in `onCreate`, as before. The order and the once-only rule are [UnlockedSetupSteps]'. A mitigation: the work
     * is moved, not made shorter. Main thread.
     */
    private val setupSteps = UnlockedSetupSteps(
        rules = { initRules() },
        schedule = { step -> scheduleRules(step) },
        failed = { e ->
            android.util.Log.e("Application", "Unlocked setup failed, continuing", e)
            com.kidslauncher.mdm.crash.CrashReports.record(this, e)
        },
    )

    /** §6bv finding 2: the rules' step at the main thread's next idle moment, and at the latest after
     * [RULES_STEP_LATEST_MS] when it never idles ([UnlockedSetupSteps.runRules] runs once, whichever comes first). */
    private fun scheduleRules(step: () -> Unit) {
        android.os.Looper.getMainLooper().queue.addIdleHandler {
            step()
            false
        }
        mainHandler.postDelayed({ step() }, RULES_STEP_LATEST_MS)
    }

    /**
     * The unlocked setup's second part, once per process, in the order it always ran in: the time rules' re-check of
     * the boot (it hands a parent-PIN window's relock to the relock worker), what waited for a rule, the update fence
     * before the PIN lock, the PIN lock's runtime (which posts the boot pass and the tail after it), the message engine.
     * Main thread.
     */
    private fun initRules() {
        val rulesStart = android.os.SystemClock.elapsedRealtime()
        try {
            rulesAndLock()
        } catch (e: Exception) {
            android.util.Log.e("Application", "Setup (the rules and the lock) failed, continuing", e)
            com.kidslauncher.mdm.crash.CrashReports.record(this, e)
        }
        // Design 77: the message engine's start on its own thread (what it held for the rules, expiry, the outbox).
        // Guarded on its own: the SMS code never takes the call path down (§6.10).
        try {
            com.kidslauncher.mdm.sms.SmsRuntime.start(this)
        } catch (e: Exception) {
            android.util.Log.e("Application", "The message engine didn't start", e)
        }
        android.util.Log.i(
            "Application",
            "Unlocked setup (the rules and the lock${if (setupSteps.rulesScheduled) ", its own message" else ""}) took " +
                "${android.os.SystemClock.elapsedRealtime() - rulesStart} ms",
        )
    }

    /**
     * For a process started before the first unlock: refreshes the call rules from CE storage and
     * runs [initUnlocked]. Called by KidAppComponentFactory right before a component that isn't
     * direct-boot-aware is created (proof that CE storage is unlocked, even while the user is
     * still "unlocking" and isUserUnlocked() is false), and on ACTION_USER_UNLOCKED. Main thread.
     * [rulesNow]: the second part ([initRules]) runs now too, else at the next idle moment (§6bv finding 2,
     * [scheduleRules]); one still waiting runs now when an activity or a receiver comes before it.
     */
    fun ensureUnlockedInit(rulesNow: Boolean = false) = setupSteps.ensure(rulesNow) {
        com.kidslauncher.mdm.calls.CallPolicyStore.refresh(this, ceReadable = true)
        initUnlocked()
    }

    /**
     * ACTION_USER_UNLOCKED (only delivered to registered receivers) covers the case where no
     * other component of ours starts after the unlock; the component factory covers the rest.
     * Checked once more after registering, so an unlock in between isn't missed.
     */
    private fun deferUntilUnlocked() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = ensureUnlockedInit()
        }
        unlockReceiver = receiver
        ContextCompat.registerReceiver(
            this, receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (com.kidslauncher.mdm.calls.CallPolicyStore.userUnlocked(this)) ensureUnlockedInit()
    }

    /** ACTION_USER_UNLOCKED once: [com.kidslauncher.mdm.timerules.RuleWaitingNotices.release] (idempotent: a second call
     * finds nothing waiting). Checked once more after registering, so an unlock in between isn't missed. */
    private fun releaseWaitingAtUnlock() {
        val app = this
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                runCatching { app.unregisterReceiver(this) }
                com.kidslauncher.mdm.timerules.RuleWaitingNotices.release(app)
            }
        }
        ContextCompat.registerReceiver(this, receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (com.kidslauncher.mdm.calls.CallPolicyStore.userUnlocked(this)) receiver.onReceive(null, null)
    }

    private fun initRest() {
        // Design 98 §2.2: a Flymodus route's window left open by a process death or a reboot is put back before
        // anything else and before the first sync (the anchor's start sync waits on apply()'s monitor), and the
        // airplane-mode periods catch up with the state (M7). Off the main thread.
        Thread {
            try {
                com.kidslauncher.mdm.assistant.AirplaneRoute.putBackIfMarked(this)
                // Design 122: the same for a Bluetooth pairing window.
                com.kidslauncher.mdm.server.BtPairingWindow.putBackIfMarked(this)
                com.kidslauncher.mdm.assistant.AirplaneRuntime.reconcile(this)
                // §3.5: a Wi-Fi step left open by a process death ends (airplane mode off again).
                com.kidslauncher.mdm.assistant.AssistantSetup.atProcessStart(this)
            } catch (e: Exception) {
                android.util.Log.w("Application", "Airplane put-back failed: ${e.javaClass.simpleName}")
            }
        }.start()

        // Design 102 §3.8: the reopen's records of an earlier boot go; the Wi-Fi is watched for Home's line and the Wi-Fi
        // page. Never throws.
        com.kidslauncher.mdm.portal.PortalRuntime.start(this)

        // First time opening the app: set defaults
        // (the rest of first-launch setup happens in HomeActivity#onStart). Never on a phone that
        // enrolled before Home's first start - the reset would drop its token and policy (design 59d §8.17).
        val mdm = LauncherPreferences.mdm()
        val startedBefore = LauncherPreferences.internal().started()
        if (firstLaunchResetDue(
                startedBefore, mdm.enrolled(), com.kidslauncher.mdm.server.DeviceCredentials.stored(this),
                com.kidslauncher.mdm.server.EnrolmentWitness.enrolled(this),
            )) {
            resetPreferences(this)
        } else if (!startedBefore) {
            android.util.Log.i("Application", "Home hasn't started yet, but the phone is enrolled - keeping its preferences")
        }


        LauncherPreferences.getSharedPreferences()
            .registerOnSharedPreferenceChangeListener(listener)


        val launcherApps = getSystemService(LAUNCHER_APPS_SERVICE) as LauncherApps
        launcherApps.registerCallback(launcherAppsCallback)

        if (Build.VERSION.SDK_INT >= VERSION_CODES.N) {
            val filter = IntentFilter().also {
                if (Build.VERSION.SDK_INT >= VERSION_CODES.VANILLA_ICE_CREAM) {
                    it.addAction(Intent.ACTION_PROFILE_AVAILABLE)
                    it.addAction(Intent.ACTION_PROFILE_UNAVAILABLE)
                } else {
                    it.addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
                    it.addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
                }
            }
            ContextCompat.registerReceiver(
                this, profileAvailabilityBroadcastReceiver, filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        }

        // The first loadApps also loads the parent's app names and icons (design 14), off the main
        // thread (qa-14-code #3).
        loadApps()
        // The drawer lists the Play Store while the override or the pause is open (design 28): a
        // window's open, its relock and "Lock again" reload the list - the flags are written
        // before WindowRelock notifies. Play's own suspension edge can't be the trigger: on a GMS
        // phone the store is never suspended (QA M1).
        com.kidslauncher.mdm.server.WindowRelock.addListener { loadApps() }

        // Design 78 §5.3 (L3): the languages these names were read in - see onConfigurationChanged.
        channelLocales = resources.configuration.locales
        createNotificationChannels(this)

        // Time rules (handy step 6): the call path's lifts/override-aware answer, screen-time
        // counting, and the first re-check of this process - it also arms the boundary alarm
        // (alarms don't survive a reboot or a process kill by an update).
        com.kidslauncher.mdm.timerules.TimeRulesRuntime.init(this)
        com.kidslauncher.mdm.timerules.ScreenTimeTracker.init(this)
        // A silent rule's Do Not Disturb (server 0121): put back if the kid switches it off; the re-check below puts it
        // where the rules say - off when none wants it, so a process that died mid-rule never leaves the phone silent.
        com.kidslauncher.mdm.timerules.ZenRuleRuntime.init(this)
    }

    /** [initRules]' work: what followed the rules' runtimes in [initRest], in its order. */
    private fun rulesAndLock() {
        // A reboot ends every parent-PIN window: it locks again now (design 24b). A restart within
        // the same boot (a crash, LMK, an update) is a window whose time ran out: Home comes to the
        // front then (QA Low 6) - a real boot brings Home itself.
        com.kidslauncher.mdm.timerules.TimeRulesRuntime.recheck(
            this,
            if (com.kidslauncher.mdm.server.BootWitness.newBoot) {
                com.kidslauncher.mdm.server.RelockTrigger.BOOT
            } else {
                com.kidslauncher.mdm.server.RelockTrigger.TIMER
            },
        )
        // Code QA L1 (rule-quiet-glance): the unlocked setup can run while the user is still "unlocking" (the component
        // factory's proof), when both releases of what waited for a rule without calls bail - they go again at the unlock.
        if (!com.kidslauncher.mdm.calls.CallPolicyStore.userUnlocked(this)) releaseWaitingAtUnlock()
        // Design 24b's fix round (QA High 1): an app that could read the parent PIN, at every start.
        com.kidslauncher.mdm.server.ForeignAccess.checkInBackground(this)

        // The update fence (step 11): a fence recorded by this or an older build is checked now
        // (process start = boot, update, crash) - before the PIN lock, whose first chrome refresh
        // reads it. Then the self-update's screen state and leftover files.
        try {
            com.kidslauncher.mdm.server.UpdateFence.init(this)
            com.kidslauncher.mdm.server.SelfUpdate.init(this)
            // Catalog downloads (design 13): sweep what no record needs, resume what waits.
            com.kidslauncher.mdm.server.AppDownloads.init(this)
            com.kidslauncher.mdm.lock.CameraLock.init(this)
        } catch (e: Exception) {
            android.util.Log.e("Application", "Update fence/self-update init failed, continuing", e)
        }

        // Handy's own PIN lock (step 10): starts LOCKED when it was active (a crashed or killed
        // process fails closed, and with the screen on the lock is shown at once), and holds the
        // screen on/off/unlock receiver for the whole process (QA 10 #4) - screen time, time
        // rules and the Play window use it too.
        com.kidslauncher.mdm.lock.PinLockRuntime.init(this)
        // Design 59 F3 (f3-run B3): the rest is its own main-thread message, posted after this one - behind the boot
        // pass PinLockRuntime.init just posted (the cover's take-over and Home's start) and behind what the system
        // queued meanwhile (the always-on VPN's service create, the listener's bind). One long message starved
        // KidVpnService into a service ANR on a slow first start (the process killed, the PIN typed twice). Where an
        // activity's launch started the process (the factory path), Home may render before this: its readers notify
        // when they come (the torch's listeners, GlanceStore's policy, the music surfaces). The head before this post
        // still runs inside a create the system queued and still counts on its ANR clock (F3R-5): `Unlocked setup
        // took` is the head alone now, and the tail logs its own time. Caught like initRest is.
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val tailStart = android.os.SystemClock.elapsedRealtime()
            try {
                // Vibb music (design 21 step 4): the volume cap, and the player's "in front" ends at screen-off.
                com.kidslauncher.mdm.music.MusicMedia.init(this)
                // The flashlight (design 41): its camera, the platform's torch callback, the call-edge rule.
                com.kidslauncher.mdm.torch.Torch.init(this)
                // Snarveier (design 99): the panel's signals for the whole process, and its first refresh (it starts
                // the panel's service when the policy's bit 128 and the kid's picks say so).
                com.kidslauncher.mdm.shortcuts.ShortcutsRuntime.init(this)
                // Design 107 §3: a channel, a group or the whole app turned off or on asks for a sync at once.
                com.kidslauncher.mdm.notify.NotificationChannelsWatch.init(this)
                // Design 114 §4.1: Data Saver's switch asks for a report, so the PWA's setup step follows within seconds.
                com.kidslauncher.mdm.setup.SetupReadings.watch(this)
                // Design 154 §3.2b, §3.3: HeliBoard written back the moment the default moves (while the last apply wants
                // it), and an apply when an accessibility service goes on or off (Voice Typing is TalkBack's voice).
                com.kidslauncher.mdm.keyboard.KeyboardRuntime.watch(this)
                // The lock's glance page (design 25): the parent's choice from the cached policy (off the
                // main thread), and our missed-call notification known again if it is still on screen.
                com.kidslauncher.mdm.badges.GlanceStore.loadAtStart()
                // Design 75: the lock's kept weather and the cached policy's switch.
                com.kidslauncher.mdm.weather.WeatherStore.loadAtStart(this)
                // Dagen (design 69): the calendar permissions, the provider's calendars and its change notification.
                // The quiet row plus a ping: every calendar change (the first at init) checks and arms its alarm.
                com.kidslauncher.mdm.calendar.ReminderPinger.init(this)
                com.kidslauncher.mdm.calendar.CalendarStore.init(this)
                // Design 162 D21: the kid's ticks on the parents' notes, read once CE storage is readable (off the main
                // thread); the notes themselves are the cached policy's.
                com.kidslauncher.mdm.notes.ParentNotesStore.load(this)
                com.kidslauncher.mdm.calls.MissedCallNotifier.refreshAtStart(this)

                // The anchor service: every background sync and the SSE stream (the only nudge since
                // design 19); it arms the backstop alarm and syncs once at start - see its doc comment.
                CommandListenerService.start(this)
                // Design 35 §2.5: a report at once on Android's battery-low/okay edges (everything caught).
                com.kidslauncher.mdm.server.BatteryStatus.watch(this)
                // Design 38 §4.2: the shutdown's client built in advance (off the main thread), and again
                // whenever the tsnet proxy comes up. Everything caught.
                com.kidslauncher.mdm.server.PowerEvents.init(this)

                // The on-device DNS filter is the device's baseline network path now, not an
                // admin-configurable feature - see CLAUDE.md's on-device-filtering migration writeup.
                // Fails soft if not ready yet (no VPN consent granted) and gets retried via Android's own
                // always-on-VPN management once AppEnforcer.apply grants consent - see KidVpnService's own
                // doc comment. Gated on the cached vpnFilterEnabled preference (PolicyResponse.vpnFilterEnabled,
                // see AppEnforcer.applyVpnRestrictions) so a device a parent has turned filtering off for
                // doesn't flash it back on for a moment on every launch before the first sync corrects it.
                // Design 95 rev. 3: the shape the last apply() decided - the sink and the pass shape start it too.
                if (com.kidslauncher.mdm.server.MobileNetworkRuntime.storedShape()
                        ?.let { it != com.kidslauncher.mdm.server.VpnShape.NONE }
                        ?: LauncherPreferences.mdm().vpnFilterEnabled()
                ) {
                    KidVpnService.start(this)
                }
            } catch (e: Exception) {
                android.util.Log.e("Application", "Setup (after the lock) failed, continuing", e)
                com.kidslauncher.mdm.crash.CrashReports.record(this@Application, e)
            }
            // Design 59 F3 (F3R-5): the tail's own share, next to "Unlocked setup took" (the head).
            android.util.Log.i("Application", "Unlocked setup tail took ${android.os.SystemClock.elapsedRealtime() - tailStart} ms")
        }
        // The embedded tailnet connection deliberately does NOT kick off here - TsnetClient.connect
        // runs tsnet's native Go/cgo runtime, a real crash surface (see that class's own doc
        // comment on the GrapheneOS hardened_malloc risk and the prior real SIGABRT incident this
        // app already hit once). Application.onCreate() is the earliest possible point in the
        // process's life, racing the very first UI paint after unlock - a crash here has no chance
        // to have shown anything yet. HomeActivity's first onResume() is the trigger instead, after
        // the launcher itself has actually rendered; MdmSyncWorker's regular sync cycle is the
        // retry-until-connected backstop either way, same as before.
    }

    fun getCustomAppNames(): HashMap<AbstractAppInfo, String> {
        return (customAppNames ?: LauncherPreferences.apps().customNames() ?: HashMap())
            .also { customAppNames = it }
    }

    /** Reloads the app list (Home and the drawer re-render and re-sort) - e.g. when the parent's
     * app names and icons changed ([com.kidslauncher.mdm.appdisplay.AppDisplay], design 14). */
    fun reloadApps() = loadApps()

    /** The parent's app names and icons were read from the cached policy in this process. */
    @Volatile
    private var appDisplayLoaded = false

    /**
     * Launcher round 7 §4: an installed, updated or removed app's rendered icons go before the list
     * reloads, so an update's new icon shows on Home, the glance page and the time-rule screen. The
     * package is evicted again right before the reloaded list is posted ([appLoads], qa-l7-a-code #1):
     * until then a render from the old list (its `DetailedAppInfo` holds the old APK's drawable) could
     * put the old bitmap back under the same key.
     */
    private fun evictIcons(packageName: String?) {
        packageName ?: return
        synchronized(iconsToEvict) { iconsToEvict += packageName }
        com.kidslauncher.mdm.ui.home.KidAvatars.evictPackage(packageName)
    }

    /** Packages whose icons go again when the next list lands ([evictIcons]). */
    private val iconsToEvict = mutableSetOf<String>()

    /**
     * One app-list load at a time (launcher round 7 §4): a request while a load runs is folded into
     * one more load after it (a conflated channel), so a burst of suspend/unsuspend callbacks from
     * `AppEnforcer` can never post an older list last. Started on the first request.
     *
     * Once per burst (PLAN "Provisioning storm", qa-home-round-code Q-4): the consumer loads when
     * [com.kidslauncher.mdm.ui.home.appLoadDue] says so - 300 ms with no new request, at most 2 s after
     * it took the burst's first (a request made during a load counts from that load's end) - so the enforcer's hide/suspend storm at provisioning is one load and one Home
     * render, not one per package. The process's first request loads at once (Home's cold start). A burst made only of
     * an `AppEnforcer` pass's trail - callbacks about packages it touched, up to 2 min after it - waits 3 s of quiet, at
     * most 30 s (`appLoadBurstDue`), so the system's late broadcasts fold into one or two loads.
     */
    private val appLoads: Channel<Unit> by lazy {
        Channel<Unit>(Channel.CONFLATED).also { requests ->
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                com.kidslauncher.mdm.ui.home.runAppLoads(
                    next = { timeoutMs -> requests.nextAppLoad(timeoutMs) },
                    now = { android.os.SystemClock.elapsedRealtime() },
                    takeNormal = { com.kidslauncher.mdm.ui.home.AppLoadHold.takeNormal() },
                    heldSince = { com.kidslauncher.mdm.ui.home.AppLoadHold.heldSince },
                    trailQuietMs = { com.kidslauncher.mdm.ui.home.AppLoadHold.trailQuietMs(android.os.SystemClock.elapsedRealtime()) },
                ) {
                    try {
                        // Once per process, before the first list (it decodes the cached policy -
                        // never on the main thread, qa-14-code #3); later changes come from the
                        // sync's refresh.
                        if (!appDisplayLoaded) {
                            appDisplayLoaded = true
                            com.kidslauncher.mdm.appdisplay.AppDisplay.refresh(applicationContext, reload = false)
                        }
                        // The packages asked for before this load: evicted again once it is done.
                        val evict = synchronized(iconsToEvict) { iconsToEvict.toSet() }
                        // The debug build names each callback's time and package count on the "apps loaded" line, so a
                        // storm run measures the gaps (qa-launcher-glance-b-code Q-1).
                        val callbacks = com.kidslauncher.mdm.ui.home.AppLoadHold.takeCallbacks()
                        val note = if (BuildConfig.DEBUG) com.kidslauncher.mdm.ui.home.appLoadCallbacksNote(callbacks) else ""
                        val list = getApps(packageManager, applicationContext, note)
                        synchronized(iconsToEvict) { iconsToEvict -= evict }
                        evict.forEach { com.kidslauncher.mdm.ui.home.KidAvatars.evictPackage(it) }
                        apps.postValue(list)
                    } catch (e: Exception) {
                        android.util.Log.w("Application", "Couldn't load the app list: ${e.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    /** [packages]: what a `LauncherApps` callback is about (`null` for every other request) - a pass's trail when the
     * pass touched them all ([com.kidslauncher.mdm.ui.home.AppLoadHold.noteRequest]). */
    private fun loadApps(packages: Collection<String>? = null) {
        com.kidslauncher.mdm.ui.home.AppLoadHold.noteRequest(packages, android.os.SystemClock.elapsedRealtime())
        appLoads.trySend(Unit)
    }
}
