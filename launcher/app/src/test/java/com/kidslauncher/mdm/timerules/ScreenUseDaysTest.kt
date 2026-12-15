package com.kidslauncher.mdm.timerules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Design 161: a day's count from synthetic usage events - what counts (§3), the day's span and chain (D4, D5), the
 * days due (D9), a known day (D11), today so far (D7), the send plan (D12) and the kid's Monday notice (D21). */
class ScreenUseDaysTest {
    private val zone: ZoneId = ZoneId.of("Europe/Oslo")
    private val own = "me.vibb.launcher"
    private val game = "org.example.game"
    private val chat = "org.example.chat"
    private val dialer = "com.google.android.dialer"
    private val day = LocalDate.of(2026, 12, 9)

    private fun at(h: Int, m: Int = 0, s: Int = 0, date: LocalDate = day): Long =
        LocalDateTime.of(date, java.time.LocalTime.of(h, m, s)).atZone(zone).toInstant().toEpochMilli()

    private fun dev(t: Long, kind: UsageKind) = UsageEv(t, "android", null, kind)
    private fun app(t: Long, pkg: String, kind: UsageKind, cls: String = "$pkg.Main") = UsageEv(t, pkg, cls, kind)

    /** Screen on and unlocked at [t]. */
    private fun unlock(t: Long) = listOf(dev(t, UsageKind.SCREEN_INTERACTIVE), dev(t, UsageKind.KEYGUARD_HIDDEN))

    /** Screen off at [t]. */
    private fun off(t: Long) = listOf(dev(t, UsageKind.KEYGUARD_SHOWN), dev(t, UsageKind.SCREEN_NON_INTERACTIVE))

    private fun window(date: LocalDate = day) = dayWindow(date, zone, null, 0)!!

    /** The whole day replayed after a gap (D4's fallback). */
    private fun replay(events: List<UsageEv>, noKeyguard: Boolean = false, w: DayWindow = window()): UseOut =
        screenUse(rekey(events, own), dayRead(w, null), FoldCarry(), noKeyguard)

    private fun UseOut.ms(key: String) = front[key]?.let(::spanMs) ?: 0L

    @Test
    fun `the app in front takes the time - split screen goes to the side resumed last`() {
        val events = unlock(at(10)) + listOf(
            app(at(10), game, UsageKind.RESUMED),
            app(at(10, 5), chat, UsageKind.RESUMED),
            app(at(10, 10), game, UsageKind.PAUSED),
            app(at(10, 10), game, UsageKind.RESUMED),
        ) + off(at(10, 20))
        val use = replay(events)
        assertEquals(20 * 60_000L, spanMs(use.total))
        assertEquals(15 * 60_000L, use.ms(game))
        assertEquals(5 * 60_000L, use.ms(chat))
    }

    @Test
    fun `the lock screen lit, an unlocked call, and Vibb's own screens`() {
        val events = listOf(dev(at(9), UsageKind.SCREEN_INTERACTIVE), dev(at(9, 2), UsageKind.KEYGUARD_HIDDEN)) + listOf(
            app(at(9, 2), own, UsageKind.RESUMED, "com.kidslauncher.mdm.ui.HomeActivity"),
            app(at(9, 3), own, UsageKind.RESUMED, "com.kidslauncher.mdm.ui.messages.ThreadActivity"),
            app(at(9, 5), dialer, UsageKind.RESUMED),
            app(at(9, 8), own, UsageKind.RESUMED, "com.kidslauncher.mdm.ui.LockActivity"),
            app(at(9, 10), own, UsageKind.RESUMED, "com.kidslauncher.mdm.ui.HomeActivity"),
        ) + off(at(9, 11))
        val use = replay(events)
        // The lit lock screen (9:00-9:02) and the time-rule screen (9:08-9:10) don't count.
        assertEquals(7 * 60_000L, spanMs(use.total))
        assertEquals(2 * 60_000L, use.ms(VIBB_HOME))
        assertEquals(2 * 60_000L, use.ms(VIBB_MESSAGES))
        assertEquals(3 * 60_000L, use.ms(dialer))
        assertEquals(VIBB_PHONE, vibbScreenOf("com.kidslauncher.mdm.calls.InCallActivity"))
        assertEquals(VIBB_CALENDAR, vibbScreenOf("com.kidslauncher.mdm.ui.day.DayActivity"))
        assertNull(vibbScreenOf("com.kidslauncher.mdm.ui.settings.SettingsActivity"))
        assertNull(vibbScreenOf("com.kidslauncher.mdm.setup.SetupFlowActivity"))
        assertEquals(VIBB_HOME, vibbScreenOf("com.kidslauncher.mdm.ui.kidsettings.KidSettingsActivity"))
    }

    @Test
    fun `a phone without a keyguard counts its screen on, where the plain replay reads 0`() {
        // After a reboot without a secure lock: no KEYGUARD_HIDDEN ever comes.
        val events = listOf(dev(at(12), UsageKind.SCREEN_INTERACTIVE), app(at(12), game, UsageKind.RESUMED)) + listOf(
            dev(at(12, 3), UsageKind.SCREEN_NON_INTERACTIVE),
        )
        assertEquals(0L, spanMs(replay(events).total))
        val counted = replay(events, noKeyguard = true)
        assertEquals(3 * 60_000L, spanMs(counted.total))
        assertEquals(3 * 60_000L, counted.ms(game))
    }

    @Test
    fun `a chained day equals the fallback day when nothing crosses midnight, and across a reboot`() {
        val prev = day.minusDays(1)
        val events = unlock(at(20, date = prev)) + listOf(app(at(20, date = prev), game, UsageKind.RESUMED)) + off(at(21, date = prev)) +
            unlock(at(8)) + listOf(app(at(8), chat, UsageKind.RESUMED)) + off(at(8, 30)) +
            listOf(dev(at(9), UsageKind.DEVICE_SHUTDOWN), dev(at(9, 5), UsageKind.DEVICE_STARTUP)) +
            unlock(at(9, 6)) + listOf(app(at(9, 6), game, UsageKind.RESUMED)) + off(at(9, 16))
        val w0 = window(prev)
        val first = screenUse(rekey(events, own), dayRead(w0, null), FoldCarry(), false)
        val chain = DayChain(w0.endMs, first.carry, first.recent, 1)
        val w1 = dayWindow(day, zone, chain.endMs, 0)!!
        assertEquals(w0.endMs, w1.startMs)
        val chainedPlan = dayRead(w1, chain)
        assertFalse(chainedPlan.first)
        val chained = screenUse(rekey(events, own), chainedPlan, chain.carry, false, chain.recent)
        val fallback = replay(events, w = w1)
        assertEquals(spanMs(fallback.total), spanMs(chained.total))
        assertEquals(40 * 60_000L, spanMs(chained.total))
        assertEquals(30 * 60_000L, chained.ms(chat))
        assertEquals(10 * 60_000L, chained.ms(game))
    }

    /** Code QA L2: a session on across midnight, then a reboot after it (a new boot count at counting time): the
     * chained day keeps the minutes after midnight. */
    @Test
    fun `a session across midnight survives a reboot the next morning`() {
        val prev = day.minusDays(1)
        val events = unlock(at(23, 50, date = prev)) + listOf(app(at(23, 50, date = prev), game, UsageKind.RESUMED)) +
            off(at(0, 10)) + listOf(dev(at(0, 20), UsageKind.DEVICE_SHUTDOWN), dev(at(0, 25), UsageKind.DEVICE_STARTUP))
        val w0 = window(prev)
        val first = screenUse(rekey(events, own), dayRead(w0, null), FoldCarry(), false)
        assertTrue(first.carry.on.any { it.pkg == game })
        val chain = DayChain(w0.endMs, first.carry, first.recent, bootCount = 1)
        val w1 = dayWindow(day, zone, chain.endMs, 0)!!
        val use = screenUse(rekey(events, own), dayRead(w1, chain), chain.carry, false, chain.recent)
        assertEquals(10 * 60_000L, spanMs(use.total))
        assertEquals(10 * 60_000L, use.ms(game))
    }

    @Test
    fun `DST makes a day 23 or 25 hours`() {
        val spring = dayWindow(LocalDate.of(2026, 3, 29), zone, null, 0)!!
        val autumn = dayWindow(LocalDate.of(2026, 10, 25), zone, null, 0)!!
        assertEquals(23 * 3_600_000L, spring.endMs - spring.startMs)
        assertEquals(25 * 3_600_000L, autumn.endMs - autumn.startMs)
    }

    @Test
    fun `a zone change keeps the spans back to back - west and east`() {
        val prevEnd = window(day.minusDays(1)).endMs
        // West (to London): D's midnight there is an hour after Oslo's - the span starts at the previous end.
        val west = dayWindow(day, ZoneId.of("Europe/London"), prevEnd, 0)!!
        assertEquals(prevEnd, west.startMs)
        // East (to Helsinki): the midnight is an hour before - still from the previous end, nothing counted twice.
        val east = dayWindow(day, ZoneId.of("Europe/Helsinki"), prevEnd, 0)!!
        assertEquals(prevEnd, east.startMs)
        assertEquals(LocalDateTime.of(day.plusDays(1), java.time.LocalTime.MIDNIGHT).atZone(ZoneId.of("Europe/Helsinki")).toInstant().toEpochMilli(), east.endMs)
        // A date that ends before the previous end (far east): not counted.
        assertNull(dayWindow(day.minusDays(1), ZoneId.of("Pacific/Auckland"), prevEnd, 0))
    }

    @Test
    fun `the due days - seven back, not before history, a counted day never again`() {
        val now = at(0, 2, date = day)
        val due = dueDays(now, zone, emptySet(), 0)
        assertEquals((7L downTo 1L).map { day.minusDays(it) }, due)
        assertEquals(listOf(day.minusDays(2), day.minusDays(1)), dueDays(now, zone, emptySet(), at(15, date = day.minusDays(2))))
        assertEquals(listOf(day.minusDays(1)), dueDays(now, zone, (2L..7L).map { day.minusDays(it) }.toSet(), 0))
        // A minute past midnight is not yet finished.
        assertEquals(emptyList<LocalDate>(), dueDays(at(0, 0, 30), zone, (2L..7L).map { day.minusDays(it) }.toSet(), 0))
        // History's first day counts from history's start.
        assertEquals(at(15, date = day.minusDays(1)), dayWindow(day.minusDays(1), zone, null, at(15, date = day.minusDays(1)))!!.startMs)
    }

    @Test
    fun `no access counts nothing, and a true 0 only between a shutdown and a start-up`() {
        assertEquals(ReadOutcome.NO_ACCESS, readOutcome(true, false, true))
        assertEquals(ReadOutcome.FAILED, readOutcome(true, true, false))
        val w = window()
        val shutdown = listOf(dev(at(22, date = day.minusDays(1)), UsageKind.DEVICE_SHUTDOWN))
        val startup = listOf(dev(at(7, date = day.plusDays(1)), UsageKind.DEVICE_STARTUP))
        assertTrue(knownDay(shutdown, w, offAt(shutdown, w.startMs, false), startup))
        // No shutdown before: unknown, "–".
        assertFalse(knownDay(emptyList(), w, offAt(emptyList(), w.startMs, false), startup))
        // Off at the start, but no start-up after the end yet: unknown.
        assertFalse(knownDay(shutdown, w, true, emptyList()))
        // Any event inside: known.
        assertTrue(knownDay(unlock(at(10)), w, false, emptyList()))
        // The chain carries the off state over a quiet read.
        assertTrue(offAt(emptyList(), w.startMs, true))
    }

    @Test
    fun `today folded on bit by bit equals the whole day's replay`() {
        val events = unlock(at(7)) + listOf(app(at(7), game, UsageKind.RESUMED), app(at(7, 40), chat, UsageKind.RESUMED)) +
            off(at(8, 10)) + unlock(at(12)) + listOf(app(at(12), own, UsageKind.RESUMED, "com.kidslauncher.mdm.ui.HomeActivity")) +
            listOf(app(at(12, 1), game, UsageKind.RESUMED)) + off(at(13)) + unlock(at(18, 30)) +
            listOf(app(at(18, 30), chat, UsageKind.RESUMED)) + off(at(19, 2))
        val keyed = rekey(events, own)
        val w = window()
        var acc = startToday(w, null)
        for (to in listOf(at(7, 20), at(7, 41), at(12, 30), at(16), at(18, 45), at(20), at(23, 59))) {
            acc = advanceToday(acc, keyed.filter { it.timeMs >= todayQueryFrom(acc) && it.timeMs < to }, to, false)
        }
        val whole = replay(events, w = w.copy(endMs = at(23, 59)))
        assertEquals(spanMs(whole.total), acc.totalMs)
        assertEquals(whole.front.mapValues { spanMs(it.value) }, acc.frontMs)
        val today = dayOf(day, acc.totalMs, acc.frontMs, listOf(FoldGroup(4, setOf(game))), { "Game" }, minutes = true)
        assertEquals(0L, today.totalS % 60)
        assertEquals(today.totalS - today.apps.sumOf { it.s }, today.otherS)
        assertEquals(acc.frontMs.getValue(game) / 60_000 * 60, today.groups.single().s)
    }

    @Test
    fun `the send plan - per-day answers, a split, a day dropped after three tries`() {
        val days = (1..10).map { "2026-12-%02d".format(it) }
        val batches = sendBatches(days)
        assertEquals(listOf(8, 2), batches.map { it.size })
        var states = emptyMap<String, SendState>()
        // A whole body refused: split into single days.
        val (afterRefusal, singles) = afterSend(states, batches[0], SendOutcome.Refused)
        assertEquals(batches[0].map { listOf(it) }, singles)
        states = afterRefusal
        // Each answered but one, refused alone three times: dropped; the others sent.
        for (single in singles.drop(1)) states = afterSend(states, single, SendOutcome.Answered(single)).first
        repeat(3) { states = afterSend(states, singles[0], SendOutcome.Refused).first }
        assertEquals(SendState(sent = true, tries = 3), states[days[0]])
        assertTrue(batches[0].all { states.getValue(it).sent })
        // No answer: nothing changes, nothing more tried.
        val (failed, more) = afterSend(states, batches[1], SendOutcome.Failed)
        assertEquals(states, failed)
        assertEquals(emptyList<List<String>>(), more)
    }

    @Test
    fun `the Monday notice - Sunday counted first, not under a rule, once a week, three days at least`() {
        val monday = LocalDate.of(2026, 12, 14)
        val now = at(7, date = monday)
        val week = (0L until 7L).map { monday.minusDays(7).plusDays(it) }
        // Before Sunday is counted: two days only, nothing.
        val two = mapOf(week[0] to 3600L, week[1] to 3600L)
        assertNull(kidNoticeDue(now, zone, two, null, locked = false, switchOn = true))
        // Counted first at the unlock: Sunday's in, the notice carries it.
        val withSunday = two + (week[6] to 7200L)
        val due = kidNoticeDue(now, zone, withSunday, null, locked = false, switchOn = true)!!
        assertEquals(4800L, due.avgS)
        assertNull(kidNoticeDue(now, zone, withSunday, null, locked = true, switchOn = true))
        assertNull(kidNoticeDue(now, zone, withSunday, week[0].toString(), locked = false, switchOn = true))
        assertNull(kidNoticeDue(now, zone, withSunday, null, locked = false, switchOn = false))
        assertNull(kidNoticeDue(at(7, date = monday.plusDays(1)), zone, withSunday, null, locked = false, switchOn = true))
        // Code QA L3: half a minute past midnight Sunday isn't finished yet - no notice, nothing marked.
        assertNull(kidNoticeDue(at(0, 0, 30, date = monday), zone, withSunday, null, locked = false, switchOn = true))
    }
}
