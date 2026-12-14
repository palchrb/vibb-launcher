package com.kidslauncher.mdm.places

import android.content.Context
import android.util.Log
import java.io.PrintWriter
import java.time.LocalDate

private const val LOG_TAG = "WifiPlaces"

/** The ring, one file sealed whole under its own AAD (its name), as design 134's (P1). */
private const val FILE_RING = "gps_vs_ring_v1"

/** The counters (CE prefs; counts only). */
private const val PREFS = "gps_vs"
private const val KEY_ROUTER_DISAGREED = "router_disagreed"
private const val KEY_UNCOUNTED = "uncounted_streams"
private const val KEY_EXTRAS_SINCE = "extras_absent_since_day"
private const val KEY_PASSIVE_HELD = "passive_held"
private const val KEY_GNSS_BY_WEAK = "gnss_by_weak"

/** At most this many pairs wait in memory for the next fresh fix. */
private const val PENDING_MAX = 50

/**
 * Design 146's data step on the phone (rules in `GpsVsPlan.kt`): the ring of GPS-vs-Wi-Fi pairs, sealed like design
 * 134's ([StillPrints.read], [StillPrints.write]), cached in memory for the process; the counters in plain prefs. Never
 * sent; logs and the dump ([dump]) carry counts, classes, rounded distances and times only. The pending pairs'
 * positions live in memory only - a new process judges its predecessor's pairs unjudged. Cleared with the table
 * ([clear]). A transient Keystore error skips that read or write.
 */
internal object GpsVs {
    private val lock = Any()

    /** Guarded by [lock]: the ring (`null` = not read, or unreadable now) and the pending positions. */
    private var ring: VsRing? = null
    private var pending: List<VsPending> = emptyList()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ringLocked(context: Context): VsRing? {
        ring?.let { return it }
        var ok = true
        val bytes = StillPrints.read(context, FILE_RING) { ok = it }
        if (!ok) return null
        return (bytes?.let { decodeVsRing(it) ?: VsRing().also { Log.i(LOG_TAG, "gps vs ring version dropped") } } ?: VsRing()).also { ring = it }
    }

    private fun changeRing(context: Context, change: (VsRing) -> VsRing) {
        val before = ringLocked(context) ?: return
        val after = change(before)
        if (after != before && StillPrints.write(context, FILE_RING, encodeVsRing(after))) ring = after
    }

    /** One attempt's pairs and their positions, numbered from the ring's next ([build]'s argument), recorded; the pairs
     * come back for the log. */
    fun record(context: Context, nowMin: Int, build: (firstSeq: Int) -> List<Pair<VsPair, VsPending>>): List<VsPair> = synchronized(lock) {
        // Code QA nit: a ring that can't be read now numbers nothing and keeps no positions (no number used twice).
        val r = ringLocked(context)
        val pairs = build(r?.nextSeq ?: 0)
        if (pairs.isEmpty() || r == null) return pairs.map { it.first }
        changeRing(context) { vsRingWith(it, pairs.map { p -> p.first }, nowMin) }
        pending = (pending + pairs.map { it.second }).takeLast(PENDING_MAX)
        pairs.map { it.first }
    }

    /** A fresh fix of the attempt [askId] judges every pending pair of the attempts before it. */
    fun afterFix(context: Context, askId: Int, next: VsNext): Unit = synchronized(lock) {
        val before = ringLocked(context) ?: return
        if (before.pairs.none { it.outcome == VsOutcome.PENDING }) return
        val (after, still) = vsRingAfterFix(before, pending, next, askId)
        pending = still
        changeRing(context) { after }
    }

    // --- The counters ---

    /** The extras fallback's state: present unless [UNCOUNTED_STREAMS_OFF] streams in a row carried no `satellites`
     * extra. */
    fun extras(context: Context): Boolean = extrasPresent(prefs(context).getInt(KEY_UNCOUNTED, 0))

    /** A GPS stream of [fixes] fixes ended ([seen]: any of them carried the `satellites` extra, 0 included). */
    fun noteStream(context: Context, fixes: Int, seen: Boolean): Unit = synchronized(lock) {
        val p = prefs(context)
        val before = p.getInt(KEY_UNCOUNTED, 0)
        val after = uncountedAfter(before, fixes, seen)
        if (after == before) return
        val edit = p.edit().putInt(KEY_UNCOUNTED, after)
        when {
            extrasPresent(before) && !extrasPresent(after) -> {
                edit.putInt(KEY_EXTRAS_SINCE, LocalDate.now().toEpochDay().toInt())
                Log.w(LOG_TAG, "gps extras absent uncounted_streams=$after")
            }
            !extrasPresent(before) && extrasPresent(after) -> {
                edit.remove(KEY_EXTRAS_SINCE)
                Log.i(LOG_TAG, "gps extras back")
            }
        }
        edit.apply()
    }

    /** D4: one attempt's Wi-Fi fix lay surely outside the connected router's zone. */
    fun countRouterDisagreed(context: Context) = bump(context, KEY_ROUTER_DISAGREED, "router disagreed")

    /** 145's keep refused a passive or kept satellite fix. */
    fun countPassiveHeld(context: Context) = bump(context, KEY_PASSIVE_HELD, null)

    /** Design 160 D4: a Wi-Fi fix took the `gnss` check from a weak satellite fix. */
    fun countGnssByWeak(context: Context) = bump(context, KEY_GNSS_BY_WEAK, null)

    private fun bump(context: Context, key: String, line: String?): Unit = synchronized(lock) {
        val p = prefs(context)
        val n = p.getInt(key, 0) + 1
        p.edit().putInt(key, n).apply()
        line?.let { Log.i(LOG_TAG, "$it count=$n") }
    }

    private fun counts(context: Context): VsCounts = prefs(context).let {
        VsCounts(it.getInt(KEY_ROUTER_DISAGREED, 0), it.getInt(KEY_UNCOUNTED, 0), it.getInt(KEY_EXTRAS_SINCE, -1), it.getInt(KEY_PASSIVE_HELD, 0), it.getInt(KEY_GNSS_BY_WEAK, 0))
    }

    /** With the Wi-Fi places' table (location Off, unenrolled, a new enrolment, a broken key): the ring, the counters and
     * the memory. No Keystore call. */
    fun clear(context: Context): Unit = synchronized(lock) {
        StillPrints.write(context, FILE_RING, null)
        ring = VsRing()
        pending = emptyList()
        prefs(context).edit().clear().commit()
    }

    /**
     * `adb shell dumpsys activity service me.vibb.launcher/com.kidslauncher.mdm.server.CommandListenerService gps-vs` -
     * the counters and the ring ([vsDumpLines]). Read only: nothing dropped or written.
     */
    fun dump(context: Context, writer: PrintWriter) {
        val lines = synchronized(lock) {
            var ok = true
            val r = ring ?: StillPrints.read(context, FILE_RING, keep = true) { ok = it }?.let { decodeVsRing(it) } ?: VsRing()
            if (!ok) listOf("gps-vs: the record can't be opened now") else vsDumpLines(counts(context), r, (System.currentTimeMillis() / 60_000).toInt())
        }
        lines.forEach(writer::println)
    }
}
