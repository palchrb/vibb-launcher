package com.kidslauncher.mdm.lock

/*
 * When the lock screen comes back to the front, and the crash guard (design §2, QA 10 #2/#11/#14).
 * Pure, tested in RefrontPolicyTest.
 */

/** What is going on when the lock screen isn't in front while LOCKED. */
data class RefrontInputs(
    val locked: Boolean,
    /** PinLockActivity is resumed (in front). */
    val lockResumed: Boolean,
    /** `PowerManager.isInteractive`: with the screen off nothing is re-fronted - screen-on does it. */
    val interactive: Boolean,
    /** One of our calls exists (our in-call screen is the call UI). */
    val ourCall: Boolean,
    /** The system dialer shows a call (emergency calls): Telecom's `isInManagedCall` - never a
     * self-managed app's call ([managedCallActive], design 17 QA #7). */
    val telecomInCall: Boolean,
    /** "Emergency call" was tapped on the lock less than [EMERGENCY_FLOW_MS] ago: the
     * emergency dialer / Telecom confirmation is in front. */
    val emergencyFlow: Boolean,
    /** A clock app's alarm is probably ringing ([alarmRingingNow]). */
    val alarmRinging: Boolean,
    /** An allowed app's VoIP call rings or is on ([VoipPhase] not NONE, design 17): its ring or
     * call screen may be in front. */
    val voipCall: Boolean = false,
    /** Probably Emergency SOS (five power presses) is in front ([sosGestureLikely], bug 25b-H). */
    val sosFlow: Boolean = false,
    /** Design 59b §3: the glance is Android's face and [androidLoss] applies (`null`: no face - nothing to bring back). */
    val android: AndroidLoss? = null,
    /** Design 59b §3 step 3: the loss is ours ([androidLossOurs]): the PIN pad's ask, one of our own starts, one of our
     * own screens resumed. */
    val androidOurs: Boolean = false,
    /** Design 59b §3 step 6: the face's re-fronts counted against [androidRefrontCap] - since the last screen-off or
     * `USER_PRESENT`, or (glance-replug) within the power change's budget when the loss is the change's
     * ([FaceRefronts.forLoss]). */
    val androidRefronts: Int = 0,
    /** Design 59b §3 step 6: [ANDROID_REFRONT_CAP] per screen-on, [POWER_REFRONT_BUDGET] for a power change's loss. */
    val androidRefrontCap: Int = ANDROID_REFRONT_CAP,
    /** qa-59b-code B-3: this check was scheduled by a fresh pause or stop of the glance - not a yield's recheck or a
     * re-front's own follow-up. The face re-fronts only then. */
    val androidFreshLoss: Boolean = false,
    /** qa-59b-code B-5: Android read open with no `USER_PRESENT` once already ([AndroidLoss.WAIT]) - this check is the
     * wait's end: the RELOCK backstop ([relockBackstop]). */
    val androidWaited: Boolean = false,
    /** Design 144 §7.2: what the usage events say is in front ([Front.NO_ACCESS]: no access or the off switch - every row
     * of today, unchanged, §7.12). Any other value takes [frontLossStep]. */
    val front: Front = Front.NO_ACCESS,
    /** Design 144 §7.8: the loop bound and its ceiling allow a re-front ([LoopBound.allows]). */
    val loopAllows: Boolean = true,
    /** Design 144 §7.7: a `NOTHING` read waits this long for the SOS gesture's window to end ([sosWindowWaitMs]). */
    val sosWindowWaitMs: Long = 0L,
)

/** Design 59b §3: what Android's keyguard is while the face lost the front. */
enum class AndroidLoss {
    /** Android's secure keyguard is locked under the face: a re-front can only occlude it again, never open it. */
    LOCKED,

    /** Android is open with a `USER_PRESENT` since our lock last went LOCKED: the kid unlocked it - the leave without
     * Home (design 59b §2), never a re-front. */
    OPEN,

    /** qa-59b-code B-5: Android is open and no `USER_PRESENT` came yet (a background broadcast, often late): one wait of
     * [ANDROID_ANSWER_WAIT_MS] for it ([RefrontAction.AndroidWait]), then the RELOCK backstop ([relockBackstop]). */
    WAIT,
}

/**
 * Design 59b §3/§2 (Q59b-6, qa-59b-code B-5): [androidLoss]'s input from the face's live reads - `null` without the
 * face or a credential (no lock to bring back); Android open with no `USER_PRESENT` waits once for it before the
 * backstop that RELOCKs an unexpectedly open Android ([relockBackstop]) runs.
 */
fun androidLoss(face: Boolean, deviceSecure: Boolean, androidLocked: Boolean, presentSinceLocked: Boolean): AndroidLoss? = when {
    !face || !deviceSecure -> null
    androidLocked -> AndroidLoss.LOCKED
    presentSinceLocked -> AndroidLoss.OPEN
    else -> AndroidLoss.WAIT
}

/** Design 59b §3 step 6 (Q59b-3): at most this many re-fronts per screen-on - then SystemUI's face (with our ground)
 * until the screen-off: a cap leaves only Android's locked keyguard. A power change's own loss has a budget of its own
 * ([FaceRefronts]). */
const val ANDROID_REFRONT_CAP = 2

/** glance-replug: the re-fronts a power change's own loss may take - the cap and one more, so the change's look
 * ([powerRecheck]) still has one after the pause's and the stop's checks. */
const val POWER_REFRONT_BUDGET = ANDROID_REFRONT_CAP + 1

/** glance-replug: at most this many power changes per screen-on spend a budget (a change whose loss re-fronted) - the
 * owner's three plug-ins and out within 10 s, and one more; a cable that keeps flapping meets the screen-on's cap after
 * them, so the cap stays a bound, not a rate. */
const val POWER_BUDGETS_PER_SCREEN_ON = 4

/**
 * glance-replug (the owner's log, rc.6, 2026-11-26: three plug-ins on one screen-on, the third's loss met the cap of two
 * per screen-on and Android's lock screen stayed until the screen went off): the face's re-front counts. [screenOn] is the
 * cap's count per screen-on as before (design 59b §3 step 6; a new [FaceRefronts] at the screen-off and `USER_PRESENT`).
 * A power change opens a budget of its own at its stamp [powerAtMs] ([powerChanged]) - [POWER_REFRONT_BUDGET]
 * re-fronts, only for a loss inside the change's window ([powerLossAround]); any other loss, also one 30 s after a
 * plug-in, spends [screenOn]. At most [POWER_BUDGETS_PER_SCREEN_ON] budgets per screen-on are spent ([powerSpent]); a
 * change after them opens none. Never an exemption: the "sos" yield and the others come before the cap
 * ([androidLossStep]). PLAN 1o's code QA (L2): the budget before the open one stays for a loss in its window
 * ([prevPowerAtMs]) - a re-plug right after an unplug moved the open budget's stamp past the unplug's loss, which then
 * read [screenOn]; the open budget comes first where both windows hold.
 */
data class FaceRefronts(
    val screenOn: Int = 0,
    /** The open budget's power change (its stamp, elapsed ms); `null` = none this screen-on. */
    val powerAtMs: Long? = null,
    /** Re-fronts the open budget has taken. */
    val powerUsed: Int = 0,
    /** Budgets this screen-on that took a re-front. */
    val powerSpent: Int = 0,
    /** The budget before the open one (its stamp; `null` = none) and the re-fronts it has taken. */
    val prevPowerAtMs: Long? = null,
    val prevPowerUsed: Int = 0,
) {
    private enum class Budget { OPEN, PREV, NONE }

    /** A budget's window holds the loss, and the budget may take it: one already spent, or a first re-front while
     * fewer than [POWER_BUDGETS_PER_SCREEN_ON] are spent (two open budgets can't spend one too many). */
    private fun holds(atMs: Long?, used: Int, lostAtMs: Long?): Boolean =
        atMs != null && powerLossAround(atMs, lostAtMs) && (used > 0 || powerSpent < POWER_BUDGETS_PER_SCREEN_ON)

    private fun budget(lostAtMs: Long?): Budget = when {
        holds(powerAtMs, powerUsed, lostAtMs) -> Budget.OPEN
        holds(prevPowerAtMs, prevPowerUsed, lostAtMs) -> Budget.PREV
        else -> Budget.NONE
    }

    /** The loss at [lostAtMs] (the glance's last pause) spends a power budget - the open one's, or the one before. */
    fun powerCovers(lostAtMs: Long?): Boolean = budget(lostAtMs) != Budget.NONE

    /** The count and the cap a check for the loss at [lostAtMs] reads. */
    fun forLoss(lostAtMs: Long?): Pair<Int, Int> = when (budget(lostAtMs)) {
        Budget.OPEN -> powerUsed to POWER_REFRONT_BUDGET
        Budget.PREV -> prevPowerUsed to POWER_REFRONT_BUDGET
        Budget.NONE -> screenOn to ANDROID_REFRONT_CAP
    }

    /** The face re-fronted the glance for the loss at [lostAtMs]. */
    fun refronted(lostAtMs: Long?): FaceRefronts = when (budget(lostAtMs)) {
        Budget.NONE -> copy(screenOn = screenOn + 1)
        Budget.OPEN -> copy(powerUsed = powerUsed + 1, powerSpent = powerSpent + if (powerUsed == 0) 1 else 0)
        Budget.PREV -> copy(prevPowerUsed = prevPowerUsed + 1, powerSpent = powerSpent + if (prevPowerUsed == 0) 1 else 0)
    }

    /** A power change stamped at [atMs]: a new budget (the open one becomes the one before), unless this screen-on spent
     * [POWER_BUDGETS_PER_SCREEN_ON] already (then none is left: the change's loss reads [screenOn], as any other). */
    fun powerChanged(atMs: Long): FaceRefronts =
        if (powerSpent >= POWER_BUDGETS_PER_SCREEN_ON) {
            copy(powerAtMs = null, powerUsed = 0, prevPowerAtMs = null, prevPowerUsed = 0)
        } else {
            copy(powerAtMs = atMs, powerUsed = 0, prevPowerAtMs = powerAtMs, prevPowerUsed = powerUsed)
        }
}

/**
 * The face's check (design 59b §3, [refrontAction]) with its counts ([FaceRefronts]): the count and cap for the loss at
 * [lostAtMs], and the counts after it - one more where a face re-front was made. `PinLockRuntime.runRefrontCheck` runs
 * exactly this.
 */
fun faceRefrontStep(inputs: RefrontInputs, refronts: FaceRefronts, lostAtMs: Long?, attempt: Int): Pair<RefrontAction, FaceRefronts> {
    val (count, cap) = refronts.forLoss(lostAtMs)
    val action = refrontAction(inputs.copy(androidRefronts = count, androidRefrontCap = cap), attempt)
    val after = if (action is RefrontAction.Refront && action.noUserAction) refronts.refronted(lostAtMs) else refronts
    return action to after
}

/** Design 59b §3 step 3 (Q59b-8): one of our own starts ([PinLockRuntime.noteOwnStart]) counts as ours this long. */
const val OWN_START_MS = 2_000L

/**
 * Design 59b §3 step 3: an open ask for Android's PIN pad counts as ours at most this long - a stamp, so a lost
 * callback expires; the pad's Emergency dialer stops the glance while it is open.
 */
const val ANDROID_ASK_OPEN_MS = 2 * 60_000L

/**
 * Design 59b §3 step 3: the face lost the front to something of ours - the ask for Android's PIN pad ([askedAtMs],
 * elapsed, `null` = none open, [ANDROID_ASK_OPEN_MS]) or its answer less than [ANDROID_ASK_SETTLE_MS] ago
 * ([answeredAtMs]), one of our own starts less than [OWN_START_MS] ago ([ownStartAtMs]), or another of our screens
 * resumed ([ownOthersResumed]).
 */
fun androidLossOurs(askedAtMs: Long?, answeredAtMs: Long?, ownStartAtMs: Long?, ownOthersResumed: Boolean, nowMs: Long): Boolean =
    (askedAtMs != null && nowMs - askedAtMs in 0 until ANDROID_ASK_OPEN_MS) ||
        (answeredAtMs != null && nowMs - answeredAtMs in 0 until ANDROID_ASK_SETTLE_MS) ||
        (ownStartAtMs != null && nowMs - ownStartAtMs in 0 until OWN_START_MS) ||
        ownOthersResumed

/** How long after "Emergency call" the lock stays out of the way even without a call. */
const val EMERGENCY_FLOW_MS = 2 * 60_000L

/** Exempt screens are looked at again this often - the lock comes back when they close. */
const val EXEMPT_RECHECK_MS = 2_000L

sealed interface RefrontAction {
    /** Nothing to do (unlocked, in front, or the screen is off). */
    data object Stop : RefrontAction

    /** An exempt screen is in front (our call, the system dialer, Telecom, a VoIP call, the alarm): don't
     * fight it; look again in [recheckMs]. Each such episode is counted and reported. */
    data class Yield(val reason: String, val recheckMs: Long = EXEMPT_RECHECK_MS) : RefrontAction

    /** Bring the lock back now and look again in [nextCheckMs]. [noUserAction]: the face's re-front (design 59b §3
     * step 5) - `FLAG_ACTIVITY_NO_USER_ACTION`, so the covered app gets no user-leave hint (no PiP, no Element
     * hang-up, design 57). [endedGuard]: design 144 §7.4 - a guard (the emergency flow, the alarm, VoIP) a settled,
     * quiet read ended early; the glance's resume ends its yield as after that yield. */
    data class Refront(val nextCheckMs: Long, val noUserAction: Boolean = false, val endedGuard: String? = null) : RefrontAction

    /** Design 59b §2 (Q59b-6): as the face, Android is open with a `USER_PRESENT` since the LOCKED edge - the leave
     * without Home (the glance's `USER_PRESENT` path), never a re-front. */
    data object AndroidLeave : RefrontAction

    /** qa-59b-code B-5: as the face, Android open with no `USER_PRESENT` yet - look again in [ANDROID_ANSWER_WAIT_MS]
     * (the broadcast leaves; else the RELOCK backstop), never a re-front at once (Q59b-1's narrow race). */
    data object AndroidWait : RefrontAction
}

/** The RELOCK backstop's re-fronts ([relockBackstop]): 0.5 s, 2 s, then every 5 s. */
fun refrontDelayMs(attempt: Int): Long = when {
    attempt <= 0 -> 500L
    attempt == 1 -> 2_000L
    else -> 5_000L
}

/**
 * The check that runs after the glance left the front (and again after each re-front). Design 132: the glance is
 * always Android's face - [androidLossStep], and after its one wait for `USER_PRESENT` the RELOCK backstop
 * ([relockBackstop]). No face ([RefrontInputs.android] `null`: no credential, nothing locked): nothing.
 */
fun refrontAction(inputs: RefrontInputs, attempt: Int): RefrontAction = when {
    !inputs.locked || inputs.lockResumed -> RefrontAction.Stop
    inputs.android == null -> RefrontAction.Stop
    inputs.android == AndroidLoss.WAIT && inputs.androidWaited -> relockBackstop(inputs, attempt)
    // Design 144 §7.1: with usage access the events say what is in front.
    inputs.front.kind != FrontKind.NO_ACCESS -> frontLossStep(inputs)
    else -> androidLossStep(inputs, attempt)
}

/**
 * qa-59b-code B-5: Android read open and no `USER_PRESENT` came in the face's one wait - the glance comes back (the
 * exemptions first), and its resume's read RELOCKs Android ([faceStep]). Screen off: nothing (the sleep check's).
 */
fun relockBackstop(inputs: RefrontInputs, attempt: Int): RefrontAction =
    if (!inputs.interactive) RefrontAction.Stop else exemptYield(inputs) ?: RefrontAction.Refront(refrontDelayMs(attempt + 1))

/** The named exempt screens, in their order. */
private fun exemptYield(inputs: RefrontInputs): RefrontAction.Yield? = when {
    inputs.ourCall -> RefrontAction.Yield("call")
    inputs.telecomInCall -> RefrontAction.Yield("system_call")
    inputs.emergencyFlow -> RefrontAction.Yield("emergency")
    inputs.alarmRinging -> RefrontAction.Yield("alarm")
    // A phone call, the emergency flow and the alarm always win over a VoIP call
    // (qa-16-17-code #1 - and the alarm's exemption ends only on a yield named "alarm").
    inputs.voipCall -> RefrontAction.Yield("voip")
    // Last (qa-25b-25f M2): a probable SOS never hides a woken alarm, a call or a VoIP call - their
    // yields end their own exemptions (the alarm's on a yield named "alarm").
    inputs.sosFlow -> RefrontAction.Yield("sos")
    else -> null
}

/**
 * Design 59b §3, the face's loss rule (replacing design 59's blanket stop): SystemUI's face over the glance (an app that
 * isn't showWhenLocked un-occluded the keyguard) is covered again fast - only for an unexpected loss, at most
 * [ANDROID_REFRONT_CAP] times per screen-on. Android's keyguard stays locked under it either way: the glance is
 * showWhenLocked with no dismiss, so a re-front only occludes it again - a look, never a path past the PIN.
 * 1. The screen off: nothing (the screen-off's lock-up and the sleep check own the dark).
 * 2. Android open with a `USER_PRESENT` since the LOCKED edge: the leave without Home, never a re-front (Q59b-6) - before
 *    the exemptions, so a pending yield's recheck never keeps our lock LOCKED over an Android the kid unlocked.
 * 3. Android open with no `USER_PRESENT` yet: one wait for it (qa-59b-code B-5), then [relockBackstop].
 * 4. The exemptions (a VoIP call ringing **or** live yields - no re-front over a call screen, Q59b-2; a probable SOS
 *    too, without a narrowed lock task - 59d D).
 * 5. Ours (the PIN pad's ask, our own start, our own screen): nothing.
 * 6. The cap reached, or a check no fresh pause or stop scheduled (a yield's recheck, a re-front's follow-up -
 *    qa-59b-code B-3: what is in front after a yield is the platform's, e.g. Android's own Emergency dialer): nothing -
 *    SystemUI's face until the screen-off.
 * 7. Else the re-front, with no user-leave hint.
 */
fun androidLossStep(inputs: RefrontInputs, attempt: Int): RefrontAction = when {
    !inputs.interactive -> RefrontAction.Stop
    inputs.android == AndroidLoss.OPEN -> RefrontAction.AndroidLeave
    inputs.android == AndroidLoss.WAIT -> RefrontAction.AndroidWait
    else -> exemptYield(inputs) ?: when {
        inputs.androidOurs || inputs.androidRefronts >= inputs.androidRefrontCap || !inputs.androidFreshLoss -> RefrontAction.Stop
        else -> RefrontAction.Refront(refrontDelayMs(attempt + 1), noUserAction = true)
    }
}

/**
 * The lock was only *paused* while LOCKED (bug 25b-A): Recents (the Overview button, a keyboard's
 * Recents key) runs as a transient launch that pauses the lock without stopping it - its live tile
 * keeps it visible - so the stop-only re-front never ran and the other apps' thumbnails stayed up.
 * A pause schedules the same check after this short delay: a transient pause of our own (a new
 * intent, the time-rule screen handing back) is over by then and the check stops; the exempt
 * screens (a call, the emergency flow, an alarm, a VoIP ring) yield as always.
 */
const val PAUSE_REFRONT_MS = 200L

/** Whether a pause of the lock starts the re-front check: only while LOCKED and not finishing. */
fun pauseStartsRefront(locked: Boolean, finishing: Boolean): Boolean = locked && !finishing

/** An `onStop` that isn't the lock losing the front: a configuration change (we are portrait
 * and handle the rest, but still), or finishing after the right PIN. */
fun stopStartsRefront(locked: Boolean, changingConfigurations: Boolean, finishing: Boolean): Boolean =
    locked && !changingConfigurations && !finishing

/** How long an alarm is assumed to ring after its time - short (qa-10-code #4); the window also
 * ends as soon as the lock is back in front after it ([alarmAfterResume]). */
const val ALARM_RING_MS = 3 * 60_000L

/**
 * The decision after QA review: the default clock app's alarm screen shows over the lock so it
 * can be snoozed or dismissed without the PIN. We can't see other apps' tasks, so "the alarm is
 * ringing" = the last alarm clock **the system clock app** scheduled ([alarmTriggerMs], from
 * `AlarmManager.getNextAlarmClock`) is due and less than [ALARM_RING_MS] old.
 */
fun alarmLikelyRinging(alarmTriggerMs: Long?, nowMs: Long): Boolean =
    alarmTriggerMs != null && nowMs >= alarmTriggerMs && nowMs < alarmTriggerMs + ALARM_RING_MS

/**
 * The alarm to remember: only one set by one of [clockPackages] (the system clock app, and since
 * design 42 Fossify Clock with its pinned signer - [lockClockPackages]; an allowlisted app's
 * `setAlarmClock` never opens the exemption, qa-10-code #4). A newly scheduled future one replaces
 * an old one only once the old one is past its ring time (a snooze doesn't hide the ringing one).
 */
fun rememberAlarm(remembered: Long?, next: Long?, nextCreator: String?, clockPackages: Set<String>, nowMs: Long): Long? {
    val usable = next?.takeIf { nextCreator != null && nextCreator in clockPackages }
    return when {
        remembered != null && alarmLikelyRinging(remembered, nowMs) -> remembered
        usable != null && usable > nowMs -> usable
        remembered != null && remembered > nowMs -> remembered
        else -> null
    }
}

/** The lock came back after stepping aside for the alarm: the alarm was dismissed or snoozed, the
 * exemption ends now rather than after the window. */
fun alarmAfterResume(remembered: Long?, yieldedTo: String?): Long? = if (yieldedTo == "alarm") null else remembered

/** `Notification.CATEGORY_ALARM` (duplicated to stay Android-free). */
const val ALARM_CATEGORY = "alarm"

/** Bug 2026-11-02 (a2): the longest one ring holds the alarm's yield, from when it was first seen ringing - a
 * notification stuck in the shade never holds the lock open past it. 15 min (code QA L3: the yield steps aside for any
 * front task while it lasts, so it is kept short): Google's and AOSP's "Silence after" is 10 min by default and most
 * clocks stop by then. The PIN lock's re-sends keep to it too (they open the yield; [AlarmNotices.screenKey]'s
 * `yieldAtMs`); an alarm set to ring longer is reached through the PIN after it - the time-rule screen sends its screen
 * and shows its row with no time bound (E7's M1, its code QA 2: the PIN-free yield stays bounded). */
const val ALARM_NOTICE_MAX_MS = 15 * 60_000L

/**
 * Bug 2026-11-02 (a2): whether a notification is a clock's ringing alarm as the listener sees it - [ALARM_CATEGORY]
 * with a full-screen intent (its ringing screen). Not "ongoing" (code QA H1): Fossify Clock posts its ringing alarm
 * with `startForeground` and no `setOngoing`, so on API 34+ it carries only `FLAG_FOREGROUND_SERVICE`/`FLAG_NO_CLEAR`.
 * A snoozed, upcoming or missed alarm's notification has the category but no full-screen intent. Whose it is decides
 * [AlarmNotices.ringingNow] (the lock's clock apps only). AOSP's and Google's ended timer has the same shape; Fossify's
 * (`CATEGORY_EVENT`, no full-screen intent, design 42 §0d) is the glance tile's Stopp instead.
 */
fun ringingAlarmShape(category: String?, fullScreen: Boolean): Boolean = category == ALARM_CATEGORY && fullScreen

/** A notification as [AlarmNotices] takes it: its [key], [packageName], whether it is [ringingAlarmShape] and its
 * `Notification.when` ([whenMs]) - a new `when` under the same key is a new ring (code QA L1: Fossify rings every
 * alarm under one id, so an alarm replacing a ringing one is an update of its key). */
data class AlarmPost(val key: String, val packageName: String, val ringing: Boolean, val whenMs: Long)

/** One ring: its package, its `when` and when it was first seen ringing (elapsed realtime). */
data class AlarmNotice(val packageName: String, val sinceMs: Long, val whenMs: Long = 0L)

/**
 * Bug 2026-11-02 (a2): the alarm's yield lasts while a clock app's ringing notification is posted, not only the fixed
 * [ALARM_RING_MS] after the alarm's time ([alarmLikelyRinging], kept as the fallback - no listener access, a clock
 * whose notification isn't [ringingAlarmShape]). [ringing]: the ringing-shaped notifications by key; [consumed]: the
 * keys whose yield ended - the lock came back in front after yielding to the alarm ([afterResume], as
 * [alarmAfterResume]), or a re-send brought nothing up ([spent]); [sends]: the ringing screen's re-sends per key since
 * the last screen-on ([screenKey], [resent], [screenOn]). A key leaves all three when its notification is removed or posted again not ringing (a
 * snooze), and starts afresh when posted with a new `when` (a new ring), so an alarm ringing again yields again. Pure;
 * the listener's glue is `badges/AlarmNoticeReader`.
 */
data class AlarmNotices(
    val ringing: Map<String, AlarmNotice> = emptyMap(),
    val consumed: Set<String> = emptySet(),
    val sends: Map<String, Int> = emptyMap(),
    /** E7b's L1: the rings whose screen the time-rule screen (any instance - Home starts a new one) already sent since
     * the last screen-on, or the kid opened from its row: it doesn't send them again ([screenKey]'s `kept` less these),
     * so Home from the ringing screen lands on the card with its row, not a bounce. */
    val timeRuleSent: Set<String> = emptySet(),
) {
    /** A post: an update of the same ring (same package and `when`) keeps its first-seen time, spent mark and sends;
     * a new ring under the key starts afresh; a post that doesn't ring drops the key. */
    fun posted(post: AlarmPost, nowMs: Long): AlarmNotices {
        if (!post.ringing) return removed(post.key)
        val known = ringing[post.key]
        if (known != null && known.packageName == post.packageName && known.whenMs == post.whenMs) return this
        val fresh = removed(post.key)
        return fresh.copy(ringing = fresh.ringing + (post.key to AlarmNotice(post.packageName, nowMs, post.whenMs)))
    }

    fun removed(key: String): AlarmNotices =
        if (key !in ringing && key !in consumed && key !in sends && key !in timeRuleSent) this
        else AlarmNotices(ringing - key, consumed - key, sends - key, timeRuleSent - key)

    /** The listener's connect sweep: exactly [active]'s ringing ones, keeping what was known of the same rings. */
    fun swept(active: List<AlarmPost>, nowMs: Long): AlarmNotices {
        val known = active.filter { it.ringing }.filter { post ->
            ringing[post.key]?.let { it.packageName == post.packageName && it.whenMs == post.whenMs } == true
        }.map { it.key }.toSet()
        val next = active.filter { it.ringing }.associate { post ->
            post.key to (ringing[post.key]?.takeIf { post.key in known } ?: AlarmNotice(post.packageName, nowMs, post.whenMs))
        }
        return AlarmNotices(next, consumed intersect known, sends.filterKeys { it in known }, timeRuleSent intersect known)
    }

    /** What the listener still has active of [ringing] ([active], asked for exactly those keys): the rest goes - a
     * removal missed for any reason never sends a dismissed alarm's screen. */
    fun reconciled(active: Set<String>): AlarmNotices = (ringing.keys - active).fold(this) { notices, key -> notices.removed(key) }

    /**
     * Gap closed 2026-11-02: the ringing alarm whose screen the resumed lock (or the time-rule screen) sends again
     * ([alarmScreenStep]) - of one of [clockPackages], with its screen [kept] (E7 code QA 5: any such ring, not only the
     * newest of all), with [capped] fewer than [ALARM_SCREEN_MAX_SENDS] re-sends since the last screen-on, and for the
     * PIN lock ([yieldAtMs], now) inside the yield's bound ([ALARM_NOTICE_MAX_MS]: its send opens the yield); spent or
     * not (the lock just came back over it - Stop's resume is told apart by the notification being gone after the
     * settle, [reconciled]). The time-rule screen has no time bound, and the kid's own tap on its alarm row no cap. The
     * newest when there are several.
     */
    fun screenKey(clockPackages: Set<String>, kept: Set<String> = ringing.keys, capped: Boolean = true, yieldAtMs: Long? = null): String? =
        ringing.entries
            .filter { (key, notice) ->
                notice.packageName in clockPackages && key in kept &&
                    (!capped || (sends[key] ?: 0) < ALARM_SCREEN_MAX_SENDS) &&
                    (yieldAtMs == null || yieldAtMs - notice.sinceMs in 0 until ALARM_NOTICE_MAX_MS)
            }
            .maxByOrNull { it.value.sinceMs }?.key

    /** One re-send of [key]'s screen: counted; when it went ([sent]) the yield is open again for it, so the re-front
     * check steps aside for the screen that comes up ([spent] closes it if none did). */
    fun resent(key: String, sent: Boolean): AlarmNotices = copy(
        consumed = if (sent) consumed - key else consumed,
        sends = sends + (key to (sends[key] ?: 0) + 1),
    )

    /** E7's M1: a screen-on - the kid's own power press (or the alarm's wake) - starts the re-send count afresh, so the
     * cap only stops a lock and a clock screen bouncing within one screen-on, never a power press bringing it back. */
    fun screenOn(): AlarmNotices = if (sends.isEmpty() && timeRuleSent.isEmpty()) this else copy(sends = emptyMap(), timeRuleSent = emptySet())

    /** E7b's L1: the time-rule screen sent [key]'s screen (or the kid opened it from the row) - not again from there
     * until the next screen-on or a new ring ([timeRuleSent]). */
    fun sentFromTimeRule(key: String): AlarmNotices = if (key in ringing) copy(timeRuleSent = timeRuleSent + key) else this

    /** Code QA L2: a re-send went out but the lock is still in front [ALARM_SCREEN_CHECK_MS] later (refused, or the
     * screen closed at once) - [key]'s yield closes again rather than stay open while the notification lasts. */
    fun spent(key: String): AlarmNotices = if (key in ringing) copy(consumed = consumed + key) else this

    /** Revision R3: the ringing keys of [clockPackages] whose full-screen intent isn't kept ([have]) - a ring already up
     * when the process started, read before the clock set was known; the reader asks the listener for them again. */
    fun screensMissing(have: Set<String>, clockPackages: Set<String>): Set<String> =
        ringing.filter { (key, notice) -> notice.packageName in clockPackages && key !in have }.keys

    /** The lock came back in front: after yielding to the alarm ([yieldedTo] "alarm"), every ringing key is spent. */
    fun afterResume(yieldedTo: String?): AlarmNotices = if (yieldedTo == "alarm") copy(consumed = consumed + ringing.keys) else this

    /** A notification of one of [clockPackages] rings, isn't spent and is younger than [ALARM_NOTICE_MAX_MS]. */
    fun ringingNow(clockPackages: Set<String>, nowMs: Long): Boolean = ringing.any { (key, notice) ->
        notice.packageName in clockPackages && key !in consumed && nowMs - notice.sinceMs in 0 until ALARM_NOTICE_MAX_MS
    }
}

/** Gap closed 2026-11-02: at most this many re-sends of one ringing alarm's screen per screen-on ([AlarmNotices.screenOn])
 * - a clock screen that closes at once while its notification stays can't loop the lock and the clock. */
const val ALARM_SCREEN_MAX_SENDS = 5

/** How long the lock is resumed (or the screen on) before it sends a ringing alarm's screen again: the platform's own
 * launch of the full-screen intent (the alarm firing with the screen off) pauses the lock first and cancels the send,
 * and Stop's removal of the notification arrives before it. Also the wait before another look while held
 * ([AlarmScreenStep.LATER]). */
const val ALARM_SCREEN_SETTLE_MS = 1_500L

/** Code QA L2 (as design 17b's [VOIP_FSI_CHECK_MS]): a re-send that left the lock in front this long brought nothing
 * up - its yield closes ([AlarmNotices.spent]). */
const val ALARM_SCREEN_CHECK_MS = 1_500L

/** Revision R2: the lock resumed with a re-send outstanding ([sentKey]) and no "alarm" yield in between - the screen
 * came up and closed at once (or never came): that ring is spent, the key returned. After an "alarm" yield
 * [AlarmNotices.afterResume] spends every ring anyway. */
fun alarmSendSpentAtResume(sentKey: String?, yieldedTo: String?): String? = sentKey?.takeIf { yieldedTo != "alarm" }

/** What the resumed, settled lock (or time-rule screen) does about a ringing alarm's screen ([alarmScreenStep]). */
enum class AlarmScreenStep {
    /** Nothing: no ringing alarm to bring back, the asking screen isn't the one in charge, or a phone call or the
     * emergency flow is in front. */
    NONE,

    /** The screen is off (the lock may be resumed in the dark): no polling - the screen-on looks again (code QA L6). */
    SCREEN_ON,

    /** Held for now - the PIN being typed on the keypad (code QA N4), or the keyguard cover's keyguard still locked
     * ([KeyguardCover.mustWait], as 17b, code QA N3): look again in [ALARM_SCREEN_SETTLE_MS]. */
    LATER,

    /** Send its full-screen intent now, then check in [ALARM_SCREEN_CHECK_MS] that the lock left the front. */
    SEND,
}

/**
 * Gap closed 2026-11-02 (the power button pressed while the alarm rings: the screen-off's lock-up covered the ringing
 * screen, nothing brought it back): the resumed, settled lock sends a still-ringing alarm's full-screen intent again
 * ([key], [AlarmNotices.screenKey]) - only from the screen in charge ([inCharge]: the PIN lock while LOCKED, and since
 * E7's M1 the time-rule screen while not - after a PIN unlock the kid lands there with the alarm still ringing), with
 * the screen on, never over a phone call (ours or Telecom's, emergency included) or the emergency flow, and not while
 * the kid types the PIN ([typing]) or the cover's keyguard must be dismissed first ([coverWaits]); the lock's own
 * dialogs hold it (the activity's check).
 */
fun alarmScreenStep(
    key: String?,
    inCharge: Boolean,
    interactive: Boolean,
    otherScreen: Boolean,
    typing: Boolean = false,
    coverWaits: Boolean = false,
    /** A silent time rule's Do Not Disturb silences alarms (server 0121, [com.kidslauncher.mdm.timerules.silencesAlarms]):
     * the silenced alarm's screen is never brought up. */
    alarmsSilenced: Boolean = false,
): AlarmScreenStep = when {
    key == null || !inCharge || otherScreen || alarmsSilenced -> AlarmScreenStep.NONE
    !interactive -> AlarmScreenStep.SCREEN_ON
    typing || coverWaits -> AlarmScreenStep.LATER
    else -> AlarmScreenStep.SEND
}

/** The alarm's yield ([RefrontInputs.alarmRinging] and the other "an alarm rings" reads): a clock's ringing
 * notification ([AlarmNotices.ringingNow]) or, as before, the window after its time ([alarmLikelyRinging]) - never
 * while a silent time rule's Do Not Disturb silences alarms ([alarmsSilenced], server 0121, code QA H1): nobody hears
 * it, so nothing waits for it to be stopped. Read live, so a rule that ends mid-ring makes it ringing again. */
fun alarmRingingNow(noticeRinging: Boolean, rememberedTriggerMs: Long?, nowWallMs: Long, alarmsSilenced: Boolean = false): Boolean =
    !alarmsSilenced && (noticeRinging || alarmLikelyRinging(rememberedTriggerMs, nowWallMs))

/*
 * Crash guard (design §2(b), QA 10 #14, qa-10-code #6): only real crashes of the lock count -
 * recorded (commit) by the process's uncaught-exception handler while PinLockActivity exists, and since
 * security review S-L2 only a throwable with a frame of the lock's package ([lockCrash]). A
 * configuration-change recreation or a plain process kill isn't one. 3 crashes within 2 minutes
 * switch the lock off at the next PinLockActivity start (reported as `crash_guard`); a sync re-arms
 * it at most once every 10 minutes.
 */
const val GUARD_WINDOW_MS = 2 * 60_000L
const val GUARD_CRASHES = 3
const val GUARD_REARM_MS = 10 * 60_000L

data class CrashGuard(
    /** Wall-clock times of crashes while the lock screen existed. */
    val crashes: List<Long> = emptyList(),
    /** When the guard tripped (`null` = armed). */
    val trippedAtMs: Long? = null,
)

/** A crash while the lock screen existed. */
fun guardOnCrash(guard: CrashGuard, nowMs: Long): CrashGuard =
    guard.copy(crashes = guard.crashes.filter { nowMs - it in 0 until GUARD_WINDOW_MS } + nowMs)

/**
 * Security review S-L2 (with code QA L1): whether an uncaught [throwable] is the lock screen's own. The deepest cause
 * that has a frame of ours decides, by its innermost frame of ours (where the crash happened, not who called it): only
 * the lock's UI classes count ([LOCK_UI_CLASSES]: PinLockActivity, its keypad, clock face and rule card - never the
 * glance, the VoIP calls or any panel that renders another app's notification, which a crafted notification could crash
 * three times to switch the lock off).
 */
fun lockCrash(throwable: Throwable): Boolean {
    val chain = generateSequence(throwable) { t -> t.cause?.takeIf { it !== t } }.take(8).toList()
    val origin = chain.asReversed().firstNotNullOfOrNull { t -> t.stackTrace.firstOrNull { it.className.startsWith(OUR_PREFIX) } }
        ?: return false
    if (!origin.className.startsWith(LOCK_PREFIX)) return false
    return origin.className.removePrefix(LOCK_PREFIX).substringBefore('$').removeSuffix("Kt") in LOCK_UI_CLASSES
}

private const val OUR_PREFIX = "com.kidslauncher.mdm."
private const val LOCK_PREFIX = "com.kidslauncher.mdm.lock."

/** The PIN lock screen's own UI (S-L2): nothing in it shows another app's content. */
val LOCK_UI_CLASSES = setOf("PinLockActivity", "PinKeypadLayout", "PinKeyHighlight", "LockClockFace", "RuleCardView")

/** A PinLockActivity.onCreate: trips when [GUARD_CRASHES] crashes happened within the window. */
fun guardOnCreate(guard: CrashGuard, nowMs: Long): CrashGuard {
    if (guard.trippedAtMs != null) return guard
    val recent = guard.crashes.filter { nowMs - it in 0 until GUARD_WINDOW_MS }
    return if (recent.size >= GUARD_CRASHES) CrashGuard(trippedAtMs = nowMs) else guard.copy(crashes = recent)
}

/** At a sync: a guard tripped 10+ minutes ago is re-armed (a clock set back re-arms too - the
 * worst case is one more round of crashes). */
fun guardRearm(guard: CrashGuard, nowMs: Long): CrashGuard {
    val tripped = guard.trippedAtMs ?: return guard
    return if (nowMs - tripped >= GUARD_REARM_MS || nowMs < tripped) CrashGuard() else guard
}

/**
 * Bug 25b-H: Emergency SOS. Five quick power presses make SystemUI start the SOS activity (Personal
 * Safety's countdown, AOSP's Emergency information) as a task of its own - pinned - and the
 * re-front would cover it within [PAUSE_REFRONT_MS]. Without usage access no app sees which activity is in front (a
 * device owner can't grant that access itself: the parent's on-phone step, design 144 §7.10 - with it the events name
 * the SOS, [frontLossStep]), so the timing tells: AOSP
 * 16's GestureLauncherService counts presses at most 500 ms apart and, once two came quickly,
 * swallows the rest while the screen is on - the screen turns on at the first or second press and
 * stays on, and the fifth comes at most about 2 s later. A *stop* of the lock within
 * [SOS_GESTURE_WINDOW_MS] of a screen-on, with an SOS app on the phone, marks a probable SOS.
 *
 * qa-25b-25f H1: that mark alone let whatever stopped the lock in the window (Recents to a
 * thumbnail, a call or an app's full-screen intent that woke the screen) stay up. So while the
 * "sos" yield runs the lock-task list is narrowed to our package, the lock's helpers and the SOS app
 * ([sosNarrowedPackages], the kiosk-off LOCKED list): Android removes every other locked task at
 * once, so only the SOS app (or an emergency call) can stay in front. The yield lasts at most
 * [SOS_FLOW_MS] - the countdown and the dial; a placed call is held as "system_call" - and ends
 * the moment the lock is in front again or anything else is yielded to ([sosMarkKept]); a woken
 * alarm, a call or a VoIP call is never an SOS (they come first in [refrontAction]).
 */
const val SOS_GESTURE_WINDOW_MS = 3_000L

/** How long a probable SOS is left alone without the lock coming back to the front. */
const val SOS_FLOW_MS = 15_000L

/**
 * Only a *stop* marks a probable SOS (a full-screen task of its own covers the lock): Recents - the
 * Overview button right after waking - only pauses it and is re-fronted as always. A pause inside
 * the window waits [SOS_PAUSE_GRACE_MS] for that stop before its check, else [PAUSE_REFRONT_MS].
 */
const val SOS_PAUSE_GRACE_MS = 700L

fun pauseRefrontDelayMs(lastScreenOnAtMs: Long?, pausedAtMs: Long): Long =
    if (sosGestureLikely(lastScreenOnAtMs, pausedAtMs, sosAppPresent = true)) SOS_PAUSE_GRACE_MS else PAUSE_REFRONT_MS

/**
 * The rc.2 run's R1 (Medium): the SOS gesture's activity pauses the glance at its start, and a cold SOS app draws -
 * stopping the glance - 0.9-1.2 s later (the emulator), past [SOS_PAUSE_GRACE_MS]: the pause's check re-fronted over the
 * countdown. As Android's face (design 132: the only face) a pause inside the gesture's window is the mark itself:
 * Android's locked keyguard refuses Recents (P59-1), so nothing a pause-only cover could hide needs the fast re-front
 * there. Never for a pause of ours ([ours]: the pad's ask, our own start).
 */
fun sosMarkAtPause(ours: Boolean, lastScreenOnAtMs: Long?, pausedAtMs: Long, sosAppPresent: Boolean): Boolean =
    !ours && sosGestureLikely(lastScreenOnAtMs, pausedAtMs, sosAppPresent)

/** The log line of a probable SOS (the field logs' evidence of a real one). */
const val SOS_MARK_LINE = "The lock left the front just after a screen-on: probably Emergency SOS"

/**
 * Design 59d N1 (the rc.2 re-check's N1): the face's wake often has a 2-5 ms pause/resume pair (the backstop's new-intent
 * delivery, mostly gone with step C), and [sosMarkAtPause] marked it at the pause - the resume cleared the mark, but the
 * line was in the log at most wakes. E7's L2: a stop's mark logged at once too, so every alarm screen that came up just
 * after a screen-on was logged as a probable SOS before its "alarm" yield. Every mark ([unlogged]) is logged only by a
 * re-front check that yields to it ([action], [sosMarkKept]) - a resume in between, or a call, the emergency flow, an
 * alarm or a VoIP call yielded to first, logs nothing.
 */
fun sosMarkLogDue(unlogged: Boolean, action: RefrontAction): Boolean = unlogged && sosMarkKept(action)

/** A probable SOS is left alone until [untilMs] - never while one of our own screens is in front. */
fun sosFlowNow(untilMs: Long, nowMs: Long, ownScreenInFront: Boolean): Boolean = nowMs < untilMs && !ownScreenInFront

/** The lock left the front [leftFrontAtMs] (elapsed) probably because of the SOS gesture. */
fun sosGestureLikely(lastScreenOnAtMs: Long?, leftFrontAtMs: Long, sosAppPresent: Boolean): Boolean =
    sosAppPresent && lastScreenOnAtMs != null && leftFrontAtMs - lastScreenOnAtMs in 0..SOS_GESTURE_WINDOW_MS

/**
 * Bug 25b-B: at a screen-off the lock is started first; the rest of the screen-off's work (the
 * update fence and self-update wait, the cached policy's re-check, the status-bar heal) runs this
 * much later, so the lock's creation - which waits for the main thread - comes first and nothing of
 * ours delays the lock at a quick screen-on (it draws only after the screen-on, design 32).
 */
const val SCREEN_OFF_WORK_DELAY_MS = 400L

/** The deferred screen-off work runs only while the screen is still off (a heal with the screen on
 * would be visible, the self-update wait would start with the phone in use). */
fun screenOffWorkDue(interactive: Boolean): Boolean = !interactive

/** The probable-SOS mark survives a re-front check only when that check yields to it: any other
 * outcome (the lock in front, the screen off, a call, an alarm, a VoIP call) ends it. */
fun sosMarkKept(action: RefrontAction): Boolean = action == RefrontAction.Yield("sos")

/*
 * (4i) The charging glimpse (the owner's Jelly, Android 16, 2026-11-24): a USB plug-in wakes the screen, something tries
 * to start an activity under lock task, Android's own `BlockedAppActivity` takes the front in a task of its own and
 * sleeps at once (the phone is locked) - the glance is paused and stopped within ~0.4 s of the screen-on, so the loss
 * read as a probable Emergency SOS ([sosGestureLikely]) and the face's rule stopped after the "sos" yield (not a fresh
 * loss): Android's own lock screen until the next screen cycle.
 *
 * The fix, and the SOS guarantee (code QA): only the screen-on that is the power change's own wake ([powerWokeScreen]:
 * it ends a dark spell of at least [POWER_WAKE_DARK_MS] and comes from [POWER_WAKE_BEFORE_MS] before to
 * [POWER_WAKE_AFTER_MS] after the change's stamp) is exempt from the SOS rule. The SOS gesture's presses are a fraction
 * of a second apart, so a press-SOS's screen-on ends a short dark spell and keeps its mark - whatever order the
 * broadcast came in (glance-replug's code QA: the stamp can be ~0.5 s late, so the order alone can't tell). A screen-on by the kid's press 2-3 s before a plug-in can't be told from a press-SOS
 * whose screen comes up with the plug-in: the SOS rule wins there (the glimpse stays possible in that narrow case). The
 * power change then looks once ([powerRecheck]) - a fresh loss through the same rule ([refrontAction]), so the kid's own
 * path to Android's PIN pad ([androidLossOurs]), the exempt screens and the cap ([ANDROID_REFRONT_CAP]) all hold.
 * glance-replug (the owner's log, 2026-11-26): a power change's own loss has a re-front budget of its own
 * ([FaceRefronts]) - three plug-ins on one screen-on each get the glance back. PLAN 1o (2026-11-28): the tag is the
 * screen-on's, kept until its screen-off ([powerWakeTag]) - an unplug's wake stays one when a re-plug follows.
 */

/** The power change's stamp may come this long after its screen-on: the two are reordered (300 ms, as before), and the
 * broadcast reaches us up to ~0.5 s late - glance-replug's emulator runs, Android 14 and 16: a plug-in in the dark
 * `scheduled +500ms`/`+501ms`, and with the wake right after it +24..+350 ms (the deferral ends once we are in front).
 * Only a screen-on that ends a long dark spell is the change's ([POWER_WAKE_DARK_MS]); a single press's wake up to this
 * long before the stamp can't be told from it (the SOS gesture's last screen-on ends a short one) - nor can a press-SOS
 * that starts in the dark ([powerWakeTag]). This constant alone narrows that: the stamp's lateness after the plug-in's
 * own wake measured +24..+350 ms on the emulator (D1'), ~+500 ms from the broadcast once the glance lost the front. */
const val POWER_WAKE_BEFORE_MS = 800L

/** glance-replug's code QA: the power change's wake ends a dark spell at least this long (or no screen-off was seen in
 * this process). The SOS gesture's presses are a fraction of a second apart: its screen-ons end a short one. */
const val POWER_WAKE_DARK_MS = 1_000L

/** The power change's wake may come this long after its broadcast. */
const val POWER_WAKE_AFTER_MS = 2_000L

/** The power change's own look at the glance, this long after the broadcast: the blocked start's pause and stop are
 * over by then (~0.9 s in the owner's log). Once per change - its re-front spends the change's budget ([FaceRefronts]):
 * a look that yields (a call, the alarm) takes none, and the yield's own rechecks are no fresh loss. */
const val POWER_RECHECK_MS = 1_000L

/** A loss of the glance this close around the power change ([POWER_LOSS_BEFORE_MS] before, [POWER_LOSS_AFTER_MS] after)
 * is the blocked start's. The change is stamped when the broadcast reaches us ([PinLockRuntime]'s receiver), and once
 * the glance has lost the front Android's broadcast queue delivers it ~500 ms late (glance-replug's emulator run,
 * Android 14 and 16: `scheduled +500ms` in `dumpsys activity broadcasts history` - a normal broadcast to a process that
 * isn't in the foreground): a pause up to 300 ms before the change, stamped ~500 ms later still, counts. */
const val POWER_LOSS_BEFORE_MS = 1_000L
const val POWER_LOSS_AFTER_MS = 1_500L

/** The loss at [lostAtMs] is the power change's at [powerAtMs] ([POWER_LOSS_BEFORE_MS] .. [POWER_LOSS_AFTER_MS]). */
fun powerLossAround(powerAtMs: Long, lostAtMs: Long?): Boolean =
    lostAtMs != null && lostAtMs - powerAtMs in -POWER_LOSS_BEFORE_MS..POWER_LOSS_AFTER_MS

/**
 * The screen-on at [screenOnAtMs] was the power change's own wake stamped at [powerAtMs] (elapsed ms): from
 * [POWER_WAKE_BEFORE_MS] before to [POWER_WAKE_AFTER_MS] after the stamp, and it ended a dark spell of at least
 * [POWER_WAKE_DARK_MS] since the last screen-off ([screenOffAtMs]; none seen = a long one). A screen-off after the
 * screen-on ends the tag. Not the stamp's order (glance-replug's code QA): the broadcast can reach us ~0.5 s late, so a
 * press-SOS's screen-on can come after the stamp although its plug-in came first - its short dark spell tells it.
 */
fun powerWokeScreen(powerAtMs: Long?, screenOnAtMs: Long?, screenOffAtMs: Long?): Boolean {
    if (powerAtMs == null || screenOnAtMs == null) return false
    if (screenOnAtMs - powerAtMs !in -POWER_WAKE_BEFORE_MS..POWER_WAKE_AFTER_MS) return false
    return screenOffAtMs == null || screenOnAtMs - screenOffAtMs >= POWER_WAKE_DARK_MS
}

/**
 * PLAN 1o (the owner's Jelly, Android 16, 2026-11-28: an unplug woke the screen, a re-plug 1.3 s later): the screen-on's
 * power-wake tag, decided for the screen-on and kept for the rest of it. [tagged] is the tag so far (`false` from each
 * screen-off and set anew at each screen-on, from the last stamp); each power change stamped at [powerAtMs] may set it
 * ([powerWokeScreen] against the screen-on at [screenOnAtMs] and the screen-off before it at [screenOffAtMs]) and never
 * clears it. Before, [powerWokeScreen] read only the latest stamp, so the re-plug's stamp 1.3 s after the unplug's wake
 * un-tagged it and the charging dialog's loss read as a probable SOS. A press-SOS from a lit screen keeps its mark: the
 * press that turned the screen off ended any earlier tag, and the next press's screen-on ends a short dark spell
 * ([POWER_WAKE_DARK_MS]), so no stamp tags it.
 *
 * Not told apart (PLAN 1o's code QA M, open - the owner's choice): a press-SOS that starts in the dark. Press 1's
 * screen-on ends a long dark spell (the rest are swallowed, the screen stays on), so a power change stamped from
 * [POWER_WAKE_AFTER_MS] before it to [POWER_WAKE_BEFORE_MS] after it tags it as the change's wake: no SOS mark, the
 * glance is re-fronted over the SOS screen. Since 1o the tag stays - before, a later stamp outside that window un-tagged
 * it again. A plug-in that woke the screen itself is no such case (press 1 turns the screen off, press 2's spell is
 * short); a stamp after the press's screen-on is, and only [POWER_WAKE_BEFORE_MS] narrows it.
 */
fun powerWakeTag(tagged: Boolean, powerAtMs: Long?, screenOnAtMs: Long?, screenOffAtMs: Long?): Boolean =
    tagged || powerWokeScreen(powerAtMs, screenOnAtMs, screenOffAtMs)

/** The screen-on [sosGestureLikely] reads: none when the screen-on is a power change's own wake ([powerWake],
 * [powerWakeTag]). */
fun sosScreenOn(lastScreenOnAtMs: Long?, powerWake: Boolean): Long? = lastScreenOnAtMs?.takeUnless { powerWake }

/** What the power change's look does ([powerRecheck]). */
data class PowerRecheck(
    /** A probable-SOS mark set before the broadcast came, by the power change's own wake, ends. */
    val clearSosMark: Boolean,
    /** The glance lost the front to the blocked start: the re-front check runs now, as a fresh loss. */
    val freshLoss: Boolean,
)

/**
 * The power change's look ([POWER_RECHECK_MS] after the broadcast at [powerAtMs]): only while LOCKED ([locked]) with the
 * glance not in front ([lockResumed]) and lost at [lostAtMs] around the change ([POWER_LOSS_BEFORE_MS] ..
 * [POWER_LOSS_AFTER_MS]) - a loss from before (the kid's own PIN pad, a yield that ended into the platform's screen, the
 * cap reached) is left as the rule left it. A probable-SOS mark ([sosMarked]) wins unless the screen-on behind it was
 * the change's own wake ([powerWake]: the screen-on's tag, [powerWakeTag]). The check itself decides the rest (screen
 * on, Android locked, ours, the exemptions, the cap). PLAN 1o's code QA L1: the look trusts the tag - a tagged screen-on
 * never sets a mark ([sosScreenOn] is `null` for it), so a mark with [powerWake] is one set before a late stamp tagged
 * the screen-on, and the look clears it. A new way to set a mark must keep that.
 */
fun powerRecheck(locked: Boolean, lockResumed: Boolean, powerAtMs: Long, lostAtMs: Long?, powerWake: Boolean, sosMarked: Boolean): PowerRecheck {
    val fresh = locked && !lockResumed && powerLossAround(powerAtMs, lostAtMs) && (!sosMarked || powerWake)
    return PowerRecheck(clearSosMark = fresh && sosMarked, freshLoss = fresh)
}
