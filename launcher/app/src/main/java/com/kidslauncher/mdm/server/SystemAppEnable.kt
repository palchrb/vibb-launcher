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
 * Design 148 (B), from upstream 1d0061377: an allowlisted system app that is on the phone but not installed for this
 * user (an OEM setup wizard's skip, a `pm uninstall --user 0`, a QR setup without `LEAVE_ALL_SYSTEM_APPS_ENABLED`) is
 * installed for the user. Only the parent's accepted policy ([parentChoice]: a fresh or `Ok` cached one, never a
 * fallback) and its effective [allowlist] (the relock's blocked apps already out); never a package in [keepOff] - what
 * this pass hides (`plan.hide`) and what the server removes (`packagesToUninstall`, which would otherwise come back at
 * every apply). Each package once. [state]: `null` = not on the phone.
 */
fun systemAppsToEnable(
    allowlist: List<String>?,
    parentChoice: Boolean,
    keepOff: Set<String>,
    state: (String) -> SystemAppState?,
): List<String> {
    if (!parentChoice || allowlist == null) return emptyList()
    return allowlist.distinct().filter { it !in keepOff && state(it)?.let { s -> s.system && !s.installed } == true }
}

/** Packages an enable left uninstalled in this process: not asked again until the next start (code QA L2 - AOSP's
 * `enableSystemApp` may drop `installExistingPackage`'s result, so the call alone proves nothing). */
private val stayedOut: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

/**
 * [systemAppsToEnable]'s packages through `DevicePolicyManager.enableSystemApp` (API 21; AOSP installs the existing
 * package for the user), each read back and logged as it is. Never throws: a failure is logged and the apply goes on.
 * Under [AppEnforcer]'s lock, before its package loop, so the plan's suspension then holds for an app enabled here.
 */
internal fun enableAllowedSystemApps(
    context: Context,
    dpm: DevicePolicyManager,
    admin: ComponentName,
    allowlist: List<String>?,
    parentChoice: Boolean,
    keepOff: Set<String>,
) {
    val pm = context.packageManager
    for (pkg in systemAppsToEnable(allowlist, parentChoice, keepOff + stayedOut) { systemAppState(pm, it) }) {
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
            stayedOut += pkg
            Log.w(LOG_TAG, "The allowlisted system app $pkg stayed uninstalled for this user${error?.let { " ($it)" }.orEmpty()}: not asked again until a restart")
        }
    }
}

private fun systemAppState(pm: PackageManager, pkg: String): SystemAppState? = try {
    val flags = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())).flags
    SystemAppState(system = flags and ApplicationInfo.FLAG_SYSTEM != 0, installed = flags and ApplicationInfo.FLAG_INSTALLED != 0)
} catch (e: Exception) {
    // Not on the phone (`NameNotFoundException`), or PackageManager failed: left alone.
    null
}
