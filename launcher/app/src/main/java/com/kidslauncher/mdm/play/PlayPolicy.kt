package com.kidslauncher.mdm.play

import com.kidslauncher.mdm.server.WindowStart
import com.kidslauncher.mdm.server.effectiveAllowlist
import com.kidslauncher.mdm.server.sameSigner
import com.kidslauncher.mdm.server.timedWindowActive

/*
 * Play as an app source (handy step 7, design 07 §4 and the binding decisions after QA review).
 * Pure, no Android imports, unit-tested in PlayPolicyTest.
 *
 * - Play services and Google Services Framework are never suspended or hidden: other apps' FCM
 *   (Element X) runs in them - our own nudges don't use FCM since design 19.
 * - The Play Store is never hidden (other apps' FCM requires it installed) but SUSPENDED whenever
 *   apps are managed, except during the parent's install mode and the nightly update window.
 *   Suspension, not only kiosk, because Play opened with an explicit intent from inside an
 *   allowed app's task (rate-us buttons, ad SDKs) would otherwise give the kid the whole store
 *   (QA #1); a suspended package's activities don't start anywhere.
 * - None of them is ever pinned in kiosk - except the Play Store during install mode - or shown:
 *   the Play Store is never on Home except in install mode; in the drawer also while the override
 *   or the pause is open (design 28: they lift every app restriction, Play included, so the store
 *   must be reachable then). Never Play services or GSF.
 * - Anything Play installs is caught by the usual new-package path: hidden and suspended until
 *   the parent allowlists it.
 */

const val PLAY_STORE = "com.android.vending"
const val PLAY_SERVICES = "com.google.android.gms"
const val GOOGLE_SERVICES_FRAMEWORK = "com.google.android.gsf"

/**
 * Design 150 rev 3: Aurora Store (F-Droid), the update store - by name, whatever its key: never on Home or in the
 * drawer (a pause too), suspended whenever the phone has an allowlist except in its by-hand window (a pause and the
 * setup hold too: the owner's exception to the standing rule), never pinned outside that window, never in a group.
 */
const val AURORA_STORE = "com.aurora.store"

/** Design 150 §2.1: Aurora is the update store - installed ([signers] read; `null` when not installed or unreadable),
 * signed with the catalog's pin for it ([pin]), and in the allowlist less the relock's blocks (so not hidden). Anything
 * unreadable reads false. */
fun updateStoreVerified(signers: Set<String>?, pin: String?, allowlist: List<String>?, relockBlocked: Set<String>): Boolean =
    signers != null && pin != null && AURORA_STORE in effectiveAllowlist(allowlist, relockBlocked).orEmpty() &&
        sameSigner(setOf(pin), signers)

/** The store a parent's install window opens (design 150 §2.3: install mode's mechanism, one store at a time). */
enum class InstallStore(val packageName: String, val wire: String, val label: String) {
    PLAY(PLAY_STORE, "play", "Play"),
    AURORA(AURORA_STORE, "aurora", "Aurora"),
    ;

    companion object {
        /** A stored window's store; a missing or unknown one is none (no window). */
        fun of(wire: String?): InstallStore? = entries.firstOrNull { it.wire == wire }
    }
}

/** Never shown (except the store: install mode, and a window in the drawer), never pinned (outside
 * install mode), never hidden. */
val PLAY_CORE = setOf(PLAY_STORE, PLAY_SERVICES, GOOGLE_SERVICES_FRAMEWORK)

/** Never suspended or hidden, managed or not, locked or not: other apps' FCM (Element X). */
val PLAY_NEVER_RESTRICT = setOf(PLAY_SERVICES, GOOGLE_SERVICES_FRAMEWORK)

/**
 * The nightly window in which the Play Store is unsuspended so it can update apps, in local
 * minutes since midnight, `[startMinute, endMinute)`; `startMinute > endMinute` wraps past
 * midnight. Default 02:00-04:00.
 */
data class UpdateWindow(val startMinute: Int = 120, val endMinute: Int = 240) {
    fun contains(minuteOfDay: Int): Boolean = when {
        startMinute == endMinute -> false
        startMinute < endMinute -> minuteOfDay in startMinute until endMinute
        else -> minuteOfDay >= startMinute || minuteOfDay < endMinute
    }

    /** Minutes from [minuteOfDay] to the next start or end of the window (1..1440). */
    fun minutesToNextEdge(minuteOfDay: Int): Int {
        fun until(edge: Int) = ((edge - minuteOfDay) % 1440 + 1440) % 1440
        val candidates = listOf(until(startMinute), until(endMinute)).map { if (it == 0) 1440 else it }
        return candidates.min()
    }
}

val DEFAULT_UPDATE_WINDOW = UpdateWindow()

/**
 * The update window is in force: inside the window and the screen is off. Turning the screen on
 * ends it at once (the next re-check suspends Play again before the keyguard can be passed);
 * it resumes once the screen is off again, still inside the window.
 */
fun updateWindowActive(minuteOfDay: Int, screenInteractive: Boolean, window: UpdateWindow = DEFAULT_UPDATE_WINDOW): Boolean =
    !screenInteractive && window.contains(minuteOfDay)

/** What the plan does with the Play packages right now. */
data class PlayState(
    /** Install mode is on (and not cut short by a time-rule lock). */
    val installMode: Boolean = false,
    /** The nightly update window is in force. */
    val updateWindow: Boolean = false,
    /** Design 150 §2.3: Aurora's by-hand window is open (not cut short by a lock, a pause or Aurora unverified). */
    val auroraMode: Boolean = false,
) {
    /** Changes of this key make a re-check re-apply the plan (like the time-rule lock key). */
    fun key(): String = "install=$installMode;window=$updateWindow;aurora=$auroraMode"
}

/**
 * Whether the Play Store must be suspended: whenever apps are managed ([appsManaged] - an
 * allowlist and no override; the override and pause lift it like every app restriction), except
 * in install mode (not while a time rule locks the phone: install mode is refused then, and a lock
 * that begins cuts it short) or the update window (also during bedtime - the screen is off).
 */
fun playStoreSuspended(appsManaged: Boolean, locked: Boolean, play: PlayState): Boolean {
    if (!appsManaged) return false
    if (play.updateWindow) return false
    if (play.installMode && !locked) return false
    return true
}

/** Whether the Play Store may be listed (design 28): in install mode, or while a parent-PIN
 * window (the override or the pause) is open - in the drawer only, see [playPackageOnHome]. */
fun playStoreListable(installMode: Boolean, windowOpen: Boolean): Boolean = installMode || windowOpen

/** Whether [packageName] may be shown on Home and in the drawer: never for [PLAY_CORE], except
 * the Play Store while it may be listed ([installModeActive] now means [playStoreListable]:
 * install mode or a window - the name is kept for the pinned tests, design 28 QA L6). Never Aurora (design 150 §2.2):
 * its by-hand window opens it itself. */
fun playPackageLaunchable(packageName: String, installModeActive: Boolean): Boolean =
    packageName != AURORA_STORE && (packageName !in PLAY_CORE || (packageName == PLAY_STORE && installModeActive))

/** Whether [packageName] may be on Home's grid on top of the drawer's filter: the Play Store only
 * in install mode, so in a window it is in the drawer only (design 28 QA L8). */
fun playPackageOnHome(packageName: String?, installMode: Boolean): Boolean =
    packageName != PLAY_STORE || installMode

// ---------------------------------------------------------------------------------------------
// Install mode: the parent opens Play for a bounded time with the override PIN.
// ---------------------------------------------------------------------------------------------

/** How long one install mode lasts. "End now" or a reboot ends it sooner. */
const val INSTALL_MODE_DURATION_MS = 15 * 60 * 1000L

/** Same clocks as the pause: wall clock, elapsed realtime and the boot count must all agree, so
 * neither a clock change nor a reboot can stretch it. */
fun installModeActive(start: WindowStart?, nowWallMs: Long, nowElapsedMs: Long, nowBootCount: Int): Boolean =
    start != null && timedWindowActive(start, nowWallMs, nowElapsedMs, nowBootCount, INSTALL_MODE_DURATION_MS)

enum class InstallModeStart {
    OK,

    /** The phone isn't managed (no allowlist, or an override/pause is on): Play isn't suspended,
     * nothing to open. */
    NOT_NEEDED,

    /** No override PIN on the server - install mode needs one. */
    NO_PIN,

    /** Too many wrong PINs; the shared lockout is running. */
    LOCKED_OUT,

    /** A time rule or the used-up budget locks the phone (QA #3: refused). */
    TIME_LOCKED,

    /** The store isn't there: the Play Store not installed (or disabled), Aurora not verified (design 150 §2.1). */
    NO_STORE,

    /** The other store's window is open (design 150 §2.3: one at a time). */
    OTHER_OPEN,
}

fun canStartInstallMode(
    appsManaged: Boolean,
    pinConfigured: Boolean,
    pinLockedOut: Boolean,
    timeLocked: Boolean,
    storeReady: Boolean,
    otherOpen: Boolean = false,
): InstallModeStart = when {
    !storeReady -> InstallModeStart.NO_STORE
    otherOpen -> InstallModeStart.OTHER_OPEN
    !appsManaged -> InstallModeStart.NOT_NEEDED
    !pinConfigured -> InstallModeStart.NO_PIN
    pinLockedOut -> InstallModeStart.LOCKED_OUT
    timeLocked -> InstallModeStart.TIME_LOCKED
    else -> InstallModeStart.OK
}

// ---------------------------------------------------------------------------------------------
// Links into Play and one source per package
// ---------------------------------------------------------------------------------------------

/** `market://...` and `https://play.google.com/store/...` - the links our blocker answers
 * (persistent preferred activity, never lifted - QA #2). */
fun isPlayLink(scheme: String?, host: String?, path: String?): Boolean = when (scheme?.lowercase()) {
    "market" -> true
    "http", "https" -> host?.lowercase() == "play.google.com" && (path ?: "").startsWith("/store")
    else -> false
}

/** A catalog update for a package Play installed is skipped: other signature, and Android 14's
 * update ownership gives the package to Play. Switching source means uninstalling first. */
fun catalogUpdateBlockedByPlay(installedFrom: String?): Boolean = installedFrom == PLAY_STORE
