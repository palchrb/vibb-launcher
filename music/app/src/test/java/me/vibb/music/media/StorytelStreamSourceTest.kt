package me.vibb.music.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import me.vibb.music.logic.STORYTEL_ACCOUNT
import me.vibb.music.logic.STORYTEL_LOGIN
import me.vibb.music.storytel.Mint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Design 158 D20-D22: a Storytel stream mints at each open - a reuse within 60 s and never past the URL's own expiry,
 * a reused URL refused tried once fresh, a fresh one refused the book's, each mint failure its code, one mint for
 * concurrent opens, an interrupt the loader's cancel, the stream's own budget - and holds the URL in memory only.
 */
class StorytelStreamSourceTest {
    private var elapsed = 1_000_000L
    private var wall = 1_800_000_000_000L
    private val urls = StreamUrls({ elapsed }, { wall })

    /** A fake mint: FAKE-SIG-<n> per call, or [answer]; records each call's budget. */
    private inner class FakeMint(var answer: (() -> Mint)? = null) : StreamMint {
        val calls = AtomicInteger()
        val budgets = mutableListOf<Pair<Long, Long>>()

        override suspend fun mint(cid: String, timeoutMs: Long, deadlineMs: Long): Mint {
            val n = calls.incrementAndGet()
            synchronized(budgets) { budgets += timeoutMs to deadlineMs - elapsed }
            return answer?.invoke() ?: Mint.Url("http://cdn.example.invalid/$cid.mp3?consumableId=$cid&token=FAKE-SIG-$n")
        }
    }

    private fun minter(mint: StreamMint) = StreamMinter(mint, urls, { 1L }, { elapsed })

    /** The CDN's refusal as the http source throws it, its status read by [openStream]'s `statusOf`. */
    private class Refused(val status: Int) : IOException("http $status")

    private val statusOf = { e: IOException -> (e as? Refused)?.status }

    /** A CDN answering each URL by [status] (200 = opened); the URLs it was asked. */
    private class Cdn(val status: (String) -> Int = { 200 }) {
        val asked = mutableListOf<String>()
        var closed = 0

        fun open(url: String): Long {
            asked += url
            val s = status(url)
            if (s != 200) throw Refused(s)
            return 1_000
        }
    }

    private fun open(minter: StreamMinter, cdn: Cdn, cid: String = "555") =
        openStream(minter, cid, { cdn.open(it) }, { cdn.closed++ }, statusOf)

    @Test
    fun `a mint per open, reused inside 60 s, never past the URL's own expiry`() {
        val mint = FakeMint()
        val m = minter(mint)
        val cdn = Cdn()
        open(m, cdn)
        elapsed += 59_000
        open(m, cdn)
        assertEquals("a scrub's second open reuses the URL", 1, mint.calls.get())
        assertEquals(listOf(cdn.asked[0], cdn.asked[0]), cdn.asked)
        elapsed += 2_000
        open(m, cdn)
        assertEquals("past 60 s: a new mint", 2, mint.calls.get())
        assertTrue(cdn.asked.last().endsWith("FAKE-SIG-2"))
        // a URL that carries its expiry is reused only until 10 s before it
        val expiring = FakeMint { Mint.Url("http://cdn.example.invalid/1.mp3?expires=${wall / 1000 + 30}&token=FAKE-SIG-X") }
        val e = minter(expiring)
        open(e, cdn, "1")
        elapsed += 5_000
        wall += 5_000
        open(e, cdn, "1")
        assertEquals(1, expiring.calls.get())
        elapsed += 16_000
        wall += 16_000
        open(e, cdn, "1")
        assertEquals("21 s on, 9 s before its expiry: minted again", 2, expiring.calls.get())
        assertEquals(1_800_000_030_000L, StreamUrls.expiresAtMs("https://x.example.invalid/a?exp=1800000030&t=1"))
        assertEquals("CloudFront's Expires=", 1_800_000_030_000L, StreamUrls.expiresAtMs("https://x.example.invalid/a?Expires=1800000030&Signature=FAKE-SIG-1"))
        assertNull(StreamUrls.expiresAtMs("https://x.example.invalid/a?token=FAKE-SIG-1"))
    }

    @Test
    fun `a reused URL refused is tried once fresh in the same open - a fresh URL refused is the book's`() {
        val mint = FakeMint()
        val m = minter(mint)
        open(m, Cdn())
        // --single-use: the reused token answers 403, the same open mints afresh and plays
        val single = Cdn { if (it.endsWith("FAKE-SIG-1")) 403 else 200 }
        assertEquals(1_000L, open(m, single))
        assertEquals(2, mint.calls.get())
        assertEquals(1, single.closed)
        assertTrue(single.asked.last().endsWith("FAKE-SIG-2"))
        // a fresh URL the CDN refuses: http_403, fatal - never a third mint
        val locked = Cdn { 403 }
        elapsed += 61_000
        try {
            open(m, locked)
            fail("refused")
        } catch (e: StorytelStreamException) {
            assertEquals("http_403", e.code)
            assertTrue(e.fatal)
            assertEquals("http_403", MediaCache.errorCode(e))
            assertTrue(MediaCache.storytelFatal(e))
        }
        assertEquals(3, mint.calls.get())
        // a reused URL refused twice: one fresh mint, then the book's
        try {
            open(m, locked)
            fail("refused")
        } catch (e: StorytelStreamException) {
            assertEquals("http_403", e.code)
        }
        assertEquals(4, mint.calls.get())
        // a 503 is the CDN's transient error, as it came (Media3 retries with a new open)
        try {
            open(m, Cdn { 503 })
            fail("503")
        } catch (e: Refused) {
            assertEquals(503, e.status)
        }
    }

    @Test
    fun `each mint failure is its exception and code`() {
        val cases = listOf(
            Mint.NoAudio(403) to ("no_audio" to true),
            Mint.Failed(503) to ("http_503" to false),
            Mint.Failed(401) to (STORYTEL_ACCOUNT to true),
            Mint.Unreachable("timeout") to ("network" to false),
            Mint.LoginFailed("unreachable", 0) to (STORYTEL_LOGIN to false),
            Mint.LoginFailed("deadline", 0) to (STORYTEL_LOGIN to false),
            Mint.LoginFailed("busy", 0) to (STORYTEL_ACCOUNT to true),
            Mint.LoginFailed("key", 0) to (STORYTEL_ACCOUNT to true),
            Mint.NotConfigured to (STORYTEL_ACCOUNT to true),
            Mint.Refused(0) to (STORYTEL_ACCOUNT to true),
        )
        for ((answer, want) in cases) {
            val cdn = Cdn()
            try {
                open(minter(FakeMint { answer }), cdn)
                fail("$answer")
            } catch (e: StorytelStreamException) {
                assertEquals("$answer", want, e.code to e.fatal)
                assertEquals(want.first, MediaCache.errorCode(e))
                assertFalse("no URL in the message", e.message.orEmpty().contains("://"))
            }
            assertTrue("nothing opened", cdn.asked.isEmpty())
        }
    }

    @Test
    fun `two concurrent opens of one book wait for one mint, and the stream's budget is 6 s within 17 s`() {
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val slow = StreamMint { cid, timeoutMs, deadlineMs ->
            calls.incrementAndGet()
            assertEquals(STREAM_MINT_TIMEOUT_MS, timeoutMs)
            assertEquals(6_000L, timeoutMs)
            assertEquals(17_000L, deadlineMs - elapsed)
            release.await()
            Mint.Url("http://cdn.example.invalid/$cid.mp3?token=FAKE-SIG-1")
        }
        val m = minter(slow)
        val done = CountDownLatch(2)
        repeat(2) { thread { open(m, Cdn()); done.countDown() } }
        Thread.sleep(200)
        release.complete(Unit)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, calls.get())
    }

    @Test
    fun `an interrupt ends a blocked mint as an InterruptedIOException`() {
        val m = minter(StreamMint { _, _, _ -> awaitCancellation() })
        var thrown: Throwable? = null
        val t = thread { thrown = runCatching { open(m, Cdn()) }.exceptionOrNull() }
        Thread.sleep(200)
        t.interrupt()
        t.join(5_000)
        assertFalse(t.isAlive)
        assertTrue("$thrown", thrown is InterruptedIOException)
    }

    @Test
    fun `code QA M1 - a sealed book's lost key is retried (the retry streams), a fatal open isn't`() {
        assertFalse("lost: Media3 retries, the cache ignored", MediaCache.noRetry(IOException("load", SealLostException("lost"))))
        assertTrue(MediaCache.noRetry(StorytelStreamException("no_audio", fatal = true)))
        assertFalse(MediaCache.noRetry(StorytelStreamException("http_503", fatal = false)))
        assertTrue(MediaCache.noRetry(SourceChangedException()))
    }

    @Test
    fun `the URLs are held in memory only and print redacted, dropped on a new generation`() {
        assertEquals("StreamUrls(<redacted>)", urls.toString())
        val url = Mint.Url("http://cdn.example.invalid/a?token=FAKE-SIG-1")
        urls.keep("555", 1, url)
        assertTrue(urls.reusable("555", 1) === url)
        assertNull("a new Storytel generation", urls.reusable("555", 2))
        assertNull(urls.reusable("555", 1))
        val m = minter(FakeMint())
        assertFalse(m.toString().contains("FAKE"))
        // the source's getUri() is the source id, never the minted URL (the adapter keeps the spec's uri)
        val source = File("src/main/java/me/vibb/music/media/StorytelStreamSource.kt").readText()
        assertTrue(source.contains("override fun getUri(): Uri? = uri"))
        assertTrue("the open's spec keeps position, length and key", source.contains("http.open(dataSpec.buildUpon().setUri(url).build())"))
    }
}
