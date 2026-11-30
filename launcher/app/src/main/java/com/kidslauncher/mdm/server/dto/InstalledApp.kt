package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** One entry in a status report's self-reported app list - lets the admin site's unified Apps
 * list show real installed apps instead of asking a parent to type package names.
 * [preinstalled] mirrors `ApplicationInfo.FLAG_SYSTEM` (already checked in
 * [com.kidslauncher.mdm.server.controllablePackages], just not previously reported anywhere) -
 * it's what lets the admin UI tell "can be suspended but never actually uninstalled" apps apart
 * from ones it pushed itself. */
@Serializable
data class InstalledApp(
    val packageName: String,
    val label: String,
    val preinstalled: Boolean,
    /** `InstallSourceInfo.installingPackageName` (`com.android.vending` = Play) - the server keeps
     * one source per package (handy step 7): a Play-installed app isn't also pushed from the
     * catalog. `null` if unknown. */
    val installer: String? = null,
    /** `PackageInfo.longVersionCode` (2026-10-25, PLAN "Installed versionCode per catalog app in the status report"):
     * the server's "<app> updated on <phone>" for every catalog app. `null` (left out) if unreadable. */
    val versionCode: Long? = null,
    /** `PackageInfo.versionName`, trimmed and cut to [INSTALLED_VERSION_NAME_MAX] characters ([installedVersionName]);
     * `null` (left out) when there is none. */
    val versionName: String? = null,
    /** The app's grant keys and special accesses (design 68 §3.3, design 127 §3.2,
     * [com.kidslauncher.mdm.server.appAccessReport]): only the keys it declares - `camera`, `location`, `microphone`,
     * `contacts` (`requested` | `admin_denied` | `refused`, only for the denial's targets) and each of
     * `manage_media`, `exact_alarm`, `write_settings`, `usage_access`, `full_screen` (`granted` | `denied` |
     * `unknown`). `null` (left out) when there is nothing to say. */
    val access: Map<String, String>? = null,
    /** Design 87: the SHA-256 (64 lowercase hex) of the app's logo as the phone draws it, a [APP_LOGO_SIZE_PX] px
     * PNG; the server asks for the file in the report's answer ([WantedLogos]). `null` (left out) when there is
     * nothing to say this time - never "no logo". */
    val logo: String? = null,
    /** Design 87b: the SHA-256 of the tile the phone draws for the app's Automatic look ("Vibb style"), a
     * [APP_LOGO_SIZE_PX] px PNG uploaded as a logo is; [logo]'s own hash for an app without a monochrome layer (its
     * Automatic is the logo). Only beside [logo]; `null` (left out) otherwise. */
    val autoTile: String? = null,
    /** `true` for an installed music app this build would trust by name
     * ([com.kidslauncher.mdm.music.trustedMusicNames]) but that another key signed
     * ([com.kidslauncher.mdm.music.MusicTrust.signerMatches]): the phone refuses it (no bridge, no grants), and the PWA
     * says so. `null` (left out) otherwise. */
    val otherSigner: Boolean? = null,
    /** Design 149 §3: `true` when the package lacks `FLAG_INSTALLED` for this user (a system app an OEM's setup or a
     * `pm uninstall --user 0` left out; a hidden app keeps the flag). `null` (left out) otherwise ([withInstallState]). */
    val notInstalled: Boolean? = null,
    /** Design 149 §3: `true` only beside [notInstalled], when the latest sync's try asked Android to install it and it
     * stayed out ([com.kidslauncher.mdm.server.lastEnableFailed]). `null` (left out) otherwise. */
    val enableFailed: Boolean? = null,
)

/** This entry with design 149's two keys: [InstalledApp.notInstalled] when not [installed] for this user, and
 * [InstalledApp.enableFailed] only beside it when the latest sync's try [failed]; each left out when false. */
fun InstalledApp.withInstallState(installed: Boolean, failed: Boolean): InstalledApp = copy(
    notInstalled = true.takeIf { !installed },
    enableFailed = true.takeIf { !installed && failed },
)

/**
 * [InstalledApp.otherSigner] for [packageName]: `true` only for one of [trusted] (this build's music names) that is
 * [installed] for this user and whose signer [signerMatches] says differs (`false`); `null` (unknown, the package not
 * there) and a match say nothing. A left-over of another user or an uninstalled-but-kept package is never flagged.
 */
fun otherSignerOf(
    packageName: String,
    installed: Boolean,
    trusted: Collection<String>,
    signerMatches: (String) -> Boolean?,
): Boolean? = (installed && packageName in trusted && signerMatches(packageName) == false).takeIf { it }

/** The longest versionName a report carries (the server clips to the same). */
const val INSTALLED_VERSION_NAME_MAX = 60

/** [raw] (`PackageInfo.versionName`) as the report carries it: trimmed, at most [INSTALLED_VERSION_NAME_MAX] code
 * points (never half a surrogate pair), `null` for none or blank. */
fun installedVersionName(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    if (trimmed.codePointCount(0, trimmed.length) <= INSTALLED_VERSION_NAME_MAX) return trimmed
    return trimmed.substring(0, trimmed.offsetByCodePoints(0, INSTALLED_VERSION_NAME_MAX))
}
