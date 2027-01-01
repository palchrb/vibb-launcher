package com.kidslauncher.mdm.follow

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import com.kidslauncher.mdm.calls.CallPolicyStore
import com.kidslauncher.mdm.calls.managed
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.DeviceCredentials
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.PolicyToApply
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.server.TrustedClock
import com.kidslauncher.mdm.server.createMdmApi
import com.kidslauncher.mdm.server.currentPolicyDecision
import com.kidslauncher.mdm.server.dto.FollowBatch
import com.kidslauncher.mdm.server.enforcedLocationPolicy
import com.kidslauncher.mdm.server.hardeningManaged
import com.kidslauncher.mdm.server.hardeningPlan
import com.kidslauncher.mdm.server.locationStaysOn
import com.kidslauncher.mdm.zones.QueuedFix
import com.kidslauncher.mdm.zones.ZoneWatch
import com.kidslauncher.mdm.zones.toReport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

private const val LOG_TAG = "FollowSessions"

/** CE prefs: the queue ([FollowQueue]) and the ended ids (D7, D11). */
private const val PREFS = "follow_v1"
private const val KEY_QUEUE = "queue"
private const val KEY_ENDED = "ended"

/** Default prefs (D10): set in one commit before the service switches Location on, removed after it is back off - a
 * session that died leaves it, and the next sync (or the anchor's start) switches Location off again. */
private const val LOCATION_SWITCHED_ON_KEY = "location_switched_on_by_follow"

/** A batch's call, at most. */
private const val CALL_TIMEOUT_MS = 20_000L

/** Back-to-back batches of one drain, at most (the queue's 240 are twelve). */
private const val DRAIN_ROUNDS = 14

/** Code QA L5: the wake lock a drain runs under covers all its rounds and a little. */
internal const val FOLLOW_DRAIN_WAKELOCK_MS = DRAIN_ROUNDS * CALL_TIMEOUT_MS + 10_000L

/**
 * Design 167, Følg on the phone: which session the service runs ([followPlan] against the accepted cached policy, D11),
 * the queue of unsent fixes and its drain (D7, D8), the ended ids (M5), and Location after a session (D10, H1). Its
 * [apply] runs in every sync right after `ZoneWatch.apply` and before the location step, and at the anchor's start
 * ([applyCurrent]) - never from a boot receiver. The service is [FollowService].
 */
object FollowSessions {
    private val lock = Any()
    private val endedSerializer = ListSerializer(Long.serializer())

    /** The session the service runs now; `null` none. Set by [FollowService] only. */
    @Volatile
    var runningId: Long? = null
        internal set

    /** A session runs: Location stays on (`locationStaysOn`), the moving series stays off (D15). */
    val live: Boolean get() = runningId != null

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ended(context: Context): List<Long> = try {
        prefs(context).getString(KEY_ENDED, null)?.let { ServerJson.decodeFromString(endedSerializer, it) }.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    fun markEnded(context: Context, id: Long) = synchronized(lock) {
        val ended = followEndedWith(ended(context), id)
        // Code QA L4: written at once, as the marker - a process killed right after an end must not restart it.
        prefs(context).edit().putString(KEY_ENDED, ServerJson.encodeToString(endedSerializer, ended)).commit()
    }

    fun queue(context: Context): FollowQueue = try {
        prefs(context).getString(KEY_QUEUE, null)?.let { ServerJson.decodeFromString(FollowQueue.serializer(), it) } ?: FollowQueue()
    } catch (e: Exception) {
        FollowQueue()
    }

    private fun saveQueue(context: Context, queue: FollowQueue) {
        prefs(context).edit().putString(KEY_QUEUE, ServerJson.encodeToString(FollowQueue.serializer(), queue)).apply()
    }

    fun enqueue(context: Context, session: Long, fix: QueuedFix) = synchronized(lock) {
        saveQueue(context, followQueued(queue(context), session, fix))
    }

    /** Location Off (D8, beside `clearCachedFix`): nothing queued stays on the phone. */
    fun dropQueue(context: Context) = synchronized(lock) {
        if (prefs(context).contains(KEY_QUEUE)) prefs(context).edit().remove(KEY_QUEUE).commit()
    }

    fun markerSet(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(LOCATION_SWITCHED_ON_KEY, false)

    /** The marker, in one commit (D10): set before the switch-on, removed after the switch-off. */
    fun markSwitchedOn(context: Context, on: Boolean) {
        val edit = PreferenceManager.getDefaultSharedPreferences(context).edit()
        (if (on) edit.putBoolean(LOCATION_SWITCHED_ON_KEY, true) else edit.remove(LOCATION_SWITCHED_ON_KEY)).commit()
    }

    /** `locationStaysOn` of the current policy without a session: the hardening switch or the zone watch. An error
     * reads as no. */
    fun staysOnWithout(context: Context): Boolean = try {
        val policy = currentPolicyDecision().policy
        CallPolicyStore.ensureLoaded(context)
        val forcesOn = hardeningPlan(policy?.hardening, hardeningManaged(policy?.allowlist, CallPolicyStore.state.managed)).forceLocationOn
        locationStaysOn(enforcedLocationPolicy(policy), forcesOn, ZoneWatch.zonesOn(context, policy), followLive = false)
    } catch (e: Exception) {
        false
    }

    /** D10 (H1): with no live session and the marker set, Location goes off unless [staysOn], and the marker goes. */
    fun restoreLocation(context: Context, staysOn: Boolean) {
        val step = followLocationAfter(live, markerSet(context), staysOn)
        if (!step.clearMarker) return
        if (step.switchOff && QuickControls.isLocationEnabled(context)) {
            try {
                val dpm = context.getSystemService(DevicePolicyManager::class.java)
                if (dpm != null && dpm.isDeviceOwnerApp(context.packageName)) {
                    QuickControls.setLocationEnabled(dpm, ComponentName(context, MdmDeviceAdminReceiver::class.java), false)
                    Log.i(LOG_TAG, "Location back off after the session")
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't switch Location back off: ${e.javaClass.simpleName}")
            }
        }
        markSwitchedOn(context, false)
    }

    /**
     * The sync's step (D10, D11): the service against [decision]'s policy (none under a `Fallback` or Off), then Location
     * after a session ([restoreLocation], [staysOn] = `locationStaysOn` without the session). Never throws.
     */
    fun apply(context: Context, decision: PolicyToApply, staysOn: Boolean) {
        try {
            val policy = decision.policy.takeIf { decision !is PolicyToApply.Fallback }
            val location = enforcedLocationPolicy(policy)
            val follow = location?.follow?.takeIf { location.mode != "off" }
            val timeLeft = follow?.let { it.untilMs - TrustedClock.nowMs() } ?: 0L
            followEndedBy(follow, timeLeft)?.let { if (it !in ended(context)) markEnded(context, it) }
            val step = followPlan(follow, timeLeft, runningId, ended(context))
            when (step) {
                is FollowStep.Start -> FollowService.start(context, step.id, step.timeLeftMs)
                is FollowStep.Stop -> {
                    step.ended?.let { markEnded(context, it) }
                    FollowService.stop(context)
                }
                FollowStep.Keep -> FollowService.update(context, follow!!.id, timeLeft)
                FollowStep.None -> {}
            }
            // Code QA L2: not while a session starts or runs - the service owns Location then.
            if (step !is FollowStep.Start && step != FollowStep.Keep) restoreLocation(context, staysOn)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The Følg step failed: ${e.javaClass.simpleName}")
        }
    }

    /** The anchor's start (offline too): [apply] on the current cached decision. */
    fun applyCurrent(context: Context) = apply(context, currentPolicyDecision(), staysOnWithout(context))

    /**
     * The queue's leftovers after a session (D8), in the sync: posted back to back until the queue is empty, answered
     * `over` past the server's 24 h, or no answer; fixes older than 24 h go first. Nothing while a session runs (its
     * service drains its own). Never throws.
     */
    fun postLeftovers(context: Context) {
        if (live) return
        try {
            synchronized(lock) {
                val queue = queue(context)
                if (queue.fixes.isEmpty()) return
                saveQueue(context, followFresh(queue, System.currentTimeMillis()))
            }
            drain(context, live = false, running = null)
            Log.i(LOG_TAG, "Leftovers posted, ${queue(context).fixes.size} left")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The leftovers' post failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Posts the queue (D7): batch after batch while [live] and the last one was full, or until empty after the end.
     * Returns the [running] session's id when the server answered `over` for it (the service ends it); an `over` for
     * another session's leftovers ends that id and drops its fixes, and the drain goes on (code QA H1,
     * [followDrainStep]).
     */
    fun drain(context: Context, live: Boolean, running: Long?): Long? {
        repeat(DRAIN_ROUNDS) {
            val batch = synchronized(lock) { followBatch(queue(context), live) }
            if (batch.isEmpty()) return null
            val session = batch.first().session
            val outcome = post(context, session, batch.map { it.fix }, searching = false)
            if (outcome == FollowPost.FAILED) return null
            val left = synchronized(lock) {
                val queue = queue(context)
                val after = if (outcome == FollowPost.OVER) followDropSession(queue, session) else followSent(queue, batch)
                saveQueue(context, after)
                after
            }
            if (outcome == FollowPost.OVER) markEnded(context, session)
            when (followDrainStep(outcome, session, running, live, batch, left)) {
                FollowDrainStep.END_RUNNING -> return session
                FollowDrainStep.DONE -> return null
                FollowDrainStep.NEXT -> {}
            }
        }
        return null
    }

    /** One batch for [session] (blocking; call off the main thread). */
    fun post(context: Context, session: Long, fixes: List<QueuedFix>, searching: Boolean): FollowPost = try {
        val url = LauncherPreferences.mdm().serverUrl()
        val credential = DeviceCredentials.current(context)
        if (url.isNullOrBlank() || credential == null) {
            FollowPost.FAILED
        } else {
            val body = FollowBatch(session, fixes.map { it.toReport() }, searching)
            val response = runBlocking { createMdmApi(url, credential, callTimeoutMs = CALL_TIMEOUT_MS).postFollow(body) }
            val answer = response.body()
            response.errorBody()?.close()
            when {
                response.code() == 404 -> FollowPost.OVER
                response.isSuccessful && answer?.state == "over" -> FollowPost.OVER
                response.isSuccessful -> FollowPost.ON
                response.code() == 400 || response.code() == 413 -> FollowPost.REFUSED
                else -> FollowPost.FAILED
            }
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "A batch failed: ${e.javaClass.simpleName}")
        FollowPost.FAILED
    }
}
