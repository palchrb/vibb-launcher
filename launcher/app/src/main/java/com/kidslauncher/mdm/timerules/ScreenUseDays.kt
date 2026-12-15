package com.kidslauncher.mdm.timerules

import com.kidslauncher.mdm.server.dto.ScreenApp
import com.kidslauncher.mdm.server.dto.ScreenDay
import com.kidslauncher.mdm.server.dto.ScreenGroup
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/*
 * Design 161 (docs/design/161-screen-time-history.md): the screen time history's pure rules - which of Vibb's own
 * screens are which (D3), a day's span and read (D4, D5), the days due (D9), a known day (D11), the day's wire form
 * (D14, D15), today so far (D7), the week (D16), the send plan (D12) and the kid's Monday notice (D21). No Android
 * imports; unit-tested in ScreenUseDaysTest. The Android side is ScreenUseHistory.
 */

/** D3's keys for Vibb One's own screens (the contract's `vibb_screens`). */
const val VIBB_HOME = "vibb:home"
const val VIBB_MESSAGES = "vibb:messages"
const val VIBB_PHONE = "vibb:phone"
const val VIBB_CALENDAR = "vibb:calendar"

/** D5: a counted day's start follows the previous day's end when that lies this close to the day's midnight. */
const val ZONE_SHIFT_MS = 14L * 60 * 60_000L

/** D4: after a gap the read starts this long before the day (the fold's first-fold path, an empty carry). */
const val GAP_LOOKBACK_MS = 6L * 60 * 60_000L

/** D5: a day is finished this long after its end (the fold's 2 s settle and the 30 s late-event overlap). */
const val FINISHED_AFTER_MS = 60_000L

/** D9: days are backfilled this far back (Android prunes its daily event files after about 10 days). */
const val BACKFILL_DAYS = 7L

/** D13: the store keeps this many days (the current week and four before, for the kid's page). */
const val KEEP_DAYS = 35L

/** D12: at most this many days a post, and a day the server refuses alone this many times is dropped. */
const val SEND_BATCH = 8
const val SEND_TRIES = 3

/** D14: a day's top apps, each at least a minute; a label's longest. */
const val TOP_APPS = 20
const val APP_MIN_S = 60L
const val LABEL_CHARS = 60

/** D16, D21: a week's change and the Monday notice need this many counted days. */
const val MIN_COUNTED = 3

private const val OWN_PREFIX = "com.kidslauncher.mdm"

/** Vibb One's screens that aren't use (D3): the locks, the parent's Settings, the setup flow and Koble til. */
private val NOT_COUNTED = setOf(
    ".ui.LockActivity", ".ui.RulePauseActivity", ".lock.PinLockActivity", ".lock.BootCoverActivity",
    ".ui.settings.SettingsActivity", ".setup.SetupFlowActivity", ".setup.ConnectActivity",
    ".server.ProvisioningModeActivity", ".server.PolicyComplianceActivity",
)

private val PHONE_SCREENS = setOf(
    ".calls.PhoneBookActivity", ".calls.LightPhoneBookActivity", ".calls.PhoneBookEntryActivity", ".calls.InCallActivity",
    ".calls.KidPhotoActivity",
)

/**
 * D3: the key one of Vibb One's activity classes counts under - Meldinger, the phone book and the call screen,
 * Kalender, else Home (Home, the app list, Kid Settings and its pages, anything new of ours) - or `null` for a screen
 * that isn't use.
 */
fun vibbScreenOf(cls: String?): String? {
    val name = cls?.removePrefix(OWN_PREFIX) ?: return VIBB_HOME
    return when {
        name in NOT_COUNTED -> null
        name.startsWith(".ui.messages.") || name == ".sms.ComposeActivity" -> VIBB_MESSAGES
        name in PHONE_SCREENS -> VIBB_PHONE
        name.startsWith(".ui.day.") -> VIBB_CALENDAR
        else -> VIBB_HOME
    }
}

/** D6: [events] with Vibb One's own ([ownPackage]) re-keyed to D3's keys ([VIBB_NOT_COUNTED] for a screen that isn't
 * use) - a copy, for [screenUse] only; the groups' fold never reads it. */
fun rekey(events: List<UsageEv>, ownPackage: String): List<UsageEv> =
    events.map { e -> if (e.pkg == ownPackage) e.copy(pkg = vibbScreenOf(e.cls) ?: VIBB_NOT_COUNTED) else e }

/** A local date's counted span `[startMs, endMs)`, wall clock. */
data class DayWindow(val date: LocalDate, val startMs: Long, val endMs: Long)

/**
 * D5, D8: the span of [date] in [zone]: to the next midnight; from the previous counted day's end [prevEnd] when that
 * lies within [ZONE_SHIFT_MS] of the day's midnight (a zone change keeps the spans back to back), else the midnight;
 * never before [historyFrom]. `null`: nothing to count (the day ends at or before the previous end - a date counted
 * already after flying east - or before history starts).
 */
fun dayWindow(date: LocalDate, zone: ZoneId, prevEnd: Long?, historyFrom: Long): DayWindow? {
    val midnight = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    if (prevEnd != null && end <= prevEnd) return null
    val chained = prevEnd != null && kotlin.math.abs(prevEnd - midnight) <= ZONE_SHIFT_MS
    val start = maxOf(if (chained) prevEnd!! else midnight, historyFrom)
    return if (start >= end) null else DayWindow(date, start, end)
}

/** The fold's state at the newest counted day's end (D4): its end, carry, the on packages' order, the boot count, and
 * whether the phone was off there (its last device event a shutdown, D11). */
@Serializable
data class DayChain(
    val endMs: Long,
    val carry: FoldCarry = FoldCarry(),
    val recent: List<String> = emptyList(),
    val bootCount: Int = -1,
    val off: Boolean = false,
)

/**
 * D4: the read for [window]: chained from [chain] when it ends where the window starts (its carry, the fold's 30 s
 * overlap and applied keys), else from [GAP_LOOKBACK_MS]
 * before with an empty carry.
 */
fun dayRead(window: DayWindow, chain: DayChain?): ReadPlan =
    if (chain != null && chain.endMs == window.startMs) {
        // Code QA L2: never `rebooted` - the boot count is the one at counting time, not at the day's start; the
        // stream's own DEVICE_SHUTDOWN resets the state.
        ReadPlan(window.startMs - LATE_OVERLAP_MS, window.startMs, window.endMs, 0, first = false, stepBackMs = 0,
            rebooted = false, capMs = 0)
    } else {
        ReadPlan(window.startMs - GAP_LOOKBACK_MS, window.startMs, window.endMs, 0, first = true, stepBackMs = 0,
            rebooted = false, capMs = 0)
    }

/** D9: the finished, uncounted dates at [nowMs] in [zone] - from `max(today - BACKFILL_DAYS, history's date)`, oldest
 * first, each finished a minute past its end; [counted] the dates the store holds. */
fun dueDays(nowMs: Long, zone: ZoneId, counted: Set<LocalDate>, historyFrom: Long): List<LocalDate> {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val first = maxOf(today.minusDays(BACKFILL_DAYS), Instant.ofEpochMilli(historyFrom).atZone(zone).toLocalDate())
    val out = ArrayList<LocalDate>()
    var d = first
    while (d.isBefore(today)) {
        val end = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        if (nowMs >= end + FINISHED_AFTER_MS && d !in counted) out += d
        d = d.plusDays(1)
    }
    return out
}

/** D11: whether the phone was off at [atMs] by the device events of [events] before it, from [offBefore] (the chain's
 * state at the read's start, `false` after a gap). */
fun offAt(events: List<UsageEv>, atMs: Long, offBefore: Boolean): Boolean {
    var off = offBefore
    for (e in events) {
        if (e.timeMs >= atMs) break
        when (e.kind) {
            UsageKind.DEVICE_SHUTDOWN -> off = true
            UsageKind.DEVICE_STARTUP -> off = false
            else -> {}
        }
    }
    return off
}

/**
 * D11: a day Android's record covers - any event inside [window], or (none) the phone off at its start ([offAtStart])
 * and a DEVICE_STARTUP after its end in [after] (the events read past the end). Else unknown: nothing sent, "–".
 */
fun knownDay(events: List<UsageEv>, window: DayWindow, offAtStart: Boolean, after: List<UsageEv>): Boolean =
    events.any { it.timeMs >= window.startMs && it.timeMs < window.endMs } ||
        (offAtStart && after.any { it.kind == UsageKind.DEVICE_STARTUP && it.timeMs >= window.endMs })

/** The summed length of [spans], ms. */
fun spanMs(spans: List<LongRange>): Long = spans.sumOf { it.last - it.first + 1 }

/**
 * D14, D15: a day's wire form from its total and per-key milliseconds - each value floored to whole seconds (or to
 * whole minutes with [minutes], today's heartbeat value, D7); the [TOP_APPS] longest apps of at least a minute, labelled
 * by [labelOf] (none for Vibb's keys); the [groups]' seconds as the sum of their apps' (a phone without groups: `[]`);
 * `other_s` the rest.
 */
fun dayOf(
    date: LocalDate,
    totalMs: Long,
    frontMs: Map<String, Long>,
    groups: List<FoldGroup>,
    labelOf: (String) -> String?,
    minutes: Boolean = false,
): ScreenDay {
    fun s(ms: Long): Long = if (minutes) ms / 60_000 * 60 else ms / 1000
    val total = s(totalMs)
    val apps = frontMs.entries.filter { it.key != VIBB_NOT_COUNTED }
        .map { it.key to s(it.value) }
        .filter { it.second >= APP_MIN_S }
        .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
        .take(TOP_APPS)
        .map { (pkg, sec) ->
            ScreenApp(pkg, if (pkg.startsWith("vibb:")) null else labelOf(pkg)?.trim()?.let(::cutLabel)?.takeIf { it.isNotEmpty() }, sec)
        }
    val listed = apps.sumOf { it.s }
    val groupList = groups.map { g -> ScreenGroup(g.id, minOf(total, s(g.apps.sumOf { frontMs[it] ?: 0L }))) }
    return ScreenDay(date.toString(), total, groupList, apps, total - listed)
}

/** A label cut to [LABEL_CHARS] characters (code points, as the server counts). */
fun cutLabel(label: String): String =
    if (label.codePointCount(0, label.length) <= LABEL_CHARS) label else label.substring(0, label.offsetByCodePoints(0, LABEL_CHARS))

/**
 * D7: today so far, folded on from its last point in memory - [window] today's span, [pointMs] how far it is folded,
 * the carry and order there, and the milliseconds per front key. [first]: no fold yet and no chain - the first read
 * starts [GAP_LOOKBACK_MS] back from an empty carry.
 */
data class TodayAcc(
    val window: DayWindow,
    val pointMs: Long,
    val carry: FoldCarry,
    val recent: List<String>,
    val first: Boolean,
    val totalMs: Long = 0,
    val frontMs: Map<String, Long> = emptyMap(),
)

/** D7: today's fold starting at [window]'s start - from [chain] when it ends there, else from nothing. */
fun startToday(window: DayWindow, chain: DayChain?): TodayAcc =
    if (chain != null && chain.endMs == window.startMs) {
        TodayAcc(window, window.startMs, chain.carry, chain.recent, first = false)
    } else {
        TodayAcc(window, window.startMs, FoldCarry(), emptyList(), first = true)
    }

/** The read [advanceToday] needs to reach [to]: `[queryFrom, to)`. */
fun todayQueryFrom(acc: TodayAcc): Long = if (acc.first) acc.pointMs - GAP_LOOKBACK_MS else acc.pointMs - LATE_OVERLAP_MS

/** D7: [acc] folded on to [to] (at most today's end) with [events] of `[todayQueryFrom(acc), to)`, already re-keyed. */
fun advanceToday(acc: TodayAcc, events: List<UsageEv>, to: Long, noKeyguard: Boolean): TodayAcc {
    val end = minOf(to, acc.window.endMs)
    if (end <= acc.pointMs) return acc
    val plan = ReadPlan(todayQueryFrom(acc), acc.pointMs, end, 0, first = acc.first, stepBackMs = 0, rebooted = false, capMs = 0)
    val out = screenUse(events, plan, acc.carry, noKeyguard, acc.recent)
    val front = acc.frontMs.toMutableMap()
    for ((key, spans) in out.front) front[key] = (front[key] ?: 0L) + spanMs(spans)
    return acc.copy(
        pointMs = end, carry = out.carry, recent = out.recent, first = false,
        totalMs = acc.totalMs + spanMs(out.total), frontMs = front,
    )
}

/** D16's week (the contract's `weeks`): the average over the counted days (floored), their total and count, the change
 * against the week before (a whole per cent, half away from zero; both weeks with [MIN_COUNTED] days, the week before
 * not nought), and whether only today is known. */
data class WeekSummary(val avgS: Long?, val totalS: Long, val counted: Int, val changePct: Long?, val todayOnly: Boolean)

fun weekSummary(days: List<Long>, previous: List<Long>): WeekSummary {
    val total = days.sum()
    val avg = if (days.isEmpty()) null else total / days.size
    val prevAvg = if (previous.isEmpty()) null else previous.sum() / previous.size
    val change = if (avg != null && prevAvg != null && days.size >= MIN_COUNTED && previous.size >= MIN_COUNTED && prevAvg > 0) {
        val diff = avg - prevAvg
        val pct = (kotlin.math.abs(diff) * 200 + prevAvg) / (2 * prevAvg)
        if (diff < 0) -pct else pct
    } else {
        null
    }
    return WeekSummary(avg, total, days.size, change, days.isEmpty())
}

/** The Monday of [date]'s week (ISO, D16). */
fun mondayOf(date: LocalDate): LocalDate = date.with(DayOfWeek.MONDAY)

/** D12: a stored day's send state. */
@Serializable
data class SendState(val sent: Boolean = false, val tries: Int = 0)

/** What a post came back with (D12): each day answered (stored or refused, either is sent for good); a whole-body
 * 400 or 413; or nothing useful (no answer, a 5xx, anything else). */
sealed interface SendOutcome {
    data class Answered(val days: List<String>) : SendOutcome
    data object Refused : SendOutcome
    data object Failed : SendOutcome
}

/** D12: the posts for [unsent] (oldest first), [SEND_BATCH] days each. */
fun sendBatches(unsent: List<String>): List<List<String>> = unsent.chunked(SEND_BATCH)

/**
 * D12: [states] after [batch] came back with [outcome], and the posts to try now: answered days are sent; a whole body
 * refused splits into single days; a single day refused counts a try and is dropped (marked sent) at [SEND_TRIES], so
 * one bad day never blocks the others; a failure leaves everything for the next sync.
 */
fun afterSend(states: Map<String, SendState>, batch: List<String>, outcome: SendOutcome): Pair<Map<String, SendState>, List<List<String>>> {
    val next = states.toMutableMap()
    return when (outcome) {
        is SendOutcome.Answered -> {
            for (day in outcome.days) if (day in batch) next[day] = (next[day] ?: SendState()).copy(sent = true)
            next to emptyList()
        }
        SendOutcome.Refused -> if (batch.size > 1) {
            next to batch.map { listOf(it) }
        } else {
            for (day in batch) {
                val tries = (next[day]?.tries ?: 0) + 1
                next[day] = SendState(sent = tries >= SEND_TRIES, tries = tries)
            }
            next to emptyList()
        }
        SendOutcome.Failed -> next to emptyList()
    }
}

/**
 * D21: last week's summary when the kid's Monday notice is due at [nowMs] in [zone] (the phone's date): a Monday past
 * Sunday's finish, the switch
 * [switchOn], no rule [locked], not yet posted for that week ([notifiedWeek], its Monday), and last week with at least
 * [MIN_COUNTED] counted days ([countedTotals] by date); else `null`.
 */
fun kidNoticeDue(
    nowMs: Long,
    zone: ZoneId,
    countedTotals: Map<LocalDate, Long>,
    notifiedWeek: String?,
    locked: Boolean,
    switchOn: Boolean,
): WeekSummary? {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    if (!switchOn || locked || today.dayOfWeek != DayOfWeek.MONDAY) return null
    // Sunday must be finished first (D5: its end and a minute), so it is counted and in the notice.
    if (nowMs < today.atStartOfDay(zone).toInstant().toEpochMilli() + FINISHED_AFTER_MS) return null
    val monday = today.minusDays(7)
    if (notifiedWeek == monday.toString()) return null
    val days = (0L until 7L).mapNotNull { countedTotals[monday.plusDays(it)] }
    if (days.size < MIN_COUNTED) return null
    val previous = (0L until 7L).mapNotNull { countedTotals[monday.minusDays(7).plusDays(it)] }
    return weekSummary(days, previous)
}
