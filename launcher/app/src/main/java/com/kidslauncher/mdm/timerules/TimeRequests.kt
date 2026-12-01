package com.kidslauncher.mdm.timerules

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.kidslauncher.mdm.server.MdmApi
import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.server.dto.TimeRequestAnswer
import com.kidslauncher.mdm.server.dto.TimeRequestBody
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.security.SecureRandom

/*
 * The kid's request for more screen time (design r13 §2.4, design 100 §14, `TimeRequestsTest`): the pure rules - the
 * record, the phone's own count of three a day (D5), the state the notice and the time-rule screen show, the tap's step
 * and the server's answer - and the glue that keeps them in device-protected prefs and uploads with the sync. One
 * request is open at a time, until a parent answers it (the policy's `time_policy.answer`) or the phone's day ends.
 * Design 153: each app group has its own request beside screen time's (D1; `group_records_v1`, answered by the
 * policy's `time_policy.group_answers`), asked from the group's sheet; the day's three are shared by every target (D3).
 * Nothing personal: an id, instants, counts.
 */

/** Requests a day the phone sends at most (D5); the server answers a fourth `capped` anyway. "Du har spurt tre ganger
 * i dag." says three (`lock_ask_capped`, pinned in `TimeRequestsTest`). */
const val TIME_REQUESTS_A_DAY = 3

/** The request's own record. [day] is the ledger's day it was asked on; [groupId] (design 153) the app group it asks
 * for, `null` for screen time (never encoded, so `record_v1` is as before). */
@Serializable
data class TimeRequestRecord(
    val id: String,
    val askedAtMs: Long,
    val day: String,
    val state: TimeRequestPhase,
    val groupId: Long? = null,
) {
    /** Whose request this is. */
    val source: AskSource get() = groupId?.let { AskSource.Group(it) } ?: AskSource.Screen
}

@Serializable
enum class TimeRequestPhase { PENDING, ASKED }

/** The phone's own count of the requests the server took on [day] (D5). */
@Serializable
data class TimeRequestCount(val day: String, val accepted: Int)

/** Where the request stands (design 100 §14.1). */
sealed interface RequestState {
    /** Nothing open, the day's three not used: the kid may ask. */
    data object Idle : RequestState

    /** Tapped, not taken by the server yet (being sent, or offline). */
    data class Pending(val atMs: Long) : RequestState

    /** Taken by the server, no answer yet (r13's Asked). */
    data class Waiting(val atMs: Long) : RequestState

    /** A parent answered it: [no], or a yes of [minutes]; [by] the display name (`null` without one, D11); [atMs] when
     * (0 when missing). [canAskAgain]: the day's accepted count is under [TIME_REQUESTS_A_DAY]. */
    data class Answered(val no: Boolean, val by: String?, val atMs: Long, val minutes: Int?, val canAskAgain: Boolean) : RequestState

    /** The day's three were asked and nothing of today is open or answered on the phone. */
    data object Capped : RequestState
}

/**
 * The request's state on the ledger's [day] with [policy] (its answer and lifts; design 100 §14.1). A record of today
 * is open - Pending or Waiting - until the policy carries a parent's answer to its id; then it is Answered. With
 * no record of today: Capped when today's accepted count is [TIME_REQUESTS_A_DAY], else Idle. No time limit: the
 * day's end closes it (another day's record is no record). Design 153: [source] names the answer read (screen time's
 * `answer`, or the group's `group_answers` entry); [pendingElsewhere] the other targets' requests of today still on
 * their way (QA L2), which count toward the day's three as the accepted ones do.
 */
fun requestState(
    record: TimeRequestRecord?,
    count: TimeRequestCount?,
    day: String?,
    policy: TimePolicy?,
    source: AskSource = AskSource.Screen,
    pendingElsewhere: Int = 0,
): RequestState {
    if (day == null) return RequestState.Idle
    val accepted = count?.takeIf { it.day == day }?.accepted ?: 0
    val canAskAgain = accepted + pendingElsewhere < TIME_REQUESTS_A_DAY
    if (record != null && record.day == day) {
        val answered = source.answer(policy)?.takeIf { it.requestId == record.id }?.let { answerState(it, policy, canAskAgain) }
        if (answered != null) return answered
        return when (record.state) {
            TimeRequestPhase.PENDING -> RequestState.Pending(record.askedAtMs)
            TimeRequestPhase.ASKED -> RequestState.Waiting(record.askedAtMs)
        }
    }
    return if (canAskAgain) RequestState.Idle else RequestState.Capped
}

/** Design 153 QA L2: today's PENDING records of targets other than [source] - asks not yet taken by the server, so not
 * in the accepted count, that the day's three must still count. */
fun pendingElsewhere(records: List<TimeRequestRecord>, day: String?, source: AskSource): Int =
    records.count { it.day == day && it.state == TimeRequestPhase.PENDING && it.source != source }

/** Design 153 §4.1: the group records kept - with a policy only (QA L7: never judged off a missing one), today's whose
 * group is still the phone's and has a limit today; another day's, a gone group's or one whose today is no limit go,
 * whatever their phase (code QA L1: the server closed that one, `superseded`, so no answer would ever come - a limit
 * set again the same day must find the group askable, not "venter på svar"). */
fun prunedGroupRecords(records: List<TimeRequestRecord>, day: String?, policy: TimePolicy?): List<TimeRequestRecord> {
    if (policy == null) return records
    val date = day?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
    return records.filter { r ->
        val group = policy.groups.firstOrNull { it.id == r.groupId }
        r.day == day && group != null && (date == null || groupLimitFor(group, date) != null)
    }
}

/** [answer] as an Answered state: "no", or "yes" with its minutes (the answer's own, else its lift's); `null` for an
 * answer word this launcher doesn't know (the request stays open). */
fun answerState(answer: TimeAnswer, policy: TimePolicy?, canAskAgain: Boolean): RequestState.Answered? {
    val by = cleanBy(answer.by)
    return when (answer.answer) {
        "no" -> RequestState.Answered(true, by, answer.atMs, null, canAskAgain)
        "yes" -> RequestState.Answered(
            false, by, answer.atMs,
            answer.minutes ?: policy?.lifts?.firstOrNull { it.id == answer.liftId }?.minutes,
            canAskAgain,
        )
        else -> null
    }
}

/** What a tap on "Be om mer tid" does. */
enum class AskStep { ASK, IGNORE }

/** [AskStep.ASK] only while enrolled, with a budget today, outside the pause, with nothing open and the day's three not
 * used (Idle, or Answered with [RequestState.Answered.canAskAgain]); a tap on a stale notification or screen otherwise
 * does nothing. */
fun askStep(enrolled: Boolean, budgetToday: Boolean, windowOpen: Boolean, state: RequestState): AskStep {
    val askable = state == RequestState.Idle || (state is RequestState.Answered && state.canAskAgain)
    return if (enrolled && budgetToday && !windowOpen && askable) AskStep.ASK else AskStep.IGNORE
}

/** The server's answer to the upload, as the phone acts on it (§2.4's table). */
enum class TimeRequestVerdict {
    /** 200 `{"accepted":true}`: Asked, today's count + 1. */
    ACCEPTED,

    /** 200 `{"accepted":false,"reason":"capped"}`: dropped, the count set to three. */
    CAPPED,

    /** 200 `{"accepted":false,"reason":"stale"}`, another 4xx (but 401, 408, 429), a 200 that doesn't parse: dropped,
     * the action back. */
    DROPPED,

    /** 404, an old server: dropped, nothing shown - the action stays (D5). */
    NO_ROUTE,

    /** 401, 408, 429, 5xx, no answer: kept, retried with the next sync while it is of today (design 100 §14.1). */
    RETRY,
}

/** The verdict for HTTP [code] (`null` = no answer) and its [body]. */
fun timeRequestAnswer(code: Int?, body: String?): TimeRequestVerdict = when {
    code == null || code == 401 || code == 408 || code == 429 || code >= 500 -> TimeRequestVerdict.RETRY
    code == 404 -> TimeRequestVerdict.NO_ROUTE
    code == 200 -> {
        val answer = try {
            body?.let { ServerJson.decodeFromString(TimeRequestAnswer.serializer(), it) }
        } catch (e: Exception) {
            null
        }
        when {
            answer == null -> TimeRequestVerdict.DROPPED
            answer.accepted -> TimeRequestVerdict.ACCEPTED
            answer.reason == "capped" -> TimeRequestVerdict.CAPPED
            else -> TimeRequestVerdict.DROPPED
        }
    }
    else -> TimeRequestVerdict.DROPPED
}

/** What the sync does with the stored record (qa-r13-rule-card-code Q-3, design 100 §14.1). */
enum class UploadStep {
    /** A PENDING record of today, still open: post it (offline all afternoon, it goes when the phone is back). */
    SEND,

    /** A PENDING record no longer to send - another day's: dropped unsent, so no stale push. */
    DROP,

    /** Nothing to send (no record, or one already taken). */
    NONE,

    /** A PENDING record this server answered already: the server took it (its 200 was lost, a retry) and a parent
     * answered before the next sync - counted as taken (ACCEPTED's step: ASKED, today's count + 1; code QA L1), nothing
     * sent. Its answer shows. */
    COUNT,
}

/** The step for [record] on the ledger's [day], with [policy] the policy just fetched. Design 153: a group's record
 * reads its group's answer, and is dropped unsent when its group is no longer in the policy (D6). */
fun uploadStep(record: TimeRequestRecord?, count: TimeRequestCount?, day: String?, policy: TimePolicy?): UploadStep {
    if (record == null || record.state != TimeRequestPhase.PENDING) return UploadStep.NONE
    val group = record.groupId
    if (group != null && policy != null && policy.groups.none { it.id == group }) return UploadStep.DROP
    return when (requestState(record, count, day, policy, record.source)) {
        is RequestState.Pending -> UploadStep.SEND
        is RequestState.Answered -> UploadStep.COUNT
        else -> UploadStep.DROP
    }
}

/**
 * What the answer for the record [sentId] writes (mutation L15): `null` - nothing - when the stored record is another
 * one now (a newer request written while the upload ran) or gone; else [afterTimeRequestAnswer] of it.
 */
fun recordAfterUpload(
    current: TimeRequestRecord?,
    sentId: String,
    count: TimeRequestCount?,
    verdict: TimeRequestVerdict,
): Pair<TimeRequestRecord?, TimeRequestCount?>? =
    if (current == null || current.id != sentId) null else afterTimeRequestAnswer(current, count, verdict)

/** The record and the count after [verdict] for [record]. */
fun afterTimeRequestAnswer(
    record: TimeRequestRecord,
    count: TimeRequestCount?,
    verdict: TimeRequestVerdict,
): Pair<TimeRequestRecord?, TimeRequestCount?> = when (verdict) {
    TimeRequestVerdict.ACCEPTED -> record.copy(state = TimeRequestPhase.ASKED) to
        TimeRequestCount(record.day, (count?.takeIf { it.day == record.day }?.accepted ?: 0) + 1)
    TimeRequestVerdict.CAPPED -> null to TimeRequestCount(record.day, TIME_REQUESTS_A_DAY)
    TimeRequestVerdict.DROPPED, TimeRequestVerdict.NO_ROUTE -> null to count
    TimeRequestVerdict.RETRY -> record to count
}

/** Design 153 §4.1: where the upload reads and writes the records (the prefs on the phone, a map in a test). */
interface TimeRequestStore {
    /** Screen time's record and the groups'. */
    fun records(): List<TimeRequestRecord>

    fun count(): TimeRequestCount?

    /** Under one lock: [change] of [source]'s current record and the count; a non-null result is written. True when
     * written. */
    fun update(source: AskSource, change: (TimeRequestRecord?, TimeRequestCount?) -> Pair<TimeRequestRecord?, TimeRequestCount?>?): Boolean

    /** Under one lock: the group records [keep] returns are kept. True when any went. */
    fun keepGroups(keep: (List<TimeRequestRecord>) -> List<TimeRequestRecord>): Boolean
}

/**
 * The upload (design 100 §14.1, design 153 QA M2): nothing without a [policy] (code QA L2: without it there is no day
 * to judge a record by, and every record would read as another day's - each is kept for the next sync); else the group
 * records pruned ([prunedGroupRecords]), then every
 * PENDING record - screen time's and each group's, one POST each through [send] (`(HTTP code, body)`, `null` code: no
 * answer) - by its [uploadStep], and [timeRequestAnswer]'s verdict written back to its own place, only to the record
 * that was sent ([recordAfterUpload]). Nothing ends the loop early: a RETRY leaves the rest to go. True when anything
 * changed.
 */
suspend fun uploadRequests(
    store: TimeRequestStore,
    day: String?,
    policy: TimePolicy?,
    log: (String) -> Unit = {},
    send: suspend (TimeRequestBody) -> Pair<Int?, String?>,
): Boolean {
    if (policy == null) return false
    var changed = store.keepGroups { prunedGroupRecords(it, day, policy) }
    for (record in store.records().filter { it.state == TimeRequestPhase.PENDING }) {
        val verdict = when (uploadStep(record, store.count(), day, policy)) {
            UploadStep.NONE -> continue
            // Another day's, or its group gone: nothing sent.
            UploadStep.DROP -> TimeRequestVerdict.DROPPED
            // Code QA L1: the server took it - the day's count follows, so a fourth tap isn't offered.
            UploadStep.COUNT -> TimeRequestVerdict.ACCEPTED
            UploadStep.SEND -> {
                val (code, body) = send(TimeRequestBody(record.id, record.askedAtMs, record.groupId))
                timeRequestAnswer(code, body).also {
                    log("Request for more time${if (record.groupId != null) " (app group)" else ""}: $it${code?.let { c -> " (HTTP $c)" } ?: ""}")
                }
            }
        }
        if (verdict == TimeRequestVerdict.RETRY) continue
        // Only the record that was sent: a newer one written meanwhile stays.
        if (store.update(record.source) { current, count -> recordAfterUpload(current, record.id, count, verdict) }) changed = true
    }
    return changed
}

/** A new request's id: 32 lowercase hex characters. */
fun newTimeRequestId(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(16).also(random::nextBytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

private const val LOG_TAG = "TimeRequests"

/** Device-protected prefs file for the record and the count (one `commit()` each write, under [TimeRequests]'s lock). */
private const val PREFS = "time_request"
private const val RECORD_KEY = "record_v1"
private const val COUNT_KEY = "count_v1"

/** Design 153 §4.1: the group requests, a JSON list with at most one record per group. */
private const val GROUP_RECORDS_KEY = "group_records_v1"

/** The Android side: the record and the count in DE prefs, the tap, the upload with the sync. */
object TimeRequests {
    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun <T> read(prefs: SharedPreferences, key: String, decode: (String) -> T): T? = try {
        prefs.getString(key, null)?.let(decode)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Unreadable $key: ${e.javaClass.simpleName}")
        null
    }

    @Synchronized
    fun record(context: Context): TimeRequestRecord? =
        read(prefs(context), RECORD_KEY) { ServerJson.decodeFromString(TimeRequestRecord.serializer(), it) }

    @Synchronized
    fun count(context: Context): TimeRequestCount? =
        read(prefs(context), COUNT_KEY) { ServerJson.decodeFromString(TimeRequestCount.serializer(), it) }

    private val groupListSerializer = ListSerializer(TimeRequestRecord.serializer())

    /** Design 153: the group requests (at most one per group). */
    @Synchronized
    fun groupRecords(context: Context): List<TimeRequestRecord> =
        read(prefs(context), GROUP_RECORDS_KEY) { ServerJson.decodeFromString(groupListSerializer, it) }.orEmpty()

    @Synchronized
    private fun write(context: Context, record: TimeRequestRecord?, count: TimeRequestCount?) {
        val edit = prefs(context).edit()
        if (record == null) edit.remove(RECORD_KEY) else edit.putString(RECORD_KEY, ServerJson.encodeToString(TimeRequestRecord.serializer(), record))
        if (count == null) edit.remove(COUNT_KEY) else edit.putString(COUNT_KEY, ServerJson.encodeToString(TimeRequestCount.serializer(), count))
        if (!edit.commit()) Log.w(LOG_TAG, "Couldn't save the request for more time")
    }

    /** Design 153: the group list as [records] and the count, in one `commit()`. */
    @Synchronized
    private fun writeGroups(context: Context, records: List<TimeRequestRecord>, count: TimeRequestCount?) {
        val edit = prefs(context).edit()
        if (records.isEmpty()) edit.remove(GROUP_RECORDS_KEY) else edit.putString(GROUP_RECORDS_KEY, ServerJson.encodeToString(groupListSerializer, records))
        if (count == null) edit.remove(COUNT_KEY) else edit.putString(COUNT_KEY, ServerJson.encodeToString(TimeRequestCount.serializer(), count))
        if (!edit.commit()) Log.w(LOG_TAG, "Couldn't save the request for more time for an app group")
    }

    /** [source]'s stored record: screen time's, or its group's entry. */
    @Synchronized
    private fun recordOf(context: Context, source: AskSource): TimeRequestRecord? = when (source) {
        AskSource.Screen -> record(context)
        is AskSource.Group -> groupRecords(context).firstOrNull { it.groupId == source.id }
    }

    /** [source]'s record replaced by [record] (`null`: removed), with the count. */
    @Synchronized
    private fun writeOf(context: Context, source: AskSource, record: TimeRequestRecord?, count: TimeRequestCount?) {
        when (source) {
            AskSource.Screen -> write(context, record, count)
            is AskSource.Group -> writeGroups(context, groupRecords(context).filter { it.groupId != source.id } + listOfNotNull(record), count)
        }
    }

    /** The state for [snap] (its ledger's day, its policy's answer and lifts). */
    fun state(context: Context, snap: TimeRulesRuntime.Snapshot): RequestState =
        state(context, snap.ledger?.day, snap.policy)

    /** Screen time's state on the ledger's [day] with [policy]; the groups' asks on their way count (QA L2). */
    fun state(context: Context, day: String?, policy: TimePolicy?): RequestState =
        stateOf(context, AskSource.Screen, day, policy)

    /** Design 153 §4.1: group [groupId]'s state on the ledger's [day] with [policy]. */
    fun groupState(context: Context, groupId: Long, day: String?, policy: TimePolicy?): RequestState =
        stateOf(context, AskSource.Group(groupId), day, policy)

    /** Each of [policy]'s groups' state (the notice's change key, §4.3: a group record's write tells the listeners). */
    fun groupStates(context: Context, day: String?, policy: TimePolicy?): Map<Long, RequestState> {
        val groups = policy?.groups.orEmpty()
        if (groups.isEmpty()) return emptyMap()
        val all = listOfNotNull(record(context)) + groupRecords(context)
        val count = count(context)
        return groups.associate { g ->
            val source = AskSource.Group(g.id)
            g.id to requestState(all.firstOrNull { it.groupId == g.id }, count, day, policy, source, pendingElsewhere(all, day, source))
        }
    }

    private fun stateOf(context: Context, source: AskSource, day: String?, policy: TimePolicy?): RequestState {
        val all = listOfNotNull(record(context)) + groupRecords(context)
        return requestState(all.firstOrNull { it.source == source }, count(context), day, policy, source, pendingElsewhere(all, day, source))
    }

    /** When the shade's note changes next by itself, for the boundary alarm ([noteChangeMs], QA R2-L3: a stored
     * instant, no handler). */
    fun noteChangeMs(context: Context, day: String?, policy: TimePolicy?, nowMs: Long): Long? = try {
        noteChangeMs(state(context, day, policy), policy, nowMs)
    } catch (e: Exception) {
        null
    }

    /**
     * The tap (`TimeAskReceiver`, main thread): with [AskStep.ASK] a new PENDING record (the action goes at once with
     * the refresh), then a sync; else one debug line and nothing - no toast, no sound.
     */
    @Synchronized
    fun ask(context: Context, enrolled: Boolean, windowOpen: Boolean, snap: TimeRulesRuntime.Snapshot): Boolean {
        val budgetToday = snap.budget?.effectiveMinutes != null
        val step = askStep(enrolled, budgetToday, windowOpen, state(context, snap))
        if (step == AskStep.IGNORE) {
            Log.d(LOG_TAG, "A tap on \"Be om mer tid\" ignored")
            return false
        }
        val now = snap.clocks.wallMs
        val day = snap.ledger?.day ?: return false
        val record = TimeRequestRecord(
            id = newTimeRequestId(), askedAtMs = now, day = day, state = TimeRequestPhase.PENDING,
        )
        write(context, record, count(context))
        return true
    }

    /**
     * Design 153 §4.1: the group sheet's tap - with [groupAskStep]'s ASK a new PENDING record for [groupId], replacing
     * that group's old one (answered, or another day's); else one debug line and nothing.
     */
    @Synchronized
    fun askGroup(context: Context, groupId: Long, enrolled: Boolean, windowOpen: Boolean, snap: TimeRulesRuntime.Snapshot): Boolean {
        val group = snap.groups.firstOrNull { it.id == groupId }
        val day = snap.ledger?.day
        val state = groupState(context, groupId, day, snap.policy)
        if (group == null || day == null ||
            groupAskStep(group, snap.lock.locked, windowOpen, enrolled, state) == AskStep.IGNORE
        ) {
            Log.d(LOG_TAG, "A tap on a group's \"Be om mer tid\" ignored")
            return false
        }
        val record = TimeRequestRecord(
            id = newTimeRequestId(), askedAtMs = snap.clocks.wallMs, day = day, state = TimeRequestPhase.PENDING, groupId = groupId,
        )
        writeOf(context, record.source, record, count(context))
        return true
    }

    /** The prefs as the upload's [TimeRequestStore]: every change under this object's lock, one `commit()` each. */
    private fun store(context: Context) = object : TimeRequestStore {
        override fun records(): List<TimeRequestRecord> = listOfNotNull(record(context)) + groupRecords(context)

        override fun update(
            source: AskSource,
            change: (TimeRequestRecord?, TimeRequestCount?) -> Pair<TimeRequestRecord?, TimeRequestCount?>?,
        ): Boolean = synchronized(this@TimeRequests) {
            val (next, count) = change(recordOf(context, source), count(context)) ?: return false
            writeOf(context, source, next, count)
            true
        }

        override fun keepGroups(keep: (List<TimeRequestRecord>) -> List<TimeRequestRecord>): Boolean = synchronized(this@TimeRequests) {
            val now = groupRecords(context)
            val kept = keep(now)
            if (kept.size == now.size) return false
            Log.i(LOG_TAG, "Dropped ${now.size - kept.size} group request(s) of another day or a gone group")
            writeGroups(context, kept, count(context))
            true
        }

        override fun count(): TimeRequestCount? = this@TimeRequests.count(context)
    }

    /**
     * With the sync, after the status report (`performMdmSync`, behind the sync mutex): [uploadRequests] over the
     * stored records - screen time's and each group's (design 153 QA M2). The notice is refreshed once after any change.
     */
    suspend fun upload(context: Context, api: MdmApi) {
        if (record(context)?.state != TimeRequestPhase.PENDING && groupRecords(context).isEmpty()) return
        // Q-3: the policy this sync just fetched - an answer that came while it waited.
        val policy = com.kidslauncher.mdm.server.KidModeEnforcer.timePolicyOf(com.kidslauncher.mdm.server.currentPolicyDecision().policy)
        val day = policy?.let { TimeRulesRuntime.ledger(context, it).day }
        val changed = uploadRequests(store(context), day, policy, log = { Log.i(LOG_TAG, it) }) { body ->
            try {
                val response = api.sendTimeRequest(body)
                response.code() to response.body()?.use { it.string() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(LOG_TAG, "The request for more time didn't get through: ${e.javaClass.simpleName}")
                null to null
            }
        }
        if (changed) changed(context)
    }

    /** The record changed: the notice again, and the boundary alarm for the note's next change (Q-4, QA R2-L3). */
    private fun changed(context: Context) {
        AnchorRefresh.request(context)
        TimeRuleAlarm.schedule(context)
    }
}

/** The anchor's notice refreshed from anywhere (the sync's thread included): posted to the main thread. */
object AnchorRefresh {
    fun request(context: Context) {
        val app = context.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                com.kidslauncher.mdm.server.AnchorNotice.refreshNow(app)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Notice refresh failed: ${e.javaClass.simpleName}")
            }
        }
    }
}
