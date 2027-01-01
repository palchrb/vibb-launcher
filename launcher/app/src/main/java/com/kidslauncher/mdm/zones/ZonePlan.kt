package com.kidslauncher.mdm.zones

import com.kidslauncher.mdm.server.dto.PolicyZone
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Safe zones on the phone (design 64 step 2, `docs/design/64-safe-zones.md` §4) - the pure rules,
 * no Android imports, tested in ZonePlanTest. The phone never judges a zone (decision 1): the
 * platform's fences and the significant-motion sensor are only reasons to take or keep a fix, and
 * every fix goes to the server, whose two-fix rule decides "arrived" and "left". The distances
 * here (the moving series, §4.5) only decide *when* to take a fix and whether one is worth sending
 * now; they never decide a crossing, and the phone keeps no copy of `zone_vectors.json`.
 */

/** At most this many fixes wait for a report ([queueWith]); the server stores at most 20 too. */
const val ZONE_QUEUE_MAX = 20

/** A passive fix less accurate than this is not kept (§4.3): a cell fix of a kilometre would only
 * replace a better cached one. */
const val PASSIVE_ACCURACY_FLOOR_M = 200f

/** An "entering" this soon after its fence was registered is the registration's own echo (AOSP's
 * `GeofenceRegistration.onActive`: unknown -> inside fires at once when the last fix is inside). */
const val FENCE_ECHO_WINDOW_MS = 60_000L

/** A crossing's confirming fix is taken this long after the first (§4.5): the server's pair needs
 * two sure fixes at least 60 s apart, so the arrival is confirmed within about two minutes. */
const val CONFIRM_DELAY_MS = 2 * 60_000L

/** The heartbeat skips its fix while the phone hasn't moved, but at most this long since the last
 * fix of our own (decision 11): a sensor that never fires can't freeze the trail. */
const val STILL_SKIP_MAX_MS = 4 * 60 * 60_000L

/** Design 124 D5 amended 2026-11-25 (code QA M1): past the cap a failed try keeps the vouch, but at most this long since
 * the vouch (the last fresh fix or its renewal) - a sensor that misses a fire and tries that all fail can't vouch for
 * good. Then `QUIET`: the PWA shows the fix's own age. Provisional: the owner may change it. */
const val STILL_CEILING_MS = 24 * 60 * 60_000L

/** The fences we registered (CE prefs `zone_fences`): the policy's zones as registered, their
 * ids, and when (elapsed realtime) - the echo window counts from there. [seen]: the zones whose fence has sent a
 * broadcast since this registration (the late echo, [fenceVerdict]). */
@Serializable
data class FenceRecord(val fingerprint: String, val ids: List<Long>, val registeredAtElapsed: Long, val seen: List<Long> = emptyList())

/** What to do with the platform's fences: remove [remove] (our earlier ids), then add [add]. */
data class FencePlan(val remove: List<Long>, val add: List<PolicyZone>) {
    val isEmpty: Boolean get() = remove.isEmpty() && add.isEmpty()
}

/** The zones as a fence sees them - id, centre, radius - in id order; names never come. */
fun fenceFingerprint(zones: List<PolicyZone>): String =
    zones.sortedBy { it.id }.joinToString(";") { "${it.id},${it.latitude},${it.longitude},${it.radiusM}" }

/**
 * The fences for [zones] (decision 10): [watching] = device owner, enrolled and the policy's mode
 * "interval" (the server sends zones only then). Idempotent - remove ours,
 * add the current set - whenever this process hasn't registered yet ([freshProcess]: fences live
 * in system_server's memory and are gone after a reboot; an update or a crash may have cancelled
 * our PendingIntents) or the zones changed; nothing otherwise. Not watching: every stored fence
 * goes.
 */
fun zoneFencePlan(zones: List<PolicyZone>, watching: Boolean, stored: FenceRecord?, freshProcess: Boolean): FencePlan {
    val wanted = if (watching) zones.distinctBy { it.id }.sortedBy { it.id } else emptyList()
    val storedIds = stored?.ids.orEmpty()
    if (wanted.isEmpty()) return FencePlan(storedIds, emptyList())
    if (!freshProcess && stored != null && stored.fingerprint == fenceFingerprint(wanted)) return FencePlan(emptyList(), emptyList())
    return FencePlan(storedIds, wanted)
}

/** The fence broadcast's verdict (§4.2): a zone not in the current policy is no crossing, nor an
 * "entering" within [FENCE_ECHO_WINDOW_MS] of the registration ([sinceRegisteredMs], elapsed). The
 * record (and its stamp) is written before the first add (qa-design-64-step2-code Q-7), so no
 * record (`null`) or a stamp from before a reboot (negative) is within the window too: an
 * "entering" then is the registration's own echo.
 *
 * A late echo (the owner's Jelly, 2026-11-27): AOSP's `GeofenceManager` judges a new fence at once only with a fix
 * under 5 min old (`MAX_LOCATION_AGE_MS`; removing our last fence also drops its own), else it stays unknown until
 * the next fused fix - on a phone lying still that was the 4-h cap fix, and its unknown -> inside "entering" came
 * 4 h 19 min after the registration, taken as a crossing. Unknown -> outside sends nothing. So:
 * - the phone's newest sure side ([kept], else [reported]; [sureSide]) on the side the fence left is always a crossing,
 *   the window included;
 * - a transition to the side the reported fix ([reported], the side the server has) surely has - an inside by a Wi-Fi
 *   fix alone ([fenceSide]) not counted - with no newer kept fix surely on the other is an echo, whenever it comes;
 * - an "entering" that is the zone's first broadcast since the registration ([firstSinceRegistration]) while the phone
 *   hasn't moved since it ([stillSinceRegistration]) is the registration's echo, whatever the fix's accuracy;
 * - anything else is a crossing (a real one is never dropped). */
enum class FenceVerdict { CROSSING, NOT_OURS, ECHO }

fun fenceVerdict(
    zoneId: Long,
    policyZones: List<PolicyZone>,
    entering: Boolean,
    sinceRegisteredMs: Long?,
    reported: QueuedFix? = null,
    kept: QueuedFix? = null,
    firstSinceRegistration: Boolean = false,
    stillSinceRegistration: Boolean = false,
): FenceVerdict {
    val zone = policyZones.firstOrNull { it.id == zoneId } ?: return FenceVerdict.NOT_OURS
    val keptSide = kept?.let { sureSide(it, zone) }
    val newest = keptSide ?: reported?.let { sureSide(it, zone) }
    if (newest == !entering) return FenceVerdict.CROSSING
    if (entering && (sinceRegisteredMs == null || sinceRegisteredMs < FENCE_ECHO_WINDOW_MS)) return FenceVerdict.ECHO
    if (reported?.let { fenceSide(it, zone) } == entering && keptSide != !entering) return FenceVerdict.ECHO
    if (entering && firstSinceRegistration && stillSinceRegistration) return FenceVerdict.ECHO
    return FenceVerdict.CROSSING
}

/** [sureSide] for a fence's known side: an inside by a Wi-Fi fix nothing confirmed (a print/Wi-Fi provider, no
 * `check`) doesn't count - the server's `FixClass::WifiAlone` never starts an arrival with it; outside it counts. */
fun fenceSide(fix: QueuedFix, zone: PolicyZone): Boolean? =
    sureSide(fix, zone)?.takeUnless { it && fix.provider in com.kidslauncher.mdm.places.PRINT_WIFI_PROVIDERS && fix.check == null }

/**
 * The phone hasn't moved since the fences' registration at [registeredAtElapsedMs] (elapsed realtime): the motion gate
 * says [Motion.STILL] now (a trusted sensor - not distrusted by D7, not missing -, the anchor running, the last fresh
 * fix at rest), the registration is this process's ([processStartElapsedMs] .. [nowElapsedMs]: an older one had a gap
 * nothing watched), and no fire or other evidence of a move came after it - none in this process ([fires] 0: the gate's
 * own start stamp is no move) or the last one ([movedAtElapsedMs]) before the registration. The trigger is armed in the
 * same pass as the registration, and every gap in its watch (a refused arm, a disarm) counts as a move - so does a
 * `STILL` kept across our self-update ([restored], [restoredMotion]) until its next fresh fix: the gap before the
 * registration had no watch, and the first "entering" may be a move made in it.
 */
fun stillSinceRegistration(
    motion: Motion,
    registeredAtElapsedMs: Long,
    processStartElapsedMs: Long,
    nowElapsedMs: Long,
    fires: Int,
    movedAtElapsedMs: Long,
    restored: Boolean = false,
): Boolean = motion == Motion.STILL && !restored &&
    registeredAtElapsedMs in processStartElapsedMs..nowElapsedMs &&
    (fires == 0 || movedAtElapsedMs < registeredAtElapsedMs)

/**
 * The zone watch is on (qa-design-64-step2-code Q-2, the coordinator's decision): device owner,
 * managed, Regularly **with zones**. The fences, the passive feed, the series and the queue hang
 * on this; the heartbeat and the motion gate on [stillWatchActive].
 */
fun zoneWatchActive(owner: Boolean, managed: Boolean, policy: com.kidslauncher.mdm.server.dto.LocationPolicy?): Boolean =
    stillWatchActive(owner, managed, policy) && policy?.zones.orEmpty().isNotEmpty()

/**
 * Design 124 D1: the still rule is on - device owner, managed, Regularly, zones or not. The heartbeat
 * ([heartbeatDue]), the beat's stamp and the backstop counting from it ([backstopAnchorMs]), the
 * motion gate, `still` ([reportStill]) and the balanced path hang on this; without it the location
 * step is today's `locationAction` ([syncLocationAction]).
 */
fun stillWatchActive(owner: Boolean, managed: Boolean, policy: com.kidslauncher.mdm.server.dto.LocationPolicy?): Boolean =
    owner && managed && policy?.mode == "interval"

/** The location step's action and, on a Regularly phone, the heartbeat's verdict (`null` = no
 * heartbeat ran) and the back-off it counted with (for the log line). */
data class SyncLocation(val action: com.kidslauncher.mdm.server.LocationAction, val beat: Heartbeat?, val backoffMs: Long = 0)

/**
 * The sync's location action (design 64 §4.4, design 124 D1). Without the still rule ([stillOn]
 * false: not Regularly, not owner or not managed) it is exactly `locationAction(policy, forced,
 * now - lastOwnFix)`. Regularly: a forced fix is the precise path for [precise] (`locate`, a
 * crossing's confirm) and the balanced one for a crossing's first fix; else [heartbeatDue] decides,
 * a `FIX` taking the balanced path. [lastOwnFixMs] is our last attempt (the back-off's last try),
 * [lastFreshFixMs] our last genuinely fresh fix (the still skip's 4 h, F-3), [stillSinceMs]
 * [MotionFlags.stillSinceMs], [capFails] the failed tries since the vouch's 4 h ran out ([stillCapFailsAfter]).
 */
fun syncLocationAction(
    policy: com.kidslauncher.mdm.server.dto.LocationPolicy?,
    stillOn: Boolean,
    forced: Boolean,
    precise: Boolean,
    nowMs: Long,
    lastOwnFixMs: Long,
    lastBeatMs: Long,
    motion: Motion,
    keptFixAgeMs: Long?,
    lastFreshFixMs: Long,
    stillSinceMs: Long = 0,
    capFails: Int = 0,
    ceilingFromMs: Long = lastFreshFixMs,
): SyncLocation {
    val today = com.kidslauncher.mdm.server.locationAction(policy, forced, nowMs - lastOwnFixMs)
    if (!stillOn || policy == null || policy.mode != "interval") return SyncLocation(today, null)
    if (forced) {
        val fresh = if (precise) com.kidslauncher.mdm.server.LocationAction.FRESH else com.kidslauncher.mdm.server.LocationAction.FRESH_BALANCED
        return SyncLocation(fresh, null)
    }
    val intervalMs = policy.intervalMinutes.coerceAtLeast(com.kidslauncher.mdm.server.MIN_LOCATION_INTERVAL_MINUTES) * 60_000L
    val beat = heartbeatDue(nowMs, lastBeatMs, intervalMs, motion, lastFreshFixMs, keptFixAgeMs, lastOwnFixMs, stillSinceMs, capFails, ceilingFromMs)
    val action = if (beat == Heartbeat.FIX) com.kidslauncher.mdm.server.LocationAction.FRESH_BALANCED else com.kidslauncher.mdm.server.LocationAction.CACHED
    val backoffMs = if (motion == Motion.STILL && capFails > 0) capRetryMs(intervalMs, capFails) else stillBackoffMs(intervalMs, lastOwnFixMs, stillSinceMs)
    return SyncLocation(action, beat, backoffMs)
}

/** What the backstop counts the next fix from: the beat on a Regularly phone (a skip waits a whole
 * interval), our last own fix otherwise. */
fun backstopAnchorMs(stillOn: Boolean, lastBeatMs: Long, lastOwnFixMs: Long): Long = if (stillOn) lastBeatMs else lastOwnFixMs

/** A fix younger than this at the request is one LocationManager just made, not an older
 * last-known or cached one (Q-6). */
const val FRESH_FIX_SLACK_MS = 60_000L

/** The fix a fresh request returned is genuinely new (taken at or after the request, less
 * [FRESH_FIX_SLACK_MS]) - only then may the motion gate say "still from here" (Q-6). */
fun freshOwnFix(fixTimeMs: Long, requestedAtMs: Long): Boolean = fixTimeMs >= requestedAtMs - FRESH_FIX_SLACK_MS

/** A fix waiting for a report (CE prefs `zone_queue`): what [com.kidslauncher.mdm.server.dto.LocationReport]
 * sends. Its key is its time and place - the server's dedupe key. */
@Serializable
data class QueuedFix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float?,
    val timeMs: Long,
    val provider: String? = null,
    val mock: Boolean = false,
    /** The fix's elapsed realtime and boot ([fixAgeMs]); unknown for a fix kept from before. */
    val elapsedMs: Long? = null,
    val bootCount: Int = -1,
    /** Design 131: what confirmed a Wi-Fi fix (`gnss`, `link`); carried by every re-send, never upgraded. */
    val check: String? = null,
    /** A satellite fix's satellites (the fix's extras; `null` unknown): a still vouch needs teaching quality. */
    val satellites: Int? = null,
    /** Design 146 (code QA M3): a `link` Wi-Fi fix's D3 support (design 145), kept with it - never sent. */
    val supported: Boolean = false,
    /** Design 160 (QA M2): a satellite fix's strongest C/N0 and its claimed accuracy (`null` none) - the floor judges a
     * re-read fix as the stream did. Never sent. */
    val maxCn0: Int? = null,
    val claimedM: Float? = null,
    /** Design 160 D3 (code QA L1): its satellites are its stream's sky's, not its own count. */
    val sky: Boolean = false,
) {
    fun sameFix(other: QueuedFix) = timeMs == other.timeMs && latitude == other.latitude && longitude == other.longitude
}

/** [fix]'s age at elapsed realtime [nowElapsedMs] in boot [nowBoot], for the server's `age_ms` (it stamps the fix at
 * receipt minus this, whatever the phone's wall clock says); `null` for a fix of another boot or with no elapsed time. */
fun fixAgeMs(fix: QueuedFix, nowElapsedMs: Long, nowBoot: Int): Long? =
    fix.elapsedMs?.takeIf { fix.bootCount >= 0 && fix.bootCount == nowBoot }?.let { (nowElapsedMs - it).coerceAtLeast(0) }

/** [fix] queued: once (its key), in time order, the newest [max] kept. */
fun queueWith(queue: List<QueuedFix>, fix: QueuedFix, max: Int = ZONE_QUEUE_MAX): List<QueuedFix> {
    val all = if (queue.any { it.sameFix(fix) }) queue else queue + fix
    return all.sortedBy { it.timeMs }.takeLast(max)
}

/** A report's `extra_locations`: the queue without the report's own [location], oldest first; `null`
 * for none (the key left out). */
fun extraLocations(queue: List<QueuedFix>, location: QueuedFix?): List<QueuedFix>? =
    queue.filterNot { location != null && it.sameFix(location) }
        .sortedBy { it.timeMs }
        .takeLast(ZONE_QUEUE_MAX)
        .ifEmpty { null }

/**
 * The queue after a report (§4.5: every reported fix also feeds the queue when its sync fails):
 * taken by the server ([accepted]) - what it carried ([sent], the extras and the location) leaves,
 * whatever was queued meanwhile stays; not taken - the report's [location] joins the queue, so a
 * crossing's fix made in a tunnel arrives with the next report, in order. [locationOff] (location
 * Off, or no zones watched) empties it; the sync also clears it and sends no extras before such a
 * report (Q-5), so nothing kept from before the parent turned it off is ever sent.
 */
fun queueAfterReport(queue: List<QueuedFix>, sent: List<QueuedFix>, location: QueuedFix?, accepted: Boolean, locationOff: Boolean): List<QueuedFix> = when {
    locationOff -> emptyList()
    accepted -> queue.filterNot { q -> sent.any { it.sameFix(q) } || (location != null && location.sameFix(q)) }
    location != null -> queueWith(queue, location)
    else -> queue
}

/** What the significant-motion sensor says (§4.5, design 124 D4): it fired since our last own fix
 * attempt, or we don't know (a new process, no anchor, a refused registration) - [MOVED]; it hasn't
 * since the last attempt but has since the last genuinely fresh fix, which that attempt didn't
 * replace - [STILL_SINCE_TRY]; it hasn't since the last fresh fix - [STILL]; the phone has none or
 * distrusts it (D7) - [NO_SENSOR]: the heartbeat always fixes, today's behaviour. */
enum class Motion { MOVED, STILL_SINCE_TRY, STILL, NO_SENSOR }

/** The heartbeat's call at a sync (§4.4). */
enum class Heartbeat {
    /** The interval hasn't passed since the last heartbeat: the cached fix, as before. */
    NOT_DUE,

    /** Due: a fresh fix of our own. */
    FIX,

    /** Due, but a kept fix (passive or a crossing's) is younger than the interval: report it,
     * no LocationManager call. */
    KEPT,

    /** Due, the phone hasn't moved since our last fresh fix and that was under 4 h ago - or the 4 h ran
     * out, the tries since failed, the next one isn't due ([capRetryMs]) and the vouch is under
     * [STILL_CEILING_MS] old: report the cached fix as still current, no LocationManager call. */
    STILL,

    /** Due, the sensor fired since our last fresh fix but not since our last try (which failed) and the
     * back-off ([stillBackoffMs]) hasn't passed - or it hasn't fired, the vouch is past [STILL_CEILING_MS]
     * and the next try isn't due: the cached fix with its own age - no `still`, no LocationManager call
     * (design 124 D5). */
    QUIET,
}

/**
 * The Regularly heartbeat (design 64 decision 11, design 124 D5): due when [intervalMs] passed since
 * the last heartbeat ([lastBeatMs], wall clock; the clock set back counts as due). Due, it takes no
 * fix when a kept fix **not yet reported** is younger than the interval ([keptFixAgeMs]: the kept
 * slot's fix, zones only; our own reported fixes never count, Q-4) - `KEPT`; when [motion] says the
 * phone hasn't moved since our last genuinely fresh fix ([lastFreshFixMs]) and that is under
 * [STILL_SKIP_MAX_MS] old - `STILL`. Past the 4 h with no fire (amended 2026-11-25): a failed try is
 * no evidence of a move, so after [capFails] failed tries `STILL` goes on until the next one is due
 * ([capRetryMs] from [lastTryMs]) - then `FIX`; the first try at the cap is due at once; past
 * [STILL_CEILING_MS] from the vouch the waits are `QUIET` (code QA M1). A try killed mid-attempt stamped
 * [lastTryMs] but counted nothing: the next waits the same step again (code QA L5). When it fired
 * since the fresh fix but not since our last try ([lastTryMs], `STILL_SINCE_TRY`) and the back-off
 * ([stillBackoffMs] from [stillSinceMs]) hasn't passed since it - `QUIET`. Each due call counts as a
 * heartbeat (the caller stamps it), so a skip waits a whole interval, never the backstop's 9-minute
 * floor. A move (a fire) always gives a try at the next due beat.
 */
fun heartbeatDue(
    nowMs: Long,
    lastBeatMs: Long,
    intervalMs: Long,
    motion: Motion,
    lastFreshFixMs: Long,
    keptFixAgeMs: Long?,
    lastTryMs: Long,
    stillSinceMs: Long,
    capFails: Int = 0,
    ceilingFromMs: Long = lastFreshFixMs,
): Heartbeat {
    val since = nowMs - lastBeatMs
    if (since in 0 until intervalMs) return Heartbeat.NOT_DUE
    if (keptFixAgeMs != null && keptFixAgeMs in 0 until intervalMs) return Heartbeat.KEPT
    // Design 134 revision 4 (code QA M1): the ceiling counts from [ceilingFromMs], which a connected-AP renewal never moves.
    val pastCeiling = stillCeilingPassed(nowMs, ceilingFromMs)
    if (stillSinceOwnFix(motion, nowMs, lastFreshFixMs) && !pastCeiling) return Heartbeat.STILL
    if (motion == Motion.STILL) {
        val waiting = capFails > 0 && nowMs >= lastFreshFixMs && nowMs - lastTryMs in 0 until capRetryMs(intervalMs, capFails)
        return when {
            !waiting -> Heartbeat.FIX
            !pastCeiling -> Heartbeat.STILL
            else -> Heartbeat.QUIET
        }
    }
    if (motion == Motion.STILL_SINCE_TRY && nowMs - lastTryMs in 0 until stillBackoffMs(intervalMs, lastTryMs, stillSinceMs)) return Heartbeat.QUIET
    return Heartbeat.FIX
}

/**
 * Design 124 D5, amended 2026-11-25: how long `STILL` waits after the [fails]-th failed try since the
 * vouch's 4 h ran out (no fire meanwhile) before the next try - the next two beats (one interval
 * each), then 1 h, 2 h, and every [STILL_SKIP_MAX_MS] after; never under the interval. A cap try
 * failed at 15:32 on a 10-min interval tries again at 15:42, 15:52, 16:52, 18:52, then every 4 h.
 */
fun capRetryMs(intervalMs: Long, fails: Int): Long = when {
    fails <= 2 -> intervalMs
    fails == 3 -> 60 * 60_000L
    fails == 4 -> 2 * 60 * 60_000L
    else -> STILL_SKIP_MAX_MS
}.coerceAtLeast(intervalMs)

/**
 * The failed tries since the vouch's 4 h ran out, after an attempt ([fails] before it; CE prefs
 * `zone_watch` `still_cap_fails_v1`): a genuinely fresh fix ([fresh]) or a renewal ([renewed]) of the
 * vouch - none; the heartbeat's own `FIX` while [motion] was `STILL` (so a try at or past the cap) that
 * failed with no fire during it ([held]) - one more; else as before. A fire needs a fresh fix before
 * the motion is `STILL` again, so it starts the count over too.
 */
fun stillCapFailsAfter(fails: Int, beat: Heartbeat?, motion: Motion, fresh: Boolean, renewed: Boolean, held: Boolean): Int = when {
    fresh || renewed -> 0
    beat == Heartbeat.FIX && motion == Motion.STILL && held -> fails + 1
    else -> fails
}

/**
 * The phone may say its reported fix is still current ([reportStill], the heartbeat's `STILL`): the
 * sensor hasn't fired since the vouch ([stillFromMs], the last fresh fix or its renewal) and the vouch
 * is under 4 h old ([stillSinceOwnFix]) - or older but under [STILL_CEILING_MS], the tries since failed
 * ([capFails] > 0; amended 2026-11-25: a failed try is no evidence of a move) and the fix it re-sends is
 * the vouch itself ([cachedIsVouch]: never a promoted kept fix or a fallback, code QA L4).
 */
fun stillVouched(motion: Motion, nowMs: Long, stillFromMs: Long, capFails: Int, cachedIsVouch: Boolean = true, ceilingFromMs: Long = stillFromMs): Boolean =
    !stillCeilingPassed(nowMs, ceilingFromMs) && (
        stillSinceOwnFix(motion, nowMs, stillFromMs) ||
            (motion == Motion.STILL && capFails > 0 && cachedIsVouch && nowMs >= stillFromMs)
        )

/**
 * (A)'s 24-h ceiling ([STILL_CEILING_MS]) has passed since [ceilingFromMs] - the last fresh fix or its renewal by a zone
 * link or an Apple fix, never by the connected AP (design 134 revision 4, code QA M1): a phone lying on its router with
 * no fresh fix goes `QUIET` at 24 h whatever the witness says. A clock set back counts as not passed.
 */
fun stillCeilingPassed(nowMs: Long, ceilingFromMs: Long): Boolean = nowMs - ceilingFromMs >= STILL_CEILING_MS

/**
 * Code QA H1: what a cap try (the heartbeat's `FIX` while the motion is `STILL`) takes from its attempt -
 * the fix it asked for only when genuinely fresh ([fixTimeMs] at [requestedAtMs], [freshOwnFix]) and not
 * one the Wi-Fi places call not fresh ([notFresh]: an unchecked or fallback learned fix, a cell fix), or
 * the renewed vouch ([renewed]); `null` [fixTimeMs] = none. Anything else - and never a last-known
 * fallback - leaves the vouch the cached fix.
 */
fun capTryTakes(fixTimeMs: Long?, requestedAtMs: Long, notFresh: Boolean, renewed: Boolean): Boolean =
    renewed || (fixTimeMs != null && !notFresh && freshOwnFix(fixTimeMs, requestedAtMs))

/**
 * Code QA H1: a cap try that took nothing ([capTryTakes] false) re-sends the vouch with `still` when the
 * cached fix is the vouch ([cachedTimeMs] = [vouchTimeMs], the last fresh fix's time), no fire came during
 * the attempt ([held]) and [stillVouched] holds with the count after it ([vouched]); else it reports no fix
 * (P-L3: an old fix is never sent without `still`).
 */
fun capTryResends(cachedTimeMs: Long?, vouchTimeMs: Long, held: Boolean, vouched: Boolean): Boolean =
    held && vouched && cachedTimeMs == vouchTimeMs

/**
 * Design 124 D5: how long the heartbeat waits after a failed try once the sensor fired since the last
 * fresh fix (`STILL_SINCE_TRY`; past the cap while `STILL` it is [capRetryMs] since 2026-11-25) - as
 * long as it had already been still at that try ([lastTryMs] - [stillSinceMs]), at least the interval,
 * at most [STILL_SKIP_MAX_MS]. After a move at 20:10, failures from 20:30 try at 20:30, 21:00, 21:30,
 * 22:30, 00:30, 04:30.
 */
fun stillBackoffMs(intervalMs: Long, lastTryMs: Long, stillSinceMs: Long): Long =
    (lastTryMs - stillSinceMs).coerceAtMost(STILL_SKIP_MAX_MS).coerceAtLeast(intervalMs)

/** The motion sensor hasn't fired since our last genuinely fresh fix ([lastFreshFixMs]), and that
 * fix is under [STILL_SKIP_MAX_MS] old: the phone is still where the reported fix says. */
fun stillSinceOwnFix(motion: Motion, nowMs: Long, lastFreshFixMs: Long): Boolean =
    motion == Motion.STILL && nowMs - lastFreshFixMs in 0 until STILL_SKIP_MAX_MS

/**
 * The report's `zone_watch.still` (qa-design-64-step2-code Q-3, design 124 D1): on a Regularly phone,
 * zones or not, a sync that re-sends the cached fix ([action] `CACHED`) while [stillVouched] says
 * the phone hasn't moved tells the server the fix is still current, so "Here now" and "Hasn't moved
 * since" count from this report - the fix's own time is never rewritten. A fresh fix is current
 * anyway; never without the still rule ([stillOn]).
 */
fun reportStill(
    stillOn: Boolean,
    action: com.kidslauncher.mdm.server.LocationAction,
    motion: Motion,
    nowMs: Long,
    lastFreshFixMs: Long,
    capFails: Int = 0,
    cachedIsVouch: Boolean = true,
    ceilingFromMs: Long = lastFreshFixMs,
): Boolean = stillOn && action == com.kidslauncher.mdm.server.LocationAction.CACHED &&
    stillVouched(motion, nowMs, lastFreshFixMs, capFails, cachedIsVouch, ceilingFromMs)

/**
 * The motion gate's state (design 124 D3), in memory; a new process starts moved - or, right after our own self-update,
 * as the old process left it at the commit ([restoredMotion], the owner's Jelly 2026-12-15).
 * [movedSinceFresh]: the trigger fired (or we don't know) since our last genuinely fresh fix;
 * [movedSinceTry]: since our last heartbeat try; [fires] counts every fire and mark, so an attempt
 * compares it with the count read before its LocationManager call (M1: a fire during the attempt is
 * never erased); [stillSinceMs]: when the phone last became still - a fresh fix's time, or the first
 * failed try after a move -, what [stillBackoffMs] counts from; [movingAtFresh]: the last fresh fix
 * says the phone was moving ([fixMoving]) - a car the sensor may not hear, so no `STILL` or `QUIET`
 * until a fresh fix at rest; [movedAtElapsedMs]: when (elapsed realtime) the last fire or mark came - design 125 D9
 * uses no scan result from before it; [mismatchSinceFresh]: design 134 D16 - a scan mismatch ended `STILL` and no fire
 * came since the vouch, so the next fresh fix is still design 124 D7's evidence (D18); [restored]: kept across our
 * self-update ([restoredMotion]) - the gap nothing watched: no D7 contradiction and no fence echo until the next fresh
 * fix or a move; [selfUpdateAtElapsedMs]: the restored flags say `MOVED` until this process's trigger is armed within
 * [SELF_UPDATE_RESTORE_MAX_MS] of the commit's stamp ([armed]); 0 = not waiting.
 */
data class MotionFlags(
    val movedSinceFresh: Boolean = true,
    val movedSinceTry: Boolean = true,
    val fires: Int = 0,
    val stillSinceMs: Long = 0,
    val movingAtFresh: Boolean = false,
    val movedAtElapsedMs: Long = 0,
    val mismatchSinceFresh: Boolean = false,
    val restored: Boolean = false,
    val selfUpdateAtElapsedMs: Long = 0,
) {
    /** A fire, or other evidence of a move (a crossing, a side change, Off, the anchor gone), at [atElapsedMs]. */
    fun moved(atElapsedMs: Long): MotionFlags =
        copy(movedSinceFresh = true, movedSinceTry = true, fires = fires + 1, movedAtElapsedMs = atElapsedMs, mismatchSinceFresh = false, restored = false, selfUpdateAtElapsedMs = 0)

    /**
     * Design 134 D16 (revision 3): the cap try's conclusive scan clearly isn't the vouch's place - `STILL` ends as if
     * the sensor had fired before the try and the try had failed: moved since the fresh fix (`STILL_SINCE_TRY`, so
     * design 124's `QUIET` back-off from [nowMs]), not since the try. No fire is counted (the sensor didn't fire) and
     * [mismatchSinceFresh] keeps D7 for the next fresh fix. With a fire during the attempt ([firesAtStart]) nothing.
     */
    fun scanMismatch(firesAtStart: Int, nowMs: Long): MotionFlags =
        if (fires != firesAtStart) this else copy(movedSinceFresh = true, movedSinceTry = false, stillSinceMs = nowMs, mismatchSinceFresh = true)

    /**
     * After one of our own attempts begun at [firesAtStart]: with a fire since, nothing clears. A
     * genuinely fresh fix ([freshFixMs], its time; `null` = none) clears both, whatever asked for it,
     * and [moving] says whether it was taken on the move. A failure clears [movedSinceTry] only after
     * the heartbeat's own `FIX` ([heartbeat]; L7: a failed `locate`, low-battery or crossing fix
     * clears nothing) - the phone still from [nowMs] when it had moved before. Design 134 D4: a [withheld] try (its scan
     * inconclusive after a move, no fresh fix) is no failure - nothing clears.
     */
    fun afterTry(firesAtStart: Int, freshFixMs: Long?, heartbeat: Boolean, nowMs: Long, moving: Boolean = false, withheld: Boolean = false): MotionFlags = when {
        fires != firesAtStart -> this
        freshFixMs != null -> copy(movedSinceFresh = false, movedSinceTry = false, stillSinceMs = freshFixMs, movingAtFresh = moving, mismatchSinceFresh = false, restored = false, selfUpdateAtElapsedMs = 0)
        !heartbeat || withheld || !movedSinceTry -> this
        else -> copy(movedSinceTry = false, stillSinceMs = nowMs)
    }

    /** The [Motion]: [sensor] - the phone has one and trusts it (D7); [anchor] - the anchor service
     * runs, which keeps our UID out of the idle state the sensor service skips (D4, D8). A last fresh
     * fix on the move is `MOVED` whatever the trigger said: every due beat fixes. */
    fun motion(sensor: Boolean, anchor: Boolean): Motion = when {
        !sensor -> Motion.NO_SENSOR
        !anchor || movedSinceTry || movingAtFresh || selfUpdateAtElapsedMs > 0 -> Motion.MOVED
        movedSinceFresh -> Motion.STILL_SINCE_TRY
        else -> Motion.STILL
    }

    /** This process's trigger armed at [nowElapsedMs]: restored flags vouch from here when the arm came within
     * [SELF_UPDATE_RESTORE_MAX_MS] of the self-update's stamp, else they are a move (a gap nothing watched). */
    fun armed(nowElapsedMs: Long): MotionFlags = when {
        selfUpdateAtElapsedMs <= 0 -> this
        nowElapsedMs - selfUpdateAtElapsedMs in 0..SELF_UPDATE_RESTORE_MAX_MS -> copy(selfUpdateAtElapsedMs = 0)
        else -> moved(nowElapsedMs)
    }

    /** The self-update's stamp ([restoredMotion]), with this boot's count and elapsed realtime at the commit. */
    fun kept(bootCount: Int, elapsedMs: Long): KeptMotion =
        KeptMotion(movedSinceFresh, movedSinceTry, stillSinceMs, movingAtFresh, bootCount, elapsedMs)
}

/** Our own self-update's restart (the Jelly's took about 10 s): the new process keeps the old one's flags only when
 * it reads the stamp and arms its trigger within this of the commit (elapsed realtime, the same boot). */
const val SELF_UPDATE_RESTORE_MAX_MS = 3 * 60_000L

/**
 * The heartbeat's flags as the launcher left them right before committing its own update (CE prefs `zone_watch`
 * `motion_flags_v1`, written with `commit`, removed by the next change, a failed commit or the new process's read), with
 * the boot ([bootCount], `Settings.Global.BOOT_COUNT`) and elapsed realtime ([elapsedMs]) of the stamp. Not kept: the
 * fire count (each process compares its own), [MotionFlags.movedAtElapsedMs] (a new process starts it at its start: no
 * scan from before the gap vouches, design 125 D9) and [MotionFlags.mismatchSinceFresh] (D18 would make the next fresh
 * fix D7 evidence across a gap nothing watched).
 */
@Serializable
data class KeptMotion(
    val movedSinceFresh: Boolean,
    val movedSinceTry: Boolean,
    val stillSinceMs: Long,
    val movingAtFresh: Boolean,
    val bootCount: Int,
    val elapsedMs: Long,
)

/**
 * A new process's flags (the owner's Jelly, 2026-12-15: lying still from 22:06, the self-update at 11:01 started moved,
 * and its first beat reported a ±158 m router fix as fresh over the ±18 m vouch): the self-update's stamp ([kept]) when
 * it is this boot's ([nowBoot] known and the stamp's) and at most [SELF_UPDATE_RESTORE_MAX_MS] old by elapsed realtime -
 * [MotionFlags.restored], `MOVED` until the trigger is armed ([MotionFlags.armed]); else moved at [nowElapsedMs], as
 * before (a crash, the low-memory killer, a reboot: a gap nothing watched).
 */
fun restoredMotion(kept: KeptMotion?, nowBoot: Int, nowElapsedMs: Long): MotionFlags {
    val fresh = MotionFlags(movedAtElapsedMs = nowElapsedMs)
    if (kept == null || nowBoot < 0 || kept.bootCount != nowBoot || kept.elapsedMs <= 0) return fresh
    if (nowElapsedMs - kept.elapsedMs !in 0..SELF_UPDATE_RESTORE_MAX_MS) return fresh
    return fresh.copy(
        movedSinceFresh = kept.movedSinceFresh,
        movedSinceTry = kept.movedSinceTry,
        stillSinceMs = kept.stillSinceMs,
        movingAtFresh = kept.movingAtFresh,
        restored = true,
        selfUpdateAtElapsedMs = kept.elapsedMs,
    )
}

/** The flags when the gate first loads at [nowElapsedMs]: [current] stands once anything moved it in this process (a
 * fire or mark before the load is a move); else [restoredMotion]. */
fun loadedMotion(current: MotionFlags, kept: KeptMotion?, nowBoot: Int, nowElapsedMs: Long): MotionFlags =
    if (current.fires != 0) current else restoredMotion(kept, nowBoot, nowElapsedMs)

/** A fire is the start of the still time only when the trigger was armed again this soon after it (the zones' series
 * re-arms at once); a later arm leaves a gap nothing watched, and the still time starts at that arm ([StillOrigin]). */
const val STILL_REARM_SLACK_MS = 60_000L

/** Where a fresh fix lies against the one before it ([placeAgainst]). */
enum class Place { SAME, APART, UNKNOWN }

/** A new process keeps the still origin only when it was last seen alive this recently ([StillOrigin.afterRestart]): the
 * backstop's 30 min between syncs and Doze's delay on it; a longer gap may hide a move nothing watched. */
const val STILL_RESTART_GAP_MAX_MS = 45 * 60_000L

/** A fresh fix ([fresh]) against the last fresh one ([previous]), by design 124 D7's distance with each fix's real
 * accuracy (a far fix is far whatever its accuracy, code QA H2): further apart than both accuracies and
 * [CONTRADICTION_SLACK_M] is [Place.APART], else [Place.SAME]; a missing or unusable accuracy, or no previous fix, is
 * [Place.UNKNOWN] - which [StillOrigin.afterFreshFix] counts as elsewhere. */
fun placeAgainst(previous: QueuedFix?, fresh: QueuedFix): Place {
    fun known(accuracy: Float?) = accuracy?.takeIf { it.isFinite() && it >= 0f }
    val old = previous ?: return Place.UNKNOWN
    val a = known(old.accuracy) ?: return Place.UNKNOWN
    val b = known(fresh.accuracy) ?: return Place.UNKNOWN
    val d = distanceM(old.latitude, old.longitude, fresh.latitude, fresh.longitude)
    return if (d > a + b + CONTRADICTION_SLACK_M) Place.APART else Place.SAME
}

/**
 * When the phone went still (the owner's report, 2026-11-27: still from the last motion fire at 22:26, Locate said
 * "Hasn't moved since 02:58", the newest fix's time): the instant from which the motion trigger has watched with no fire
 * and our fresh fixes have stayed at one place, sent as its age, `zone_watch.still_since_age_ms` ([reportedAgeMs]).
 * Kept in `ZoneWatch`'s prefs ([afterRestart]). Every time on the trusted clock - a fix's as now minus its age by elapsed
 * realtime (`trustedTimeMs`).
 * - [sinceMs]: the last fire ([fired]) or other evidence of a move ([marked]), the arm that ended a gap ([armed]), or a
 *   fresh fix that isn't at the last fresh fix's place ([afterFreshFix]); 0 = none yet.
 * - [watching]: the trigger is armed and hasn't fired since [sinceMs]. A fire disarms it; an arm within
 *   [STILL_REARM_SLACK_MS] of the fire (the zones' series) keeps the fire's time, a later one starts the time at the arm
 *   (without zones the trigger waits for the next sync: the phone may have moved on unheard, so such a phone shows
 *   the first sync after the fire, not the fire).
 * - [unconfirmed]: the kept time waits for the next fresh fix, which decides ([afterFreshFix]: at the last fresh fix's
 *   place it stands, else the time starts at that fix) - after a new process kept a watching origin seen alive within
 *   [STILL_RESTART_GAP_MAX_MS] ([afterRestart]), or a fence crossing while the trigger watched still ([crossed]).
 * - [settle]: a fix on the move, or a scan mismatch ([mismatched]), said the phone moved without a fire; the next fresh
 *   fix at rest starts the time, whatever fires and arms come first (code QA M2).
 * - [aliveMs]: when a report last read it ([alive]), what a new process measures its gap from.
 */
@Serializable
data class StillOrigin(
    val sinceMs: Long = 0,
    val watching: Boolean = false,
    val unconfirmed: Boolean = false,
    val settle: Boolean = false,
    val aliveMs: Long = 0,
) {
    /** The trigger fired at [nowMs] (and disarmed itself). */
    fun fired(nowMs: Long): StillOrigin = copy(sinceMs = nowMs, watching = false, unconfirmed = false)

    /** Evidence of a move the sensor may have missed (a crossing, a side change, Off) at [nowMs]; the trigger as it was. */
    fun marked(nowMs: Long): StillOrigin = copy(sinceMs = nowMs, unconfirmed = false)

    /** A fence crossing at [nowMs]. With [still] (`stillSinceRegistration`: the trusted trigger watched with no fire since
     * the registration) a watching origin is only [unconfirmed] - the owner's Jelly (2026-12-05): a stray network fix
     * made the fence send an exit at 04:04 while the phone lay at home, and Locate said "Hasn't moved since 04:04" all
     * day; else it is [marked]. */
    fun crossed(nowMs: Long, still: Boolean): StillOrigin =
        if (still && watching && sinceMs > 0) copy(unconfirmed = true) else marked(nowMs)

    /** Nothing watches any more (disarmed, the registration refused, the anchor stopped): the next arm starts the time. */
    fun unwatched(): StillOrigin = copy(watching = false, unconfirmed = false)

    /** The trigger armed at [nowMs]. */
    fun armed(nowMs: Long): StillOrigin = when {
        watching -> this
        unconfirmed -> copy(watching = true)
        sinceMs > 0 && nowMs - sinceMs in 0..STILL_REARM_SLACK_MS -> copy(watching = true)
        else -> copy(sinceMs = nowMs, watching = true, unconfirmed = false)
    }

    /** A scan mismatch ended `STILL` at [nowMs] (design 134 D16): moved at some time unheard. */
    fun mismatched(nowMs: Long): StillOrigin = copy(sinceMs = nowMs, unconfirmed = false, settle = true)

    /**
     * A genuinely fresh fix of ours at [fixMs] (trusted clock) with no fire during its attempt, whatever the gate said
     * (code QA H1): [moving] ([fixMoving]) waits for one at rest; [noSensor] - the gate had no sensor it trusts (none,
     * or distrusted by D7), so nothing watched - starts the time at the fix; so does a fix that isn't at the last fresh
     * fix's place ([place] not [Place.SAME]: apart, or unknown, code QA H2), before or after a fire (code QA M1: the
     * owner's evening - all at home - keeps the fire's time). [unconfirmed] the same: at the same place the kept time
     * stands.
     */
    fun afterFreshFix(fixMs: Long, moving: Boolean, place: Place, noSensor: Boolean): StillOrigin = when {
        moving -> copy(sinceMs = fixMs, unconfirmed = false, settle = true)
        settle || noSensor || place != Place.SAME -> copy(sinceMs = fixMs, unconfirmed = false, settle = false)
        else -> copy(unconfirmed = false)
    }

    /** As a new process reads it at [nowMs]: a watching origin last seen alive within [STILL_RESTART_GAP_MAX_MS] waits for
     * the first fresh fix; any other starts at the next arm (code QA L2). */
    fun afterRestart(nowMs: Long): StillOrigin =
        if (watching && sinceMs > 0 && nowMs - aliveMs in 0..STILL_RESTART_GAP_MAX_MS) {
            copy(watching = false, unconfirmed = true)
        } else {
            copy(watching = false, unconfirmed = false)
        }

    /** Read by a report at [nowMs]: the restart's gap counts from here. */
    fun alive(nowMs: Long): StillOrigin = copy(aliveMs = nowMs)

    /** `zone_watch.still_since_age_ms` for a report at [nowMs] that says [still]: only while the trigger watches and
     * nothing waits for a fix; `null` otherwise (the server then reads the fix's own time, as before). An age, so the
     * server reads it on its own clock as it reads a fix's `age_ms` (code QA M3). */
    fun reportedAgeMs(still: Boolean, nowMs: Long): Long? =
        sinceMs.takeIf { still && it > 0 && watching && !unconfirmed && !settle }?.let { (nowMs - it).coerceAtLeast(0) }
}

/** A fresh fix this fast is on the move (design 124, the moving car): walking pace is about 1.4 m/s. */
const val MOVING_SPEED_MPS = 1.5f

/** Without a speed, a fresh fix further than this and both accuracies from the last one is on the move. */
const val MOVING_SLACK_M = 200.0

/**
 * Design 124, the moving car: Android counts "sitting in a moving car" as significant motion, but a
 * vendor's sensor may miss a smooth drive once re-armed mid-trip, and `STILL` would then vouch for a
 * fix on the road for up to 4 h. A genuinely fresh fix ([fix]) says the phone is moving when its speed
 * ([speedMps], `null` = none) is over [MOVING_SPEED_MPS]; without a speed, when it lies further than
 * [MOVING_SLACK_M] and both accuracies from the previous fresh fix ([previousFresh]) taken at most
 * [windowMs] (the interval) before it.
 */
fun fixMoving(speedMps: Float?, fix: QueuedFix, previousFresh: QueuedFix?, windowMs: Long): Boolean {
    if (speedMps != null && speedMps.isFinite()) return speedMps > MOVING_SPEED_MPS
    val previous = previousFresh ?: return false
    if (fix.timeMs - previous.timeMs !in 0..windowMs) return false
    fun accuracy(q: QueuedFix) = q.accuracy?.takeIf { it.isFinite() && it >= 0f } ?: 0f
    val slack = MOVING_SLACK_M + accuracy(previous) + accuracy(fix)
    return distanceM(previous.latitude, previous.longitude, fix.latitude, fix.longitude) > slack
}


/** What an attempt reads before its LocationManager call, together (M1): the motion, the fire count
 * it compares after, [MotionFlags.stillSinceMs] for the back-off and [MotionFlags.movedAtElapsedMs] for design 125's
 * scan rule; [mismatched]: design 134 D18 - `STILL_SINCE_TRY` only because a scan mismatch ended `STILL`, no fire since
 * the vouch: design 124 D7 checks a fresh fix as if `STILL`. */
data class MotionSnapshot(
    val motion: Motion,
    val fires: Int,
    val stillSinceMs: Long,
    val movedAtElapsedMs: Long = 0,
    val mismatched: Boolean = false,
    val restored: Boolean = false,
)

/** Design 134 D18: a fresh fix taken now is design 124 D7's evidence - the gate said `STILL`, or `STILL_SINCE_TRY` only
 * because a scan mismatch ended it with no fire since the vouch ([MotionFlags.mismatchSinceFresh]); never while the
 * flags are [MotionFlags.restored] - nothing watched the gap, so a fix elsewhere proves no lie. */
fun d7Applies(motion: Motion, mismatchSinceFresh: Boolean, restored: Boolean = false): Boolean =
    !restored && (motion == Motion.STILL || (motion == Motion.STILL_SINCE_TRY && mismatchSinceFresh))

/** A sensor caught lying is distrusted this long, and two contradictions count within it (D7). */
const val MOTION_DISTRUST_MS = 7 * 24 * 60 * 60_000L

/** A contradiction needs both fixes at least this accurate (D7): a cell fix proves nothing. */
const val CONTRADICTION_ACCURACY_MAX_M = 100f

/** ... and them further apart than both accuracies and this. */
const val CONTRADICTION_SLACK_M = 200.0

/**
 * Design 124 D7: a genuinely fresh own fix ([fresh]) taken while the gate said `STILL` contradicts
 * the sensor when it lies further from the vouched fix ([vouched], the reported one) than both
 * accuracies and [CONTRADICTION_SLACK_M], both accuracies known and within
 * [CONTRADICTION_ACCURACY_MAX_M].
 */
fun motionContradiction(vouched: QueuedFix?, fresh: QueuedFix): Boolean {
    fun good(accuracy: Float?) = accuracy?.takeIf { it.isFinite() && it >= 0f && it <= CONTRADICTION_ACCURACY_MAX_M }
    val old = vouched ?: return false
    val a = good(old.accuracy) ?: return false
    val b = good(fresh.accuracy) ?: return false
    return distanceM(old.latitude, old.longitude, fresh.latitude, fresh.longitude) > a + b + CONTRADICTION_SLACK_M
}

/** The sensor's record after a contradiction (D7): the instants of the last 7 days', and at the
 * second the distrust's end ([distrustUntilMs]; 0 = none) - the list then starts over. */
data class MotionTrust(val contradictions: List<Long>, val distrustUntilMs: Long)

fun trustAfterContradiction(recent: List<Long>, nowMs: Long): MotionTrust {
    val kept = recent.filter { nowMs - it in 0 until MOTION_DISTRUST_MS } + nowMs
    return if (kept.size >= 2) MotionTrust(emptyList(), nowMs + MOTION_DISTRUST_MS) else MotionTrust(kept, 0)
}

/** Distrusted until [untilMs] - never longer than [MOTION_DISTRUST_MS] from now, whatever the clock did. */
fun motionDistrusted(untilMs: Long, nowMs: Long): Boolean = untilMs - nowMs in 1..MOTION_DISTRUST_MS

/** Design 124 D9: the balanced fix is enough - its accuracy known and within
 * [PASSIVE_ACCURACY_FLOOR_M] (a rural cell fix can be kilometres); else GPS is asked once. */
fun balancedEnough(accuracyM: Float?): Boolean = accuracyM != null && accuracyM.isFinite() && accuracyM <= PASSIVE_ACCURACY_FLOOR_M

/** D9's keep-the-better: the GPS fix ([gpsM]) replaces the balanced one ([balancedM]) only with an
 * accuracy of its own better than the balanced one's (a missing accuracy is the worst). */
fun gpsBetter(balancedM: Float?, gpsM: Float?): Boolean =
    gpsM != null && gpsM.isFinite() && (balancedM == null || !balancedM.isFinite() || gpsM < balancedM)

/** A mock fix's key for the count (Q-9): its time and place, so the same fix read again through
 * another provider or the passive feed counts once. */
fun mockKey(timeMs: Long, latitude: Double, longitude: Double): String = "$timeMs,$latitude,$longitude"

/** How many counted mock fixes' keys the phone remembers (Q-9). */
const val MOCK_KEYS_KEPT = 8

/** The mock count's step (Q-9): [key] already counted - `null` (nothing to count); else the keys
 * to keep, the newest [MOCK_KEYS_KEPT]. */
fun mockKeysAfter(recent: List<String>, key: String): List<String>? =
    if (key in recent) null else (recent + key).takeLast(MOCK_KEYS_KEPT)

/** Why a fix is or isn't kept. */
enum class FixVerdict { KEEP, MOCK, INACCURATE, NOT_NEWER }

/**
 * A fix the platform hands us (§4.3, decision 14): a mock fix (`Location.isMock`) counts for
 * nothing in a release build ([acceptMock] false) - [FixVerdict.MOCK], counted by the caller; the
 * debug build takes it (the emulator's test provider). [requireBetter] (the passive feed): also
 * refused without an accuracy, less accurate than [floorM], or not newer than the newest fix the
 * phone knows ([cachedTimeMs], `null` = none) - it then goes to the kept slot, never the cached
 * (reported) fix: only a due heartbeat (`KEPT`) or a crossing promotes it, so the trail stays as
 * dense as the parent's interval (Q-1).
 */
fun fixVerdict(
    isMock: Boolean,
    acceptMock: Boolean,
    requireBetter: Boolean = false,
    accuracyM: Float? = null,
    timeMs: Long = 0,
    cachedTimeMs: Long? = null,
    floorM: Float = PASSIVE_ACCURACY_FLOOR_M,
): FixVerdict = when {
    isMock && !acceptMock -> FixVerdict.MOCK
    !requireBetter -> FixVerdict.KEEP
    accuracyM == null || accuracyM.isNaN() || accuracyM > floorM -> FixVerdict.INACCURATE
    cachedTimeMs != null && timeMs <= cachedTimeMs -> FixVerdict.NOT_NEWER
    else -> FixVerdict.KEEP
}

/** The passive feed's filter (§4.3): [fixVerdict] with the accuracy floor and "newer than the
 * cached fix". */
fun passiveFixWorth(cachedTimeMs: Long?, isMock: Boolean, accuracyM: Float?, timeMs: Long, acceptMock: Boolean, floorM: Float = PASSIVE_ACCURACY_FLOOR_M): FixVerdict =
    fixVerdict(isMock, acceptMock, requireBetter = true, accuracyM = accuracyM, timeMs = timeMs, cachedTimeMs = cachedTimeMs, floorM = floorM)

// --- Design 145: our own GPS stream never reaches the trail by the side door ---

/** A span covers fixes this long before its start was stamped (a fix up to a second old at the registration). */
const val OWN_ECHO_LEAD_MS = 1_000L

/** ... and this long after its stop (an echo relayed a moment later). */
const val OWN_ECHO_TAIL_MS = 2_000L

/** One GPS stream of ours by elapsed realtime: stamped [fromMs] before its request, [toMs] at its stop (`null` while it
 * runs, or when the stop was lost - then it counts at most to [fromMs] + [durationMs], the request's own duration). */
data class StreamSpan(val fromMs: Long, val toMs: Long?, val durationMs: Long) {
    /** The last elapsed time an echo of it is judged ours. */
    val endMs: Long get() = (toMs ?: (fromMs + durationMs)) + OWN_ECHO_TAIL_MS
}

/** Design 145 D7(b): a fix of elapsed time [fixElapsedMs] lies within one of our own [spans] - its lead, its run, its
 * tail; the streams may overlap (the teaching fix beside an attempt). */
fun ownEcho(fixElapsedMs: Long, spans: List<StreamSpan>): Boolean =
    spans.any { fixElapsedMs >= it.fromMs - OWN_ECHO_LEAD_MS && fixElapsedMs <= it.endMs }

/** [spans] without those whose end has passed at [nowElapsedMs]. */
fun spansPruned(spans: List<StreamSpan>, nowElapsedMs: Long): List<StreamSpan> = spans.filter { it.endMs >= nowElapsedMs }

/** Design 145 D7: why a passive fix doesn't go on to [passiveFixWorth] - `fused` while the network provider is off
 * (GNSS only then, its satellite extras stripped; the same fix comes as `gps`), `own` for an echo of our own stream
 * ([ownEcho]) - or `null`: it may. */
fun passiveDropReason(provider: String?, networkOff: Boolean, ownEcho: Boolean): String? = when {
    provider == "fused" && networkOff -> "fused"
    ownEcho -> "own"
    else -> null
}

/** Design 145 D9: the providers the last-known fallback reads - with the network provider off `gps` alone (`network` is
 * disabled, `fused` the same GNSS fix without its extras). */
fun lastKnownProviders(networkOff: Boolean): List<String> =
    if (networkOff) listOf("gps") else listOf("network", "gps", "fused")

/** Design 145 D9: a last-known `gps` fix at or before the newest fix of our own streams ([ownNewestElapsedMs], `null`:
 * none in this process) is ours - the newest `gps` fix of anyone, so not another app's - and its stream decided on it. */
fun ownLastKnown(fixElapsedMs: Long, ownNewestElapsedMs: Long?): Boolean =
    ownNewestElapsedMs != null && fixElapsedMs <= ownNewestElapsedMs

// --- The moving series (§4.5): after a significant-motion fire, cheap checks timed by the distance ---

/** The mean Earth radius (IUGG), the server's `zones::EARTH_RADIUS_M`. */
const val EARTH_RADIUS_M = 6_371_008.8

/** A check comes at least this long after the last (§4.5). */
const val CHECK_MIN_DELAY_MS = 3 * 60_000L

/** ... and at most this long - the fence's own poll interval. */
const val CHECK_MAX_DELAY_MS = 30 * 60_000L

/** The speed the next check assumes: a car in town. */
const val CHECK_SPEED_MPS = 15.0

/** A series ends this long after it began, whatever the motion. */
const val SERIES_MAX_MS = 60 * 60_000L

/** ... and after this many checks (60 min / 3 min). */
const val SERIES_MAX_CHECKS = 20

/**
 * After a series ends, the motion sensor starts no new one for this long (qa-design-64-step2-code
 * F-2, the coordinator's decision); a fence crossing still starts one at once. Provisional: the
 * Jelly Star walk's measurement decides it (design 64 §5).
 */
const val SERIES_COOLDOWN_MS = 20 * 60_000L

/** At most this many series checks a local calendar day (F-2); past it only the fences and the
 * heartbeat run. Provisional, as [SERIES_COOLDOWN_MS]. */
const val SERIES_CHECKS_PER_DAY = 60

/** The series checks used on [day] (a local date, `yyyy-mm-dd`). */
@kotlinx.serialization.Serializable
data class CheckBudget(val day: String, val used: Int)

/** Series checks left [today] ([SERIES_CHECKS_PER_DAY] on a new day). */
fun checksLeft(budget: CheckBudget?, today: String): Int =
    if (budget?.day == today) (SERIES_CHECKS_PER_DAY - budget.used).coerceAtLeast(0) else SERIES_CHECKS_PER_DAY

/** The budget after one more check [today]. */
fun budgetAfterCheck(budget: CheckBudget?, today: String): CheckBudget =
    if (budget?.day == today) budget.copy(used = budget.used + 1) else CheckBudget(today, 1)

/**
 * Whether a series may start now (F-2): never with no check left today; a fence crossing
 * ([fromFence]) at once; a motion fire only [SERIES_COOLDOWN_MS] after the last series ended
 * ([lastEndedAtMs], elapsed; `null` = none in this process, a negative gap - a reboot - counts as
 * past it).
 */
fun seriesMayStart(fromFence: Boolean, nowMs: Long, lastEndedAtMs: Long?, checksLeft: Int): Boolean = when {
    checksLeft <= 0 -> false
    fromFence || lastEndedAtMs == null -> true
    else -> nowMs - lastEndedAtMs !in 0 until SERIES_COOLDOWN_MS
}

/** The haversine distance in metres - only to time a check and to tell whether a fix is worth
 * sending now; the server alone decides a crossing (its rule counts accuracy and two fixes). */
fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dp = p2 - p1
    val dl = Math.toRadians(lng2 - lng1)
    val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
    return 2 * EARTH_RADIUS_M * asin(sqrt(h).coerceAtMost(1.0))
}

/** How far [fix] is from [zone]'s boundary, inside or out. */
fun boundaryDistanceM(fix: QueuedFix, zone: PolicyZone): Double =
    abs(distanceM(fix.latitude, fix.longitude, zone.latitude, zone.longitude) - zone.radiusM)

/**
 * When the series' next check is due, from now (§4.5): the time the phone needs at
 * [CHECK_SPEED_MPS] to reach the nearest zone boundary from the cached fix - the fix's accuracy
 * taken off the distance (it may be anywhere in its circle) and its age off the time (it may have
 * moved since) - within [CHECK_MIN_DELAY_MS]..[CHECK_MAX_DELAY_MS]. Far from every zone the checks
 * slow to the fence's own 30 min, inside a zone they time the way out the same. No zones: `null`,
 * no series. No cached fix: the shortest delay (where the phone is, is unknown).
 */
fun nextCheckDelay(cached: QueuedFix?, zones: List<PolicyZone>, nowMs: Long): Long? {
    if (zones.isEmpty()) return null
    if (cached == null) return CHECK_MIN_DELAY_MS
    val nearest = zones.minOf { boundaryDistanceM(cached, it) }
    val reach = (nearest - (cached.accuracy ?: 0f).coerceAtLeast(0f)).coerceAtLeast(0.0)
    val travelMs = (reach / CHECK_SPEED_MPS * 1000).toLong()
    val ageMs = (nowMs - cached.timeMs).coerceAtLeast(0)
    return (travelMs - ageMs).coerceIn(CHECK_MIN_DELAY_MS, CHECK_MAX_DELAY_MS)
}

/** A running series (memory, elapsed realtime): when it began, the last motion fire, the checks
 * done and the delay the next one was given. */
data class CheckSeries(
    val startedAtMs: Long,
    val lastMotionAtMs: Long,
    val checks: Int,
    val lastDelayMs: Long,
    /** Design 159 D6, G1, code QA M1: the NEWS this series sent, per zone and kind - a start, a confirm and a settle at
     * most once each. */
    val newsSent: NewsSent = NewsSent(),
)

/** A motion fire: a new series whose first check is [firstDelayMs] away, or the running one told
 * the phone still moves. */
fun seriesOnMotion(series: CheckSeries?, nowMs: Long, firstDelayMs: Long): CheckSeries =
    series?.copy(lastMotionAtMs = nowMs) ?: CheckSeries(nowMs, nowMs, 0, firstDelayMs)

/** Why a series ends at a check's time - `null` when the check runs. */
/** [FOLLOW]: a Følg session runs (design 167 D15) - the server has a fix every 30 s. */
enum class SeriesEnd { HOUR, COUNT, STILL, BUDGET, FOLLOW }

/**
 * At a check's alarm (§4.5): the series ends after [SERIES_MAX_MS], after [SERIES_MAX_CHECKS]
 * checks, or when motion stopped - no new fire within twice the last delay (the sensor re-arms at
 * each fire while zones are watched, so a moving phone keeps firing); and at once with no check
 * left today ([checksLeft], F-2's budget).
 */
fun seriesEnd(series: CheckSeries, nowMs: Long, checksLeft: Int = SERIES_CHECKS_PER_DAY): SeriesEnd? = when {
    checksLeft <= 0 -> SeriesEnd.BUDGET
    nowMs - series.startedAtMs >= SERIES_MAX_MS -> SeriesEnd.HOUR
    series.checks >= SERIES_MAX_CHECKS -> SeriesEnd.COUNT
    nowMs - series.lastMotionAtMs > 2 * series.lastDelayMs -> SeriesEnd.STILL
    else -> null
}

/** After a check: one more, the next one [nextDelayMs] away. */
fun seriesAfterCheck(series: CheckSeries, nextDelayMs: Long): CheckSeries =
    series.copy(checks = series.checks + 1, lastDelayMs = nextDelayMs)

/** What a check's fix is worth now (§4.5, the note's rule). */
enum class CheckVerdict {
    /** Nothing the server could use changed: kept in the kept slot only (a due heartbeat's `KEPT`
     * reports it). */
    KEEP,

    /** Surely on the other side of a boundary than [previous]: sent now, and a confirming GPS fix
     * 2 min later. */
    SIDE_CHANGED,

    /** Design 159 D6: the server's own rule ([newsOf], the mirror) would start or confirm a pending side with it: sent
     * now, once per zone per series; a start gets the confirming fix too. */
    NEWS,
}

/** Design 159 D4: whether a check's fix goes to the kept slot - on [CheckVerdict.KEEP] only a [fresh] one (never a cell or
 * unchecked fix a `KEPT` beat would report past its own rules); a fix that is sent always. */
fun seriesKeeps(verdict: CheckVerdict, fresh: Boolean): Boolean = verdict != CheckVerdict.KEEP || fresh

/** Design 159 D3a: a series check with the network provider off scans nothing when the heartbeat is due within this. */
const val HEARTBEAT_SOON_MS = 2 * 60_000L

/**
 * Design 159 D3a (L-6): the heartbeat, last at [lastBeatMs] (wall clock, `0` never) every [intervalMs], is due within
 * [HEARTBEAT_SOON_MS] of [nowMs], or overdue by at most that - its scan, not the series', should have the throttle's
 * budget (the beat runs offline too: overdue means the backstop fired and the sync is on its way to it). A beat that
 * never comes blocks the series only [HEARTBEAT_SOON_MS]; no beat yet (`0`) is never soon.
 */
fun heartbeatSoon(lastBeatMs: Long, intervalMs: Long, nowMs: Long): Boolean =
    lastBeatMs > 0 && lastBeatMs + intervalMs - nowMs in -HEARTBEAT_SOON_MS..HEARTBEAT_SOON_MS

/**
 * A fix's side of [zone] by the server's own rule (decision 2): inside when `d + a <= r`, outside
 * when `d - a >= r`, `null` (unsure - it counts for neither side) otherwise and always without an
 * accuracy. Design 125b C10, a guard: a coarse fix ([COARSE_PROVIDERS], a cell's) is never inside and outside only
 * when `d - r >= max(3 x a, 20 km)` - the server's `zones::coarse_side` - so no later path starts a crossing sync on a
 * near cell fix (today only the balanced fused path reaches here, which a cell fix never takes).
 */
fun sureSide(fix: QueuedFix, zone: PolicyZone): Boolean? {
    val accuracy = fix.accuracy?.takeIf { it.isFinite() && it >= 0f } ?: return null
    val d = distanceM(fix.latitude, fix.longitude, zone.latitude, zone.longitude)
    if (fix.provider in COARSE_PROVIDERS) {
        return if (d - zone.radiusM >= maxOf(3.0 * accuracy, COARSE_OUTSIDE_MIN_M)) false else null
    }
    return when {
        d + accuracy <= zone.radiusM -> true
        d - accuracy >= zone.radiusM -> false
        else -> null
    }
}

/** Design 125b C10: the providers of a coarse fix (the server's `zones::COARSE_PROVIDERS`). */
val COARSE_PROVIDERS = setOf("vibb_cell", "vibb_apple_cell")

/** Design 125b C10: a coarse fix is surely outside only this far past a zone's edge at the least. */
const val COARSE_OUTSIDE_MIN_M = 20_000.0

/**
 * A check's [fix] against the reported fix ([previous]; `null` = none) - qa-design-64-step2-code
 * F-1: sent only when the server can use it - the new fix [sureSide] of some zone, and on the
 * other side than [previous] (its sure side, or for an unsure one its plain distance against the
 * radius), and newer than [previous] (design 159 D4) - [CheckVerdict.SIDE_CHANGED]. An unsure fix, one without
 * accuracy, an older one or no previous fix: [CheckVerdict.KEEP] (the caller then asks [newsOf], design 159 D6).
 */
fun checkVerdict(previous: QueuedFix?, fix: QueuedFix, zones: List<PolicyZone>): CheckVerdict {
    // Design 159 D4 (L7): only a fix newer than the reported one.
    if (previous == null || fix.timeMs <= previous.timeMs) return CheckVerdict.KEEP
    fun before(z: PolicyZone) = sureSide(previous, z)
        ?: (distanceM(previous.latitude, previous.longitude, z.latitude, z.longitude) <= z.radiusM)
    val changed = zones.any { z -> sureSide(fix, z)?.let { it != before(z) } == true }
    return if (changed) CheckVerdict.SIDE_CHANGED else CheckVerdict.KEEP
}
