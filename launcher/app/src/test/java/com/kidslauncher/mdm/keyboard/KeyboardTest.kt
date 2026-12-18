package com.kidslauncher.mdm.keyboard

import com.kidslauncher.mdm.server.KeyboardPlan
import com.kidslauncher.mdm.server.computeEnforcementPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Design 154 (rev 3): HeliBoard as the phone's keyboard - the pure rules, the plan's part and the pass's place. */
class KeyboardTest {
    private val pin = "aa".repeat(32)
    private val id = "helium314.keyboard/.latin.LatinIME"
    private val gboardId = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"
    private val good = HeliBoardFacts(
        installed = true, signers = setOf(pin), requested = listOf("android.permission.VIBRATE"), imeId = id, installTime = 100L,
    )
    private val pinned = CatalogPin.Pinned(pin)
    private val allowed = listOf(HELIBOARD, "no.vipps")

    @Test
    fun `verified only with every check`() {
        assertEquals(KeyboardState.Verified(id), keyboardState(good, pinned, allowed))
        fun why(state: KeyboardState) = (state as KeyboardState.NotVerifiedState).why
        assertEquals(NotVerified.UNMANAGED, why(keyboardState(good, pinned, null)))
        assertEquals(NotVerified.NOT_INSTALLED, why(keyboardState(good.copy(installed = false), pinned, allowed)))
        assertEquals(NotVerified.NOT_ALLOWED, why(keyboardState(good, pinned, listOf("no.vipps"))))
        assertEquals(NotVerified.SIGNER, why(keyboardState(good, CatalogPin.Pinned("bb".repeat(32)), allowed)))
        assertEquals(NotVerified.SIGNER, why(keyboardState(good, CatalogPin.None, allowed)))
        assertEquals(
            NotVerified.NETWORK,
            why(keyboardState(good.copy(requested = listOf(INTERNET_PERMISSION)), pinned, allowed)),
        )
        assertEquals(NotVerified.NOT_IME, why(keyboardState(good.copy(imeId = null), pinned, allowed)))
    }

    /** L6: a throw or an update in flight is unknown, and keeps the last decision made for this install. */
    @Test
    fun `an unknown read keeps the last decision`() {
        val throwing = good.copy(installed = null)
        assertEquals(KeyboardState.Unknown, keyboardState(throwing, pinned, allowed))
        assertEquals(KeyboardState.Unknown, keyboardState(good.copy(midUpdate = true), pinned, allowed))
        assertEquals(KeyboardState.Unknown, keyboardState(good.copy(signers = null), pinned, allowed))
        val last = LastDecision(verified = true, imeId = id, installTime = 100L)
        assertEquals(KeyboardState.Verified(id), resolveUnknown(KeyboardState.Unknown, last, 100L))
        assertEquals(KeyboardState.Verified(id), resolveUnknown(KeyboardState.Unknown, last, null))
        // Another install: the old decision doesn't carry over.
        assertEquals(KeyboardState.Unknown, resolveUnknown(KeyboardState.Unknown, last, 200L))
        assertEquals(KeyboardState.Unknown, resolveUnknown(KeyboardState.Unknown, null, 100L))
        // A definite read is never replaced.
        val network = KeyboardState.NotVerifiedState(NotVerified.NETWORK)
        assertEquals(network, resolveUnknown(network, last, 100L))
        // Unknown with no last decision acts on nothing (no flap), even with HeliBoard the default.
        assertEquals(KeyboardPass(), keyboardPass(KeyboardState.Unknown, true, false, id, HELIBOARD, setOf(GBOARD), null, 100L))
    }

    /** M1 and Voice Typing's rule (rev 3): a known keyboard declaring an accessibility service, an allowlisted one, ours,
     * TalkBack's package and an unknown IME are never hidden; Voice Typing only with no accessibility service enabled. */
    @Test
    fun `the hide set`() {
        val installed = setOf(GBOARD, AOSP_KEYBOARD, VOICE_TYPING, TALKBACK, "org.example.ime")
        assertEquals(
            setOf(GBOARD, AOSP_KEYBOARD, VOICE_TYPING),
            keyboardHideSet(installed, emptySet(), allowed, "me.vibb.launcher", accessibilityEnabled = false),
        )
        // TalkBack (or anything else) on, or unreadable: Voice Typing stays - TalkBack speaks with it.
        assertEquals(setOf(GBOARD, AOSP_KEYBOARD), keyboardHideSet(installed, emptySet(), allowed, "me.vibb.launcher", true))
        assertEquals(setOf(GBOARD, AOSP_KEYBOARD), keyboardHideSet(installed, emptySet(), allowed, "me.vibb.launcher", null))
        // M1 is literal and per package: Gboard declaring a service stays; Voice Typing's own rule doesn't read it.
        assertEquals(
            setOf(AOSP_KEYBOARD, VOICE_TYPING),
            keyboardHideSet(installed, setOf(GBOARD, VOICE_TYPING, TALKBACK), allowed, "me.vibb.launcher", false),
        )
        // The parent allowed Gboard: kept. Not installed: nothing.
        assertEquals(
            setOf(AOSP_KEYBOARD, VOICE_TYPING),
            keyboardHideSet(installed, emptySet(), allowed + GBOARD, "me.vibb.launcher", false),
        )
        assertEquals(emptySet<String>(), keyboardHideSet(setOf(TALKBACK), emptySet(), allowed, "me.vibb.launcher", false))
    }

    /** §3.2 and M2/M4: the pass. */
    @Test
    fun `the pass writes HeliBoard, once per install in a window, and the fallback first when unverified`() {
        val verified = KeyboardState.Verified(id)
        assertEquals(KeyboardPass(writeHeliBoard = id), keyboardPass(verified, true, false, gboardId, GBOARD, emptySet(), null, 100L))
        assertEquals(KeyboardPass(), keyboardPass(verified, true, false, id, HELIBOARD, emptySet(), null, 100L))
        // In a window: written once for this install (a first install in the setup hold switches)...
        assertEquals(
            KeyboardPass(writeHeliBoard = id, rememberInstall = 100L),
            keyboardPass(verified, true, true, gboardId, GBOARD, emptySet(), null, 100L),
        )
        // ...and the parent's own pick in a pause stands after that.
        assertEquals(KeyboardPass(), keyboardPass(verified, true, true, gboardId, GBOARD, emptySet(), 100L, 100L))
        // Not verified while HeliBoard is the default: unhide, then the phone's own keyboard by name - in a window too.
        val network = KeyboardState.NotVerifiedState(NotVerified.NETWORK)
        val hidden = setOf(GBOARD, VOICE_TYPING)
        assertEquals(KeyboardPass(unhide = hidden, writeFallback = true), keyboardPass(network, true, false, id, HELIBOARD, hidden, null, 100L))
        assertEquals(KeyboardPass(unhide = hidden, writeFallback = true), keyboardPass(network, true, true, id, HELIBOARD, hidden, null, 100L))
        // Not the default: nothing written (the plan unhides).
        assertEquals(KeyboardPass(), keyboardPass(network, true, false, gboardId, GBOARD, hidden, null, 100L))
        // Unmanaged: nothing at all.
        assertEquals(KeyboardPass(), keyboardPass(verified, false, false, gboardId, GBOARD, hidden, null, 100L))
        // Voice Typing is never the fallback (step 0's P5).
        assertFalse(VOICE_TYPING in KNOWN_KEYBOARDS)
        assertEquals(GBOARD, KNOWN_KEYBOARDS.first())
    }

    /** Code QA H1: HeliBoard gone before the pass saw it as the default (unticked and uninstalled, cleared, killed) -
     * Android moved the default; the fallback is written by name when Vibb had made HeliBoard the keyboard. */
    @Test
    fun `a default Android moved after HeliBoard went gets the fallback`() {
        val gone = KeyboardState.NotVerifiedState(NotVerified.NOT_INSTALLED)
        val voiceId = "$VOICE_TYPING/.VoiceInputMethodService"
        val fallback = KeyboardPass(unhide = setOf(GBOARD), writeFallback = true)
        assertEquals(fallback, keyboardPass(gone, true, false, voiceId, VOICE_TYPING, setOf(GBOARD), null, null, wasVerified = true))
        assertEquals(fallback, keyboardPass(gone, true, false, voiceId, VOICE_TYPING, setOf(GBOARD), null, null, wasVerified = false))
        assertEquals(
            KeyboardPass(writeFallback = true),
            keyboardPass(gone, true, false, null, null, emptySet(), null, null, wasVerified = true),
        )
        assertEquals(
            KeyboardPass(writeFallback = true),
            keyboardPass(gone, true, false, id, HELIBOARD, emptySet(), null, null, defaultInstalled = false, wasVerified = true),
        )
        // Never Vibb's doing: a phone that never had HeliBoard as its keyboard keeps whatever it has.
        assertEquals(KeyboardPass(), keyboardPass(gone, true, false, voiceId, VOICE_TYPING, emptySet(), null, null, wasVerified = false))
        // Gboard is the default already: nothing.
        assertEquals(KeyboardPass(), keyboardPass(gone, true, false, gboardId, GBOARD, setOf(VOICE_TYPING), null, null, wasVerified = true))
        assertTrue(uninstallAfterApply(HELIBOARD))
        assertFalse(uninstallAfterApply("no.vipps"))
    }

    /** Code QA L1, L2: a throwing IME read is unknown, not "no IME"; another signer reads `signer` even when the relock
     * blocked it out of the effective allowlist. */
    @Test
    fun `a throwing IME read is unknown, and the signer comes before the allowlist`() {
        assertEquals(KeyboardState.Unknown, keyboardState(good.copy(imeId = null, imeReadFailed = true), pinned, allowed))
        assertEquals(
            KeyboardState.NotVerifiedState(NotVerified.SIGNER),
            keyboardState(good, CatalogPin.Pinned("bb".repeat(32)), listOf("no.vipps")),
        )
    }

    /** M4 inside the pass (code QA nit): every unhide, then the fallback's id read, Android's list awaited, the write. */
    @Test
    fun `the pass unhides before it writes`() {
        val calls = mutableListOf<String>()
        val ops = object : KeyboardOps {
            override fun unhide(pkg: String) {
                calls += "unhide $pkg"
            }

            override fun fallbackId(): String = gboardId.also { calls += "fallback" }

            override fun awaitIme(id: String) {
                calls += "await $id"
            }

            override fun write(id: String, why: String): Boolean {
                calls += "write $id"
                return true
            }
        }
        val written = runKeyboardPass(KeyboardPass(unhide = setOf(GBOARD, VOICE_TYPING), writeFallback = true), ops, windowOpen = false)
        assertEquals(gboardId, written)
        assertEquals(listOf("unhide $GBOARD", "unhide $VOICE_TYPING", "fallback", "await $gboardId", "write $gboardId"), calls)
        calls.clear()
        assertNull(runKeyboardPass(KeyboardPass(writeHeliBoard = id), ops, windowOpen = false))
        assertEquals(listOf("write $id"), calls)
    }

    /** Design 164 A-D2: an unreadable pin store reads unknown (the last decision decides); no entry is another signer. */
    @Test
    fun `an unreadable pin is unknown, a missing one another signer`() {
        assertEquals(CatalogPin.Unreadable, CatalogPin.of(null, HELIBOARD))
        assertEquals(CatalogPin.None, CatalogPin.of(emptyMap(), HELIBOARD))
        assertEquals(pinned, CatalogPin.of(mapOf(HELIBOARD to pin), HELIBOARD))
        assertEquals(KeyboardState.Unknown, keyboardState(good, CatalogPin.Unreadable, allowed))
        // Not installed is still definite, whatever the store.
        assertEquals(
            KeyboardState.NotVerifiedState(NotVerified.NOT_INSTALLED),
            keyboardState(good.copy(installed = false), CatalogPin.Unreadable, allowed),
        )
    }

    /** Design 164 A-D1: the hide set lifts only on a definite reason. */
    @Test
    fun `the hide decision - lift, hide, hold`() {
        val verified = KeyboardState.Verified(id)
        val set = setOf(GBOARD, VOICE_TYPING)
        fun decide(state: KeyboardState, managed: Boolean = true, window: Boolean = false, isDefault: Boolean = true, refusals: Int = 0) =
            keyboardHideDecision(state, managed, window, isDefault, refusals) { set }
        assertEquals(KeyboardHideDecision.Hide(set), decide(verified))
        assertEquals(KeyboardHideDecision.Lift("unmanaged"), decide(KeyboardState.NotVerifiedState(NotVerified.UNMANAGED), managed = false))
        assertEquals(KeyboardHideDecision.Lift("window"), decide(verified, window = true))
        assertEquals(KeyboardHideDecision.Lift("window"), decide(KeyboardState.Unknown, window = true))
        assertEquals(KeyboardHideDecision.Lift("not:not_installed"), decide(KeyboardState.NotVerifiedState(NotVerified.NOT_INSTALLED)))
        assertEquals(KeyboardHideDecision.Lift("not:signer"), decide(KeyboardState.NotVerifiedState(NotVerified.SIGNER), isDefault = false))
        // An unknown read with no last decision holds, never lifts.
        assertEquals(KeyboardHideDecision.Hold("unknown"), decide(KeyboardState.Unknown, isDefault = false))
        // Verified but not the default: the first refusal holds with the run's one retry, the second lifts.
        assertEquals(KeyboardHideDecision.Hold("refused", retry = true), decide(verified, isDefault = false, refusals = 1))
        assertEquals(KeyboardHideDecision.Lift("refused"), decide(verified, isDefault = false, refusals = 2))
        assertEquals(listOf("hide", "hold", "lift"), listOf(decide(verified), decide(KeyboardState.Unknown), decide(verified, window = true)).map { it.word })
    }

    /** A-D1's refusal rule over a run of passes: the decisions and how often the candidates are hidden and unhidden. */
    private fun run(defaults: List<Boolean>): Triple<Int, Int, Int> {
        var refusals = 0
        var hidden = true
        var lifts = 0
        var hides = 0
        var retries = 0
        for (isDefault in defaults) {
            refusals = keyboardRefusals(refusals, verifiedOutsideWindow = true, isDefault = isDefault)
            when (val d = keyboardHideDecision(KeyboardState.Verified(id), true, false, isDefault, refusals) { setOf(GBOARD) }) {
                is KeyboardHideDecision.Hide -> if (!hidden) {
                    hides++
                    hidden = true
                }
                is KeyboardHideDecision.Lift -> if (hidden) {
                    lifts++
                    hidden = false
                }
                is KeyboardHideDecision.Hold -> if (d.retry) retries++
            }
        }
        return Triple(lifts, hides, retries)
    }

    @Test
    fun `refusals hold once, then lift once, and the hide comes back with a write that reads back`() {
        // Refuse, refuse, succeed: one lift and one hide, one retry.
        assertEquals(Triple(1, 1, 1), run(listOf(false, false, true)))
        // Five refusals: one lift, one retry.
        assertEquals(Triple(1, 0, 1), run(List(5) { false }))
        // One refusal, then the retry reads back: no lift at all.
        assertEquals(Triple(0, 0, 1), run(listOf(false, true)))
        // A pass outside the rule (a window, an unknown read) leaves the counter; a write that reads back resets it.
        assertEquals(2, keyboardRefusals(2, verifiedOutsideWindow = false, isDefault = false))
        assertEquals(0, keyboardRefusals(2, verifiedOutsideWindow = true, isDefault = true))
    }

    /** A-D3: our own unhide's onPackageAdded runs no apply within 10 s; anything else (another package, later) does. */
    @Test
    fun `the own-unhide echo window`() {
        val at = 50_000L
        assertTrue(ownUnhideEcho(GBOARD, at, at))
        assertTrue(ownUnhideEcho(VOICE_TYPING, at, at + OWN_UNHIDE_ECHO_MS))
        assertFalse(ownUnhideEcho(GBOARD, at, at + OWN_UNHIDE_ECHO_MS + 1))
        assertFalse(ownUnhideEcho(GBOARD, null, at))
        assertFalse(ownUnhideEcho(GBOARD, at, at - 1))
        // HeliBoard (a catalog install switches at once) is never an echo.
        assertFalse(ownUnhideEcho(HELIBOARD, at, at))
    }

    /** §3.7: the reading. */
    @Test
    fun `the keyboard reading`() {
        val verified = KeyboardState.Verified(id)
        assertEquals(true to null, keyboardReading(verified, false, id, setOf(id, gboardId)))
        assertEquals(false to KeyboardWhy.OFF, keyboardReading(verified, false, id, setOf(gboardId)))
        assertEquals(false to KeyboardWhy.OFF, keyboardReading(verified, true, id, setOf(gboardId)))
        // L5: another default in a window is the parent's choice.
        assertEquals(true to null, keyboardReading(verified, true, gboardId, setOf(gboardId)))
        assertEquals(false to KeyboardWhy.REFUSED, keyboardReading(verified, false, gboardId, setOf(gboardId)))
        assertEquals(null to null, keyboardReading(verified, false, id, null))
        assertEquals(false to KeyboardWhy.NETWORK, keyboardReading(KeyboardState.NotVerifiedState(NotVerified.NETWORK), false, id, null))
        assertEquals(false to KeyboardWhy.SIGNER, keyboardReading(KeyboardState.NotVerifiedState(NotVerified.SIGNER), false, id, null))
        assertEquals(null to null, keyboardReading(KeyboardState.NotVerifiedState(NotVerified.NOT_ALLOWED), false, id, null))
        assertEquals(null to null, keyboardReading(KeyboardState.NotVerifiedState(NotVerified.NOT_IME), false, id, null))
        assertEquals(null to null, keyboardReading(KeyboardState.Unknown, false, id, null))
        // The wire words are the server's KEYBOARD_WHY.
        assertEquals(listOf("off", "refused", "network", "signer"), KeyboardWhy.entries.map { it.wire })
    }

    @Test
    fun `languages, the observer's budget and the retries`() {
        assertTrue(languagesDone(listOf("nb-NO", "en-US")))
        assertTrue(languagesDone(listOf("en-GB", "no")))
        assertFalse(languagesDone(listOf("nb-NO")))
        assertFalse(languagesDone(listOf("en-US", "nn-NO")))
        val now = 1_000_000L
        assertTrue(observerWriteAllowed(List(4) { now - it * 1000L }, now))
        assertFalse(observerWriteAllowed(List(5) { now - it * 1000L }, now))
        assertTrue(observerWriteAllowed(List(5) { now - 60_000L - it }, now))
        assertEquals(5_000L, dictionaryRetryDelayMs(1, null))
        assertEquals(15_000L, dictionaryRetryDelayMs(2, null))
        assertEquals(45_000L, dictionaryRetryDelayMs(3, null))
        assertNull(dictionaryRetryDelayMs(4, null))
        assertEquals(30_000L, dictionaryRetryDelayMs(1, 30))
        assertEquals(60_000L, dictionaryRetryDelayMs(1, 3600))
    }

    // ---- the plan (EnforcementPlan's `keyboard`) ----

    private val controllable = listOf(OWN, HELIBOARD, "org.example.game")
    private val keyboard = KeyboardPlan(HELIBOARD, setOf(GBOARD, VOICE_TYPING), setOf(GBOARD, VOICE_TYPING, AOSP_KEYBOARD))

    private fun plan(keyboard: KeyboardPlan?, overrideActive: Boolean = false, locked: Boolean = false, ime: Set<String> = setOf(GBOARD, VOICE_TYPING)) =
        computeEnforcementPlan(
            listOf(HELIBOARD), true, 0, overrideActive, controllable, OWN, "com.android.dialer",
            scheduleLocked = locked, inputMethods = ime, keyboard = keyboard,
        )

    /** H1: a verified HeliBoard, not yet enabled or the default, isn't suspended by a time lock in the pass that makes it
     * the keyboard. */
    @Test
    fun `a verified HeliBoard is kept through a lock`() {
        val p = plan(keyboard, locked = true)
        assertFalse(HELIBOARD in p.suspend)
        assertTrue(HELIBOARD in p.neverRestrict)
        // Without the keyboard part it would be.
        assertTrue(HELIBOARD in plan(null, locked = true).suspend)
    }

    @Test
    fun `the hide set is hidden outside windows only, and every candidate is visited`() {
        val p = plan(keyboard)
        assertTrue(GBOARD in p.hide && VOICE_TYPING in p.hide)
        assertTrue(GBOARD in p.suspend)
        assertFalse(GBOARD in p.neverRestrict)
        assertFalse(AOSP_KEYBOARD in p.hide)
        assertEquals(setOf(GBOARD, VOICE_TYPING, AOSP_KEYBOARD), p.extraPackages)
        // A pause or the override lifts it (the standing rule); the candidates are still visited, so it is undone.
        val window = plan(keyboard, overrideActive = true)
        assertFalse(GBOARD in window.hide || VOICE_TYPING in window.hide)
        assertTrue(GBOARD in window.neverRestrict)
        assertEquals(setOf(GBOARD, VOICE_TYPING, AOSP_KEYBOARD), window.extraPackages)
        // Not verified: nothing hidden.
        val unverified = plan(keyboard.copy(heliBoard = null))
        assertFalse(GBOARD in unverified.hide)
        assertTrue(GBOARD in unverified.neverRestrict)
    }

    /** Design 164 A-D1: a held candidate is in neither `hide` nor `extraPackages`, and the loop skips it. */
    @Test
    fun `a held candidate is left as it is`() {
        val held = plan(keyboard.copy(hide = emptySet(), hold = setOf(GBOARD, VOICE_TYPING, AOSP_KEYBOARD)))
        assertFalse(GBOARD in held.hide || VOICE_TYPING in held.hide)
        assertTrue(held.extraPackages.isEmpty())
        assertEquals(setOf(GBOARD, VOICE_TYPING, AOSP_KEYBOARD), held.keyboardHold)
        val main = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
        val loop = File(main, "java/com/kidslauncher/mdm/server/AppEnforcer.kt").readText()
            .substringAfter("for (packageName in installedPackages + plan.extraPackages) {").substringBefore("val shouldBeHidden")
        assertTrue("if (packageName in plan.keyboardHold) continue" in loop)
    }

    /** Code QA L5: the fallback the pass just wrote is kept, though Android's enabled list read before it lacks it. */
    @Test
    fun `the fallback just written is never hidden by the plan`() {
        val withGboard = controllable + GBOARD
        val p = computeEnforcementPlan(
            listOf("org.example.game"), true, 0, false, withGboard, OWN, "com.android.dialer",
            inputMethods = emptySet(), keyboard = KeyboardPlan(null, emptySet(), setOf(GBOARD), fallback = GBOARD),
        )
        assertFalse(GBOARD in p.hide)
        assertFalse(GBOARD in p.suspend)
        val without = computeEnforcementPlan(
            listOf("org.example.game"), true, 0, false, withGboard, OWN, "com.android.dialer",
            inputMethods = emptySet(), keyboard = KeyboardPlan(null, emptySet(), setOf(GBOARD)),
        )
        assertTrue(GBOARD in without.hide)
    }

    /** Code QA H1: the sync starts HeliBoard's uninstall only after the apply (whose pass writes the fallback). */
    @Test
    fun `HeliBoard's uninstall comes after the apply`() {
        val main = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
        val sync = File(main, "java/com/kidslauncher/mdm/server/MdmSyncWorker.kt").readText()
        val apply = sync.indexOf("AppEnforcer.apply(context, decision, fromSync = true)")
        val later = sync.indexOf("uninstallsAfterApply.forEach { AppInstaller.uninstallSilently(context, it) }")
        assertTrue(apply > 0 && later > apply)
        assertTrue("partition { com.kidslauncher.mdm.keyboard.uninstallAfterApply(it) }" in sync)
        assertEquals(1, Regex("""packagesToUninstall""").findAll(sync).count())
    }

    /** The pass runs before the plan and its loop in `apply()`, and only KeyboardRuntime writes a secure setting. */
    @Test
    fun `the pass precedes the plan, and no other secure setting is written`() {
        val main = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
        val enforcer = File(main, "java/com/kidslauncher/mdm/server/AppEnforcer.kt").readText()
        val applyHeld = enforcer.substringAfter("private fun applyHeld(")
        val pass = applyHeld.indexOf("KeyboardRuntime.beforePlan(")
        assertTrue(pass > 0)
        assertTrue(pass < applyHeld.indexOf("computeEnforcementPlan("))
        assertTrue(pass < applyHeld.indexOf("for (packageName in installedPackages + plan.extraPackages)"))
        assertTrue("keyboard = keyboardPlan," in applyHeld)
        val writers = main.walkTopDown().filter { it.isFile && it.extension == "kt" && "setSecureSetting(" in it.readText() }.map { it.name }.toList()
        assertEquals(listOf("KeyboardRuntime.kt"), writers)
    }

    private companion object {
        const val OWN = "me.vibb.launcher"
    }
}
