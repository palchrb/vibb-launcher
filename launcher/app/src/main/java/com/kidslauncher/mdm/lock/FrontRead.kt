package com.kidslauncher.mdm.lock

/*
 * Design 144 §7.2: what is in front of Android's locked keyguard, read from the usage events - one closed rule:
 * **what is in front is the newest activity that was resumed (`BlockedAppActivity` aside), unless it was stopped while
 * the screen was lit.** The dark is the stream's screen events paired, in order, with our own screen broadcasts (a
 * dream's unpaired ones don't count, §6.6's E4); a cover from before a dark that doesn't resume within [WAKE_BOUND_MS] of
 * the wake has ended. Pure and Android-free (`FrontReadTest`); the reads themselves are [FrontReads]'s.
 */

/** The usage events the fold reads (`UsageEvents.Event`'s ACTIVITY_RESUMED, _PAUSED, _STOPPED, SCREEN_NON_INTERACTIVE,
 * SCREEN_INTERACTIVE). */
enum class FrontEventKind { RESUMED, PAUSED, STOPPED, SCREEN_OFF, SCREEN_ON }

/** One usage event: its kind, its stamp (wall ms, as the stream stamps it) and, for an activity event, whose. */
data class FrontEvent(val kind: FrontEventKind, val atMs: Long, val pkg: String = "", val cls: String = "") {
    val activity: Boolean get() = kind == FrontEventKind.RESUMED || kind == FrontEventKind.PAUSED || kind == FrontEventKind.STOPPED
    val blocked: Boolean get() = cls == BLOCKED_APP_ACTIVITY
    internal val key: String get() = "$kind|$atMs|$pkg|$cls"
}

/** One of our own `ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF` broadcasts, stamped (wall ms) when it reached us. */
data class ScreenCast(val on: Boolean, val atMs: Long)

/** Android's own blocked-start screen: it can never show over the lock, so the rule reads through it (§7.1). */
const val BLOCKED_APP_ACTIVITY = "com.android.internal.app.BlockedAppActivity"

/** A screen event pairs with the first unused broadcast of its kind stamped from this long before it ... */
const val SCREEN_PAIR_BEFORE_MS = 250L

/** ... to this long after it (our screen-off comes ~0.5 s after `SCREEN_NON_INTERACTIVE`, §6.6's E10). An off event
 * younger than this with no broadcast yet stops the fold (rev 10's L1). */
const val SCREEN_PAIR_MS = 2_000L

/** The wake bound (§7.2): a cover from before the dark that doesn't resume within this long of the paired wake has
 * ended (measured 1-42 ms, §6.6). */
const val WAKE_BOUND_MS = 3_000L

/** The quiet time (§7.6): an ended cover reads as nothing only after no activity event for this long ... */
const val QUIET_MS = 400L

/** ... and this long when the ended cover is in the emergency set (its own hops: SOS to its call screen, the dialer's
 * two activities; rev 10's L2). */
const val QUIET_EMERGENCY_MS = 2_000L

/** While the fold is kept, a read reaches back at most this far; a gap longer than it resets the fold (§7.2). */
const val FRONT_WINDOW_MS = 60_000L

/** A stamp later than now by more than this resets the fold (a clock change). */
const val FRONT_FUTURE_MS = 1_000L

/** A first read (a new process, after a reset) and a read with Android open reach back this far, to the last paired
 * wake (§7.2's "an hour at most"). */
const val FRONT_DEEP_MS = 60 * 60_000L

/** Each kept read overlaps the one before by this much (events stored late inside it are still read). */
const val FRONT_OVERLAP_MS = 1_000L

/** The glance's own PAUSED may be stamped this far from our `onPause` (the loss read must reach it). */
const val LOSS_STAMP_SLACK_MS = 1_000L

/** What is in front (§7.2's "the front"). */
enum class FrontKind {
    /** One of our own screens, resumed by our own lifecycle. */
    OURS,

    /** Nothing shows over the keyguard: the bare keyguard is in front (settled, quiet). */
    NOTHING,

    /** Something else is resumed over the keyguard ([Front.pkg]/[Front.cls]) - left alone. */
    COVER,

    /** The read can't tell yet - doubt never starts the glance (§7.5). */
    UNSETTLED,

    /** Usage access off, or the off switch (§7.14): today's code. */
    NO_ACCESS,
}

data class Front(val kind: FrontKind, val pkg: String? = null, val cls: String? = null) {
    override fun toString(): String = when (kind) {
        FrontKind.COVER -> "cover $pkg/$cls"
        else -> kind.name.lowercase()
    }

    companion object {
        val NO_ACCESS = Front(FrontKind.NO_ACCESS)
        val UNSETTLED = Front(FrontKind.UNSETTLED)
        val NOTHING = Front(FrontKind.NOTHING)
    }
}

/** An activity as the fold keeps it: whose, and the stamp of its RESUMED. */
data class FrontActivity(val pkg: String, val cls: String, val atMs: Long)

/**
 * §7.2's state. [n]: the newest RESUMED that isn't [BLOCKED_APP_ACTIVITY], [ended] (stopped while lit) and
 * [pausedSince] (a PAUSED of its class newer than its RESUMED); [dark] with [darkAt] and [wakeAt] the last paired screen
 * events; [resumedSinceWake]: a RESUMED (not the blocked start's) after [wakeAt]. [pending]: events not folded yet (behind
 * an off event whose pairing isn't decided). [atDark]: the state as it was when the last paired off event was folded
 * (the Android-open lock-up's follow-up read, §7.5). [usedCasts]: our broadcasts already paired.
 */
data class FrontFold(
    val n: FrontActivity? = null,
    val ended: Boolean = false,
    val pausedSince: Boolean = false,
    val dark: Boolean = false,
    val darkAt: Long? = null,
    val wakeAt: Long? = null,
    val resumedSinceWake: Boolean = false,
    /** The newest activity event's stamp (the quiet time). */
    val lastActivityAt: Long? = null,
    /** The newest stamp folded or pending (the next read's window). */
    val newest: Long? = null,
    /** The glance's own last PAUSED and STOPPED (by [glanceClass]) and the blocked start's last RESUMED: settledness. */
    val glancePausedAt: Long? = null,
    val glanceStoppedAt: Long? = null,
    val blockedAt: Long? = null,
    /** The glance's own last RESUMED (QA M1: a loss is reached only by a PAUSED newer than it). */
    val glanceResumedAt: Long? = null,
    /** [n] resumed inside the open dark and was then PAUSED and STOPPED in that same dark (the gate's A-2: WM resumes the
     * task under the glance's step aside while dark and puts it to sleep again) - a screen that turned the screen on is
     * never put to sleep in its own dark, so the wake bound may end it. */
    val nSleptInDark: Boolean = false,
    /** The open dark's off event was paired by assumption (stamped before our receiver: QA L5). */
    val darkAssumed: Boolean = false,
    /** The last screen event that found no broadcast of ours (the log; QA M3). */
    val lastUnpaired: FrontEvent? = null,
    val pending: List<FrontEvent> = emptyList(),
    val usedCasts: Set<ScreenCast> = emptySet(),
    val atDark: FrontFold? = null,
    /** Event keys near [newest]: the overlapping window's events aren't folded twice. */
    val recentKeys: Set<String> = emptySet(),
)

/**
 * §7.2's pairing, by order (§6.6's finding 3: once our screen-off came 5 ms after the next `SCREEN_INTERACTIVE`): the
 * first of our broadcasts of [event]'s kind not used yet and stamped from [SCREEN_PAIR_BEFORE_MS] before the event on -
 * paired when it is within [SCREEN_PAIR_MS] of it. An event stamped before [castsSince] (our receiver didn't exist yet: a
 * new process) counts as paired. `null` = not paired (yet).
 */
fun screenCastFor(event: FrontEvent, casts: List<ScreenCast>, used: Set<ScreenCast>, castsSince: Long): ScreenCast? {
    val on = event.kind == FrontEventKind.SCREEN_ON
    if (event.atMs < castsSince - SCREEN_PAIR_BEFORE_MS) return ScreenCast(on, event.atMs)
    val next = casts.filter { it.on == on && it !in used && it.atMs >= event.atMs - SCREEN_PAIR_BEFORE_MS }.minByOrNull { it.atMs }
    return next?.takeIf { it.atMs - event.atMs <= SCREEN_PAIR_MS }
}

/** The fold's names for our glance (the loss and settledness). */
const val GLANCE_CLASS = "com.kidslauncher.mdm.lock.PinLockActivity"

/**
 * Folds [events] (one read, in the stream's order) into [fold] with our broadcasts [casts] (`castsSince`: when our
 * receiver started) at [nowMs] (wall). Each event once (an overlapping window's repeats are dropped). An off event whose
 * broadcast hasn't come and that is younger than [SCREEN_PAIR_MS] stops the fold there: it and every event after it stay
 * [FrontFold.pending] until the next read.
 */
fun foldFront(fold: FrontFold, events: List<FrontEvent>, casts: List<ScreenCast>, castsSince: Long, nowMs: Long, glanceClass: String = GLANCE_CLASS): FrontFold {
    val fresh = events.filter { it.key !in fold.recentKeys && (fold.newest == null || it.atMs >= fold.newest - FRONT_OVERLAP_MS - 500L) }
    val queue = fold.pending + fresh
    var f = fold.copy(pending = emptyList())
    var i = 0
    while (i < queue.size) {
        val e = queue[i]
        if (e.kind == FrontEventKind.SCREEN_OFF || e.kind == FrontEventKind.SCREEN_ON) {
            val cast = screenCastFor(e, casts, f.usedCasts, castsSince)
            // An off or on event whose broadcast hasn't come yet waits (QA M3: our screen-on comes 7-82 ms after its
            // event - folded as unpaired it was lost for good and the dark stayed open).
            if (cast == null && nowMs - e.atMs < SCREEN_PAIR_MS) {
                f = f.copy(pending = queue.subList(i, queue.size).toList())
                break
            }
            f = when {
                cast != null -> screenEvent(f, e, cast).copy(darkAssumed = e.kind == FrontEventKind.SCREEN_OFF && e.atMs < castsSince - SCREEN_PAIR_BEFORE_MS)
                // QA L5: a dark whose off was paired only by assumption (before our receiver - a dream's start in a
                // restart) closes at an unpaired on.
                e.kind == FrontEventKind.SCREEN_ON && f.dark && f.darkAssumed -> f.copy(dark = false, darkAssumed = false, lastUnpaired = e)
                else -> f.copy(lastUnpaired = e)
            }
        } else {
            f = activityEvent(f, e, glanceClass)
        }
        i++
    }
    val newest = (listOfNotNull(f.newest) + fresh.map { it.atMs }).maxOrNull()
    val keep = newest?.let { top -> (f.recentKeys + fresh.map { it.key }).filterTo(mutableSetOf()) { it.split('|')[1].toLong() >= top - FRONT_OVERLAP_MS - 1_000L } }
    val usedKept = f.usedCasts.filterTo(mutableSetOf()) { nowMs - it.atMs < FRONT_DEEP_MS + SCREEN_PAIR_MS }
    return f.copy(newest = newest, recentKeys = keep ?: emptySet(), usedCasts = usedKept)
}

private fun screenEvent(f: FrontFold, e: FrontEvent, cast: ScreenCast): FrontFold {
    val used = f.usedCasts + cast
    return if (e.kind == FrontEventKind.SCREEN_OFF) {
        // The state as it is at the paired off event: the Android-open lock-up's follow-up read (rev 9's L2).
        f.copy(dark = true, darkAt = e.atMs, usedCasts = used, atDark = f.copy(atDark = null, pending = emptyList(), recentKeys = emptySet(), usedCasts = emptySet()))
    } else {
        f.copy(dark = false, wakeAt = e.atMs, resumedSinceWake = false, usedCasts = used)
    }
}

private fun activityEvent(f: FrontFold, e: FrontEvent, glanceClass: String): FrontFold {
    val g = f.copy(lastActivityAt = maxOf(f.lastActivityAt ?: e.atMs, e.atMs))
    return when (e.kind) {
        FrontEventKind.RESUMED -> when {
            // Transparent to the rule: it can never show over the lock.
            e.blocked -> g.copy(blockedAt = e.atMs)
            else -> (if (e.cls == glanceClass) g.copy(glanceResumedAt = e.atMs) else g).copy(
                n = FrontActivity(e.pkg, e.cls, e.atMs),
                ended = false,
                pausedSince = false,
                nSleptInDark = false,
                resumedSinceWake = g.resumedSinceWake || (g.wakeAt != null && e.atMs >= g.wakeAt),
            )
        }
        FrontEventKind.PAUSED -> {
            val h = if (e.cls == glanceClass) g.copy(glancePausedAt = e.atMs) else g
            // A PAUSED never ends anything.
            if (h.n != null && e.cls == h.n.cls && e.pkg == h.n.pkg) h.copy(pausedSince = true) else h
        }
        FrontEventKind.STOPPED -> {
            // Settledness: the glance's own STOPPED, lit or in the dark (a glance stopped by the sleep that doesn't come
            // back at the wake is stopped all the same).
            val h = if (e.cls == glanceClass) g.copy(glanceStoppedAt = e.atMs) else g
            // Only a lit STOPPED of N's class after its own PAUSED ends it (rev 10's M2: a new instance's old STOPPED
            // finds pausedSince false); the sleep's stops never end a cover.
            val nStopped = h.pausedSince && h.n != null && e.cls == h.n.cls && e.pkg == h.n.pkg
            when {
                nStopped && !h.dark -> h.copy(ended = true)
                // The gate's A-2: N resumed inside this dark and put to sleep in it - the wake bound may end it.
                nStopped && h.darkAt != null && (h.n?.atMs ?: Long.MIN_VALUE) >= h.darkAt -> h.copy(nSleptInDark = true)
                else -> h
            }
        }
        else -> g
    }
}

/** What the front read needs from our own process (main-thread facts). */
data class FrontOurs(
    /** Our package: its activities are ours. */
    val pkg: String,
    /** Our activities resumed now, by our own lifecycle (class names). */
    val resumed: Set<String> = emptySet(),
)

/**
 * §7.2's front from [fold] at [nowMs] (wall). [settled]: the read may say NOTHING with N ours (the glance's STOPPED read,
 * or a blocked start plus one more read with nothing new, or a new process's first read plus one more). [emergency]: the
 * emergency set (§7.5) - an ended cover of it waits [QUIET_EMERGENCY_MS].
 */
fun frontOf(fold: FrontFold, nowMs: Long, ours: FrontOurs, settled: Boolean, emergency: Set<String> = emptySet()): Front {
    val n = fold.n
    // The wake bound: 3 s after a paired wake with no RESUMED after it.
    val bound = fold.wakeAt != null && !fold.resumedSinceWake && nowMs - fold.wakeAt >= WAKE_BOUND_MS
    if (n == null) return if (bound) Front.NOTHING else Front.UNSETTLED
    if (n.pkg == ours.pkg) {
        return when {
            n.cls in ours.resumed -> Front(FrontKind.OURS, n.pkg, n.cls)
            settled -> Front.NOTHING
            else -> Front.UNSETTLED
        }
    }
    // A cover from before the dark that didn't come back has ended (no STOPPED of its own: ACTIVITY_DESTROYED isn't in
    // the SDK); one resumed inside the dark (it turned the screen on) ends only by a lit STOPPED (rev 10's H1) - unless it
    // was put to sleep in that same dark (the gate's A-2: the task under the glance's step aside), then as one from before.
    // While dark the bound is the last wake's, so the test runs against the dark that wake ended, not the one open now (the
    // gate's QA M1: a cover resumed inside that earlier dark, still up at this screen-off, must stay a cover in the dark).
    val coverDark = if (fold.dark) fold.atDark?.darkAt else fold.darkAt
    val endedByBound = bound && coverDark != null && (n.atMs < coverDark || fold.nSleptInDark)
    if (!fold.ended && !endedByBound) return Front(FrontKind.COVER, n.pkg, n.cls)
    val quiet = if (n.pkg in emergency) QUIET_EMERGENCY_MS else QUIET_MS
    val last = fold.lastActivityAt ?: n.atMs
    return if (nowMs - last >= quiet) Front.NOTHING else Front(FrontKind.COVER, n.pkg, n.cls)
}

/** What a read must reach before its front counts (§7.2's "Which read, up to when"). */
enum class FrontNeed {
    /** The poll: now. */
    NOW,

    /** A loss of the glance: its PAUSED. */
    LOSS,

    /** A wake: the paired `SCREEN_INTERACTIVE`. */
    WAKE,
}

/**
 * The read's state across reads: the [fold], the glance's last loss ([lossAt], wall; `null` = none in this process), and
 * how many reads in a row brought nothing new ([quietReads]: settledness). [first]: no read yet since a reset (a new
 * process, a gap, a clock change).
 */
data class FrontReadState(
    val fold: FrontFold = FrontFold(),
    val lossAt: Long? = null,
    val quietReads: Int = 0,
    val first: Boolean = true,
    /** The wake the next wake read must reach (wall; our screen-on's stamp). */
    val wakeCastAt: Long? = null,
    /** When the last read ran (wall; `null` = none since a reset). */
    val lastReadAt: Long? = null,
    /** Usage access was granted at the last read (QA L6: off -> [Front.NO_ACCESS]). */
    val access: Boolean = true,
)

/** Where the next read's query starts: a first read (or after a gap longer than [FRONT_WINDOW_MS]) reaches back an hour
 * (to the last paired wake); a kept fold from the last read less the overlap (events stored late), at most a minute
 * back. */
fun frontQueryStart(state: FrontReadState, nowMs: Long, deep: Boolean = false): Long {
    val last = state.lastReadAt
    return when {
        deep || state.first || last == null || nowMs - last > FRONT_WINDOW_MS -> nowMs - FRONT_DEEP_MS
        else -> maxOf(minOf(state.fold.newest ?: last, last) - FRONT_OVERLAP_MS, nowMs - FRONT_WINDOW_MS)
    }
}

/** Whether the fold must start again before this read: a first read, a gap since the last read past
 * [FRONT_WINDOW_MS] (events may be missing), or a stamp in the future (a clock change). The caller resets on a
 * wall-clock change too. */
fun frontResetDue(state: FrontReadState, events: List<FrontEvent>, nowMs: Long): Boolean {
    val last = state.lastReadAt
    val newest = state.fold.newest
    return state.first || last == null || nowMs - last > FRONT_WINDOW_MS || nowMs < last - FRONT_FUTURE_MS ||
        events.any { it.atMs > nowMs + FRONT_FUTURE_MS } || (newest != null && newest > nowMs + FRONT_FUTURE_MS)
}

/** One read's events folded in (a reset first when [frontResetDue], or for a [deep] read - Android open, §7.5 - which
 * folds the last hour afresh); [quietReads] counts reads with nothing new. */
fun frontAfterRead(state: FrontReadState, events: List<FrontEvent>, casts: List<ScreenCast>, castsSince: Long, nowMs: Long, deep: Boolean = false): FrontReadState {
    val reset = deep || frontResetDue(state, events, nowMs)
    val base = if (reset) FrontReadState(lossAt = state.lossAt, wakeCastAt = state.wakeCastAt, first = false) else state.copy(first = false)
    val sane = events.filter { it.atMs <= nowMs + FRONT_FUTURE_MS }
    val fold = foldFront(base.fold, sane, casts, castsSince, nowMs)
    val nothingNew = !reset && fold.newest == base.fold.newest && fold.pending.size == base.fold.pending.size
    return base.copy(fold = fold, quietReads = if (nothingNew) base.quietReads + 1 else 0, lastReadAt = nowMs, access = true)
}

/**
 * §7.2's "Settled": after the glance's loss ([FrontReadState.lossAt]), the read holds the glance's STOPPED, or a blocked
 * start's RESUMED after the glance's PAUSED plus one more read with nothing new; with no loss in this process (a new
 * process, a read with Android open), the first read plus one more with nothing new.
 */
fun frontSettled(state: FrontReadState): Boolean {
    val fold = state.fold
    val loss = state.lossAt ?: return state.quietReads >= 1
    val paused = lossPause(fold, loss) ?: return false
    if (fold.glanceStoppedAt != null && fold.glanceStoppedAt >= paused) return true
    return fold.blockedAt != null && fold.blockedAt >= paused && state.quietReads >= 1
}

/**
 * The glance's PAUSED that answers the loss at [loss]: newer than the glance's own newest RESUMED (QA M1 - an older
 * loss's PAUSED never answers a new one; within the slack a stale stamp did) and not older than the loss less the slack.
 */
private fun lossPause(fold: FrontFold, loss: Long): Long? {
    val paused = fold.glancePausedAt ?: return null
    if (fold.glanceResumedAt != null && paused <= fold.glanceResumedAt) return null
    return paused.takeIf { it >= loss - LOSS_STAMP_SLACK_MS }
}

/** QA L3: the read lacks only the one more read with nothing new to settle (a blocked start) - read again soon, not at
 * the poll's pace. */
fun frontOneQuietReadShort(state: FrontReadState): Boolean =
    state.fold.pending.isEmpty() && !frontSettled(state) && frontSettled(state.copy(quietReads = state.quietReads + 1))

/** Whether the read reached what [need] asks at [nowMs] (else its front is [Front.UNSETTLED]). */
fun frontReached(state: FrontReadState, need: FrontNeed, nowMs: Long): Boolean = when (need) {
    FrontNeed.NOW -> true
    FrontNeed.LOSS -> {
        val loss = state.lossAt
        val fold = state.fold
        val n = fold.n
        loss == null || lossPause(fold, loss) != null ||
            // A cover resumed after the glance's own last RESUMED is newer than the loss whatever its stamp says.
            (n != null && n.cls != GLANCE_CLASS && (fold.glanceResumedAt == null || n.atMs > fold.glanceResumedAt) && n.atMs >= loss - LOSS_STAMP_SLACK_MS)
    }
    FrontNeed.WAKE -> {
        val cast = state.wakeCastAt
        val wakeAt = state.fold.wakeAt
        // QA L1: the paired wake, then the first RESUMED after it or the wake bound (§7.2).
        cast == null || (wakeAt != null && wakeAt >= cast - SCREEN_PAIR_MS && (state.fold.resumedSinceWake || nowMs - wakeAt >= WAKE_BOUND_MS))
    }
}

/** The read's front: [frontOf] once [need] is reached and nothing is pending, else [Front.UNSETTLED]; without usage
 * access [Front.NO_ACCESS] (QA L6). */
fun frontNow(state: FrontReadState, need: FrontNeed, nowMs: Long, ours: FrontOurs, emergency: Set<String> = emptySet()): Front = when {
    !state.access -> Front.NO_ACCESS
    !frontReached(state, need, nowMs) || state.fold.pending.isNotEmpty() -> Front.UNSETTLED
    else -> frontOf(state.fold, nowMs, ours, frontSettled(state), emergency)
}

/** The LOCKED lock-up's read is fresh only this long after the last read (QA M2): the poll's pace, twice. */
const val LOCK_UP_READ_FRESH_MS = 2 * FRONT_POLL_MS

/**
 * §7.5: the LOCKED lock-up's front from the fold in memory, a field read on main. A fold that stopped at this
 * screen-off's own off event (its pairing undecided - our broadcast is what runs this; an off event no older than
 * [SCREEN_PAIR_MS]) is read as it stands, at that event's stamp: the state at the dark - whatever the read's age (the
 * gate's A-1: the poll stops at the off event, our broadcast comes ~0.5 s later), since the events are stored in order
 * and the off event is in. Otherwise a read older than [LOCK_UP_READ_FRESH_MS] (the poll stopped - the loop bound, the
 * ceiling) is [Front.UNSETTLED] (QA M2).
 */
fun frontAtLockUp(state: FrontReadState, nowMs: Long, ours: FrontOurs, emergency: Set<String> = emptySet()): Front {
    if (!state.access) return Front.NO_ACCESS
    val last = state.lastReadAt ?: return Front.UNSETTLED
    val pending = state.fold.pending
    val off = pending.firstOrNull()?.takeIf { it.kind == FrontEventKind.SCREEN_OFF }
    if (off != null && nowMs - off.atMs <= SCREEN_PAIR_MS) return frontOf(state.fold, off.atMs, ours, frontSettled(state), emergency)
    if (nowMs - last > LOCK_UP_READ_FRESH_MS) return Front.UNSETTLED
    if (pending.isEmpty()) return frontNow(state, FrontNeed.NOW, nowMs, ours, emergency)
    return Front.UNSETTLED
}

/** The gate's A-1: after a LOCKED lock-up skipped in doubt (or for a cover in its quiet time), the reads in the dark run
 * this long at most after our screen-off (the pairing, then the emergency set's quiet time, then a margin). */
const val LOCK_UP_DARK_RETRY_MS = SCREEN_PAIR_MS + QUIET_EMERGENCY_MS + 1_000L

/** What a read in the dark after a skipped LOCKED lock-up does (the gate's A-1). */
enum class DarkRetry {
    /** The bare keyguard: start the glance in the dark, as today's lock-up would have. */
    START,

    /** Read again ([FRONT_POLL_MS]): the read isn't settled, or the cover has stopped and its quiet time runs. */
    AGAIN,

    /** Leave it: a cover still up (it may survive the dark - 14's SOS countdown), ours, no access, or too late. */
    DONE,
}

/**
 * The gate's A-1: a read in the dark after the LOCKED lock-up was skipped. Only `NOTHING` starts the glance - the same
 * verdict the poll's re-front needs while lit (an ended cover after its quiet time, or our own screen settled); a cover
 * that hasn't stopped while lit ([FrontFold.ended] false: its sleep's stop ends nothing) is never started over in the
 * dark; [sinceOffMs]: since our screen-off.
 */
fun lockUpDarkRetry(front: Front, fold: FrontFold, sinceOffMs: Long): DarkRetry = when {
    front.kind == FrontKind.NOTHING -> DarkRetry.START
    sinceOffMs >= LOCK_UP_DARK_RETRY_MS -> DarkRetry.DONE
    front.kind == FrontKind.UNSETTLED -> DarkRetry.AGAIN
    front.kind == FrontKind.COVER && fold.ended -> DarkRetry.AGAIN
    else -> DarkRetry.DONE
}

/** QA H1/M4: a start refused with Android open locks Android instead only where the start was meant to lock it
 * ([relockSite]: `RemoteLock`, `ProcessStart`) and only when the read is in doubt - never for a screen of the emergency
 * set (Android's `lockNow` would end it, E19). */
fun relockOnRefusal(front: Front, androidLocked: Boolean, relockSite: Boolean): Boolean =
    relockSite && !androidLocked && front.kind == FrontKind.UNSETTLED

/** QA H2: a start with the screen off right after this screen-off's lock-up put the glance on top (and it didn't step
 * aside) needs no read: the dark's events name the app the kid left, not a cover. Today's start. */
fun darkStartWithoutRead(interactive: Boolean, lockOnTop: Boolean): Boolean = !interactive && lockOnTop

/**
 * The Android-open lock-up's follow-up read (§7.5, rev 9's L2): the front as it was at the paired off event at or after
 * [screenOffCastAt] (our screen-off's stamp, ~0.5 s after the event) - events after it (the sleep's, the glance's own
 * start) not folded in. Not reached, or unpaired: [Front.UNSETTLED].
 */
fun frontAtDark(state: FrontReadState, screenOffCastAt: Long, ours: FrontOurs, emergency: Set<String> = emptySet()): Front {
    if (!state.access) return Front.NO_ACCESS
    val dark = state.fold.atDark ?: return Front.UNSETTLED
    val darkAt = state.fold.darkAt ?: return Front.UNSETTLED
    if (darkAt < screenOffCastAt - SCREEN_PAIR_MS) return Front.UNSETTLED
    // Our own screen at the dark was resumed by our lifecycle only if it still is - with Android open it was Home or
    // another of our screens: never a cover to keep.
    return frontOf(dark, darkAt, ours.copy(resumed = setOfNotNull(dark.n?.cls?.takeIf { dark.n.pkg == ours.pkg })), settled = true, emergency)
}
