package com.kidslauncher.mdm.server

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log

private const val LOG_TAG = "SystemAppEnable"

/** A package as PackageManager knows it for this user (`MATCH_UNINSTALLED_PACKAGES`): a system app, and installed for
 * the user (`FLAG_INSTALLED`; a hidden app is still installed). */
data class SystemAppState(val system: Boolean, val installed: Boolean)

/**
 * Design 149 §5: the system apps to install for this user - a package the parent turned on ([requested], the policy's
 * `installSystemApps`) that is on the effective [allowlist] too (the relock's blocked apps already out: a block defers
 * the install until it lifts), and on the phone as a system app not installed for this user (an OEM setup's skip, a
 * `pm uninstall --user 0`). Only the parent's choice ([parentChoice]: a fresh or `Ok` cached policy, never a fallback
 * or a bare one); a package the bootstrap allowlisted but the parent never turned on is never asked. Each once.
 * [state]: `null` = not on the phone.
 */
fun systemAppsToEnable(
    requested: List<String>,
    allowlist: List<String>?,
    parentChoice: Boolean,
    state: (String) -> SystemAppState?,
): List<String> {
    if (!parentChoice || allowlist == null) return emptyList()
    val allowed = allowlist.toSet()
    return requested.distinct().filter { it in allowed && state(it)?.let { s -> s.system && !s.installed } == true }
}

/** The packages the latest sync's try left uninstalled for this user (design 149 §5): the status report's
 * `enable_failed`. Replaced by every sync's apply that carries the parent's choice (code QA L2: a fallback, which
 * tries nothing, keeps the last try's word), never a skip set - every such sync tries each missing requested app
 * again. */
@Volatile
internal var lastEnableFailed: Set<String> = emptySet()
    private set

/**
 * [systemAppsToEnable]'s packages through `DevicePolicyManager.enableSystemApp` (API 21; AOSP installs the existing
 * package for the user), each read back (AOSP may drop `installExistingPackage`'s result, so the call alone proves
 * nothing) and logged as it is; what stayed out replaces [lastEnableFailed] when this was a try ([parentChoice]).
 * Never throws: a failure is logged and the apply goes on. Only a sync's apply calls it, under [AppEnforcer]'s lock
 * and before the lock and the plan, so an app installed here is planned like any other.
 */
internal fun enableRequestedSystemApps(
    context: Context,
    dpm: DevicePolicyManager,
    admin: ComponentName,
    requested: List<String>,
    allowlist: List<String>?,
    parentChoice: Boolean,
) {
    val pm = context.packageManager
    val failed = mutableSetOf<String>()
    for (pkg in systemAppsToEnable(requested, allowlist, parentChoice) { systemAppState(pm, it) }) {
        val error = try {
            com.kidslauncher.mdm.ui.home.AppLoadHold.touch(pkg)
            dpm.enableSystemApp(admin, pkg)
            null
        } catch (e: Exception) {
            e.javaClass.simpleName
        }
        if (systemAppState(pm, pkg)?.installed == true) {
            Log.i(LOG_TAG, "Installed the allowlisted system app $pkg for this user")
        } else {
            failed += pkg
            Log.w(LOG_TAG, "The allowlisted system app $pkg stayed uninstalled for this user${error?.let { " ($it)" }.orEmpty()}")
        }
    }
    if (parentChoice) lastEnableFailed = failed
}

private fun systemAppState(pm: PackageManager, pkg: String): SystemAppState? = try {
    val flags = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())).flags
    SystemAppState(system = flags and ApplicationInfo.FLAG_SYSTEM != 0, installed = flags and ApplicationInfo.FLAG_INSTALLED != 0)
} catch (e: Exception) {
    // Not on the phone (`NameNotFoundException`), or PackageManager failed: left alone.
    null
}
