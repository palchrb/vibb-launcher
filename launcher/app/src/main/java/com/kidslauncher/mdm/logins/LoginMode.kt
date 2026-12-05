package com.kidslauncher.mdm.logins

import kotlinx.serialization.Serializable

/*
 * Design 156 §5: the login mode - Chrome out for the parent's grant, beside the link window's record ([WindowRecord]),
 * pure and JVM-tested (`LoginBrowserTest` over `login_rules.json`'s `mode` rows). The glue is [LoginWindow]'s mode half.
 */

/** D3: a mode never lasts longer than this, whatever a grant says (a belt over the server's 10 minutes). */
const val LOGIN_MODE_MAX_MS = 60 * 60_000L

/** The mode's record (D1): the grant it opened, its opening, its end on the elapsed clock (one instant, D3), and the
 * boot and main process it belongs to - another one's record is `stale`. */
@Serializable
data class ModeRecord(
    val grant: Long,
    val openedElapsed: Long,
    val openedMs: Long,
    val endsElapsed: Long,
    val boot: Int,
    val process: String,
)

/**
 * D3: the mode's end on the elapsed clock for [grant] opened at [nowElapsed] - its minutes, cut to what is left before
 * `until_ms` on the trusted clock ([trustedNowMs]; `null`: no trusted time, the minutes alone), never past
 * [LOGIN_MODE_MAX_MS]. `null` for a grant past its `until_ms` (a late delivery gets what is left; none, nothing).
 */
fun modeEndsElapsed(grant: ModeGrant, nowElapsed: Long, trustedNowMs: Long?): Long? {
    val minutesMs = grant.minutes.coerceAtLeast(0) * 60_000L
    val left = trustedNowMs?.let { grant.untilMs - it }
    val span = minOf(minutesMs, left ?: minutesMs, LOGIN_MODE_MAX_MS)
    return if (span > 0) nowElapsed + span else null
}

/** What a step does with the mode. */
sealed interface ModeStep {
    data object None : ModeStep

    /** Open [record] (the spent record written first, then Chrome unhidden). */
    data class Open(val record: ModeRecord) : ModeStep

    /** A newer grant over an open mode: [record]'s new end and grant, no unhide. */
    data class Extend(val record: ModeRecord) : ModeStep

    /** End the mode: [end] is `timeout`, `revoked`, `rule`, `tightened` or `stale`. */
    data class End(val end: String) : ModeStep
}

/** The checks that need no policy (the mode's tick, its alarm, the screen-on, the process start): another boot or main
 * process `stale`, the end reached `timeout`; else `null`. */
fun loginModeCheck(record: ModeRecord, nowElapsed: Long, boot: Int, process: String): String? = when {
    record.boot != boot || record.process != process -> "stale"
    nowElapsed >= record.endsElapsed || nowElapsed < record.openedElapsed -> "timeout"
    else -> null
}

/**
 * §5, from the apply (after its link window's step): with [record] open - [loginModeCheck]'s end, then [ruleEnds]
 * (`loginWindowRuleEnds`: a time rule, the role off or not ready, the gate off, Play's update window, a pause's or the
 * override's start or end) `rule`, then no grant in the policy `revoked`, then a newer grant (neither the record's nor
 * [spentGrant]) an [ModeStep.Extend] from now (one past its time `revoked`). With none open: a grant that isn't the
 * spent one opens while [allowed] (D9: the apply's level conditions - a grant waits while they don't hold) and its time
 * isn't past.
 */
fun loginModeStep(
    record: ModeRecord?,
    grant: ModeGrant?,
    spentGrant: Long?,
    allowed: Boolean,
    ruleEnds: Boolean,
    nowElapsed: Long,
    nowMs: Long,
    trustedNowMs: Long?,
    boot: Int,
    process: String,
): ModeStep {
    if (record != null) {
        loginModeCheck(record, nowElapsed, boot, process)?.let { return ModeStep.End(it) }
        if (ruleEnds) return ModeStep.End("rule")
        if (grant == null) return ModeStep.End("revoked")
        // Code QA nit: the server's ids only grow - a grant at or below the spent one is never newer.
        if (grant.grant != record.grant && (spentGrant == null || grant.grant > spentGrant)) {
            val ends = modeEndsElapsed(grant, nowElapsed, trustedNowMs) ?: return ModeStep.End("revoked")
            return ModeStep.Extend(record.copy(grant = grant.grant, endsElapsed = ends))
        }
        return ModeStep.None
    }
    if (grant == null || (spentGrant != null && grant.grant <= spentGrant) || !allowed) return ModeStep.None
    val ends = modeEndsElapsed(grant, nowElapsed, trustedNowMs) ?: return ModeStep.None
    return ModeStep.Open(ModeRecord(grant.grant, nowElapsed, nowMs, ends, boot, process))
}

/** D9: the apply's level conditions for opening a grant - no time-rule lock, the role ready, the gate on, not Play's
 * update window, no pause or override, Vibb One holding Android's browser role. */
fun loginModeAllowed(
    scheduleLocked: Boolean,
    roleReady: Boolean,
    gateOn: Boolean,
    updateWindow: Boolean,
    overrideActive: Boolean,
    roleHeld: Boolean,
): Boolean = !scheduleLocked && roleReady && gateOn && !updateWindow && !overrideActive && roleHeld

/** D1: Chrome is hidden at a record's end only while the other record isn't open; the stub comes back only then. */
fun chromeHiddenAtEnd(otherOpen: Boolean, lifted: Boolean): Boolean = !otherOpen && !lifted

/**
 * Design 156 §15, leftover (a): at the main process's start - before the first unlock too, where the records in
 * credential-encrypted storage can't be read - Chrome is hidden when the device-protected marker names a process other
 * than this one ([owner], "boot:pid:start"): every record is its own process's, so a window or mode an earlier process
 * or boot let Chrome out for is over. [marker] `null`: none (Chrome never let out, or put back since); [unreadable]
 * hides too (fail closed). [lifted]: a pause or the override has every app out (unreadable early in a start, before the unlock
 * or before the preferences load: hidden).
 */
fun chromeHiddenAtStart(marker: String?, unreadable: Boolean, owner: String, lifted: Boolean): Boolean = when {
    lifted -> false
    unreadable -> true
    marker == null -> false
    else -> marker != owner
}

/** D13: the kiosk pins Play services for the mode's minutes only - the mode open, the kiosk's app block on (without it
 * the sheet starts in the caller's task, which lock task allows), no time-rule lock. */
fun loginModePlayServicesPin(modeOpen: Boolean, blockActivityStart: Boolean, locked: Boolean): Boolean =
    modeOpen && blockActivityStart && !locked
