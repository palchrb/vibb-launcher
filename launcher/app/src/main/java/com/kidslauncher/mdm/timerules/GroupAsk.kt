package com.kidslauncher.mdm.timerules

import com.kidslauncher.mdm.ui.LockAsk
import com.kidslauncher.mdm.ui.lockAsk

/*
 * Design 153 §4.2: when an app group's sheet offers "Be om mer tid" - pure, `GroupAskTest` (the contract's
 * `group_states` rows). The block is design 100's time-rule screen block (`lockAsk`), for one group.
 */

/** The group sheet's ask block (design 153 §4.2): design 100's [LockAsk], or `null` - no block. Only for a group a yes
 * would open ([GroupState.askable]: used up, or a 0 day that can be counted, §3a) that no pause lifts, while the phone
 * is unlocked by every rule and the budget ([phoneLocked]: the sheet can't be reached then - a stale sheet's guard,
 * Q3 (a)), outside the pause and the override ([windowOpen]) and enrolled. [note] is the screen's
 * ([NoteSurface.SCREEN]) for the group's own source ([AskSource.Group]). */
fun groupAsk(
    group: GroupState,
    phoneLocked: Boolean,
    windowOpen: Boolean,
    enrolled: Boolean,
    state: RequestState,
    note: AskNote,
): LockAsk? =
    if (!group.askable || group.lifted || phoneLocked || windowOpen || !enrolled) {
        null
    } else {
        lockAsk(ruleInForce = false, budgetToday = true, windowOpen = false, enrolled = true, state = state, note = note)
    }

/** The tap's step for [group] (design 153 §4.2): [AskStep.ASK] only where [groupAsk] shows a button - nothing open and
 * the day's three not used (Idle, or Answered with [RequestState.Answered.canAskAgain]). */
fun groupAskStep(
    group: GroupState,
    phoneLocked: Boolean,
    windowOpen: Boolean,
    enrolled: Boolean,
    state: RequestState,
): AskStep =
    if (group.askable && !group.lifted && !phoneLocked && !windowOpen && enrolled &&
        (state == RequestState.Idle || (state is RequestState.Answered && state.canAskAgain))
    ) {
        AskStep.ASK
    } else {
        AskStep.IGNORE
    }
