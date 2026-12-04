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
    /** Design 156 D5: the kid's login ask (never encoded when false, so `record_v1` and the group records are as
     * before); read first. */
    val login: Boolean = false,
) {
    /** Whose request this is. */
    val source: AskSource get() = if (login) AskSource.Login else groupId?.let { AskSource.Group(it) } ?: AskSource.Screen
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
 * in the accepted count, that the day's three must still count. Design 156 (rev 3): only the records of [source]'s own
 * cap - a login ask has its own three, so it never counts toward screen time's and the groups', nor the reverse. */
fun pendingElsewhere(records: List<TimeRequestRecord>, day: String?, source: AskSource): Int =
    records.count {
        it.day == day && it.state == TimeRequestPhase.PENDING && it.source != source &&
            (it.source == AskSource.Login) == (source == AskSource.Login)
    }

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
fun uploadStep(
    record: TimeRequestRecord?,
    count: TimeRequestCount?,
    day: String?,
    policy: TimePolicy?,
    loginOpen: Boolean = true,
): UploadStep {
    if (record == null || record.state != TimeRequestPhase.PENDING) return UploadStep.NONE
    val group = record.groupId
    if (group != null && policy != null && policy.groups.none { it.id == group }) return UploadStep.DROP
    // Design 156 D5/D14: a login ask while the role is off, has no sites or the parent's asks are off - dropped unsent.
    if (record.login && !loginOpen) return UploadStep.DROP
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
    /** Screen time's record, the groups' and (design 156) the login ask's. */
    fun records(): List<TimeRequestRecord>

    /** [source]'s day count: the login ask's own (design 156 rev 3), else the one screen time and the groups share. */
    fun count(source: AskSource): TimeRequestCount?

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
    loginOpen: Boolean = true,
    send: suspend (TimeRequestBody) -> Pair<Int?, String?>,
): Boolean {
    if (policy == null) return false
    var changed = store.keepGroups { prunedGroupRecords(it, day, policy) }
    for (record in store.records().filter { it.state == TimeRequestPhase.PENDING }) {
        val verdict = when (uploadStep(record, store.count(record.source), day, policy, loginOpen)) {
            UploadStep.NONE -> continue
            // Another day's, or its group gone: nothing sent.
            UploadStep.DROP -> TimeRequestVerdict.DROPPED
            // Code QA L1: the server took it - the day's count follows, so a fourth tap isn't offered.
            UploadStep.COUNT -> TimeRequestVerdict.ACCEPTED
            UploadStep.SEND -> {
                val (code, body) = send(TimeRequestBody(record.id, record.askedAtMs, record.groupId, record.login))
                val what = when {
                    record.login -> "Login ask"
                    record.groupId != null -> "Request for more time (app group)"
                    else -> "Request for more time"
                }
                timeRequestAnswer(code, body).also { log("$what: $it${code?.let { c -> " (HTTP $c)" } ?: ""}") }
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

/** Design 156 D5: the login ask's one record, and (rev 3) its own day count. */
private const val LOGIN_RECORD_KEY = "login_record_v1"
private const val LOGIN_COUNT_KEY = "login_count_v1"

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

    /** Design 156: the login ask's record. */
    @Synchronized
    fun loginRecord(context: Context): TimeRequestRecord? =
        read(prefs(context), LOGIN_RECORD_KEY) { ServerJson.decodeFromString(TimeRequestRecord.serializer(), it) }

    /** Design 156 rev 3: the login asks' own day count. */
    @Synchronized
    fun loginCount(context: Context): TimeRequestCount? =
        read(prefs(context), LOGIN_COUNT_KEY) { ServerJson.decodeFromString(TimeRequestCount.serializer(), it) }

    /** Design 156: the login record and its count, in one `commit()`. */
    @Synchronized
    private fun writeLogin(context: Context, record: TimeRequestRecord?, count: TimeRequestCount?) {
        val edit = prefs(context).edit()
        if (record == null) edit.remove(LOGIN_RECORD_KEY) else edit.putString(LOGIN_RECORD_KEY, ServerJson.encodeToString(TimeRequestRecord.serializer(), record))
        if (count == null) edit.remove(LOGIN_COUNT_KEY) else edit.putString(LOGIN_COUNT_KEY, ServerJson.encodeToString(TimeRequestCount.serializer(), count))
        if (!edit.commit()) Log.w(LOG_TAG, "Couldn't save the login ask")
    }

    /** Every stored record: screen time's, the groups', the login ask's. */
    @Synchronized
    private fun allRecords(context: Context): List<TimeRequestRecord> =
        listOfNotNull(record(context)) + groupRecords(context) + listOfNotNull(loginRecord(context))

    /** [source]'s day count: the login ask's own, else the shared one. */
    @Synchronized
    private fun countOf(context: Context, source: AskSource): TimeRequestCount? =
        if (source == AskSource.Login) loginCount(context) else count(context)

    /** [source]'s stored record: screen time's, its group's entry, or the login ask's. */
    @Synchronized
    private fun recordOf(context: Context, source: AskSource): TimeRequestRecord? = when (source) {
        AskSource.Screen -> record(context)
        is AskSource.Group -> groupRecords(context).firstOrNull { it.groupId == source.id }
        AskSource.Login -> loginRecord(context)
    }

    /** [source]'s record replaced by [record] (`null`: removed), with its count. */
    @Synchronized
    private fun writeOf(context: Context, source: AskSource, record: TimeRequestRecord?, count: TimeRequestCount?) {
        when (source) {
            AskSource.Screen -> write(context, record, count)
            is AskSource.Group -> writeGroups(context, groupRecords(context).filter { it.groupId != source.id } + listOfNotNull(record), count)
            AskSource.Login -> writeLogin(context, record, count)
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

    /** Design 156: the login ask's state on the ledger's [day] with [policy] (its own three a day). */
    fun loginState(context: Context, day: String?, policy: TimePolicy?): RequestState =
        stateOf(context, AskSource.Login, day, policy)

    private fun stateOf(context: Context, source: AskSource, day: String?, policy: TimePolicy?): RequestState {
        val all = allRecords(context)
        return requestState(all.firstOrNull { it.source == source }, countOf(context, source), day, policy, source, pendingElsewhere(all, day, source))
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

    /**
     * Design 156 §3: the Kid Settings card's tap - with [loginAskStep]'s ASK (the [offered] of D6, read fresh by the
     * caller) a new PENDING login record, replacing an answered one or another day's; else one debug line and nothing.
     */
    @Synchronized
    fun askLogin(context: Context, offered: Boolean, day: String?, nowMs: Long, policy: TimePolicy?): Boolean {
        val state = loginState(context, day, policy)
        if (day == null || com.kidslauncher.mdm.logins.loginAskStep(offered, state) == AskStep.IGNORE) {
            Log.d(LOG_TAG, "A tap on \"Be om innlogging\" ignored")
            return false
        }
        val record = TimeRequestRecord(
            id = newTimeRequestId(), askedAtMs = nowMs, day = day, state = TimeRequestPhase.PENDING, login = true,
        )
        writeLogin(context, record, loginCount(context))
        changed(context)
        return true
    }

    /** The prefs as the upload's [TimeRequestStore]: every change under this object's lock, one `commit()` each. */
    private fun store(context: Context) = object : TimeRequestStore {
        override fun records(): List<TimeRequestRecord> = allRecords(context)

        override fun update(
            source: AskSource,
            change: (TimeRequestRecord?, TimeRequestCount?) -> Pair<TimeRequestRecord?, TimeRequestCount?>?,
        ): Boolean = synchronized(this@TimeRequests) {
            val (next, count) = change(recordOf(context, source), countOf(context, source)) ?: return false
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

        override fun count(source: AskSource): TimeRequestCount? = countOf(context, source)
    }

    /**
     * With the sync, after the status report (`performMdmSync`, behind the sync mutex): [uploadRequests] over the
     * stored records - screen time's, each group's (design 153 QA M2) and the login ask's (design 156 D5: the early
     * return is "no PENDING record of any source"). The notice is refreshed once after any change.
     */
    suspend fun upload(context: Context, api: MdmApi) {
        if (record(context)?.state != TimeRequestPhase.PENDING && groupRecords(context).isEmpty() &&
            loginRecord(context)?.state != TimeRequestPhase.PENDING
        ) {
            return
        }
        // Q-3: the policy this sync just fetched - an answer that came while it waited.
        val full = com.kidslauncher.mdm.server.currentPolicyDecision().policy
        val policy = com.kidslauncher.mdm.server.KidModeEnforcer.timePolicyOf(full)
        val day = policy?.let { TimeRulesRuntime.ledger(context, it).day }
        // Design 156 D14: a login ask goes only while the parent's policy still takes one.
        val loginOpen = com.kidslauncher.mdm.logins.loginAsksOpen(full?.loginBrowser, full?.allowlist)
        val changed = uploadRequests(store(context), day, policy, log = { Log.i(LOG_TAG, it) }, loginOpen = loginOpen) { body ->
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
        // Design 156 §3: the Kid Settings login card follows its record.
        com.kidslauncher.mdm.logins.LoginAskEvents.changed()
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
