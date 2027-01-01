package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * PLAN "Fewer persistent notifications" (2026-10-21): the VPN drops its foreground state once the
 * filter is up and always-on ([vpnHoldsForeground], [VpnTunnelState]); a lost tunnel brings the
 * notification back and is retried inside the service (qa-lfix-notifs-code #1); the anchor keeps one
 * notification, "Vibb One" with no body. `startForeground` stays the first thing both services'
 * `onCreate` does (the API-34 rule, launcher/CLAUDE.md "Non-obvious gotchas").
 */
class QuietNotificationsTest {

    private fun file(path: String) = listOf(File(path), File("app/$path")).first { it.exists() }

    private fun source(name: String) = file("src/main/java/com/kidslauncher/mdm/server/$name").readText()

    /** The body of `fun <name>(...) {`, up to its closing brace at the same indent. */
    private fun body(text: String, signature: String): String {
        val start = text.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val indent = text.substring(text.lastIndexOf('\n', start) + 1, start)
        val open = text.indexOf("{\n", start) + 2
        return text.substring(open, text.indexOf("\n$indent}\n", open))
    }

    private fun statements(body: String) = body.lines().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("//") }

    /** A tunnel token: compared by identity, like the service's descriptors. */
    private class Fd

    /** The state of a started service: onCreate's startForeground done. */
    private fun started() = VpnTunnelState<Fd>().also { it.enteredForeground() }

    @Test
    fun `the VPN holds its foreground state unless the filter is up and always-on`() {
        assertFalse(vpnHoldsForeground(tunnelUp = true, alwaysOnIsOurs = true))
        // The filter down (establish failed, the read loop died): the notification comes back.
        assertTrue(vpnHoldsForeground(tunnelUp = false, alwaysOnIsOurs = true))
        // Up but not the always-on VPN yet (first launch before the first sync).
        assertTrue(vpnHoldsForeground(tunnelUp = true, alwaysOnIsOurs = false))
        assertTrue(vpnHoldsForeground(tunnelUp = false, alwaysOnIsOurs = false))
    }

    @Test
    fun `an established always-on tunnel drops the foreground state once`() {
        val state = started()
        // Before establish: nothing to drop, already foreground.
        assertEquals(VpnSettle.NONE, state.settle { true })
        state.established(Fd(), nowMs = 0)
        // Not always-on yet: held.
        assertEquals(VpnSettle.NONE, state.settle { false })
        assertTrue(state.foreground)
        assertEquals(VpnSettle.DROP, state.settle { true })
        assertFalse(state.foreground)
        assertEquals(VpnSettle.NONE, state.settle { true })
        // Always-on cleared while up (no revoke yet): taken back, and held only once entered.
        assertEquals(VpnSettle.ENTER, state.settle { false })
        assertEquals(VpnSettle.ENTER, state.settle { false })
        state.enteredForeground()
        assertEquals(VpnSettle.NONE, state.settle { false })
    }

    @Test
    fun `an always-on check that throws never drops the notification`() {
        val state = started()
        state.established(Fd(), nowMs = 0)
        assertEquals(VpnSettle.NONE, state.settle { throw IllegalStateException("binder") })
        assertTrue(state.foreground)
    }

    @Test
    fun `a stopped service settles nothing and starts as foreground again`() {
        val state = started()
        state.established(Fd(), nowMs = 0)
        assertEquals(VpnSettle.DROP, state.settle { true })
        assertEquals(VpnStartKind.PLAIN, vpnStartKind(state))
        val tunnel = state.tunnel
        assertEquals(tunnel, state.stop())
        assertTrue(state.stopped)
        assertNull(state.tunnel)
        assertEquals(VpnSettle.NONE, state.settle { false })
        assertFalse(state.retryDue())
        // A start after the stop must not be a plain one into a dying record.
        assertEquals(VpnStartKind.FOREGROUND, vpnStartKind(state))
        assertEquals(VpnStartKind.FOREGROUND, vpnStartKind(null))
    }

    @Test
    fun `any running instance gets a plain start, held in the foreground or not`() {
        val state = started()
        // Foreground (tunnel down, or not always-on yet): plain too - no notification re-posted.
        assertEquals(VpnStartKind.PLAIN, vpnStartKind(state))
        state.established(Fd(), nowMs = 0)
        state.settle { true }
        assertEquals(VpnStartKind.PLAIN, vpnStartKind(state))
    }

    @Test
    fun `a lost tunnel takes the notification back and is retried with a back-off`() {
        val state = started()
        val first = Fd()
        state.established(first, nowMs = 0)
        state.settle { true }
        assertFalse(state.foreground)
        assertEquals(5_000L, state.readLoopEnded(first, nowMs = 60_000))
        assertNull(state.tunnel)
        assertTrue(state.retryDue())
        assertEquals(VpnSettle.ENTER, state.settle { true })
        state.enteredForeground()
        // Failed retries double up to the cap.
        assertEquals(10_000L, state.retryFailed())
        assertEquals(20_000L, state.retryFailed())
        repeat(5) { state.retryFailed() }
        assertEquals(300_000L, state.retryFailed())
        assertEquals(300_000L, state.retryFailed())
        // Back up: no retry due; it drops again.
        val second = Fd()
        state.established(second, nowMs = 100_000)
        assertFalse(state.retryDue())
        assertEquals(VpnSettle.DROP, state.settle { true })
        // A tunnel that held less than 10 minutes keeps the back-off.
        assertEquals(300_000L, state.readLoopEnded(second, nowMs = 100_000 + 599_999))
        // One that held 10 minutes resets it.
        val third = Fd()
        state.established(third, nowMs = 1_000_000)
        assertEquals(5_000L, state.readLoopEnded(third, nowMs = 1_000_000 + 600_000))
    }

    @Test
    fun `a stale or stopped read loop changes nothing`() {
        val state = started()
        val old = Fd()
        val current = Fd()
        state.established(old, nowMs = 0)
        state.established(current, nowMs = 1)
        assertNull(state.readLoopEnded(old, nowMs = 2))
        assertTrue(state.tunnel === current)
        state.stop()
        assertNull(state.readLoopEnded(current, nowMs = 3))
    }

    @Test
    fun `startForeground stays first in both services' onCreate`() {
        for (name in listOf("KidVpnService.kt", "CommandListenerService.kt")) {
            val lines = statements(body(source(name), "override fun onCreate()"))
            assertEquals(name, "super.onCreate()", lines[0])
            assertTrue("$name: ${lines[1]}", lines[1].startsWith("startForeground("))
        }
        val create = statements(body(source("KidVpnService.kt"), "override fun onCreate()"))
        assertEquals("state.enteredForeground()", create[2])
        assertTrue("running = state" in create)
    }

    @Test
    fun `the VPN's lifecycle callbacks return at once - the list and the tunnel on the control thread`() {
        // Gate rc.4 finding 1: onCreate held the main thread in the list load and establish() past the ANR timeout.
        val vpn = source("KidVpnService.kt")
        val create = statements(body(vpn, "override fun onCreate()"))
        assertEquals("ctl.post { createOnControl() }", create.last())
        val onStart = statements(body(vpn, "override fun onStartCommand("))
        val callbacks = create + onStart + statements(body(vpn, "override fun onDestroy()")) +
            statements(body(vpn, "override fun onRevoke()"))
        for (slow in listOf("loadFromDisk", "establish(", "startVpn(", "reshape(", "watchNetwork(", "settleForeground(")) {
            assertTrue(slow, callbacks.none { slow in it && !it.startsWith("ctl.post") })
        }
        // The list before the tunnel, on the same thread: no query is classified against an empty list.
        val onControl = statements(body(vpn, "private fun createOnControl()"))
        assertEquals(listOf("if (destroyed) return", "DnsFilterEngine.loadFromDisk(applicationContext)"), onControl.take(2))
        assertEquals("if (wantedShape() != VpnShape.NONE) startVpn()", onControl.last())
        assertEquals(1, Regex("""DnsFilterEngine\.loadFromDisk\(""").findAll(vpn).count())
        // One control thread for every instance, never the main looper; the watcher's callbacks on it too.
        assertTrue("private val ctl = Handler(controlLooper())" in vpn)
        assertTrue("HandlerThread(\"vpn-control\")" in vpn)
        assertFalse("getMainLooper" in vpn)
        assertTrue("registerBestMatchingNetworkCallback(request, callback, ctl)" in vpn)
        // onDestroy clears the statics at once and leaves the close to the control thread, in order.
        val destroy = statements(body(vpn, "override fun onDestroy()"))
        assertTrue("if (running === state) running = null" in destroy)
        assertTrue("ctl.post { stopSelfCleanly() }" in destroy)
        // Work an instance posted before its onDestroy builds no tunnel.
        assertEquals("destroyed = true", destroy[0])
        assertEquals("if (destroyed) return", statements(body(vpn, "private fun startCommand("))[0])
        assertEquals("if (state.stopped || destroyed) return false", statements(body(vpn, "private fun startVpn()"))[0])
        assertEquals("if (state.stopped || destroyed) return", statements(body(vpn, "private fun reshape()"))[0])
        assertEquals("if (destroyed) return", statements(body(vpn, "private fun settleForeground()"))[0])
        val build = statements(body(vpn, "private fun establish("))
        assertEquals(build.indexOf("if (destroyed) return false") + 1, build.indexOf("val established = builder.establish()"))
        assertTrue(build.indexOf("if (destroyed) return false") > 0)
    }

    @Test
    fun `the service wires the state - starts, settles, read loop, loss, retry, stop`() {
        val vpn = source("KidVpnService.kt")
        // Exactly one stopForeground, on the state's DROP.
        assertEquals(1, Regex("""stopForeground\(""").findAll(vpn).count())
        val settle = body(vpn, "private fun settleForeground()")
        assertTrue("when (state.settle { isAlwaysOn })" in settle)
        assertTrue(Regex("""VpnSettle\.DROP -> \{\s*stopForeground\(STOP_FOREGROUND_REMOVE\)""").containsMatchIn(settle))
        assertTrue("VpnSettle.ENTER -> enterForeground()" in settle)
        assertEquals(listOf("if (answerForeground()) state.enteredForeground()"), statements(body(vpn, "private fun enterForeground()")))
        val answer = statements(body(vpn, "private fun answerForeground()"))
        assertEquals(listOf("startForeground(VPN_FILTER_NOTIFICATION_ID, buildNotification())", "true"), answer.take(2))
        // onStartCommand: the extra answered first, on main; the rest posted, settled last.
        val onStart = statements(body(vpn, "override fun onStartCommand("))
        assertEquals(
            listOf(
                "val answered = if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true) {",
                "answerForeground().also { foregroundStartsPending.updateAndGet { maxOf(it - 1, 0) } }",
            ),
            onStart.take(2),
        )
        assertEquals(listOf("ctl.post { startCommand(startId, answered) }", "return START_STICKY"), onStart.takeLast(2))
        val command = statements(body(vpn, "private fun startCommand("))
        assertEquals(listOf("if (destroyed) return", "if (answered) state.enteredForeground()"), command.take(2))
        assertEquals("settleForeground()", command.last())
        assertTrue("stopSelf(startId)" in command)
        // establish() records the tunnel in the state; nothing else holds it.
        assertTrue("state.established(established, SystemClock.elapsedRealtime())" in body(vpn, "private fun establish("))
        assertFalse(Regex("""\bpfd\b""").containsMatchIn(vpn))
        // The read loop: a thrown read and an end of stream both post tunnelLost(fd).
        val loop = body(vpn, "private fun readLoop(")
        assertEquals(2, Regex("""ctl\.post \{ tunnelLost\(fd\) \}""").findAll(loop).count())
        assertTrue(Regex("""if \(length < 0\) \{[^}]*ctl\.post \{ tunnelLost\(fd\) \}""").containsMatchIn(loop))
        assertTrue("if (length == 0) continue" in loop)
        // The loss goes through the state first, then settles and schedules the retry.
        val lost = statements(body(vpn, "private fun tunnelLost("))
        assertEquals(listOf("if (destroyed) return", "val retryMs = state.readLoopEnded(fd, SystemClock.elapsedRealtime()) ?: return"), lost.take(2))
        assertTrue("settleForeground()" in lost)
        assertTrue("scheduleRetry(retryMs)" in lost)
        val retry = statements(body(vpn, "private fun retryTunnel()"))
        // Design 116 (QA L1): a switch that ran arms its own retry; this one reschedules only when none ran.
        assertEquals(listOf("if (!state.retryDue()) return", "val switched = startVpn()", "settleForeground()"), retry.take(3))
        assertTrue("val nextMs = state.retryFailed()" in retry)
        assertTrue("scheduleRetry(nextMs)" in retry)
        // One chain at most: a new schedule replaces the pending retry.
        assertEquals(
            listOf("ctl.removeCallbacks(retry)", "ctl.postDelayed(retry, delayMs)"),
            statements(body(vpn, "private fun scheduleRetry(")),
        )
        // The stop: the state first; the revoke posts to the control thread.
        assertEquals("val fd = state.stop()", statements(body(vpn, "private fun stopSelfCleanly()"))[0])
        val revoke = body(vpn, "override fun onRevoke()")
        assertTrue(Regex("""ctl\.post \{\s*stopSelfCleanly\(\)\s*if \(vpnStopsNow\(created, foregroundStartsPending\.get\(\)\)\) stopSelf\(\)\s""").containsMatchIn(revoke))
        // Design 116 §3.1: revoked while the filter is wanted, the state is checked (the while-idle alarm armed).
        assertTrue("VpnFilterWatch.check(applicationContext, VpnFilterEvent.CHECK)" in revoke)
        assertTrue(statements(revoke).none { it.startsWith("super.onRevoke(") })
    }

    @Test
    fun `start sends a plain start whenever an instance runs, and the extra on the only foreground start`() {
        val vpn = source("KidVpnService.kt")
        val start = body(vpn, "fun start(context: Context)")
        assertTrue("if (vpnStartKind(running) == VpnStartKind.PLAIN) {" in start)
        assertTrue("context.startService(intent)" in start)
        assertEquals(1, Regex("""startForegroundService\(""").findAll(vpn).count())
        assertTrue("startForegroundService(context, intent.putExtra(EXTRA_FOREGROUND, true))" in start)
    }

    private fun strings(path: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file(path))
        val list = doc.getElementsByTagName("string")
        return (0 until list.length).map { list.item(it) as org.w3c.dom.Element }
            .associate { it.getAttribute("name") to it.textContent }
    }

    @Test
    fun `the anchor's notification is Vibb One with no body, in en and nb`() {
        for (path in listOf("src/main/res/values/strings.xml", "src/main/res/values-nb/strings.xml")) {
            val s = strings(path)
            assertEquals(path, "Vibb One", s["notification_listener_title"])
            assertFalse(path, "notification_listener_text" in s)
        }
        // Design r13 §2.2: the builder is AnchorNotice's; the plain notice (no budget) is the title alone.
        val build = body(source("AnchorNotice.kt"), "fun build(context: Context, time: TimePart)")
        assertTrue("null -> context.getString(R.string.notification_listener_title)" in build)
        assertTrue("the note is the only body", "noteText(context, time.note)?.let { builder.setContentText(it) }" in build)
        assertEquals(1, Regex("setContentText").findAll(build).count())
        assertTrue("NOTIFICATION_CHANNEL_LISTENER" in build)
        // Design 100 §2.3: the plain builder never asks to be shown at once (the panel normally replaces it at boot;
        // Android still shows one with an action at once, Q100-L2), and the anchor's start goes through the one poster.
        assertFalse("FOREGROUND_SERVICE_IMMEDIATE" in build || "setForegroundServiceBehavior" in build)
        assertTrue("startForeground(COMMAND_LISTENER_NOTIFICATION_ID, AnchorNotification.forStart(this))" in source("CommandListenerService.kt"))
        // D7: the anchor's channel is named "Vibb One", the name the kid reads in the long-press sheet.
        for (path in listOf("src/main/res/values/strings.xml", "src/main/res/values-nb/strings.xml")) {
            assertEquals(path, "Vibb One", strings(path)["notification_channel_listener"])
        }
    }

    @Test
    fun `the small icons - the Vibb mark on the panel and the rest, every ic_stat drawable literal`() {
        val main = "src/main/java/com/kidslauncher/mdm"
        fun code(path: String) = file("$main/$path").readText()
        for (path in listOf("shortcuts/ShortcutsNotification.kt", "server/AnchorNotice.kt", "play/PlayRuntime.kt", "server/LocateCommands.kt", "assistant/AssistantSetup.kt", "server/KidVpnService.kt")) {
            val icons = Regex("""setSmallIcon\(([^)]*)\)""").findAll(code(path)).map { it.groupValues[1] }.toList()
            assertEquals(path, listOf("R.drawable.ic_stat_vibb"), icons)
        }
        // M10: a theme attribute doesn't resolve in SystemUI (an empty disc), so a status icon has literal colours.
        val drawables = file("src/main/res/drawable").listFiles()!!.filter { it.name.startsWith("ic_stat_") }
        // Design 167 §6: Følg's notice shows Material Symbols' location_on (the one status icon that says what it is).
        assertEquals(setOf("ic_stat_vibb.xml", "ic_stat_follow.xml"), drawables.map { it.name }.toSet())
        assertTrue("R.drawable.ic_stat_follow" in code("follow/FollowService.kt"))
        for (drawable in drawables) assertFalse(drawable.name, Regex("""="\?""").containsMatchIn(drawable.readText()))
        // The app list's settings button keeps baseline_settings_24 (MIT code); the bug icon has no reader left.
        assertTrue(file("src/main/res/drawable/baseline_settings_24.xml").exists())
        assertFalse(listOf(File("src/main/res/drawable/baseline_bug_report_24.xml"), File("app/src/main/res/drawable/baseline_bug_report_24.xml")).any { it.exists() })
    }

    @Test
    fun `the VPN's notification says it is connecting, with no body, in en and nb`() {
        val en = strings("src/main/res/values/strings.xml")
        val nb = strings("src/main/res/values-nb/strings.xml")
        assertEquals("Content filter connecting…", en["notification_vpn_filter_title"])
        assertEquals("Innholdsfilteret kobler til …", nb["notification_vpn_filter_title"])
        assertFalse("notification_vpn_filter_text" in en)
        assertFalse("notification_vpn_filter_text" in nb)
        // An expression body: from the signature to its .build().
        val build = source("KidVpnService.kt").substringAfter("private fun buildNotification() =").substringBefore(".build()")
        assertTrue(".setContentTitle(getString(R.string.notification_vpn_filter_title))" in build)
        assertFalse("setContentText" in build)
    }

    @Test
    fun `a stop before the start is answered is left to the queued start`() {
        // Upstream c88216cfe0: stopService before startForeground crashes the launcher.
        assertFalse("not created yet", vpnStopsNow(created = false, foregroundStartsPending = 1))
        assertFalse("a foreground start into a running instance, unanswered", vpnStopsNow(created = true, foregroundStartsPending = 1))
        assertTrue(vpnStopsNow(created = true, foregroundStartsPending = 0))
        assertFalse("nothing runs, nothing queued", vpnStopsNow(created = false, foregroundStartsPending = 0))
        val service = source("KidVpnService.kt")
        val stop = body(service, "fun stop(context: Context)")
        assertTrue("if (vpnStopsNow(created, foregroundStartsPending.get())) {" in stop)
        // The queued start stops itself once answered (on main, before the post), before any tunnel.
        val onStart = statements(body(service, "override fun onStartCommand("))
        assertTrue(onStart.indexOf("answerForeground().also { foregroundStartsPending.updateAndGet { maxOf(it - 1, 0) } }") in 0 until
            onStart.indexOf("ctl.post { startCommand(startId, answered) }"))
        val command = statements(body(service, "private fun startCommand("))
        val check = command.indexOf("if (wantedShape() == VpnShape.NONE || state.stopped) {")
        assertTrue(check >= 0)
        assertTrue(check < command.indexOf("if (state.tunnel == null) startVpn() else reshape()"))
        assertTrue("if (wantedShape() != VpnShape.NONE) startVpn()" in body(service, "private fun createOnControl()"))
        // Code QA L1: a revoke's stopSelf() waits for an unanswered start the same way.
        assertTrue("if (vpnStopsNow(created, foregroundStartsPending.get())) stopSelf()" in body(service, "override fun onRevoke()"))
    }
}
