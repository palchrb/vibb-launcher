package com.kidslauncher.mdm.timerules

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/**
 * Design 161 D6: the groups' fold is unchanged by the move of its loop into `foldEvents` - generated event streams
 * (seeded: apps, Vibb One's classes, screen and keyguard events, reboots, late and repeated stamps) through the new
 * [groupScreenMs] and the old one ([legacyGroupScreenMs], test sources) give equal outputs, chained fold after fold; and
 * [screenUse]'s re-keying never reaches what the groups read.
 */
class AppGroupsOracleTest {
    private val own = "me.vibb.launcher"
    private val apps = listOf("org.example.game", "org.example.chat", "org.example.video")
    private val ownClasses = listOf(
        "com.kidslauncher.mdm.ui.HomeActivity", "com.kidslauncher.mdm.ui.messages.MessagesActivity",
        "com.kidslauncher.mdm.ui.LockActivity", "com.kidslauncher.mdm.calls.InCallActivity",
    )
    private val groups = listOf(
        FoldGroup(1, setOf(apps[0])), FoldGroup(2, setOf(apps[1], apps[2])), FoldGroup(3, setOf(own)),
    )

    private fun stream(random: Random, from: Long, count: Int): List<UsageEv> {
        var t = from
        val out = ArrayList<UsageEv>()
        repeat(count) {
            t += if (random.nextInt(6) == 0) 0L else random.nextLong(1, 40_000)
            val roll = random.nextInt(20)
            out += when {
                roll < 12 -> {
                    val ownPkg = random.nextInt(4) == 0
                    val pkg = if (ownPkg) own else apps[random.nextInt(apps.size)]
                    val cls = if (ownPkg) ownClasses[random.nextInt(ownClasses.size)] else "$pkg.${"AB"[random.nextInt(2)]}"
                    val kind = listOf(UsageKind.RESUMED, UsageKind.PAUSED, UsageKind.STOPPED)[random.nextInt(3)]
                    UsageEv(t, pkg, cls, kind)
                }
                roll < 18 -> UsageEv(t, "android", null, listOf(
                    UsageKind.SCREEN_INTERACTIVE, UsageKind.SCREEN_NON_INTERACTIVE, UsageKind.KEYGUARD_SHOWN,
                    UsageKind.KEYGUARD_HIDDEN,
                )[random.nextInt(4)])
                else -> UsageEv(t, "android", null, if (random.nextBoolean()) UsageKind.DEVICE_SHUTDOWN else UsageKind.DEVICE_STARTUP)
            }
        }
        return out
    }

    @Test
    fun `the refactored fold equals the old one on generated streams, fold after fold`() {
        for (seed in 0 until 300) {
            val random = Random(seed)
            val events = stream(random, 1_000_000, 120)
            val end = events.last().timeMs + 5_000
            var carryNew = FoldCarry()
            var carryOld = FoldCarry()
            var from = 1_000_000L
            var first = true
            while (from < end) {
                val to = minOf(end, from + random.nextLong(30_000, 900_000))
                val overlap = !first && random.nextBoolean()
                val rebooted = !first && random.nextInt(8) == 0
                val plan = ReadPlan(if (overlap) from - LATE_OVERLAP_MS else from, from, to, to, first, 0, rebooted, Long.MAX_VALUE)
                val live = random.nextBoolean()
                val count = random.nextInt(5) != 0
                val skip = events.filter { it.timeMs < from && random.nextInt(4) == 0 }.map { it.key }.toSet()
                val new = groupScreenMs(events, plan, carryNew, groups, live, count, skip)
                val old = legacyGroupScreenMs(events, plan, carryOld, groups, live, count, skip)
                assertEquals("seed $seed at $from", old, new)
                carryNew = new.carry
                carryOld = old.carry
                from = to
                first = false
            }
        }
    }

    @Test
    fun `the re-keyed copy never reaches the groups' fold`() {
        val events = listOf(
            UsageEv(0, "android", null, UsageKind.SCREEN_INTERACTIVE),
            UsageEv(1, "android", null, UsageKind.KEYGUARD_HIDDEN),
            UsageEv(1_000, own, "com.kidslauncher.mdm.ui.messages.MessagesActivity", UsageKind.RESUMED),
        )
        val plan = ReadPlan(0, 0, 61_000, 61_000, first = false, stepBackMs = 0, rebooted = false, capMs = Long.MAX_VALUE)
        val before = groupScreenMs(events, plan, FoldCarry(), groups, live = false, count = true)
        val rekeyed = rekey(events, own)
        assertEquals(VIBB_MESSAGES, rekeyed[2].pkg)
        assertEquals(own, events[2].pkg)
        val use = screenUse(rekeyed, plan, FoldCarry(), noKeyguard = false)
        assertEquals(60_000L, spanMs(use.front.getValue(VIBB_MESSAGES)))
        // Vibb One's group still sees Vibb One, as before.
        assertEquals(before, groupScreenMs(events, plan, FoldCarry(), groups, live = false, count = true))
        assertEquals(60_000L, before.spans.getValue(3).sumOf { it.last - it.first + 1 })
    }
}
