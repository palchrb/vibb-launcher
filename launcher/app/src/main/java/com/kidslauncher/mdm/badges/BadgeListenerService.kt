package com.kidslauncher.mdm.badges

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.kidslauncher.mdm.calls.ElementMissedCallStore
import com.kidslauncher.mdm.calls.ElementPost

/**
 * Counts unread notifications per app for the home-grid badges ([badgeCounts]) and, since handy
 * step 11, applies the notification auto-cancel rule ([nagVerdict]): another app's nag whose tap
 * would open a screen outside the kiosk is cancelled (snoozed past the re-post budget). For those
 * it reads only the package, channel id, category, flags and `number`. Since design 15 one more
 * reader, [ElementDmReader], looks at Element X's notifications only: their tag (the room ID), the
 * messaging person's key and the senders' keys (MXIDs) and the group flag, to learn a phone-book
 * contact's DM room - kept only in CE prefs ([com.kidslauncher.mdm.calls.ElementRoomStore]).
 * Since design 17 [VoipCallReader] reads call-shaped notifications (category, channel, flags and
 * the call intents, never text) for VoIP calls over the PIN lock. Since design 25 [GlanceReader] -
 * the one reader of names and texts, only of the apps the parent ticked for the lock's glance page,
 * kept in memory only ([GlanceStore]) - gets every post with its ranking, every removal, ranking
 * update, connect and disconnect; this class itself still reads none of it. Since design 42
 * [ClockReader] reads the title and text of the pinned clock app's ongoing notification (its timer).
 * Since bug 2026-11-02 [AlarmNoticeReader] reads whether a notification is a ringing alarm (category, ongoing, a
 * full-screen intent - never its text, extras or actions) for the alarm's yield over the PIN lock, and keeps a
 * ringing one's full-screen intent for the lock to bring the ringing screen back.
 * Since round L5 [ElementDmReader] also names the contact of a missed Element X call (the same facts plus the
 * category), kept by the notification's key in [ElementMissedCallStore]'s memory for the contact card and badges.
 * Here: never titles, names or message bodies, and no key, tag or MXID is ever logged or reported
 * ([NotificationRuleRuntime] keeps package + channel counts only). Needs notification-listener
 * access, granted with adb at provisioning (see [BadgeStore.accessGranted]); without it Android
 * never binds this service: no badges, no auto-cancel, no learned rooms. Not direct-boot-aware.
 */
class BadgeListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        NotificationRuleRuntime.attach(this)
        // Design 106 §3.3: Siste's record of the missed Element X calls follows the memory store's changes.
        com.kidslauncher.mdm.calls.ElementCallLogStore.attach(this)
        ElementMissedCallStore.attach(elementSweep)
        ClockReader.attach { keys -> activeOrNull(keys) }
        AlarmNoticeReader.attach { keys -> activeOrNull(keys) }
        sweep()
        GlanceReader.connected(this)
        // Design 114 §4.1: notification access is a setup step - the PWA hears of a change at once (code QA L9: only a
        // change, not every rebind at a process start).
        com.kidslauncher.mdm.setup.SetupReadings.listenerChanged(applicationContext, connected = true)
    }

    override fun onListenerDisconnected() {
        NotificationRuleRuntime.detach(this)
        ElementMissedCallStore.detach(elementSweep)
        BadgeStore.update(emptyMap())
        ElementMissedCallStore.cleared()
        VoipCallReader.disconnected(this)
        GlanceReader.disconnected()
        ClockReader.disconnected()
        AlarmNoticeReader.disconnected()
        com.kidslauncher.mdm.setup.SetupReadings.listenerChanged(applicationContext, connected = false)
    }

    override fun onDestroy() {
        NotificationRuleRuntime.detach(this)
        ElementMissedCallStore.detach(elementSweep)
        // The clock reader's lookup holds this instance: a destroy without the disconnect drops it too.
        ClockReader.disconnected()
        AlarmNoticeReader.disconnected()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn?.let {
            com.kidslauncher.mdm.lock.FrontProbe.notification(it, posted = true)
            ElementDmReader.learn(this, it)
            // After the learning: a room this post teaches is known (round L5).
            ElementMissedCallStore.posted(elementPost(it))
            VoipCallReader.posted(this, it)
            ClockReader.posted(it)
            AlarmNoticeReader.posted(it)
            applyRule(it, null)
        }
        recount()
    }

    /** The framework calls this one (its default calls the one-argument form above); the glance
     * reader gets the ranking of the same post - a suspended app's new notification is no row (QA
     * Medium 1). */
    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        super.onNotificationPosted(sbn, rankingMap)
        sbn?.let {
            GlanceReader.posted(this, it, rankingMap)
            // Ours back in the shade (a snooze ended): the glance page learns it again (design 25).
            if (it.packageName == packageName && it.id == com.kidslauncher.mdm.MISSED_CALL_NOTIFICATION_ID) {
                com.kidslauncher.mdm.calls.MissedCallNotifier.postedToShade(this)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn?.let {
            com.kidslauncher.mdm.lock.FrontProbe.notification(it, posted = false)
            ElementMissedCallStore.removed(it.key)
            VoipCallReader.removed(this, it)
            ClockReader.removed(it)
            AlarmNoticeReader.removed(it)
            GlanceReader.removed(it)
            // Our missed-call notification left the shade (snoozed, cancelled by the system): the
            // glance page shows what it shows (design 25 QA Low 9).
            if (it.packageName == packageName && it.id == com.kidslauncher.mdm.MISSED_CALL_NOTIFICATION_ID) {
                com.kidslauncher.mdm.calls.MissedCallNotifier.removedFromShade(this)
            }
        }
        recount()
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) {
        super.onNotificationRankingUpdate(rankingMap)
        GlanceReader.rankingUpdate(rankingMap)
    }

    /** Learns from and applies the rule to every active notification (connect, and after a
     * policy change), then recounts. */
    internal fun sweep() {
        val active = activeOrNull() ?: return
        active.forEach { ElementDmReader.learn(this, it) }
        ElementMissedCallStore.swept(active.map { elementPost(it) })
        VoipCallReader.connected(this, active)
        ClockReader.connected(active)
        AlarmNoticeReader.connected(active)
        if (NotificationRuleRuntime.policy != null) active.forEach { applyRule(it, active) }
        recount()
    }

    /** Main thread: only the cached [NotificationRuleRuntime.policy], no PackageManager work.
     * [active]: the active notifications if already read (a summary needs its group's children). */
    private fun applyRule(sbn: StatusBarNotification, active: List<StatusBarNotification>?) {
        val facts = try {
            facts(sbn)
        } catch (e: Exception) {
            // The 2026-10-27 diagnostic: every silent return names itself (package and channel only).
            val channel = runCatching { sbn.notification.channelId }.getOrNull()
            NotificationRuleRuntime.keptFactsFailed(sbn.packageName, channel, e.javaClass.simpleName)
            return
        }
        val policy = NotificationRuleRuntime.policy
        when (val verdict = nagVerdict(facts, policy)) {
            is NagVerdict.Keep -> {
                NotificationRuleRuntime.kept(facts, verdict.reason, policy)
                return
            }
            NagVerdict.Cancel -> {}
        }
        if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) {
            // Cancelling a summary takes its non-ongoing children with it (qa-11-code #6). The
            // group key stays in memory here - never logged or reported. Children that can't be
            // read keep the summary - and say so (qa-nf-keep-log-code Q-1: GMS groups its nags).
            val children = (active ?: activeOrNull() ?: run { NotificationRuleRuntime.keptActiveUnreadable(facts); return })
                .filter { it.key != sbn.key && it.groupKey == sbn.groupKey && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
                .mapNotNull { child -> runCatching { facts(child) }.getOrNull()?.let { it to nagVerdict(it, policy) } }
            if (!groupSummaryCancellable(children)) {
                NotificationRuleRuntime.keptGroupChild(facts)
                return
            }
        }
        try {
            when (NotificationRuleRuntime.act(facts)) {
                NagAction.CANCEL -> {
                    cancelNotification(sbn.key)
                    // Did the cancel take? Android 15/16 can refuse a listener's cancel (the 2026-10-27 diagnostic).
                    NotificationRuleRuntime.checkAfterCancel(this, sbn.key, sbn.postTime, facts)
                }
                NagAction.SNOOZE -> snoozeNotification(sbn.key, NAG_SNOOZE_MS)
            }
        } catch (e: Exception) {
            // Unbound in between, or the platform refused (lifetime-extended). Never the key in the log;
            // under the filter's one tag (qa-nf-keep-log-code Q-4).
            NotificationRuleRuntime.removeFailed(facts, e)
        }
    }

    /** Round L5: the call rules changed the Element contacts - every active notification judged again. */
    private val elementSweep: () -> Unit = {
        activeOrNull()?.let { active -> ElementMissedCallStore.swept(active.map { elementPost(it) }) }
    }

    /** Round L5: the key, the missed call's contact (null for every other notification) and the post time - memory only. */
    private fun elementPost(sbn: StatusBarNotification) =
        ElementPost(sbn.key, ElementDmReader.missedCallContact(this, sbn), sbn.postTime)

    private fun facts(sbn: StatusBarNotification): NotificationFacts {
        val notification = sbn.notification
        return NotificationFacts(
            packageName = sbn.packageName,
            // The app's own channel - never the Ranking's conversation channel or a shortcut id.
            channelId = notification.channelId,
            category = notification.category,
            ongoing = sbn.isOngoing,
            clearable = sbn.isClearable,
            fullScreenIntent = notification.fullScreenIntent != null,
            insistent = notification.flags and Notification.FLAG_INSISTENT != 0,
        )
    }

    private fun activeOrNull(): List<StatusBarNotification>? = try {
        activeNotifications.orEmpty().toList()
    } catch (e: Exception) {
        // Thrown when called before the listener is connected or after it was unbound.
        Log.w("BadgeListener", "Couldn't read active notifications", e)
        null
    }

    /** Only the notifications of [keys] still active (the clock reader's check of its own keys,
     * design 42's fix 2026-10-21); null when the listener can't answer. */
    private fun activeOrNull(keys: Array<String>): List<StatusBarNotification>? = try {
        // Null (not bound, or a RemoteException the service caught) stays null: no answer, never "nothing active".
        getActiveNotifications(keys)?.filterNotNull()
    } catch (e: Exception) {
        Log.w("BadgeListener", "Couldn't read active notifications: ${e.javaClass.simpleName}")
        null
    }

    /** The post time of [key]'s notification if it is still active - `null` when gone or when the
     * listener can't answer (the post-cancel check, [NotificationRuleRuntime.checkAfterCancel]). */
    internal fun activePostTime(key: String): Long? = activeOrNull(arrayOf(key))?.firstOrNull { it.key == key }?.postTime

    private fun recount() {
        val active = activeOrNull() ?: return
        BadgeStore.update(
            badgeCounts(
                active.map {
                    NotificationInfo(
                        packageName = it.packageName,
                        ongoing = it.isOngoing,
                        clearable = it.isClearable,
                        groupSummary = it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                        number = it.notification.number,
                        mediaSession = isMediaNotification(it.notification),
                    )
                },
                ownPackage = packageName,
            )
        )
    }
}
