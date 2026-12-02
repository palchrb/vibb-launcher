package com.kidslauncher.mdm.portal

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/*
 * Design 102 §3.1: what passes between Vibb One's main process and the window's `:portal` process - files in
 * `noBackupFilesDir/portal/` (never in a backup, `allowBackup="false"`), never preferences (multi-process
 * SharedPreferences aren't coherent, Q102-M2):
 * - `state.json`, the snapshot the main process writes before it starts the window ([PortalSnapshot]);
 * - `sessions/<opened_ms>.json`, the window's session ([PortalSessionFile]), written at its start and at its end - "a
 *   window is open" is read from it, so one window at a time holds across a main-process crash (R3-L5);
 * - `revisit.json`, the reopen's records ([RevisitRecord], main process only).
 */

internal val PortalJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** The snapshot for one opening: no code, no approval state (the main process approved before the start). */
@Serializable
data class PortalSnapshot(
    val openedMs: Long,
    /** [PortalKind.wire]. */
    val kind: String,
    /** `system`, `vibb` or `revisit`. */
    val start: String,
    /** `code`, `grant`, `pause` or `none`. */
    val approved: String,
    /** The first URL to load: Android's portal URL, the probe URL (the binderless start) or the recorded page. */
    val url: String,
    /** A reopen keeps to this site alone. */
    val recordedSite: String? = null,
    /** The network's name, when Android gave it. */
    val network: String? = null,
    val userAgent: String? = null,
    val minutes: Int,
    /** The running PIN pause's end (wall ms), `null` without one: the fallback when Vibb One's "close now" is lost. */
    val pauseEndMs: Long? = null,
    /** The filter's lists apply (the phone's filter on, no pause). */
    val filterOn: Boolean,
    /** `classifyDomain`'s inputs: the compiled list's file, this phone plays Spotify. The secure-DNS hosts come from the
     * APK's asset. The parent's allowed domains are already out of the compiled list (the server leaves them out). */
    val blocklistPath: String? = null,
    val spotify: Boolean = false,
    /** The phone's own server as one operator of the https check (R3-L4): a public `https://` address only. */
    val serverCheckUrl: String? = null,
    /** `SystemClock.elapsedRealtime()` at [openedMs]: the one start the window's minutes and the main process's alarm
     * both count from (§6dc's Low 2, code QA L2). */
    val openedElapsed: Long = 0L,
)

/** The window's session, as it goes back (§6.2's session, plus whether it ended). */
@Serializable
data class PortalSessionFile(
    val openedMs: Long,
    val closedMs: Long? = null,
    val network: String? = null,
    val firstHost: String? = null,
    /** The first page's site, for the reopen's record (only a working sign-in's is kept). */
    val firstSite: String? = null,
    /** The first page's URL, for the reopen; never logged, never reported. */
    val firstUrl: String? = null,
    val outcome: String? = null,
    val visited: List<String> = emptyList(),
    val visitedCount: Int = 0,
    val blockedHosts: List<String> = emptyList(),
    val blockedFrames: List<String> = emptyList(),
    val start: String,
    val approved: String,
    val kind: String,
    /** A window opened in a pause runs until the pause's end, not its minutes (code QA M2): until then it is open. */
    val pauseEndMs: Long? = null,
    /** The opening's own minutes (its snapshot's): what both processes count to, whatever the policy says later (§6dc's
     * Low 2, code QA L1). `null` in a file written without it: the policy's. */
    val minutes: Int? = null,
)

/** The files' places. */
object PortalFiles {
    fun dir(noBackup: File): File = File(noBackup, "portal")
    fun snapshot(noBackup: File): File = File(dir(noBackup), "state.json")
    fun sessions(noBackup: File): File = File(dir(noBackup), "sessions")
    fun session(noBackup: File, openedMs: Long): File = File(sessions(noBackup), "$openedMs.json")
    fun revisit(noBackup: File): File = File(dir(noBackup), "revisit.json")

    /** Through a temp file and a rename: a kill mid-write leaves the old file, never a torn one. */
    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    fun readSnapshot(noBackup: File): PortalSnapshot? = runCatching {
        PortalJson.decodeFromString(PortalSnapshot.serializer(), snapshot(noBackup).readText())
    }.getOrNull()

    /** The window takes its opening (§6dc's Low 1): the snapshot, when [portalWindowStarts] says it is this start's, is
     * consumed - deleted, and only the delete that succeeds takes it -, so each opening starts one window, once. A start
     * for another opening (a dead Recents card's) leaves the snapshot to its own window. */
    fun takeSnapshot(noBackup: File, intentOpenedMs: Long, nowMs: Long): PortalSnapshot? {
        val snap = readSnapshot(noBackup) ?: return null
        if (!portalWindowStarts(intentOpenedMs, snap.openedMs, nowMs)) return null
        return snap.takeIf { snapshot(noBackup).delete() }
    }

    fun writeSession(noBackup: File, session: PortalSessionFile) =
        write(session(noBackup, session.openedMs), PortalJson.encodeToString(PortalSessionFile.serializer(), session))

    fun readSessions(noBackup: File): List<PortalSessionFile> =
        (sessions(noBackup).listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).mapNotNull { f ->
            runCatching { PortalJson.decodeFromString(PortalSessionFile.serializer(), f.readText()) }.getOrNull()
        }.sortedBy { it.openedMs }
}

/** A session file still open: not closed, and within its minutes - or a pause window's end - and a minute's grace (a
 * window the system killed without its end leaves an open file; past that it counts as closed, R3-L5). A window opened
 * in a pause has no 10 minutes while the pause lasts (code QA M2): its slot isn't freed for a second window then. */
fun sessionOpen(session: PortalSessionFile, nowMs: Long, minutes: Int): Boolean {
    if (session.closedMs != null || nowMs < session.openedMs) return false
    val until = maxOf(session.openedMs + (session.minutes ?: minutes) * 60_000L, session.pauseEndMs ?: 0L) + 60_000L
    return nowMs <= until
}

/** A snapshot this old opens no window (a restarted activity long after its opening). */
const val SNAPSHOT_FRESH_MS = 60_000L

/**
 * Whether a created window's start is for the snapshot's opening (§6dc's Low 1): the opening its start intent names
 * ([intentOpenedMs], [PortalRuntime.windowIntent]), and the snapshot fresh. A window restored from a dead Recents card
 * carries its own old opening; a recreated one finds the snapshot already taken ([PortalFiles.takeSnapshot]).
 */
fun portalWindowStarts(intentOpenedMs: Long, snapshotOpenedMs: Long, nowMs: Long): Boolean =
    intentOpenedMs == snapshotOpenedMs && nowMs - snapshotOpenedMs in 0..SNAPSHOT_FRESH_MS

/** When an opening's time is up (§6dc's Low 2): a window opened in a pause at the pause's end, else its minutes. */
fun portalDueMs(openedMs: Long, minutes: Int, pauseEndMs: Long?): Long = pauseEndMs ?: (openedMs + minutes * 60_000L)

/** An open session's due time ([portalDueMs]) with its own minutes, else the policy's [minutes]. */
fun sessionDueMs(session: PortalSessionFile, minutes: Int): Long =
    portalDueMs(session.openedMs, session.minutes ?: minutes, session.pauseEndMs)

/** The `closedMs` a window writes with [outcome] at [nowMs]: a `timeout` at its minutes' end, and a pause window's close
 * past its pause at the pause's end - not later, when a frozen window only ran again late (§6dc's Low 2). */
fun portalClosedAt(outcome: String, nowMs: Long, openedMs: Long, minutes: Int, pauseEndMs: Long?): Long = when {
    outcome == "timeout" -> minOf(nowMs, openedMs + minutes * 60_000L)
    outcome == "closed_by_vibb" && pauseEndMs != null -> minOf(nowMs, pauseEndMs)
    else -> nowMs
}

/** How the main process ends an open session whose window can't (§6dc's Low 2). */
data class PortalDue(val closedMs: Long, val outcome: String)

/**
 * The main process's end of an open session at [atMs], or `null` while it may stay open (§6dc's Low 2: Android's app
 * freezer stops a background window's own timer and holds Vibb One's close broadcast): [closeAll] (the PIN lock, Part A
 * off, sent at [atMs]) ends one opened before it `closed_by_vibb` then; a window opened in a pause at the pause's end, or
 * once the pause is off ([pauseOn]); any other at its minutes' end, `timeout` - the session's own minutes, [minutes]
 * (the policy's) only for a file without them. As [portalClose]: no 10 minutes while a pause window's pause lasts.
 */
fun portalDue(session: PortalSessionFile, atMs: Long, minutes: Int, pauseOn: Boolean, closeAll: Boolean): PortalDue? {
    if (session.closedMs != null || session.openedMs > atMs) return null
    val pauseEnd = session.pauseEndMs
    return when {
        closeAll -> PortalDue(atMs, "closed_by_vibb")
        pauseEnd != null -> if (pauseOn && atMs < pauseEnd) null else PortalDue(minOf(atMs, pauseEnd), "closed_by_vibb")
        else -> sessionDueMs(session, minutes).takeIf { atMs >= it }?.let { PortalDue(it, "timeout") }
    }
}
