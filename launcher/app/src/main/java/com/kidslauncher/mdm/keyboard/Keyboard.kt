package com.kidslauncher.mdm.keyboard

import com.kidslauncher.mdm.server.sameSigner

/*
 * Design 154 (rev 3): HeliBoard made the phone's keyboard - the pure rules. No Android imports; `KeyboardTest` runs
 * them. The reads and the writes are KeyboardRuntime's; the plan's part is EnforcementPlan's `keyboard` input.
 */

/** HeliBoard (F-Droid), the keyboard Vibb makes the phone's. */
const val HELIBOARD = "helium314.keyboard"

/** Google's keyboard and AOSP's - the phone's own keyboards, in the fallback's order (§3.2, §3.3: a known list, QA M1). */
const val GBOARD = "com.google.android.inputmethod.latin"
const val AOSP_KEYBOARD = "com.android.inputmethod.latin"
val KNOWN_KEYBOARDS = listOf(GBOARD, AOSP_KEYBOARD)

/** Speech Services by Google: Google Voice Typing (a second enabled keyboard on Google images) and the TTS engine
 * TalkBack speaks with (rev 3, §3.3). Never a fallback. */
const val VOICE_TYPING = "com.google.android.tts"

/** Android Accessibility Suite (TalkBack): never hidden - not on the list, and it declares services (M1). */
const val TALKBACK = "com.google.android.marvin.talkback"

const val INTERNET_PERMISSION = "android.permission.INTERNET"

/** Why the `keyboard` step is missing (the report's `keyboard_why`, §3.7) - the server's `KEYBOARD_WHY`. */
enum class KeyboardWhy(val wire: String) { OFF("off"), REFUSED("refused"), NETWORK("network"), SIGNER("signer") }

/** Why HeliBoard isn't verified (§3.1). */
enum class NotVerified { UNMANAGED, NOT_INSTALLED, NOT_ALLOWED, SIGNER, NETWORK, NOT_IME }

/** §3.1: one read of HeliBoard - verified (with its IME id), not verified (why), or unknown. */
sealed interface KeyboardState {
    data class Verified(val imeId: String) : KeyboardState
    data class NotVerifiedState(val why: NotVerified) : KeyboardState
    data object Unknown : KeyboardState
}

/** The last decision (the device-protected `keyboard` prefs): verified or not, for the install it was made for
 * (`firstInstallTime`). */
data class LastDecision(val verified: Boolean, val imeId: String?, val installTime: Long)

/** What one read of the package found; `null` where the read threw. [installed] `false`: not installed for this user
 * (`FLAG_INSTALLED` off, or `NameNotFoundException`). */
data class HeliBoardFacts(
    val installed: Boolean?,
    val midUpdate: Boolean = false,
    val signers: Set<String>?,
    val requested: Collection<String>?,
    val imeId: String?,
    val installTime: Long?,
    /** The IME read threw (code QA L1): unknown, never "declares no IME". */
    val imeReadFailed: Boolean = false,
)

/**
 * §3.1: verified when apps are managed ([allowlist] - the effective one, less the relock's blocks - not `null`), HeliBoard
 * is installed for this user, signed with the catalog's [pin], in the allowlist, requests no INTERNET and declares an IME.
 * A definite other answer is not verified (a missing pin reads as another signer: HeliBoard not from the catalog); a throw
 * or an update in flight is unknown. The signer comes before the allowlist (code QA L2): a HeliBoard under another key is
 * relock-blocked out of the effective allowlist, and must still read `signer`, not "not allowed".
 */
fun keyboardState(facts: HeliBoardFacts, pin: String?, allowlist: Collection<String>?): KeyboardState {
    if (allowlist == null) return KeyboardState.NotVerifiedState(NotVerified.UNMANAGED)
    if (facts.midUpdate) return KeyboardState.Unknown
    val installed = facts.installed ?: return KeyboardState.Unknown
    if (!installed) return KeyboardState.NotVerifiedState(NotVerified.NOT_INSTALLED)
    if (pin == null) return KeyboardState.NotVerifiedState(NotVerified.SIGNER)
    val signers = facts.signers ?: return KeyboardState.Unknown
    if (!sameSigner(setOf(pin), signers)) return KeyboardState.NotVerifiedState(NotVerified.SIGNER)
    if (HELIBOARD !in allowlist) return KeyboardState.NotVerifiedState(NotVerified.NOT_ALLOWED)
    val requested = facts.requested ?: return KeyboardState.Unknown
    if (INTERNET_PERMISSION in requested) return KeyboardState.NotVerifiedState(NotVerified.NETWORK)
    if (facts.imeId == null && facts.imeReadFailed) return KeyboardState.Unknown
    val id = facts.imeId ?: return KeyboardState.NotVerifiedState(NotVerified.NOT_IME)
    return KeyboardState.Verified(id)
}

/** §3.1 (QA L6): an unknown read keeps [last] when it was made for this install (or the install time can't be read);
 * otherwise it stays unknown, which every caller treats as not verified, and the reading is `null`. */
fun resolveUnknown(state: KeyboardState, last: LastDecision?, installTime: Long?): KeyboardState {
    if (state != KeyboardState.Unknown || last == null) return state
    if (installTime != null && installTime != last.installTime) return state
    return if (last.verified && last.imeId != null) KeyboardState.Verified(last.imeId) else KeyboardState.NotVerifiedState(NotVerified.NOT_ALLOWED)
}

/**
 * §3.3: the keyboards Vibb hides while HeliBoard is verified, apps are managed and no window is open. [installed]: which
 * of [KNOWN_KEYBOARDS] and [VOICE_TYPING] are installed for this user (hidden ones too). M1, literally: a known keyboard
 * that itself declares an accessibility service ([declaresAccessibility]) is never hidden, nor one the parent allowed,
 * nor ours. Voice Typing has its own rule instead of M1 (rev 3): hidden only while no accessibility service is enabled
 * ([accessibilityEnabled] `false`; unreadable `null` keeps it), whatever it declares - and never when allowlisted.
 * Nothing else is ever in it (TalkBack's package, an unknown IME).
 */
fun keyboardHideSet(
    installed: Set<String>,
    declaresAccessibility: Set<String>,
    allowlist: Collection<String>,
    ownPackage: String,
    accessibilityEnabled: Boolean?,
): Set<String> {
    val keyboards = KNOWN_KEYBOARDS.filterTo(mutableSetOf()) {
        it in installed && it !in declaresAccessibility && it !in allowlist && it != ownPackage
    }
    if (VOICE_TYPING in installed && VOICE_TYPING !in allowlist && accessibilityEnabled == false) keyboards += VOICE_TYPING
    return keyboards
}

/** What the keyboard pass does before the plan, in this order (§3.2, M4): unhide, then write. */
data class KeyboardPass(
    /** Unhide (and unsuspend) these first - the hidden keyboards, before the fallback write. */
    val unhide: Set<String> = emptySet(),
    /** Write HeliBoard's id as the default. */
    val writeHeliBoard: String? = null,
    /** Write the phone's own keyboard (the first installed of [KNOWN_KEYBOARDS]) as the default, by name. */
    val writeFallback: Boolean = false,
    /** Remember this install as written in a window ([keyboardPass]'s once-per-install rule). */
    val rememberInstall: Long? = null,
)

/** Play services, whose autofill keyboard Android may make the default when HeliBoard goes (step 0, the Jelly). */
const val PLAY_SERVICES_IME_PACKAGE = "com.google.android.gms"

/**
 * Code QA H1: the default is where Android put it after HeliBoard went (uninstalled, cleared, killed): unset, Voice
 * Typing (listening), Play services' autofill keyboard, or a package no longer installed ([defaultInstalled] `false`).
 */
fun defaultMovedByAndroid(defaultPackage: String?, defaultInstalled: Boolean?): Boolean =
    defaultPackage == null || defaultPackage == VOICE_TYPING || defaultPackage == PLAY_SERVICES_IME_PACKAGE ||
        defaultInstalled == false

/**
 * §3.2: the pass. [defaultPackage] is `DEFAULT_INPUT_METHOD`'s package now ([defaultInstalled]: whether it is installed);
 * [hidden] the hide-set candidates hidden now; [writtenInstall] the install a window's write was made for; [installTime]
 * HeliBoard's now; [wasVerified] the last decision before this read was verified.
 * - Unmanaged: nothing.
 * - Verified outside a window: HeliBoard written when the default differs.
 * - Verified in a window: written once per install (so a first install in the setup hold switches, and a parent who
 *   picks another keyboard in a pause keeps it).
 * - Not verified while HeliBoard is the default: the hidden keyboards unhidden, then the phone's own keyboard written
 *   by name (step 0's P5: Android would make Voice Typing the default and keep it). Likewise (code QA H1) when Android
 *   already moved the default away ([defaultMovedByAndroid]) after a HeliBoard Vibb had made the keyboard
 *   ([wasVerified], or a keyboard still hidden for it). Unknown (no last decision): nothing.
 */
fun keyboardPass(
    state: KeyboardState,
    managed: Boolean,
    windowOpen: Boolean,
    defaultId: String?,
    defaultPackage: String?,
    hidden: Set<String>,
    writtenInstall: Long?,
    installTime: Long?,
    defaultInstalled: Boolean? = true,
    wasVerified: Boolean = false,
): KeyboardPass {
    if (!managed) return KeyboardPass()
    return when (state) {
        is KeyboardState.Verified -> when {
            !windowOpen -> KeyboardPass(writeHeliBoard = state.imeId.takeIf { defaultId != it })
            installTime != null && writtenInstall == installTime -> KeyboardPass()
            else -> KeyboardPass(writeHeliBoard = state.imeId.takeIf { defaultId != it }, rememberInstall = installTime)
        }
        is KeyboardState.NotVerifiedState -> {
            val ours = defaultPackage == HELIBOARD ||
                (defaultMovedByAndroid(defaultPackage, defaultInstalled) && (wasVerified || hidden.isNotEmpty()))
            if (ours) KeyboardPass(unhide = hidden, writeFallback = true) else KeyboardPass()
        }
        // L6: an unknown read with no last decision for this install acts on nothing - no flap.
        KeyboardState.Unknown -> KeyboardPass()
    }
}

/** What [runKeyboardPass] does on the phone - Android in `KeyboardRuntime`, a recording fake in `KeyboardTest`. */
interface KeyboardOps {
    /** Unhide and unsuspend [pkg]. */
    fun unhide(pkg: String)

    /** The first installed of [KNOWN_KEYBOARDS]' IME id, read after the unhide; `null` without one. */
    fun fallbackId(): String?

    /** Wait (bounded) until Android's IME list has [id] - right after an unhide it may not yet (code QA L6). */
    fun awaitIme(id: String)

    /** Write [id] as the default; whether it reads back. */
    fun write(id: String, why: String): Boolean
}

/**
 * §3.2 (M4): [pass] in its order - every unhide, then HeliBoard's write, or the fallback's (its id read after the
 * unhide, Android's list awaited). Returns the fallback written, if one was (the plan keeps it, code QA L5).
 */
fun runKeyboardPass(pass: KeyboardPass, ops: KeyboardOps, windowOpen: Boolean): String? {
    for (pkg in pass.unhide) ops.unhide(pkg)
    pass.writeHeliBoard?.let { ops.write(it, if (windowOpen) "first install in a window" else "verified") }
    if (!pass.writeFallback) return null
    val fallback = ops.fallbackId() ?: return null
    ops.awaitIme(fallback)
    return fallback.takeIf { ops.write(it, "HeliBoard not verified") }
}

/** Code QA H1: the catalog's uninstall of HeliBoard waits until after the apply, so the pass writes the fallback while
 * HeliBoard is still the default (and Android never picks Voice Typing first). */
fun uninstallAfterApply(pkg: String): Boolean = pkg == HELIBOARD

/**
 * §3.7: the report's `keyboard` and `keyboard_why` (`null`, `null` when unreadable or not to be read).
 * - Verified: done when HeliBoard is the default and switched on; the default but not on: `off`; another default in a
 *   window: done (the parent's choice, L5); another default outside one: `refused` (the write refused, or something
 *   moving it faster than the observer's budget).
 * - Not verified: `network` and `signer` name it; any other reason has no reading (the step doesn't apply, or the
 *   package declares no IME).
 */
fun keyboardReading(state: KeyboardState, windowOpen: Boolean, defaultId: String?, enabledIds: Set<String>?): Pair<Boolean?, KeyboardWhy?> =
    when (state) {
        is KeyboardState.Verified -> when {
            defaultId == state.imeId -> when (enabledIds) {
                null -> null to null
                else -> if (state.imeId in enabledIds) true to null else false to KeyboardWhy.OFF
            }
            windowOpen -> true to null
            else -> false to KeyboardWhy.REFUSED
        }
        is KeyboardState.NotVerifiedState -> when (state.why) {
            NotVerified.NETWORK -> false to KeyboardWhy.NETWORK
            NotVerified.SIGNER -> false to KeyboardWhy.SIGNER
            else -> null to null
        }
        KeyboardState.Unknown -> null to null
    }

/** §3.6: the phone's languages (BCP 47 tags) have Norwegian (`nb` or `no`) and English. */
fun languagesDone(tags: List<String>): Boolean {
    val languages = tags.map { it.substringBefore('-').substringBefore('_').lowercase() }
    return languages.any { it == "nb" || it == "no" } && languages.any { it == "en" }
}

/** §3.2b: the observer writes at most [OBSERVER_MAX_WRITES] in any [OBSERVER_WINDOW_MS]. */
const val OBSERVER_MAX_WRITES = 5
const val OBSERVER_WINDOW_MS = 60_000L

/** §3.2b: whether one more write fits the budget, given the earlier writes' times ([history], elapsed ms). */
fun observerWriteAllowed(history: List<Long>, nowMs: Long): Boolean =
    history.count { nowMs - it in 0 until OBSERVER_WINDOW_MS } < OBSERVER_MAX_WRITES

/** One dictionary the server streams through (`contracts/core/keyboard_dictionary.json`, `KeyboardDictionaryContractTest`). */
data class KeyboardDictionaryEntry(val lang: String, val sha256: String, val size: Long)

/** §3.5: the Norwegian bokmål dictionary (Helium314/aosp-dictionaries' `main_nb__experimental.dict`). */
val KEYBOARD_DICTIONARY_NB = KeyboardDictionaryEntry(
    "nb", "144907462cf2a4c0d3b7c6e2aa67687a448a3f665ca449072ec433e85ff1b745", 7_582_271L,
)

/** §3.5's retries: after 5 s, 15 s and 45 s ([attempt] 1-3; a 503's [retryAfterSec] when longer, at most 60 s); `null`
 * once they are spent. */
fun dictionaryRetryDelayMs(attempt: Int, retryAfterSec: Long?): Long? {
    val base = when (attempt) {
        1 -> 5_000L
        2 -> 15_000L
        3 -> 45_000L
        else -> return null
    }
    val asked = retryAfterSec?.takeIf { it > 0 }?.let { minOf(it * 1000, 60_000L) } ?: 0L
    return maxOf(base, asked)
}
