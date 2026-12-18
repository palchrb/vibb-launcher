package com.kidslauncher.mdm.server

/** Design 164 B-D1: an edge's settle - a wobbly cable gives one sync, and by then the sticky intent has the new state. */
const val POWER_EDGE_SETTLE_MS = 20_000L

/** B-D1: at most one sync per this long from the power and saver edges. */
const val POWER_EDGE_SPACING_MS = 3 * 60_000L

/**
 * Design 164 B-D1 (pure, `PowerEdgeGateTest`): the charger going in or out, and battery saver going on or off, give one
 * debounced sync. An edge (re)starts a [settleMs] wait; the one pending sync runs at the later of the settle's end and
 * [spacingMs] after the last sync these edges gave, so an edge inside those minutes gives one more sync when they end.
 * Times are elapsed milliseconds. Not thread-safe: one thread (the receiver's) drives it.
 */
class PowerEdgeGate(private val settleMs: Long = POWER_EDGE_SETTLE_MS, private val spacingMs: Long = POWER_EDGE_SPACING_MS) {
    private var lastSyncAt: Long? = null
    private var pendingAt: Long? = null

    /** An edge at [now]: the time the one pending sync runs (any pending one is replaced). */
    fun onEdge(now: Long): Long {
        val at = maxOf(now + settleMs, lastSyncAt?.let { it + spacingMs } ?: Long.MIN_VALUE)
        pendingAt = at
        return at
    }

    /** The timer at [now]: `true` - sync now (and it counts as the last); `false` - nothing due yet, or nothing pending. */
    fun onTimer(now: Long): Boolean {
        val at = pendingAt ?: return false
        if (now < at) return false
        pendingAt = null
        lastSyncAt = now
        return true
    }

    /** How long until the pending sync is due at [now] (0 when due); `null` with none pending. */
    fun dueIn(now: Long): Long? = pendingAt?.let { maxOf(0L, it - now) }
}
