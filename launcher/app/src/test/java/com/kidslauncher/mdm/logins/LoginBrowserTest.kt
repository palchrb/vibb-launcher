package com.kidslauncher.mdm.logins

import com.kidslauncher.mdm.play.PlayState
import com.kidslauncher.mdm.server.ServerJson
import com.kidslauncher.mdm.server.computeEnforcementPlan
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design 102 Part B: Chrome only for logins - the typed bundles, the plan's rows, the tightening and the role, over
 * `login_rules.json` (the launcher's alone); design 119: the link gate's order, the login sites' match, the link's
 * target, the window's ends and the role repair. */
class LoginBrowserTest {
    private val rules = ServerJson.parseToJsonElement(javaClass.classLoader!!.getResource("login_rules.json")!!.readText()).jsonObject

    private fun rows(name: String) = rules.getValue(name).jsonArray.map { it.jsonObject }
    private fun JsonObject.name() = getValue("name").jsonPrimitive.content
    private fun strings(e: JsonElement?): List<String>? = e?.takeIf { it !is JsonNull }?.jsonArray?.map { it.jsonPrimitive.content }

    /** A plan value in its Bundle type, as the rows write it: `{"string": …}`, `{"int": …}` or `{"bool": …}`. */
    private fun typed(value: Any): JsonObject = when (value) {
        is String -> JsonObject(mapOf("string" to JsonPrimitive(value)))
        is Int -> JsonObject(mapOf("int" to JsonPrimitive(value)))
        is Boolean -> JsonObject(mapOf("bool" to JsonPrimitive(value)))
        else -> error("untyped $value")
    }

    @Test
    fun `the package is Chrome's and the bundles are typed as Chrome's schema`() {
        assertEquals("com.android.chrome", CHROME_PACKAGE)
        for (row in rows("bundles")) {
            val plan = browserConfigPlan(
                filterOn = row.getValue("filter_on").jsonPrimitive.boolean,
                lockdownHosts = strings(row["lockdown"]),
                installed = strings(row["installed"])!!.toSet(),
                managed = row.getValue("managed").jsonPrimitive.boolean,
            )
            val got = JsonObject(plan.mapValues { (_, values) -> JsonObject(values.mapValues { typed(it.value) }) })
            assertEquals(row.name(), row.getValue("expect"), got)
        }
    }

    @Test
    fun `the privacy keys the lockdown also sets have the lockdown's values (design 126 A3)`() {
        val lockdown = chromeLockdown(listOf())
        val shared = CHROME_PRIVACY.keys intersect lockdown.keys
        assertEquals(setOf(ChromePolicy.BROWSER_SIGNIN, ChromePolicy.SEARCH_SUGGEST), shared)
        for (key in shared) assertEquals(key, lockdown[key], CHROME_PRIVACY[key])
    }

    @Test
    fun `the plan's rows`() {
        val controllable = listOf("me.vibb.launcher", CHROME_PACKAGE, "org.example.game")
        for (row in rows("plans")) {
            val plan = computeEnforcementPlan(
                strings(row["allowlist"]), true, 0, row["override"]?.jsonPrimitive?.boolean == true, controllable, "me.vibb.launcher", null,
                scheduleLocked = row.getValue("locked").jsonPrimitive.boolean,
                playState = PlayState(updateWindow = row["update_window"]?.jsonPrimitive?.boolean == true),
                loginBrowser = CHROME_PACKAGE.takeIf { row.getValue("role_ready").jsonPrimitive.boolean },
                loginWindowOpen = row.getValue("window_open").jsonPrimitive.boolean,
                blockActivityStart = row["block"]?.jsonPrimitive?.boolean == true,
                loginModeOpen = row["mode_open"]?.jsonPrimitive?.boolean == true,
            )
            assertEquals(row.name(), row.getValue("hidden").jsonPrimitive.boolean, CHROME_PACKAGE in plan.hide)
            assertEquals(row.name(), row.getValue("suspended").jsonPrimitive.boolean, CHROME_PACKAGE in plan.suspend)
            assertEquals(row.name(), row.getValue("pinned").jsonPrimitive.boolean, CHROME_PACKAGE in plan.kioskPackages.orEmpty())
            // Design 156 D13: Play services for the mode's minutes only; the Play Store never.
            row["gms_pinned"]?.let { assertEquals(row.name(), it.jsonPrimitive.boolean, "com.google.android.gms" in plan.kioskPackages.orEmpty()) }
            assertFalse(row.name(), "com.android.vending" in plan.kioskPackages.orEmpty())
        }
    }

    /** Design 156 §5: every `mode` row through [loginModeStep] (open, the late delivery, the belt, the spent grant, D9's
     * wait, extend, revoked, timeout, rule, stale). */
    @Test
    fun `the login mode's steps`() {
        for (row in rows("mode")) {
            val record = row["record"]?.takeIf { it !is JsonNull }?.jsonObject?.let {
                ModeRecord(it.long("grant"), it.long("opened"), 1_793_999_000_000L, it.long("ends"), it.getValue("boot").jsonPrimitive.int, it.getValue("process").jsonPrimitive.content)
            }
            val grant = row["grant"]?.takeIf { it !is JsonNull }?.let { ServerJson.decodeFromJsonElement(ModeGrant.serializer(), it) }
            val step = loginModeStep(
                record, grant, row["spent"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long,
                row.getValue("allowed").jsonPrimitive.boolean, row.getValue("rule_ends").jsonPrimitive.boolean,
                1_000_000L, 1_794_000_000_000L, row["trusted_ms"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long,
                row.getValue("boot").jsonPrimitive.int, row.getValue("process").jsonPrimitive.content,
            )
            val (word, ends) = when (step) {
                ModeStep.None -> "none" to null
                is ModeStep.Open -> "open" to step.record.endsElapsed
                is ModeStep.Extend -> "extend" to step.record.endsElapsed
                is ModeStep.End -> "end:${step.end}" to null
            }
            assertEquals(row.name(), row.getValue("step").jsonPrimitive.content, word)
            row["ends"]?.let { assertEquals(row.name(), it.jsonPrimitive.long, ends) }
        }
    }

    /** Design 156 D1: two records - an end hides Chrome only while the other isn't open (and no pause has every app
     * out); either record keeps the Custom Tabs stub off. */
    @Test
    fun `two records - each end leaves Chrome out while the other is open`() {
        assertTrue(chromeHiddenAtEnd(otherOpen = false, lifted = false))
        assertFalse("a link end inside the mode", chromeHiddenAtEnd(otherOpen = true, lifted = false))
        assertFalse("a pause has every app out", chromeHiddenAtEnd(otherOpen = false, lifted = true))
        assertFalse(customTabsStubOn(gateLock = true, LoginRole.On(listOf("login.example")), windowOpen = true))
        assertTrue(loginModeAllowed(false, true, true, false, false, true))
        assertFalse("a pause", loginModeAllowed(false, true, true, false, true, true))
        assertFalse("Vibb One not the browser", loginModeAllowed(false, true, true, false, false, false))
    }

    /**
     * A model of how Chrome weighs `URLBlocklist` against `URLAllowlist` (Chrome Enterprise help, "URL blocklist filter
     * format"): of the filters matching the host - a leading dot that host only, else it and its subdomains, `*` any -
     * those with the longest host; scheme and port must match; of those the longest path prefix; an allow wins a tie;
     * no filter at a host, the host loses its left-most label and the search goes on; nothing matches: allowed.
     */
    private fun chromeAllows(blocklist: List<String>, allowlist: List<String>, url: String): Boolean {
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") {
            // Only `scheme://*` filters name another scheme (`chrome://*`).
            return allowlist.any { it == "$scheme://*" } || blocklist.none { it == "$scheme://*" }
        }
        val u = webUrlOf(url) ?: return false
        data class Filter(val host: String, val exact: Boolean, val port: Int?, val path: String, val allow: Boolean)
        fun parse(entry: String, allow: Boolean): Filter? {
            if (entry == "*") return Filter("", false, null, "", allow)
            if ("://" in entry) return null
            val exact = entry.startsWith('.')
            val rest = entry.removePrefix(".")
            val slash = rest.indexOf('/')
            val authority = if (slash >= 0) rest.substring(0, slash) else rest
            val port = authority.substringAfter(':', "").toIntOrNull()
            return Filter(authority.substringBefore(':').lowercase(), exact, port, if (slash >= 0) rest.substring(slash) else "", allow)
        }
        val filters = blocklist.mapNotNull { parse(it, false) } + allowlist.mapNotNull { parse(it, true) }
        var host = u.host
        while (true) {
            val atHost = filters.filter {
                it.host == host && (!it.exact || host == u.host) && (it.port == null || it.port == u.port) && u.path.startsWith(it.path)
            }
            if (atHost.isNotEmpty()) {
                val longest = atHost.maxOf { it.path.length }
                return atHost.filter { it.path.length == longest }.any { it.allow }
            }
            if (host.isEmpty()) return true
            host = if ('.' in host) host.substringAfter('.') else ""
        }
    }

    /** PLAN "Captchas in the login window": the fixed set in every lockdown, each an entry as the PWA's rule takes it,
     * every captcha frame passes and no Google search or other page of those companies does (read as Chrome reads
     * `URLAllowlist`, [loginLinkMatches]); never a login link for the gate, never in Meldinger's plan. */
    @Test
    fun `the captcha set passes the captchas' frames and nothing else`() {
        val captcha = rules.getValue("captcha").jsonObject
        assertEquals(strings(captcha["paths"]), LOGIN_CAPTCHA_PATHS)
        for (path in LOGIN_CAPTCHA_PATHS) assertEquals(path, path, loginEntry(path))
        for (url in strings(captcha["frames"])!!) assertTrue(url, loginLinkMatchesAny(LOGIN_CAPTCHA_PATHS, url))
        for (url in strings(captcha["blocked"])!!) assertFalse(url, loginLinkMatchesAny(LOGIN_CAPTCHA_PATHS, url))
        // Code QA L1: hCaptcha's and Arkose's own sites stay closed - with both lists, as Chrome weighs them.
        assertEquals(strings(captcha["blocks"]), LOGIN_CAPTCHA_BLOCKS)
        val blocklist = CHROME_BLOCKLIST + LOGIN_CAPTCHA_BLOCKS
        val allowlist = chromeAllowlist(listOf("accounts.example.org"))
        for (row in captcha.getValue("chrome").jsonArray.map { it.jsonObject }) {
            val url = row.getValue("url").jsonPrimitive.content
            assertEquals(url, row.getValue("allowed").jsonPrimitive.boolean, chromeAllows(blocklist, allowlist, url))
        }
        for (url in strings(captcha["frames"])!!) assertTrue(url, chromeAllows(blocklist, allowlist, url))
        for (url in strings(captcha["blocked"])!!) assertFalse(url, chromeAllows(blocklist, allowlist, url))
        // Code QA L2: what is written and compared is the whole allowlist, the parent's sites first, each once.
        assertEquals(listOf("www.recaptcha.net/recaptcha") + (LOGIN_CAPTCHA_PATHS - "www.recaptcha.net/recaptcha"), chromeAllowlist(listOf("www.recaptcha.net/recaptcha")))
        assertTrue(chromeTightened(chromeAllowlist(emptyList()), chromeAllowlist(emptyList()).drop(1)))
        val config = java.io.File(listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }, "com/kidslauncher/mdm/server/BrowserConfig.kt").readText()
        assertTrue("written = lockdown?.let { com.kidslauncher.mdm.logins.chromeAllowlist(it) }" in config)
        assertTrue("chromeTightened(old, written)" in config)
        assertTrue(".putString(KEY_WRITTEN, written?.let" in config)
        // Only Chrome's bundle uses it: the gate's login match reads the policy's sites alone.
        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }
        val users = src.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") && "LOGIN_CAPTCHA_PATHS" in it.readText() }
        assertEquals(listOf("LoginBrowser.kt"), users.map { it.name }.toList())
    }

    @Test
    fun `a tightening is a set difference or the lockdown coming back`() {
        for (row in rows("tighten")) {
            assertEquals(row.name(), row.getValue("tightened").jsonPrimitive.boolean, chromeTightened(strings(row["old"]), strings(row["new"])))
        }
    }

    @Test
    fun `the role from the policy and the allowlist, and never on the lists`() {
        for (row in rows("roles")) {
            val policy = row["policy"]?.takeIf { it !is JsonNull }?.let { ServerJson.decodeFromJsonElement(LoginBrowserPolicy.serializer(), it) }
            val role = loginRoleOf(policy, strings(row["allowlist"]))
            val name = when (role) {
                LoginRole.Off -> "off"
                LoginRole.WrongPackage -> "wrong_package"
                is LoginRole.On -> "on"
            }
            assertEquals(row.name(), row.getValue("role").jsonPrimitive.content, name)
            assertEquals(row.name(), strings(row["hosts"]), (role as? LoginRole.On)?.hosts)
        }
        assertFalse(loginRoleListable(CHROME_PACKAGE, CHROME_PACKAGE))
        assertTrue(loginRoleListable(CHROME_PACKAGE, null))
        assertTrue(loginRoleListable("org.example.game", CHROME_PACKAGE))
        // D13: cleared once, and again only after a free phase forgot the record.
        assertTrue(chromeClearDue(roleOn = true, cleared = false))
        assertFalse(chromeClearDue(roleOn = true, cleared = true))
        assertFalse(chromeClearDue(roleOn = false, cleared = false))
    }

    private fun str(e: JsonElement?): String? = e?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
    private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean
    private fun JsonObject.long(key: String) = getValue(key).jsonPrimitive.long

    @Test
    fun `the gate's order`() {
        for (row in rows("gate")) {
            val step = linkGatePlan(
                GateInput(
                    locked = row.bool("locked"),
                    paused = row.bool("paused"),
                    pauseBrowser = str(row["pause_browser"]),
                    mapLink = row.bool("map"),
                    roleReady = row.bool("role_ready"),
                    roleHeld = row.bool("role_held"),
                    fromMessages = row.bool("from_messages"),
                    loginMatch = row.bool("login_match"),
                    target = str(row["target"]),
                    freeBrowser = str(row["free_browser"]),
                    updateWindow = row["update_window"]?.jsonPrimitive?.boolean == true,
                ),
            )
            val (name, pkg, refused) = when (step) {
                GateStep.Nothing -> Triple("nothing", null, null)
                GateStep.Map -> Triple("map", null, null)
                GateStep.Login -> Triple("login", null, null)
                is GateStep.Browser -> Triple("browser", step.pkg, null)
                is GateStep.App -> Triple("app", step.pkg, null)
                is GateStep.Note -> Triple("note", null, step.refused)
            }
            assertEquals(row.name(), row.getValue("step").jsonPrimitive.content, name)
            assertEquals(row.name(), str(row["pkg"]), pkg)
            assertEquals(row.name(), row["refused"]?.jsonPrimitive?.boolean, refused)
        }
    }

    @Test
    fun `a login site matches as Chrome's allowlist reads it`() {
        for (row in rows("link_match")) {
            val entry = row.getValue("entry").jsonPrimitive.content
            val url = row.getValue("url").jsonPrimitive.content
            assertEquals("$entry $url", row.bool("match"), loginLinkMatches(entry, url))
        }
        assertTrue(loginLinkMatchesAny(listOf("idp.feide.no", "accounts.google.com"), "https://accounts.google.com/x"))
        assertFalse(loginLinkMatchesAny(emptyList(), "https://accounts.google.com/x"))
    }

    @Test
    fun `the link's target`() {
        for (row in rows("target")) {
            val allowed = strings(row["allowed"])?.toSet()
            val got = linkTargetOf(
                str(row["approved"]), strings(row["declaring"])!!, allowed, row.bool("locked"), "me.vibb.launcher",
                strings(row["browsers"])!!.toSet(),
            )
            assertEquals(row.name(), str(row["target"]), got)
        }
    }

    private fun record(e: JsonElement?): WindowRecord? =
        e?.takeIf { it !is JsonNull }?.let { ServerJson.decodeFromJsonElement(WindowRecord.serializer(), it) }

    @Test
    fun `each end of a login window, the grace and its cancel`() {
        for (row in rows("window")) {
            val event = WindowEvent.valueOf(row.getValue("event").jsonPrimitive.content.uppercase())
            val grace = row["grace_since"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long
            val closed = row["closed_since"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long
            val step = loginWindowStep(
                record(row["record"]), grace, event, row.long("now"), row.getValue("boot").jsonPrimitive.int,
                row.getValue("process").jsonPrimitive.content, closed,
            )
            assertEquals(row.name(), str(row["end"]), step.end)
            assertEquals(row.name(), row["grace_after"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long, step.graceSince)
            assertEquals(row.name(), row["closed_after"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long, step.closedSince)
        }
        for (row in rows("window_open")) {
            val opened = windowOpenRecord(
                record(row["existing"]), row.long("now"), 1_794_000_100_000L, row.getValue("boot").jsonPrimitive.int,
                row.getValue("process").jsonPrimitive.content, session = true,
            )
            assertEquals(row.name(), row.long("opened_elapsed"), opened.openedElapsed)
        }
        // The timer: the ceiling, or the grace's end when sooner.
        val rec = WindowRecord(1_000_000, 0, 7, "p", true)
        assertEquals(1_300_000L, windowDeadline(rec, null))
        assertEquals(1_100_000L, windowDeadline(rec, 1_040_000))
        assertEquals(1_300_000L, windowDeadline(rec, 1_280_000))
        // Rev 4: the close grace's end, the ceiling still first.
        assertEquals(1_150_000L, windowDeadline(rec, null, 1_030_000))
        assertEquals(1_300_000L, windowDeadline(rec, null, 1_250_000))
        assertEquals(300_000L, LOGIN_WINDOW_MAX_MS)
        assertEquals(60_000L, LOGIN_TAB_GRACE_MS)
        assertEquals(120_000L, LOGIN_CLOSE_GRACE_MS)
    }

    @Test
    fun `the role repair, at most once an hour and at once after a pause`() {
        val now = 1_794_000_000_000L
        for (row in rows("order")) {
            val ago = row["last_nudge_ago_ms"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long
            val due = roleRepairDue(
                row.bool("gate_on"), row.bool("just_enabled"), row.bool("chrome_visible"), row.bool("role_held"),
                ago?.let { now - it }, now, row.bool("pause_ended"),
            )
            assertEquals(row.name(), row.bool("due"), due)
        }
    }

    /** M1: in the apply Chrome is hidden first (the package loop, the role's hide step under the window's lock), and
     * only then is the gate switched and the role repaired; the gate's PPA is the re-seat's last (L4). */
    @Test
    fun `the apply hides Chrome before it enables the gate`() {
        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }
        val enforcer = java.io.File(src, "com/kidslauncher/mdm/server/AppEnforcer.kt").readText()
        val apply = enforcer.substringAfter("private fun applyHeld(").substringBefore("\n    }\n")
        val hide = apply.indexOf("LoginWindow.chromeStep(context, dpm, admin, playState.updateWindow)")
        val gate = apply.indexOf("LinkGateRuntime.afterLoop(")
        assertTrue(hide in 0 until gate)
        assertTrue(apply.indexOf("LoginWindow.duringApply(") in 0 until apply.indexOf("loginWindowOpen = loginWindowOpen"))
    }

    /** Design 119b D3: the Custom Tabs stub only while the gate holds and the login role is on; rev 3: never while a login
     * window is open. */
    @Test
    fun `the Custom Tabs stub is on with the gate's lock and the login role, off in a window`() {
        for (row in rows("stub")) {
            val role = when (val r = row.getValue("role").jsonPrimitive.content) {
                "on" -> LoginRole.On(listOf("login.example"))
                "off" -> LoginRole.Off
                "package" -> LoginRole.WrongPackage
                else -> error(r)
            }
            assertEquals(row.name(), row.bool("stub"), customTabsStubOn(row.bool("gate_lock"), role, row.bool("window")))
        }
    }

    /** D3: `afterLoop` switches the gate and the stub in one `setComponentEnabledSettings` call (one role hash change, the
     * stub never on with the gate off), from the apply's gate lock and login role, with the window read under its lock
     * (rev 3). */
    @Test
    fun `the gate and the stub are switched in one call`() {
        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }
        val runtime = java.io.File(src, "com/kidslauncher/mdm/logins/LinkGateRuntime.kt").readText()
        val after = runtime.substringAfter("fun afterLoop(").substringBefore("\n    }\n")
        assertEquals(1, Regex("setComponentEnabledSettings\\(").findAll(after).count())
        assertFalse(after.contains("setComponentEnabledSetting(component(context)"))
        val locked = after.substringAfter("LoginWindow.underLock(context) { windowOpen ->")
        assertTrue(locked.contains("val stub = customTabsStubOn(gateLock, role, windowOpen) && gateOn"))
        assertTrue(locked.contains("setComponentEnabledSettings("))
        val enforcer = java.io.File(src, "com/kidslauncher/mdm/server/AppEnforcer.kt").readText()
        assertTrue(enforcer.contains("gateLock = gateLock, role = loginRole,"))
    }

    /** Rev 3 (§10): the window's opening turns the stub off under its lock, before the gate starts the tab (no retry can
     * come first); an end outside the apply turns it back at once, unless a new window opened; the apply's own ends leave
     * it to `afterLoop`. */
    @Test
    fun `a login window switches the stub off and back`() {
        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }
        val window = java.io.File(src, "com/kidslauncher/mdm/logins/LoginWindow.kt").readText()
        val open = window.substringAfter("fun open(").substringBefore("\n    }\n")
        val underLock = open.substringAfter("synchronized(lock) {").substringBefore("\n        }\n")
        assertTrue(underLock.indexOf("setApplicationHidden(admin(context), CHROME_PACKAGE, false)") in 0 until
            underLock.indexOf("if (ok) LinkGateRuntime.switchStub(context, on = false)"))
        val step = window.substringAfter("private fun step(").substringBefore("\n    }\n")
        // Code QA nit: last, after the end's bookkeeping.
        assertTrue(step.trimEnd().endsWith("if (!fromApply) stubAfterWindow(context)"))
        val restore = window.substringAfter("private fun stubAfterWindow(context: Context) {").substringBefore("\n    }\n")
        // Code QA L1: the rule read and the switch both under the window's lock; the whole in a try.
        val locked = restore.substringAfter("synchronized(lock) {")
        assertTrue(restore.trimStart().startsWith("try {"))
        assertTrue(locked.indexOf("if (!openLocked(context)) {") in 0 until
            locked.indexOf("val on = customTabsStubOn(LinkGateRuntime.enabled(context) && !liftedNow(), LinkGateRuntime.loginRole(), windowOpen = false)"))
        assertTrue(locked.contains("LinkGateRuntime.switchStub(context, on)"))
        // Code QA nit: the stub is never switched on with the gate off.
        val runtime = java.io.File(src, "com/kidslauncher/mdm/logins/LinkGateRuntime.kt").readText()
        val switch = runtime.substringAfter("fun switchStub(").substringBefore("\n    }\n")
        assertTrue(switch.contains("val state = if (on && enabled(context)) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED"))
        assertTrue(window.contains("step(context.applicationContext, if (ruleEnds) WindowEvent.RULE else WindowEvent.CHECK, fromApply = true)"))
        // Design 156: the apply's own end steps the link window from the apply, then ends the mode from it too.
        val eventNow = window.substringAfter("fun eventNow(context: Context, event: WindowEvent) {").substringBefore("\n    }\n")
        assertTrue(eventNow.contains("step(context.applicationContext, event, fromApply = true)"))
        assertTrue(eventNow.contains("endMode(context.applicationContext, \"rule\", fromApply = true)"))
        // The gate's tab starts only after open() returned (the stub is off by then).
        val gate = java.io.File(src, "com/kidslauncher/mdm/logins/LinkGateActivity.kt").readText()
        val openWindow = gate.substringAfter("private fun openWindow(")
        assertTrue(openWindow.indexOf("LoginWindow.open(app") in 0 until openWindow.indexOf("startTab(link, held)"))
    }

    /** Rev 3's code QA M: a grace that ran out keeps the window while Chrome is in front (an app's own tab over Vibb's),
     * reads again when unsure, and ends `left` otherwise or without usage access; only a check or the tab's own events
     * wait for the read. */
    @Test
    fun `a grace that ran out with Chrome in front keeps the window`() {
        fun state(pkg: String?, access: Boolean = true, ended: Boolean = false, pending: Boolean = false) =
            com.kidslauncher.mdm.lock.FrontReadState(
                fold = com.kidslauncher.mdm.lock.FrontFold(
                    n = pkg?.let { com.kidslauncher.mdm.lock.FrontActivity(it, "x.Activity", 1L) },
                    ended = ended,
                    pending = if (pending) {
                        listOf(com.kidslauncher.mdm.lock.FrontEvent(com.kidslauncher.mdm.lock.FrontEventKind.SCREEN_OFF, 1L, "", ""))
                    } else {
                        emptyList()
                    },
                ),
                access = access,
            )
        assertEquals(GraceFront.CHROME, graceFrontOf(state(CHROME_PACKAGE)))
        assertEquals(GraceFront.OTHER, graceFrontOf(state(CHROME_PACKAGE, ended = true)))
        assertEquals(GraceFront.OTHER, graceFrontOf(state("me.vibb.launcher")))
        assertEquals(GraceFront.OTHER, graceFrontOf(state("no.dnb.vipps")))
        assertEquals(GraceFront.OTHER, graceFrontOf(state(null)))
        assertEquals(GraceFront.UNSURE, graceFrontOf(state(CHROME_PACKAGE, pending = true)))
        assertEquals(GraceFront.NO_ACCESS, graceFrontOf(state(CHROME_PACKAGE, access = false)))

        val now = 1_000_000L
        assertEquals(WindowStep(null, now), loginGraceAfterFront(GraceFront.CHROME, WindowEvent.CHECK, now))
        assertEquals(WindowStep(null, now), loginGraceAfterFront(GraceFront.CHROME, WindowEvent.TAB_HIDDEN, now))
        assertEquals(WindowStep(null, null), loginGraceAfterFront(GraceFront.CHROME, WindowEvent.TAB_SHOWN, now))
        assertEquals(WindowStep(null, now - LOGIN_TAB_GRACE_MS + LOGIN_GRACE_REREAD_MS), loginGraceAfterFront(GraceFront.UNSURE, WindowEvent.CHECK, now))
        assertEquals(WindowStep("left", null), loginGraceAfterFront(GraceFront.OTHER, WindowEvent.CHECK, now))
        assertEquals(WindowStep("left", null), loginGraceAfterFront(GraceFront.NO_ACCESS, WindowEvent.CHECK, now))

        for (event in WindowEvent.entries) {
            val waits = event == WindowEvent.CHECK || event == WindowEvent.TAB_HIDDEN || event == WindowEvent.TAB_SHOWN
            assertEquals(event.name, waits, graceAsksFront("left", event))
            assertEquals(event.name, waits, graceAsksFront("closed", event))
            assertFalse(graceAsksFront(null, event))
            for (end in listOf("timeout", "stale", "locked", "rule", "tightened", "done", "result")) assertFalse(graceAsksFront(end, event))
        }
        // The cap holds: past the 5 minutes the step is `timeout` (checked before the grace), which never waits.
        val record = WindowRecord(0L, 0L, 1, "p", true)
        assertEquals("timeout", loginWindowStep(record, 10L, WindowEvent.CHECK, LOGIN_WINDOW_MAX_MS, 1, "p").end)
        assertEquals("left", loginWindowStep(record, 10L, WindowEvent.CHECK, 10L + LOGIN_TAB_GRACE_MS, 1, "p").end)
    }

    /** Rev 4 (design 119b §11, Q3): the close grace after ✕ ends `closed` after 2 minutes - unless the front read finds
     * Chrome (the app's own retry tab), which keeps the window under the tab grace's rule; the window counts as open
     * while a run-out grace waits for its read; the screen watch is the window's, not the anchor's. */
    @Test
    fun `the close grace after the tab's close`() {
        val now = 1_000_000L
        assertEquals(WindowStep(null, now), loginGraceAfterFront(GraceFront.CHROME, WindowEvent.CHECK, now, "closed"))
        // Code QA nit: a late shown after ✕ is no tab of Vibb's coming back: Chrome in front still gets a tab grace.
        assertEquals(WindowStep(null, now), loginGraceAfterFront(GraceFront.CHROME, WindowEvent.TAB_SHOWN, now, "closed"))
        assertEquals(WindowStep(null, null, now - LOGIN_CLOSE_GRACE_MS + LOGIN_GRACE_REREAD_MS), loginGraceAfterFront(GraceFront.UNSURE, WindowEvent.CHECK, now, "closed"))
        assertEquals(WindowStep("closed", null), loginGraceAfterFront(GraceFront.OTHER, WindowEvent.CHECK, now, "closed"))
        assertEquals(WindowStep("closed", null), loginGraceAfterFront(GraceFront.NO_ACCESS, WindowEvent.CHECK, now, "closed"))
        // An unsure read comes back after 5 s, the cap still first.
        val record = WindowRecord(0L, 0L, 1, "p", true)
        val unsure = loginGraceAfterFront(GraceFront.UNSURE, WindowEvent.CHECK, 200_000L, "closed")
        assertEquals(200_000L + LOGIN_GRACE_REREAD_MS, windowDeadline(record, unsure.graceSince, unsure.closedSince))
        assertNull(loginWindowStep(record, null, WindowEvent.CHECK, 200_000L + LOGIN_GRACE_REREAD_MS - 1, 1, "p", unsure.closedSince).end)
        assertEquals("closed", loginWindowStep(record, null, WindowEvent.CHECK, 200_000L + LOGIN_GRACE_REREAD_MS, 1, "p", unsure.closedSince).end)
        // Chrome in front at the close grace's end: the tab grace from now, then its own read.
        val kept = loginGraceAfterFront(GraceFront.CHROME, WindowEvent.CHECK, 200_000L, "closed")
        assertEquals("left", loginWindowStep(record, kept.graceSince, WindowEvent.CHECK, 200_000L + LOGIN_TAB_GRACE_MS, 1, "p", kept.closedSince).end)
        assertEquals("timeout", loginWindowStep(record, kept.graceSince, WindowEvent.CHECK, LOGIN_WINDOW_MAX_MS, 1, "p", kept.closedSince).end)

        assertTrue(loginWindowCountsOpen(null))
        assertTrue(loginWindowCountsOpen("closed"))
        assertTrue(loginWindowCountsOpen("left"))
        for (end in listOf("timeout", "stale", "locked", "rule", "tightened", "done", "result")) assertFalse(end, loginWindowCountsOpen(end))

        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }
        val window = java.io.File(src, "com/kidslauncher/mdm/logins/LoginWindow.kt").readText()
        // A new tab through the gate in the close grace keeps the window: both graces reset under the opening's lock.
        val open = window.substringAfter("fun open(").substringBefore("\n    }\n")
        val underLock = open.substringAfter("synchronized(lock) {").substringBefore("\n        }\n")
        assertTrue(underLock.contains("closedSince = null"))
        // Code QA nit: a refused unhide under an open window ends it through the end path.
        assertTrue(underLock.contains("endOpen = true"))
        assertTrue(open.contains("if (endOpen) step(context.applicationContext, WindowEvent.RULE)"))
        assertTrue(window.contains("return loginWindowCountsOpen(step.end)"))
        assertTrue(window.substringAfter("private fun schedule(").contains("windowDeadline(record, graceSince, closedSince)"))
        // The screen lock ends the close grace too: the watch is the window's, the anchor has none.
        assertTrue(window.contains("IntentFilter(Intent.ACTION_SCREEN_OFF)"))
        assertEquals(2, Regex("""worker\.execute \{ syncScreenWatch\(""").findAll(window).count())
        val gate = java.io.File(src, "com/kidslauncher/mdm/logins/LinkGateActivity.kt").readText()
        assertFalse(gate.contains("ACTION_SCREEN_OFF"))
    }

    /** Code QA M1 and M2: when the apply ends a window, and Play's update window - Chrome out for its update while the
     * gate keeps Android's browser role, so no link reaches Chrome. */
    @Test
    fun `the update window unhides Chrome and the gate keeps the role, a pause's start ends a window`() {
        fun ends(locked: Boolean = false, ready: Boolean = true, gate: Boolean = true, update: Boolean = false, now: Boolean = false, before: Boolean? = false) =
            loginWindowRuleEnds(locked, ready, gate, update, now, before)
        assertFalse(ends())
        assertFalse(ends(before = null))
        assertTrue(ends(now = true, before = false))
        assertTrue(ends(now = true, before = null))
        assertTrue(ends(now = false, before = true))
        assertFalse(ends(now = true, before = true))
        assertTrue(ends(update = true))
        assertTrue(ends(locked = true) && ends(ready = false) && ends(gate = false))
        // The update window: Chrome unhidden with no window open; the gate stays on (Chrome isn't an allowed app), no
        // nudge with Chrome visible (the role service's hash unchanged: the role stays Vibb One's), and the gate opens no
        // window and hands no link to Chrome.
        assertFalse(loginChromeHidden(roleReady = true, windowOpen = false, updateWindow = true))
        assertTrue(loginChromeHidden(roleReady = false, windowOpen = false, updateWindow = true))
        assertTrue(linkGateOn(managed = true, freeBrowsers = listOf(CHROME_PACKAGE).filter { it in setOf("org.example.game") }))
        assertFalse(roleRepairDue(true, false, chromeVisible = true, roleHeld = false, lastNudgeMs = null, nowMs = 0L, pauseEnded = true))
        val login = GateInput(false, false, null, false, true, true, false, true, null, null, updateWindow = true)
        assertEquals(GateStep.Nothing, linkGatePlan(login))
        assertEquals(GateStep.Login, linkGatePlan(login.copy(updateWindow = false)))
    }

    @Test
    fun `the report's stopped hosts and its role state`() {
        val now = 1_794_000_000_000L
        var list = emptyList<RefusedHost>()
        for (i in 1..12) list = refusedWith(list, "s$i.example", now + i)
        assertEquals((3..12).map { "s$it.example" }, list.map { it.host })
        // A host again moves to the end, once.
        list = refusedWith(list, "s5.example", now + 20)
        assertEquals("s5.example", list.last().host)
        assertEquals(1, list.count { it.host == "s5.example" })
        // Seven days later they are gone; one stamped by a later clock is dropped too.
        assertTrue(refusedKept(list, now + REFUSED_MAX_AGE_MS + 100).isEmpty())
        assertEquals(listOf("x.example"), refusedWith(emptyList(), "x.example", now).map { it.host })
        assertTrue(refusedKept(listOf(RefusedHost(now + 5_000, "f.example")), now).isEmpty())
        // A host only: never a path or a query.
        assertEquals("example.com", refusedHostOf("https://Example.COM/secret/path?q=1"))
        assertEquals(null, refusedHostOf("not a url"))
        // The role on but Vibb One not the browser: failed/role; with the gate off nothing changes.
        assertEquals("failed" to "role", reportedRoleState("on", null, browserRole = false))
        assertEquals("on" to null, reportedRoleState("on", null, browserRole = true))
        assertEquals("on" to null, reportedRoleState("on", null, browserRole = null))
        assertEquals("off" to null, reportedRoleState("off", null, browserRole = false))
        // L8: only CORS-safelisted headers reach Chrome.
        assertEquals(
            mapOf("Accept-Language" to "nb"),
            safeHeaders(mapOf("Accept-Language" to "nb", "Authorization" to "Bearer x", "Cookie" to "a=b")),
        )
        // The gate is on while managed and no free browser is allowed (D2).
        assertTrue(linkGateOn(managed = true, freeBrowsers = emptyList()))
        assertFalse(linkGateOn(managed = true, freeBrowsers = listOf("org.mozilla.firefox")))
        assertFalse(linkGateOn(managed = false, freeBrowsers = emptyList()))
        assertTrue(loginChromeHidden(roleReady = true, windowOpen = false))
        assertFalse(loginChromeHidden(roleReady = true, windowOpen = true))
    }

    /** Design 156 §15 (a): Chrome hidden at the main process's start - before the first unlock too - when the
     * device-protected marker names another process or boot; the marker written before every unhide for a login, and
     * cleared only once neither record is left. */
    @Test
    fun `Chrome left out by an earlier process or boot is hidden at the start`() {
        val me = "7:1234:5000"
        assertFalse("never let out", chromeHiddenAtStart(null, unreadable = false, owner = me, lifted = false))
        assertFalse("this process's own", chromeHiddenAtStart(me, unreadable = false, owner = me, lifted = false))
        assertTrue("an earlier boot", chromeHiddenAtStart("6:1234:5000", unreadable = false, owner = me, lifted = false))
        assertTrue("an earlier process", chromeHiddenAtStart("7:999:4000", unreadable = false, owner = me, lifted = false))
        assertTrue("the boot count unknown", chromeHiddenAtStart("-1:999:4000", unreadable = false, owner = me, lifted = false))
        assertTrue("unreadable: fail closed", chromeHiddenAtStart(null, unreadable = true, owner = me, lifted = false))
        assertFalse("a pause has every app out", chromeHiddenAtStart("6:1:1", unreadable = false, owner = me, lifted = true))

        val src = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.isDirectory }
        val window = java.io.File(src, "com/kidslauncher/mdm/logins/LoginWindow.kt").readText()
        // Device-protected storage, so it reads before the unlock; nothing but the owner token is kept there.
        val prefs = window.substringAfter("private fun bootPrefs(").substringBefore("\n\n")
        assertTrue(prefs.contains("createDeviceProtectedStorageContext()"))
        assertEquals(1, Regex("""bootPrefs\(context\)\.edit\(\)\.putString\(""").findAll(window).count())
        // Every unhide for a login comes after the marker, in the same expression.
        val unhides = Regex("""setApplicationHidden\(admin\(context\), CHROME_PACKAGE, false\)""").findAll(window).toList()
        assertEquals(2, unhides.size)
        for (u in unhides) {
            val before = window.substring(0, u.range.first).substringAfterLast("val ok = ")
            assertTrue(before, before.startsWith("markChromeOutLocked(context) && try {"))
        }
        // Each record's removal settles the marker (mode open refused, mode end, window open refused, window end).
        assertEquals(4, Regex("""settleChromeOutLocked\(context\)""").findAll(window).count())
        // The start's hide first, under the lock, before the records' own checks.
        val start = window.substringAfter("fun atProcessStart(").substringBefore("\n    }\n")
        assertTrue(start.indexOf("synchronized(lock) { hideLeftOutLocked(app) }") in 0 until start.indexOf("modeCheck(app)"))
    }
}
