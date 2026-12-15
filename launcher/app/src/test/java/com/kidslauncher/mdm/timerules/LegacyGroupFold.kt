package com.kidslauncher.mdm.timerules

/*
 * Design 161 D6: a copy of `groupScreenMs` as it was before its event loop moved into `foldEvents` (main at
 * 8b6cd5b60), kept in the test sources as the oracle AppGroupsTest compares the refactored fold against. Never edit it
 * to follow the main code: it is the old behaviour.
 */

fun legacyGroupScreenMs(
    events: List<UsageEv>,
    plan: ReadPlan,
    carry: FoldCarry,
    groups: List<FoldGroup>,
    live: Boolean,
    count: Boolean,
    skip: Set<String> = emptySet(),
): FoldOut {
    val window = events.filter { it.timeMs >= plan.queryFrom && it.timeMs < plan.to }
    // A first fold rebuilds the state from nothing, so it applies every event it reads.
    val doneKeys = if (plan.first) emptySet() else skip + carry.applied
    val floor = if (plan.first) Long.MIN_VALUE else carry.appliedFloor
    fun done(e: UsageEv) = e.timeMs <= floor || e.key in doneKeys
    // Revision 6: the read's position of each package's last event handled before, and of the last screen off,
    // keyguard or shutdown; an unhandled event before them came late and is superseded.
    val lastDone = HashMap<String, Int>()
    var lastDoneOff = -1
    window.forEachIndexed { i, e ->
        if (done(e)) {
            lastDone[e.pkg] = i
            if (e.kind == UsageKind.SCREEN_NON_INTERACTIVE || e.kind == UsageKind.KEYGUARD_SHOWN || e.kind == UsageKind.DEVICE_SHUTDOWN) {
                lastDoneOff = i
            }
        }
    }
    fun superseded(i: Int, e: UsageEv) = (lastDone[e.pkg] ?: -1) > i ||
        (lastDoneOff > i && (e.kind == UsageKind.RESUMED || e.kind == UsageKind.PAUSED || e.kind == UsageKind.STOPPED))
    val fresh = window.indices.filter { !done(window[it]) }
    // QA L3: a new boot resets the state at the read's DEVICE_SHUTDOWN (the event does it), else at the read's start.
    val start = when {
        plan.first || (plan.rebooted && fresh.none { window[it].kind == UsageKind.DEVICE_SHUTDOWN }) -> FoldCarry()
        else -> carry
    }
    val on = LinkedHashMap<String, OnPackage>()
    start.on.forEach { on[it.pkg] = it }
    var screenOn = start.screenOn
    var keyguardHidden = start.keyguardHidden
    val pending = start.pending.filter { it.pkg in on && on[it.pkg]?.paused == false }.toMutableList()

    val spans = groups.associate { it.id to mutableListOf<LongRange>() }
    var cursor = plan.spanFrom
    fun countTo(t: Long) {
        val end = minOf(t, plan.to)
        if (end > cursor && count && screenOn && keyguardHidden) {
            for (g in groups) {
                if (g.apps.none { it in on }) continue
                val list = spans.getValue(g.id)
                val last = list.lastOrNull()
                if (last != null && last.last + 1 == cursor) list[list.size - 1] = last.first until end else list += cursor until end
            }
        }
        if (end > cursor) cursor = end
    }
    fun allOff() {
        on.clear()
        pending.clear()
    }

    // QA L6: the pending STOPPEDs first, dated at the STOPPED - in this read that is its start.
    for (stop in pending.toList()) {
        when (legacyPairOf(window, -1, stop.pkg, stop.atMs, plan.to, stop.alone)) {
            LegacyPartner.YES -> {
                on.remove(stop.pkg)
                pending.remove(stop)
            }
            LegacyPartner.NO -> pending.remove(stop)
            LegacyPartner.OPEN -> {}
        }
    }

    val applied = ArrayList<Pair<Long, String>>(fresh.size)
    for (i in fresh) {
        val e = window[i]
        applied += e.timeMs to e.key
        if (e.timeMs < plan.spanFrom && superseded(i, e)) continue
        countTo(e.timeMs)
        // A later event of a package resolves its pending STOPPED; the event applies as usual. Not another STOPPED of it
        // (code QA M1): a dying app's activities stop one after another, newest first - no sign of life.
        if (e.kind != UsageKind.STOPPED) pending.removeAll { it.pkg == e.pkg }
        when (e.kind) {
            UsageKind.RESUMED -> on[e.pkg] = OnPackage(e.pkg, resumedClass = e.cls)
            UsageKind.PAUSED -> on[e.pkg] = OnPackage(e.pkg, paused = true, pausedClass = e.cls)
            UsageKind.STOPPED -> {
                val state = on[e.pkg]
                when {
                    state == null -> {}
                    // QA M1: an on-paused package ends only at the STOPPED of the PAUSED's class.
                    state.paused -> if (state.pausedClass == e.cls) on.remove(e.pkg)
                    // Revision 6, §6cg F2: the late STOPPED of an activity the app left for another of its own (Main ->
                    // B) - neither the pair nor the fallback; a dead app's STOPPED is of the activity it was resumed in.
                    state.resumedClass != null && state.resumedClass != e.cls -> {}
                    // Code QA M1: its earlier STOPPED's kill rule is still open and decides for both.
                    pending.any { it.pkg == e.pkg } -> {}
                    // The kill rule (QA L1, L2).
                    else -> {
                        val alone = on.size == 1
                        when (legacyPairOf(window, i, e.pkg, e.timeMs, plan.to, alone)) {
                            LegacyPartner.YES -> on.remove(e.pkg)
                            LegacyPartner.NO -> {}
                            LegacyPartner.OPEN -> pending += PendingStop(e.pkg, e.timeMs, alone)
                        }
                    }
                }
            }
            UsageKind.SCREEN_INTERACTIVE -> screenOn = true
            UsageKind.SCREEN_NON_INTERACTIVE -> {
                screenOn = false
                allOff()
            }
            UsageKind.KEYGUARD_SHOWN -> {
                keyguardHidden = false
                allOff()
            }
            UsageKind.KEYGUARD_HIDDEN -> keyguardHidden = true
            UsageKind.DEVICE_SHUTDOWN -> {
                screenOn = false
                keyguardHidden = false
                allOff()
            }
            // QA H2: stamped at the storage unlock, maybe after the first RESUMEDs - it changes nothing.
            UsageKind.DEVICE_STARTUP -> {}
        }
    }
    countTo(plan.to)
    // The live check (QA H2, M2): the fold runs only while the screen is on and unlocked, so a missed device event
    // can't stop the count for good.
    if (live) {
        screenOn = true
        keyguardHidden = true
    }
    // Revision 6: the keys the next read's overlap skips - every event handled (now or before, a backward step's too)
    // in the last LATE_OVERLAP_MS before `to`; past APPLIED_CARRY_MAX the oldest give way to a floor.
    val keep = plan.to - LATE_OVERLAP_MS
    var recent = (start.applied + window.filter { it.key in doneKeys }.map { it.key } + applied.map { it.second })
        .filter { legacyKeyTime(it) >= keep }.distinct().sortedBy { legacyKeyTime(it) }
    var newFloor = if (start.appliedFloor >= keep) start.appliedFloor else Long.MIN_VALUE
    if (recent.size > APPLIED_CARRY_MAX) {
        newFloor = maxOf(newFloor, legacyKeyTime(recent[recent.size - APPLIED_CARRY_MAX]))
        recent = recent.filter { legacyKeyTime(it) > newFloor }
    }
    return FoldOut(
        spans = if (count) spans.filterValues { it.isNotEmpty() } else emptyMap(),
        carry = FoldCarry(on.values.toList(), screenOn, keyguardHidden, pending.toList(), recent, newFloor),
        appliedKeys = applied,
    )
}

/** The time [UsageEv.key] starts with. */
private fun legacyKeyTime(key: String): Long = key.substringBefore('|').toLongOrNull() ?: Long.MIN_VALUE

/** The kill rule's answer for a STOPPED of [pkg] at [atMs]: a partner came, none can come, or the window is still open. */
private enum class LegacyPartner { YES, NO, OPEN }

/**
 * Whether a partner ends the STOPPED of [pkg] at [atMs] (QA L1, L2), [index] its place in [window] (-1 for a pending
 * STOPPED from an earlier read: then the events after `atMs`).
 * - The pair: another package's RESUMED in the same ms (either report order), or after it up to [KILL_PAIR_MS].
 * - The fallback (revision 6), only when [alone] (X was the only package on or on-paused at the STOPPED): the first
 *   RESUMED of another package with no event of it before in the window, up to [KILL_FALLBACK_MS] after it. In split
 *   screen the other half is on, so it never pairs with that half's new app. X's late STOPPED after a move inside X
 *   (its class isn't the one X was last RESUMED in) never comes here (§6cg F2: split screen entered after it).
 * Any event of [pkg] after the STOPPED ends the search ([LegacyPartner.NO]) - but another STOPPED of it (code QA M1): at a
 * process death Android stops the dead app's activities newest first (a translucent activity over its Main, PiP beside a
 * resumed one, both split halves), and the next one's STOPPED is no sign of life. [LegacyPartner.OPEN] while the window
 * reaches [to] (QA L6).
 */
private fun legacyPairOf(window: List<UsageEv>, index: Int, pkg: String, atMs: Long, to: Long, alone: Boolean): LegacyPartner {
    fun partner(e: UsageEv) = e.kind == UsageKind.RESUMED && e.pkg != pkg
    val sameMs = if (index >= 0) {
        (index - 1 downTo 0).asSequence().map { window[it] }.takeWhile { it.timeMs == atMs }
    } else {
        window.asSequence().filter { it.timeMs == atMs }
    }
    if (sameMs.any { partner(it) }) return LegacyPartner.YES
    val first = if (index >= 0) index + 1 else window.indexOfFirst { it.timeMs > atMs }.let { if (it < 0) window.size else it }
    val seen = HashSet<String>()
    for (j in first until window.size) {
        val e = window[j]
        if (e.timeMs > atMs + KILL_FALLBACK_MS) return LegacyPartner.NO
        if (e.pkg == pkg) {
            if (e.kind == UsageKind.STOPPED) continue
            return LegacyPartner.NO
        }
        if (partner(e) && e.timeMs >= atMs) {
            if (e.timeMs <= atMs + KILL_PAIR_MS) return LegacyPartner.YES
            if (alone && e.pkg !in seen) return LegacyPartner.YES
        }
        seen += e.pkg
    }
    return if (atMs + KILL_FALLBACK_MS < to) LegacyPartner.NO else LegacyPartner.OPEN
}

