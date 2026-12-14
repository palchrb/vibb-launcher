package me.vibb.music.media

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.vibb.music.bridge.Bridge
import me.vibb.music.data.Store
import me.vibb.music.logic.storytelStateOf
import me.vibb.music.logic.STORYTEL_ACCOUNT
import me.vibb.music.logic.STORYTEL_LOGIN
import me.vibb.music.logic.mintItemError
import me.vibb.music.storytel.Mint
import me.vibb.music.storytel.StorytelAccount
import java.io.IOException
import java.io.InterruptedIOException

/*
 * Storytel on the phone's player (design 158 D19-D22, ours): the copy first, else a stream. A book's sealed copy is
 * read through `SealDataSource`; a hole goes to this source, which mints a signed CDN URL at the open (or reuses one
 * minted for the same book less than [StreamUrls.REUSE_MS] ago) and opens the download's CDN client with the open's
 * position, length and key. Nothing is written: the sealed copies keep their one writer, the download job (design 117).
 * The minted URL lives in [StreamUrls] and in the open's request only; `getUri()` is the source id.
 */

/** A Storytel stream's open failed for its mint (design 158 D21). [code]: the item's error, or [STORYTEL_ACCOUNT] /
 * [STORYTEL_LOGIN] (never recorded); [fatal]: Media3 doesn't retry it (`SourceChangedPolicy`). No URL in the message. */
class StorytelStreamException(val code: String, val fatal: Boolean, cause: Throwable? = null) :
    IOException("storytel stream: $code", cause)

/** What a [Mint] that gave no URL means for the stream (design 158 D21), as its exception. */
fun streamFailure(mint: Mint): StorytelStreamException = when (mint) {
    is Mint.NoAudio -> StorytelStreamException(mintItemError(mint)!!, fatal = true)
    // a 401 a fresh JWT got too: the account's, not the book's (the download stops its run on it, `mintStopsRun`)
    is Mint.Failed -> if (mint.status == 401) {
        StorytelStreamException(STORYTEL_ACCOUNT, fatal = true)
    } else {
        StorytelStreamException(mintItemError(mint)!!, fatal = false)
    }
    is Mint.Unreachable -> StorytelStreamException(mintItemError(mint)!!, fatal = false)
    // the waiter's time ran out, or the server couldn't be reached: the next retry finds the kept JWT
    is Mint.LoginFailed -> if (mint.reason == "unreachable" || mint.reason == "deadline") {
        StorytelStreamException(STORYTEL_LOGIN, fatal = false)
    } else {
        StorytelStreamException(STORYTEL_ACCOUNT, fatal = true)
    }
    Mint.NotConfigured, is Mint.Refused -> StorytelStreamException(STORYTEL_ACCOUNT, fatal = true)
    is Mint.Url -> error("a URL is no failure")
}

/** The stream's mint (`StorytelAccount.mint` in the app, a fake in the tests). */
fun interface StreamMint {
    suspend fun mint(cid: String, timeoutMs: Long, deadlineMs: Long): Mint
}

/**
 * The minted URLs of the streams (design 158 D20), per book: reused for [REUSE_MS] after the mint - a scrub's several
 * opens cost one mint - and never past the URL's own expiry when it carries one ([expiresAtMs]). In memory only, dropped
 * whole when the Storytel generation changes. Its `toString` names no URL.
 */
class StreamUrls(private val elapsedMs: () -> Long, private val wallMs: () -> Long) {
    private class Held(val url: Mint.Url, val at: Long, val expiresWallMs: Long?)

    private val held = HashMap<String, Held>()
    private var generation: Long? = null

    /** A URL of [cid] minted under [gen] that may be used again now, or null. */
    @Synchronized
    fun reusable(cid: String, gen: Long): Mint.Url? {
        if (generation != gen) {
            held.clear()
            generation = gen
        }
        val h = held[cid] ?: return null
        val young = elapsedMs() - h.at < REUSE_MS
        val unexpired = h.expiresWallMs?.let { wallMs() < it - EXPIRY_MARGIN_MS } ?: true
        return if (young && unexpired) h.url else null.also { held.remove(cid) }
    }

    @Synchronized
    fun keep(cid: String, gen: Long, url: Mint.Url) {
        if (generation != gen) {
            held.clear()
            generation = gen
        }
        held[cid] = Held(url, elapsedMs(), expiresAtMs(url.url))
    }

    /** [url] of [cid] was refused: never used again. */
    @Synchronized
    fun drop(cid: String, url: Mint.Url) {
        if (held[cid]?.url === url) held.remove(cid)
    }

    override fun toString(): String = "StreamUrls(<redacted>)"

    companion object {
        /** A minted URL is reused this long for the same book (design 158 D20: a scrub, not a book). */
        const val REUSE_MS = 60_000L

        /** Never reused closer than this to its own expiry. */
        const val EXPIRY_MARGIN_MS = 10_000L

        private val EXPIRES = Regex("""[?&](?:expires|exp)=(\d{9,12})(?:&|$)""", RegexOption.IGNORE_CASE)

        /** A numeric `expires` or `exp` query parameter (epoch seconds) of [url], in wall ms; null without one. */
        fun expiresAtMs(url: String): Long? =
            EXPIRES.find(url.substringBefore('#'))?.groupValues?.get(1)?.toLongOrNull()?.let { it * 1000 }
    }
}

/** The stream's mint budget (design 158 D22, QA M4): the asset call's 6 s after the bridge's whole 10 s. */
const val STREAM_MINT_TIMEOUT_MS = 6_000L
const val STREAM_MINT_BUDGET_MS = 17_000L

/**
 * One book's URL for an open (design 158 D20): a [StreamUrls] reuse, else one mint - single-flight per book: concurrent
 * opens of one book wait for the mint in flight, then reuse it. [fresh] skips the reuse (a reused URL was refused).
 */
class StreamMinter(
    private val mint: StreamMint,
    val urls: StreamUrls,
    private val generation: () -> Long,
    private val elapsedMs: () -> Long,
) {
    /** A URL and whether it was reused. */
    class Got(val url: Mint.Url, val reused: Boolean) {
        override fun toString(): String = "Got(<redacted>, reused=$reused)"
    }

    private val locks = HashMap<String, Mutex>()

    private fun lockOf(cid: String): Mutex = synchronized(locks) { locks.getOrPut(cid) { Mutex() } }

    suspend fun url(cid: String, fresh: Boolean): Got = lockOf(cid).withLock {
        val gen = generation()
        if (!fresh) urls.reusable(cid, gen)?.let { return@withLock Got(it, reused = true) }
        when (val m = mint.mint(cid, STREAM_MINT_TIMEOUT_MS, elapsedMs() + STREAM_MINT_BUDGET_MS)) {
            is Mint.Url -> Got(m, reused = false).also { urls.keep(cid, gen, m) }
            else -> throw streamFailure(m)
        }
    }

    override fun toString(): String = "StreamMinter(<redacted>)"
}

/** A reused URL answered this at open: a fresh mint in the same open (design 158 D20). */
private val REUSE_REFUSED = setOf(401, 403, 410)

/** A fresh URL answered this: the book can't play (design 158 D21). */
private val FRESH_REFUSED = setOf(401, 403, 404, 410, 451)

/**
 * The stream's open (design 158 D20), free of Media3's types: a URL of book [cid] from [minter] - a reuse, else a mint -
 * then [open] at it (the CDN, at the open's position, length and key). A reused URL answered 401, 403 or 410
 * ([statusOf] the refusal's HTTP status) is dropped and one fresh mint tried in the same open; a fresh URL refused
 * (401, 403, 404, 410, 451) is the book's [StorytelStreamException] `http_<status>`, fatal; any other failure goes on as
 * it is (a 5xx/408/429 is the CDN's transient error: Media3 retries with a new open, so a new or reused mint).
 */
fun openStream(minter: StreamMinter, cid: String, open: (String) -> Long, close: () -> Unit, statusOf: (IOException) -> Int?): Long {
    val got = blocking { minter.url(cid, fresh = false) }
    try {
        return open(got.url.url)
    } catch (e: IOException) {
        val status = statusOf(e) ?: throw e
        close()
        if (!got.reused || status !in REUSE_REFUSED) throw refusedFresh(e, status)
        minter.urls.drop(cid, got.url)
    }
    val fresh = blocking { minter.url(cid, fresh = true) }
    try {
        return open(fresh.url.url)
    } catch (e: IOException) {
        val status = statusOf(e) ?: throw e
        close()
        throw refusedFresh(e, status)
    }
}

/** A fresh URL's refusal: the book can't play (fatal); a 5xx/408/429 stays the CDN's transient error. */
private fun refusedFresh(e: IOException, status: Int): IOException =
    if (status in FRESH_REFUSED) StorytelStreamException("http_$status", fatal = true, e) else e

/** [block] on the loader's thread; an interrupt (Media3's cancel of the load) is an [InterruptedIOException] (QA L1). */
internal fun <T> blocking(block: suspend () -> T): T = try {
    runBlocking { block() }
} catch (e: InterruptedException) {
    Thread.currentThread().interrupt()
    throw InterruptedIOException("storytel stream: interrupted")
}

/**
 * The upstream of a Storytel book on the phone's player (design 158 D20), behind the [StreamGate]: [open] takes the
 * book from the `storytel:book:<cid>` uri and opens [http] (the download's CDN client: no redirect, the
 * [LengthGuard]) through [openStream] with the spec's position, length and key - so a Range resume, a seek and a retry
 * after a dropped connection each open with a valid URL, and the [LengthGuard] compares against the copy's stored
 * length (QA L2). `getUri()` is the source id, never the minted URL.
 */
@OptIn(UnstableApi::class)
class StorytelStreamSource(private val http: DataSource, private val minter: StreamMinter) : DataSource {
    private var uri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) = http.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val id = dataSpec.uri.toString()
        val cid = id.removePrefix(BOOK_PREFIX).takeIf { id.startsWith(BOOK_PREFIX) && it.isNotEmpty() }
            ?: throw StorytelStreamException("bad_media", fatal = true)
        uri = dataSpec.uri
        return openStream(
            minter, cid,
            open = { url -> http.open(dataSpec.buildUpon().setUri(url).build()) },
            close = { http.close() },
            statusOf = { e -> (e as? HttpDataSource.InvalidResponseCodeException)?.responseCode },
        )
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = http.read(buffer, offset, length)

    /** The source id, never the minted URL (no token in an error, a log or the cache's `exo_redir`). */
    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = http.responseHeaders

    override fun close() {
        uri = null
        http.close()
    }

    private companion object {
        const val BOOK_PREFIX = "storytel:book:"
    }
}

/** The process's one [StreamMinter] (design 158 D20): `StorytelAccount`'s mint, the URLs in memory, per generation. */
object StorytelStreams {
    @Volatile private var minter: StreamMinter? = null

    fun minter(context: Context): StreamMinter = minter ?: synchronized(this) {
        minter ?: run {
            val app = context.applicationContext
            StreamMinter(
                { cid, timeoutMs, deadlineMs ->
                    StorytelAccount.get(app).mint(cid, timeoutMs, deadlineMs).also { m ->
                        // the account's state as the stream met it (code QA M2): the tiles and the queue follow
                        storytelStateOf(m, System.currentTimeMillis())?.let { (state, until) -> Store.get(app).recordStorytelState(state, until) }
                    }
                },
                StreamUrls(SystemClock::elapsedRealtime, System::currentTimeMillis),
                { Bridge.config(app).storytelGeneration },
                SystemClock::elapsedRealtime,
            )
        }.also { minter = it }
    }
}
