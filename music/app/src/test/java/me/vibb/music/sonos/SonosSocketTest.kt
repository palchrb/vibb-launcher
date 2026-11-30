package me.vibb.music.sonos

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

/**
 * The event socket's connection (design 53 §2.2, §3): the host gate before any connect, the lifetime
 * rule, the backoff that resets only after a healthy, live socket, the parks, and the liveness rule -
 * through a fake [WebSocket.Factory] whose listener the test drives (no network, no sleeping: the
 * main thread's delayed blocks run when the test says).
 */
class SonosSocketTest {
    private val clock = FakeClock()
    private val uid = "RINCON_00000000000001400"
    private val ip = "192.168.1.16"

    private class FakeWs(private val request: Request) : WebSocket {
        val sent = mutableListOf<String>()
        var cancelled = false

        override fun request(): Request = request

        override fun queueSize(): Long = 0

        override fun send(text: String): Boolean = sent.add(text)

        override fun send(bytes: ByteString): Boolean = false

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() {
            cancelled = true
        }
    }

    /** The main thread: posts run at once; delayed blocks wait in [delayed] until [runDue]. */
    private inner class Main : SocketMain {
        val delayed = mutableListOf<Pair<Long, () -> Unit>>()

        override fun post(block: () -> Unit) = block()

        override fun postDelayed(delayMs: Long, block: () -> Unit) {
            delayed += (clock.now + delayMs) to block
        }

        /** The blocks due by now, in order. */
        fun runDue() {
            while (true) {
                val due = delayed.filter { it.first <= clock.now }.minByOrNull { it.first } ?: return
                delayed.remove(due)
                due.second()
            }
        }
    }

    private val main = Main()
    private val opened = mutableListOf<Pair<FakeWs, WebSocketListener>>()
    private val events = mutableListOf<SocketEvent>()
    private var cachedIp: String? = ip
    private val parks = SocketParks()
    private val network = Any()

    /** The (ip, uid) each client was asked for: the certificate is checked against that uid. */
    private val clients = mutableListOf<Pair<String, String>>()
    private val logs = mutableListOf<String>()
    private val socket = SonosSocket(
        clientFor = { ip, uid ->
            clients += ip to uid
            WebSocket.Factory { request, listener -> FakeWs(request).also { opened += it to listener } }
        },
        resolveIp = { cachedIp },
        clock = { clock.now },
        main = main,
        onEvent = { events += it },
        log = { logs += it },
        parks = parks,
    )

    private fun ws() = opened.last().first

    private fun listener() = opened.last().second

    private fun response(code: Int) = Response.Builder().request(ws().request()).protocol(Protocol.HTTP_1_1).code(code).message("x").build()

    /** The speaker's side of the handshake: opened, then each reply of `ws/handshake.json`. */
    private fun handshake() {
        listener().onOpen(ws(), response(101))
        for (m in Json.parseToJsonElement(SonosFakes.fixture("ws/handshake.json")) as JsonArray) listener().onMessage(ws(), m.toString())
    }

    private fun event(state: String) = listener().onMessage(
        ws(),
        "[{\"namespace\":\"playback:1\",\"groupId\":\"$uid:100\",\"type\":\"playbackStatus\"},{\"playbackState\":\"$state\",\"positionMillis\":1000}]",
    )

    private fun healthyNow(): SonosSocket {
        socket.want(SonosSocket.Target(uid, network))
        handshake()
        assertTrue(socket.healthy)
        return socket
    }

    @Test
    fun `the host gate - a private ip literal that is the cached ip of our uid, port 1443, the socket's path`() {
        val url = socketUrl(ip)!!
        assertEquals("https://192.168.1.16:1443/websocket/api", url.toString())
        assertTrue(socketGate(url, ip))
        assertFalse("a public address", socketGate(socketUrl("93.184.215.14")!!, "93.184.215.14"))
        assertNull("a name is never a socket url", socketUrl("stua.local"))
        assertFalse("another port", socketGate(url.newBuilder().port(1400).build(), ip))
        assertFalse("another path", socketGate(url.newBuilder().encodedPath("/other").build(), ip))
        assertFalse("not the cached ip of our uid", socketGate(url, "192.168.1.17"))
        assertFalse("nothing cached", socketGate(url, null))
        assertFalse("cleartext", socketGate(HttpUrl.Builder().scheme("http").host(ip).port(1443).encodedPath("/websocket/api").build(), ip))
        assertTrue("an IPv6 ULA", socketGate(socketUrl("fd00::5")!!, "fd00::5"))
        // design 53 §2.2's ranges only, not the public-address guard's wider "private" (qa-53a-code 6)
        for (ip in listOf("127.0.0.1", "0.0.0.0", "100.64.0.1", "100.100.1.1", "192.0.0.8", "::1", "2001:db8::1")) {
            assertFalse(ip, socketGate(socketUrl(ip)!!, ip))
        }
        for (ip in listOf("10.0.2.2", "172.20.0.3", "169.254.10.1", "fe80::1")) assertTrue(ip, socketGate(socketUrl(ip)!!, ip))
    }

    @Test
    fun `refused before any connect - a public cached ip, or none, is never dialled`() {
        cachedIp = "93.184.215.14"
        socket.want(SonosSocket.Target(uid, network))
        assertTrue(opened.isEmpty())
        cachedIp = null
        socket.want(SonosSocket.Target(uid, Any()))
        assertTrue(opened.isEmpty())
        assertTrue("and no retry is scheduled", main.delayed.isEmpty())
    }

    @Test
    fun `the request - the cached ip's url, the public example key, the subprotocol, the empty command first`() {
        socket.want(SonosSocket.Target(uid, network))
        val request = ws().request()
        assertEquals("https://192.168.1.16:1443/websocket/api", request.url.toString())
        assertEquals("123e4567-e89b-12d3-a456-426655440000", request.header("X-Sonos-Api-Key"))
        assertEquals(SONOS_WS_PROTOCOL, request.header("Sec-WebSocket-Protocol"))
        listener().onOpen(ws(), response(101))
        assertEquals("[{\"cmdId\":\"vibb-1\"},{}]", ws().sent.single())
        assertFalse("not healthy before the subscription", socket.healthy)
    }

    @Test
    fun `healthy after the handshake - events reach the controller, a Health event on each change`() {
        healthyNow()
        assertTrue(events.contains(SocketEvent.Health(true)))
        assertTrue(events.any { it is SocketEvent.Playback })
        socket.want(null)
        assertTrue(ws().cancelled)
        assertFalse(socket.healthy)
        assertEquals(SocketEvent.Health(false), events.last())
        assertTrue("a close we asked for is no failure: no retry", main.delayed.isEmpty())
    }

    @Test
    fun `the liveness rule - a verb owed an event that never came is a dead socket, and the session's reader says so`() {
        healthyNow()
        clock.advance(1) // the verb goes out after the handshake's status (an event at or after it would pay it)
        socket.owed(since = clock.now, answeredAt = clock.now)
        clock.advance(Liveness.LIVENESS_MS + 1)
        main.runDue()
        assertTrue(ws().cancelled)
        assertFalse("the session's health reader", socket.healthy)
        assertEquals("a reconnect after 1 s", 1, main.delayed.size)
        clock.advance(1_000)
        main.runDue()
        assertEquals(2, opened.size)
    }

    @Test
    fun `the liveness rule - an event that came before the verb's answer reached main pays it (qa-53a-code 2)`() {
        healthyNow()
        val sent = clock.now
        clock.advance(200)
        event("PLAYBACK_STATE_PAUSED") // the speaker pushes 0.0-0.4 s after the command
        clock.advance(100)
        socket.owed(since = sent, answeredAt = clock.now) // the SOAP answer, through the actor, later
        clock.advance(Liveness.LIVENESS_MS + 1)
        main.runDue()
        assertTrue(socket.healthy)
        assertFalse(ws().cancelled)
        // ... and an event from before the verb pays nothing
        val later = clock.now
        socket.owed(since = later, answeredAt = later)
        clock.advance(Liveness.LIVENESS_MS + 1)
        main.runDue()
        assertTrue("owed and never paid", ws().cancelled)
    }

    @Test
    fun `the liveness rule - an event at or after the verb pays it, and a verb that owes none keeps the socket (N3)`() {
        healthyNow()
        socket.owed(since = clock.now, answeredAt = clock.now)
        clock.advance(300)
        event("PLAYBACK_STATE_PAUSED")
        clock.advance(Liveness.LIVENESS_MS + 1)
        main.runDue()
        assertTrue(socket.healthy)
        // a seek while paused owes nothing (the controller never calls owed for it): no event, still healthy
        clock.advance(10_000)
        main.runDue()
        assertTrue(socket.healthy)
        assertFalse(ws().cancelled)
    }

    @Test
    fun `the backoff - 1, 2, 5, 15, 60 s, then 300 s, reset only after a healthy socket passed a liveness check`() {
        val b = SocketBackoff()
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 15_000L, 60_000L, 300_000L, 300_000L), (1..7).map { b.failed(SocketFailure.OTHER) })
        b.opened()
        assertEquals("opening alone resets nothing (a silent socket is never rewarded)", 300_000L, b.failed(SocketFailure.OTHER))
        b.passed()
        assertEquals(1_000L, b.failed(SocketFailure.OTHER))
        // through the socket: healthy, live, then a failure starts over at 1 s
        healthyNow()
        listener().onFailure(ws(), java.io.IOException("reset"), null)
        assertEquals(clock.now + 1_000, main.delayed.minOf { it.first })
        clock.advance(1_000)
        main.runDue()
        handshake()
        listener().onFailure(ws(), java.io.IOException("reset"), null)
        assertEquals("healthy is not enough: no liveness check passed", clock.now + 2_000, main.delayed.minOf { it.first })
        clock.advance(2_000)
        main.runDue()
        handshake()
        socket.owed(clock.now, clock.now)
        event("PLAYBACK_STATE_PAUSED")
        listener().onFailure(ws(), java.io.IOException("reset"), null)
        assertEquals("live: starts over", clock.now + 1_000, main.delayed.minOf { it.first })
    }

    @Test
    fun `an HTTP answer instead of the upgrade parks the uid for 6 h - so do five refused connects in a row`() {
        socket.want(SonosSocket.Target(uid, network))
        listener().onFailure(ws(), java.net.ProtocolException("Expected HTTP 101"), response(403))
        val until = parks.parkedUntil(uid, ip, clock.now)
        assertNotNull(until)
        assertEquals(clock.now + SocketBackoff.PARK_MS, until)
        assertEquals("only the park's re-check is due", listOf(clock.now + SocketBackoff.PARK_RECHECK_MS), main.delayed.map { it.first })
        val parkedAt = clock.now
        while (clock.now < parkedAt + SocketBackoff.PARK_MS - SocketBackoff.PARK_RECHECK_MS) {
            clock.advance(SocketBackoff.PARK_RECHECK_MS)
            main.runDue()
        }
        assertEquals("nothing dialled while parked at that ip", 1, opened.size)
        assertEquals("the park logged once", 1, logs.count { "parked" in it })
        clock.advance(SocketBackoff.PARK_RECHECK_MS)
        main.runDue()
        assertEquals("dialled again at the park's end", 2, opened.size)

        val other = "RINCON_00000000000001401"
        socket.want(SonosSocket.Target(other, network))
        repeat(4) {
            listener().onFailure(ws(), ConnectException("refused"), null)
            clock.advance(60_000)
            main.runDue()
        }
        assertNull(parks.parkedUntil(other, ip, clock.now))
        listener().onFailure(ws(), ConnectException("refused"), null)
        assertNotNull("the fifth refused connect (an S1 speaker, no port 1443)", parks.parkedUntil(other, ip, clock.now))
        assertEquals(5, opened.size - 2)
    }

    /** qa-53c-code 1: a park is about the address it was earned at - the cache naming another ip voids it. */
    @Test
    fun `d53c - a park at a stale ip is void once the cache names another, and the socket dials it`() {
        socket.want(SonosSocket.Target(uid, network))
        listener().onFailure(ws(), java.net.ProtocolException("Expected HTTP 101"), response(404))
        assertNotNull(parks.parkedUntil(uid, ip, clock.now))
        cachedIp = "192.168.1.17" // the next topology healed the cache
        clock.advance(SocketBackoff.PARK_RECHECK_MS)
        main.runDue()
        assertEquals("dialled at the new ip within one re-check", 2, opened.size)
        assertEquals("https://192.168.1.17:1443/websocket/api", ws().request().url.toString())
        assertNull("void at the new ip", parks.parkedUntil(uid, "192.168.1.17", clock.now))
        assertNull("and dropped", parks.parkedUntil(uid, ip, clock.now))
    }

    /** qa-53c-code 1: four refusals at the old ip and one at the new one never park a good speaker. */
    @Test
    fun `d53c - refusals at a stale ip don't count at the new one - certificates and TCP alike`() {
        socket.want(SonosSocket.Target(uid, network))
        val mismatch = javax.net.ssl.SSLHandshakeException("x").apply { initCause(SpeakerCertificateException("udn mismatch")) }
        for (refusal in listOf<Throwable>(mismatch, ConnectException("refused"))) {
            cachedIp = ip
            socket.want(null)
            socket.want(SonosSocket.Target(uid, network))
            repeat(4) {
                listener().onFailure(ws(), refusal, null)
                // another of the house's speakers answered at the old ip; the next topology healed the cache
                if (it == 3) cachedIp = "192.168.1.17"
                clock.advance(300_000)
                main.runDue()
            }
            assertEquals("https://192.168.1.17:1443/websocket/api", ws().request().url.toString())
            listener().onFailure(ws(), refusal, null)
            assertNull("the fifth refusal, the first at the new ip", parks.parkedUntil(uid, "192.168.1.17", clock.now))
            clock.advance(300_000)
            main.runDue()
            repeat(3) {
                listener().onFailure(ws(), refusal, null)
                clock.advance(300_000)
                main.runDue()
            }
            assertNull("four at the new ip", parks.parkedUntil(uid, "192.168.1.17", clock.now))
            listener().onFailure(ws(), refusal, null)
            assertNotNull("five at the new ip park it", parks.parkedUntil(uid, "192.168.1.17", clock.now))
            parks.park(uid, 0, ip) // over, for the next round
        }
    }

    /** 53-c: a refused certificate is a refused connect (it won't change): five in a row park; its client is our uid's. */
    @Test
    fun `d53c - a refused certificate counts as a refused connect, its message never logged - other TLS failures don't park`() {
        socket.want(SonosSocket.Target(uid, network))
        assertEquals(listOf(ip to uid), clients)
        val refused = javax.net.ssl.SSLHandshakeException("TLS failed: CN=SECRET").apply {
            initCause(java.security.cert.CertificateException(SpeakerCertificateException("udn mismatch")))
        }
        repeat(4) {
            listener().onFailure(ws(), refused, null)
            clock.advance(60_000)
            main.runDue()
        }
        assertNull(parks.parkedUntil(uid, ip, clock.now))
        listener().onFailure(ws(), refused, null)
        assertNotNull("the fifth refused certificate", parks.parkedUntil(uid, ip, clock.now))
        assertTrue(logs.toString(), logs.any { "REFUSED: certificate refused, udn mismatch" in it })
        assertTrue("the platform's message is never logged", logs.none { "SECRET" in it })

        val other = "RINCON_00000000000001401"
        socket.want(SonosSocket.Target(other, network))
        assertEquals(ip to other, clients.last())
        repeat(6) {
            listener().onFailure(ws(), javax.net.ssl.SSLHandshakeException("reset"), null)
            clock.advance(400_000)
            main.runDue()
        }
        assertNull("another TLS failure backs off without a park", parks.parkedUntil(other, ip, clock.now))
    }

    /** qa-53c-code 2: a phone clock far off refuses every speaker's dates - backed off, never parked. */
    @Test
    fun `d53c - a certificate outside its dates backs off but never parks`() {
        socket.want(SonosSocket.Target(uid, network))
        val dates = javax.net.ssl.SSLHandshakeException("x").apply { initCause(SpeakerCertificateException(CERT_DATES)) }
        repeat(7) {
            listener().onFailure(ws(), dates, null)
            clock.advance(400_000)
            main.runDue()
        }
        assertNull(parks.parkedUntil(uid, ip, clock.now))
        assertEquals(8, opened.size)
        assertTrue(logs.toString(), logs.any { "OTHER: certificate refused, dates" in it })
    }

    @Test
    fun `socketWanted - opens when armed, closes at a disarm, a stop, the release, without Wi-Fi`() {
        assertTrue(socketWanted(armed = true, wifiNetwork = network, closed = false, uid = uid))
        assertFalse("the disarm, a stop (the session disarms)", socketWanted(false, network, false, uid))
        assertFalse("the hand-off and the release (closed)", socketWanted(true, network, true, uid))
        assertFalse("no Wi-Fi", socketWanted(true, null, false, uid))
        assertFalse("no uid", socketWanted(true, network, false, ""))
    }

    @Test
    fun `a change of the Wi-Fi network or of the uid closes the socket and opens it on the new one`() {
        healthyNow()
        val first = ws()
        socket.want(SonosSocket.Target(uid, Any())) // another Network (B's onAvailable before A's onLost)
        assertTrue(first.cancelled)
        assertEquals(2, opened.size)
        val second = ws()
        cachedIp = "192.168.1.17"
        socket.want(SonosSocket.Target("RINCON_00000000000001401", network)) // a follow re-targets
        assertTrue(second.cancelled)
        assertEquals("https://192.168.1.17:1443/websocket/api", ws().request().url.toString())
        socket.want(SonosSocket.Target("RINCON_00000000000001401", network))
        assertEquals("the same target: nothing new", 3, opened.size)
    }

    // -- design 151 §2 (AM-115): the cache's word redials --

    private val moved = "192.168.1.30"

    private fun fail(e: Exception = java.io.IOException("reset")) = listener().onFailure(ws(), e, null)

    /** The next delayed block's time, and the clock moved there with every block due run. */
    private fun next(): Long {
        val at = main.delayed.minOf { it.first }
        clock.advance(at - clock.now)
        main.runDue()
        return at
    }

    /** The wait last scheduled (an older one its token voided may still sit in the list). */
    private fun waitsFor(): Long = main.delayed.last().first - clock.now

    @Test
    fun `d151 at the 60 s step a moved ip dials at once and starts the delays over - the old wait never fires`() {
        socket.want(SonosSocket.Target(uid, network))
        socket.cacheChanged(uid, Seen(ip, 1.0)) // the collector's first value
        repeat(4) {
            fail()
            next()
        }
        fail()
        assertEquals("the 60 s step", 60_000L, waitsFor())
        socket.cacheChanged(uid, Seen(ip, 1.0))
        assertEquals("the same ip and stamp: nothing", 5, opened.size)
        clock.advance(5_000)
        cachedIp = moved
        socket.cacheChanged(uid, Seen(moved, 2.0))
        assertEquals("dialled at once", 6, opened.size)
        assertEquals("https://$moved:1443/websocket/api", ws().request().url.toString())
        clock.advance(60_000)
        main.runDue()
        assertEquals("the old wait never fires", 6, opened.size)
        fail(ConnectException("refused"))
        assertEquals("the new ip refused: 1 s", 1_000L, waitsFor())
    }

    @Test
    fun `d151 the same ip back after missed answers dials - the streak kept, the park still comes, the 60 s watch never`() {
        socket.want(SonosSocket.Target(uid, network))
        socket.cacheChanged(uid, Seen(ip, 1.0))
        repeat(4) {
            fail(ConnectException("refused"))
            if (it < 3) next()
        }
        clock.advance(1_000)
        socket.cacheChanged(uid, Seen(ip, 61.0)) // the group watch's next answer (qa L2)
        assertEquals("a stamp 60 s on is no reboot", 4, opened.size)
        socket.cacheChanged(uid, Seen(ip, 200.0)) // answers missed, then one again: back after a reboot at its address
        assertEquals(5, opened.size)
        fail(ConnectException("refused"))
        assertNotNull("five refusals park it all the same", parks.parkedUntil(uid, ip, clock.now))
        socket.cacheChanged(uid, Seen(ip, 400.0))
        assertEquals("parked at this ip: no dial", 5, opened.size)
    }

    @Test
    fun `d151 qa L3 after a gate refusal the old ip back in the cache dials`() {
        socket.want(SonosSocket.Target(uid, network))
        socket.cacheChanged(uid, Seen(ip, 1.0))
        fail()
        cachedIp = "93.184.215.14" // the cache named a public address meanwhile: the retry's gate refuses it
        next()
        assertEquals(1, opened.size)
        clock.advance(1_000)
        cachedIp = ip
        socket.cacheChanged(uid, Seen(ip, 2.0))
        assertEquals("the old ip back: dialled", 2, opened.size)
    }

    @Test
    fun `d151 the 1 s floor, an opening connect redialled, an open one kept, a refused ip never, a park at the old ip void`() {
        socket.want(SonosSocket.Target(uid, network))
        socket.cacheChanged(uid, Seen(ip, 1.0))
        val opening = ws()
        clock.advance(300)
        cachedIp = moved
        socket.cacheChanged(uid, Seen(moved, 2.0))
        assertTrue("the connect still opening at the old ip is cancelled", opening.cancelled)
        assertEquals("1 s after the last dial", 700L, waitsFor())
        assertEquals(1, opened.size)
        next()
        assertEquals(2, opened.size)
        assertEquals("https://$moved:1443/websocket/api", ws().request().url.toString())
        handshake()
        assertTrue(socket.healthy)
        socket.cacheChanged(uid, Seen("192.168.1.31", 3.0))
        assertFalse("an open socket stays", ws().cancelled)
        assertEquals(2, opened.size)

        // a public ip the gate refused is never dialled for that ip again; a private one then is
        socket.want(null)
        cachedIp = "93.184.215.14"
        socket.want(SonosSocket.Target(uid, network))
        socket.cacheChanged(uid, Seen("93.184.215.14", 4.0))
        clock.advance(2_000)
        main.runDue()
        assertEquals(2, opened.size)
        cachedIp = ip
        socket.cacheChanged(uid, Seen(ip, 5.0))
        assertEquals(3, opened.size)

        // parked at the old ip (an HTTP answer): the cache naming another dials it
        listener().onFailure(ws(), java.net.ProtocolException("Expected HTTP 101"), response(403))
        assertNotNull(parks.parkedUntil(uid, ip, clock.now))
        clock.advance(1_000)
        cachedIp = moved
        socket.cacheChanged(uid, Seen(moved, 6.0))
        assertEquals(4, opened.size)
        assertNull(parks.parkedUntil(uid, moved, clock.now))
    }

    @Test
    fun `d151 an ip flapping A-B-A within 5 minutes keeps its pace`() {
        socket.want(SonosSocket.Target(uid, network))
        socket.cacheChanged(uid, Seen(ip, 1.0))
        fail()
        next()
        fail()
        assertEquals(2_000L, waitsFor())
        clock.advance(1_000)
        cachedIp = moved
        socket.cacheChanged(uid, Seen(moved, 2.0))
        fail()
        assertEquals("B is new: the delays start over", 1_000L, waitsFor())
        clock.advance(1_000)
        cachedIp = ip
        socket.cacheChanged(uid, Seen(ip, 3.0))
        assertEquals(4, opened.size)
        fail()
        assertEquals("A was dialled 2 s ago: no fresh start", 2_000L, waitsFor())
    }

    @Test
    fun `a stale connection's word is dropped`() {
        healthyNow()
        val (oldWs, oldListener) = opened.last()
        socket.want(SonosSocket.Target(uid, Any()))
        events.clear()
        oldListener.onMessage(oldWs, "[{\"namespace\":\"playback:1\",\"groupId\":\"$uid:100\",\"type\":\"playbackStatus\"},{\"playbackState\":\"PLAYING\"}]")
        oldListener.onFailure(oldWs, java.io.IOException("late"), null)
        assertTrue(events.isEmpty())
        assertTrue("no retry for the old one", main.delayed.isEmpty())
    }
}
