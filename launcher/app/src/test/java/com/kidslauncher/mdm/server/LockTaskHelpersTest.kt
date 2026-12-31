package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.calls.CallPolicyState
import com.kidslauncher.mdm.calls.CallRules
import com.kidslauncher.mdm.play.PLAY_CORE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Step 9 B4 with qa-09-design.md #2/#3/#4: the kiosk app block and the system helpers pinned with it. */
class LockTaskHelpersTest {
    private val settings = "com.android.settings"
    private val camera = "com.android.camera2"
    private val dialer = "com.android.dialer"
    private val forbidden = setOf(settings, camera)

    private val resolved = mapOf(
        HelperKind.EMERGENCY_DIALER to ResolvedHelper("com.android.phone", system = true),
        HelperKind.TELECOM to ResolvedHelper("com.android.server.telecom", system = true),
        HelperKind.PERMISSION_CONTROLLER to ResolvedHelper("com.google.android.permissioncontroller", system = true),
        HelperKind.CHOOSER to ResolvedHelper("com.android.intentresolver", system = true),
        HelperKind.DOCUMENTS to ResolvedHelper("com.google.android.documentsui", system = true),
        HelperKind.PHOTO_PICKER to ResolvedHelper("com.google.android.providers.media.module", system = true),
        HelperKind.CELL_BROADCAST to ResolvedHelper("com.google.android.cellbroadcastreceiver", system = true),
        HelperKind.RESOLVER to ResolvedHelper("android", system = true),
    )

    @Test
    fun `system helpers resolved on this phone are pinned`() {
        assertEquals(
            setOf(
                "com.android.phone", "com.android.server.telecom", "com.google.android.permissioncontroller",
                "com.android.intentresolver", "com.google.android.documentsui",
                "com.google.android.providers.media.module", "com.google.android.cellbroadcastreceiver", "android",
            ),
            lockTaskHelpers(resolved, forbidden),
        )
    }

    @Test
    fun `never Settings, Play, GMS, GSF or the camera - and never a non-system app`() {
        val hostile = mapOf(
            HelperKind.TELECOM to ResolvedHelper(settings, system = true),
            HelperKind.CHOOSER to ResolvedHelper(camera, system = true),
            HelperKind.DOCUMENTS to ResolvedHelper("com.android.vending", system = true),
            HelperKind.PHOTO_PICKER to ResolvedHelper("com.google.android.gms", system = true),
            HelperKind.CELL_BROADCAST to ResolvedHelper("com.google.android.gsf", system = true),
            HelperKind.PERMISSION_CONTROLLER to ResolvedHelper("com.evil.picker", system = false),
        )
        assertEquals(emptySet<String>(), lockTaskHelpers(hostile, forbidden))
        assertEquals(emptySet<String>(), lockTaskHelpers(mapOf(HelperKind.TELECOM to null), forbidden))
    }

    @Test
    fun `a forbidden or non-system first match doesn't hide the real helper (qa-09-code 6)`() {
        val telecom = ResolvedHelper("com.android.server.telecom", system = true)
        assertEquals(
            telecom,
            firstHelper(listOf(ResolvedHelper(camera, true), ResolvedHelper("com.evil", false), ResolvedHelper("com.android.vending", true), telecom), forbidden),
        )
        assertEquals(null, firstHelper(listOf(ResolvedHelper(settings, true)), forbidden))
    }

    private val recents = "com.google.android.apps.nexuslauncher"

    @Test
    fun `the provider is trusted only as a system app with a HOME or the recents activity - never SystemUI (qa-16d-code 5)`() {
        assertEquals(recents, trustedRecentsProvider(recents, system = true, hasHome = true, hasRecentsActivity = true))
        assertEquals(recents, trustedRecentsProvider(recents, system = true, hasHome = true, hasRecentsActivity = false))
        assertEquals(recents, trustedRecentsProvider(recents, system = true, hasHome = false, hasRecentsActivity = true))
        assertEquals(null, trustedRecentsProvider(recents, system = true, hasHome = false, hasRecentsActivity = false))
        assertEquals(null, trustedRecentsProvider(recents, system = false, hasHome = true, hasRecentsActivity = true))
        assertEquals(null, trustedRecentsProvider(null, system = true, hasHome = true, hasRecentsActivity = true))
        // Legacy recents in SystemUI: pinning it would open every exported SystemUI activity.
        for (never in listOf("com.android.systemui", "android", "com.android.vending", "com.google.android.gms")) {
            assertEquals(never, null, trustedRecentsProvider(never, system = true, hasHome = true, hasRecentsActivity = true))
        }
    }

    @Test
    fun `the recents provider is a helper - resolved, system only, never forbidden or Play (design 16d)`() {
        val withRecents = resolved + (HelperKind.RECENTS to ResolvedHelper(recents, system = true))
        assertTrue(recents in lockTaskHelpers(withRecents, forbidden))
        // Never a non-system package, whatever the framework resource names; unknown = nothing.
        assertFalse(recents in lockTaskHelpers(resolved + (HelperKind.RECENTS to ResolvedHelper(recents, system = false)), forbidden))
        assertEquals(lockTaskHelpers(resolved, forbidden), lockTaskHelpers(resolved + (HelperKind.RECENTS to null), forbidden))
        for (bad in listOf(settings, camera, "com.android.vending", "com.google.android.gms")) {
            assertFalse(bad, bad in lockTaskHelpers(mapOf(HelperKind.RECENTS to ResolvedHelper(bad, system = true)), forbidden))
        }
    }

    private val aospSelector = "com.android.credentialmanager/com.android.credentialmanager.CredentialSelectorActivity"
    private val gmsSelector = "com.google.android.gms/.identitycredentials.ui.CredentialChooserActivity"

    /** Both selectors installed as system apps, as on a Google phone. */
    private val bothInstalled: (String) -> Boolean = { it == "com.android.credentialmanager" || it == "com.google.android.gms" }
    private val noneInstalled: (String) -> Boolean = { false }

    @Test
    fun `the credential selector is the one Android starts - the OEM's when set and enabled, else AOSP's`() {
        // Android 14 (compat34): no OEM config at all.
        assertEquals("com.android.credentialmanager", credentialSelectorPackage(null, oemEnabled = false, defaultComponent = aospSelector, bothInstalled))
        // Android 16 with Google's config overlay (jelly36): Play services' sheet.
        assertEquals("com.google.android.gms", credentialSelectorPackage(gmsSelector, oemEnabled = true, defaultComponent = aospSelector, bothInstalled))
        // The OEM's component set but disabled or missing: AOSP's, as IntentFactory falls back.
        assertEquals("com.android.credentialmanager", credentialSelectorPackage(gmsSelector, oemEnabled = false, defaultComponent = aospSelector, bothInstalled))
        // Blank config strings name nothing.
        assertEquals("com.android.credentialmanager", credentialSelectorPackage("  ", oemEnabled = true, defaultComponent = aospSelector, bothInstalled))
    }

    @Test
    fun `with neither config usable the selector is AOSP's when it is an installed system app (the Jelly Star)`() {
        // The Jelly Star on Android 16 (0.41.0, 2026-11-20): the OEM string is a placeholder without "/", the
        // platform's unreadable - Android starts com.android.credentialmanager/.CredentialSelectorActivity.
        val placeholder = "com.android.config oem CredentialManager Dialog Component"
        assertEquals("com.android.credentialmanager", credentialSelectorPackage(placeholder, oemEnabled = false, defaultComponent = null, bothInstalled))
        assertEquals("com.android.credentialmanager", credentialSelectorPackage(placeholder, oemEnabled = true, defaultComponent = null, bothInstalled))
        // Both configs unreadable.
        assertEquals("com.android.credentialmanager", credentialSelectorPackage(null, oemEnabled = false, defaultComponent = null, bothInstalled))
        // Malformed: no package before the "/".
        assertEquals("com.android.credentialmanager", credentialSelectorPackage("no-slash", oemEnabled = true, defaultComponent = "/x", bothInstalled))
        // A config naming a package that isn't an installed system app is not usable either.
        val other = "com.oem.selector/.Sheet"
        assertEquals("com.android.credentialmanager", credentialSelectorPackage(other, oemEnabled = true, defaultComponent = null, bothInstalled))
        assertEquals("com.oem.selector", credentialSelectorPackage(other, oemEnabled = true, defaultComponent = null) { it == "com.oem.selector" })
        // Without AOSP's selector installed: nothing.
        assertEquals(null, credentialSelectorPackage(placeholder, oemEnabled = false, defaultComponent = null, noneInstalled))
        assertEquals(null, credentialSelectorPackage(null, oemEnabled = false, defaultComponent = aospSelector, noneInstalled))
        // The fallback still meets the forbidden and Play-core rules (here: AOSP's would be pinned, Play's never).
        val fallback = credentialSelectorPackage(placeholder, oemEnabled = false, defaultComponent = null, bothInstalled)!!
        assertTrue(fallback in lockTaskHelpers(resolved + (HelperKind.CREDENTIAL_SELECTOR to ResolvedHelper(fallback, system = true)), forbidden))
        assertFalse(fallback in lockTaskHelpers(mapOf(HelperKind.CREDENTIAL_SELECTOR to ResolvedHelper(fallback, system = true)), setOf(fallback)))
    }

    @Test
    fun `the credential selector is pinned with the block only when it isn't Play services (passkeys-kiosk)`() {
        val aosp = resolved + (HelperKind.CREDENTIAL_SELECTOR to ResolvedHelper("com.android.credentialmanager", system = true))
        assertTrue("com.android.credentialmanager" in lockTaskHelpers(aosp, forbidden))
        // On a GMS phone the sheet is Play services': never pinned, the kiosk stays as it was.
        val gms = resolved + (HelperKind.CREDENTIAL_SELECTOR to ResolvedHelper("com.google.android.gms", system = true))
        assertEquals(lockTaskHelpers(resolved, forbidden), lockTaskHelpers(gms, forbidden))
        // Never a non-system package, never Settings.
        for (bad in listOf(ResolvedHelper("com.evil.selector", system = false), ResolvedHelper(settings, system = true))) {
            assertEquals(lockTaskHelpers(resolved, forbidden), lockTaskHelpers(resolved + (HelperKind.CREDENTIAL_SELECTOR to bad), forbidden))
        }
        // Like every helper, only with the block.
        val plan = computeEnforcementPlan(
            allowlist = listOf("org.example.app"), kioskDesired = true, serverLockTaskFeatures = 0, overrideActive = false,
            controllable = setOf("org.example.app"), ownPackage = "me.vibb.launcher", systemDialer = null,
            blockActivityStart = false, lockTaskHelpers = lockTaskHelpers(aosp, forbidden),
        )
        assertFalse("com.android.credentialmanager" in plan.kioskPackages.orEmpty())
        val blocked = computeEnforcementPlan(
            allowlist = listOf("org.example.app"), kioskDesired = true, serverLockTaskFeatures = 0, overrideActive = false,
            controllable = setOf("org.example.app"), ownPackage = "me.vibb.launcher", systemDialer = null,
            blockActivityStart = true, lockTaskHelpers = lockTaskHelpers(aosp, forbidden),
        )
        assertTrue("com.android.credentialmanager" in blocked.kioskPackages.orEmpty())
    }

    @Test
    fun `the MediaStore provider is pinned with the block even when the photo picker is another package (media-provider-helper)`() {
        val module = "com.google.android.providers.media.module"
        // The newer photo picker: ACTION_PICK_IMAGES no longer resolves to the provider's module.
        val newPicker = resolved + (HelperKind.PHOTO_PICKER to ResolvedHelper("com.google.android.photopicker", system = true))
        assertFalse(module in lockTaskHelpers(newPicker, forbidden))
        val withProvider = newPicker + (HelperKind.MEDIA_PROVIDER to ResolvedHelper(module, system = true))
        assertTrue(module in lockTaskHelpers(withProvider, forbidden))
        assertTrue("com.google.android.photopicker" in lockTaskHelpers(withProvider, forbidden))
        // AOSP's module name the same way; one package for both kinds is one pin.
        val aosp = "com.android.providers.media.module"
        assertTrue(aosp in lockTaskHelpers(mapOf(HelperKind.MEDIA_PROVIDER to ResolvedHelper(aosp, system = true)), forbidden))
        assertEquals(lockTaskHelpers(resolved, forbidden), lockTaskHelpers(resolved + (HelperKind.MEDIA_PROVIDER to ResolvedHelper(module, system = true)), forbidden))
        // Unknown, non-system, forbidden or Play core: nothing.
        assertEquals(lockTaskHelpers(newPicker, forbidden), lockTaskHelpers(newPicker + (HelperKind.MEDIA_PROVIDER to null), forbidden))
        for (bad in listOf(ResolvedHelper("com.evil.media", system = false), ResolvedHelper(settings, system = true), ResolvedHelper("com.google.android.gms", system = true))) {
            assertEquals(bad.packageName, emptySet<String>(), lockTaskHelpers(mapOf(HelperKind.MEDIA_PROVIDER to bad), forbidden))
        }
        assertFalse(module in lockTaskHelpers(withProvider, forbidden + module))
        // Like every helper: only with the block, and also during a time-rule lock (the app's delete inside a usable app).
        val pins = lockTaskHelpers(withProvider, forbidden)
        fun kiosk(block: Boolean, locked: Boolean) = computeEnforcementPlan(
            allowlist = listOf("org.example.app"), kioskDesired = true, serverLockTaskFeatures = 0, overrideActive = false,
            controllable = setOf("org.example.app"), ownPackage = "me.vibb.launcher", systemDialer = null,
            scheduleLocked = locked, blockActivityStart = block, lockTaskHelpers = if (block) pins else emptySet(),
        ).kioskPackages.orEmpty()
        assertTrue(module in kiosk(block = true, locked = false))
        assertTrue(module in kiosk(block = true, locked = true))
        assertFalse(module in kiosk(block = false, locked = false))
    }

    @Test
    fun `kiosk with the block pins the recents provider and keeps OVERVIEW - design 16's drop reverted (16d)`() {
        val server = (LOCK_TASK_FEATURE_SYSTEM_INFO or LOCK_TASK_FEATURE_NOTIFICATIONS or LOCK_TASK_FEATURE_HOME or
            LOCK_TASK_FEATURE_OVERVIEW or LOCK_TASK_FEATURE_GLOBAL_ACTIONS).toLong()
        val withRecents = lockTaskHelpers(resolved + (HelperKind.RECENTS to ResolvedHelper(recents, system = true)), forbidden)
        fun plan(block: Boolean, locked: Boolean = false, helpers: Set<String> = withRecents, kiosk: Boolean = true) = computeEnforcementPlan(
            listOf("org.example.game"), kiosk, server, false, controllable, "me.vibb.launcher", dialer,
            scheduleLocked = locked, blockActivityStart = block, lockTaskHelpers = if (block) helpers else emptySet(),
        )
        for (locked in listOf(false, true)) {
            val on = plan(block = true, locked = locked)
            assertTrue(recents in on.kioskPackages!!)
            assertEquals(server.toInt() or LOCK_TASK_FEATURE_KEYGUARD or LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK, on.lockTaskFeatures)
        }
        // Not resolvable as a system app: not pinned, and OVERVIEW still stays (the user's gesture rule).
        val unpinned = plan(block = true, helpers = lockTaskHelpers(resolved, forbidden))
        assertFalse(recents in unpinned.kioskPackages!!)
        assertTrue(unpinned.lockTaskFeatures and LOCK_TASK_FEATURE_OVERVIEW != 0)
        // Without the block nothing is pinned for it (no BlockedAppActivity possible); kiosk off: no list.
        assertFalse(recents in plan(block = false).kioskPackages!!)
        assertTrue(plan(block = false).lockTaskFeatures and LOCK_TASK_FEATURE_OVERVIEW != 0)
        assertEquals(null, plan(block = true, kiosk = false).kioskPackages)
    }

    /** Design 98 §2.2 step 4: Flymodus's route window - Settings and the disabled status bar only while unlocked with the
     * kiosk on; a LOCKED pass leaves Settings and the recents provider out, so the route's start is blocked. */
    @Test
    fun `the route pin adds Settings only unlocked with the kiosk on, never while LOCKED`() {
        val settings = "com.android.settings"
        val kiosk = setOf("me.vibb.launcher", "org.example.game", recents)
        val open = lockTaskWhileLocked(kiosk, 127, false, locked = false, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), recentsPin = recents, routePin = settings)
        assertEquals(kiosk + settings, open.packages)
        assertTrue(open.statusBarDisabled)
        val locked = lockTaskWhileLocked(kiosk, 127, false, locked = true, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), recentsPin = recents, routePin = settings)
        assertFalse(settings in locked.packages!!)
        assertFalse(recents in locked.packages!!)
        // Closed: the list and the status bar as the chrome's own inputs say.
        val closed = lockTaskWhileLocked(kiosk, 127, false, locked = false, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), recentsPin = recents)
        assertEquals(kiosk, closed.packages)
        assertFalse(closed.statusBarDisabled)
        // The kiosk off (the pause, Åpne for oppsett): nothing pinned, nothing added.
        assertEquals(null, lockTaskWhileLocked(null, 127, false, locked = false, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), routePin = settings).packages)
    }

    /** Q99-H1: in lock task `setStatusBarDisabled` is only recorded, so the window closes the shade through the features:
     * no NOTIFICATIONS (Android's DISABLE2_NOTIFICATION_SHADE) while Settings is pinned, every other bit as the plan has
     * it, and the plan's features again once the window closes. */
    @Test
    fun `the route window drops the shade from the features and the close gives it back`() {
        val settings = "com.android.settings"
        val kiosk = setOf("me.vibb.launcher", "org.example.game")
        fun pass(base: Int, pin: String?) =
            lockTaskWhileLocked(kiosk, base, false, locked = false, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), routePin = pin)
        // 127 (all) -> 125; the server's 111 (bit 64 on, D1) -> 109: KEYGUARD, the app block, Home, Recents, SYSTEM_INFO stay.
        assertEquals(125, pass(127, settings).features)
        assertEquals(109, pass(111, settings).features)
        assertEquals(0, pass(111, settings).features and LOCK_TASK_FEATURE_NOTIFICATIONS)
        assertEquals(LOCK_TASK_FEATURE_KEYGUARD or LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK, pass(111, settings).features and (LOCK_TASK_FEATURE_KEYGUARD or LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK))
        // A plan without the shade stays as it is.
        assertEquals(109, pass(109, settings).features)
        // Closed: the plan's features, the shade back.
        assertEquals(127, pass(127, null).features)
        assertEquals(111, pass(111, null).features)
        // LOCKED during the window: the lock's own features (no shade either), Settings left out.
        val locked = lockTaskWhileLocked(kiosk, 111, false, locked = true, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), routePin = settings)
        assertEquals(featuresWhileLocked(111, true), locked.features)
        assertEquals(97, locked.features)
        assertEquals(125, routeWindowFeatures(127))
        // The close's first pass: Settings out, the shade still blocked - never the shade back with Settings pinnable.
        val closing = lockTaskWhileLocked(kiosk, 111, false, locked = false, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), routeClosing = true)
        assertEquals(kiosk, closing.packages)
        assertEquals(109, closing.features)
        // LOCKED or the kiosk off: the close changes nothing there.
        assertEquals(97, lockTaskWhileLocked(kiosk, 111, false, locked = true, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), routeClosing = true).features)
        assertEquals(null, lockTaskWhileLocked(null, 111, false, locked = false, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), routeClosing = true).packages)
    }

    /** Design 105 §2.1: the rule's clocks are in the kiosk-on LOCKED row always, in the not-LOCKED rows only while dark;
     * the kiosk off doesn't take them; the fallback uses the stored ones. */
    @Test
    fun `the rule clock pins are in the list while LOCKED or dark only`() {
        val own = "me.vibb.launcher"
        val clock = "org.fossify.clock"
        val kiosk = setOf(own, "org.example.game")
        val pins = setOf(clock)
        fun packages(locked: Boolean, dark: Boolean, kioskPackages: Set<String>? = kiosk, route: String? = null, closing: Boolean = false) =
            lockTaskWhileLocked(kioskPackages, 127, false, locked, own, setOf("com.android.phone"), routePin = route, routeClosing = closing, ruleClockPins = pins, dark = dark).packages
        assertEquals(kiosk + clock, packages(locked = true, dark = false))
        assertEquals(kiosk + clock, packages(locked = true, dark = true))
        assertEquals(kiosk, packages(locked = false, dark = false))
        assertEquals(kiosk + clock, packages(locked = false, dark = true))
        assertEquals(kiosk + settings, packages(locked = false, dark = false, route = settings))
        assertEquals(kiosk + clock + settings, packages(locked = false, dark = true, route = settings))
        assertEquals(kiosk, packages(locked = false, dark = false, closing = true))
        // The kiosk off: as before.
        assertEquals(setOf(own, "com.android.phone"), packages(locked = true, dark = true, kioskPackages = null))
        assertEquals(null, packages(locked = false, dark = true, kioskPackages = null))
        // The fallback: out unlocked and lit, in LOCKED or dark.
        assertEquals(kiosk, fallbackKioskPackages(kiosk + clock, null, 127, pins, clocksIn = false))
        assertEquals(kiosk + clock, fallbackKioskPackages(kiosk, null, 127, pins, clocksIn = true))
        assertEquals(kiosk + clock, fallbackKioskPackages(kiosk + clock, null, 127))
    }

    /** Design 105 §2.1: dark is the screen off, or lit for less than the settle (1.5 s), or interactive before the
     * screen-on was noted (code QA L1); Android's keyguard locked puts the clocks in as well. */
    @Test
    fun `clockDark and ruleClocksIn - off, lit inside and past the settle, the keyguard`() {
        assertTrue(clockDark(interactive = false, screenOnAtMs = null, nowMs = 10_000))
        assertTrue(clockDark(interactive = false, screenOnAtMs = 1_000, nowMs = 100_000))
        assertTrue(clockDark(interactive = true, screenOnAtMs = 10_000, nowMs = 11_499))
        assertFalse(clockDark(interactive = true, screenOnAtMs = 10_000, nowMs = 11_500))
        assertTrue("no screen-on since the last off", clockDark(interactive = true, screenOnAtMs = null, nowMs = 10_000))
        assertTrue("Android's keyguard, lit and settled", ruleClocksIn(true, 10_000, 20_000, keyguardLocked = true))
        assertFalse(ruleClocksIn(true, 10_000, 20_000, keyguardLocked = false))
        assertTrue(ruleClocksIn(false, null, 20_000, keyguardLocked = false))
    }

    @Test
    fun `LOCKED takes the recents provider out of the kiosk list, unlocked puts it back (qa-16d-code 1)`() {
        val kiosk = setOf("me.vibb.launcher", "org.example.game", recents)
        val unlocked = 127
        val locked = lockTaskWhileLocked(kiosk, unlocked, false, locked = true, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), recentsPin = recents)
        // Every other package stays (their locked tasks keep their state); Home, Recents and the shade go (113).
        assertEquals(kiosk - recents, locked.packages)
        assertEquals(113, locked.features)
        assertEquals(kiosk, lockTaskWhileLocked(kiosk, unlocked, false, locked = false, ownPackage = "me.vibb.launcher", lockHelpers = emptySet(), recentsPin = recents).packages)
        // No pin known: the list as it is.
        assertEquals(kiosk, lockTaskWhileLocked(kiosk, unlocked, false, true, "me.vibb.launcher", emptySet()).packages)
        // The plan names its pin only when the provider is in the kiosk list.
        val withRecents = lockTaskHelpers(resolved + (HelperKind.RECENTS to ResolvedHelper(recents, system = true)), forbidden)
        fun plan(block: Boolean, kioskOn: Boolean = true) = computeEnforcementPlan(
            listOf("org.example.game"), kioskOn, 127, false, controllable, "me.vibb.launcher", dialer,
            blockActivityStart = block, lockTaskHelpers = if (block) withRecents else emptySet(), recentsPackage = recents,
        )
        assertEquals(recents, plan(block = true).recentsPin)
        assertEquals(null, plan(block = false).recentsPin)
        assertEquals(null, plan(block = true, kioskOn = false).recentsPin)
        // Without a plan: the platform's list after a LOCKED pass lacks it - unlocked it goes back in
        // whenever the app block is on.
        val blocked = 63 or LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK
        assertEquals(kiosk, fallbackKioskPackages(kiosk - recents, recents, blocked))
        assertEquals(kiosk - recents, fallbackKioskPackages(kiosk - recents, recents, 63))
        assertEquals(kiosk - recents, fallbackKioskPackages(kiosk - recents, null, blocked))
        assertEquals(kiosk - recents, lockTaskWhileLocked(fallbackKioskPackages(kiosk - recents, recents, blocked), blocked, false, true, "me.vibb.launcher", emptySet(), recentsPin = recents).packages)
        // Design 98 code QA L4: Settings in the platform's list is a route window a process death left open - never kept.
        assertEquals(kiosk, fallbackKioskPackages(kiosk + "com.android.settings", recents, blocked))
        assertEquals(kiosk - recents, fallbackKioskPackages(kiosk - recents + "com.android.settings", recents, 63))
        // Kiosk off: the lock pins only our package and the PIN-lock helpers - never the recents
        // provider (no block bit there, so no dialog; pinning it would open its stock home to a call app).
        val kioskOff = lockTaskWhileLocked(null, unlocked, false, true, "me.vibb.launcher", setOf("com.android.phone"))
        assertFalse(recents in kioskOff.packages!!)
    }

    @Test
    fun `the recents provider is resolved for the kiosk block only - never a PIN-lock or VoIP helper`() {
        val enforcer = listOf("src/main", "app/src/main").map { java.io.File(it, "java/com/kidslauncher/mdm/server/AppEnforcer.kt") }
            .first { it.exists() }.readText()
        assertEquals(1, Regex("HelperKind\\.RECENTS to systemRecentsPackage\\(context\\)").findAll(enforcer).count())
        for (fn in listOf("resolvePinLockHelpers", "resolveVoipHelpers")) {
            val body = enforcer.substringAfter("fun $fn(").substringBefore("\n    }")
            assertFalse(fn, body.contains("RECENTS"))
        }
        assertTrue(enforcer.contains("Resources.getSystem()"))
        assertTrue(enforcer.contains("\"config_recentsComponentName\", \"string\", \"android\""))
    }

    @Test
    fun `the block bit follows the server switch and never comes from lock_task_features`() {
        assertEquals(LOCK_TASK_FEATURE_KEYGUARD or 1, lockTaskFeatures(1 or 64, blockActivityStart = false))
        assertEquals(LOCK_TASK_FEATURE_KEYGUARD or 1 or 64, lockTaskFeatures(1, blockActivityStart = true))
    }

    @Test
    fun `the unpin lifts the app block alone, and writes nothing without it`() {
        // 127 (0x7f): the unlocked kiosk's features in the pass of §6af, written as 63 (0x3f) before the
        // list was emptied; 113: the same kiosk while LOCKED.
        assertEquals(63, unpinFeatures(127))
        assertEquals(49, unpinFeatures(113))
        assertEquals(LOCK_TASK_FEATURE_KEYGUARD or 1, unpinFeatures(lockTaskFeatures(1, blockActivityStart = true)))
        assertEquals(null, unpinFeatures(lockTaskFeatures(1, blockActivityStart = false)))
        assertEquals(null, unpinFeatures(LOCK_TASK_FEATURE_GLOBAL_ACTIONS))
        assertEquals(null, unpinFeatures(0))
        // The order in the one writer: the block is lifted, then the stored switch goes off (Home, restarted
        // inside the emptying call, reads it when it resumes), and only then the list is emptied.
        val chrome = listOf("src/main", "app/src/main").map { java.io.File(it, "java/com/kidslauncher/mdm/lock/LockTaskChrome.kt") }
            .first { it.exists() }.readText()
        val lift = chrome.indexOf("val blockLifted = liftAppBlock(dpm, admin)")
        val off = chrome.indexOf("mdm.kioskEnabled(false)")
        val emptied = chrome.indexOf("dpm.setLockTaskPackages(admin, emptyArray())")
        assertTrue(lift > 0 && lift < off && off < emptied)
        assertEquals(off, chrome.lastIndexOf("mdm.kioskEnabled(false)"))
    }

    private val callsOn = CallPolicyState.Managed(CallRules(callsEnabled = true))
    private val controllable = listOf("me.vibb.launcher", dialer, "org.example.game")
    private val helpers = lockTaskHelpers(resolved, forbidden)

    private fun plan(block: Boolean, locked: Boolean = false, calls: CallPolicyState = callsOn, allow: List<String> = listOf("org.example.game", dialer)) =
        computeEnforcementPlan(
            allow, true, 0, false, controllable, "me.vibb.launcher", dialer,
            callState = calls, ourDialerActive = true, scheduleLocked = locked,
            blockActivityStart = block, lockTaskHelpers = helpers + dialer + "com.android.vending",
        )

    @Test
    fun `helpers are pinned only with the block, also during a time-rule lock`() {
        val on = plan(block = true)
        assertTrue(on.kioskPackages!!.containsAll(helpers))
        assertTrue(on.lockTaskFeatures and LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK != 0)
        val locked = plan(block = true, locked = true)
        assertTrue(locked.kioskPackages!!.containsAll(helpers))
        assertTrue("com.android.phone" in locked.kioskPackages!!)
        val off = plan(block = false)
        assertFalse(off.kioskPackages!!.any { it in helpers })
        assertEquals(0, off.lockTaskFeatures and LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK)
    }

    @Test
    fun `with the block the system dialer is always pinned - in-call UI and emergency (qa-09-code 1)`() {
        val noCallsLock = computeEnforcementPlan(
            listOf("org.example.game"), true, 0, false, controllable, "me.vibb.launcher", dialer,
            scheduleLocked = true, ruleBlocksCalls = true, blockActivityStart = true, lockTaskHelpers = helpers,
        )
        for (kiosk in listOf(
            plan(true)!!.kioskPackages!!, // calls managed
            plan(true, calls = CallPolicyState.Unmanaged, allow = listOf("org.example.game"))!!.kioskPackages!!,
            plan(true, locked = true)!!.kioskPackages!!,
            noCallsLock.kioskPackages!!,
        )) {
            assertTrue(dialer in kiosk)
            assertFalse(kiosk.any { it in PLAY_CORE })
        }
        // Pinning changes no call rule: its keypad still goes through our redirection/in-call
        // services (managed) or DISALLOW_OUTGOING_CALLS.
        assertTrue(noCallsLock.restrictOutgoingCalls)
        assertTrue(plan(true, calls = CallPolicyState.Unmanaged, allow = listOf("org.example.game")).restrictOutgoingCalls)
        assertEquals(plan(false).restrictOutgoingCalls, plan(true).restrictOutgoingCalls)
        // Without the block, the old rule: never pinned while calls are managed.
        assertFalse(dialer in plan(false).kioskPackages!!)
    }
}

/** Handy step 10 (design §3, QA 10 #1/#10): the lock-task setting while the PIN lock is LOCKED. */
class PinLockTaskTest {
    private val own = "me.vibb.launcher"
    private val kiosk = setOf(own, "org.fossify.calendar", "com.android.phone")
    private val serverFeatures = LOCK_TASK_FEATURE_SYSTEM_INFO or LOCK_TASK_FEATURE_NOTIFICATIONS or
        LOCK_TASK_FEATURE_HOME or LOCK_TASK_FEATURE_OVERVIEW or LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
        LOCK_TASK_FEATURE_KEYGUARD or LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK
    private val helpers = setOf("com.android.phone", "com.android.server.telecom", "com.android.dialer", "com.google.android.deskclock")

    @Test
    fun `featuresWhileLocked drops the shade, Home and Recents and keeps the rest`() {
        val locked = featuresWhileLocked(serverFeatures, true)
        assertEquals(0, locked and LOCK_TASK_FEATURE_NOTIFICATIONS)
        assertEquals(0, locked and LOCK_TASK_FEATURE_HOME)
        assertEquals(0, locked and LOCK_TASK_FEATURE_OVERVIEW)
        assertTrue(locked and LOCK_TASK_FEATURE_KEYGUARD != 0)
        assertTrue(locked and LOCK_TASK_FEATURE_SYSTEM_INFO != 0)
        assertTrue(locked and LOCK_TASK_FEATURE_GLOBAL_ACTIONS != 0)
        assertTrue(locked and LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK != 0)
        assertEquals(serverFeatures, featuresWhileLocked(serverFeatures, false))
        assertTrue("keyguard is forced", featuresWhileLocked(0, true) and LOCK_TASK_FEATURE_KEYGUARD != 0)
    }

    @Test
    fun `kiosk on - the kiosk list is never touched, only the features`() {
        val locked = lockTaskWhileLocked(kiosk, serverFeatures, restrictCreateWindows = false, locked = true, ownPackage = own, lockHelpers = helpers)
        assertEquals(kiosk, locked.packages)
        assertEquals(featuresWhileLocked(serverFeatures, true), locked.features)
        assertTrue(locked.statusBarDisabled)
        assertTrue("no overlays over the lock", locked.createWindowsBlocked)
        // Design 166 part 1: unlocked, the status bar is held while lock task runs (only recorded there) ...
        val open = lockTaskWhileLocked(kiosk, serverFeatures, restrictCreateWindows = false, locked = false, ownPackage = own, lockHelpers = helpers,
            lockTaskRunning = true, lockTaskSeenThisBoot = true)
        assertEquals(LockTaskSetting(kiosk, serverFeatures, statusBarDisabled = true, createWindowsBlocked = false), open)
        // ... and given back with none running once this boot has seen one.
        val gap = lockTaskWhileLocked(kiosk, serverFeatures, restrictCreateWindows = false, locked = false, ownPackage = own, lockHelpers = helpers,
            lockTaskRunning = false, lockTaskSeenThisBoot = true)
        assertEquals(LockTaskSetting(kiosk, serverFeatures, statusBarDisabled = false, createWindowsBlocked = false), gap)
    }

    @Test
    fun `kiosk off - ours plus the helpers only, KEYGUARD, GLOBAL_ACTIONS and SYSTEM_INFO`() {
        val locked = lockTaskWhileLocked(null, serverFeatures, restrictCreateWindows = false, locked = true, ownPackage = own,
            lockHelpers = helpers + com.kidslauncher.mdm.play.PLAY_STORE)
        assertEquals(setOf(own) + helpers, locked.packages)
        assertEquals(LOCK_TASK_FEATURE_KEYGUARD or LOCK_TASK_FEATURE_GLOBAL_ACTIONS or LOCK_TASK_FEATURE_SYSTEM_INFO, locked.features)
        assertTrue(locked.statusBarDisabled)
        assertTrue(locked.createWindowsBlocked)
        // Design 166 part 1: the boot hold is the kiosk's only - with it off nothing holds the status bar.
        for (running in listOf(false, true)) for (seen in listOf(false, true)) {
            val open = lockTaskWhileLocked(null, serverFeatures, restrictCreateWindows = true, locked = false, ownPackage = own, lockHelpers = helpers,
                lockTaskRunning = running, lockTaskSeenThisBoot = seen)
            assertEquals(null, open.packages)
            assertFalse("running=$running seen=$seen", open.statusBarDisabled)
        }
        val open = lockTaskWhileLocked(null, serverFeatures, restrictCreateWindows = true, locked = false, ownPackage = own, lockHelpers = helpers)
        assertTrue("the budget's own overlay block stays", open.createWindowsBlocked)
    }

    @Test
    fun `the status bar = locked or fenced or the kiosk's boot hold (qa-11 4, design 166 part 1)`() {
        for (kioskList in listOf(kiosk, null)) for (locked in listOf(false, true)) for (fenced in listOf(false, true)) {
            for (running in listOf(false, true)) for (seen in listOf(false, true)) {
                val setting = lockTaskWhileLocked(kioskList, serverFeatures, restrictCreateWindows = false, locked = locked,
                    ownPackage = own, lockHelpers = helpers, fenced = fenced, lockTaskRunning = running, lockTaskSeenThisBoot = seen)
                val kioskOn = kioskList != null
                assertEquals("kiosk=$kioskOn locked=$locked fenced=$fenced running=$running seen=$seen",
                    locked || fenced || (kioskOn && (running || !seen)), setting.statusBarDisabled)
            }
        }
        // Nothing else changes: the fence never touches lock-task packages or features.
        val fencedOpen = lockTaskWhileLocked(kiosk, serverFeatures, restrictCreateWindows = false, locked = false, ownPackage = own, lockHelpers = helpers, fenced = true)
        assertEquals(LockTaskSetting(kiosk, serverFeatures, statusBarDisabled = true, createWindowsBlocked = false), fencedOpen)
    }

    @Test
    fun `a release after a pre-kill failure re-enables the status bar despite the latch (qa-11 4)`() {
        val latch = StatusBarLatch()
        fun pass(locked: Boolean, fenced: Boolean): Boolean? {
            val wanted = lockTaskWhileLocked(null, serverFeatures, false, locked, own, helpers, fenced).statusBarDisabled
            return latch.toWrite(wanted)?.also { latch.written(it) }
        }
        assertEquals(false, pass(locked = false, fenced = false))
        assertEquals(null, pass(locked = false, fenced = false))
        // Fence (PIN lock off): the bar goes off ...
        latch.invalidate()
        assertEquals(true, pass(locked = false, fenced = true))
        // ... the install fails before the kill, the old process releases: the bar comes back.
        latch.invalidate()
        assertEquals(false, pass(locked = false, fenced = false))
        // Even if something else wrote the platform behind the latch's back, an invalidate re-writes.
        latch.invalidate()
        assertEquals(false, pass(locked = false, fenced = false))
        // LOCKED keeps it off after the release.
        latch.invalidate()
        assertEquals(true, pass(locked = true, fenced = false))
    }

    /**
     * Design 166 part 1, the boot hold: the stored value is `true` in kiosk use (written while lock task runs, only
     * recorded), so a boot starts held; until this boot's first lock task the kiosk keeps it, after that a moment with
     * the kiosk on and no lock task gives it back.
     */
    @Test
    fun `the boot hold - the status bar stays disabled until the boot's first lock task`() {
        fun bar(running: Boolean, seen: Boolean, fenced: Boolean = false) = lockTaskWhileLocked(kiosk, serverFeatures, false, locked = false,
            ownPackage = own, lockHelpers = helpers, fenced = fenced, lockTaskRunning = running, lockTaskSeenThisBoot = seen).statusBarDisabled
        assertTrue("the gap after the unlock: no lock task yet this boot", bar(running = false, seen = false))
        assertTrue("the first lock task", bar(running = true, seen = false))
        assertTrue("kiosk use: written while lock task runs", bar(running = true, seen = true))
        assertFalse("seen this boot, none running now (a call at the relock)", bar(running = false, seen = true))
        assertTrue("the fence holds it either way", bar(running = false, seen = true, fenced = true))
        // The rows with Settings pinned for a window keep their own `true`.
        assertTrue(lockTaskWhileLocked(kiosk, serverFeatures, false, false, own, helpers, routePin = "com.android.settings",
            lockTaskRunning = false, lockTaskSeenThisBoot = true).statusBarDisabled)
    }

    @Test
    fun `seen this boot - only the stamp of this boot's count`() {
        assertTrue(com.kidslauncher.mdm.lock.lockTaskSeenThisBoot(stampedBoot = 42, boot = 42))
        assertFalse("an earlier boot's stamp", com.kidslauncher.mdm.lock.lockTaskSeenThisBoot(stampedBoot = 41, boot = 42))
        assertFalse("no stamp", com.kidslauncher.mdm.lock.lockTaskSeenThisBoot(stampedBoot = -1, boot = 42))
        assertFalse("the count unreadable", com.kidslauncher.mdm.lock.lockTaskSeenThisBoot(stampedBoot = -1, boot = -1))
    }

    /** Design 166 part 1: both passes (the plan's and applyFallback's kiosk-on case) hand the rule its hold inputs; Home
     * stamps the boot when it sees lock task running, and the stamp asks for a chrome pass. */
    @Test
    fun `the boot hold is wired into both passes and Home's reconcile`() {
        val chrome = code("lock/LockTaskChrome.kt")
        for (pass in listOf("private fun planPass(", "private fun fallbackPass(")) {
            val body = chrome.substringAfter(pass).substringBefore("\n    }\n")
            // Code QA L3: read only for a not-LOCKED kiosk-on pass.
            assertTrue(pass, Regex("""lockTaskRunning = (kioskOn|kiosk) && !locked && lockTaskRunning\(context\)""").containsMatchIn(body))
            assertTrue(pass, Regex("""lockTaskSeenThisBoot = !(kioskOn|kiosk) \|\| locked \|\| BootHold\.seenThisBoot\(context\)""").containsMatchIn(body))
        }
        assertTrue(chrome.substringAfter("private fun applyFallback(").substringBefore("\n    }\n").contains("fallbackPass(context, dpm)"))
        // Code QA M3, L5: every start Home makes (and a running one not yet stamped) reaches the hold - after the try, so
        // a throw of startLockTask never skips it.
        val reconcile = code("ui/HomeActivity.kt").substringAfter("private fun reconcileKioskMode() {").substringBefore("\n    }\n")
        assertTrue(reconcile, reconcile.contains("if (started || (currentlyLocked && !com.kidslauncher.mdm.lock.BootHold.seenInProcess)) {"))
        assertTrue(reconcile.indexOf("startLockTask()") < reconcile.indexOf("started = true"))
        assertTrue(reconcile.indexOf("BootHold.lockTaskStarted(this)") > reconcile.indexOf("retried at the next resume"))
        val hold = code("lock/BootHold.kt")
        val after = hold.substringAfter("private fun afterStart(").substringBefore("\n    }\n")
        assertTrue(after.indexOf("if (!LockTaskChrome.lockTaskRunning(app)) return") in 0 until after.indexOf("val stamp = stamp(app)"))
        assertTrue(after.contains("lockTaskStartPassDue(stamp != Stamp.NONE, LockTaskChrome.statusBarLastWritten) -> PinLockRuntime.requestChromePass(app)"))
        // Emulator gate F2: the boot's first lock task collapses an open shade, then runs the pass.
        assertTrue(after.contains("stamp == Stamp.BOOT -> PinLockRuntime.firstLockTaskPass(app)"))
        val first = code("lock/PinLockRuntime.kt").substringAfter("fun firstLockTaskPass(").substringBefore("\n    }\n")
        val collapse = first.indexOf("if (LockTaskChrome.collapseShade(app)) Thread.sleep(STATUS_BAR_HEAL_FLIP_MS)")
        assertTrue(first, collapse > first.indexOf("chromeExecutor.execute"))
        assertTrue(first, collapse in 0 until first.indexOf("refreshChrome(app)"))
        val shade = chrome.substringAfter("fun collapseShade(").substringBefore("\n    }\n")
        assertTrue(shade.contains("synchronized(this)"))
        assertTrue(shade.contains("val flipped = shadeCollapseFeatures(setting) ?: return false"))
        assertTrue("a pass without a plan reads the original back", shade.contains("healFlip = HealFlip(setting.features, flipped)"))
        assertFalse(shade.contains("setLockTaskPackages") || shade.contains("setStatusBarDisabled"))
        assertTrue(hold.substringAfter("fun lockTaskStarted(").substringBefore("\n    }\n").contains("lockTaskStartIsOneway(Build.VERSION.SDK_INT)"))
        assertTrue("device-protected", hold.contains("createDeviceProtectedStorageContext()"))
        // Code QA M1: the stamp goes before the self-update's fence (and its commit).
        val fence = code("server/UpdateFence.kt").substringAfter("fun fenceBeforeCommit(").substringBefore("\n    }\n")
        assertTrue(fence.indexOf("BootHold.forget(context.applicationContext)") in 0 until fence.indexOf("fenceLocked("))
        // Code QA M2: the bound starts at the first unlock (USER_PRESENT, or a start unlocked), and its release passes.
        val runtime = code("lock/PinLockRuntime.kt")
        assertTrue(runtime.substringAfter("private val userPresentReceiver").contains("BootHold.unlocked(context.applicationContext)"))
        assertTrue(runtime.substringAfter("fun init(context: Context) {").contains("if (!KeyguardCover.keyguardLockedNow(app)) BootHold.unlocked(app)"))
        val release = hold.substringAfter("private fun release(").substringBefore("\n    }\n")
        assertTrue(release.contains("Log.i(LOG_TAG, \"boot hold released: no lock task 10 min after the unlock\")"))
        assertTrue(release.indexOf("seenInProcess = true") in 0 until release.indexOf("PinLockRuntime.requestChromePass(app)"))
        // Code QA L2, L5: the shutdown write stays outside the monitor; a pass after it never stores `false`.
        assertFalse(chrome.substringAfter("fun atShutdown(").substringBefore("\n    }\n").contains("synchronized"))
        assertTrue(chrome.contains("ChromeWrite.STATUS_BAR -> writeStatusBar(dpm, admin, statusBarAtShutdown(setting.statusBarDisabled, kioskOn, BootCover.shuttingDown))"))
        assertTrue(chrome.substringAfter("fun healStatusBarDisable(").substringBefore("\n    }\n").contains("if (BootCover.shuttingDown) return false"))
    }

    @Test
    fun `a lock-task start asks for a pass after the first stamp or when the last write wasn't true (code QA M3, L1)`() {
        assertTrue("the process's first stamp", com.kidslauncher.mdm.lock.lockTaskStartPassDue(first = true, lastWritten = true))
        assertTrue("a pause's end wrote false before the start", com.kidslauncher.mdm.lock.lockTaskStartPassDue(first = false, lastWritten = false))
        assertTrue("unknown", com.kidslauncher.mdm.lock.lockTaskStartPassDue(first = false, lastWritten = null))
        assertFalse("already true: no pass", com.kidslauncher.mdm.lock.lockTaskStartPassDue(first = false, lastWritten = true))
        assertTrue(com.kidslauncher.mdm.lock.lockTaskStartIsOneway(34))
        assertTrue(com.kidslauncher.mdm.lock.lockTaskStartIsOneway(35))
        assertFalse(com.kidslauncher.mdm.lock.lockTaskStartIsOneway(36))
        assertFalse(com.kidslauncher.mdm.lock.lockTaskStartIsOneway(37))
        val latch = StatusBarLatch()
        assertEquals(null, latch.last)
        latch.written(false)
        assertEquals(false, latch.last)
        latch.invalidate()
        assertEquals(null, latch.last)
    }

    @Test
    fun `the boot hold ends 10 min after the unlock - kiosk on, no lock task, no call, keyguard gone (code QA M2)`() {
        val bound = com.kidslauncher.mdm.lock.BOOT_HOLD_BOUND_MS
        assertEquals(600_000L, bound)
        fun expired(kioskOn: Boolean = true, seen: Boolean = false, call: Boolean = false, keyguard: Boolean = false, at: Long? = 1_000L, now: Long = 1_000L + bound) =
            com.kidslauncher.mdm.lock.bootHoldExpired(kioskOn, seen, call, keyguard, at, now)
        assertTrue(expired())
        assertFalse("not yet", expired(now = 1_000L + bound - 1))
        assertFalse("kiosk off: nothing held", expired(kioskOn = false))
        assertFalse("a lock task came", expired(seen = true))
        assertFalse("a call is live", expired(call = true))
        assertFalse("the keyguard is back (a night update waits for the morning)", expired(keyguard = true))
        assertFalse("no unlock seen yet", expired(at = null))
    }

    @Test
    fun `after the shutdown a kiosk-on pass never stores false (code QA L2)`() {
        assertTrue(statusBarAtShutdown(wanted = false, kioskOn = true, shuttingDown = true))
        assertFalse(statusBarAtShutdown(wanted = false, kioskOn = true, shuttingDown = false))
        assertFalse("a pause's pass: the kiosk is off", statusBarAtShutdown(wanted = false, kioskOn = false, shuttingDown = true))
        assertTrue(statusBarAtShutdown(wanted = true, kioskOn = false, shuttingDown = false))
    }

    private fun code(rel: String): String =
        listOf("src/main/java/com/kidslauncher/mdm", "app/src/main/java/com/kidslauncher/mdm").map { java.io.File(it, rel) }.first { it.exists() }.readText()

    @Test
    fun `a VoIP call - kiosk off pins its app and the permission controller with the block bit (design 17)`() {
        val element = "io.element.android.x"
        val permissions = "com.google.android.permissioncontroller"
        val locked = lockTaskWhileLocked(null, serverFeatures, false, locked = true, ownPackage = own, lockHelpers = helpers,
            voipPackages = setOf(element, permissions, com.kidslauncher.mdm.play.PLAY_STORE))
        assertEquals(setOf(own) + helpers + element + permissions, locked.packages)
        assertEquals(PIN_LOCK_FEATURES_KIOSK_OFF or LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK, locked.features)
        assertTrue(locked.statusBarDisabled)
        // Kiosk on: the list is never touched (the app is allowlisted); unlocked: as planned.
        assertEquals(kiosk, lockTaskWhileLocked(kiosk, serverFeatures, false, true, own, helpers, voipPackages = setOf(element)).packages)
        assertEquals(null, lockTaskWhileLocked(null, serverFeatures, false, false, own, helpers, voipPackages = setOf(element)).packages)
        // No call: no block bit with the kiosk off.
        assertEquals(PIN_LOCK_FEATURES_KIOSK_OFF, lockTaskWhileLocked(null, serverFeatures, false, true, own, helpers).features)
    }

    @Test
    fun `the lock's helpers are system packages only, never Settings, the camera or Play`() {
        val got = pinLockHelpers(
            emergencyDialer = ResolvedHelper("com.android.phone", system = true),
            telecom = ResolvedHelper("com.android.server.telecom", system = true),
            systemDialer = ResolvedHelper("com.android.dialer", system = true),
            alarmApp = ResolvedHelper("com.example.thirdpartyclock", system = false),
            forbidden = setOf("com.android.settings"),
        )
        assertEquals(setOf("com.android.phone", "com.android.server.telecom", "com.android.dialer"), got)
        val withRole = pinLockHelpers(
            null, null, ResolvedHelper("com.android.dialer", system = true), null, emptySet(), ourDialerHeld = true,
        )
        assertEquals("our dialer role held: the system dialer's full UI isn't pinned (qa-10-code 5)", emptySet<String>(), withRole)
        val clock = pinLockHelpers(null, null, null, ResolvedHelper("com.google.android.deskclock", system = true), emptySet())
        assertEquals(setOf("com.google.android.deskclock"), clock)
        assertEquals(emptySet<String>(), pinLockHelpers(ResolvedHelper("com.android.settings", true), null, null, null, setOf("com.android.settings")))
        // Design 42 §1.2: the catalog's clock app with its pinned signer, though not a system app.
        assertEquals(setOf("org.fossify.clock"), pinLockHelpers(null, null, null, null, emptySet(), clockApp = "org.fossify.clock"))
    }
}
