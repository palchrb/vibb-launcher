package com.kidslauncher.mdm.timerules

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TaskStackBuilder
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.kidslauncher.mdm.NOTIFICATION_CHANNEL_SCREEN_TIME
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.SCREEN_TIME_NOTIFICATION_ID
import com.kidslauncher.mdm.createScreenTimeChannel
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.BootClock
import com.kidslauncher.mdm.server.KidModeEnforcer
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.MdmApi
import com.kidslauncher.mdm.server.RestrictionsPause
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.server.dto.ScreenDay
import com.kidslauncher.mdm.server.dto.ScreenDaysBody
import com.kidslauncher.mdm.ui.kidsettings.KidSettingsActivity
import com.kidslauncher.mdm.ui.kidsettings.ScreenTimeActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

private const val LOG_TAG = "ScreenUseHistory"

/** D13: the store's file, in credential-protected storage. */
private const val STORE_FILE = "screen_time_days.json"

/** D11: an empty day's read past its end, looking for the start-up after it, reaches at most this far. */
private const val AFTER_READ_MS = 48L * 60 * 60_000L

/** One counted day in the store (D13): its wire form, whether Android's record covered it (D11: an unknown day is
 * kept only so it isn't read again, never sent or shown) and its send state (D12). */
@Serializable
data class StoredScreenDay(val day: ScreenDay, val known: Boolean = true, val send: SendState = SendState())

/** The store (D13): the counted days of the last [KEEP_DAYS], the chain at the newest one's end (D4), `history_from`
 * (D8) and the week the kid's notice was posted for (D21). */
@Serializable
data class ScreenStore(
    val days: List<StoredScreenDay> = emptyList(),
    val chain: DayChain? = null,
    val historyFrom: Long? = null,
    val kidNotifiedWeek: String? = null,
)

/**
 * Design 161 §4.1: the Android side of the screen time history - the reads (one at a time, off the main thread), the
 * store (D13), the send (D12, after each sync's status report), and the kid's Monday notice (D21). Each finished day is
 * counted once from Android's usage events ([screenUse]), chained from the day before; a read without usage access on
 * both sides, or one that throws, counts nothing and stops the pass (D10) - the next sync tries again.
 */
object ScreenUseHistory {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val storeLock = Any()
    private val countLock = Any()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "screen-use") }

    private fun file(context: Context) = AtomicFile(File(context.applicationContext.noBackupFilesDir, STORE_FILE))

    /** The store; an empty one when there is none or it doesn't read (re-counted from Android's record, D9). */
    fun read(context: Context): ScreenStore = synchronized(storeLock) {
        val f = file(context)
        if (!f.baseFile.exists()) return ScreenStore()
        try {
            json.decodeFromString(ScreenStore.serializer(), f.readFully().decodeToString())
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The store didn't read: ${e.javaClass.simpleName}")
            ScreenStore()
        }
    }

    /** [change] applied to the store and written; `false` when the write failed (nothing changed, D13). */
    private fun update(context: Context, change: (ScreenStore) -> ScreenStore): Boolean = synchronized(storeLock) {
        val f = file(context)
        val next = change(read(context))
        val out = try {
            f.startWrite()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The store wasn't written: ${e.javaClass.simpleName}")
            return false
        }
        try {
            out.write(json.encodeToString(ScreenStore.serializer(), next).toByteArray(Charsets.UTF_8))
            f.finishWrite(out)
            true
        } catch (e: Exception) {
            f.failWrite(out)
            Log.w(LOG_TAG, "The store wasn't written: ${e.javaClass.simpleName}")
            false
        }
    }

    /** A new enrollment (D13): the old one's days go. */
    fun clear(context: Context) {
        synchronized(storeLock) { file(context).delete() }
        ScreenTimeToday.reset()
        cancelNotice(context)
    }

    /** D8: `history_from` written once - at the first sync with an accepted policy outside the setup hold, from the
     * hold's end when there was one. */
    fun noteHistoryStart(context: Context, policyAccepted: Boolean) {
        if (!policyAccepted || RestrictionsPause.holdActive() || read(context).historyFrom != null) return
        val now = System.currentTimeMillis()
        val ended = RestrictionsPause.holdEndedElapsedMs
        val from = if (ended == Long.MIN_VALUE) now else minOf(now, now - (SystemClock.elapsedRealtime() - ended))
        update(context) { if (it.historyFrom == null) it.copy(historyFrom = from) else it }
    }

    /** The policy's groups now (D15), each with its apps. */
    private fun groups(): List<FoldGroup> =
        KidModeEnforcer.timePolicyOf(currentPolicyDecision().policy)?.groups.orEmpty().map { FoldGroup(it.id, it.apps.toSet()) }

    /** D24: no secure lock on the phone - the screen on counts as unlocked. */
    internal fun noKeyguard(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == false

    /** Package reads that see an app the device owner hid too. */
    internal val hiddenToo: android.content.pm.PackageManager.ApplicationInfoFlags =
        android.content.pm.PackageManager.ApplicationInfoFlags.of(android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong())

    /** The phone's label for [pkg] (D14), `null` when it has none. */
    internal fun labelOf(context: Context, pkg: String): String? = try {
        // Code QA L4: an app the device owner hides (Chrome outside a login window) keeps its label.
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, hiddenToo)).toString()
    } catch (e: Exception) {
        null
    }

    /** A read of `[from, to)` with the access checked before and after (D10); `null` when it can't be used. */
    internal fun readChecked(context: Context, from: Long, to: Long): List<UsageEv>? {
        val before = UsageAccess.granted(context)
        val events = try {
            AppGroupUsage.readEvents(context, from, to)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Usage events unreadable: ${e.javaClass.simpleName}")
            null
        }
        val after = UsageAccess.granted(context)
        return if (readOutcome(before, after, events != null) == ReadOutcome.APPLY) events else null
    }

    /**
     * D4, D9: every finished, uncounted day counted, oldest first (blocking; never on the main thread). A read that
     * can't be used or a store write that fails ends the pass: the day is counted again next time.
     */
    fun countDue(context: Context, keepGoing: () -> Boolean = { true }) = synchronized(countLock) {
        val app = context.applicationContext
        val historyFrom = read(app).historyFrom ?: return@synchronized
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val counted = read(app).days.map { LocalDate.parse(it.day.day) }.toSet()
        val boot = BootClock.bootCount()
        val groups = groups()
        for (date in dueDays(now, zone, counted, historyFrom)) {
            // Code QA M: a cancelled sync stops between two days (each day's read is one binder call).
            if (!keepGoing()) return@synchronized
            val chain = read(app).chain
            val window = dayWindow(date, zone, chain?.endMs, historyFrom)
            if (window == null) {
                // D5: a date counted already (flying east) or before history: kept as not known, so never read again.
                if (!update(app) { it.withDay(StoredScreenDay(emptyDay(date), known = false, send = SendState(sent = true)), today(now, zone)) }) return@synchronized
                continue
            }
            val plan = dayRead(window, chain)
            val events = readChecked(app, plan.queryFrom, plan.to) ?: return@synchronized
            val use = screenUse(rekey(events, app.packageName), plan, if (plan.first) FoldCarry() else chain!!.carry,
                noKeyguard(app), if (plan.first) emptyList() else chain!!.recent)
            val offBefore = !plan.first && chain?.off == true
            val offStart = offAt(events, window.startMs, offBefore)
            val inside = events.any { it.timeMs >= window.startMs && it.timeMs < window.endMs }
            val after = if (!inside && offStart) {
                readChecked(app, window.endMs, minOf(now - SETTLE_MS, window.endMs + AFTER_READ_MS)) ?: return@synchronized
            } else {
                emptyList()
            }
            val known = knownDay(events, window, offStart, after)
            val day = if (known) {
                dayOf(date, spanMs(use.total), use.front.mapValues { spanMs(it.value) }, groups, { labelOf(app, it) })
            } else {
                emptyDay(date)
            }
            val next = DayChain(window.endMs, use.carry, use.recent, boot, offAt(events, window.endMs, offBefore))
            Log.i(LOG_TAG, "Counted $date: ${if (plan.first) "after a gap" else "chained"}, ${day.totalS} s, known $known")
            val stored = StoredScreenDay(day, known, SendState(sent = !known))
            if (!update(app) { it.withDay(stored, today(now, zone)).copy(chain = next) }) return@synchronized
        }
    }

    private fun today(now: Long, zone: ZoneId): LocalDate = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()

    private fun emptyDay(date: LocalDate) = ScreenDay(date.toString(), 0, emptyList(), emptyList(), 0)

    /** [day] in the store, the days older than [KEEP_DAYS] dropped. */
    private fun ScreenStore.withDay(day: StoredScreenDay, today: LocalDate): ScreenStore {
        val oldest = today.minusDays(KEEP_DAYS)
        val kept = (days.filter { it.day.day != day.day.day } + day)
            .filter { !LocalDate.parse(it.day.day).isBefore(oldest) }
            .sortedBy { it.day.day }
        return copy(days = kept)
    }

    /**
     * Among each sync's cosmetic steps (D12): the due days counted (stopping when the sync is cancelled), then - when
     * the sync's report was taken ([send]) - the unsent ones posted, oldest first, at most [SEND_BATCH] a post. The
     * switch off cancels the kid's notice (§4.3).
     */
    suspend fun countAndSend(context: Context, api: MdmApi, policyAccepted: Boolean, send: Boolean) {
        val app = context.applicationContext
        try {
            withContext(Dispatchers.IO) {
                noteHistoryStart(app, policyAccepted)
                val job = coroutineContext[kotlinx.coroutines.Job]
                countDue(app) { job?.isActive != false }
            }
            if (!kidSwitchOn()) cancelNotice(app)
            if (send) send(app, api)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Count and send failed: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun send(context: Context, api: MdmApi) {
        val store = withContext(Dispatchers.IO) { read(context) }
        val byDay = store.days.associateBy { it.day.day }
        val unsent = store.days.filter { it.known && !it.send.sent }.map { it.day.day }
        if (unsent.isEmpty()) return
        var states = store.days.associate { it.day.day to it.send }
        val queue = ArrayDeque(sendBatches(unsent))
        while (queue.isNotEmpty()) {
            val batch = queue.removeFirst()
            val outcome = try {
                val answer = api.sendScreenTime(ScreenDaysBody(batch.mapNotNull { byDay[it]?.day }))
                when {
                    answer.isSuccessful -> SendOutcome.Answered(answer.body()?.days.orEmpty().map { it.day })
                    answer.code() == 400 || answer.code() == 413 -> SendOutcome.Refused
                    else -> SendOutcome.Failed
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SendOutcome.Failed
            }
            val (next, more) = afterSend(states, batch, outcome)
            states = next
            if (outcome == SendOutcome.Failed) break
            more.asReversed().forEach { queue.addFirst(it) }
        }
        withContext(Dispatchers.IO) {
            update(context) { s -> s.copy(days = s.days.map { d -> states[d.day.day]?.let { d.copy(send = it) } ?: d }) }
        }
    }

    /** The policy's "Child sees screen time" (D17). */
    fun kidSwitchOn(): Boolean = currentPolicyDecision().policy?.launcherUi?.screenTimeKid == true

    /**
     * D21: Android's unlock (`USER_PRESENT`). While the kid sees screen time: the due days counted locally first (no
     * network), then last week's notice when it is due - a Monday, outside a rule, once a week.
     */
    fun onUnlock(context: Context) {
        if (!kidSwitchOn()) return
        val app = context.applicationContext
        io.execute {
            try {
                countDue(app)
                val store = read(app)
                val totals = store.days.filter { it.known }.associate { LocalDate.parse(it.day.day) to it.day.totalS }
                val locked = LauncherPreferences.mdm().lockReason() != LockReason.NONE
                val now = System.currentTimeMillis()
                val zone = ZoneId.systemDefault()
                // Code QA L3: not before Sunday is finished (its count needs its end and a minute).
                val week = kidNoticeDue(now, zone, totals, store.kidNotifiedWeek, locked, kidSwitchOn()) ?: return@execute
                val monday = today(now, zone).minusDays(7).toString()
                if (update(app) { it.copy(kidNotifiedWeek = monday) }) postNotice(app, week)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The Monday notice failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Debug builds' emulator row E6: last week's notice posted now, whatever the day (the store's counted days). */
    internal fun postNoticeNow(context: Context) {
        val store = read(context)
        val totals = store.days.filter { it.known }.associate { LocalDate.parse(it.day.day) to it.day.totalS }
        val monday = mondayOf(LocalDate.now(ZoneId.systemDefault())).minusDays(7)
        val days = (0L until 7L).mapNotNull { totals[monday.plusDays(it)] }
        val previous = (0L until 7L).mapNotNull { totals[monday.minusDays(7).plusDays(it)] }
        postNotice(context, weekSummary(days, previous))
    }

    /** §4.3: "Skjermtid forrige uke" / "1 t 42 min om dagen" - silent (the channel's LOW), opening the page over Kid
     * Settings. */
    private fun postNotice(context: Context, week: WeekSummary) {
        createScreenTimeChannel(context)
        val stack = TaskStackBuilder.create(context)
            .addNextIntent(KidSettingsActivity.intent(context))
            .addNextIntent(Intent(context, ScreenTimeActivity::class.java))
        val tap = stack.getPendingIntent(0, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_SCREEN_TIME)
            .setSmallIcon(R.drawable.ic_stat_vibb)
            .setContentTitle(context.getString(R.string.screen_time_notice_title))
            .setContentText(context.getString(R.string.screen_time_notice_text, durationWords(context, week.avgS ?: 0)))
            .setAutoCancel(true)
            .setContentIntent(tap)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(SCREEN_TIME_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "The Monday notice wasn't posted: no permission")
        }
    }

    /** The page opened or the switch off (§4.3). */
    fun cancelNotice(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(SCREEN_TIME_NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The Monday notice wasn't cancelled: ${e.javaClass.simpleName}")
        }
    }
}

/** "1 t 42 min", "42 min", "0 min" (§9) from seconds, minutes floored. */
fun durationWords(context: Context, seconds: Long): String {
    val minutes = maxOf(0L, seconds) / 60
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h == 0L -> context.getString(R.string.screen_time_min, m)
        m == 0L -> context.getString(R.string.screen_time_h, h)
        else -> context.getString(R.string.screen_time_h_min, h, m)
    }
}

/**
 * Design 161 D7: today's screen time so far, folded on in memory from the last stored day's end point and carry (or
 * after a gap from nothing), then from its own last point; a new process or day starts again. For the report at most
 * every [REPORT_EVERY_MS] ([forReport]), and at once for the kid's row and page ([refresh]).
 */
object ScreenTimeToday {
    private const val REPORT_EVERY_MS = 15L * 60_000L
    private val lock = Any()
    private var acc: TodayAcc? = null
    private var cached: ScreenDay? = null
    private var cachedAt = Long.MIN_VALUE

    fun reset() = synchronized(lock) {
        acc = null
        cached = null
        cachedAt = Long.MIN_VALUE
    }

    /** The heartbeat's `screen_today` (D25): today so far, minutes floored; `null` without access or before
     * `history_from`. Read again at most every 15 minutes. Blocking. */
    fun forReport(context: Context): ScreenDay? = synchronized(lock) {
        val today = LocalDate.now(ZoneId.systemDefault()).toString()
        val fresh = cached?.takeIf { it.day == today && SystemClock.elapsedRealtime() - cachedAt < REPORT_EVERY_MS }
        fresh ?: refresh(context)
    }

    /** Today folded on to now; `null` without access or before `history_from`. Blocking, never on the main thread. */
    fun refresh(context: Context): ScreenDay? = synchronized(lock) {
        val app = context.applicationContext
        val store = ScreenUseHistory.read(app)
        val historyFrom = store.historyFrom ?: return@synchronized null
        val now = System.currentTimeMillis()
        if (now < historyFrom) return@synchronized null
        val zone = ZoneId.systemDefault()
        val date = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val window = dayWindow(date, zone, store.chain?.endMs, historyFrom) ?: return@synchronized null
        val start = acc?.takeIf { it.window == window } ?: startToday(window, store.chain)
        val to = now - SETTLE_MS
        val events = ScreenUseHistory.readChecked(app, todayQueryFrom(start), to)
        if (events == null) {
            cached = null
            return@synchronized null
        }
        val next = advanceToday(start, rekey(events, app.packageName), to, ScreenUseHistory.noKeyguard(app))
        acc = next
        val groups = KidModeEnforcer.timePolicyOf(currentPolicyDecision().policy)?.groups.orEmpty()
            .map { FoldGroup(it.id, it.apps.toSet()) }
        val day = dayOf(date, next.totalMs, next.frontMs, groups, { ScreenUseHistory.labelOf(app, it) }, minutes = true)
        cached = day
        cachedAt = SystemClock.elapsedRealtime()
        day
    }
}
