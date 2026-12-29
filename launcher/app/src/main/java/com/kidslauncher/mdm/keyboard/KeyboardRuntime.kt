package com.kidslauncher.mdm.keyboard

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.inputmethod.InputMethodManager
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.KeyboardPlan
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.SelfUpdate
import com.kidslauncher.mdm.server.WindowRelock
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.server.effectiveAllowlist
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val LOG_TAG = "Keyboard"

/** An IME's service action (`InputMethod.SERVICE_INTERFACE`). */
private const val IME_SERVICE = "android.view.InputMethod"

/** An accessibility service's action (`AccessibilityService.SERVICE_INTERFACE`). */
private const val ACCESSIBILITY_SERVICE = "android.accessibilityservice.AccessibilityService"

/** How long an update in flight (`PACKAGE_REMOVED` with `EXTRA_REPLACING`, no `PACKAGE_REPLACED` yet) reads unknown. */
private const val MID_UPDATE_MS = 2 * 60_000L

/** The observer's wait for the setting to settle (§3.2b). */
private const val DEBOUNCE_MS = 500L

/**
 * Design 164 A-D3: our own unhides of the keyboard candidates (elapsed time, in memory), so the `onPackageAdded` each one
 * fires isn't read as an install and sent to a full apply ([ownUnhideEcho]).
 */
object OwnUnhide {
    private val marks = ConcurrentHashMap<String, Long>()

    /** Right before the pass or the loop unhides [pkg]; only a keyboard candidate is marked. */
    fun mark(pkg: String) {
        if (pkg in KEYBOARD_CANDIDATES) marks[pkg] = SystemClock.elapsedRealtime()
    }

    /** [pkg]'s `onPackageAdded` now is the echo of our own unhide. */
    fun isEcho(pkg: String): Boolean = ownUnhideEcho(pkg, marks[pkg], SystemClock.elapsedRealtime())
}

/**
 * Design 154 (rev 3): the Android side of HeliBoard as the phone's keyboard - the reads ([facts], the defaults, the
 * candidates), the pass before the plan ([beforePlan], §3.2), the default's observer (§3.2b), the accessibility
 * services' observer (§3.3) and the report's readings ([report], §3.7). The rules are [keyboardState], [keyboardPass],
 * [keyboardHideSet] and [keyboardReading]. Only this file writes a secure setting (`KeyboardScanTest`).
 */
object KeyboardRuntime {
    /** The last decision and the window's once-per-install write; device-protected (an apply may run before unlock). */
    private fun prefs(context: Context) =
        context.applicationContext.createDeviceProtectedStorageContext().getSharedPreferences("keyboard", Context.MODE_PRIVATE)

    private const val LAST_VERIFIED = "last_verified"
    private const val LAST_IME = "last_ime"
    private const val LAST_INSTALL = "last_install"
    private const val WRITTEN_INSTALL = "written_install"

    /** §3.2b: HeliBoard's id while the last apply found it verified, apps managed and no window open; else `null`. */
    @Volatile
    var wanted: String? = null
        private set

    @Volatile
    private var midUpdateSince: Long? = null

    /** Design 164 A-D1: the run of refusals ([keyboardRefusals]), in memory; read and written only under `apply()`'s
     * lock. */
    private var refusals = RefusalRun()

    /** The run's pending retry ([refusalRetryDelay]); `null` or done when none is pending. */
    private var retry: java.util.concurrent.ScheduledFuture<*>? = null

    // ---- the reads ----------------------------------------------------------------------------------------------

    private fun installedFlag(pm: PackageManager, pkg: String): Boolean? = try {
        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()))
            .flags and ApplicationInfo.FLAG_INSTALLED != 0
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: Exception) {
        null
    }

    /** [pkg]'s IME id (its `android.view.InputMethod` service, never hard-coded), hidden or not, and whether the read
     * threw (code QA L1: a throw is unknown, never "no IME"). */
    private fun imeRead(context: Context, pkg: String): Pair<String?, Boolean> = try {
        context.packageManager.queryIntentServices(
            Intent(IME_SERVICE).setPackage(pkg),
            PackageManager.ResolveInfoFlags.of(
                (PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS).toLong(),
            ),
        ).mapNotNull { it.serviceInfo }.firstOrNull { it.packageName == pkg }
            ?.let { ComponentName(it.packageName, it.name).flattenToShortString() } to false
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read $pkg's keyboard: ${e.javaClass.simpleName}")
        null to true
    }

    /** [pkg]'s IME id; `null` without one or unreadable. */
    fun imeIdOf(context: Context, pkg: String): String? = imeRead(context, pkg).first

    /** §3.1: what one read of HeliBoard finds. */
    fun facts(context: Context): HeliBoardFacts {
        val since = midUpdateSince
        val midUpdate = since != null && SystemClock.elapsedRealtime() - since < MID_UPDATE_MS
        val pm = context.packageManager
        return try {
            val info = pm.getPackageInfo(
                HELIBOARD,
                PackageManager.PackageInfoFlags.of(
                    (PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_PERMISSIONS or PackageManager.MATCH_UNINSTALLED_PACKAGES).toLong(),
                ),
            )
            val installed = (info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_INSTALLED != 0
            val (imeId, imeFailed) = if (installed) imeRead(context, HELIBOARD) else null to false
            HeliBoardFacts(
                installed = installed,
                midUpdate = midUpdate,
                signers = SelfUpdate.signers(info.signingInfo),
                requested = info.requestedPermissions?.toList().orEmpty(),
                imeId = imeId,
                installTime = info.firstInstallTime,
                imeReadFailed = imeFailed,
            )
        } catch (e: PackageManager.NameNotFoundException) {
            HeliBoardFacts(installed = if (midUpdate) null else false, midUpdate = midUpdate, signers = null, requested = null, imeId = null, installTime = null)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't read HeliBoard: ${e.javaClass.simpleName}")
            HeliBoardFacts(installed = null, midUpdate = midUpdate, signers = null, requested = null, imeId = null, installTime = null)
        }
    }

    /** HeliBoard is installed for this user (hidden or not) - the readings are present only then. */
    fun installed(context: Context): Boolean = installedFlag(context.packageManager, HELIBOARD) == true

    /** [KNOWN_KEYBOARDS] and [VOICE_TYPING] installed for this user, hidden ones too. */
    private fun candidates(context: Context): Set<String> =
        KEYBOARD_CANDIDATES.filterTo(mutableSetOf()) { installedFlag(context.packageManager, it) == true }

    /** M1, literally: which of [packages] themselves declare an accessibility service. Unreadable counts as declaring. */
    private fun declaresAccessibility(context: Context, packages: Collection<String>): Set<String> =
        packages.filterTo(mutableSetOf()) { pkg ->
            try {
                context.packageManager.queryIntentServices(
                    Intent(ACCESSIBILITY_SERVICE).setPackage(pkg),
                    PackageManager.ResolveInfoFlags.of(
                        (PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS).toLong(),
                    ),
                ).any { it.serviceInfo?.packageName == pkg }
            } catch (e: Exception) {
                true
            }
        }

    /** §3.3: any accessibility service enabled (`null` unreadable - Voice Typing is kept then). */
    fun accessibilityEnabled(context: Context): Boolean? = try {
        !Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).isNullOrBlank()
    } catch (e: Exception) {
        null
    }

    /** `DEFAULT_INPUT_METHOD`, in the short form IMEs' ids use; `null` unset or unreadable. */
    fun defaultId(context: Context): String? = try {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.let { ComponentName.unflattenFromString(it)?.flattenToShortString() ?: it }
    } catch (e: Exception) {
        null
    }

    /** Android's enabled keyboards' ids; `null` unreadable. */
    private fun enabledIds(context: Context): Set<String>? = try {
        context.getSystemService(InputMethodManager::class.java)?.enabledInputMethodList?.mapTo(mutableSetOf()) {
            ComponentName.unflattenFromString(it.id)?.flattenToShortString() ?: it.id
        }
    } catch (e: Exception) {
        null
    }

    private fun lastDecision(context: Context): LastDecision? = try {
        val p = prefs(context)
        if (!p.contains(LAST_VERIFIED)) null else LastDecision(p.getBoolean(LAST_VERIFIED, false), p.getString(LAST_IME, null), p.getLong(LAST_INSTALL, 0L))
    } catch (e: Exception) {
        null
    }

    /** One read: the state, its facts, and the last decision before it ([previous], code QA H1). */
    private data class Read(val state: KeyboardState, val facts: HeliBoardFacts, val previous: LastDecision?)

    /** §3.1: the state now - a definite read is remembered; an unknown one keeps the last decision for this install. */
    private fun state(context: Context, allowlist: List<String>?, remember: Boolean): Read {
        val previous = lastDecision(context)
        val facts = facts(context)
        // Design 164 A-D2: an unreadable pin store is unknown, never "another signer".
        val raw = keyboardState(facts, CatalogPin.of(WindowRelock.store(context).catalogPinsOrNull(), HELIBOARD), allowlist)
        if (remember && raw != KeyboardState.Unknown && facts.installTime != null) {
            try {
                prefs(context).edit()
                    .putBoolean(LAST_VERIFIED, raw is KeyboardState.Verified)
                    .putString(LAST_IME, (raw as? KeyboardState.Verified)?.imeId)
                    .putLong(LAST_INSTALL, facts.installTime)
                    .apply()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't store the decision: ${e.javaClass.simpleName}")
            }
        }
        return Read(resolveUnknown(raw, lastDecision(context), facts.installTime), facts, previous)
    }

    /** The last decision forgotten (code QA H1: once the fallback is written for a HeliBoard that is gone). */
    private fun forgetDecision(context: Context) {
        try {
            prefs(context).edit().remove(LAST_VERIFIED).remove(LAST_IME).remove(LAST_INSTALL).apply()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't forget the decision: ${e.javaClass.simpleName}")
        }
    }

    // ---- the writes -------------------------------------------------------------------------------------------

    /** `setSecureSetting(DEFAULT_INPUT_METHOD, id)` (a Device Owner may write it on 14-17, §2.1), read back. */
    private fun write(context: Context, dpm: DevicePolicyManager, admin: ComponentName, id: String, why: String): Boolean {
        val before = defaultId(context)
        val ok = try {
            dpm.setSecureSetting(admin, Settings.Secure.DEFAULT_INPUT_METHOD, id)
            defaultId(context) == id
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The default keyboard's write was refused: ${e.javaClass.simpleName}")
            false
        }
        if (ok) Log.i(LOG_TAG, "Default keyboard $before -> $id ($why)") else Log.w(LOG_TAG, "Default keyboard stays $before, not $id ($why)")
        return ok
    }

    /** How long the fallback's write waits for Android's IME list to have it after the unhide (code QA L6). */
    private const val AWAIT_IME_MS = 2_000L

    /** [runKeyboardPass]'s Android side. */
    private class AndroidOps(val context: Context, val dpm: DevicePolicyManager, val admin: ComponentName) : KeyboardOps {
        override fun unhide(pkg: String) {
            try {
                OwnUnhide.mark(pkg)
                dpm.setApplicationHidden(admin, pkg, false)
                dpm.setPackagesSuspended(admin, arrayOf(pkg), false)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't unhide $pkg: ${e.javaClass.simpleName}")
            }
        }

        // After the unhide: the phone's own keyboard by name, never Voice Typing and never left to Android (P5).
        override fun fallbackId(): String? = KNOWN_KEYBOARDS.firstNotNullOfOrNull { pkg ->
            if (KeyboardRuntime.installedFlag(context.packageManager, pkg) == true) KeyboardRuntime.imeIdOf(context, pkg) else null
        }.also { if (it == null) Log.w(LOG_TAG, "HeliBoard not verified, and no keyboard of the phone's own to write") }

        override fun awaitIme(id: String) {
            val start = SystemClock.elapsedRealtime()
            while (true) {
                val known = try {
                    context.getSystemService(InputMethodManager::class.java)?.inputMethodList?.any {
                        (ComponentName.unflattenFromString(it.id)?.flattenToShortString() ?: it.id) == id
                    } == true
                } catch (e: Exception) {
                    false
                }
                val waited = SystemClock.elapsedRealtime() - start
                if (known) {
                    Log.i(LOG_TAG, "$id is in Android's keyboard list after $waited ms")
                    return
                }
                if (waited >= AWAIT_IME_MS) {
                    Log.w(LOG_TAG, "$id not in Android's keyboard list after $waited ms; written anyway")
                    return
                }
                SystemClock.sleep(100)
            }
        }

        override fun write(id: String, why: String): Boolean {
            val ok = KeyboardRuntime.write(context, dpm, admin, id, why)
            // K3: the keyboard Android binds now (InputMethodManager's current one, API 34).
            val current = try {
                context.getSystemService(InputMethodManager::class.java)?.currentInputMethodInfo?.id
            } catch (e: Exception) {
                null
            }
            Log.i(LOG_TAG, "Current keyboard after the write: $current")
            return ok
        }
    }

    /**
     * §3.2: the pass at the top of `apply()`, before the plan - in its order (M4, [runKeyboardPass]): the hidden keyboards
     * unhidden, then the write. [allowlist] is the effective one; [windowOpen] the pause or the override; [kind] the
     * policy decision's (the log line's). Returns the plan's part (HeliBoard kept while verified; design 164 A-D1's
     * decision: the hide set, the candidates held, or neither; the candidates; a fallback just written), `null` when the
     * pass failed (then the plan touches no keyboard). Never throws.
     */
    fun beforePlan(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        allowlist: List<String>?,
        windowOpen: Boolean,
        kind: String = "bare",
    ): KeyboardPlan? = try {
        // Code QA L3: no write-back target until this pass has decided.
        wanted = null
        val (state, facts, previous) = state(context, allowlist, remember = true)
        val managed = allowlist != null
        val candidates = candidates(context)
        val hidden = candidates.filterTo(mutableSetOf()) {
            try {
                dpm.isApplicationHidden(admin, it)
            } catch (e: Exception) {
                false
            }
        }
        val defaultId = defaultId(context)
        val defaultPackage = defaultId?.let { ComponentName.unflattenFromString(it)?.packageName }
        val written = prefs(context).let { if (it.contains(WRITTEN_INSTALL)) it.getLong(WRITTEN_INSTALL, 0L) else null }
        val pass = keyboardPass(
            state, managed, windowOpen, defaultId, defaultPackage, hidden, written, facts.installTime,
            defaultInstalled = defaultPackage?.let { installedFlag(context.packageManager, it) },
            wasVerified = previous?.verified == true,
        )
        val fallback = runKeyboardPass(pass, AndroidOps(context, dpm, admin), windowOpen)
        // H1: written for a HeliBoard that is gone - its decision goes too, so a later pick of the parent's stands.
        if (fallback != null && facts.installed == false) forgetDecision(context)
        pass.rememberInstall?.let { prefs(context).edit().putLong(WRITTEN_INSTALL, it).apply() }
        val verified = state as? KeyboardState.Verified
        // Code QA M1: the others are hidden only while HeliBoard is the default - a failed write leaves them.
        val defaultAfter = defaultId(context)
        val isDefault = verified != null && defaultAfter == verified.imeId
        // Design 164 A-D1: the hide set lifts only on a definite reason; a run of refusals holds until its retry has had
        // its time (code QA M1), then lifts.
        val now = SystemClock.elapsedRealtime()
        refusals = keyboardRefusals(refusals, state, managed, windowOpen, isDefault, now)
        // A-D6: the boot's first unlock as this process saw it; a later process start holds nothing.
        val sinceUnlock = com.kidslauncher.mdm.Application.instance?.unlockedAtElapsed
            ?.takeIf { com.kidslauncher.mdm.lock.AndroidLock.firstCeStartOfBoot }?.let { now - it }
        val decision = keyboardHideDecision(
            state, managed, windowOpen, isDefault, refusals, now,
            hidden = hidden, sinceUnlock = sinceUnlock, shuttingDown = com.kidslauncher.mdm.lock.BootCover.shuttingDown,
        ) {
            keyboardHideSet(
                candidates, declaresAccessibility(context, candidates intersect KNOWN_KEYBOARDS.toSet()), allowlist.orEmpty(),
                context.packageName, accessibilityEnabled(context),
            )
        }
        retryIfDue(context.applicationContext)
        lastHideDecision = decision
        if (decision == KeyboardHideDecision.Hold("boot") && sinceUnlock != null) settleAfterBoot(context.applicationContext, sinceUnlock)
        // A-D4: one line per pass, package names only.
        Log.i(
            LOG_TAG,
            "Pass: policy $kind, state ${stateWord(state)}, default ${defaultAfter?.let { ComponentName.unflattenFromString(it)?.packageName ?: it }}, " +
                "hidden ${hidden.sorted()}, ${decision.word} (${decision.reason})",
        )
        wanted = verified?.imeId?.takeIf { managed && !windowOpen }
        KeyboardPlan(
            heliBoard = HELIBOARD.takeIf { verified != null },
            hide = (decision as? KeyboardHideDecision.Hide)?.set.orEmpty(),
            candidates = candidates,
            fallback = fallback?.let { ComponentName.unflattenFromString(it)?.packageName },
            hold = if (decision is KeyboardHideDecision.Hold) candidates else emptySet(),
        )
    } catch (e: Exception) {
        wanted = null
        lastHideDecision = null
        Log.w(LOG_TAG, "The keyboard pass failed: ${e.javaClass.simpleName}")
        // Code QA L2: a run still holding keeps its retry, though this pass failed.
        retryIfDue(context.applicationContext)
        null
    }

    /** A-D4's state word: `verified`, `unknown` or `not:<why>`. */
    private fun stateWord(state: KeyboardState): String = when (state) {
        is KeyboardState.Verified -> "verified"
        is KeyboardState.NotVerifiedState -> "not:${state.why.name.lowercase()}"
        KeyboardState.Unknown -> "unknown"
    }

    /** A-D1: the run of refusals' retry, an apply when [refusalRetryDelay] says - scheduled again whenever the run
     * still holds and none is pending (code QA L2: a retry whose pass threw or read unknown). */
    private fun retryIfDue(app: Context) {
        try {
            val delay = refusalRetryDelay(refusals, SystemClock.elapsedRealtime()) ?: return
            if (retry?.isDone == false) return
            retry = applier.schedule({ applyNow(app, "keyboard_refused") }, delay, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't schedule the retry: ${e.javaClass.simpleName}")
        }
    }

    /** A-D6: the apply at the end of the boot hold, so the hide lands without waiting for the next pass. Scheduled once
     * per process; the executor's delay doesn't count deep sleep (elapsedRealtime does), so it never runs early. */
    @Volatile
    private var bootSettle: java.util.concurrent.ScheduledFuture<*>? = null

    /** The last pass's hide decision (`null` before a pass, or when it threw) - the settle's check (code QA L2). */
    @Volatile
    private var lastHideDecision: KeyboardHideDecision? = null

    private fun settleAfterBoot(app: Context, sinceUnlock: Long) {
        if (bootSettle != null) return
        scheduleSettle(app, KEYBOARD_BOOT_HOLD_MS - sinceUnlock + 1_000L, attempt = 1)
    }

    private fun scheduleSettle(app: Context, delayMs: Long, attempt: Int) {
        try {
            bootSettle = applier.schedule({
                lastHideDecision = null
                applyNow(app, "boot_settle")
                // Code QA L2: a settle whose pass held (unknown, refused) or threw runs once more.
                if (bootSettleAgain(lastHideDecision, attempt)) scheduleSettle(app, KEYBOARD_BOOT_HOLD_MS, attempt + 1)
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't schedule the boot's hide: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Design 164 A-D6: `ACTION_SHUTDOWN` (BootCover's receiver, before the shutdown record's `goAsync`, code QA M2; its
     * own try) - every hidden candidate unhidden and
     * unsuspended, so the next boot's direct-boot keyboard (Android's pick before the unlock; HeliBoard isn't direct-boot
     * aware) starts a visible Gboard. The default stays HeliBoard; the hide comes back after the next unlock's hold.
     * Main thread; a few binder calls.
     */
    fun atShutdown(context: Context) {
        val app = context.applicationContext
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(app.packageName)) return
        val admin = ComponentName(app, MdmDeviceAdminReceiver::class.java)
        val hidden = KEYBOARD_CANDIDATES.filter {
            try {
                dpm.isApplicationHidden(admin, it)
            } catch (e: Exception) {
                false
            }
        }
        if (hidden.isEmpty()) return
        val ops = AndroidOps(app, dpm, admin)
        for (pkg in hidden) ops.unhide(pkg)
        Log.i(LOG_TAG, "Shutdown: unhidden $hidden")
    }

    // ---- the observers (§3.2b, §3.3) --------------------------------------------------------------------------

    @Volatile
    private var watching = false
    private val writes = ArrayDeque<Long>()
    private var budgetLogged = false
    private val applier = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "keyboard-apply").apply { isDaemon = true } }

    /**
     * Registered once per process (`Application.onCreate`): the default's observer writes HeliBoard back at once while
     * [wanted] (§3.2b); the accessibility services' observer and HeliBoard's update broadcasts run an apply (§3.3, §3.1).
     */
    fun watch(context: Context) {
        if (watching) return
        watching = true
        val app = context.applicationContext
        val thread = HandlerThread("keyboard-watch").apply { start() }
        val handler = Handler(thread.looper)
        val defaultChanged = Runnable { onDefaultChanged(app) }
        val accessibilityChanged = Runnable { applySoon(app, "accessibility") }
        try {
            app.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD), false,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        handler.removeCallbacks(defaultChanged)
                        handler.postDelayed(defaultChanged, DEBOUNCE_MS)
                    }
                },
            )
            app.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        handler.removeCallbacks(accessibilityChanged)
                        handler.postDelayed(accessibilityChanged, DEBOUNCE_MS)
                    }
                },
            )
            // §3.1: an update in flight reads unknown (the last decision stands), its end applies again.
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
                addDataSchemeSpecificPart(HELIBOARD, android.os.PatternMatcher.PATTERN_LITERAL)
            }
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_PACKAGE_REMOVED ->
                            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) midUpdateSince = SystemClock.elapsedRealtime()
                        Intent.ACTION_PACKAGE_REPLACED -> {
                            midUpdateSince = null
                            applySoon(app, "heliboard_updated")
                        }
                    }
                }
            }, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't watch the keyboard: ${e.javaClass.simpleName}")
        }
    }

    private fun applySoon(app: Context, why: String) {
        applier.execute { applyNow(app, why) }
    }

    private fun applyNow(app: Context, why: String) {
        try {
            Log.i(LOG_TAG, "Apply ($why)")
            AppEnforcer.applyCurrent(app)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The apply ($why) failed: ${e.javaClass.simpleName}")
        }
    }

    /** §3.2b: the default moved - HeliBoard back at once while [wanted], outside windows, within the budget. */
    private fun onDefaultChanged(app: Context) {
        try {
            val target = wanted ?: return
            if (OfflineOverride.isActive() || RestrictionsPause.isActive()) return
            // Code QA H1: never the id of a HeliBoard that is gone (the next apply writes the fallback).
            if (installedFlag(app.packageManager, HELIBOARD) != true) return
            val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(app.packageName)) return
            val now = defaultId(app)
            if (now == target) return
            val at = SystemClock.elapsedRealtime()
            synchronized(writes) {
                while (writes.isNotEmpty() && at - writes.first() >= OBSERVER_WINDOW_MS) writes.removeFirstOrNull()
                if (!observerWriteAllowed(writes.toList(), at)) {
                    if (!budgetLogged) Log.w(LOG_TAG, "The default keyboard keeps moving ($now): left to the next apply")
                    budgetLogged = true
                    return
                }
                budgetLogged = false
                writes.addLast(at)
            }
            write(app, dpm, ComponentName(app, MdmDeviceAdminReceiver::class.java), target, "moved to $now")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The default's watch failed: ${e.javaClass.simpleName}")
        }
    }

    // ---- the readings (§3.6, §3.7) ----------------------------------------------------------------------------

    /** The report's three keyboard values. */
    data class Report(val keyboard: Boolean?, val why: KeyboardWhy?, val languages: Boolean?)

    /** §3.7: `null` while HeliBoard isn't installed (the readings are absent then). Off the main thread. */
    fun report(context: Context): Report? = try {
        if (!installed(context)) {
            null
        } else {
            val allowlist = effectiveAllowlist(currentPolicyDecision().policy?.allowlist, WindowRelock.blockedPackages(context))
            val state = state(context, allowlist, remember = false).state
            val windowOpen = OfflineOverride.isActive() || RestrictionsPause.isActive()
            val (done, why) = keyboardReading(state, windowOpen, defaultId(context), enabledIds(context))
            Report(done, why, languages(context))
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read the keyboard: ${e.javaClass.simpleName}")
        null
    }

    /** §3.6: the phone's language list (not Vibb's own app locale) has nb/no and en; `null` unreadable. */
    private fun languages(context: Context): Boolean? = try {
        val list = context.getSystemService(android.app.LocaleManager::class.java)?.systemLocales
        list?.let { locales -> languagesDone((0 until locales.size()).map { locales[it].toLanguageTag() }) }
    } catch (e: Exception) {
        null
    }
}
