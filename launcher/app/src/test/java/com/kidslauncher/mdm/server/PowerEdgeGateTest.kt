package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design 164 B-D1: the power and saver edges give one debounced sync, at most one per 3 min. */
class PowerEdgeGateTest {
    /** Drives the gate as the receiver's handler does; returns the times a sync was requested. */
    private fun syncs(edges: List<Long>, until: Long): List<Long> {
        val gate = PowerEdgeGate()
        val out = mutableListOf<Long>()
        var due: Long? = null
        var edge = 0
        var t = 0L
        while (t <= until) {
            while (edge < edges.size && edges[edge] == t) {
                due = gate.onEdge(t)
                edge++
            }
            if (due != null && t >= due) {
                if (gate.onTimer(t)) out += t
                due = gate.dueIn(t)?.let { t + it }
            }
            t += 1_000L
        }
        return out
    }

    @Test
    fun `one edge syncs after the settle`() {
        assertEquals(listOf(POWER_EDGE_SETTLE_MS), syncs(listOf(0L), 10 * 60_000L))
    }

    @Test
    fun `a wobbly cable gives one sync, after the last flip settles`() {
        assertEquals(listOf(10_000L + POWER_EDGE_SETTLE_MS), syncs(listOf(0L, 4_000L, 10_000L), 10 * 60_000L))
    }

    @Test
    fun `an edge inside the 3 min gives one more sync when they end`() {
        // Synced at 20 s; edges at 60 s and 90 s give one more, at 20 s + 3 min.
        assertEquals(
            listOf(POWER_EDGE_SETTLE_MS, POWER_EDGE_SETTLE_MS + POWER_EDGE_SPACING_MS),
            syncs(listOf(0L, 60_000L, 90_000L), 10 * 60_000L),
        )
        // An edge long after: its own settle only.
        assertEquals(listOf(POWER_EDGE_SETTLE_MS, 600_000L + POWER_EDGE_SETTLE_MS), syncs(listOf(0L, 600_000L), 20 * 60_000L))
    }

    @Test
    fun `the timer does nothing early or with nothing pending`() {
        val gate = PowerEdgeGate()
        assertFalse(gate.onTimer(0L))
        assertNull(gate.dueIn(0L))
        assertEquals(POWER_EDGE_SETTLE_MS, gate.onEdge(0L))
        assertFalse(gate.onTimer(POWER_EDGE_SETTLE_MS - 1))
        assertEquals(1L, gate.dueIn(POWER_EDGE_SETTLE_MS - 1))
        assertTrue(gate.onTimer(POWER_EDGE_SETTLE_MS))
        assertFalse(gate.onTimer(POWER_EDGE_SETTLE_MS + 1))
    }
}
