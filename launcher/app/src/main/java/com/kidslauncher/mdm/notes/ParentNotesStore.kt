package com.kidslauncher.mdm.notes

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.CachedPolicy
import com.kidslauncher.mdm.server.DeviceCredentials
import com.kidslauncher.mdm.server.cachedPolicy
import com.kidslauncher.mdm.server.createMdmApi
import com.kidslauncher.mdm.server.dto.ParentNoteTickPost
import com.kidslauncher.mdm.server.dto.ParentNoteTicksAnswer
import com.kidslauncher.mdm.server.dto.ParentNoteTicksBody
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

/**
 * Design 162 §4.2: the Android side of the parents' notes. The notes are the cached policy's `parent_notes` and nothing
 * else (D21: no copy to keep in step); the kid's ticks live in `parent_note_ticks.json` (credential-protected, an
 * [AtomicFile]), loaded once CE storage is readable ([load], `Application.initRest`), held in memory, written and sent
 * on one IO thread. A tick or untick is written first, then posted 2 s after the last change (D10), and again after
 * every sync's status report while any is unsent ([sendPending]). [now] is the one wall-clock read of the notes (D22):
 * the glance and Kalender ask the store, never the clock. Listeners (the glance panel, Kalender) are told on the main
 * thread of every change: a policy, a tick, the load.
 */
object ParentNotesStore {
    private const val LOG_TAG = "ParentNotes"
    private const val FILE = "parent_note_ticks.json"
    private const val SEND_AFTER_MS = 2_000L
    private const val CALL_TIMEOUT_MS = 15_000L

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "parent-notes").apply { isDaemon = true } }
    private val listeners = LinkedHashSet<() -> Unit>()
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    /** The ticks in memory; `null` until [load] has read the file (nothing writes before, and the sender waits). */
    @Volatile
    private var ticks: NoteTicks? = null

    /** The notes read from the policy element they came from (one parse per cached policy). */
    @Volatile
    private var parsed: Pair<JsonElement?, List<ParentNote>>? = null

    private val sendSoon = Runnable { io.execute { sendNow() } }

    /** D22: the notes' wall-clock read - the kid's day is the wall-clock day. A debug build's clock may be moved for the
     * 06:00 edge (§13; [NotesDebugClock], nothing in a release). */
    fun now(): Long = System.currentTimeMillis() + NotesDebugClock.offsetMs()

    /** D21: once CE storage is readable (`Application.initRest`): the ticks file, off the main thread; listeners told. */
    fun load(context: Context) {
        appContext = context.applicationContext
        io.execute {
            val read = readFile(context.applicationContext)
            synchronized(lock) { if (ticks == null) ticks = read }
            changed()
            if (read.ticks.any { !it.sent }) main.postDelayed(sendSoon, SEND_AFTER_MS)
        }
    }

    /** The notes of the cached policy (D8); none without a usable one. */
    fun notes(): List<ParentNote> = policyNotes().orEmpty()

    /** The notes of a usable cached policy; `null` when the cache isn't one ([CachedPolicy.Ok]) or doesn't read - then
     * no tick is pruned as a gone note's (code QA L3). */
    private fun policyNotes(): List<ParentNote>? = try {
        (cachedPolicy() as? CachedPolicy.Ok)?.policy?.let { policy ->
            val element = policy.parentNotes
            parsed?.takeIf { it.first === element }?.second ?: parentNotesPolicy(element).also { parsed = element to it }
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "The notes didn't read: ${e.javaClass.simpleName}")
        null
    }

    /** D19: the phone has any note (Kalender's Home tile stays while it does). */
    fun hasNotes(): Boolean = notes().isNotEmpty()

    /** Today's notes inside the window with their states (D6), `null` otherwise or before the ticks are loaded. */
    fun today(): NotesDay? {
        val held = ticks ?: return null
        return notesNow(notes(), held, Instant.ofEpochMilli(now()).atZone(ZoneId.systemDefault()))
    }

    /** D22: the next 06:00 or midnight (epoch ms, the store's clock). */
    fun nextBoundary(): Long = nextNotesBoundary(now(), ZoneId.systemDefault())

    /** The kid's tick or untick in Kalender (main thread): in memory at once, then written and sent (D9, D10). */
    fun tick(note: Long, day: LocalDate, ticked: Boolean) {
        val context = appContext ?: return
        synchronized(lock) {
            val held = ticks ?: return
            ticks = noteTick(held, note, day, ticked, now())
        }
        io.execute { writeFile(context) }
        changed()
        main.removeCallbacks(sendSoon)
        main.postDelayed(sendSoon, SEND_AFTER_MS)
    }

    /** A sync accepted a policy (`MdmSyncWorker`, D8): an open glance or Kalender draws the new notes. */
    fun policyChanged() {
        changed()
    }

    /** After every sync's status report (D10): the unsent ticks posted, the sent ones of gone notes pruned - queued on
     * the store's own thread, so the sync (and its mutex) never waits on the post (code QA L1). Never throws. */
    fun sendPending(context: Context) {
        appContext = context.applicationContext
        io.execute { sendNow() }
    }

    /** A new enrolment (`Enrollment.kt`): the old one's ticks go - on the store's thread, after a load or a write
     * already queued there (code QA L5). */
    fun clear(context: Context) {
        val app = context.applicationContext
        main.removeCallbacks(sendSoon)
        io.execute {
            synchronized(lock) { ticks = NoteTicks() }
            file(app).delete()
            changed()
        }
    }

    fun addListener(listener: () -> Unit) = main.post { listeners += listener }

    fun removeListener(listener: () -> Unit) = main.post { listeners -= listener }

    private fun changed() = main.post {
        for (l in listeners.toList()) {
            try {
                l()
            } catch (e: Exception) {
                Log.w(LOG_TAG, "A notes listener failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** On [io]: prune, then post the unsent ticks (at most 20) and apply the answer (D10). One send at a time. */
    private fun sendNow() {
        val context = appContext ?: return
        val today = Instant.ofEpochMilli(now()).atZone(ZoneId.systemDefault()).toLocalDate()
        var pruned = false
        val held = synchronized(lock) {
            val current = ticks ?: return
            notesPrune(current, policyNotes(), today).also {
                if (it != current) {
                    ticks = it
                    pruned = true
                }
            }
        }
        val batch = notesToSend(held)
        if (batch.isEmpty()) {
            // Code QA L4: the file is written only when the prune changed it.
            if (pruned) writeFile(context)
            return
        }
        val answer = post(context, batch)
        synchronized(lock) {
            val current = ticks ?: return
            ticks = noteSendPlan(current, batch, answer)
        }
        if (answer == NoteSendAnswer.Refused) Log.w(LOG_TAG, "The server refused ${batch.size} ticks whole; dropped")
        else Log.i(LOG_TAG, "Ticks posted: ${batch.size} -> ${answer.javaClass.simpleName}")
        writeFile(context)
        // A refused batch is dropped too (code QA L2): the boxes redraw unticked at once.
        if (answer != NoteSendAnswer.NoAnswer) changed()
    }

    private fun post(context: Context, batch: List<NoteTick>): NoteSendAnswer = try {
        val url = LauncherPreferences.mdm().serverUrl()
        val credential = DeviceCredentials.current(context)
        if (url.isNullOrBlank() || credential == null) {
            NoteSendAnswer.NoAnswer
        } else {
            val body = ParentNoteTicksBody(batch.map { ParentNoteTickPost(it.note, it.day, it.ticked, it.atMs) })
            val response = runBlocking { createMdmApi(url, credential, callTimeoutMs = CALL_TIMEOUT_MS).postParentNoteTicks(body) }
            val answer: ParentNoteTicksAnswer? = response.body()
            response.errorBody()?.close()
            when {
                response.isSuccessful && answer != null && answer.ticks.size == batch.size ->
                    NoteSendAnswer.Answered(answer.ticks.map { it.stored to it.reason })
                response.code() == 400 || response.code() == 413 -> NoteSendAnswer.Refused
                else -> NoteSendAnswer.NoAnswer
            }
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "The ticks' post failed: ${e.javaClass.simpleName}")
        NoteSendAnswer.NoAnswer
    }

    private fun file(context: Context) = AtomicFile(File(context.applicationContext.noBackupFilesDir, FILE))

    private fun readFile(context: Context): NoteTicks {
        val f = file(context)
        if (!f.baseFile.exists()) return NoteTicks()
        return try {
            json.decodeFromString(NoteTicks.serializer(), f.readFully().decodeToString())
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The ticks didn't read: ${e.javaClass.simpleName}")
            NoteTicks()
        }
    }

    /** On [io]: the ticks in memory now, written whole (so the last write is always the newest state). */
    private fun writeFile(context: Context) {
        val content = ticks ?: return
        val f = file(context)
        val out = try {
            f.startWrite()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The ticks weren't written: ${e.javaClass.simpleName}")
            return
        }
        try {
            out.write(json.encodeToString(NoteTicks.serializer(), content).toByteArray(Charsets.UTF_8))
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            Log.w(LOG_TAG, "The ticks weren't written: ${e.javaClass.simpleName}")
        }
    }

}
