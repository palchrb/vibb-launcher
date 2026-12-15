package com.kidslauncher.mdm.zones

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.kidslauncher.mdm.BuildConfig
import com.kidslauncher.mdm.push.SyncRunner
import com.kidslauncher.mdm.server.LocateCommands
import com.kidslauncher.mdm.calls.CallPolicyStore
import com.kidslauncher.mdm.calls.managed
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.server.hardeningManaged
import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.server.dto.LocationReport
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.dto.ZoneWatchReport
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

private const val LOG_TAG = "ZoneWatch"
private const val PREFS = "zone_watch"
private const val KEY_FENCES = "fences_v1"
private const val KEY_QUEUE = "queue_v1"

/** Design 159 D6: the mirror of the server's rule per zone ([mirrorAfter]), keyed by the zone's fingerprint. */
private const val KEY_MIRROR = "zone_mirror_v1"
private const val KEY_MOCK_IGNORED = "mock_ignored"
private const val KEY_MOCK_LAST = "mock_last_time_ms"
private const val KEY_MOCK_KEYS = "mock_keys_v1"
private const val KEY_LAST_BEAT = "last_beat_ms"
private const val KEY_LAST_TRY = "last_try_ms"
private const val KEY_LAST_FRESH_FIX = "last_fresh_fix_ms"

/** Design 131: the last fresh fix itself - a satellite or a checked fix (an unchecked Wi-Fi fix is never fresh), the
 * still vouch a Wi-Fi fix is compared with. */
private const val KEY_FRESH_FIX = "fresh_fix_v1"

/** Design 131: the attempts in which Wi-Fi and the satellites disagreed, a running count (`zone_watch.wifi_disagreed`). */
private const val KEY_WIFI_DISAGREED = "wifi_disagreed"
private const val KEY_RENEWED = "vouch_renewed_ms"

/** Design 134 revision 4 (code QA M1): the last renewal that also moves the 24-h ceiling - a zone link or an Apple fix. */
private const val KEY_CEILING_RENEWED = "vouch_ceiling_renewed_ms"
private const val KEY_CAP_FAILS = "still_cap_fails_v1"

/** Design 134 D4: the heartbeat's inconclusive tries after a move withheld in a row. */
private const val KEY_INCONCLUSIVE = "inconclusive_tries"
private const val KEY_BUDGET = "series_budget_v1"
private const val KEY_CONTRADICTIONS = "motion_contradictions_v1"

/** The owner's report (2026-11-27): when the phone went still ([StillOrigin]), kept across a new process. */
private const val KEY_STILL_ORIGIN = "still_origin_v1"

/** The owner's Jelly (2026-12-15): the heartbeat's flags ([KeptMotion]), stamped right before our own update's commit. */
private const val KEY_MOTION_FLAGS = "motion_flags_v1"
private const val KEY_DISTRUST_UNTIL = "motion_distrust_until_ms"
private const val ACTION_CONFIRM = "com.kidslauncher.mdm.action.ZONE_CONFIRM"

/** The crossing's confirming fix (§4.5); not BackstopAlarm's 7, the update fence's 11, the
 * self-update's 12 or the torch's 41. */
private const val CONFIRM_REQUEST_CODE = 9

/**
 * The phone's zone watch (design 64 step 2, `docs/design/64-safe-zones.md` §4; rules in
 * `ZonePlan.kt`): after every sync's `apply()` ([apply]) the platform fences ([ZoneFences]), the
 * passive feed ([PassiveFixes]) and the motion sensor ([MotionGate]) follow the enforced policy -
 * only while it is Regularly with zones ([zonesOn]); a
 * fence broadcast ([onFence]) asks for a sync with a fresh fix now and another 2 min later
 * ([takeFreshWanted]); the fixes a report didn't get through wait in a queue for the next
 * ([afterReport]). The phone judges nothing: the server's two-fix rule on the fixes decides.
 *
 * State in CE prefs `zone_watch` (every write `commit()`): the fences we registered, the queue,
 * the running count of ignored mock fixes (and the last ones' keys) and the last heartbeat; the
 * kept fix is `LocateCommands`' slot. Nothing here names a zone - the
 * policy carries none - and nothing but fixes leaves the phone.
 */
/** Which fresh fix a zone sync asks for (design 64 §4.4): a crossing's first fix is balanced, its
 * confirming one precise (GPS first). */
enum class FreshKind { BALANCED, PRECISE }

object ZoneWatch {
    /** 0 = none, 1 = [FreshKind.BALANCED], 2 = [FreshKind.PRECISE]; the stronger ask wins. */
    private val freshWanted = AtomicInteger(0)

    private fun want(kind: FreshKind) {
        val level = kind.ordinal + 1
        freshWanted.getAndUpdate { maxOf(it, level) }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Whether the zone watch is on for [policy] ([zoneWatchActive]: device owner, managed,
     * Regularly with zones) - the fences, the passive feed, the series and the queue
     * (qa-design-64-step2-code Q-2). False on any error. */
    fun zonesOn(context: Context, policy: PolicyResponse?): Boolean = gate(context, policy, ::zoneWatchActive)

    /** Whether the still rule is on for [policy] ([stillWatchActive]: device owner, managed,
     * Regularly, zones or not; design 124 D1) - the heartbeat, the motion gate and the backstop
     * counting from the beat. False on any error. */
    fun stillOn(context: Context, policy: PolicyResponse?): Boolean = gate(context, policy, ::stillWatchActive)

    private fun gate(
        context: Context,
        policy: PolicyResponse?,
        rule: (Boolean, Boolean, com.kidslauncher.mdm.server.dto.LocationPolicy?) -> Boolean,
    ): Boolean = try {
        val app = context.applicationContext
        val owner = app.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(app.packageName) == true
        CallPolicyStore.ensureLoaded(app)
        val managed = hardeningManaged(policy?.allowlist, CallPolicyStore.state.managed)
        rule(owner, managed, policy?.locationPolicy)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Zone watch gate failed: ${e.javaClass.simpleName}")
        false
    }

    /**
     * The enforced policy's zone watch, after every sync's `apply()` (and so at the first sync of
     * every process start - decision 10): with the watch on ([zonesOn]) the fences, the passive
     * feed's kept slot and the motion sensor kept armed for the series; anything else turns the fences
     * off and drops a kept fix (Q-2). The motion sensor and the passive feed follow the still rule
     * ([stillOn], design 124 D2, design 125 D3): on for every Regularly phone - at every process's first
     * sync -, stopped (and moved) only when not Regularly. The pause and the override change nothing
     * (decision 12: locating isn't a restriction). Never throws.
     */
    fun apply(context: Context, policy: PolicyResponse?) {
        val app = context.applicationContext
        try {
            val on = zonesOn(app, policy)
            val still = stillOn(app, policy)
            val zones = if (on) policy?.locationPolicy?.zones.orEmpty() else emptyList()
            ZoneFences.sync(app, zones, watching = on)
            PassiveFixes.update(app, on = still, keep = on)
            if (still) {
                MotionGate.watch(app, zones = on)
            } else {
                MotionGate.stop(app)
                // Design 134 D14: the still rule off - the fingerprint goes.
                com.kidslauncher.mdm.places.StillPrints.drop(app, com.kidslauncher.mdm.places.DropReason.RULE)
            }
            if (!on) {
                ZoneSeries.stop(app)
                LocateCommands.clearKept(app)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Zone watch apply failed", e)
        }
    }

    /**
     * Not managed any more, or a new enrollment (design 64 step 2, the coordinator's decision 3):
     * every fence of ours removed, the passive feed, the motion sensor and the series stopped, the
     * queue and the kept fix emptied, the learned Wi-Fi places cleared (design 125 D19) - nothing of the
     * old setup keeps watching or waits to be sent. Cheap when there is nothing (no record, nothing
     * running). Never throws.
     */
    fun release(context: Context) {
        val app = context.applicationContext
        try {
            ZoneFences.sync(app, emptyList(), watching = false)
            PassiveFixes.stop(app)
            MotionGate.stop(app)
            ZoneSeries.stop(app)
            clearQueue(app)
            LocateCommands.clearKept(app)
            com.kidslauncher.mdm.places.WifiPlaces.clear(app, "unenrol")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Zone watch release failed", e)
        }
    }

    /**
     * A new enrollment (both paths, next to `CommandAnswers.clear`; qa-design-64-step2-code Q-8):
     * [release], then the fence record, the heartbeat's stamp and the mock count go too - the new
     * row starts from nothing of the old one's. Never throws.
     */
    fun forget(context: Context) {
        val app = context.applicationContext
        release(app)
        try {
            synchronized(this) {
                prefs(app).edit()
                    .remove(KEY_FENCES).remove(KEY_QUEUE).remove(KEY_LAST_BEAT)
                    .remove(KEY_MOCK_IGNORED).remove(KEY_MOCK_LAST).remove(KEY_MOCK_KEYS)
                    .remove(KEY_LAST_FRESH_FIX).remove(KEY_LAST_TRY).remove(KEY_BUDGET).remove(KEY_RENEWED).remove(KEY_CEILING_RENEWED)
                    .remove(KEY_FRESH_FIX).remove(KEY_WIFI_DISAGREED).remove(KEY_CAP_FAILS).remove(KEY_INCONCLUSIVE)
                    .remove(KEY_STILL_ORIGIN).remove(KEY_MOTION_FLAGS).remove(KEY_MIRROR)
                    .commit()
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Zone watch forget failed", e)
        }
    }

    /** The zones the enforced policy watches now (Regularly only); none otherwise. */
    fun watchedZones(): List<com.kidslauncher.mdm.server.dto.PolicyZone> =
        currentPolicyDecision().policy?.locationPolicy?.takeIf { it.mode == "interval" }?.zones.orEmpty()

    /** A fence broadcast ([ZoneAlertReceiver]): a crossing asks for a fix now and another in
     * [CONFIRM_DELAY_MS]; an id the current policy doesn't carry and the registration's echo - early, or late to the
     * side the phone already knows - are dropped (§4.2). */
    fun onFence(context: Context, zoneId: Long, entering: Boolean) {
        val app = context.applicationContext
        val zones = watchedZones()
        // No record = the registration is under way or gone: an "entering" is its echo (Q-7).
        val record = markFenceSeen(app, zoneId)
        val now = SystemClock.elapsedRealtime()
        val since = record?.let { now - it.registeredAtElapsed }
        val first = record != null && zoneId in record.ids && zoneId !in record.seen
        val gate = MotionGate.snapshot(app)
        val still = record != null &&
            stillSinceRegistration(gate.motion, record.registeredAtElapsed, android.os.Process.getStartElapsedRealtime(), now, gate.fires, gate.movedAtElapsedMs, gate.restored)
        val (reported, keptRaw) = LocateCommands.reportedAndKept()
        // Design 146 (verification L4): never a kept fix 145's keep refuses now.
        val kept = com.kidslauncher.mdm.places.WifiPlaces.keptChecked(app, keptRaw)
        val verdict = fenceVerdict(zoneId, zones, entering, since, reported, kept, first, still)
        Log.i(LOG_TAG, "Fence of zone $zoneId (entering=$entering, first=$first, still=$still): $verdict")
        if (verdict != FenceVerdict.CROSSING) return
        // The fence says the phone moved, whatever the sensor saw (F-3); and a crossing starts the
        // moving series at once, cooldown or not (F-2). While the trigger watched still the still time waits for the
        // next fresh fix instead of starting now (the owner's Jelly, 2026-12-05: a stray network fix's exit at 04:04).
        MotionGate.markMoved(stillFence = still)
        ZoneSeries.launch { ZoneSeries.onMotion(app, fromFence = true) }
        crossingFix(app, "zone")
    }

    /** A crossing's fixes: a balanced fresh fix through a sync now ([reason]) and the confirming one in
     * [CONFIRM_DELAY_MS] - a fence's crossing, and design 145 D9b's series trigger. */
    internal fun crossingFix(context: Context, reason: String) {
        val app = context.applicationContext
        want(FreshKind.BALANCED)
        SyncRunner.request(app, reason)
        armConfirm(app)
    }

    /** The confirming fix's alarm fired ([ZoneConfirmReceiver]): the precise path, GPS first. */
    internal fun onConfirm(context: Context) {
        want(FreshKind.PRECISE)
        SyncRunner.request(context.applicationContext, "zone_confirm")
    }

    /** Which fresh fix this sync takes for a crossing, `null` for none - read once, by the sync's
     * location step (a sync that runs meanwhile takes it; a run already past that step leaves it
     * for the coalesced next run). */
    fun takeFreshWanted(): FreshKind? = when (freshWanted.getAndSet(0)) {
        1 -> FreshKind.BALANCED
        2 -> FreshKind.PRECISE
        else -> null
    }

    internal fun armConfirm(context: Context) {
        try {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                context,
                CONFIRM_REQUEST_CODE,
                Intent(context, ZoneConfirmReceiver::class.java).setAction(ACTION_CONFIRM),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val at = SystemClock.elapsedRealtime() + CONFIRM_DELAY_MS
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't arm the confirming fix", e)
        }
    }

    // --- The heartbeat's stamp (§4.4) ---

    /** Wall time of the last heartbeat - a fix, or one the heartbeat skipped (0 = none yet). The
     * backstop alarm counts the next one from here. */
    fun lastBeatMs(context: Context): Long = prefs(context).getLong(KEY_LAST_BEAT, 0L)

    /** Wall time of the last attempt the sync made (0 = none yet) - what the heartbeat's back-off
     * counts from (design 124 D5). Stamped with the beat's own `now` ([stampBeat]), never with
     * LocationManager's later stamp: a beat one interval on is then never `QUIET` by a few ms (QA M1). */
    fun lastTryMs(context: Context): Long = prefs(context).getLong(KEY_LAST_TRY, 0L)

    /** The beat at [nowMs]; with [tried] (the sync takes a fix) the last try at the same instant. */
    fun stampBeat(context: Context, nowMs: Long, tried: Boolean) {
        val edit = prefs(context).edit().putLong(KEY_LAST_BEAT, nowMs)
        if (tried) edit.putLong(KEY_LAST_TRY, nowMs)
        edit.commit()
    }

    /** Wall time of our last **genuinely fresh** own fix (`freshOwnFix`; 0 = none) - what the
     * heartbeat's still skip and `still` count their 4 h from, never a failed attempt (F-3). */
    fun lastFreshFixMs(context: Context): Long = prefs(context).getLong(KEY_LAST_FRESH_FIX, 0L)

    /** A genuinely fresh fix: the vouch from now on; the cap's failed tries start over ([stillCapFailsAfter]). */
    fun stampFreshFix(context: Context, fix: QueuedFix) {
        prefs(context).edit().putLong(KEY_LAST_FRESH_FIX, fix.timeMs).putString(KEY_FRESH_FIX, ServerJson.encodeToString(QueuedFix.serializer(), fix))
            .remove(KEY_CAP_FAILS).remove(KEY_INCONCLUSIVE).commit()
    }

    /** Design 131: the last fresh fix while it is the one [lastFreshFixMs] names - the still vouch of a Wi-Fi fix (a
     * satellite or a checked fix: an unchecked Wi-Fi fix never stamps); `null` without one. */
    fun lastFreshFix(context: Context): QueuedFix? = try {
        prefs(context).getString(KEY_FRESH_FIX, null)?.let { ServerJson.decodeFromString(QueuedFix.serializer(), it) }
            ?.takeIf { it.timeMs == lastFreshFixMs(context) }
    } catch (e: Exception) {
        null
    }

    /** Design 131: an attempt in which Wi-Fi and the satellites disagreed (at most one an attempt). */
    @Synchronized
    fun countWifiDisagreed(context: Context, rise: Long) {
        if (rise <= 0) return
        val p = prefs(context)
        val count = p.getLong(KEY_WIFI_DISAGREED, 0L) + rise
        p.edit().putLong(KEY_WIFI_DISAGREED, count).commit()
        Log.w(LOG_TAG, "Wi-Fi and satellites disagreed ($count in all)")
    }

    /** Wall time of the last zone-link renewal of the still vouch (design 125 D12; 0 = none): the still skip counts its
     * 4 h from the later of it and [lastFreshFixMs] - the vouched fix itself stays the last fresh one. */
    fun vouchRenewedMs(context: Context): Long = prefs(context).getLong(KEY_RENEWED, 0L)

    /** Wall time of the last renewal by a zone link or an Apple fix (0 = none): with [lastFreshFixMs], what (A)'s 24-h
     * ceiling counts from (`stillCeilingPassed`) - a renewal by the connected AP never moves it (design 134 revision 4,
     * code QA M1). */
    fun ceilingRenewedMs(context: Context): Long = prefs(context).getLong(KEY_CEILING_RENEWED, 0L)

    /** The vouch renewed at [nowMs]: a new 4 h from it, and the cap's failed tries start over ([stillCapFailsAfter]);
     * the 24-h ceiling's start too unless the connected AP renewed it ([movesCeiling] false, code QA M1). */
    fun stampVouchRenewed(context: Context, nowMs: Long, movesCeiling: Boolean = true) {
        val e = prefs(context).edit().putLong(KEY_RENEWED, nowMs).remove(KEY_CAP_FAILS)
        if (movesCeiling) e.putLong(KEY_CEILING_RENEWED, nowMs)
        e.commit()
    }

    /** The heartbeat's failed tries since the still vouch's 4 h ran out (design 124 D5, amended 2026-11-25; 0 = none):
     * `STILL` goes on between them, the next one after [capRetryMs]. Cleared by a fresh fix, a renewal and [forget]. */
    fun stillCapFails(context: Context): Int = prefs(context).getInt(KEY_CAP_FAILS, 0)

    fun stampStillCapFails(context: Context, fails: Int) {
        prefs(context).edit().putInt(KEY_CAP_FAILS, fails).commit()
    }

    /** Design 134 D4: the heartbeat's inconclusive tries after a move withheld in a row (0 = none); cleared by a fresh
     * fix, a conclusive try, the try after [com.kidslauncher.mdm.places.INCONCLUSIVE_TRIES_MAX] and [forget]. */
    fun inconclusiveTries(context: Context): Int = prefs(context).getInt(KEY_INCONCLUSIVE, 0)

    fun stampInconclusiveTries(context: Context, tries: Int) {
        val edit = prefs(context).edit()
        (if (tries > 0) edit.putInt(KEY_INCONCLUSIVE, tries) else edit.remove(KEY_INCONCLUSIVE)).commit()
    }

    // --- A sensor that lies (design 124 D7) ---

    /** The motion sensor isn't distrusted ([motionDistrusted]); true on any error. */
    fun motionTrusted(context: Context): Boolean = try {
        !motionDistrusted(prefs(context).getLong(KEY_DISTRUST_UNTIL, 0L), com.kidslauncher.mdm.server.TrustedClock.nowMs())
    } catch (e: Exception) {
        true
    }

    /** A fresh fix contradicted the sensor ([motionContradiction]): kept with the last 7 days', and
     * at the second the sensor is distrusted for 7 days ([trustAfterContradiction]) - `motion_sensor:
     * false` in the report, every due beat fixes. Kept across a new enrollment: it is the hardware's. On the decisions'
     * clock, as [motionTrusted] reads it. */
    @Synchronized
    fun noteContradiction(context: Context) {
        val nowMs = com.kidslauncher.mdm.server.TrustedClock.nowMs()
        val p = prefs(context)
        val recent = try {
            p.getString(KEY_CONTRADICTIONS, null)?.let { ServerJson.decodeFromString(instantsSerializer, it) }.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        val trust = trustAfterContradiction(recent, nowMs)
        val edit = p.edit().putString(KEY_CONTRADICTIONS, ServerJson.encodeToString(instantsSerializer, trust.contradictions))
        if (trust.distrustUntilMs != 0L) edit.putLong(KEY_DISTRUST_UNTIL, trust.distrustUntilMs)
        edit.commit()
        Log.w(LOG_TAG, "Motion contradiction")
        if (trust.distrustUntilMs != 0L) {
            Log.w(LOG_TAG, "Motion sensor distrusted until ${Instant.ofEpochMilli(trust.distrustUntilMs)}")
            // Design 134 D14: a distrusted sensor vouches for nothing - the fingerprint goes.
            com.kidslauncher.mdm.places.StillPrints.drop(context, com.kidslauncher.mdm.places.DropReason.DISTRUST)
        }
    }

    private val instantsSerializer = ListSerializer(Long.serializer())

    // --- When the phone went still (the owner's report, 2026-11-27) ---

    /** The kept [StillOrigin] as the last process left it; `null` for none or one that doesn't read. */
    fun stillOrigin(context: Context): StillOrigin? = try {
        prefs(context).getString(KEY_STILL_ORIGIN, null)?.let { ServerJson.decodeFromString(StillOrigin.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    /** [MotionGate]'s [StillOrigin], kept at every change - written in the background (`apply`, code QA L3): it runs under
     * the gate's monitor, on the sensor's main thread for a fire. */
    fun saveStillOrigin(context: Context, origin: StillOrigin) {
        try {
            prefs(context).edit().putString(KEY_STILL_ORIGIN, ServerJson.encodeToString(StillOrigin.serializer(), origin)).apply()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't keep the still origin: ${e.javaClass.simpleName}")
        }
    }

    /** The self-update's [KeptMotion]; `null` for none or one that doesn't read (CE prefs locked: a reboot). */
    fun keptMotion(context: Context): KeptMotion? = try {
        prefs(context).getString(KEY_MOTION_FLAGS, null)?.let { ServerJson.decodeFromString(KeptMotion.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    /** [MotionGate]'s flags right before our own update's commit - on disk before it (`commit`): the process ends soon. */
    fun saveKeptMotion(context: Context, kept: KeptMotion) {
        try {
            prefs(context).edit().putString(KEY_MOTION_FLAGS, ServerJson.encodeToString(KeptMotion.serializer(), kept)).commit()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't keep the motion flags: ${e.javaClass.simpleName}")
        }
    }

    /** The stamp gone (read by the new process, a change after it, a failed commit) - on disk at once (`commit`). */
    fun clearKeptMotion(context: Context) {
        try {
            val p = prefs(context)
            if (p.contains(KEY_MOTION_FLAGS)) p.edit().remove(KEY_MOTION_FLAGS).commit()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't drop the motion flags: ${e.javaClass.simpleName}")
        }
    }

    // --- The series' daily budget (F-2) ---

    private fun today(): String = com.kidslauncher.mdm.server.TrustedClock.localNow().toLocalDate().toString()

    @Synchronized
    private fun budget(context: Context): CheckBudget? = try {
        prefs(context).getString(KEY_BUDGET, null)?.let { ServerJson.decodeFromString(CheckBudget.serializer(), it) }
    } catch (e: Exception) {
        null
    }

    /** Series checks left today ([checksLeft]). */
    fun checksLeftToday(context: Context): Int = checksLeft(budget(context), today())

    /** One series check used today. */
    @Synchronized
    fun spendCheck(context: Context) {
        val after = budgetAfterCheck(budget(context), today())
        prefs(context).edit().putString(KEY_BUDGET, ServerJson.encodeToString(CheckBudget.serializer(), after)).commit()
    }

    // --- The mock rule (decision 14) ---

    /** A release build ignores a mock fix and counts it; the debug build takes it (the
     * emulator's test provider). True when [location] may be used. */
    fun accept(context: Context, location: Location): Boolean {
        val verdict = fixVerdict(isMock = location.isMock, acceptMock = BuildConfig.DEBUG)
        if (verdict == FixVerdict.MOCK) countMock(context, location)
        return verdict != FixVerdict.MOCK
    }

    private val keysSerializer = ListSerializer(String.serializer())

    /** One more mock fix ignored - once per fix (qa-design-64-step2-code Q-9): the keys
     * ([mockKey]: time and place) of the last [MOCK_KEYS_KEPT] counted fixes are kept, so a fix
     * seen again - a last-known read after the passive feed had it, two providers alternating -
     * counts once. */
    @Synchronized
    fun countMock(context: Context, location: Location) {
        val p = prefs(context)
        val recent = try {
            p.getString(KEY_MOCK_KEYS, null)?.let { ServerJson.decodeFromString(keysSerializer, it) }.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        val keys = mockKeysAfter(recent, mockKey(location.time, location.latitude, location.longitude)) ?: return
        val count = p.getLong(KEY_MOCK_IGNORED, 0L) + 1
        p.edit().putLong(KEY_MOCK_IGNORED, count).putString(KEY_MOCK_KEYS, ServerJson.encodeToString(keysSerializer, keys))
            .remove(KEY_MOCK_LAST).commit()
        // The first of a series, then every hundredth: a spoofing app sends one a second.
        if (count == 1L || count % 100 == 0L) Log.w(LOG_TAG, "Ignored a mock location ($count in all)")
    }

    // --- The fences' record ---

    @Synchronized
    internal fun fenceRecord(context: Context): FenceRecord? = try {
        prefs(context).getString(KEY_FENCES, null)?.let { ServerJson.decodeFromString(FenceRecord.serializer(), it) }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Fence record unreadable: ${e.javaClass.simpleName}")
        null
    }

    /** Saved; a record of the same registration (its stamp) keeps the zones already [FenceRecord.seen] - a broadcast
     * between the registration's first and last write ([markFenceSeen]) isn't lost. */
    @Synchronized
    internal fun saveFenceRecord(context: Context, record: FenceRecord?) {
        val edit = prefs(context).edit()
        val merged = record?.let { r ->
            val seen = fenceRecord(context)?.takeIf { it.registeredAtElapsed == r.registeredAtElapsed }?.seen.orEmpty()
            r.copy(seen = (seen + r.seen).distinct().filter { it in r.ids })
        }
        if (merged == null) edit.remove(KEY_FENCES) else edit.putString(KEY_FENCES, ServerJson.encodeToString(FenceRecord.serializer(), merged))
        if (!edit.commit()) Log.w(LOG_TAG, "Couldn't save the fence record")
    }

    /** A fence broadcast for [zoneId]: the record as it was before (`null`: none), and the zone marked
     * [FenceRecord.seen] - its next broadcast is no registration's first. */
    @Synchronized
    internal fun markFenceSeen(context: Context, zoneId: Long): FenceRecord? {
        val record = fenceRecord(context) ?: return null
        if (zoneId in record.ids && zoneId !in record.seen) saveFenceRecord(context, record.copy(seen = record.seen + zoneId))
        return record
    }

    // --- The queue (§4.5) ---

    private val queueSerializer = ListSerializer(QueuedFix.serializer())

    @Synchronized
    fun queue(context: Context): List<QueuedFix> = try {
        prefs(context).getString(KEY_QUEUE, null)?.let { ServerJson.decodeFromString(queueSerializer, it) }.orEmpty()
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Queue unreadable: ${e.javaClass.simpleName}")
        emptyList()
    }

    /** A series check's crossing candidate (§4.5): waits for the report the caller asks for. */
    @Synchronized
    fun enqueue(context: Context, fix: QueuedFix) {
        val after = queueWith(queue(context), fix)
        if (!prefs(context).edit().putString(KEY_QUEUE, ServerJson.encodeToString(queueSerializer, after)).commit()) {
            Log.w(LOG_TAG, "Couldn't save the queue")
        }
    }

    /** Location Off or no zones watched (Q-5): emptied before the report, which then carries no
     * extras. */
    @Synchronized
    fun clearQueue(context: Context) {
        val p = prefs(context)
        if (p.contains(KEY_QUEUE) || p.contains(KEY_MIRROR)) p.edit().remove(KEY_QUEUE).remove(KEY_MIRROR).commit()
    }

    // --- The mirror (design 159 D6) ---

    private val mirrorSerializer = MapSerializer(String.serializer(), MirrorState.serializer())

    /** The mirror of the server's rule per zone; empty when none or unreadable (every fix is read again, as the
     * server's unknown side). */
    @Synchronized
    fun mirror(context: Context): Map<String, MirrorState> = try {
        prefs(context).getString(KEY_MIRROR, null)?.let { ServerJson.decodeFromString(mirrorSerializer, it) }.orEmpty()
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Mirror unreadable: ${e.javaClass.simpleName}")
        emptyMap()
    }

    /** L-1: wherever the queue's fixes are dropped, the mirror goes too. */
    @Synchronized
    fun clearMirror(context: Context) {
        val p = prefs(context)
        if (p.contains(KEY_MIRROR)) p.edit().remove(KEY_MIRROR).commit()
    }

    /** Every fix a report carried ([sent] and [location]), taken or not - one not taken waits in the queue and the server
     * judges it later - through the watched zones' mirror. */
    private fun feedMirror(context: Context, sent: List<QueuedFix>, location: QueuedFix?) {
        val zones = watchedZones()
        val before = mirror(context)
        val after = mirrorAfter(before, zones, sent + listOfNotNull(location))
        if (after == before) return
        val edit = prefs(context).edit()
        if (after.isEmpty()) edit.remove(KEY_MIRROR) else edit.putString(KEY_MIRROR, ServerJson.encodeToString(mirrorSerializer, after))
        if (!edit.commit()) Log.w(LOG_TAG, "Couldn't save the mirror")
    }

    /** After the status report: [queueAfterReport] with what it carried. */
    @Synchronized
    fun afterReport(context: Context, sent: List<QueuedFix>, location: QueuedFix?, accepted: Boolean, locationOff: Boolean) {
        // Its own catch: a mirror that fails never keeps the queue from its update.
        try {
            if (locationOff) clearMirror(context) else feedMirror(context, sent, location)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Mirror update failed: ${e.javaClass.simpleName}")
        }
        val before = queue(context)
        val after = queueAfterReport(before, sent, location, accepted, locationOff)
        if (after == before) return
        val edit = prefs(context).edit()
        if (after.isEmpty()) edit.remove(KEY_QUEUE) else edit.putString(KEY_QUEUE, ServerJson.encodeToString(queueSerializer, after))
        if (!edit.commit()) Log.w(LOG_TAG, "Couldn't save the queue")
        if (after.size > before.size) Log.i(LOG_TAG, "The report didn't get through: ${after.size} fix(es) wait")
    }

    // --- The report ---

    /** `zone_watch` for the status report; `null` when not device owner. Counts and switches, and since design 138 the
     * connected network ([wifi], read by the sync) and the struck confirmations; [still] = [reportStill] (Q-3). */
    fun report(context: Context, still: Boolean = false, wifi: com.kidslauncher.mdm.server.dto.ZoneWifiReport? = null): ZoneWatchReport? = try {
        val app = context.applicationContext
        if (app.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(app.packageName) != true) {
            null
        } else {
            ZoneWatchReport(
                fences = fenceRecord(app)?.ids?.size ?: 0,
                // Design 124 D7: a distrusted sensor reads as none.
                motionSensor = MotionGate.hasSensor(app) && motionTrusted(app),
                locationOn = QuickControls.isLocationEnabled(app),
                backgroundLocation = ContextCompat.checkSelfPermission(app, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED,
                mockIgnored = prefs(app).getLong(KEY_MOCK_IGNORED, 0L),
                wifiDisagreed = prefs(app).getLong(KEY_WIFI_DISAGREED, 0L),
                still = still,
                // The owner's report (2026-11-27): since when, beside `still` only.
                stillSinceAgeMs = MotionGate.reportedStillSinceAge(app, still),
                // Design 138 D3: the network for the parent's Confirm, and the struck confirmations the policy still has.
                wifi = wifi,
                wifiStruck = com.kidslauncher.mdm.places.WifiPlaces.struckForReport(app),
            )
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Zone watch report failed", e)
        null
    }
}

/** A platform fix as the queue keeps it. [provider] is the fix's own (`gps`, `network`, `fused`). */
fun Location.toQueued(provider: String? = this.provider): QueuedFix = QueuedFix(
    latitude = latitude,
    longitude = longitude,
    accuracy = if (hasAccuracy()) accuracy else null,
    timeMs = time,
    provider = provider,
    mock = isMock,
    elapsedMs = elapsedRealtimeNanos.takeIf { it > 0 }?.let { it / 1_000_000L },
    bootCount = com.kidslauncher.mdm.server.BootClock.bootCount(),
    check = fixCheck(),
    satellites = try {
        extras?.getInt("satellites", -1)?.takeIf { it >= 0 }
    } catch (e: Exception) {
        null
    },
    supported = fixSupported(),
    maxCn0 = try {
        extras?.getInt("maxCn0", -1)?.takeIf { it >= 0 }
    } catch (e: Exception) {
        null
    },
    claimedM = fixClaimedM(),
    sky = fixSky(),
)

/** This fix's time on the trusted clock ([StillOrigin]'s base, code QA M3): now minus its age by elapsed realtime; now
 * for a fix without one. */
fun Location.trustedTimeMs(): Long {
    val now = com.kidslauncher.mdm.server.TrustedClock.nowMs()
    val nanos = elapsedRealtimeNanos
    if (nanos <= 0) return now
    return now - (SystemClock.elapsedRealtime() - nanos / 1_000_000L).coerceAtLeast(0)
}

/** Design 131: the extra a Wi-Fi fix carries its check in (`gnss`, `link`) from the attempt to the report. */
const val FIX_CHECK_EXTRA = "vibb_check"

/** This fix's check ([FIX_CHECK_EXTRA]), `null` for none. */
fun Location.fixCheck(): String? = try {
    extras?.getString(FIX_CHECK_EXTRA)
} catch (e: Exception) {
    null
}

/** This fix carrying [check] (none: the extra removed) - every re-send keeps the check it had, never more. */
fun Location.withFixCheck(check: String?): Location = apply {
    val bundle = extras ?: android.os.Bundle()
    if (check == null) bundle.remove(FIX_CHECK_EXTRA) else bundle.putString(FIX_CHECK_EXTRA, check)
    extras = bundle
}

/** Design 160 (D2): the extra a floored satellite fix carries the platform's claimed accuracy in (`WifiPlaces.floored`).
 * Never sent. */
const val FIX_CLAIMED_EXTRA = "vibb_claimed_m"

/** This fix's claimed accuracy ([FIX_CLAIMED_EXTRA]), `null` when it was never floored. */
fun Location.fixClaimedM(): Float? = try {
    extras?.getFloat(FIX_CLAIMED_EXTRA, -1f)?.takeIf { it >= 0f }
} catch (e: Exception) {
    null
}

/** Design 160 D3: the extra an uncounted satellite fix carries when it took its stream's sky (`WifiPlaces.floorStream`)
 * - its satellites are borrowed (code QA L1). Never sent. */
const val FIX_SKY_EXTRA = "vibb_sky"

/** Whether this fix's satellites are its stream's sky's ([FIX_SKY_EXTRA]). */
fun Location.fixSky(): Boolean = try {
    extras?.getBoolean(FIX_SKY_EXTRA, false) == true
} catch (e: Exception) {
    false
}

/** Design 146 (code QA M3): the extra a `link` Wi-Fi fix carries its D3 support in (design 145) to the cached and kept
 * fix - so the passive feed weighs against it as the attempt did, across a new process. Never sent. */
const val FIX_SUPPORTED_EXTRA = "vibb_supported"

/** This fix's D3 support ([FIX_SUPPORTED_EXTRA]). */
fun Location.fixSupported(): Boolean = try {
    extras?.getBoolean(FIX_SUPPORTED_EXTRA, false) == true
} catch (e: Exception) {
    false
}

/** This fix carrying [supported] (false: the extra removed). */
fun Location.withFixSupported(supported: Boolean): Location = apply {
    val bundle = extras ?: android.os.Bundle()
    if (supported) bundle.putBoolean(FIX_SUPPORTED_EXTRA, true) else bundle.remove(FIX_SUPPORTED_EXTRA)
    extras = bundle
}

/** A queued fix as the status report sends it, with its age now ([fixAgeMs]). */
fun QueuedFix.toReport(
    nowElapsedMs: Long = android.os.SystemClock.elapsedRealtime(),
    nowBoot: Int = com.kidslauncher.mdm.server.BootClock.bootCount(),
): LocationReport = LocationReport(
    latitude = latitude,
    longitude = longitude,
    accuracyMeters = accuracy,
    capturedAt = Instant.ofEpochMilli(timeMs).toString(),
    provider = provider?.take(16),
    mock = mock,
    ageMs = fixAgeMs(this, nowElapsedMs, nowBoot),
    check = check,
)

/** The confirming fix's alarm - our own explicit PendingIntent only (not exported). */
class ZoneConfirmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CONFIRM) return
        ZoneWatch.onConfirm(context)
    }
}
