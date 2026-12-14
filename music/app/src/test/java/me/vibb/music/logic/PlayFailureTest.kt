package me.vibb.music.logic

import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import me.vibb.music.media.MediaCache
import me.vibb.music.playback.PlayerHub.Message
import me.vibb.music.sonos.SpeakerUnreachable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** A failed item's words and log line (PLAN "Round M1", the incident's diagnostics (1) and (2)). */
class PlayFailureTest {
    /** Media3's HTTP exceptions need a real android.net.Uri (ReportTest's note): allocated without a constructor. */
    private fun status403(): HttpDataSource.InvalidResponseCodeException {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val e = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, HttpDataSource.InvalidResponseCodeException::class.java) as HttpDataSource.InvalidResponseCodeException
        HttpDataSource.InvalidResponseCodeException::class.java.getField("responseCode").apply { isAccessible = true }.setInt(e, 403)
        return e
    }

    private fun words(error: Throwable, offline: Boolean = false) = failureMessage(offline, noNetwork(error))

    @Test
    fun `a name that can't be looked up is the no-network words, through Media3's wrapping`() {
        val dns = UnknownHostException("Unable to resolve host \"feed.example\": No address associated with hostname")
        val stream = PlaybackException("Source error", IOException(dns), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertEquals(Message.NO_NETWORK, words(stream))
        assertEquals("the streaming gate's words first", Message.NOT_DOWNLOADED, words(stream, offline = true))
    }

    @Test
    fun `an HTTP 403, a decoder error and a server that is down keep today's words`() {
        assertEquals(Message.CANT_PLAY, words(PlaybackException("x", status403(), PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)))
        assertEquals(Message.CANT_PLAY, words(PlaybackException("x", IllegalStateException("codec"), PlaybackException.ERROR_CODE_DECODING_FAILED)))
        assertEquals(Message.CANT_PLAY, words(PlaybackException("x", ParserException.createForMalformedContainer("not audio", null), PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)))
        assertFalse("refused: the server, not the network", noNetwork(ConnectException("Failed to connect")))
        assertFalse("slow: the server or the network", noNetwork(SocketTimeoutException("timeout")))
        // Q-2: the guard's refusal of a public entry on a private address is about the item, not the network
        val nas = PlaybackException("x", IOException(MediaCache.PrivateAddressException("nas.local")), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertEquals(Message.CANT_PLAY, words(nas))
    }

    @Test
    fun `a cause cycle ends the walk (Q-10)`() {
        val a = IOException("a")
        val b = IOException("b")
        a.initCause(b)
        b.initCause(a)
        assertFalse(noNetwork(a))
        assertEquals(8, failureLine("X", 0, a).split(" <- ").size)
    }

    @Test
    fun `the log line names the code and every cause, never a URL's query`() {
        val dns = UnknownHostException("Unable to resolve host \"cdn.example\"")
        val minted = IOException("fetch https://user:pw@cdn.example/book/1.mp3?token=SECRET failed", dns)
        val line = failureLine("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", 2001, PlaybackException("Source error", minted, 2001))
        assertTrue(line, line.startsWith("Playback failed: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED (2001): androidx.media3.common.PlaybackException: Source error <- java.io.IOException: "))
        assertTrue(line, line.endsWith(" <- java.net.UnknownHostException: Unable to resolve host \"cdn.example\""))
        assertTrue(line, line.contains("https://cdn.example/book/1.mp3 failed"))
        assertFalse(line, line.contains("SECRET") || line.contains("pw@"))
    }

    @Test
    fun `d158 D18 D21 - a Storytel book pauses in place unless the book itself can't play (QA M5)`() {
        for (code in listOf("network", "http_503", "http_408", "http_429", STORYTEL_LOGIN, STORYTEL_ACCOUNT)) {
            assertTrue(code, storytelPausesInPlace(code, gated = false))
        }
        assertTrue("the gate", storytelPausesInPlace("network", gated = true))
        for (code in listOf("no_audio", "http_403", "http_401", "http_404", "http_410", "http_451")) {
            assertFalse("$code moves on", storytelPausesInPlace(code, gated = false))
        }
        assertFalse("no item error for the gate", storytelRecordsError("network", gated = true))
        assertFalse("nor the account", storytelRecordsError(STORYTEL_ACCOUNT, gated = false))
        assertFalse("nor the JWT", storytelRecordsError(STORYTEL_LOGIN, gated = false))
        assertTrue(storytelRecordsError("http_503", gated = false))
        assertTrue(storytelRecordsError("no_audio", gated = false))
        assertEquals(Message.NOT_DOWNLOADED, storytelFailureMessage("network", gated = true))
        assertEquals(Message.NO_NETWORK, storytelFailureMessage("http_503", gated = false))
        assertEquals(Message.NO_NETWORK, storytelFailureMessage(STORYTEL_LOGIN, gated = false))
        assertEquals(Message.CANT_PLAY, storytelFailureMessage("no_audio", gated = false))
        assertEquals(Message.CANT_PLAY, storytelFailureMessage(STORYTEL_ACCOUNT, gated = false))
        // RSS is unchanged: `onError` moves on (these rules are Storytel's alone)
        assertEquals(Message.CANT_PLAY, failureMessage(offline = false, noNetwork = false))
    }

    @Test
    fun `d152 AM-122 a room that didn't answer - a refused or unrouted connect or a timeout - never a speaker that answered`() {
        assertTrue(roomUnreachable(SpeakerUnreachable("ConnectException: refused", java.net.ConnectException("refused"))))
        assertTrue(roomUnreachable(SpeakerUnreachable("no route", java.net.NoRouteToHostException("no route"))))
        assertTrue(roomUnreachable(SpeakerUnreachable("timeout", java.net.SocketTimeoutException("timeout"))))
        assertTrue("OkHttp's call deadline", roomUnreachable(SpeakerUnreachable("timeout", java.io.InterruptedIOException("timeout"))))
        assertTrue("our own budget spent", roomUnreachable(SpeakerUnreachable("time budget spent", java.net.SocketTimeoutException("time budget spent"))))
        assertFalse("an interrupt that is no timeout", roomUnreachable(SpeakerUnreachable("x", java.io.InterruptedIOException())))
        assertFalse("an HTTP error without XML: the speaker answered", roomUnreachable(SpeakerUnreachable("Play: HTTP 500")))
        assertFalse("a UPnP fault", roomUnreachable(me.vibb.music.sonos.UpnpFault(701, "transition")))
        assertFalse("a refused link", roomUnreachable(me.vibb.music.sonos.ShareRefused("no")))
        assertFalse("only through the speaker's own failure", roomUnreachable(java.net.ConnectException("refused")))
    }
}
