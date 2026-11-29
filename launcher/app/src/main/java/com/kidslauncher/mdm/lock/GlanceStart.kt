package com.kidslauncher.mdm.lock

/*
 * Design 144 §7.5-§7.8, pure (`GlanceStartTest`): the one input every start of the glance asks ([glanceStartAllowed]),
 * the rule with usage access on ([frontLossStep], §7.1), the SOS gesture's window (§7.7) and the loop bound with its
 * ceiling ([LoopBound], §7.8).
 */

/** Design 144 §7.14: the reads run only with usage access, the parent's switch on ([com.kidslauncher.mdm.server.dto.LauncherUi.lockFrontReads])
 * and the glance as Android's face; else every rule runs as today (§7.12). */
fun frontReadsOn(switchOn: Boolean, usageAccess: Boolean?, face: Boolean): Boolean = switchOn && usageAccess == true && face

/** The gate's B-1: the switch as `ProcessStart` reads it - a sync's ([syncSeen]: [current] is the parent's, never
 * overwritten) or else the cached policy's ([cached]; `null` = no cached policy or no key: off, today's path). */
fun frontSwitchAtStart(syncSeen: Boolean, current: Boolean, cached: Boolean?): Boolean = if (syncSeen) current else cached == true

/**
 * §7.5: may the glance start now? [front] is the read's ([Front.NO_ACCESS]: today's own gate decides alone); [guards]:
 * a live call, the glance's own emergency flow, a ringing alarm, a VoIP ring or call; [androidLocked]: Android's
 * keyguard is locked. **Doubt never starts the glance** (the design QA's M4): an unsettled read means no start.
 * - Android locked: only over nothing, or over one of our own screens.
 * - Android open (the LOCKED edge from UNLOCKED): unless the front is a screen of the [emergency] set still up.
 */
fun glanceStartAllowed(front: Front, guards: Boolean, androidLocked: Boolean, emergency: Set<String>): Boolean = when {
    front.kind == FrontKind.NO_ACCESS -> true
    guards -> false
    front.kind == FrontKind.UNSETTLED -> false
    androidLocked -> front.kind == FrontKind.NOTHING || front.kind == FrontKind.OURS
    front.kind == FrontKind.COVER -> front.pkg !in emergency
    else -> true
}

/**
 * §7.5: the screen-off's lock-up with Android open decides from the front kept from our own callbacks ([kept], `null`:
 * unknown - today's lock-up, the follow-up read decides): it skips the start when that front is a screen of the
 * [emergency] set that hasn't stopped. A field read on main, so the lock-up stays first.
 */
fun lockUpSkipsForKept(kept: KeptFront?, emergency: Set<String>): Boolean = kept != null && !kept.ended && kept.pkg in emergency

/** §7.5's front kept in memory with Android open: the newest screen resumed over Home ([pkg], [cls]) and whether it
 * stopped while lit ([ended]). */
data class KeptFront(val pkg: String, val cls: String, val ended: Boolean)

/** §7.5: the kept front's reads run every [FRONT_POLL_MS] after Home or another of our screens paused with Android open,
 * this long at most; then the front is unknown. */
const val KEPT_FRONT_MAX_MS = 10_000L

/** The kept front from a read with Android open: a screen not ours newer than our own last one; `null` while our own
 * screen is still the newest. */
fun keptFrontOf(fold: FrontFold, ourPkg: String): KeptFront? {
    val n = fold.n ?: return null
    if (n.pkg == ourPkg) return null
    return KeptFront(n.pkg, n.cls, fold.ended)
}

/**
 * §7.5: after the lock-up with Android open, the follow-up read at the screen-off ([frontAtDark]) found [atDark]: the
 * glance steps aside (`moveTaskToBack`, while still dark, or at once if the screen came back on) when that front is a
 * screen of the [emergency] set; an unsettled read leaves the glance (today's lock-up).
 */
fun stepAsideAfterLockUp(atDark: Front, emergency: Set<String>): Boolean = atDark.kind == FrontKind.COVER && atDark.pkg in emergency

/** §7.6: the poll's pace while the glance is out of front with the screen on and Android locked (the owner,
 * 2026-11-29). */
const val FRONT_POLL_MS = 200L

/** QA L3: a read that lacks only the one more read with nothing new is taken again this soon (§8 R2's 0.2-0.3 s for a
 * blocked start), at most [QUICK_READS_MAX] times per loss. */
const val QUICK_READ_MS = 50L
const val QUICK_READS_MAX = 3

/** §7.4: a call's guard is read again this often (Telecom's `isInManagedCall`: a second SIM's call end has no push). */
const val CALL_GUARD_RECHECK_MS = 2_000L

/** §7.6: after each of our starts with the screen on, the glance must resume within this long, else the confirm's read. */
const val CONFIRM_MS = 1_000L

/** §7.7: a `NOTHING` read within the SOS gesture's window waits for its end plus this. */
const val SOS_WINDOW_TAIL_MS = 250L

/**
 * §7.7, the one timing rule with the access on: how long a `NOTHING` read waits - from now to [SOS_GESTURE_WINDOW_MS]
 * after the screen-on ([lastScreenOnAtMs], elapsed) plus [SOS_WINDOW_TAIL_MS] - when that screen-on isn't a power
 * change's wake ([powerWake]); `0` = no wait.
 */
fun sosWindowWaitMs(lastScreenOnAtMs: Long?, powerWake: Boolean, nowMs: Long): Long {
    if (lastScreenOnAtMs == null || powerWake) return 0L
    val since = nowMs - lastScreenOnAtMs
    if (since !in 0 until SOS_GESTURE_WINDOW_MS) return 0L
    return SOS_GESTURE_WINDOW_MS - since + SOS_WINDOW_TAIL_MS
}

/**
 * §7.1 with usage access on ([RefrontInputs.front] not [FrontKind.NO_ACCESS]), in its order:
 * 1. the screen off: nothing; Android open: leave or wait once (then the relock backstop) - unchanged;
 * 2. a call (ours or Telecom's): its guard for the whole call, read again every [CALL_GUARD_RECHECK_MS];
 * 3. the glance's own emergency flow, a ringing alarm, a VoIP ring or call: their guard - ending early on a settled,
 *    quiet read with nothing in front (§7.4);
 * 4. ours (the pad's ask, our own start, our screen): nothing, the poll going on;
 * 5. the front: nothing -> the glance (inside the loop bound, after the SOS window's wait); a cover or an unsettled read
 *    -> leave it, and look again at the next poll.
 */
fun frontLossStep(inputs: RefrontInputs): RefrontAction {
    val front = inputs.front
    val nothing = front.kind == FrontKind.NOTHING
    return when {
        !inputs.interactive -> RefrontAction.Stop
        inputs.android == AndroidLoss.OPEN -> RefrontAction.AndroidLeave
        inputs.android == AndroidLoss.WAIT -> RefrontAction.AndroidWait
        inputs.ourCall -> RefrontAction.Yield("call", CALL_GUARD_RECHECK_MS)
        inputs.telecomInCall -> RefrontAction.Yield("system_call", CALL_GUARD_RECHECK_MS)
        !nothing && inputs.emergencyFlow -> RefrontAction.Yield("emergency", FRONT_POLL_MS)
        !nothing && inputs.alarmRinging -> RefrontAction.Yield("alarm", FRONT_POLL_MS)
        !nothing && inputs.voipCall -> RefrontAction.Yield("voip", FRONT_POLL_MS)
        // Ours: nothing - but the poll goes on, so the cancelled ask's dialer is seen to stop (§7.9 row 14).
        inputs.androidOurs || front.kind == FrontKind.OURS -> RefrontAction.Yield("ours", FRONT_POLL_MS)
        front.kind == FrontKind.COVER -> RefrontAction.Yield("cover", FRONT_POLL_MS)
        !nothing -> RefrontAction.Yield("unsettled", FRONT_POLL_MS)
        !inputs.loopAllows -> RefrontAction.Stop
        inputs.sosWindowWaitMs > 0L -> RefrontAction.Yield("sos_window", inputs.sosWindowWaitMs)
        else -> RefrontAction.Refront(FRONT_POLL_MS, noUserAction = true, endedGuard = endedGuard(inputs))
    }
}

/** The guard a `NOTHING` read ended early (§7.4), so the glance's resume ends its yield as today's resume would. */
private fun endedGuard(inputs: RefrontInputs): String? = when {
    inputs.emergencyFlow -> "emergency"
    inputs.alarmRinging -> "alarm"
    inputs.voipCall -> "voip"
    else -> null
}

/** §7.8: a re-front after which the glance stays resumed less than this counts ... */
const val STABLE_MS = 2_000L

/** ... and after this many counted in a row no more, until the glance holds [STABLE_MS] again. */
const val LOOP_BOUND = 3

/** §7.8 (the design QA's M4): at most this many re-fronts per screen-on in all. */
const val SCREEN_ON_CEILING = 6

/** §7.8: the ceiling starts again once the glance has held the front this long (a dream on a charger is one screen-on
 * for hours). */
const val CEILING_HELD_MS = 5 * 60_000L

/**
 * §7.8's loop bound with its ceiling (the owner's Q10, 2026-11-29: yes). [inARow]: re-fronts after which the glance
 * didn't hold [STABLE_MS]; [total]: re-fronts this screen-on; [refrontAt]: the last re-front not judged yet; [resumedAt]:
 * the glance's current resume (`null` = not resumed). Elapsed ms. A new one at each screen-off and `USER_PRESENT`.
 */
data class LoopBound(
    val inARow: Int = 0,
    val total: Int = 0,
    val refrontAt: Long? = null,
    val resumedAt: Long? = null,
) {
    /** The rule may re-front now. */
    fun allows(): Boolean = inARow < LOOP_BOUND && total < SCREEN_ON_CEILING

    /** One of our re-fronts (or the confirm's retry) went out. */
    fun refronted(nowMs: Long): LoopBound = copy(total = total + 1, refrontAt = nowMs)

    fun resumed(nowMs: Long): LoopBound = copy(resumedAt = nowMs)

    /** The glance lost the front (or the confirm found it never came): the last re-front is judged by how long it held. */
    fun lost(nowMs: Long): LoopBound {
        val held = resumedAt?.let { nowMs - it }
        var next = copy(resumedAt = null)
        if (held != null && held >= CEILING_HELD_MS) next = next.copy(total = 0)
        next = when {
            held != null && held >= STABLE_MS -> next.copy(inARow = 0, refrontAt = null)
            refrontAt != null -> next.copy(inARow = inARow + 1, refrontAt = null)
            else -> next
        }
        return next
    }

    /** Which bound stops it, for the log (`null` = none). */
    fun reached(): String? = when {
        total >= SCREEN_ON_CEILING -> "ceiling reached"
        inARow >= LOOP_BOUND -> "loop bound"
        else -> null
    }
}

/** §7.11's VoIP rule (risk 8): with the access on and Android locked, the VoIP app's call screen is reopened at most once
 * per call per screen-on ([reopened]: this call's reopen this screen-on), and never again once a settled read said
 * nothing after it ([nothingAfter]). */
fun voipReopenAllowed(frontReads: Boolean, androidLocked: Boolean, reopened: Boolean, nothingAfter: Boolean): Boolean =
    !frontReads || !androidLocked || (!reopened && !nothingAfter)
