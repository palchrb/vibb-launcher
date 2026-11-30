package com.kidslauncher.mdm.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Design 16, QA #1: every start of our Home is the typed HOME intent ([HomeFront]) - an explicit
 * component makes a STANDARD Home task next to the HOME-typed one. And the lock leaves through
 * Home (QA #5(a)): Home is started before the lock finishes.
 */
class HomeFrontTest {
    private val ns = "http://schemas.android.com/apk/res/android"
    private fun file(path: String) = listOf("src/main/$path", "app/src/main/$path").map(::File).first { it.exists() }

    /** Code only: comments may name what the code must never do. */
    private fun code(f: File) = f.readText()
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\\n]*"), "")

    @Test
    fun `no explicit start of HomeActivity anywhere`() {
        val sources = file("java/com/kidslauncher/mdm").walk().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertTrue(sources.size > 100)
        val banned = listOf(
            Regex("Intent\\([^()]*HomeActivity::class"),
            Regex("setClass(Name)?\\([^()]*HomeActivity"),
            Regex("setComponent\\([^;\\n]*HomeActivity"),
        )
        for (source in sources) {
            val text = code(source)
            for (pattern in banned) {
                pattern.find(text)?.let { fail("${source.name}: ${it.value} - use HomeFront (a typed HOME start)") }
            }
        }
    }

    @Test
    fun `HomeFront starts MAIN plus HOME only, restricted to our package, no component`() {
        val text = code(file("java/com/kidslauncher/mdm/lock/HomeFront.kt"))
        // No Home start once ACTION_SHUTDOWN armed the boot cover (qa-16b-code #3).
        assertTrue(text.substringAfter("fun bring(").contains("if (BootCover.shuttingDown)"))
        for (needed in listOf("Intent.ACTION_MAIN", "Intent.CATEGORY_HOME", "setPackage(context.packageName)", "FLAG_ACTIVITY_NEW_TASK")) {
            assertTrue(needed, text.contains(needed))
        }
        // Another category, a component or a class would make the start untyped (AR isHomeIntent).
        for (bannedToken in listOf("setComponent", "setClass", "ComponentName", "CATEGORY_DEFAULT", "CATEGORY_LAUNCHER", "HomeActivity")) {
            assertFalse(bannedToken, text.contains(bannedToken))
        }
    }

    @Test
    fun `our HOME activities are HomeActivity and the boot cover, which is off unless armed for a boot (16b)`() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file("AndroidManifest.xml"))
        val activities = doc.getElementsByTagName("activity").let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } } +
            doc.getElementsByTagName("activity-alias").let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
        val home = activities.filter { activity ->
            val categories = activity.getElementsByTagName("category")
            (0 until categories.length).any { (categories.item(it) as Element).getAttributeNS(ns, "name") == "android.intent.category.HOME" }
        }.map { it.getAttributeNS(ns, "name") }
        assertEquals(listOf(".ui.HomeActivity", ".lock.BootCoverActivity"), home)
        // The cover is disabled in the manifest and handed over (disabled) when our process starts
        // after the unlock, before the boot's typed Home start - so that resolves to HomeActivity.
        val cover = activities.first { it.getAttributeNS(ns, "name") == ".lock.BootCoverActivity" }
        assertEquals("false", cover.getAttributeNS(ns, "enabled"))
        val runtime = code(file("java/com/kidslauncher/mdm/lock/PinLockRuntime.kt"))
        val init = runtime.substringAfter("handler.post {")
        assertTrue(init.indexOf("BootCover.init(app") in 0 until init.indexOf("BootHome.startIfDue"))
    }

    /** kiosk-root (2026-11-11, §6ah's two findings): Home's record outlives a death of its process in front (AOSP
     * `ActivityRecord.handleAppDied` keeps a record with `stateNotNeeded`), so Home's task stays the kiosk's lock-task
     * root - never a page task of its own affinity left stopped behind it. */
    @Test
    fun `Home outlives its process' death, so its task stays the kiosk's root`() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file("AndroidManifest.xml"))
        val nodes = doc.getElementsByTagName("activity")
        val home = (0 until nodes.length).map { nodes.item(it) as Element }.first { it.getAttributeNS(ns, "name") == ".ui.HomeActivity" }
        assertEquals("true", home.getAttributeNS(ns, "stateNotNeeded"))
    }

    @Test
    fun `the lock starts Home before it finishes`() {
        val text = code(file("java/com/kidslauncher/mdm/lock/PinLockActivity.kt"))
        val go = text.substringAfter("private fun go(plan: LockLeave)").substringBefore("\n    }")
        val home = go.indexOf("HomeFront.bring")
        val finish = go.indexOf("finishAndRemoveTask")
        assertTrue(go, home in 0 until finish)
        assertTrue("stop (as the root) before Home", go.indexOf("stopLockTaskQuietly") in 0 until home)
    }

    /** Design 59d step B (the rc.2 recording's 3 black Home frames): Home after the face's leave draws its own ground -
     * since 2026-10-25 Home always does (`HomeGroundTest`), so the face's leave needs no mark of its own. */
    @Test
    fun `Home after the face's leave draws its own ground - the permanent copy`() {
        assertEquals(com.kidslauncher.mdm.ui.wallpaper.GroundKind.FULL, com.kidslauncher.mdm.ui.wallpaper.groundKind(systemShowsOurs = true, scrimAlpha = 0, ownGround = true))
        assertEquals(com.kidslauncher.mdm.ui.wallpaper.GroundKind.TRANSPARENT, com.kidslauncher.mdm.ui.wallpaper.groundKind(systemShowsOurs = true, scrimAlpha = 0))
        assertEquals(com.kidslauncher.mdm.ui.wallpaper.GroundKind.SCRIM, com.kidslauncher.mdm.ui.wallpaper.groundKind(systemShowsOurs = true, scrimAlpha = 40))
        assertEquals(com.kidslauncher.mdm.ui.wallpaper.GroundKind.FULL, com.kidslauncher.mdm.ui.wallpaper.groundKind(systemShowsOurs = false, scrimAlpha = 0))
        val front = code(file("java/com/kidslauncher/mdm/lock/HomeFront.kt"))
        assertFalse("no face-leave mark any more", front.contains("ownGround"))
        // R1-3: the relock's queued Home after the unlock is unanimated as the face too.
        assertTrue(front.contains("KeyguardCover.afterAndroidUnlock(context, \"Home (\$why)\") { bring(it, why, noAnimation = AndroidLock.faceOn) }"))
        val home = code(file("java/com/kidslauncher/mdm/ui/HomeActivity.kt"))
        assertTrue(home.contains("WallpaperGround.apply(this, binding.root, ownGround = homeGroundDue(contentShown))"))
        assertTrue(com.kidslauncher.mdm.ui.home.homeGroundDue(contentShown = true))
    }

    /** Design 32 (QA M2): the lock-up's Home start has no open animation and is still typed HOME. */
    @Test
    fun `HomeFront without an animation adds only NO_ANIMATION`() {
        val text = code(file("java/com/kidslauncher/mdm/lock/HomeFront.kt"))
        val intent = text.substringAfter("fun intent(").substringBefore("fun bring(")
        assertTrue(intent, intent.startsWith("context: Context, noAnimation: Boolean = false, arrival: HomeArrival = HomeArrival.OURS): Intent ="))
        assertTrue(intent, intent.contains(".addFlags(if (!noAnimation) Intent.FLAG_ACTIVITY_NEW_TASK else Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)"))
        assertEquals("one category, no component", 1, Regex("addCategory\\(").findAll(intent).count())
        assertTrue(text.contains("fun bring(\n        context: Context,\n        why: String,\n        noAnimation: Boolean = false,\n        arrival: HomeArrival = HomeArrival.OURS,\n    ): Boolean"))
        val bring = text.substringAfter("fun bring(")
        // qa-32-s1-code L2: a start from another thread runs on the main thread, first thing.
        val hop = bring.indexOf("if (Looper.myLooper() != Looper.getMainLooper()) {")
        assertTrue(bring, hop in 0 until bring.indexOf("context.startActivity(intent(context, noAnimation, arrival))"))
        assertTrue(bring.substring(hop).substringBefore("return true").contains("main.post { bring(app, why, noAnimation = noAnimation, arrival = arrival) }"))
        // The callers: the leave's `noAnimation`, Home after an unlock, and Home over a blocked start (design 148: only the
        // dialog goes, Home is already behind it).
        val noAnim = file("java/com/kidslauncher/mdm").walk().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { code(it).contains("noAnimation = ") && it.name != "HomeFront.kt" }.map { it.name }.toList()
        assertEquals(setOf("PinLockActivity.kt", "UsbHome.kt"), noAnim.toSet())
        assertTrue(code(file("java/com/kidslauncher/mdm/lock/PinLockActivity.kt")).contains("HomeFront.bring(this, \"the lock left\", noAnimation = true, arrival = arrival)"))
        assertTrue(code(file("java/com/kidslauncher/mdm/lock/UsbHome.kt")).contains("HomeFront.bring(app, \"over BlockedAppActivity after a power change\", noAnimation = true)"))
        assertTrue(text.contains("private val main = Handler(Looper.getMainLooper())"))
        // Design 132: no lock-up starts Home any more - nothing starts it unanimated.
        val sources = file("java/com/kidslauncher/mdm").walk().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertEquals(emptyList<String>(), sources.filter { code(it).contains("animate = false") }.map { it.name })
    }

    /** Design 141: the kiosk's end stops lock task from Home, the root, after the block and the switch and before the
     * list is emptied - only there; the list is written in LockTaskChrome alone. */
    @Test
    fun `the kiosk's end - block, switch, Home's root stop, then the empty list`() {
        val chrome = code(file("java/com/kidslauncher/mdm/lock/LockTaskChrome.kt"))
        val unpin = chrome.substringAfter("private fun writeLockTask(").substringAfter("if (packages == null) {").substringBefore("} else if")
        val order = listOf("liftAppBlock(dpm, admin)", "mdm.kioskEnabled(false)", "HomeRootStop.stop(context)", "HomeRootStop.step(context", "HomeRootStop.settle(context)", "dpm.setLockTaskPackages(admin, emptyArray())", "HomeRootStop.afterUnpin(context")
        val at = order.map { unpin.indexOf(it) }
        assertTrue("$order: $at", at.all { it >= 0 } && at == at.sorted())
        // Code QA L4: a step other than EMPTY returns before the list is written.
        val skip = unpin.indexOf("if (HomeRootStop.step(context, stopAnswer) != UnpinStep.EMPTY) return false")
        assertTrue(unpin, skip in 0 until unpin.indexOf("dpm.setLockTaskPackages(admin, emptyArray())"))
        // A kiosk-on pin ends the spell, after the list is written.
        val pin = chrome.substringAfter("private fun writeLockTask(").substringAfter("} else {").substringBefore("\n    }\n")
        assertTrue(pin, pin.indexOf("dpm.setLockTaskPackages(admin, packages.toTypedArray())") in 0 until pin.indexOf("if (kioskOn) HomeRootStop.kioskOn()"))
        assertEquals(1, Regex("HomeRootStop\\.kioskOn\\(").findAll(chrome).count())
        // Code QA M1: Home's stop runs once per spell - the spell's flag goes into the answer, and ASKED sets it.
        val stopper = code(file("java/com/kidslauncher/mdm/lock/HomeRootStop.kt"))
        val stop = stopper.substringAfter("fun stop(context: Context): HomeRootStopAnswer {").substringBefore("\n    }\n")
        assertTrue(stop, stop.contains("val asked = synchronized(logLock) { spell.homeAsked }"))
        assertTrue(stop, stop.contains("homeRootStopAnswer(activity != null, lockTaskState(context), PinLockRuntime.chromeLocked, asked)"))
        assertTrue(stop, stop.contains("if (answer == HomeRootStopAnswer.ASKED) spell.asked(SystemClock.elapsedRealtime())"))
        // §6cg F1 (§3.5): the wait after the EMPTY step, before the list; the stop's time from both stops; it waits on
        // system_server alone - no main-thread hop, no latch - and an interrupt can't cut it short.
        assertTrue(unpin.indexOf("if (HomeRootStop.step(context, stopAnswer) != UnpinStep.EMPTY) return false") < unpin.indexOf("HomeRootStop.settle(context)"))
        assertEquals(1, Regex("HomeRootStop\\.settle\\(").findAll(chrome).count())
        val homeStopped = stopper.substringAfter("fun homeStopped(): Boolean").substringBefore("\n    }\n")
        assertTrue(homeStopped, homeStopped.contains("spell.asked(SystemClock.elapsedRealtime())"))
        val settle = stopper.substringAfter("fun settle(context: Context): StopSettle {").substringBefore("\n    }\n")
        assertTrue(settle, settle.contains("stopSettle(since, waited = reads > 0) { lockTaskState(context) }"))
        // Code QA L1: on 16+ (a synchronous stop) no wait and no read - the gate comes first.
        val gate = settle.indexOf("if (!stopIsOneway(Build.VERSION.SDK_INT)) return StopSettle.NOT_ASKED")
        assertTrue(settle, gate in 0 until settle.indexOf("spell.askedAtMs"))
        assertTrue(settle, settle.contains("SystemClock.sleep(KIOSK_END_STOP_POLL_MS)"))
        assertTrue(settle, settle.contains("log.settleTimedOut()"))
        for (banned in listOf("main.", "Latch", "Looper", "Thread.sleep", "synchronized(this)")) assertFalse(banned, settle.contains(banned))
        val sources = file("java/com/kidslauncher/mdm").walk().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertEquals(listOf("LockTaskChrome.kt"), sources.filter { code(it).contains("HomeRootStop.stop(") }.map { it.name })
        assertEquals(1, Regex("HomeRootStop\\.stop\\(").findAll(chrome).count())
        assertEquals(listOf("LockTaskChrome.kt"), sources.filter { code(it).contains("setLockTaskPackages") }.map { it.name })
    }

    @Test
    fun `Home registers in onCreate and unregisters only when not changing configurations (design 141 QA M3)`() {
        val home = code(file("java/com/kidslauncher/mdm/ui/HomeActivity.kt"))
        val onCreate = home.substringAfter("override fun onCreate(").substringBefore("\n    }\n")
        assertTrue(onCreate.contains("HomeRootStop.register(this)"))
        val onDestroy = home.substringAfter("override fun onDestroy() {").substringBefore("\n    }\n")
        assertTrue(onDestroy, onDestroy.contains("if (!isChangingConfigurations) HomeRootStop.unregister(this)"))
        assertEquals(1, Regex("HomeRootStop\\.unregister\\(").findAll(home).count())
        // Its own stop counts for the spell, and asks for the pass that empties the list only while a brought Home is
        // awaited (§3.4, code QA M1).
        val reconcile = home.substringAfter("private fun reconcileKioskMode() {").substringBefore("\n    }\n")
        val call = "if (HomeRootStop.homeStopped()) PinLockRuntime.requestChromePass(this)"
        assertTrue(reconcile, reconcile.indexOf("stopLockTask()") in 0 until reconcile.indexOf(call))
        assertEquals(1, Regex("requestChromePass\\(").findAll(home).count())
    }
}
