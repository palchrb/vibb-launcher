package me.vibb.music.sonos

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import me.vibb.music.sonos.SonosFakes.zoneGroupState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Port of palchrb/vibb `tests/sonos_hold_scan.py` (`pipewire`; MIT, Copyright (c) 2026 palchrb): the
 * list fills itself - nobody answering serves the old rows at once, marked stale, with ONE SSDP
 * round behind them; a second ask while it runs starts nothing. Plus the cache file's rules
 * (`_load_cache`/`_save_cache`) and `pi/vibb/renderer.py`'s read/write.
 */
class SpeakerCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = scope.cancel()

    /** The household SSDP finds: Edith and Kjøkken, answering their topology on 192.168.1.x. */
    private val found = """<ZoneGroupState><ZoneGroups>
        <ZoneGroup Coordinator="RINCON_E"><ZoneGroupMember UUID="RINCON_E" Location="http://192.168.1.17:1400/xml/device_description.xml" ZoneName="Edith"/></ZoneGroup>
        <ZoneGroup Coordinator="RINCON_K"><ZoneGroupMember UUID="RINCON_K" Location="http://192.168.1.21:1400/xml/device_description.xml" ZoneName="Kjøkken"/></ZoneGroup>
        </ZoneGroups></ZoneGroupState>"""

    private inner class Rig {
        val cache = SpeakerCache(tmp.root.resolve("sonos.json"))
        val discovers = AtomicInteger()
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)

        /** Cached ips never answer; the SSDP round's speakers do. */
        val rooms = RoomDirectory(
            cache,
            { ip, _, _ -> if (ip.startsWith("192.168.1.") && discovers.get() > 0) found else throw SpeakerUnreachable("unreachable") },
            {
                discovers.incrementAndGet()
                started.countDown()
                gate.await(5, TimeUnit.SECONDS)
                listOf(SsdpHit("192.168.1.17", 1400), SsdpHit("192.168.1.21", 1400))
            },
            { HOME_LINK }, scope, System::currentTimeMillis,
        )

        fun waitForRound() {
            repeat(50) {
                if (!rooms.scanning) return
                Thread.sleep(100)
            }
        }
    }

    @Test
    fun `1 empty cache - an instant stale answer, one SSDP round behind it`() {
        val rig = Rig()
        val t0 = System.nanoTime()
        val view = rig.rooms.refresh()
        assertEquals(emptyList<Room>(), view.rooms)
        assertTrue(view.stale)
        assertTrue(view.scanning)
        assertTrue("the request must not wait for SSDP", System.nanoTime() - t0 < 2_000_000_000L)
        assertTrue("the round started", rig.started.await(5, TimeUnit.SECONDS))
        assertEquals(1, rig.discovers.get())
        rig.gate.countDown()
    }

    @Test
    fun `2 a second ask while scanning starts no second round`() {
        val rig = Rig()
        rig.rooms.refresh()
        val view = rig.rooms.refresh()
        assertTrue(view.scanning)
        assertFalse(rig.rooms.rescanInBackground())
        assertTrue(rig.started.await(5, TimeUnit.SECONDS))
        assertEquals(1, rig.discovers.get())
        rig.gate.countDown()
    }

    @Test
    fun `3 the round fills the cache, the plain read serves it, scanning is off`() {
        val rig = Rig()
        assertTrue("the sheet shows the round running", rig.rooms.refresh().scanning)
        assertTrue(rig.rooms.state.value.scanning)
        rig.gate.countDown()
        rig.waitForRound()
        assertEquals(
            "the rows refresh by themselves when the round ends (L3)",
            RoomsView(listOf(Room("Edith", "RINCON_E", listOf("RINCON_E" to "Edith")), Room("Kjøkken", "RINCON_K", listOf("RINCON_K" to "Kjøkken"))), stale = false, scanning = false),
            rig.rooms.state.value,
        )
        val view = rig.rooms.view()
        assertEquals(listOf("Edith", "Kjøkken"), view.rooms.map { it.label })
        assertFalse(view.scanning)
        assertEquals(1400, rig.cache.resolve("RINCON_E")!!.port)
        assertTrue("an SSDP round stamps fetched_at", rig.cache.load().fetchedAt != null)
    }

    @Test
    fun `4 cached rooms that stopped answering - kept, stale, one new round`() {
        val rig = Rig()
        rig.cache.seed(listOf(Zone("RINCON_E", "10.9.0.17", 1400, "Edith"), Zone("RINCON_K", "10.9.0.21", 1400, "Kjøkken")))
        val view = rig.rooms.refresh()
        assertTrue(view.stale)
        assertTrue("kept grey, and the round shows running", view.scanning)
        assertTrue(rig.rooms.state.value.scanning)
        assertEquals("old rows stay", listOf("Edith", "Kjøkken"), view.rooms.map { it.label })
        assertTrue("the round started", rig.started.await(5, TimeUnit.SECONDS))
        rig.gate.countDown()
        rig.waitForRound()
        assertEquals(1, rig.discovers.get())
        assertEquals("the round healed the ips", "192.168.1.17", rig.cache.resolve("RINCON_E")!!.ip)
        assertFalse("now the topology answers: not stale", rig.rooms.refresh().stale)
    }

    @Test
    fun `L4 - a scope cancelled before the round ran never wedges scanning`() {
        val dead = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply { cancel() }
        val rooms = RoomDirectory(
            SpeakerCache(tmp.root.resolve("sonos.json")), { _, _, _ -> throw SpeakerUnreachable("down") },
            { throw AssertionError("the round must not run in a cancelled scope") }, { HOME_LINK }, dead, System::currentTimeMillis,
        )
        assertTrue(rooms.rescanInBackground())
        repeat(50) { if (rooms.scanning) Thread.sleep(100) }
        assertFalse(rooms.scanning)
        assertFalse(rooms.state.value.scanning)
        assertTrue("not wedged: the next ask may start a round", rooms.rescanInBackground())
    }

    @Test
    fun `a garbage or missing file is an empty cache, a bad row is dropped`() {
        val file = tmp.root.resolve("sonos.json")
        assertEquals(SpeakerDoc(), SpeakerCache(file).load())
        file.writeText("{not json")
        assertEquals(SpeakerDoc(), SpeakerCache(file).load())
        file.writeText("""{"players": []}""")
        assertEquals(SpeakerDoc(), SpeakerCache(file).load())
        file.writeText("""{"players": {"RINCON_A": {"ip": "10.0.0.1", "name": "Stua", "seen_at": 1.5}, "RINCON_B": {"name": "no ip"}}, "groups": [{"coordinator": "RINCON_A", "members": ["RINCON_A"]}, 7], "topology_at": 2.0}""")
        val doc = SpeakerCache(file).load()
        assertEquals(mapOf("RINCON_A" to CachedPlayer("10.0.0.1", 1400, "Stua", 1.5)), doc.players)
        assertEquals(listOf(CachedGroup("RINCON_A", listOf("RINCON_A"))), doc.groups)
        assertEquals(2.0, doc.topologyAt!!, 0.0)
    }

    @Test
    fun `the file round-trips with vibb's keys and the port, written whole`() {
        val file = tmp.root.resolve("sonos.json")
        val cache = SpeakerCache(file, wallS = { 42.0 })
        cache.seed(listOf(Zone("RINCON_FAKE1401", "10.0.2.2", 1401, "Stua")))
        val text = file.readText()
        assertTrue(text, text.contains("\"seen_at\":42.0") && text.contains("\"port\":1401") && text.contains("\"fetched_at\":42.0"))
        assertEquals(CachedPlayer("10.0.2.2", 1401, "Stua", 42.0, "RINCON_FAKE1401"), SpeakerCache(file).resolve("RINCON_FAKE1401"))
        assertNull(cache.resolve("RINCON_OTHER"))
        assertEquals("no temp files left behind", listOf("sonos.json"), tmp.root.list()!!.toList())
        // The topology carries the speaker's own port (the fake's), so a refresh keeps it.
        cache.applyTopology(Topology.parse(zoneGroupState("zgs_wrapped.xml"))!!)
        assertEquals(1401, cache.resolve("RINCON_FAKE1401")!!.port)
    }

    @Test
    fun `d151 players - each write publishes every player's ip and stamp, read back from the file at start`() {
        val file = tmp.root.resolve("sonos.json")
        var now = 10.0
        val cache = SpeakerCache(file, wallS = { now })
        assertEquals(emptyMap<String, Seen>(), cache.players.value)
        val stua = Zone("RINCON_A", "192.168.1.16", 1400, "Stua")
        cache.applyTopology(Household(mapOf("RINCON_A" to stua), emptyList()))
        assertEquals(mapOf("RINCON_A" to Seen("192.168.1.16", 10.0)), cache.players.value)
        now = 70.0
        cache.applyTopology(Household(mapOf("RINCON_A" to stua.copy(ip = "192.168.1.30")), emptyList()))
        assertEquals("a DHCP move, a newer stamp", Seen("192.168.1.30", 70.0), cache.players.value["RINCON_A"])
        assertEquals("a new cache starts from the file", cache.players.value, SpeakerCache(file).players.value)
    }

    @Test
    fun `the resolver - the cached ip, the uid compared on the play path only`() {
        TinyHttp { TinyHttp.Response(200, SonosFakes.fixture("device_description.xml")) }.use { server ->
            val cache = SpeakerCache(tmp.root.resolve("sonos.json"))
            cache.seed(listOf(Zone("RINCON_STUA01400", "127.0.0.1", server.port, "Stua"), Zone("RINCON_MOVED", "127.0.0.1", server.port, "Bad")))
            val speakers = CachedSpeakers(cache, Soap(Soap.client()))
            assertEquals(server.port, speakers.speaker("RINCON_STUA01400", verify = true, budgetMs = null).port)
            try {
                speakers.speaker("RINCON_MOVED", verify = true, budgetMs = null)
                org.junit.Assert.fail("the ip now answers with another uid")
            } catch (e: UnknownUid) {
                assertEquals("RINCON_MOVED", e.uid)
            }
            val n = server.requests.size
            speakers.speaker("RINCON_MOVED", verify = false, budgetMs = null)
            assertEquals("the poll path never asks", n, server.requests.size)
            try {
                speakers.speaker("RINCON_NONE", verify = false, budgetMs = null)
                org.junit.Assert.fail()
            } catch (_: UnknownUid) {
            }
        }
        val cache = SpeakerCache(tmp.root.resolve("sonos2.json"))
        val closed = TinyHttp { TinyHttp.Response(200, "") }.let { it.close(); it.port }
        cache.seed(listOf(Zone("RINCON_DOWN", "127.0.0.1", closed, "Loft")))
        assertEquals("unreachable: left to the poller", "RINCON_DOWN", CachedSpeakers(cache, Soap(Soap.client())).speaker("RINCON_DOWN", verify = true, budgetMs = null).uid)
    }

    // pi/vibb/renderer.py

    @Test
    fun `renderer state - garbage or not sonos-with-uid is local, written tmp + rename`() {
        val file = tmp.root.resolve("renderer.json")
        assertEquals(RendererChoice.LOCAL_CHOICE, RendererChoice.read(file))
        file.writeText("garbage")
        assertEquals(RendererChoice.LOCAL_CHOICE, RendererChoice.read(file))
        file.writeText("""{"renderer": "sonos"}""")
        assertFalse(RendererChoice.read(file).sonos)
        val state = RendererChoice(RendererChoice.SONOS, "RINCON_A", "Stua", 12, "MKTT81008181", "x-sonos-http:series%3ax%3a1%3aMKTT81008181.unknown?sid=277&flags=0&sn=14", 25)
        RendererChoice.write(file, state)
        assertEquals(state, RendererChoice.read(file))
        assertTrue(file.readText().contains("\"entry_id\":12"))
        RendererChoice.write(file, RendererChoice.LOCAL_CHOICE)
        assertFalse(RendererChoice.read(file).sonos)
        assertEquals(listOf("renderer.json"), tmp.root.list()!!.toList())
    }

    @Test
    fun `d53 the busy look - every other row's coordinator asked within 1 s, PLAYING is busy, ours and a silent one never`() = kotlinx.coroutines.runBlocking {
        val cache = SpeakerCache(tmp.root.resolve("sonos.json"))
        cache.applyTopology(
            Household(
                mapOf(
                    "RINCON_S" to Zone("RINCON_S", "192.168.1.20", 1400, "Stua"), "RINCON_K" to Zone("RINCON_K", "192.168.1.21", 1400, "Kjøkken"),
                    "RINCON_B" to Zone("RINCON_B", "192.168.1.22", 1400, "Barnerommet"), "RINCON_L" to Zone("RINCON_L", "192.168.1.23", 1400, "Loft"),
                    "RINCON_O" to Zone("RINCON_O", "192.168.1.24", 1400, "Bad"),
                ),
                listOf(Group("RINCON_S", listOf("RINCON_S", "RINCON_K")), Group("RINCON_B", listOf("RINCON_B")), Group("RINCON_L", listOf("RINCON_L")), Group("RINCON_O", listOf("RINCON_O"))),
            ),
            network = HOME_LINK.key,
        )
        val asked = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, Long>>()
        val states = mapOf("192.168.1.20" to "PLAYING", "192.168.1.22" to "PLAYING", "192.168.1.23" to "STOPPED")
        val rooms = RoomDirectory(
            cache, { _, _, _ -> "" }, { emptyList() }, { HOME_LINK }, scope, System::currentTimeMillis,
            transportState = { ip, _, timeoutMs ->
                asked += ip to timeoutMs
                if (ip == "192.168.1.24") throw SpeakerUnreachable("off")
                states[ip]
            },
        )
        rooms.view()
        assertEquals(setOf("RINCON_B"), rooms.lookBusy("RINCON_S"))
        assertEquals(setOf("RINCON_B"), rooms.state.value.busy)
        assertEquals("our own row (and the member in it) is never asked", setOf("192.168.1.22", "192.168.1.23", "192.168.1.24"), asked.map { it.first }.toSet())
        assertTrue(asked.all { it.second == RoomDirectory.BUSY_PER_MS })
        // the next refresh keeps it until the next look; the sheet's opening clears it first (qa-53b-code 9)
        assertEquals(setOf("RINCON_B"), rooms.view().busy)
        rooms.clearBusy()
        assertTrue(rooms.state.value.busy.isEmpty())
    }

    @Test
    fun `P-L2 the report names the home's speakers only - by the scope, else the room last played on, else the most seen`() {
        var now = 1_000_000.0
        val cache = SpeakerCache(tmp.root.resolve("sonos.json")) { now }
        fun house(vararg uids: String) = Household(uids.associateWith { Zone(it, "10.0.0.${it.length}", 1400, "name $it") }, emptyList())
        val home = setOf("RINCON_H1", "RINCON_H2", "RINCON_H3")
        cache.applyTopology(house("RINCON_H1", "RINCON_H2"))
        now += 86_400.0
        cache.applyTopology(house("RINCON_H2", "RINCON_H3")) // a new speaker joins the home's key
        assertEquals("no scope, never played on a room: the household with the most fresh players", home, SpeakerCache.reportable(cache.load(), null, now).keys)
        now += 86_400.0
        cache.applyTopology(house("RINCON_F1", "RINCON_F2", "RINCON_F3", "RINCON_F4")) // a friend's bigger house
        assertEquals(setOf("RINCON_F1", "RINCON_F2", "RINCON_F3", "RINCON_F4"), SpeakerCache.reportable(cache.load(), null, now).keys)
        cache.markPlayed("RINCON_H2") // the kid plays on a home room: that household is the home
        assertEquals("RINCON_H2", cache.load().played)
        assertEquals("a foreign household is never reported", home, SpeakerCache.reportable(cache.load(), null, now).keys)
        assertEquals(home, SpeakerCache.reportable(cache.load(), emptyList(), now).keys)
        // the parent's scope names the home, whatever the phone played on
        cache.markPlayed("RINCON_F1")
        assertEquals(home, SpeakerCache.reportable(cache.load(), listOf("RINCON_H1"), now).keys)
        assertEquals("name RINCON_H1", SpeakerCache.reportable(cache.load(), listOf("RINCON_H1"), now)["RINCON_H1"])
        // L4: the home's rooms are named however old - the parent's picker never goes empty
        cache.markPlayed("RINCON_H3")
        assertEquals(home, SpeakerCache.reportable(cache.load(), null, now + 10 * SpeakerCache.REPORT_MAX_AGE_S).keys)
        // a cache from before the household key: what was seen in the last 30 days
        val old = SpeakerDoc(mapOf("RINCON_A" to CachedPlayer("10.0.0.2", seenAt = now), "RINCON_B" to CachedPlayer("10.0.0.3", seenAt = now - SpeakerCache.REPORT_MAX_AGE_S - 1)))
        assertEquals(setOf("RINCON_A"), SpeakerCache.reportable(old, null, now).keys)
        // the evidence is stamped where renderer.json records a room
        val write = me.vibb.music.Fixtures.moduleFile("src/main/java/me/vibb/music/sonos/SonosHome.kt").readText().substringAfter("fun write(choice: RendererChoice)").substringBefore("\n    }\n")
        assertTrue(write.contains("choice.uid?.takeIf { choice.sonos }?.let { uid -> runCatching { cache.markPlayed(uid) } }"))
    }
}
