package com.kidslauncher.mdm.timerules

import android.content.Context
import android.util.Log
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.server.AnchorNotice
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.ui.LockAsk
import com.kidslauncher.mdm.ui.lockAsk
import java.time.LocalDate

private const val LOG_TAG = "TimeAsk"

/**
 * The one request path (design 100 §8.4): the anchor's "Be om mer tid" (`TimeAskReceiver`), Snarveier's Mer tid disc
 * (`ShortcutsRuntime.askForTime`) and the time-rule screen's "Be om mer tid" / "Spør igjen" (`LockActivity`) all ask
 * here, and nothing else calls [TimeRequests.ask]. `askStep` decides again inside, so a stale notification or screen
 * can't ask twice.
 */
object TimeAsk {
    /** The pause or the offline override is open: no time part, no ask. */
    fun windowOpen(): Boolean = OfflineOverride.isActive() || RestrictionsPause.isActive()

    /**
     * A tap: a fresh snapshot, a PENDING record when `askStep` says so, the notice at once ("Spurt kl. 14:02 · sender
     * …"), then - only for a new request - the boundary alarm (the note's 15-second mark, QA R2-L3) and a sync that
     * posts it. Any thread; never throws. True when a request was made.
     */
    fun askNow(context: Context): Boolean {
        val app = context.applicationContext
        return try {
            val snap = TimeRulesRuntime.snapshot(app, currentPolicyDecision().policy)
            val asked = TimeRequests.ask(app, LauncherPreferences.mdm().enrolled(), windowOpen(), snap)
            AnchorNotice.refresh(app, snap)
            if (asked) {
                TimeRuleAlarm.schedule(app)
                SyncRunner.request(app, "time_request")
            }
            asked
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The request for more time failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Design 153 §4.2: the app group sheet's tap - the group's one request path, beside [askNow]. A fresh snapshot, a
     * PENDING record for [groupId] when `groupAskStep` says so, the notice's listeners told (the open sheet re-renders
     * from the record: "Spurt kl. 14:02 · sender …"), then - only for a new request - a sync that posts it. No boundary
     * alarm: its note instants are the shade's (screen time); the sheet re-renders at its own 15-second mark. Any
     * thread; never throws. True when a request was made.
     */
    fun askGroupNow(context: Context, groupId: Long): Boolean {
        val app = context.applicationContext
        return try {
            val snap = TimeRulesRuntime.snapshot(app, currentPolicyDecision().policy)
            val asked = TimeRequests.askGroup(app, groupId, LauncherPreferences.mdm().enrolled(), windowOpen(), snap)
            AnchorNotice.refresh(app, snap)
            if (asked) SyncRunner.request(app, "time_request")
            asked
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The request for more time for an app group failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Design 156 D6: whether "Be om innlogging" is offered now - every input read fresh. */
    private fun loginOffered(context: Context, snap: TimeRulesRuntime.Snapshot): Boolean {
        val policy = currentPolicyDecision().policy
        val role = com.kidslauncher.mdm.logins.loginRoleOf(policy?.loginBrowser, policy?.allowlist)
        return com.kidslauncher.mdm.logins.loginAskOffered(
            com.kidslauncher.mdm.logins.LoginAskInputs(
                roleOn = role is com.kidslauncher.mdm.logins.LoginRole.On,
                roleReady = com.kidslauncher.mdm.server.BrowserConfig.roleReady(context, role),
                hosts = (role as? com.kidslauncher.mdm.logins.LoginRole.On)?.hosts.orEmpty(),
                asks = policy?.loginBrowser?.asks == true,
                gateOn = com.kidslauncher.mdm.logins.LinkGateRuntime.enabled(context),
                roleHeld = com.kidslauncher.mdm.logins.LinkGateRuntime.roleHeld(context),
                lifted = windowOpen(),
                timeLocked = snap.lock.locked,
                updateWindow = com.kidslauncher.mdm.play.PlayRuntime.updateWindowActive(context),
                windowOpen = com.kidslauncher.mdm.logins.LoginWindow.isOpen(context),
                enrolled = LauncherPreferences.mdm().enrolled(),
            ),
        )
    }

    /** Design 156 §3: the Kid Settings card now - [card] (`null`: no card) and its note's words source. */
    data class LoginCardNow(val card: com.kidslauncher.mdm.logins.LoginCard?, val note: AskNote)

    /** The Kid Settings login card for a fresh snapshot (the note the screen's, today's answer). Never throws. */
    fun loginCardFor(context: Context): LoginCardNow = try {
        val app = context.applicationContext
        val snap = TimeRulesRuntime.snapshot(app, currentPolicyDecision().policy)
        val state = TimeRequests.loginState(app, snap.ledger?.day, snap.policy)
        val note = askNote(state, snap.policy, snap.clocks.wallMs, NoteSurface.SCREEN, dayStart(snap), AskSource.Login)
        val full = currentPolicyDecision().policy
        val card = com.kidslauncher.mdm.logins.loginCard(
            loginOffered(app, snap), com.kidslauncher.mdm.logins.LoginWindow.modeEndsMs(app), state,
            asksOpen = com.kidslauncher.mdm.logins.loginAsksOpen(full?.loginBrowser, full?.allowlist),
        )
        LoginCardNow(card, note)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "The login card couldn't be read: ${e.javaClass.simpleName}")
        LoginCardNow(null, AskNote.None)
    }

    /**
     * Design 156 §3: the card's tap ("Be om innlogging", "Spør igjen") - a fresh snapshot, D6 read again, a PENDING login
     * record when [com.kidslauncher.mdm.logins.loginAskStep] says so (the card's listeners told), then a sync that posts
     * it. Any thread; never throws. True when a request was made.
     */
    fun askLoginNow(context: Context): Boolean {
        val app = context.applicationContext
        return try {
            val snap = TimeRulesRuntime.snapshot(app, currentPolicyDecision().policy)
            val asked = TimeRequests.askLogin(app, loginOffered(app, snap), snap.ledger?.day, snap.clocks.wallMs, snap.policy)
            if (asked) SyncRunner.request(app, "login_request")
            asked
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The login ask failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Design 153 §4.3: what a group's sheet shows - the [group] now, its [ask] block ([groupAsk]) and its [note] (the
     * screen's, no time limit, for the group's own answer and gifts), at the snapshot's [nowMs]. */
    data class GroupSheet(val group: GroupState, val ask: LockAsk?, val note: AskNote, val nowMs: Long)

    /** [snap]'s group [groupId] as its sheet shows it; `null`: not in the policy any more. */
    fun groupSheetFor(context: Context, snap: TimeRulesRuntime.Snapshot, groupId: Long): GroupSheet? {
        val group = snap.groups.firstOrNull { it.id == groupId } ?: return null
        val state = TimeRequests.groupState(context, groupId, snap.ledger?.day, snap.policy)
        val note = askNote(state, snap.policy, snap.clocks.wallMs, NoteSurface.SCREEN, dayStart(snap), AskSource.Group(groupId))
        return GroupSheet(group, groupAsk(group, snap.lock.locked, windowOpen(), LauncherPreferences.mdm().enrolled(), state, note), note, snap.clocks.wallMs)
    }

    /** The ledger day's start in the snapshot's zone (a gift of today on the screen's note), `null` without a day. */
    private fun dayStart(snap: TimeRulesRuntime.Snapshot): Long? = try {
        snap.ledger?.day?.let { LocalDate.parse(it).atStartOfDay(snap.zone).toInstant().toEpochMilli() }
    } catch (e: Exception) {
        null
    }

    /**
     * The time-rule screen's ask block for [snap] ([lockAsk]): [ruleInForce] the screen names a rule (D4: the used-up
     * budget's screen only); the note with no time limit (D12, `NoteSurface.SCREEN`), a gift of today counted from the
     * ledger day's start in the snapshot's zone.
     */
    fun lockAskFor(context: Context, snap: TimeRulesRuntime.Snapshot, ruleInForce: Boolean): LockAsk? {
        val state = TimeRequests.state(context, snap)
        val dayStart = dayStart(snap)
        val note = askNote(state, snap.policy, snap.clocks.wallMs, NoteSurface.SCREEN, dayStart)
        return lockAsk(
            ruleInForce,
            budgetToday = snap.budget?.effectiveMinutes != null,
            windowOpen = windowOpen(),
            enrolled = LauncherPreferences.mdm().enrolled(),
            state = state,
            note = note,
        )
    }
}
