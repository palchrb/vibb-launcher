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
import java.util.concurrent.Executors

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

    /** A write refused or not taking (logged; the reading's `refused`). */
    @Volatile
    var writeRefused = false
        private set

    @Volatile
    private var midUpdateSince: Long? = null

    // ---- the reads ----------------------------------------------------------------------------------------------

    private fun installedFlag(pm: PackageManager, pkg: String): Boolean? = try {
        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()))
            .flags and ApplicationInfo.FLAG_INSTALLED != 0
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: Exception) {
        null
    }

    /** [pkg]'s IME id (its `android.view.InputMethod` service, never hard-coded), hidden or not; `null` without one. */
    fun imeIdOf(context: Context, pkg: String): String? = try {
        context.packageManager.queryIntentServices(
            Intent(IME_SERVICE).setPackage(pkg),
            PackageManager.ResolveInfoFlags.of(
                (PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.GET_META_DATA).toLong(),
            ),
        ).mapNotNull { it.serviceInfo }.firstOrNull { it.packageName == pkg }
            ?.let { ComponentName(it.packageName, it.name).flattenToShortString() }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read $pkg's keyboard: ${e.javaClass.simpleName}")
        null
    }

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
            HeliBoardFacts(
                installed = installed,
                midUpdate = midUpdate,
                signers = SelfUpdate.signers(info.signingInfo),
                requested = info.requestedPermissions?.toList().orEmpty(),
                imeId = if (installed) imeIdOf(context, HELIBOARD) else null,
                installTime = info.firstInstallTime,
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
        (KNOWN_KEYBOARDS + VOICE_TYPING).filterTo(mutableSetOf()) { installedFlag(context.packageManager, it) == true }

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

    /** §3.1: the state now - a definite read is remembered; an unknown one keeps the last decision for this install. */
    private fun state(context: Context, allowlist: List<String>?, remember: Boolean): Pair<KeyboardState, HeliBoardFacts> {
        val facts = facts(context)
        val raw = keyboardState(facts, WindowRelock.store(context).catalogPins()[HELIBOARD], allowlist)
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
        return resolveUnknown(raw, lastDecision(context), facts.installTime) to facts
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
        writeRefused = !ok
        if (ok) Log.i(LOG_TAG, "Default keyboard $before -> $id ($why)") else Log.w(LOG_TAG, "Default keyboard stays $before, not $id ($why)")
        return ok
    }

    /**
     * §3.2: the pass at the top of `apply()`, before the plan - in its order (M4): the hidden keyboards unhidden, then
     * the write. [allowlist] is the effective one; [windowOpen] the pause or the override. Returns the plan's part
     * (HeliBoard kept while verified, the hide set, the candidates), `null` when the pass failed (then the plan touches
     * no keyboard). Never throws.
     */
    fun beforePlan(context: Context, dpm: DevicePolicyManager, admin: ComponentName, allowlist: List<String>?, windowOpen: Boolean): KeyboardPlan? = try {
        val (state, facts) = state(context, allowlist, remember = true)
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
        val written = prefs(context).let { if (it.contains(WRITTEN_INSTALL)) it.getLong(WRITTEN_INSTALL, 0L) else null }
        val pass = keyboardPass(
            state, managed, windowOpen, defaultId, defaultId?.let { ComponentName.unflattenFromString(it)?.packageName },
            hidden, written, facts.installTime,
        )
        for (pkg in pass.unhide) {
            try {
                dpm.setApplicationHidden(admin, pkg, false)
                dpm.setPackagesSuspended(admin, arrayOf(pkg), false)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't unhide $pkg: ${e.javaClass.simpleName}")
            }
        }
        pass.writeHeliBoard?.let { write(context, dpm, admin, it, if (windowOpen) "first install in a window" else "verified") }
        if (pass.writeFallback) {
            // After the unhide: the phone's own keyboard by name, never Voice Typing and never left to Android (P5).
            val fallback = KNOWN_KEYBOARDS.firstNotNullOfOrNull { pkg ->
                if (installedFlag(context.packageManager, pkg) == true) imeIdOf(context, pkg) else null
            }
            if (fallback != null) write(context, dpm, admin, fallback, "HeliBoard not verified") else Log.w(LOG_TAG, "HeliBoard not verified, and no keyboard of the phone's own to write")
        }
        pass.rememberInstall?.let { prefs(context).edit().putLong(WRITTEN_INSTALL, it).apply() }
        val verified = state as? KeyboardState.Verified
        wanted = verified?.imeId?.takeIf { managed && !windowOpen }
        val hide = if (verified != null && allowlist != null) {
            keyboardHideSet(
                candidates, declaresAccessibility(context, candidates intersect KNOWN_KEYBOARDS.toSet()), allowlist,
                context.packageName, accessibilityEnabled(context),
            )
        } else {
            emptySet()
        }
        KeyboardPlan(heliBoard = HELIBOARD.takeIf { verified != null }, hide = hide, candidates = candidates)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "The keyboard pass failed: ${e.javaClass.simpleName}")
        null
    }

    // ---- the observers (§3.2b, §3.3) --------------------------------------------------------------------------

    @Volatile
    private var watching = false
    private val writes = ArrayDeque<Long>()
    private var budgetLogged = false
    private val applier = Executors.newSingleThreadExecutor { r -> Thread(r, "keyboard-apply").apply { isDaemon = true } }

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
        applier.execute {
            try {
                Log.i(LOG_TAG, "Apply ($why)")
                AppEnforcer.applyCurrent(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The apply ($why) failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** §3.2b: the default moved - HeliBoard back at once while [wanted], outside windows, within the budget. */
    private fun onDefaultChanged(app: Context) {
        try {
            val target = wanted ?: return
            if (OfflineOverride.isActive() || RestrictionsPause.isActive()) return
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
            val (state, _) = state(context, allowlist, remember = false)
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
