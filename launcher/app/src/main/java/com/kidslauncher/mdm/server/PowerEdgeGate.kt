package com.kidslauncher.mdm.server

/** Design 164 B-D1: an edge's settle - a wobbly cable gives one sync, and by then the sticky intent has the new state. */
const val POWER_EDGE_SETTLE_MS = 20_000L

/** B-D1 (code QA L3): a burst of edges syncs at the latest this long after its first edge, however long it goes on. */
const val POWER_EDGE_BURST_CAP_MS = 60_000L

/** B-D1: at most one sync per this long from the power and saver edges. */
const val POWER_EDGE_SPACING_MS = 3 * 60_000L

/**
 * Design 164 B-D1 (pure, `PowerEdgeGateTest`): the charger going in or out, and battery saver going on or off, give one
 * debounced sync. An edge (re)starts a [settleMs] wait, capped at [burstCapMs] after the burst's first edge (code QA L3:
 * a flapping connector still syncs); the one pending sync runs no earlier than [spacingMs] after the last sync these
 * edges gave, so an edge inside those minutes gives one more sync when they end. Battery saver's edge is skipped within
 * [spacingMs] of a low/okay sync ([onBatterySync], code QA L5: saver turning itself on at the low level). Times are
 * elapsed milliseconds. Not thread-safe: one thread (the receiver's) drives it.
 */
class PowerEdgeGate(
    private val settleMs: Long = POWER_EDGE_SETTLE_MS,
    private val spacingMs: Long = POWER_EDGE_SPACING_MS,
    private val burstCapMs: Long = POWER_EDGE_BURST_CAP_MS,
) {
    private var lastSyncAt: Long? = null
    private var lastBatterySyncAt: Long? = null
    private var pendingAt: Long? = null
    private var burstStart: Long? = null

    /** An edge at [now] ([saver]: battery saver's): the time the one pending sync runs (any pending one is replaced);
     * `null` - nothing changes - for a saver edge within [spacingMs] of a low/okay sync. */
    fun onEdge(now: Long, saver: Boolean = false): Long? {
        if (saver && lastBatterySyncAt?.let { now - it in 0 until spacingMs } == true) return null
        val start = burstStart ?: now.also { burstStart = it }
        val settled = minOf(now + settleMs, maxOf(start + burstCapMs, now))
        val at = maxOf(settled, lastSyncAt?.let { it + spacingMs } ?: Long.MIN_VALUE)
        pendingAt = at
        return at
    }

    /** A low/okay edge's own sync at [now]. */
    fun onBatterySync(now: Long) {
        lastBatterySyncAt = now
    }

    /** The timer at [now]: `true` - sync now (and it counts as the last); `false` - nothing due yet, or nothing pending. */
    fun onTimer(now: Long): Boolean {
        val at = pendingAt ?: return false
        if (now < at) return false
        pendingAt = null
        burstStart = null
        lastSyncAt = now
        return true
    }

    /** How long until the pending sync is due at [now] (0 when due); `null` with none pending. */
    fun dueIn(now: Long): Long? = pendingAt?.let { maxOf(0L, it - now) }
}
