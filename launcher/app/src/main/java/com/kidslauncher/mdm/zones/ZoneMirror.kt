package com.kidslauncher.mdm.zones

import com.kidslauncher.mdm.server.dto.PolicyZone
import kotlinx.serialization.Serializable

/*
 * Design 159 D6 (`docs/design/159-zone-detection-without-google.md`): the phone's mirror of the server's rule - a pure
 * port of the server's `zones::step` (design 64 §3.2, 125b C10, 131, 159 D10/D11), fed by every fix a report carries,
 * so a series check can tell whether its fix would start or confirm a pending side on the server (NEWS). Pessimistic at
 * the clock's edges (L-3): the server stamps a fix at its receipt less its age, so the mirror confirms later than the
 * server might, never sooner - an extra NEWS is the safe side. No Android imports; tested in ZoneMirrorTest, row for
 * row with the server's `zones::tests`.
 */

/** The server's `zones::CONFIRM_GAP` (60 s) plus the clock margin (L-3). */
const val MIRROR_PAIR_MS = 70_000L

/** The server's `zones::COARSE_CONFIRM_GAP` (10 min) plus the clock margin. */
const val MIRROR_COARSE_PAIR_MS = 10 * 60_000L + 10_000L

/** The server's `zones::WIFI_CONFIRM_WITHIN` (10 min) less the clock margin: the Wi-Fi-alone and link windows end here. */
const val MIRROR_WIFI_WITHIN_MS = 10 * 60_000L - 10_000L

/** What a fix can say about a zone, as the server's `zones::FixClass`. */
@Serializable
enum class MirrorClass {
    COARSE,
    WIFI_ALONE,
    FINE,
    ;

    companion object {
        /** The server's `FixClass::of`. */
        fun of(provider: String?, check: String?): MirrorClass = when {
            provider in COARSE_PROVIDERS -> COARSE
            // The Wi-Fi providers, the server's `models::WIFI_PROVIDERS`.
            provider in com.kidslauncher.mdm.places.PRINT_WIFI_PROVIDERS && check == null -> WIFI_ALONE
            else -> FINE
        }
    }
}

/** Design 159 D10, the server's `zones::gps_start`: a satellite fix, or a Wi-Fi fix a `gps` fix agreed with (`gnss`;
 * the owner's Q2, 2026-12-14). */
fun gpsStart(provider: String?, check: String?): Boolean = provider == "gps" || check == FIX_CHECK_GNSS

private const val FIX_CHECK_GNSS = "gnss"
private const val FIX_CHECK_LINK = "link"

/** One zone's rule state as the server keeps it: the confirmed [side] (`true` inside, `null` not known), the pending
 * side with its time, class and GPS start, and the cursor (the newest fix read). */
@Serializable
data class MirrorState(
    val side: Boolean? = null,
    val pendingSide: Boolean? = null,
    val pendingAtMs: Long = 0,
    val pendingClass: MirrorClass = MirrorClass.FINE,
    val pendingGps: Boolean = false,
    val cursorMs: Long? = null,
)

/** What one fix did to a zone's state. */
enum class MirrorStep {
    /** Not newer than the cursor, or nothing moved but the cursor. */
    NONE,

    /** A pending side started (NEWS `pair=start`). */
    START,

    /** A pending side confirmed (NEWS `pair=second`). */
    SECOND,

    /** A pending side dropped by a sure fix on the zone's side. */
    DROP,
}

/** The server's `zones::step` for [fix] through [zone]'s [state]: the new state and what moved. [confirmedWifi]: the
 * zone has a confirmed router (the policy serves only unblocked rows), rule 2's condition. */
fun mirrorStep(state: MirrorState, zone: PolicyZone, fix: QueuedFix, confirmedWifi: Boolean = zone.networks.isNotEmpty()): Pair<MirrorState, MirrorStep> {
    if (state.cursorMs != null && fix.timeMs <= state.cursorMs) return state to MirrorStep.NONE
    val moved = state.copy(cursorMs = fix.timeMs)
    val cls = MirrorClass.of(fix.provider, fix.check)
    val sure = sureSide(fix, zone) ?: return linkConfirm(moved, zone, fix, confirmedWifi)
    if (cls == MirrorClass.WIFI_ALONE && sure) {
        val since = moved.pendingAtMs
        return if (moved.pendingSide == true && moved.pendingClass == MirrorClass.FINE && moved.side != true &&
            fix.timeMs - since in MIRROR_PAIR_MS..MIRROR_WIFI_WITHIN_MS
        ) {
            confirmed(moved, true) to MirrorStep.SECOND
        } else {
            moved to MirrorStep.NONE
        }
    }
    if (moved.side == sure) {
        val step = if (moved.pendingSide != null) MirrorStep.DROP else MirrorStep.NONE
        return moved.copy(pendingSide = null, pendingAtMs = 0, pendingClass = MirrorClass.FINE, pendingGps = false) to step
    }
    if (moved.pendingSide == sure) {
        val gap = if (cls == MirrorClass.COARSE || moved.pendingClass == MirrorClass.COARSE) MIRROR_COARSE_PAIR_MS else MIRROR_PAIR_MS
        return if (fix.timeMs - moved.pendingAtMs < gap) moved to MirrorStep.NONE else confirmed(moved, sure) to MirrorStep.SECOND
    }
    return moved.copy(pendingSide = sure, pendingAtMs = fix.timeMs, pendingClass = cls, pendingGps = gpsStart(fix.provider, fix.check)) to
        MirrorStep.START
}

/** Rule 2 (design 159 D11) for a fix [sureSide] left unsure: a `link` fix, its centre inside a zone with a confirmed
 * router, confirms a pending inside a GPS-backed fix started within the window; nothing else. */
private fun linkConfirm(state: MirrorState, zone: PolicyZone, fix: QueuedFix, confirmedWifi: Boolean): Pair<MirrorState, MirrorStep> {
    if (fix.check != FIX_CHECK_LINK || !confirmedWifi || state.side == true) return state to MirrorStep.NONE
    if (distanceM(fix.latitude, fix.longitude, zone.latitude, zone.longitude) > zone.radiusM) return state to MirrorStep.NONE
    val confirms = state.pendingSide == true && state.pendingGps && fix.timeMs - state.pendingAtMs in MIRROR_PAIR_MS..MIRROR_WIFI_WITHIN_MS
    return if (confirms) confirmed(state, true) to MirrorStep.SECOND else state to MirrorStep.NONE
}

/** The pending side confirmed: it is the side now (the first one silent on the server), nothing pending. */
private fun confirmed(state: MirrorState, side: Boolean) =
    state.copy(side = side, pendingSide = null, pendingAtMs = 0, pendingClass = MirrorClass.FINE, pendingGps = false)

/** A zone's mirror key: its fence fingerprint (id, centre, radius) - a zone moved or resized starts over, as the
 * server's `start_over` forgets. */
fun mirrorKey(zone: PolicyZone): String = fenceFingerprint(listOf(zone))

/** The mirror of every watched zone after [fixes] (a report's location and extras), in time order; a zone gone or
 * changed drops its entry, a new one starts empty (it reads every fix, as the server's unknown side). */
fun mirrorAfter(book: Map<String, MirrorState>, zones: List<PolicyZone>, fixes: List<QueuedFix>): Map<String, MirrorState> {
    val ordered = fixes.sortedBy { it.timeMs }
    return zones.associate { zone ->
        val key = mirrorKey(zone)
        key to ordered.fold(book[key] ?: MirrorState()) { state, fix -> mirrorStep(state, zone, fix).first }
    }
}

/** Design 159 D6: the pair a check's NEWS names - `start` when any zone would start a pending side (a confirm follows),
 * else `second`. */
enum class NewsPair(val wire: String) { START("start"), SECOND("second") }

/** A NEWS: the [pair], the zones (ids) whose pair on a known side it would start ([starts]) or confirm ([seconds]) -
 * an event on the server - and the zones it only [settles]: their side not known yet, so the pair sets the first side
 * silently (design 159 G1). */
data class News(val pair: NewsPair, val starts: Set<Long> = emptySet(), val seconds: Set<Long> = emptySet(), val settles: Set<Long> = emptySet()) {
    /** The zones whose event this NEWS would make or confirm. */
    val zones: Set<Long> get() = starts + seconds
}

/** The NEWS a series already sent, per zone and kind (design 159 G1, code QA M1): a start, a confirm, a settle - at most
 * one of each. */
data class NewsSent(val starts: Set<Long> = emptySet(), val seconds: Set<Long> = emptySet(), val settles: Set<Long> = emptySet()) {
    operator fun plus(news: News) = NewsSent(starts + news.starts, seconds + news.seconds, settles + news.settles)
}

/**
 * Design 159 D6: [fix] is NEWS when, for a zone, the server's rule run on a copy of that zone's mirror would start or
 * confirm a pending side; `null` otherwise (only a drop, or nothing, or not newer than the cursor). Once per zone, per
 * series and per kind ([sent]): a start and a confirm on a known side (an event), and a pair on an unknown side that only
 * settles it - at most three, and no loop (a settled side is known; a pending side starts and confirms once). So a start
 * whose one-shot confirm got no fix still lets a later check's confirm out (code QA M1), and a settling NEWS - still sent:
 * the server knowing the side makes the next crossing an event - never spends the zone's event NEWS (G1).
 */
fun newsOf(book: Map<String, MirrorState>, zones: List<PolicyZone>, fix: QueuedFix, sent: NewsSent = NewsSent()): News? {
    val starts = mutableSetOf<Long>()
    val seconds = mutableSetOf<Long>()
    val settles = mutableSetOf<Long>()
    var anyStart = false
    for (zone in zones) {
        val state = book[mirrorKey(zone)] ?: MirrorState()
        val step = mirrorStep(state, zone, fix).second
        if (step != MirrorStep.START && step != MirrorStep.SECOND) continue
        val (into, spent) = when {
            state.side == null -> settles to sent.settles
            step == MirrorStep.START -> starts to sent.starts
            else -> seconds to sent.seconds
        }
        if (zone.id in spent) continue
        into += zone.id
        if (step == MirrorStep.START) anyStart = true
    }
    if (starts.isEmpty() && seconds.isEmpty() && settles.isEmpty()) return null
    return News(if (anyStart) NewsPair.START else NewsPair.SECOND, starts, seconds, settles)
}
