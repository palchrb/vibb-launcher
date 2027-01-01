package com.kidslauncher.mdm.follow

import com.kidslauncher.mdm.server.dto.FOLLOW_LATE_HOURS
import com.kidslauncher.mdm.server.dto.FOLLOW_MAX_FIXES
import com.kidslauncher.mdm.server.dto.LocationFollow
import com.kidslauncher.mdm.zones.QueuedFix
import com.kidslauncher.mdm.zones.distanceM
import kotlinx.serialization.Serializable

/*
 * Design 167, Følg - the pure rules, tested in FollowPlanTest: whether the service runs (followPlan), its end, the
 * batches (moving or still, searching, the queue and its back-to-back drain), the ended ids, and Location after a
 * session (the H1 marker). FollowSessions and FollowService do the Android side.
 */

/** No session runs past this from when the phone started it (D2): the longest length and a minute - no clock can
 * stretch one. */
const val FOLLOW_CAP_MS = 61 * 60_000L

/** The fix request (D5): every 15 s, at most every 10 s. */
const val FOLLOW_FIX_INTERVAL_MS = 15_000L
const val FOLLOW_FIX_MIN_INTERVAL_MS = 10_000L

/** One batch cadence (D5). */
const val FOLLOW_BATCH_EVERY_MS = 30_000L

/** After this long without a fix the phone says `searching` (D6). */
const val FOLLOW_SEARCHING_AFTER_MS = 45_000L

/** The unsent fixes kept at most, the newest (D7): the hour at a fix every 15 s (code QA L3). */
const val FOLLOW_QUEUE_MAX = 240

/** The ended sessions' ids kept (D11). */
const val FOLLOW_ENDED_KEPT = 8

/** A move: the newest fix at least this far from the last one sent, or the larger accuracy when more (D5). */
const val FOLLOW_MOVED_MIN_M = 25.0

/** Location switched on again at most this often while a session runs and someone switched it off (D9). */
const val FOLLOW_LOCATION_RETRY_MS = 60_000L

/** What the sync does with the service (D11). */
sealed class FollowStep {
    /** Start (or restart for another session) with this much time left. */
    data class Start(val id: Long, val timeLeftMs: Long) : FollowStep()

    /** The running one goes on. */
    data object Keep : FollowStep()

    /** The running one stops; [ended] - its id is marked ended (the time ran out, or the policy names an ended one). */
    data class Stop(val ended: Long?) : FollowStep()

    /** Nothing runs, nothing to start. */
    data object None : FollowStep()
}

/**
 * The service against the accepted policy's [follow] (`null` under a `Fallback`, Off, or no session), with
 * [timeLeftMs] its `until_ms` minus the trusted clock, the [running] session's id and the [ended] ids. An ended id
 * never starts again, even from a stale cached policy (M5); a session with no time left is ended.
 */
fun followPlan(follow: LocationFollow?, timeLeftMs: Long, running: Long?, ended: List<Long>): FollowStep = when {
    follow == null -> if (running != null) FollowStep.Stop(null) else FollowStep.None
    follow.id in ended -> if (running != null) FollowStep.Stop(null) else FollowStep.None
    timeLeftMs <= 0 -> FollowStep.Stop(follow.id).takeIf { running != null } ?: FollowStep.None
    running == follow.id -> FollowStep.Keep
    else -> FollowStep.Start(follow.id, timeLeftMs)
}

/** The ended ids of a session with no time left and nothing running: still marked, so a later stale policy won't start
 * it. */
fun followEndedBy(follow: LocationFollow?, timeLeftMs: Long): Long? = follow?.takeIf { timeLeftMs <= 0 }?.id

/** The end on elapsed realtime (D2): the time left from now, never past [FOLLOW_CAP_MS] after the session's start here. */
fun followEndElapsed(startedElapsedMs: Long, nowElapsedMs: Long, timeLeftMs: Long): Long =
    minOf(nowElapsedMs + timeLeftMs.coerceAtLeast(0), startedElapsedMs + FOLLOW_CAP_MS)

/** [ended] with [id] the newest, the last [FOLLOW_ENDED_KEPT] kept. */
fun followEndedWith(ended: List<Long>, id: Long): List<Long> = (ended - id + id).takeLast(FOLLOW_ENDED_KEPT)

/** A fix of [session] waiting for a batch (CE prefs `follow_v1`). */
@Serializable
data class FollowFix(val session: Long, val fix: QueuedFix)

/** The queue: unsent fixes oldest first, and the last fix sent (the place a move is measured from). */
@Serializable
data class FollowQueue(val fixes: List<FollowFix> = emptyList(), val lastSent: QueuedFix? = null)

/** [fix] queued for [session]; the newest [FOLLOW_QUEUE_MAX] kept. */
fun followQueued(queue: FollowQueue, session: Long, fix: QueuedFix): FollowQueue =
    queue.copy(fixes = (queue.fixes + FollowFix(session, fix)).takeLast(FOLLOW_QUEUE_MAX))

/** [newest] is a move from [lastSent] (D5): none sent yet, or at least max(25 m, the larger accuracy) away. */
fun followMoving(newest: QueuedFix, lastSent: QueuedFix?): Boolean {
    if (lastSent == null) return true
    val limit = maxOf(FOLLOW_MOVED_MIN_M, (newest.accuracy ?: 0f).toDouble(), (lastSent.accuracy ?: 0f).toDouble())
    return distanceM(newest.latitude, newest.longitude, lastSent.latitude, lastSent.longitude) >= limit
}

/**
 * The next batch (D5, D7): the oldest session's fixes, oldest first, at most [FOLLOW_MAX_FIXES]. While a session
 * runs ([live]) and the phone is still (its newest fix no move from the last one sent) only that session's newest goes,
 * and the older ones are dropped with it ([followSent]); after the end ([live] false) every fix goes.
 */
fun followBatch(queue: FollowQueue, live: Boolean): List<FollowFix> {
    if (queue.fixes.isEmpty()) return emptyList()
    val session = queue.fixes.first().session
    val mine = queue.fixes.takeWhile { it.session == session }
    if (live && mine.size == queue.fixes.size && !followMoving(mine.last().fix, queue.lastSent)) return listOf(mine.last())
    return mine.take(FOLLOW_MAX_FIXES)
}

/** The queue after [sent] went through (the server took it, or answered `over`): every fix of that session up to the
 * newest sent goes (a still batch's older ones with it), the newest sent the place the next move counts from. */
fun followSent(queue: FollowQueue, sent: List<FollowFix>): FollowQueue {
    val last = sent.lastOrNull() ?: return queue
    val through = queue.fixes.indexOfLast { it == last }
    if (through < 0) return queue
    return FollowQueue(queue.fixes.drop(through + 1), last.fix)
}

/** Another batch goes at once (D7: back to back while more wait): the one just sent was full and fixes are left. */
fun followDrainMore(sent: List<FollowFix>, left: FollowQueue): Boolean = sent.size >= FOLLOW_MAX_FIXES && left.fixes.isNotEmpty()

/** After an `over`: [session]'s fixes that are left go (the server took what it could; the rest it never will). */
fun followDropSession(queue: FollowQueue, session: Long): FollowQueue = queue.copy(fixes = queue.fixes.filter { it.session != session })

/** The leftovers' age limit (D8): a fix older than [FOLLOW_LATE_HOURS] by the wall clock goes. */
fun followFresh(queue: FollowQueue, nowWallMs: Long): FollowQueue =
    queue.copy(fixes = queue.fixes.filter { nowWallMs - it.fix.timeMs <= FOLLOW_LATE_HOURS * 3_600_000L })

/** A batch is due (D5): none sent yet, or [FOLLOW_BATCH_EVERY_MS] since the last one. */
fun followBatchDue(nowElapsedMs: Long, lastBatchElapsedMs: Long?): Boolean =
    lastBatchElapsedMs == null || nowElapsedMs - lastBatchElapsedMs >= FOLLOW_BATCH_EVERY_MS

/** `searching` (D6): no fix for [FOLLOW_SEARCHING_AFTER_MS] since the last one, or since the start. */
fun followSearching(nowElapsedMs: Long, lastFixElapsedMs: Long?, startedElapsedMs: Long): Boolean =
    nowElapsedMs - (lastFixElapsedMs ?: startedElapsedMs) >= FOLLOW_SEARCHING_AFTER_MS

/** What happens to Location once no session is live (D10, H1). */
data class FollowLocationStep(val switchOff: Boolean, val clearMarker: Boolean)

/** With no live session and the session's own marker set (it switched Location on), Location goes off unless the
 * policy needs it on ([staysOn], `locationStaysOn` without the session); the marker goes either way. */
fun followLocationAfter(live: Boolean, markerSet: Boolean, staysOn: Boolean): FollowLocationStep = when {
    live || !markerSet -> FollowLocationStep(switchOff = false, clearMarker = false)
    else -> FollowLocationStep(switchOff = !staysOn, clearMarker = true)
}

/** A batch's outcome. */
enum class FollowPost {
    /** Stored (or not, by the server's rules): the fixes are done. */
    ON,

    /** The session is over (or not this phone's): its fixes that are left go, the id is ended. */
    OVER,

    /** The server refused the body (400/413): those fixes go, the session goes on. */
    REFUSED,

    /** No answer: the fixes stay queued. */
    FAILED,
}

/** What a drain does after one batch. */
enum class FollowDrainStep {
    /** The next batch at once. */
    NEXT,

    /** The drain stops; the running session goes on. */
    DONE,

    /** The running session is over: the service ends it. */
    END_RUNNING,
}

/**
 * After a batch of [session] answered [outcome] (code QA H1): an `over` ends the service only when it is for the
 * [running] session - an earlier session's leftovers answered `over` are dropped and the drain goes on. No answer stops
 * the drain; else the next batch goes while fixes are left - after the end always, while a session runs only when the
 * batch was full ([followDrainMore]).
 */
fun followDrainStep(
    outcome: FollowPost,
    session: Long,
    running: Long?,
    live: Boolean,
    sent: List<FollowFix>,
    left: FollowQueue,
): FollowDrainStep = when {
    outcome == FollowPost.FAILED -> FollowDrainStep.DONE
    outcome == FollowPost.OVER && session == running -> FollowDrainStep.END_RUNNING
    left.fixes.isEmpty() -> FollowDrainStep.DONE
    outcome == FollowPost.OVER || !live || followDrainMore(sent, left) -> FollowDrainStep.NEXT
    else -> FollowDrainStep.DONE
}

/** Code QA M1: `stopService` (or the service's own stop) only while no `startForegroundService` awaits its
 * `onStartCommand` - else that start crashes the launcher (`ForegroundServiceDidNotStartInTimeException`); the queued
 * start then decides from the current state ([followStartRuns]). */
fun followStopsNow(startsPending: Int): Boolean = startsPending <= 0

/** The queued start runs the [wanted] session only while it is still wanted, has time left and hasn't ended. */
fun followStartRuns(wanted: Long?, leftMs: Long, ended: List<Long>): Boolean = wanted != null && leftMs > 0 && wanted !in ended

/** Code QA M2: at a session's start Location is already on and nothing else needs it on (another owner switched it on,
 * and now leaves it to the session) - the session takes it over: its marker is set, so it goes back off after. */
fun followAdoptsLocation(locationOn: Boolean, staysOnWithout: Boolean, markerSet: Boolean): Boolean =
    locationOn && !staysOnWithout && !markerSet

/** How long the service waits for the providers after Location went on, polled every [FOLLOW_PROVIDER_POLL_MS]. */
const val FOLLOW_PROVIDER_WAIT_MS = 10_000L
const val FOLLOW_PROVIDER_POLL_MS = 500L

/** Where the fixes come from, or wait. */
enum class FollowListen { FUSED, GPS, WAIT }

/**
 * The gate's H1 (Android 16): the Location switch returns before its providers are on, and a request made then to a
 * provider still off stays inactive for good. So the request goes in only once a provider reports enabled: `fused`
 * when present and on, else `gps` when on; while neither (or `fused` present but not yet on) - and for at most
 * [FOLLOW_PROVIDER_WAIT_MS] after the switch - wait; past it the best there is (`gps`), the no-fix re-register
 * ([followRelisten]) the safety net.
 */
fun followListen(locationOn: Boolean, fusedPresent: Boolean, fusedOn: Boolean, gpsOn: Boolean, waitedMs: Long): FollowListen {
    val waiting = waitedMs < FOLLOW_PROVIDER_WAIT_MS
    return when {
        locationOn && fusedPresent && fusedOn -> FollowListen.FUSED
        waiting && (!locationOn || fusedPresent) -> FollowListen.WAIT
        gpsOn || !waiting -> FollowListen.GPS
        else -> FollowListen.WAIT
    }
}

/** The safety net (H1): a request made [FOLLOW_SEARCHING_AFTER_MS] ago that brought no fix since is made again. */
fun followRelisten(listening: Boolean, registeredElapsedMs: Long, lastFixElapsedMs: Long?, nowElapsedMs: Long): Boolean =
    listening && (lastFixElapsedMs == null || lastFixElapsedMs < registeredElapsedMs) &&
        nowElapsedMs - registeredElapsedMs >= FOLLOW_SEARCHING_AFTER_MS

/** The gate's L3: the notice's end as a minute never before the server's end - the phone's end rounded up to the next
 * minute (within a second of a whole minute it stays, the clocks' own jitter). */
fun followNoticeEndMs(endWallMs: Long): Long {
    val minute = 60_000L
    val floor = endWallMs - Math.floorMod(endWallMs, minute)
    return if (endWallMs - floor <= 1_000L) floor else floor + minute
}
