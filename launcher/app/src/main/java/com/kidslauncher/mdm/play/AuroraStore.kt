package com.kidslauncher.mdm.play

import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.UserManager
import android.util.Log
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.SelfUpdate
import com.kidslauncher.mdm.server.WindowRelock
import com.kidslauncher.mdm.server.currentPolicyDecision

private const val LOG_TAG = "AuroraStore"

/** Android's "Install unknown apps" app-op (`AppOpsManager.OPSTR_REQUEST_INSTALL_PACKAGES`, not public API). */
private const val OP_REQUEST_INSTALL_PACKAGES = "android:request_install_packages"

/** `PackageInstaller.ACTION_CONFIRM_INSTALL` (a system API): the action of a session's "pending user action" intent,
 * which the system package installer's `InstallStart` declares on 14-17. */
private const val ACTION_CONFIRM_INSTALL = "android.content.pm.action.CONFIRM_INSTALL"

/**
 * Design 150 rev 3: the Android side of Aurora Store as the update store - whether it is verified (§2.1), its install
 * op (the setup step `aurora`, §2.6), the package installer its window pins (§2.3), and the close that never waits for
 * a later apply (§2.4): every write reads first and writes only what is open, and an unreadable state is written.
 */
object AuroraStore {
    /** Aurora's signers, `null` when it isn't installed for this user or can't be read. */
    private fun signers(context: Context): Set<String>? = try {
        val info = context.packageManager.getPackageInfo(
            AURORA_STORE,
            PackageManager.PackageInfoFlags.of((PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.MATCH_UNINSTALLED_PACKAGES).toLong()),
        )
        if ((info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_INSTALLED == 0) null else SelfUpdate.signers(info.signingInfo)
    } catch (e: PackageManager.NameNotFoundException) {
        null
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read Aurora's signers: ${e.javaClass.simpleName}")
        null
    }

    /** §2.1: installed, signed with the catalog's pin, in [allowlist] (the policy's) less the relock's blocks. Off the
     * main thread where it can be (a package read and two prefs reads). */
    fun verified(context: Context, allowlist: List<String>? = currentPolicyDecision().policy?.allowlist): Boolean = try {
        val app = context.applicationContext
        updateStoreVerified(
            signers(app), WindowRelock.store(app).catalogPins()[AURORA_STORE], allowlist, WindowRelock.blockedPackages(app),
        )
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't verify Aurora: ${e.javaClass.simpleName}")
        false
    }

    /** The install check's trusted installers (design 150 §2.6): Play, Vibb, and Aurora while verified. */
    fun trustedInstallers(context: Context): Set<String> =
        setOf(PLAY_STORE, context.packageName) + setOfNotNull(AURORA_STORE.takeIf { verified(context) })

    /** Whether Aurora is installed (hidden or not) - the setup step's reading is absent otherwise. */
    fun installed(context: Context): Boolean = try {
        context.packageManager.getApplicationInfo(
            AURORA_STORE, PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()),
        ).flags and ApplicationInfo.FLAG_INSTALLED != 0
    } catch (e: Exception) {
        false
    }

    /** The setup step `aurora` (§2.6): Aurora's "Install unknown apps" switch is on - the op's raw mode `MODE_ALLOWED`
     * (DEFAULT is off for this op). `null` when unreadable. The raw read is deprecated in API 36 (every by-name variant
     * is), still fine on 34-36, as `AppAccessReader`. */
    @Suppress("DEPRECATION")
    fun installOpAllowed(context: Context): Boolean? = try {
        val uid = context.packageManager.getApplicationInfo(
            AURORA_STORE, PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()),
        ).uid
        context.getSystemService(AppOpsManager::class.java)
            ?.unsafeCheckOpRawNoThrow(OP_REQUEST_INSTALL_PACKAGES, uid, AURORA_STORE)
            ?.let { it == AppOpsManager.MODE_ALLOWED }
    } catch (e: Exception) {
        null
    }

    /** §2.3: the system package installer, pinned in the window - its confirmation (a first install; every update on
     * 17) is refused by lock task otherwise. Exactly one system package declaring it, never `android` (the
     * resolver); `null` otherwise - then nothing extra is pinned (code QA L3). */
    fun packageInstaller(context: Context): String? = try {
        onlyInstaller(
            context.packageManager.queryIntentActivities(
                Intent(ACTION_CONFIRM_INSTALL),
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong()),
            ).mapNotNull { it.activityInfo?.packageName },
        )
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't resolve the package installer: ${e.javaClass.simpleName}")
        null
    }

    /**
     * §2.4: closes what is open - both install restrictions on ([restrictions]: outside a pause), Aurora suspended
     * ([suspend]: the phone has an allowlist), and Aurora with the package installer out of lock task's list (code QA
     * M1: a list left by a reboot mid-window). Reads first and writes only what is open; a read that throws is
     * written. Never throws.
     */
    fun close(context: Context, dpm: DevicePolicyManager, admin: ComponentName, restrictions: Boolean, suspend: Boolean) {
        unpin(context, dpm, admin)
        if (restrictions) {
            val um = context.getSystemService(UserManager::class.java)
            for (restriction in listOf(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)) {
                val on = try {
                    um?.hasUserRestriction(restriction) == true
                } catch (e: Exception) {
                    false
                }
                if (!on) AppEnforcer.setRestriction(dpm, admin, restriction, true)
            }
        }
        if (suspend) {
            val suspended = try {
                context.packageManager.isPackageSuspended(AURORA_STORE)
            } catch (e: PackageManager.NameNotFoundException) {
                true // not installed: nothing to close
            } catch (e: Exception) {
                false
            }
            if (!suspended) {
                try {
                    val refused = dpm.setPackagesSuspended(admin, arrayOf(AURORA_STORE), true)
                    if (!refused.isNullOrEmpty()) Log.w(LOG_TAG, "Platform refused to suspend Aurora")
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Couldn't suspend Aurora: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** Aurora and the package installer leave lock task's list and the cached plan - only while Aurora is on the list
     * (they are pinned together, in the window only), so an installer some other rule pins is never touched.
     * LockTaskChrome stays the list's one writer; the installer is resolved only when Aurora is pinned. */
    private fun unpin(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        val pinned = try {
            dpm.getLockTaskPackages(admin)
        } catch (e: Exception) {
            null
        }
        // Unreadable: the drop reads it again under its monitor.
        if (pinned != null && AURORA_STORE !in pinned) return
        com.kidslauncher.mdm.lock.LockTaskChrome.dropPins(context, AURORA_STORE, setOfNotNull(AURORA_STORE, packageInstaller(context)))
    }

    /**
     * [close] from the phone's own state now (no apply needed): "Avslutt nå", every screen-on, and the first unlock
     * after a boot (code QA M1: a reboot mid-window leaves the lift, Aurora and its pins until then; the stored window
     * reads closed by the boot count). In a pause Aurora is still suspended and unpinned, the restrictions left to the
     * pause (code QA L1). A no-op when not device owner, before CE storage can be read ([ceReadable]: the caller
     * knows it is, as `Application.ensureUnlockedInit` does; else `isUserUnlocked`), or while the window is open.
     * Any thread; never throws.
     */
    fun closeNow(context: Context, ceReadable: Boolean = false) {
        try {
            val app = context.applicationContext
            val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isDeviceOwnerApp(app.packageName)) return
            // Before the first unlock the window's CE prefs can't be read - and Aurora, not direct-boot aware, can't run.
            if (!ceReadable && app.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
            val pause = OfflineOverride.isActive() || RestrictionsPause.isActive()
            if (!pause && PlayRuntime.auroraModeActive(app)) return
            close(
                app, dpm, ComponentName(app, MdmDeviceAdminReceiver::class.java),
                restrictions = !pause, suspend = currentPolicyDecision().policy?.allowlist != null,
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't close Aurora: ${e.javaClass.simpleName}")
        }
    }
}

/** Code QA L3: the package installer is the one system package declaring the confirmation, never `android` (whose
 * ResolverActivity a resolve can return); none or several -> `null` (nothing extra pinned). Pure. */
internal fun onlyInstaller(packages: List<String>): String? =
    packages.filter { it != "android" }.distinct().singleOrNull()
