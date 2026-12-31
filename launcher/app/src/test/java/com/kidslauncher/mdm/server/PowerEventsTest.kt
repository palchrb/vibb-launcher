package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.BatteryReport
import com.kidslauncher.mdm.server.dto.LocationPolicy
import com.kidslauncher.mdm.server.dto.PowerLocation
import com.kidslauncher.mdm.server.dto.PowerOff
import com.kidslauncher.mdm.server.dto.PowerOn
import com.kidslauncher.mdm.server.dto.PowerReport
import com.kidslauncher.mdm.zones.QueuedFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Design 38 §4: the phone's shutdown and start records - the restart flag, the boot record, the
 * kept shutdown resent with the next start (QA H1), the answer table, staleness, the prepared
 * client's key, the contract `power_report.json` (in `contracts/core/`, which
 * the server's `power::a_launcher_report_raises_both` posts) and the wiring by source.
 */
class PowerEventsTest {
    private val contract = javaClass.classLoader!!.getResource("power_report.json")!!.readText()

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_760_936_520_000L

    private fun off(atMs: Long = now - 3_600_000, boot: Int = 41) =
        PowerOff(atMs = atMs, bootCount = boot, battery = BatteryReport(3, charging = false, low = true), reboot = null)

    private fun on(atMs: Long = now - 60_000, boot: Int = 42) = PowerOn(atMs = atMs, bootCount = boot)

    @Test
    fun `the encoding is exactly the contract`() {
        val report = PowerReport(
            off = PowerOff(
                1_760_900_040_000, 41, BatteryReport(3, charging = false, low = true), reboot = false, reason = "userrequested",
                // Design 131: a Wi-Fi fix a satellite fix confirmed carries its check.
                location = PowerLocation(lat = 59.9139, lng = 10.7522, accuracyM = 35f, atMs = 1_760_899_800_000, provider = "vibb_wifi", check = "gnss"),
            ),
            on = PowerOn(1_760_936_520_000, 42, BatteryReport(11, charging = true, low = false), unlockedAtMs = 1_760_937_300_000),
        )
        assertEquals(contract.trimEnd(), ServerJson.encodeToString(PowerReport.serializer(), report))
        // Unknowns are left out, never sent as null.
        assertEquals("""{"on":{"at_ms":5,"boot_count":1}}""", ServerJson.encodeToString(PowerReport.serializer(), PowerReport(on = PowerOn(5, 1))))
    }

    @Test
    fun `the restart flag is never false for unknown`() {
        assertEquals(true, rebootOf(userspaceOnly = true, requested = null))
        assertEquals(true, rebootOf(userspaceOnly = true, requested = "0userrequested"))
        assertEquals(true, rebootOf(userspaceOnly = false, requested = "1"))
        assertEquals(false, rebootOf(userspaceOnly = false, requested = "0userrequested"))
        for (unknown in listOf(null, "", "battery", " 1")) assertNull(unknown, rebootOf(false, unknown))
        assertEquals("userrequested", reasonOf("0userrequested"))
        assertEquals("battery", reasonOf("0battery"))
        assertEquals("thermal-shutdown", reasonOf("0thermal-shutdown"))
        for (none in listOf(null, "", "1", "0 ", "battery", "2battery")) assertNull(none, reasonOf(none))
        assertEquals(64, reasonOf("0" + "x".repeat(100))!!.length)
    }

    @Test
    fun `a boot is recorded only for a new boot after a known one with a known count`() {
        val b = BatteryReport(60, charging = true, low = false)
        assertEquals(PowerOn(now - 40_000, 42, b), bootRecord(true, true, 42, now, 40_000, b))
        assertNull("a restart of the process in the same boot", bootRecord(false, true, 42, now, 40_000, b))
        assertNull("the first start of this build", bootRecord(true, false, 42, now, 40_000, b))
        assertNull("an unknown count is new at every start", bootRecord(true, true, -1, now, 40_000, b))
        assertEquals(0, bootRecord(true, true, 0, now, 1, null)!!.bootCount)
    }

    @Test
    fun `the kept shutdown goes with the next start, an unsent one alone`() {
        assertNull(uploadBody(PowerRecord(), 42, now, 1_000))
        // Unsent alone: sent; sent alone: kept, not sent again.
        assertEquals(PowerReport(off = off()), uploadBody(PowerRecord(off = off()), 41, now, 1_000))
        assertNull(uploadBody(PowerRecord(off = off(), offSent = true), 41, now, 1_000))
        // A start with a kept shutdown of an earlier boot (sent or not): both.
        for (sent in listOf(true, false)) {
            assertEquals(PowerReport(off = off(), on = on()), uploadBody(PowerRecord(off = off(), offSent = sent, on = on()), 50, now, 1_000))
        }
        assertEquals(PowerReport(on = on()), uploadBody(PowerRecord(on = on()), 50, now, 1_000))
        // A shutdown of the start's own boot isn't paired: an unsent one alone, a sent one nothing.
        val sameBoot = off(boot = 42)
        assertEquals(PowerReport(off = sameBoot), uploadBody(PowerRecord(off = sameBoot, on = on()), 42, now, 1_000))
        assertNull(uploadBody(PowerRecord(off = sameBoot, offSent = true, on = on()), 42, now, 1_000))
        // The start's instant recomputed while it is still its boot (NTP moved the clock).
        assertEquals(now - 5_000, uploadBody(PowerRecord(on = on()), 42, now, 5_000)!!.on!!.atMs)
        assertEquals(on().atMs, uploadBody(PowerRecord(on = on()), 43, now, 5_000)!!.on!!.atMs)
    }

    @Test
    fun `the answer table is pinEventsLeaveQueue's`() {
        val record = PowerRecord(off = off(), on = on())
        val body = PowerReport(off = off(), on = on())
        for (keep in listOf(null, 401, 404, 408, 429, 500, 503)) assertEquals("$keep", record, afterAnswer(record, body, keep))
        for (ok in listOf(200, 204)) assertEquals("$ok", PowerRecord(), afterAnswer(record, body, ok))
        for (drop in listOf(400, 413, 422)) assertEquals("$drop", PowerRecord(), afterAnswer(record, body, drop))
        // A 2xx for the shutdown alone marks it sent, keeps it for the next start's body.
        val alone = PowerRecord(off = off())
        assertEquals(PowerRecord(off = off(), offSent = true), afterAnswer(alone, PowerReport(off = off()), 204))
        assertEquals(PowerRecord(), afterAnswer(alone, PowerReport(off = off()), 400))
    }

    @Test
    fun `an answer keeps what was written meanwhile`() {
        // The shutdown receiver wrote a newer shutdown (this boot's) while the sync's POST ran.
        val newer = off(atMs = now - 1_000, boot = 42)
        val record = PowerRecord(off = newer, on = on())
        val body = PowerReport(off = off(), on = on())
        assertEquals(PowerRecord(off = newer), clearSent(record, body))
        assertEquals(PowerRecord(off = newer), dropSent(record, body))
        // A newer start (another boot) stays too; the sent start is matched by its boot, not its
        // recomputed instant.
        val nextBoot = on(boot = 43)
        assertEquals(PowerRecord(on = nextBoot), clearSent(PowerRecord(on = nextBoot), PowerReport(on = on())))
        assertEquals(PowerRecord(), clearSent(PowerRecord(on = on()), PowerReport(on = on(atMs = 7))))
        // A shutdown marked sent only when it is still the one sent.
        assertEquals(PowerRecord(off = newer), clearSent(PowerRecord(off = newer), PowerReport(off = off())))
    }

    @Test
    fun `seven days end a kept shutdown and a start`() {
        val old = now - POWER_STALE_MS - 1
        assertEquals(PowerRecord(), stale(PowerRecord(off = off(atMs = old), offSent = true, on = on(atMs = old)), now))
        val fresh = PowerRecord(off = off(atMs = now - POWER_STALE_MS), offSent = true, on = on())
        assertEquals(fresh, stale(fresh, now))
        assertEquals(PowerRecord(on = on()), stale(PowerRecord(off = off(atMs = now - 8 * day), offSent = true, on = on()), now))
        assertEquals(7 * day, POWER_STALE_MS)
    }

    @Test
    fun `a shutdown and a boot replace the kept ones`() {
        val record = PowerRecord(off = off(), offSent = true, on = on())
        assertEquals(PowerRecord(off = off(boot = 42), offSent = false, on = on()), withShutdown(record, off(boot = 42)))
        assertEquals(PowerRecord(off = off(), offSent = true, on = on(boot = 43)), withBoot(record, on(boot = 43)))
    }

    @Test
    fun `the record round-trips through the prefs' values`() {
        val full = PowerRecord(
            off = PowerOff(5, 41, BatteryReport(3, charging = false, low = true), reboot = false, reason = "battery"),
            offSent = true,
            on = PowerOn(9, 42, BatteryReport(60, charging = true, low = false), unlockedAtMs = 700_009),
        )
        for (record in listOf(full, PowerRecord(), PowerRecord(off = off()), PowerRecord(on = PowerOn(9, 42)))) {
            assertEquals(record, decodePowerRecord(encodePowerRecord(record)))
        }
        // Unknowns stay unknown: no reboot, no reason, no battery keys.
        val keys = encodePowerRecord(PowerRecord(off = PowerOff(5, 41))).keys
        assertEquals(setOf(PowerKeys.OFF_AT, PowerKeys.OFF_BOOT, PowerKeys.OFF_SENT), keys)
        // A part without its instant is none; a sent mark without a shutdown is nothing.
        assertEquals(PowerRecord(), decodePowerRecord(mapOf(PowerKeys.OFF_BOOT to 41, PowerKeys.OFF_SENT to true)))
    }

    /** 2026-10-25: the shutdown carries the newest fix already held - never under "Off", never a mock one. */
    @Test
    fun `the shutdown's position is the newest stored fix, or none`() {
        val fix = QueuedFix(59.9139, 10.7522, 25f, now - 600_000, provider = "fused")
        val regularly = LocationPolicy(mode = "interval", intervalMinutes = 30)
        val expected = PowerLocation(lat = 59.9139, lng = 10.7522, accuracyM = 25f, atMs = now - 600_000, provider = "fused")
        assertEquals(expected, shutdownLocation(fix, regularly))
        assertEquals(expected, shutdownLocation(fix, LocationPolicy(mode = "on_request", intervalMinutes = 30)))
        assertNull("no fix held", shutdownLocation(null, regularly))
        assertNull("location Off", shutdownLocation(fix, LocationPolicy(mode = "off", intervalMinutes = 30)))
        assertNull("no policy (not managed)", shutdownLocation(fix, null))
        assertNull("a mock fix (only a debug build keeps one)", shutdownLocation(fix.copy(mock = true), regularly))
        // Design 131: the fix's check rides along, never more than it had.
        assertEquals("link", shutdownLocation(fix.copy(provider = "vibb_wifi", check = "link"), regularly)?.check)
        assertNull(shutdownLocation(fix.copy(provider = "vibb_wifi"), regularly)?.check)
        // Unknowns are left out of the body.
        assertEquals(
            """{"at_ms":5,"boot_count":1,"location":{"lat":1.5,"lng":2.5,"at_ms":4}}""",
            ServerJson.encodeToString(PowerOff.serializer(), PowerOff(5, 1, location = PowerLocation(1.5, 2.5, atMs = 4))),
        )
    }

    /** The fix lives in CE storage, joined to its own shutdown only - never in the device-protected record. */
    @Test
    fun `the shutdown's fix stays out of the device-protected record`() {
        val location = PowerLocation(59.9, 10.7, 30f, now - 600_000, "gps")
        val shutdown = off().copy(location = location)
        assertEquals(encodePowerRecord(PowerRecord(off = off())), encodePowerRecord(PowerRecord(off = shutdown)))
        assertNull(decodePowerRecord(encodePowerRecord(PowerRecord(off = shutdown))).off!!.location)
        // Joined back for the upload, and sent with the next start.
        val stored = OffLocation(shutdown.atMs, shutdown.bootCount, location)
        val kept = decodePowerRecord(encodePowerRecord(PowerRecord(off = shutdown, offSent = true, on = on())))
        val joined = kept.copy(off = withOffLocation(kept.off, stored))
        assertEquals(location, uploadBody(joined, 42, now, 60_000)!!.off!!.location)
        // Another shutdown's fix never joins; none stored, none sent.
        assertNull(withOffLocation(off(atMs = now - 1), stored)!!.location)
        assertNull(withOffLocation(off(boot = 40), stored)!!.location)
        assertNull(withOffLocation(off(), null)!!.location)
        assertNull(withOffLocation(null, stored))
        // The copy goes with its shutdown.
        assertTrue(offLocationKept(stored, off()))
        assertFalse(offLocationKept(stored, null))
        assertFalse(offLocationKept(stored, off(atMs = now)))
        assertFalse(offLocationKept(null, off()))
        // By source: the shutdown reads the stored fix (never a fresh one) and keeps it before the
        // hold; the upload joins it and prunes the copy.
        val power = code("PowerEvents.kt")
        val shutdownCode = body(power, "fun onShutdown(")
        assertTrue("val newest = com.kidslauncher.mdm.places.WifiPlaces.newestKnownChecked(app)" in shutdownCode)
        assertTrue("shutdownLocation(newest, locationPolicy, age?.let { trustedNow - it })" in shutdownCode)
        assertFalse("currentLocation(" in power)
        assertTrue(shutdownCode.indexOf("saveOffLocation(app, off)") in 0 until shutdownCode.indexOf("receiver.goAsync()"))
        val upload = body(power, "suspend fun upload(")
        assertTrue("withOffLocation(record.off, stored)" in upload)
        assertEquals(2, Regex("""pruneOffLocation\(context, stored""").findAll(upload).count())
        // The sync tells the shutdown which location policy holds; init's cached read never
        // overwrites it - both under one lock (qa-last-position-code Q-6).
        assertTrue("PowerEvents.noteLocationPolicy(locationPolicy)" in code("MdmSyncWorker.kt"))
        for (writer in listOf("fun noteLocationPolicy(", "private fun noteCachedLocationPolicy(")) {
            assertTrue(writer, "synchronized(locationPolicyLock) {" in body(power, writer))
        }
        assertTrue("if (!locationPolicyNoted) locationPolicy = cached" in body(power, "private fun noteCachedLocationPolicy("))
        assertTrue("noteCachedLocationPolicy(enforcedLocationPolicy(currentPolicyDecision().policy))" in body(power, "fun init("))
        assertEquals(2, Regex("""locationPolicy = """).findAll(power).count())
    }

    /** Design 59 §3.9: the boot's first CE start stamps this boot's start once - "turned on 07:02 · unlocked 07:15". */
    @Test
    fun `the first CE start of a boot stamps its start with the unlock, once`() {
        val boot = PowerRecord(off = off(), offSent = true, on = on(boot = 42))
        val stamped = withUnlock(boot, firstCeStart = true, bootCount = 42, nowMs = now)
        assertEquals(boot.copy(on = on(boot = 42).copy(unlockedAtMs = now)), stamped)
        assertEquals("the first stamp stays", stamped, withUnlock(stamped, true, 42, now + 60_000))
        assertEquals("a later start of the boot (a crash, an update)", boot, withUnlock(boot, firstCeStart = false, bootCount = 42, nowMs = now))
        assertEquals("another boot's start", boot, withUnlock(boot, true, 43, now))
        assertEquals("no start recorded", PowerRecord(off = off()), withUnlock(PowerRecord(off = off()), true, 42, now))
        // It travels with the start, its instant recomputed.
        assertEquals(now, uploadBody(stamped, 42, now + 5, 5)!!.on!!.unlockedAtMs)
        // Wired right after decide's boot-count test, before the rest of the unlocked setup (the anchor's sync).
        val unlocked = code("Application.kt").substringAfter("private fun initUnlocked()").substringBefore("\n    }\n")
        val call = "PowerEvents.recordUnlock(this, com.kidslauncher.mdm.lock.AndroidLock.firstCeStartOfBoot)"
        assertTrue(unlocked.indexOf("PinLockRuntime.decide(this)") in 0 until unlocked.indexOf(call))
        assertTrue(unlocked.indexOf(call) < unlocked.indexOf("initRest()"))
    }

    @Test
    fun `the prepared client is rebuilt when the base URL, the token or the proxy change`() {
        val token = DeviceCredential.Bearer("FAKE-TOKEN")
        val key = clientKeyOf("https://kidphone.example", token, null)!!
        assertFalse(rebuildNeeded(key, clientKeyOf("https://kidphone.example", DeviceCredential.Bearer("FAKE-TOKEN"), null)))
        assertTrue("the proxy came up", rebuildNeeded(key, clientKeyOf("https://kidphone.example", token, "127.0.0.1:1055")))
        assertTrue(rebuildNeeded(key, clientKeyOf("https://other.example", token, null)))
        assertTrue(rebuildNeeded(key, clientKeyOf("https://kidphone.example", DeviceCredential.Bearer("FAKE-TOKEN-2"), null)))
        // Design 129: a key adopted is another credential - the prepared client signs with it.
        assertTrue(rebuildNeeded(key, clientKeyOf("https://kidphone.example", DeviceCredential.Key("k1", "device_key_1", "FAKE-TOKEN"), null)))
        assertTrue("design 76: the certificate check came on", rebuildNeeded(key, clientKeyOf("https://kidphone.example", token, null, pinned = true)))
        assertNull(clientKeyOf("https://kidphone.example", null, null))
        assertNull(clientKeyOf(null, token, null))
        assertTrue("unenrolled: dropped", rebuildNeeded(key, null))
        assertFalse(rebuildNeeded(null, null))
    }

    private val sources = listOf("src/main/java", "app/src/main/java").map(::File).first { it.isDirectory }

    private fun code(name: String): String = sources.walkTopDown().first { it.name == name }.readText()

    private fun body(code: String, start: String): String = code.substringAfter(start).substringBefore("\n    }\n")

    @Test
    fun `one shutdown receiver, the cover's writes first, each part caught`() {
        val all = sources.walkTopDown().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
        assertEquals("the process's one ACTION_SHUTDOWN receiver", 1, Regex("""IntentFilter\(Intent\.ACTION_SHUTDOWN\)""").findAll(all).count())
        val receiver = code("BootCover.kt").substringAfter("private val shutdownReceiver").substringBefore("\n    }\n")
        val cover = receiver.indexOf("coverAtShutdown(app)")
        val power = receiver.indexOf("PowerEvents.onShutdown(app, intent, this)")
        assertTrue(cover in 0 until power)
        // Design 59 §3.2: Android's restart line between the two, in a try of its own.
        val line = receiver.indexOf("AndroidLock.onShutdown(app)")
        assertTrue(line in cover until power)
        // Each in its own try/catch.
        assertEquals(5, Regex("""try \{""").findAll(receiver).count())
        // Design 164 A-D6 (code QA M2): the keyboards' unhide after the restart line, before the record's goAsync.
        val keyboards = receiver.indexOf("KeyboardRuntime.atShutdown(app)")
        assertTrue(keyboards in line until power)
        assertTrue(receiver.substring(cover, line).contains("} catch (e: Exception)"))
        assertTrue(receiver.substring(line, keyboards).contains("} catch (e: Exception)"))
        // Design 166 part 1: the status bar held for the next boot after the keyboards, before the record's goAsync.
        val hold = receiver.indexOf("LockTaskChrome.atShutdown(app)")
        assertTrue(hold in keyboards until power)
        assertTrue(receiver.substring(keyboards, hold).contains("} catch (e: Exception)"))
        assertTrue(receiver.substring(hold, power).contains("} catch (e: Exception)"))
        val atShutdown = code("LockTaskChrome.kt").substringAfter("fun atShutdown(").substringBefore("\n    }\n")
        assertTrue(atShutdown, atShutdown.indexOf("if (!LauncherPreferences.mdm().kioskEnabled()) return") in 0 until atShutdown.indexOf("dpm.setStatusBarDisabled(admin(context), true)"))
        assertTrue(receiver.substring(power).contains("} catch (e: Exception)"))
        // Code QA M1: a pass already running never hides or suspends a keyboard candidate again once shutting down -
        // the flag read in the loop, right before the writes.
        val loop = code("AppEnforcer.kt").substringAfter("for (packageName in installedPackages + plan.extraPackages) {")
        val keeps = loop.indexOf("com.kidslauncher.mdm.lock.BootCover.shuttingDown")
        assertTrue(keeps > 0 && keeps < loop.indexOf("if (!suspendCall && !hideCall) continue"))
        assertTrue("!(shutdownKeeps && shouldBeSuspended)" in loop && "!(shutdownKeeps && shouldBeHidden)" in loop)
        assertTrue(loop.indexOf("if (!suspendCall && !hideCall) continue") < loop.indexOf("dpm.setPackagesSuspended(admin, arrayOf(packageName), shouldBeSuspended)"))
        // The record committed before goAsync; finish() in a finally, also when the executor refuses.
        val shutdown = body(code("PowerEvents.kt"), "fun onShutdown(")
        assertTrue(shutdown.indexOf("update(app) { withShutdown(it, off) }") in 0 until shutdown.indexOf("receiver.goAsync()"))
        assertTrue(Regex("""\} finally \{\s+pending\.finish\(\)""").containsMatchIn(shutdown))
        assertEquals(2, Regex("""pending\.finish\(\)""").findAll(shutdown).count())
        // Every write of the record is a synchronous commit(), never apply(): at the shutdown an
        // apply() queued in a runtime receiver isn't waited for (qa-38-code L1 a).
        val update = body(code("PowerEvents.kt"), "private fun update(")
        assertTrue("if (!editor.commit())" in update)
        assertFalse(".apply()" in code("PowerEvents.kt"))
        // The boot cover's arm in the shared receiver stays synchronous (qa-38-code L1 c).
        val coverPart = body(code("BootCover.kt"), "private fun coverAtShutdown(")
        assertTrue("setEnabled(app, armed, \"shutdown\", synchronous = true)" in coverPart)
        // 2026-11-17: the arm with its boot and the arm before it, in one commit().
        assertTrue(Regex("""prefs\(app\)\.edit\(\)\s+\.putLong\(KEY_ARMED_AT, next\.atMs \?: 0L\)[\s\S]*?\.commit\(\)""").containsMatchIn(coverPart))
        assertFalse(".apply()" in coverPart)
        assertTrue("SHUTDOWN_POST_TIMEOUT_MS" in body(code("PowerEvents.kt"), "fun prepare("))
        assertEquals(3_000L, SHUTDOWN_POST_TIMEOUT_MS)
        assertTrue("callTimeout(it, TimeUnit.MILLISECONDS)" in code("MdmApi.kt"))
    }

    @Test
    fun `the boot record, the upload and the prepared client are wired`() {
        val app = code("Application.kt")
        val onCreate = app.substringAfter("override fun onCreate()").substringBefore("\n    }\n")
        // Main process only (after the boot cover's early return), right after the witness.
        assertTrue(onCreate.indexOf("return\n") < onCreate.indexOf("PowerEvents.recordBoot(this)"))
        assertTrue(onCreate.indexOf("BootWitness.record(this)") < onCreate.indexOf("PowerEvents.recordBoot(this)"))
        assertTrue("PowerEvents.init(this)" in app.substringAfter("private fun initRest("))
        val sync = code("MdmSyncWorker.kt")
        assertTrue(sync.indexOf("TsnetClient.connectFromPreferences(context)") < sync.indexOf("PowerEvents.prepare(context)"))
        assertTrue(sync.indexOf("ParentPinEvents.upload(context, api)") < sync.indexOf("PowerEvents.upload(context, api)"))
        // The proxy coming up or going rebuilds the client (QA N1).
        val tsnet = code("TsnetClient.kt")
        assertTrue("proxyChanged(before)" in tsnet.substringAfter("fun connect(").substringBefore("\n    }\n"))
        assertTrue("proxyChanged(before)" in tsnet.substringAfter("fun close(").substringBefore("\n    }\n"))
        assertTrue("TsnetClient.proxyListener = { prepareAsync(app) }" in code("PowerEvents.kt"))
        assertTrue("hadLastBoot = before.lastBoot != null" in code("BootWitness.kt"))
    }
}
