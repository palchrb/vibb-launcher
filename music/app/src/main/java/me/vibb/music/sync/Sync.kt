package me.vibb.music.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.Serializable
import android.util.Log
import me.vibb.music.BuildConfig
import me.vibb.music.bridge.BridgeSync
import me.vibb.music.data.ItemErrorRow
import me.vibb.music.data.ItemRow
import me.vibb.music.data.ListingRow
import me.vibb.music.data.MusicDao
import me.vibb.music.data.Store
import me.vibb.music.logic.EntryError
import me.vibb.music.logic.favouriteEntriesGone
import me.vibb.music.logic.favouritesToPrune
import me.vibb.music.logic.flipsToDelete
import me.vibb.music.logic.ItemError
import me.vibb.music.logic.Listed
import me.vibb.music.logic.NewsItem
import me.vibb.music.logic.addItemError
import me.vibb.music.logic.downloadWaiting
import me.vibb.music.logic.extrasFloor
import me.vibb.music.logic.stopRunningDownload
import me.vibb.music.logic.wifiSyncWanted
import me.vibb.music.logic.storageLimitBytes
import me.vibb.music.logic.listedOf
import me.vibb.music.logic.newsApplied
import me.vibb.music.logic.repickWanted
import me.vibb.music.logic.SpotifyOutcome
import me.vibb.music.logic.reportOnNudge
import me.vibb.music.logic.reportWaiting
import me.vibb.music.logic.reportedRooms
import me.vibb.music.logic.stateReport
import me.vibb.music.media.MediaCache
import me.vibb.music.model.Entry
import me.vibb.music.model.JSON
import me.vibb.music.model.Library
import me.vibb.music.model.Listing
import me.vibb.music.model.ListingParser
import me.vibb.music.model.Source
import me.vibb.music.playback.PlayerHub
import me.vibb.music.sonos.SonosFiles
import me.vibb.music.sonos.SpeakerCache
import me.vibb.music.storytel.StorytelAccount
import java.io.File
import java.util.concurrent.TimeUnit

/*
 * The sync (design 21 §4.5 as changed by 21b §6): bridge (step 3; step 2's debug feed has already
 * written the library and listings) -> listings into Room, NY -> prune, the played extras' eviction and
 * the orphan sweep (design 30 §1.8; streams settled before it all, `CacheThrough.catchUp`) -> downloads -> the Nytt
 * notification -> the report. Unique WorkManager work: on the nudge (15 s settle, as vibb's
 * `SYNC_SETTLE_S`), at start, and a 6 h backstop. It never fetches a listing from a source.
 * Design 29: the known keys before the listings, the news after them, and one run at a time.
 */
object Sync {
    private const val WORK = "music-sync"
    private const val BACKSTOP = "music-backstop"
    private const val SETTLE_S = 15L

    /** Below this much free space the report says downloads wait for storage (WorkManager's own
     * storage-not-low constraint holds them back). */
    private const val LOW_STORAGE_BYTES = 500L * 1024 * 1024

    /**
     * The bridge's nudge: sync after the settle. A nudge never cancels a running sync - it gets
     * one more after it (qa-21-step3-code L6) - and one waiting already covers a burst. Off the main
     * thread (it asks WorkManager what runs).
     */
    fun nudge(context: Context, settleS: Long = SETTLE_S) {
        val app = context.applicationContext
        nudger.execute {
            val states = runCatching { WorkManager.getInstance(app).getWorkInfosForUniqueWork(WORK).get() }.getOrDefault(emptyList()).map { it.state }
            val policy = when {
                states.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED } -> ExistingWorkPolicy.KEEP
                states.any { it == WorkInfo.State.RUNNING } -> ExistingWorkPolicy.APPEND_OR_REPLACE
                else -> ExistingWorkPolicy.REPLACE
            }
            enqueue(app, settleS, policy)
        }
    }

    private val nudger = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** At process start: once, if no sync is pending. */
    fun atStart(context: Context) {
        enqueue(context, 0, ExistingWorkPolicy.KEEP)
        val backstop = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(BACKSTOP, ExistingPeriodicWorkPolicy.KEEP, backstop)
    }

    private fun enqueue(context: Context, delayS: Long, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setInitialDelay(delayS, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, request)
    }

    /**
     * One sync at a time (design 29 §1.6, QA M3): `music-sync` (the nudge, the start) and
     * `music-backstop` are different unique works running the same [SyncWorker], so WorkManager can
     * run both at once in the app's one process.
     */
    private val runLock = Mutex()

    /**
     * The streams played since the last sync are settled first, outside [runLock] (design 30 §1.5, H1:
     * a settle never waits, but nothing that could keeps the next sync behind it).
     */
    suspend fun run(context: Context) = withContext(Dispatchers.IO) {
        CacheThrough.catchUp(context)
        runLock.withLock { runLocked(context) }
    }

    private suspend fun runLocked(context: Context) {
        // The bridge first (21 §4.5 as 21b §6 has it): what the launcher holds lands in the inbox.
        try {
            BridgeSync.pull(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Sync", "The bridge part failed", e)
        }
        val store = Store.get(context)
        // The pictures the launcher passed over since the last send (qa-art-asap-code L6).
        ArtSkips.note(store.coverHashes())
        val dao = store.db
        val lib = store.reloadLibrary()
        val entryErrors = readEntryErrors(store).toMutableList()

        if (lib != null) {
            // Design 29 phase A, before any listing is applied: the known keys and the baseline, and
            // an id that now carries another key (a restore, a new server) reset like a removed entry.
            val reset = dao.newsBeforeTx(lib.keyById)
            if (reset.isNotEmpty()) {
                Log.i("Sync", "Entry ids that now carry another key, reset: ${reset.sorted()}")
                entryErrors.removeAll { it.entry in reset }
            }
            // Listings received from the bridge (step 2: the debug feed). A file read is deleted after
            // phase B, so a crash in between applies it again (the seen rows make that a no-op), and
            // only while it still holds what was read (the debug feed writes from a receiver).
            val read = mutableListOf<Pair<File, String>>()
            val appliedIds = mutableListOf<Long>()
            for (file in store.inboxDir.listFiles().orEmpty()) {
                val id = file.name.removeSuffix(".json").toLongOrNull()
                val entry = id?.let { lib.entry(it) }
                if (entry == null || entry.source == Source.OWN) {
                    file.delete()
                    continue
                }
                val text = runCatching { file.readText() }.getOrNull()
                val listing = text?.let { runCatching { ListingParser.parse(it) }.getOrNull() }
                entryErrors.removeAll { it.entry == entry.id }
                if (listing == null || listing.entryId != entry.id) {
                    entryErrors += EntryError(entry.id, "bad_listing")
                } else {
                    applyListing(store, entry, listing)
                    appliedIds += entry.id
                }
                if (text != null) read += file to text else file.delete()
            }
            // Design 29 phase B: NY and Nytt for this run's listings and every own entry ("Nytt spor"),
            // a new entry's one item and the re-pick, in one transaction.
            val current = newsListed(lib, store)
            val applied = newsApplied(appliedIds, lib.entries, current)
            dao.newsAfterTx(applied, current, System.currentTimeMillis())
            for ((file, text) in read) if (runCatching { file.readText() }.getOrNull() == text) file.delete()
            // Entries the library no longer names at all take their listing, NY state and errors
            // with them; one it names but can't read keeps everything (qa-21-step2-code H1).
            // Positions and bookmarks are never deleted (vibb keeps its state files; the rows are
            // tiny), and neither are design 29's known keys (grow-only).
            val ids = lib.entryIds
            dao.listings().filter { it.entryId !in ids }.forEach { dao.deleteItems(it.entryId); dao.deleteListing(it.entryId) }
            dao.seenEntries().filter { it !in ids }.forEach { dao.deleteSeen(it) }
            dao.pruneNews(ids)
            // Design 39 §3.1: the kid's order flips - a stale one (the parent changed the direction since) and,
            // when every entry named was read, a gone entry's.
            val flips = dao.allFlips().associate { it.entryKey to it.parentNewestFirst }
            flipsToDelete(flips, lib.entries, lib.entries.map { it.id }.toSet() == ids).forEach { dao.deleteFlip(it) }
            // Design 50 §1.5: own files' hearts follow the parsed library's files; a gone entry's go when every entry
            // named was read (as the flips)
            for (e in lib.entries.filter { it.source == Source.OWN }) pruneFavourites(dao, e.key, lib.filesOf(e.id).map { it.key }.toSet())
            val hearts = dao.allFavourites().groupBy { it.entryKey }.mapValues { (_, fs) -> fs.map { it.itemKey }.toSet() }
            for (key in favouriteEntriesGone(hearts, lib.entries, lib.entries.map { it.id }.toSet() == ids)) {
                dao.deleteFavourites(key, hearts[key].orEmpty().toList())
            }
            dao.itemErrors().map { it.entryId }.distinct().filter { it !in ids }.forEach { dao.deleteItemErrors(it) }
            entryErrors.removeAll { it.entry !in ids }
            // Own files' copies of files the library no longer names (a `missing` one is still named, QA #3).
            store.ownCopies().filter { it !in lib.fileIds }.forEach { store.deleteOwnCopy(it) }
        }
        writeEntryErrors(store, entryErrors)
        // Covers and episode pictures (design 27 §2.3, vibb `prune_cache`): only on a parsed library,
        // after the listings are applied; a kept episode's picture stays as long as its audio.
        val want = ArtWants.compute(context)
        if (lib != null) store.pruneCovers(lib.covers, want.keep)

        // Keep/prune (only on parsed listings), never what the player holds (design 30 §1.6); the bytes no row
        // owns; then the played extras over the parent's limit or under the free floor (§1.8) - after the sweep,
        // so orphans about to go never cost an extra (qa-30-s3b-code L2); then the downloads.
        // Design 117 §8, §7 first: a plain Storytel copy from before goes, then the sealed books' check - a book whose key
        // is lost goes too; the plan below wants both again, sealed. Counts only in the log.
        val plain = CacheThrough.dropPlainStorytel(context)
        val lost = CacheThrough.dropLostBooks(context)
        if (plain + lost > 0) Log.i("Sync", "Sealed books: dropped $plain plain, $lost lost")
        val plan = downloadPlan(store.snapshot(), dao.downloads(), System.currentTimeMillis(), PlayerHub.heldLocal)
        CacheThrough.remove(context, plan.prune)
        CacheThrough.sweepOrphans(context)
        CacheThrough.evict(context, plan, storageLimitBytes(store.storageLimitGb), extrasFloor(plan.wantsStorytel, StorytelAccount.get(context).state() == "ok"))
        // A running job may not go on where the downloads switch now forbids it (qa-30-s3a-code L1).
        val downloadMobileData = store.downloadMobileData
        val stop = stopRunningDownload(netCaps(context), downloadMobileData)
        if (plan.wanted.isNotEmpty()) {
            Downloads.enqueue(context, downloadMobileData, stopRunning = stop)
        } else {
            plan.nextRetryAt?.let { Downloads.enqueue(context, downloadMobileData, (it - System.currentTimeMillis()).coerceAtLeast(0), stopRunning = stop) }
        }
        NewNotifier.update(context, store.snapshot())
        writeReport(context)
        try {
            BridgeSync.wantArt(context, want)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Sync", "The want set didn't reach the launcher", e)
        }
        // On a metered network the pictures of every ticked entry wait for Wi-Fi (the user, 2026-10-19: "alle bilder
        // lastes ned ASAP så lenge den er på wifi"): a sync then, so the launcher hears the whole set at once.
        if (netCaps(context)?.notMetered != true && wifiSyncWanted(want, ArtWants.compute(context, onWifi = true))) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WIFI_ART, ExistingWorkPolicy.KEEP, request)
        }
    }

    /** The sync that runs when the phone reaches an unmetered network with pictures waiting for it. */
    private const val WIFI_ART = "music-wifi-art"

    /** Apply one listing: items replaced, errors against another version dropped (NY is phase B's).
     * A failed item whose url changed is retried at once by the plan (`mayRetry`). */
    private suspend fun applyListing(store: Store, entry: Entry, listing: Listing) {
        val dao = store.db
        dao.replaceListing(
            ListingRow(entry.id, listing.version),
            listing.items.mapIndexed { i, it -> ItemRow(entry.id, it.key, i, it.title, it.url, it.hls, it.durationMs, it.art) },
        )
        dao.deleteStaleItemErrors(entry.id, listing.version)
        // design 50 §1.5: a heart goes only when a parsed listing no longer names its item
        pruneFavourites(dao, entry.key, listing.items.map { it.key }.toSet())
    }

    /** The hearts of [entryKey] that [listedKeys] (a parsed listing, or the parsed library's own files) no longer names. */
    private suspend fun pruneFavourites(dao: MusicDao, entryKey: String, listedKeys: Set<String>) {
        val favourites = mapOf(entryKey to dao.allFavourites().filter { it.entryKey == entryKey }.map { it.itemKey }.toSet())
        val gone = favouritesToPrune(favourites, entryKey, listedKeys)
        if (gone.isNotEmpty()) dao.deleteFavourites(entryKey, gone)
    }

    /**
     * Every library entry with a parsed listing, and every own entry, as the news rules see it
     * (design 29 §4): its items oldest first, what may be news (only items that can play: a url, or
     * a Storytel book though listed without one, design 26b §3.4), and what can't play (a `no_audio`
     * book, a `missing` own file without a copy).
     */
    private suspend fun newsListed(lib: Library, store: Store): Map<Long, Listed> {
        val snap = store.snapshot()
        val errors = store.db.itemErrors().groupBy { it.entryId }.mapValues { (_, es) -> es.associate { it.itemKey to it.error } }
        return lib.entries.filter { it.source == Source.OWN || it.id in snap.listingVersions }.associate { e ->
            val missing = if (e.source == Source.OWN) lib.filesOf(e.id).filter { it.missing }.map { it.key }.toSet() else emptySet()
            e.id to listedOf(e, snap.listed[e.id].orEmpty(), snap.onPhone[e.id].orEmpty(), missing, errors[e.id].orEmpty())
        }
    }

    @Serializable
    private data class EntryErrorJson(val entry: Long, val error: String)

    private fun readEntryErrors(store: Store): List<EntryError> = runCatching {
        JSON.decodeFromString(ListSerializer(EntryErrorJson.serializer()), store.entryErrorsFile.readText()).map { EntryError(it.entry, it.error) }
    }.getOrDefault(emptyList())

    private fun writeEntryErrors(store: Store, errors: List<EntryError>) {
        val text = JSON.encodeToString(ListSerializer(EntryErrorJson.serializer()), errors.map { EntryErrorJson(it.entry, it.error) })
        Store.writeAtomic(store.entryErrorsFile, text.toByteArray())
    }

    /** The report for step 3's `reportState` (21 §1.3, 21b §4.3), kept in filesDir/music/report.json. */
    suspend fun writeReport(context: Context) = withContext(Dispatchers.IO) {
        val store = Store.get(context)
        val snap = store.snapshot()
        val plan = downloadPlan(snap, store.db.downloads(), System.currentTimeMillis(), PlayerHub.heldLocal)
        val storageLow = store.ownDir.parentFile!!.usableSpace < LOW_STORAGE_BYTES
        val waiting = downloadWaiting(netCaps(context), store.downloadMobileData, storageLow)
        // The phone's Storytel session: none (off), refused (the server's cooldown) or ok (design 58 §5.2).
        val (storytel, storytelUntil) = StorytelAccount.get(context).stateUntil()
        // design 158 D17: the tiles and the queue read it from here (the UI never opens the managed config itself)
        store.recordStorytelState(storytel, storytelUntil)
        val storytelEntries = snap.library?.entries.orEmpty().filter { it.source == Source.STORYTEL }.map { it.id }.toSet()
        val states = reportWaiting(plan.states, storytelEntries, waiting, storytel, Downloads.freeBytes(context))
        val errors = store.db.itemErrors().map { ItemError(it.entryId, it.version, it.itemKey, it.error) }
        // Own files and the cover files (episode pictures included, design 27 §2.3).
        val ownBytes = store.ownDir.listFiles().orEmpty().sumOf { it.length() } + store.coversDir.listFiles().orEmpty().sumOf { it.length() }
        // The audio cache: what the parent's storage limit counts, and the played extras in it now - from
        // this plan, so the sync and the download job both send the true value (design 30 §1.10, L1).
        val audioBytes = MediaCache.totalBytes(context)
        val extraBytes = CacheThrough.extraBytes(context, plan)
        val report = stateReport(
            BuildConfig.VERSION_CODE.toLong(),
            snap.library?.version,
            audioBytes + ownBytes,
            audioBytes,
            extraBytes,
            readEntryErrors(store),
            errors,
            states,
            storytel,
            // the home's rooms the speaker cache knows, for the parent's room scope (design 26a §5.5; P-L2)
            reportedRooms(SpeakerCache.reportable(SpeakerCache(SonosFiles.cache(context)).load(), snap.library?.sonosRooms, System.currentTimeMillis() / 1000.0)),
            // the phone's last Spotify outcome, from the file the renderer's word is kept in (design 26c §4.4, QA L8)
            spotify = SpotifyOutcome.reported(runCatching { store.spotifyStateFile.readText() }.getOrNull()),
        )
        val text = report.toString()
        reportLock.withLock { Store.writeAtomic(store.reportFile, text.toByteArray()) }
        // To the launcher, for the status report (21 §2 `reportState`).
        try {
            BridgeSync.push(context, text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Sync", "The report didn't reach the launcher", e)
        }
    }

    /** The sync and the download job both write the report. */
    private val reportLock = Mutex()

    /**
     * The launcher's nudge, in its receiver: the report at once when the launcher asked for it ([asked]) or the last
     * one is old ([reportOnNudge]), so a launcher asking an idle app gets its answer while the receiver runs - the
     * nudge's sync may wait for app standby. One at a time (code QA L4): a nudge landing while one is written skips.
     */
    suspend fun answerNudge(context: Context, asked: Boolean) = withContext(Dispatchers.IO) {
        if (!nudgeReporting.compareAndSet(false, true)) return@withContext
        try {
            val at = Store.get(context).reportFile.lastModified().takeIf { it > 0 }
            if (reportOnNudge(asked, at, System.currentTimeMillis())) writeReport(context)
        } finally {
            nudgeReporting.set(false)
        }
    }

    private val nudgeReporting = java.util.concurrent.atomic.AtomicBoolean(false)
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        Sync.run(applicationContext)
        return Result.success()
    }
}

/** `item_errors` in Room: the latest failure of a download or stream of a listed url, or a Spotify track the account
 * can't play (`unplayable`, design 26c §4.4), per item. */
object ItemErrors {
    suspend fun record(context: Context, entryId: Long, itemKey: String, code: String) {
        val dao = Store.get(context).db
        val version = dao.listings().firstOrNull { it.entryId == entryId }?.version ?: return
        val log = dao.itemErrors().map { ItemError(it.entryId, it.version, it.itemKey, it.error) }
        val next = addItemError(log, ItemError(entryId, version, itemKey, code))
        val keep = next.map { it.entry to it.item }.toSet()
        log.filter { (it.entry to it.item) !in keep }.forEach { dao.deleteItemError(it.entry, it.item) }
        dao.upsertItemError(ItemErrorRow(entryId, itemKey, version, code, System.currentTimeMillis()))
        // A new entry's item that can't play: its re-pick runs at a sync, so one is asked for now (design 29 §1.1).
        if (repickWanted(dao.news().map { NewsItem(it.entryId, it.key, it.seq) }, entryId, itemKey, code)) Sync.nudge(context)
    }
}
