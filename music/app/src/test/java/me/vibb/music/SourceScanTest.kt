package me.vibb.music

import me.vibb.music.Fixtures.moduleFile
import me.vibb.music.ui.MusicGlyphs
import me.vibb.music.ui.PLAYER_SPOTIFY_CLEAR_DP
import me.vibb.music.ui.PLAYER_SPOTIFY_ICON_DP
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Checks over the sources and resources: translations, the escape scan (design 21 §4.2: no
 * settings, links, share or web views), the debug feed kept out of everything but src/debug, the
 * category glyphs against music_icons.json, and Storytel's secrets (design 26b §0, §6.1, QA L9).
 */
class SourceScanTest {
    private companion object {
        /** The manifest's two WebView meta-data names (design 26c §5.2). */
        const val WEBVIEW_META_SAFE_BROWSING = "android:name=\"android.webkit.WebView.EnableSafeBrowsing"
        const val WEBVIEW_META_METRICS = "android:name=\"android.webkit.WebView.MetricsOptOut"
    }

    private fun code(f: File) = f.readText()
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\\n]*"), "")
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    private fun sources(path: String) =
        moduleFile(path).walk().filter { it.isFile && it.extension in setOf("kt", "java", "xml") }.toList()

    // Translations (as the launcher's TranslationsTest).

    private val placeholder = Regex("%(\\d+\\$)?[-#+ 0,(]*\\d*(\\.\\d+)?[a-zA-Z%]")

    private fun strings(path: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(moduleFile(path))
        val result = mutableMapOf<String, String>()
        val strings = doc.getElementsByTagName("string")
        for (i in 0 until strings.length) {
            val e = strings.item(i) as org.w3c.dom.Element
            result[e.getAttribute("name")] = e.textContent
        }
        val plurals = doc.getElementsByTagName("item")
        for (i in 0 until plurals.length) {
            val e = plurals.item(i) as org.w3c.dom.Element
            val parent = e.parentNode as org.w3c.dom.Element
            result["${parent.getAttribute("name")}[${e.getAttribute("quantity")}]"] = e.textContent
        }
        return result
    }

    @Test
    fun `P-L3 nothing goes to a backup or a device-to-device transfer - every domain excluded in both rule files`() {
        val manifest = code(moduleFile("src/main/AndroidManifest.xml"))
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
        assertTrue(manifest.contains("android:fullBackupContent=\"@xml/backup_rules\""))
        val domains = setOf("root", "file", "database", "sharedpref", "external", "device_root", "device_file", "device_database", "device_sharedpref")
        fun excluded(path: String, section: String): Set<String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(moduleFile(path))
            val parent = doc.getElementsByTagName(section).item(0) as org.w3c.dom.Element
            assertEquals("$section includes nothing", 0, parent.getElementsByTagName("include").length)
            val ex = parent.getElementsByTagName("exclude")
            return (0 until ex.length).map { ex.item(it) as org.w3c.dom.Element }.filter { it.getAttribute("path") == "." }.map { it.getAttribute("domain") }.toSet()
        }
        assertEquals(domains, excluded("src/main/res/xml/data_extraction_rules.xml", "cloud-backup"))
        assertEquals(domains, excluded("src/main/res/xml/data_extraction_rules.xml", "device-transfer"))
        assertEquals(domains, excluded("src/main/res/xml/backup_rules.xml", "full-backup-content"))
    }

    @Test
    fun `nb translates every string with the same placeholders`() {
        val en = strings("src/main/res/values/strings.xml")
        val nb = strings("src/main/res/values-nb/strings.xml")
        assertTrue(en.size > 50)
        assertEquals(en.keys, nb.keys)
        fun specifiers(text: String) = placeholder.findAll(text).map { it.value }.sorted().toList()
        for ((name, text) in en) assertEquals(name, specifiers(text), specifiers(nb.getValue(name)))
    }

    // The escape scan (like the launcher's KidScreensEscapeTest).

    @Test
    fun `the app opens no settings, links, share sheets or web views`() {
        val banned = listOf(
            "Settings.ACTION_", "Settings.Panel", "Intent.createChooser", "ACTION_SEND", "ACTION_VIEW", "WebView",
            "CustomTabs", "\"android.settings.", "\"android.intent.action.VIEW", "\"android.intent.action.SEND",
            "\"android.intent.action.CHOOSER", "Uri.parse(\"http", "openUri", "LocalUriHandler",
        )
        val files = sources("src/main/java") + sources("src/main/AndroidManifest.xml")
        assertTrue(files.size > 30)
        for (f in files) {
            // design 26c §7.2: the one web view is Spotify's headless player (the next test) - its file is scanned
            // for everything but the word WebView (qa-26c-step5a-code L7) - and the manifest names the WebView
            // only in its two meta-data (Safe Browsing and metrics off)
            val tokens = if (f.name == "SpotifyWebHost.kt") banned - "WebView" else banned
            val text = code(f).replace(WEBVIEW_META_SAFE_BROWSING, "").replace(WEBVIEW_META_METRICS, "")
            for (token in tokens) if (text.contains(token)) fail("${f.name} references $token")
        }
    }

    /**
     * Design 26c §5.2, §7.2: "no web views" became "the one WebView is SpotifyWebHost's, never attached to a
     * window" - `WebView(` only in that file, no `addView` anywhere, its file and content access off, Safe
     * Browsing and metrics off, `addJavascriptInterface` only there, navigation and new windows refused, the
     * protected-media permission only, and every request through WebPolicy (the frames' and the service
     * workers').
     */
    @Test
    fun `the one web view is SpotifyWebHost's, headless and locked down`() {
        val main = sources("src/main/java").filter { it.extension == "kt" }
        for (f in main) {
            val text = code(f)
            if (f.name != "SpotifyWebHost.kt") {
                assertFalse("${f.name} makes a WebView", text.contains("WebView("))
                assertFalse("${f.name} adds a JavaScript interface", text.contains("addJavascriptInterface"))
                assertFalse("${f.name} names android.webkit", text.contains("android.webkit"))
            }
            assertFalse("${f.name}: the web player is never on screen", text.contains("addView"))
        }
        val host = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyWebHost.kt"))
        // the page's, and a throwaway one only to clear the HTTP cache with no page alive (qa-26c-step5a-code L6)
        assertEquals("the page's WebView and the clear's", 2, Regex("""\bWebView\(""").findAll(host).count())
        val clear = host.substringAfter("override fun clearStorage(done: () -> Unit) {").substringBefore("\n    }\n")
        assertTrue(clear.contains("val tmp = WebView(app)\n            tmp.clearCache(true)\n            tmp.destroy()"))
        assertTrue("the next page waits for the cookies' clear", clear.contains("cookies.removeAllCookies {") && clear.contains("main.post(done)"))
        for (setting in listOf(
            "s.setAllowFileAccess(false)", "s.setAllowContentAccess(false)", "s.setGeolocationEnabled(false)",
            "s.setSupportMultipleWindows(false)", "s.safeBrowsingEnabled = false", "s.mediaPlaybackRequiresUserGesture = false",
            "v.addJavascriptInterface(PageBridge(gen), SpotifyPage.BRIDGE)",
            "override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true",
            "WebPolicy.current().decide(url)", "val controller = ServiceWorkerController.getInstance()", "controller.setServiceWorkerClient(",
            "PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID", "request.deny()",
            "sw.setAllowFileAccess(false)", "sw.setAllowContentAccess(false)",
            "v.loadDataWithBaseURL(SpotifyPage.BASE_URL, page, \"text/html\", \"utf-8\", null)",
        )) {
            assertTrue("SpotifyWebHost.kt: $setting", host.contains(setting))
        }
        assertFalse("never a file or content URL allowed", host.contains("setAllowFileAccess(true)") || host.contains("setAllowContentAccess(true)"))
        assertFalse("never androidx.webkit (no new dependency, §11)", host.contains("androidx.webkit"))
        assertFalse("never mixed content", host.contains("mixedContentMode"))
        val manifest = code(moduleFile("src/main/AndroidManifest.xml"))
        // qa-r1-apps-code N3: the update receiver takes the system's protected broadcast only
        val replaced = manifest.substringAfter("android:name=\".PackageReplacedReceiver\"").substringBefore("</receiver>")
        assertTrue("PackageReplacedReceiver is not exported", replaced.contains("android:exported=\"false\""))
        assertTrue(replaced.contains("android.intent.action.MY_PACKAGE_REPLACED"))
        assertTrue(manifest.contains(WEBVIEW_META_SAFE_BROWSING) && manifest.contains(WEBVIEW_META_METRICS))
        assertTrue(manifest.contains("$WEBVIEW_META_SAFE_BROWSING\"\n            android:value=\"false\""))
        assertTrue(manifest.contains("$WEBVIEW_META_METRICS\"\n            android:value=\"true\""))
        // the page bridge's methods are the page's (PlayerJsTest holds player.js to the same names)
        val bridge = host.substringAfter("private inner class PageBridge(").substringBefore("\n    }\n")
        // the SDK's own error text reaches the log only in a debug build (§7.1, qa-26c-step5a-code L8)
        val renderer = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyRenderer.kt"))
        val messageLines = renderer.lines().filter { it.contains("\$message") }
        assertEquals(1, messageLines.size)
        assertTrue(messageLines.single(), messageLines.single().contains("if (BuildConfig.DEBUG) \": \$message\" else \"\""))
        val methods = Regex("""@JavascriptInterface\s+fun ([a-zA-Z]+)\(""").findAll(bridge).map { it.groupValues[1] }.toList()
        assertEquals(me.vibb.music.spotify.SpotifyPage.FROM_PAGE, methods)
        assertEquals("only the bridge is exposed", methods.size, Regex("@JavascriptInterface").findAll(host).count())
    }

    /** The episode carousel (design 27) is part of the player: no new screen, nothing it opens. */
    @Test
    fun `the screens are still the five of the mockup`() {
        assertEquals(listOf("LIBRARY", "PLAYER", "LIST", "NEWS", "SEARCH"), me.vibb.music.ui.Screen.entries.map { it.name })
        assertTrue(moduleFile("src/main/java/me/vibb/music/ui/EpisodeCarousel.kt").isFile)
    }

    /** The launcher counts no screen time while the player is in front (design 21 §3, QA #5): that is
     * safe only because the auto-lock still ends a player left on - the app never keeps the screen on. */
    @Test
    fun `the app never keeps the screen on`() {
        val banned = listOf("keepScreenOn", "KEEP_SCREEN_ON", "SCREEN_BRIGHT_WAKE_LOCK", "SCREEN_DIM_WAKE_LOCK", "FULL_WAKE_LOCK", "setTurnScreenOn", "turnScreenOn")
        for (f in sources("src/main")) {
            val text = code(f)
            for (token in banned) if (text.contains(token)) fail("${f.name} references $token")
        }
    }

    /**
     * Design 26a §6.5: the launcher's KidVpnService is the always-on VPN without `allowBypass()`, so
     * Android refuses to bind an app's socket to any other network (EPERM) - a Sonos socket bound to
     * the Wi-Fi `Network` would fail every call while the filter is on. Wi-Fi is a gate only; the LAN
     * and the SSDP multicast leave on the default route, which the VPN (192.0.2.2/32 only) never takes.
     */
    @Test
    fun `no socket is bound to a Network - the always-on VPN refuses it`() {
        val banned = listOf(
            "bindSocket", "socketFactory(", ".socketFactory", "SocketFactory()", "etSocketFactory", "bindProcessToNetwork",
            "setProcessDefaultNetwork", ".openConnection(",
        )
        // every source set the app is built from (src/debug too: a debug-only helper ships in debug builds)
        val sets = moduleFile("src").listFiles()!!.filter { it.isDirectory && it.name != "test" && !it.name.startsWith("androidTest") }
        assertTrue(sets.any { it.name == "debug" })
        val files = sets.flatMap { set -> set.walk().filter { it.isFile && it.extension in setOf("kt", "java") }.toList() }
        assertTrue(files.size > 30)
        // design 53 §2.2: the event socket's TLS context hands OkHttp its SSLSocketFactory, which wraps the client's own
        // unbound sockets (the SOAP client's, bound to no Network) - that one expression, in that one file
        val allowed = mapOf("SonosSocket.kt" to "tls.socketFactory")
        for (f in files) {
            val text = code(f).let { t -> allowed[f.name]?.let { t.replace(it, "") } ?: t }
            for (token in banned) if (text.contains(token)) fail("${f.name} references $token")
        }
    }

    /**
     * Android's regex is ICU, not the JVM's: `(?U)` (UNICODE_CHARACTER_CLASS) compiles in these JVM tests and throws
     * PatternSyntaxException on the phone - in Report.kt it failed every sync's report (2026-10-13). Spell the class out.
     */
    @Test
    fun `no regex uses flags Android's ICU rejects`() {
        val banned = listOf("(?U)", "UNICODE_CHARACTER_CLASS")
        val files = moduleFile("src").listFiles()!!.filter { it.isDirectory && it.name != "test" && !it.name.startsWith("androidTest") }
            .flatMap { set -> set.walk().filter { it.isFile && it.extension in setOf("kt", "java") }.toList() }
        assertTrue(files.size > 30)
        for (f in files) {
            val text = code(f)
            for (token in banned) if (text.contains(token)) fail("${f.name} uses $token")
        }
    }

    // The debug feed (like the launcher's DebugHookAbsentTest); the built APKs are checked too
    // (checkReleaseHasNoDebugFeed, a dependency of assembleRelease).

    @Test
    fun `nothing outside src-debug names the debug feed`() {
        val outside = sources("src/main") + (if (File("src/release").exists() || File("app/src/release").exists()) sources("src/release") else emptyList())
        for (f in outside) {
            for (banned in listOf("DebugFeedReceiver", "debugfeed", "debug-feed")) {
                assertFalse("${f.path} names $banned", f.readText().contains(banned))
            }
        }
    }

    @Test
    fun `only the debug manifest declares the feed, guarded by DUMP`() {
        val debug = code(moduleFile("src/debug/AndroidManifest.xml"))
        val receiver = debug.substringAfter("android:name=\"me.vibb.music.debugfeed.DebugFeedReceiver\"").substringBefore("/>")
        assertTrue(receiver, receiver.contains("android:permission=\"android.permission.DUMP\""))
        assertTrue(moduleFile("src/debug/java/me/vibb/music/debugfeed/DebugFeedReceiver.kt").isFile)
    }

    // Category glyphs (generated by scripts/material-symbols.sh).

    @Test
    fun `the glyph table matches music_icons json and every drawable exists`() {
        val json = Json.parseToJsonElement(Fixtures.resource("music_icons.json")).jsonObject
        val icons = json.getValue("icons").jsonObject.keys
        assertEquals(icons, MusicGlyphs.ICONS.keys)
        for (key in icons) assertTrue(key, moduleFile("src/main/res/drawable/music_glyph_$key.xml").isFile)
        val colors = json.getValue("colors").jsonObject
        assertEquals(colors.keys, MusicGlyphs.COLORS.keys)
        for ((key, value) in colors) {
            val hex = value.jsonPrimitive.content.removePrefix("#").toLong(16).toInt() or 0xFF000000.toInt()
            assertEquals(key, hex, MusicGlyphs.COLORS.getValue(key))
        }
    }

    // Storytel (design 26b §0, §3.5, §6.1; QA L9, M2).

    /** Design 26c §5.8, step 8: the web player's lines as the app spells them in bokmål - none names the source. */
    @Test
    fun `nb has the web player's renderer lines`() {
        val nb = strings("src/main/res/values-nb/strings.xml")
        assertEquals("Trenger Wi-Fi", nb["renderer_spotify_needs_wifi"])
        assertEquals("Trenger internett", nb["renderer_spotify_needs_internet"])
        assertEquals("Ikke tilgjengelig nå", nb["renderer_spotify_unavailable"])
        assertEquals("Spør en voksen", nb["renderer_spotify_ask_adult"])
        assertEquals("Virker ikke på telefonen", nb["renderer_spotify_not_on_phone"])
        assertEquals("Spilles et annet sted", nb["renderer_spotify_elsewhere"])
        assertEquals("Stoppet - trykk spill", nb["renderer_spotify_stopped"])
        assertEquals("Lydboka trenger lyttetid", nb["renderer_spotify_no_listening_time"])
        // the notice on the greyed cover (2026-11-09, mockup D)
        assertEquals("Kan ikke spilles nå", nb["cant_play_now"])
        assertEquals("Spør en voksen om hjelp", nb["cant_play_ask_adult"])
        val screen = code(moduleFile("src/main/java/me/vibb/music/ui/PlayerScreen.kt"))
        for (state in me.vibb.music.playback.RendererState.entries) {
            assertTrue("$state has its line", screen.contains("RendererState.${state.name} -> R.string.renderer_"))
        }
    }

    @Test
    fun `nb has Storytel's words`() {
        val nb = strings("src/main/res/values-nb/strings.xml")
        assertEquals("Lydbok", nb["kind_audiobook"])
        assertEquals("%1\$s · del %2\$d av %3\$d", nb["hint_part"])
        assertEquals("Del %1\$d av %2\$d", nb["part_of"])
        assertEquals("Ny bok", nb["new_book"])
    }

    /**
     * The body of the class [declaration] matches, the match ending at that class's own opening brace
     * (qa-26b-step1-code L2: never the next class's); a class without a body fails.
     */
    private fun body(text: String, declaration: Regex): String {
        val open = declaration.find(text)?.range?.last ?: throw AssertionError("no body for ${declaration.pattern}")
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(open, i + 1)
            }
        }
        return text.substring(open)
    }

    @Test
    fun `every type holding a Storytel secret prints it redacted`() {
        val holders = mapOf(
            // design 58: the server's session through the bridge, and in memory
            "src/main/java/me/vibb/music/bridge/StorytelBridgeToken.kt" to listOf("data class Ok("),
            "src/main/java/me/vibb/music/storytel/StorytelSession.kt" to listOf("class Jwt("),
            "src/main/java/me/vibb/music/storytel/StorytelHttp.kt" to listOf("data class StorytelRequest(", "class StorytelResponse("),
            "src/main/java/me/vibb/music/storytel/StorytelApi.kt" to listOf("class Url("),
            // design 158 D20, D27: a stream's minted URL in memory (StreamUrls' own toString: StorytelStreamSourceTest)
            "src/main/java/me/vibb/music/media/StorytelStreamSource.kt" to listOf("class Got("),
            // design 26b step 4b: a Storytel play's signed URL in memory - the body, the result, a snapshot, a hint
            "src/main/java/me/vibb/music/sonos/PlayBody.kt" to listOf("data class PlayBody("),
            "src/main/java/me/vibb/music/sonos/SonosTransport.kt" to listOf("data class PlayResult("),
            "src/main/java/me/vibb/music/sonos/SonosSession.kt" to listOf("data class Moved(", "data class Fields(", "data class PositionInfo("),
        )
        for ((path, classes) in holders) {
            val text = code(moduleFile(path))
            for (c in classes) {
                val b = body(text, Regex(Regex.escape(c) + "[^)]*\\)\\s*(:[^{\\n]*)?\\{"))
                assertTrue("$path: $c needs an explicit toString()", b.contains("override fun toString()"))
            }
        }
    }

    @Test
    fun `the bearer header is set in StorytelApi and SpotifyApi only, and the Storytel client never follows the asset's redirect`() {
        for (f in sources("src/main")) {
            val text = code(f)
            for (token in listOf("Authorization", "Bearer")) {
                // design 26c §7.1: the Spotify access token rides only in SpotifyApi's header
                if (text.contains(token)) assertTrue("${f.path} names $token", f.name in setOf("StorytelApi.kt", "SpotifyApi.kt"))
            }
            assertFalse("${f.path}: positions live in Room, never a destructive migration", text.contains("fallbackToDestructiveMigration"))
        }
        val http = code(moduleFile("src/main/java/me/vibb/music/storytel/StorytelHttp.kt"))
        assertTrue(http.contains(".followRedirects(request.follow)"))
        assertTrue(http.contains(".followSslRedirects(request.follow)"))
        assertFalse("never a logging interceptor", http.contains("Interceptor"))
    }

    @Test
    fun `no log line in storytel or sync interpolates a secret`() {
        val secret = Regex("\\$\\{?[^\"]*?(password|email|jwt|bearer|token|location|url|pwd)", RegexOption.IGNORE_CASE)
        val files = sources("src/main/java/me/vibb/music/storytel") + sources("src/main/java/me/vibb/music/sync")
        assertTrue(files.size >= 5)
        for (f in files) {
            for (line in code(f).lines().filter { it.contains("Log.") || it.contains("println(") }) {
                assertFalse("${f.name}: $line", secret.containsMatchIn(line))
            }
        }
        assertFalse("the Storytel client logs nothing", sources("src/main/java/me/vibb/music/storytel").any { code(it).contains("Log.") })
    }

    @Test
    fun `the debug base is assigned only in src-debug and read only by its five readers (M2)`() {
        for (f in sources("src/main")) {
            // Storytel's switch and Spotify's (design 26c §9.3, the next test), each in its own endpoints file
            // (and the web player's own process, design 120: its copy from the main process's, the next test)
            if (code(f).contains("debugBase")) assertTrue(f.path, f.name in setOf("StorytelEndpoints.kt", "SpotifyEndpoints.kt", "SpotifyWebService.kt"))
        }
        val endpoints = code(moduleFile("src/main/java/me/vibb/music/storytel/StorytelEndpoints.kt"))
        assertTrue(endpoints.contains("var debugBase: String? = null"))
        assertEquals("one declaration and five reads", 6, Regex("\\bdebugBase\\b").findAll(endpoints).count())
        assertFalse("main never assigns it", Regex("debugBase\\s*=[^=]").containsMatchIn(endpoints.replace("var debugBase: String? = null", "")))
        // (a) the endpoints and (b) the LAN client for the API: the account; (c) a Storytel download's
        // public-only switch: the download; (d) the minted-URL check on the Sonos path (step 4b); (e) the fake's
        // session route for an unmanaged run: the account (design 58 §5.6).
        val readers = mapOf(
            "endpoints" to setOf("StorytelAccount.kt"),
            "apiOverLan" to setOf("StorytelAccount.kt"),
            "debugJwt" to setOf("StorytelAccount.kt"),
            // design 158 D20 (QA M1): the stream's CDN client is the download's
            "publicDownloads" to setOf("Downloads.kt", "ItemMediaSourceFactory.kt"),
            "privateMintAllowed" to setOf("SonosController.kt"),
        )
        for ((reader, allowed) in readers) {
            assertTrue("no reader $reader", endpoints.contains("fun $reader()"))
            val body = endpoints.substringAfter("fun $reader()").split(Regex("\\n    (private )?fun ")).first()
            assertTrue("$reader reads the switch", body.contains("debugBase"))
            for (f in sources("src/main/java")) {
                if (code(f).contains("StorytelEndpoints.$reader(")) assertTrue("${f.name} reads $reader", f.name in allowed)
            }
        }
        // every assignment of a debug base in src/debug, qualified or not (qa-26c-step5a-code L7): Storytel's in
        // DebugStorytel.kt, Spotify's in DebugSpotify.kt, nothing else
        val assignments = sources("src/debug").flatMap { f ->
            Regex("""([A-Za-z_.]*)\bdebugBase\s*=[^=]""").findAll(code(f)).map { f.name to it.groupValues[1] }.toList()
        }.sortedBy { it.first }
        assertEquals(
            "only the debug feed assigns them",
            listOf("DebugSpotify.kt" to "SpotifyEndpoints.", "DebugStorytel.kt" to "StorytelEndpoints."),
            assignments,
        )
    }

    /**
     * Spotify's debug switch (design 26c §9.3, QA M3: 26b M2's way again): one declaration in
     * SpotifyEndpoints.kt, never assigned outside src/debug (DebugSpotify.kt, step 5a), and exactly six
     * readers there, each taking the base only through the fake-homes parse. Who may call each reader:
     * the WebView host and the renderer are step 5a's files.
     */
    @Test
    fun `Spotify's debug base is assigned only in src-debug and read only by its six readers (26c M3)`() {
        val endpoints = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyEndpoints.kt"))
        assertTrue(endpoints.contains("var debugBase: String? = null"))
        assertEquals("one declaration and seven reads", 8, Regex("\\bdebugBase\\b").findAll(endpoints).count())
        assertFalse("main never assigns it", Regex("debugBase\\s*=[^=]").containsMatchIn(endpoints.replace("var debugBase: String? = null", "")))
        val readers = mapOf(
            "apiBase" to setOf("SpotifyRenderer.kt"),
            "apiOverLan" to setOf("SpotifyRenderer.kt"),
            "sdkUrl" to setOf("SpotifyWebHost.kt"),
            "webHosts" to setOf("WebPolicy.kt"),
            "webProxy" to setOf("WebPolicy.kt"),
            "debugTokens" to setOf("SpotifyRenderer.kt"),
            // design 120: the base handed to the web player's own process at each page's open
            "webBase" to setOf("SpotifyRenderer.kt"),
        )
        for ((reader, allowed) in readers) {
            assertTrue("no reader $reader", endpoints.contains("fun $reader("))
            val body = endpoints.substringAfter("fun $reader(").split(Regex("\\n    (private )?fun ")).first()
            assertTrue("$reader reads the switch through the fake-homes parse", body.contains("parse(debugBase)"))
            for (f in sources("src/main/java")) {
                if (code(f).contains("SpotifyEndpoints.$reader(") || code(f).contains("SpotifyEndpoints::$reader")) {
                    assertTrue("${f.name} reads $reader", f.name in allowed)
                }
            }
        }
        val assigning = sources("src/debug").filter { Regex("SpotifyEndpoints\\.debugBase\\s*=[^=]").containsMatchIn(code(it)) }.map { it.name }
        assertEquals("only the debug feed assigns it", listOf("DebugSpotify.kt"), assigning)
        // design 120 §4.2: the web player's own process has no debug feed - it takes the main process's base (the reader
        // above, through the fake-homes parse) at each page's open, once, and only in a debug build
        val inMain = sources("src/main/java").filter { Regex("debugBase\\s*=[^=]").containsMatchIn(code(it).replace("var debugBase: String? = null", "")) }
        assertEquals(listOf("SpotifyWebService.kt"), inMain.map { it.name })
        val web = code(inMain.single())
        assertEquals(listOf("if (BuildConfig.DEBUG) SpotifyEndpoints.debugBase = fakeBase"), web.lines().map { it.trim() }.filter { it.contains("debugBase =") })
        // read at every process start too, as Storytel's (DebugStartup)
        val startup = code(moduleFile("src/debug/java/me/vibb/music/debugfeed/DebugStorytel.kt")).substringAfter("class DebugStartup")
        assertTrue(startup.contains("DebugSpotify.applyBase(it)"))
        assertTrue(code(moduleFile("src/debug/java/me/vibb/music/debugfeed/DebugFeedReceiver.kt")).contains("DebugSpotify.applyBase(context)"))
    }

    /** Design 26c §7.1: the Spotify token's holders print it redacted, and the Spotify code logs nothing (the debug log is step 5a's, fixed words only). */
    @Test
    fun `every type holding a Spotify token prints it redacted, and spotify-slash logs nothing`() {
        val holders = mapOf(
            "src/main/java/me/vibb/music/spotify/SpotifyHttp.kt" to listOf("class SpotifyRequest(", "class SpotifyResponse("),
            "src/main/java/me/vibb/music/bridge/SpotifyBridgeToken.kt" to listOf("data class Ok("),
        )
        for ((path, classes) in holders) {
            val text = code(moduleFile(path))
            for (c in classes) {
                val b = body(text, Regex(Regex.escape(c) + "[^)]*\\)\\s*(:[^{\\n]*)?\\{"))
                assertTrue("$path: $c needs an explicit toString()", b.contains("override fun toString()"))
            }
        }
        val spotify = sources("src/main/java/me/vibb/music/spotify")
        assertTrue(spotify.size >= 9)
        for (f in spotify) {
            assertFalse("${f.name} logs", code(f).contains("Log.") || code(f).contains("println("))
            assertFalse("${f.name}: a data class would print its token", code(f).contains("data class SpotifyRequest") || code(f).contains("data class TokenCache"))
        }
        val http = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyHttp.kt"))
        assertTrue("a Web API call never follows a redirect", http.contains(".followRedirects(false)") && http.contains(".followSslRedirects(false)"))
        assertFalse("never a logging interceptor", http.contains("Interceptor"))
    }

    /**
     * Design 26c step 5b (§7.1, qa-26c-step5a-code L8): the web player is made only by the service, with a log that is
     * a debug build's only - or, since 2026-11-01, the parent's diagnostic log's while it runs (`spotifyDiagLogOn`) - and
     * writes the renderer's fixed words as they are; the outcome file is the store's alone and holds a word. (The
     * tile's and the player's "Spotify" went in step 8: see the next test.) Since 2026-11-26 a few rare lines are always
     * on (`spotifyNote`): the renderer hands over a `SpotifyNote` of numbers and yes/no, never a string.
     */
    @Test
    fun `5b - the web player's log is debug-only or the diagnostic log's, it is made by the service alone, and the outcome file holds a word`() {
        val made = sources("src/main/java").filter { code(it).contains("SpotifyRenderer.create(") }.map { it.name }
        assertEquals(listOf("PlaybackService.kt"), made)
        val service = code(moduleFile("src/main/java/me/vibb/music/playback/PlaybackService.kt"))
        val logs = service.lines().filter { it.contains("Log.") }
        assertEquals(
            listOf(
                "Log.i(TAG, \"No foreground hold: a start from the background not allowed\")",
                "Log.w(TAG, \"No foreground hold: \${e.javaClass.simpleName}\")",
                "if (spotifyDiagLogOn(BuildConfig.DEBUG, PlayerHub.spotifyDiagUntilS, System.currentTimeMillis())) Log.d(SPOTIFY_LOG_TAG, message)",
                // 2026-11-26: the always-on lines, built from a note's numbers and yes/no only - never a string of the renderer's
                "Log.i(SPOTIFY_LOG_TAG, spotifyNoteLine(note, importance, serviceForeground = foregroundServiceType != 0))",
            ),
            logs.map { it.trim() },
        )
        assertTrue(service.contains("log = ::spotifyLog,"))
        assertTrue(service.contains("note = ::spotifyNote,"))
        // the outcome's file: written by the store only, read by the report through the store's name
        val files = sources("src/main/java").filter { code(it).contains("spotify_state.json") }.map { it.name }
        assertEquals(listOf("Store.kt"), files)
        val store = code(moduleFile("src/main/java/me/vibb/music/data/Store.kt"))
        assertTrue(store.contains("val next = SpotifyOutcome.next(spotifyOutcome(), word, nowMs) ?: return"))
        assertTrue("tmp + rename", store.contains("writeAtomic(spotifyStateFile, next.encode().toByteArray())"))
        val logic = code(moduleFile("src/main/java/me/vibb/music/logic/Spotify.kt"))
        assertTrue("the file is the word and its time", logic.contains("put(\"outcome\", outcome)\n        put(\"at\", atMs)\n    }.toString()"))
    }

    /**
     * Design 26c step 8 (the user's decision, 2026-10-14): the kid's app shows no trace of Spotify - a Spotify entry is
     * a tile like NRK, RSS, Storytel or own files. No string in either language says "Spotify" (the names of the
     * strings may: they are code), no screen spells it, and the kind is the content's: "Musikk" or "Podkast".
     * One exception since 2026-12-10 (the owner; Spotify's attribution, design 26c §7.3): Spotify's icon before a
     * Spotify item's title in the player, its description "Spotify" for TalkBack only - the next test.
     */
    @Test
    fun `step 8 - no kid-facing string or screen names Spotify`() {
        for (path in listOf("src/main/res/values/strings.xml", "src/main/res/values-nb/strings.xml")) {
            val values = strings(path)
            for ((name, text) in values) {
                if (name == "player_spotify_icon" && text == "Spotify") continue
                assertFalse("$path: $name = $text", text.contains("spotify", ignoreCase = true))
            }
            assertFalse("$path: no kind_spotify", "kind_spotify" in values)
        }
        assertEquals("Musikk", strings("src/main/res/values-nb/strings.xml")["kind_music"])
        assertEquals("Music", strings("src/main/res/values/strings.xml")["kind_music"])
        for (file in sources("src/main/java").filter { it.path.contains("/ui/") }) {
            val text = code(file)
            assertFalse("${file.name}: no kind_spotify", text.contains("kind_spotify"))
            // no string literal on a screen names it (identifiers like isSpotify are code, not words)
            assertFalse("${file.name}: no \"Spotify\" literal", Regex("\"[^\"\n]*Spotify[^\"\n]*\"").containsMatchIn(text))
        }
        // qa-26c-step8-code L1: the notification, the lock screen and Home's card are built outside ui/ - the session's
        // metadata and setNowPlaying in playback/, the bridge's now-playing in bridge/, Nytt's notification in sync/.
        // No literal there names Spotify (any case) but these three, which never reach a screen.
        val allowed = setOf(
            "PlaybackService.kt" to "\"VibbSpotify\"", // SPOTIFY_LOG_TAG, the web player's log tag
            "PlaybackService.kt" to "\"playing on Spotify\"", // the resumption future's exception, Media3's only
            "BridgeConfig.kt" to "\"spotify_diag_until\"", // the managed config's key of the diagnostic log (2026-11-01)
        )
        val literal = Regex("\"[^\"\n]*\"")
        for (dir in listOf("playback", "bridge", "sync")) {
            for (file in sources("src/main/java/me/vibb/music/$dir")) {
                for (m in literal.findAll(code(file))) {
                    if (!m.value.contains("spotify", ignoreCase = true)) continue
                    assertTrue("$dir/${file.name}: ${m.value} reaches no screen?", (file.name to m.value) in allowed)
                }
            }
        }
        // ...and the three sites that put text there take only the entry's name and the item's (or live track's) title
        val service = code(moduleFile("src/main/java/me/vibb/music/playback/PlaybackService.kt"))
        val meta = service.substringAfter("val meta = MediaMetadata.Builder()").substringBefore(".setIsPlayable(true)")
        assertEquals(
            "the session's text: the title, the entry as artist and album",
            listOf(".setTitle(item.title)", ".setArtist(a.entry.name)", ".setAlbumTitle(a.entry.name)"),
            meta.lines().map { it.trim() }.filter { it.isNotEmpty() },
        )
        val now = service.substringAfter("private fun reportNowPlaying(").substringBefore("LiveBridge.setNowPlaying(\n            Bundle()")
        val bundle = service.substringAfter("LiveBridge.setNowPlaying(\n            Bundle().apply {").substringBefore("\n            },")
        assertTrue(now.isNotEmpty())
        assertEquals(
            "Home's card and the lock's tile: the entry's name and the title",
            // design 50 §1.1's `controls` is a fixed word ("skip"/"music"), never shown as text
            listOf("putString(NowPlayingKeys.ENTRY, a.entry.name)", "putString(NowPlayingKeys.ITEM, title)", "putString(NowPlayingKeys.CONTROLS, nowPlayingControls(a.entry))"),
            bundle.lines().map { it.trim() }.filter { it.startsWith("putString(") },
        )
        val renderer = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyRenderer.kt"))
        assertTrue(
            "a context's live title is the only text the web player puts in the session",
            renderer.contains("private fun titled(item: MediaItem, title: String): MediaItem =\n        item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setTitle(title).build()).build()"),
        )
        // titled's text is always the live title: showTitle's, the stored live track's, or the kept liveTitle
        assertEquals(
            listOf("titled(mi, t)", "titled(item, live)", "titled(mi, title)"),
            Regex("""titled\([^)]*\)""").findAll(renderer).map { it.value }.filter { !it.startsWith("titled(item:") }.toList(),
        )
        assertTrue(renderer.contains("liveTitle?.let { t -> mediaItems = items.mapIndexed { i, mi -> if (i == 0) titled(mi, t) else mi } }"))
        assertTrue(renderer.contains("val live = liveTitle?.takeIf { contextUri != null }"))
        assertEquals(
            "liveTitle: the stored live track's title, the SDK's track title (else the entry's name), or none",
            listOf("liveTitle = stored?.title", "liveTitle = null", "liveTitle = t"),
            Regex("""liveTitle = [^\n]*""").findAll(renderer).map { it.value.trim() }.toList(),
        )
        assertEquals("showTitle: the SDK's track title, else the entry's name", listOf("showTitle(t)"), Regex("""showTitle\([^)]*\)""").findAll(renderer).map { it.value }.filter { it != "showTitle(title: String)" }.toList())
        assertTrue(renderer.contains("val t = title ?: contextName ?: return"))
        assertTrue(renderer.contains("contextName = a?.entry?.name?.takeIf { contextUri != null }"))
        // the live title the service reports is that session title, else the item's
        assertTrue(service.contains("val title = live ?: item?.title"))
    }

    /**
     * The one exception to step 8 (the owner, 2026-12-10; design 26c §7.3): Spotify's icon, only in the player before
     * the title, only for a Spotify item ([showsSpotifyIcon]), not a button. Its drawable and its description are
     * named in PlayerTitle alone - no tile, hint, list, bar or notification shows it.
     */
    @Test
    fun `Spotify's icon is the player title's alone`() {
        for (res in listOf("R.drawable.player_spotify_icon", "R.string.player_spotify_icon")) {
            val users = sources("src/main/java").filter { code(it).contains(res) }
            assertEquals(res, listOf("PlayerScreen.kt"), users.map { it.name })
            assertEquals(res, 1, Regex(Regex.escape(res)).findAll(code(users.single())).count())
        }
        val title = code(moduleFile("src/main/java/me/vibb/music/ui/PlayerScreen.kt")).substringAfter("private fun PlayerTitle(").substringBefore("\n}\n")
        assertTrue(title.contains("if (spotify) {"))
        assertFalse("not a button", title.contains("button(") || title.contains("clickable"))
        assertTrue(code(moduleFile("src/main/java/me/vibb/music/ui/PlayerScreen.kt")).contains("PlayerTitle(if (item == now.item) now.itemTitle else item.title, showsSpotifyIcon(now, item))"))
        assertTrue(code(moduleFile("src/main/java/me/vibb/music/ui/UiModel.kt")).contains("fun showsSpotifyIcon(now: NowView, item: PlayItem): Boolean = isSpotify(now.entryOf(item))"))
        val icon = moduleFile("src/main/res/drawable/player_spotify_icon.xml").readText()
        assertTrue("the white icon (the Branding Guidelines: white on a dark ground)", icon.contains("android:fillColor=\"#FFFFFFFF\""))
        assertTrue("21 dp, never smaller", icon.contains("android:width=\"21dp\"") && icon.contains("android:height=\"21dp\""))
        assertEquals(21, PLAYER_SPOTIFY_ICON_DP)
        assertTrue("the clear space is half the icon's height", PLAYER_SPOTIFY_CLEAR_DP * 2 >= PLAYER_SPOTIFY_ICON_DP)
    }

    /**
     * Design 120 option B (revision 2): the web player in its own process - the service in `:web`, not exported, the only
     * component there; `MusicApp` does nothing more in that process and makes the main process WebView-free; the renderer's
     * host is the remote one; the private AIDL stays out of the launcher bridge's folder.
     */
    @Test
    fun `design 120 - the web player's own process`() {
        val manifest = code(moduleFile("src/main/AndroidManifest.xml"))
        val service = manifest.substringAfter("android:name=\".spotify.SpotifyWebService\"").substringBefore("/>")
        assertTrue(service.contains("android:exported=\"false\""))
        assertTrue(service.contains("android:process=\":web\""))
        assertEquals("nothing else in :web", 1, Regex("android:process=").findAll(manifest).count())
        val app = code(moduleFile("src/main/java/me/vibb/music/MusicApp.kt")).substringAfter("override fun onCreate() {").substringBefore("\n    }\n")
        val early = "if (Application.getProcessName().endsWith(SpotifyWebService.PROCESS_SUFFIX)) return\n        SpotifyWebHost.disableInThisProcess()\n"
        assertTrue("first thing: the early return in :web, then no WebView in the main process", app.trimStart().removePrefix("super.onCreate()").trimStart().startsWith(early))
        val web = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyWebService.kt"))
        assertTrue(web.contains("const val PROCESS_SUFFIX = \":web\""))
        assertTrue("its importance and capabilities follow the playback service's (QA M2)", web.contains("Context.BIND_AUTO_CREATE or Context.BIND_INCLUDE_CAPABILITIES"))
        assertTrue("the process ends itself only after onDestroy (QA H1 3)", web.contains("if (disconnected && destroyed) Process.killProcess(Process.myPid())"))
        val renderer = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyRenderer.kt"))
        assertTrue(renderer.contains("val host = RemoteSpotifyHost(AndroidWebConnector(app), ports::after, { SpotifyEndpoints.webBase() }, log)"))
        assertFalse("the main process makes no web host", renderer.contains("SpotifyWebHost(app"))
        assertTrue(moduleFile("src/main/aidl/me/vibb/music/spotify/web/ISpotifyWeb.aidl").isFile)
        assertFalse("never in the launcher bridge's folder", me.vibb.music.Fixtures.contractFile("shipped/bridge-aidl/me/vibb/bridge").list().orEmpty().any { it.startsWith("ISpotifyWeb") })
    }

    /** qa-26c-step5b-code M2: the WebView's console never reaches logcat; L2: the debug switch never meets a real token. */
    @Test
    fun `5b fix round - the page's console is handled and never logged, and the debug switch sends fake tokens only`() {
        val host = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyWebHost.kt"))
        val console = host.substringAfter("override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {").substringBefore("\n        }\n")
        assertTrue("handled, always", console.trimEnd().endsWith("return true"))
        assertEquals("one return, true", 1, Regex("""\breturn\b""").findAll(console).count())
        assertFalse("never the message", console.contains(".message()"))
        assertTrue("a debug build only", console.contains("if (BuildConfig.DEBUG) log(\"spotify: console "))
        assertTrue("the level and the source's host only", console.contains("consoleMessage.messageLevel()") && console.contains("consoleMessage.sourceId()?.toHttpUrlOrNull()?.host"))
        assertEquals("the one console override", 1, Regex("""onConsoleMessage\(""").findAll(host).count())
        val renderer = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyRenderer.kt"))
        val create = renderer.substringAfter("fun create(").substringBefore("\n        }\n")
        assertTrue(create.contains("debugSwitchToken(t).also { if (it !== t) log(\"spotify: a real token with the debug switch - not sent\") }"))
        assertTrue("the bridge's token as it is only without the switch", create.contains("if (fakeTokens == null) {\n                        t\n"))
    }

    /**
     * Design 26c §9.4, step 6 (qa-26c-step5b-code, "the state-recording gap"): the state recorder is a port that is a no-op in
     * the main source set - its one hook null, assigned in src/debug's DebugSpotify.kt alone, switched by config.json's
     * `record_spotify_states` - and no state's JSON ever reaches a log line (§7.1), the recorder's file being src/debug's.
     */
    @Test
    fun `step 6 - the state recorder is a no-op in main, written only by src-debug, and no state JSON reaches a log`() {
        val hook = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyRecording.kt"))
        assertTrue(hook.contains("var recorder: SpotifyRecorder? = null"))
        assertFalse("the hook writes nothing itself", hook.contains("File") || hook.contains("write") || hook.contains("Log."))
        // main never assigns the hook; src/debug's DebugSpotify.kt does, and nothing else
        for (f in sources("src/main/java")) {
            assertFalse("${f.name} assigns the recorder", Regex("""recorder\s*=[^=]""").containsMatchIn(code(f).replace("var recorder: SpotifyRecorder? = null", "")))
            assertFalse("${f.name}: the recorder's file is src/debug's", code(f).contains("sdk_states") || code(f).contains("record_spotify_states"))
        }
        val assigning = sources("src/debug").filter { Regex("""SpotifyRecording\.recorder\s*=[^=]""").containsMatchIn(code(it)) }.map { it.name }
        assertEquals(listOf("DebugSpotify.kt"), assigning)
        val debug = code(moduleFile("src/debug/java/me/vibb/music/debugfeed/DebugSpotify.kt"))
        assertTrue(debug.contains("config?.get(\"record_spotify_states\")?.jsonPrimitive?.booleanOrNull"))
        assertTrue("debug-feed/sdk_states/<start>.jsonl", debug.contains("File(File(dir, \"sdk_states\"), \"\${stamp()}.jsonl\")"))
        assertTrue(debug.contains("append(\"{\\\"t\\\":\$atMs,\\\"state\\\":\$compact}\")"))
        // L3 (qa-26c-step6-code): a cap per file, and one daemon writer thread for the process, never one per switch-on
        assertTrue(debug.contains("const val MAX_FILE_BYTES = 32L * 1024 * 1024"))
        assertTrue(debug.contains("if (written + bytes.size > MAX_FILE_BYTES) {"))
        assertEquals("one executor", 1, Regex("""Executors\.new""").findAll(debug).count())
        assertTrue(debug.contains("Executors.newSingleThreadExecutor { r -> Thread(r, \"spotify-state-recorder\").apply { isDaemon = true } }"))
        assertFalse("not per file", debug.substringAfter("private class StateFile").contains("Executors."))
        val logLines = debug.lines().filter { it.contains("Log.") }
        assertTrue("the recorder never logs a state: $logLines", logLines.none { it.contains("json") || it.contains("compact") || it.contains("line") })
        // read at every process start and at the receiver, as the debug base
        assertTrue(code(moduleFile("src/debug/java/me/vibb/music/debugfeed/DebugStorytel.kt")).substringAfter("class DebugStartup").contains("DebugSpotify.applyRecorder(it)"))
        assertTrue(code(moduleFile("src/debug/java/me/vibb/music/debugfeed/DebugFeedReceiver.kt")).contains("DebugSpotify.applyRecorder(context)"))
        // the port in main: the hook or nothing
        val renderer = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyRenderer.kt"))
        assertTrue(renderer.contains("override fun recordState(json: String) {\n        SpotifyRecording.recorder?.state(now(), json)\n    }"))
        assertTrue(renderer.contains("override fun record(event: String) {\n        SpotifyRecording.recorder?.event(now(), event)\n    }"))
        assertTrue("the posted state's JSON goes to the recorder only", renderer.contains("is HostEvent.State -> e.json?.let { ports.recordState(it) }"))
        assertEquals("one recordState call", 1, Regex("""ports\.recordState\(""").findAll(renderer).count())
        assertTrue("the SDK's error by its kind only", renderer.contains("is HostEvent.Error -> ports.record(\"error \${e.kind}\")"))
        // no state JSON in any log line of the web player: the host passes it on untouched, the renderer logs fixed words
        val host = code(moduleFile("src/main/java/me/vibb/music/spotify/SpotifyWebHost.kt"))
        val bridge = host.substringAfter("fun state(json: String?) {").substringBefore("\n        }\n")
        assertFalse(bridge.contains("log("))
        assertTrue(bridge.contains("post(gen, HostEvent.State(snapshot, json))"))
        assertTrue("the event's text leaves the JSON out", host.contains("override fun toString(): String = \"State(\$snapshot)\""))
        for (f in sources("src/main/java/me/vibb/music/spotify") + moduleFile("src/main/java/me/vibb/music/playback/PlaybackService.kt")) {
            for (line in code(f).lines().filter { Regex("""\blog\(|Log\.""").containsMatchIn(it) }) {
                assertFalse("${f.name}: $line", Regex("""\bjson\b|\.json\b""").containsMatchIn(line))
            }
        }
    }

    @Test
    fun `a Storytel download never follows a redirect, so no token reaches the cache index`() {
        val downloads = code(moduleFile("src/main/java/me/vibb/music/sync/Downloads.kt"))
        assertTrue(downloads.contains("MediaCache.storytelDownloadFactory("))
        val cache = code(moduleFile("src/main/java/me/vibb/music/media/MediaCache.kt"))
        assertTrue(cache.contains("storytelFactory(get(context), http(context, publicOnly, followRedirects = false), keys, bookKeys)"))
        assertTrue(cache.contains(".followRedirects(false).followSslRedirects(false)"))
        // (S-L4: a public entry's redirecting client asks https first; the no-redirect one never does)
        assertTrue(cache.contains("!followRedirects -> noRedirectClients.getValue(publicOnly)\n            publicOnly -> enclosureClient"))
        assertTrue(cache.contains("OkHttpDataSource.Factory(client)"))
    }

    @Test
    fun `117 - the Keystore lives in BookKeys alone, containsAlias nowhere, the key holders print redacted and no log names a key`() {
        for (f in sources("src/main")) {
            val text = code(f)
            for (token in listOf("AndroidKeyStore", "KeyGenParameterSpec")) {
                if (text.contains(token)) assertEquals("${f.path} names $token", "BookKeys.kt", f.name)
            }
        }
        for (f in sources("src/main") + sources("src/debug")) assertFalse("${f.path}: containsAlias reads any error as missing (§2.2)", code(f).contains("containsAlias"))
        val seal = code(moduleFile("src/main/java/me/vibb/music/logic/Seal.kt"))
        for (holder in listOf("class SealRecord(", "class BookKey(")) {
            assertTrue("$holder needs an explicit toString()", body(seal, Regex(Regex.escape(holder) + "[^)]*\\)\\s*\\{")).contains("override fun toString()"))
        }
        val secret = Regex("\\$\\{?[^\"]*?(record|wrapped|nonce|raw|bookKey|kek|alias|canary|spec)", RegexOption.IGNORE_CASE)
        val files = listOf("media/BookKeys.kt", "media/SealStreams.kt", "logic/Seal.kt", "sync/CacheThrough.kt", "sync/Sync.kt")
            .map { moduleFile("src/main/java/me/vibb/music/$it") }
        for (f in files) {
            for (line in code(f).lines().filter { it.contains("Log.") || it.contains("log(") }) {
                assertFalse("${f.name}: $line", secret.containsMatchIn(line))
            }
        }
    }

    @Test
    fun `117 - Storytel reaches only the sealed factories, and every plain factory with an upstream passes an explicit sink`() {
        val media = code(moduleFile("src/main/java/me/vibb/music/media/MediaCache.kt"))
        // each CacheDataSource.Factory built in media/: with an upstream it names its sink factory
        for (f in sources("src/main/java/me/vibb/music/media")) {
            val text = code(f)
            var at = text.indexOf("CacheDataSource.Factory()")
            while (at >= 0) {
                val chain = text.substring(at, text.indexOf("\n\n", at).takeIf { it > 0 } ?: text.length)
                val noUpstream = chain.contains(".setUpstreamDataSourceFactory(null)")
                assertTrue("${f.name}: a factory with an upstream and no explicit sink\n$chain", noUpstream || chain.contains(".setCacheWriteDataSinkFactory"))
                at = text.indexOf("CacheDataSource.Factory()", at + 1)
            }
        }
        assertTrue(media.contains(".setCacheReadDataSourceFactory { SealDataSource(FileDataSource(), bookKeys) }"))
        assertTrue(media.contains("SealDataSink(CacheDataSink(cache, CacheDataSink.DEFAULT_FRAGMENT_SIZE), bookKeys)"))
        assertTrue("the ThroughSink refuses a Storytel book", media.substringAfter("class ThroughSink").contains("refusePlainBook(dataSpec)"))
        val items = code(moduleFile("src/main/java/me/vibb/music/media/ItemMediaSourceFactory.kt"))
        assertTrue(items.contains("ItemRoute.STORYTEL -> {") && items.contains("MediaCache.storytelStreamFactory(app, StorytelEndpoints.publicDownloads(),"))
        assertTrue(items.contains("through ?: NoWriteSink.Factory"))
        // design 158 D19: the player's Storytel stream writes nothing - no sink, so never a second writer of a sealed book
        val stream = media.substringAfter("internal fun storytelStreamFactory(").substringBefore("\n\n")
        assertTrue(stream.contains(".setCacheWriteDataSinkFactory(null)") && stream.contains("FLAG_IGNORE_CACHE_ON_ERROR"))
        assertFalse("no Authorization reaches the CDN", code(moduleFile("src/main/java/me/vibb/music/media/StorytelStreamSource.kt")).contains("Authorization"))
        // Source.STORYTEL in the download path goes to the sealed factory only
        val downloads = code(moduleFile("src/main/java/me/vibb/music/sync/Downloads.kt"))
        assertEquals(1, Regex("MediaCache\\.downloadFactory\\(").findAll(downloads).count())
        assertTrue(downloads.indexOf("if (storytel) {") < downloads.indexOf("MediaCache.storytelDownloadFactory(") &&
            downloads.indexOf("MediaCache.storytelDownloadFactory(") < downloads.indexOf("MediaCache.downloadFactory("))
    }

    @Test
    fun `117 - the key-deleting debug receiver exists only in src-debug, guarded by DUMP`() {
        for (f in sources("src/main")) assertFalse("${f.path} names DebugSealReceiver", f.readText().contains("DebugSealReceiver"))
        val debug = code(moduleFile("src/debug/AndroidManifest.xml"))
        val receiver = debug.substringAfter("android:name=\"me.vibb.music.debugfeed.DebugSealReceiver\"").substringBefore("/>")
        assertTrue(receiver, receiver.contains("android:permission=\"android.permission.DUMP\""))
        assertTrue(moduleFile("src/debug/java/me/vibb/music/debugfeed/DebugSeal.kt").isFile)
    }

    @Test
    fun `the debug start-up provider is not exported and runs before WorkManager`() {
        val manifest = code(moduleFile("src/debug/AndroidManifest.xml"))
        assertTrue(manifest.contains("android:name=\"me.vibb.music.debugfeed.DebugStartup\""))
        val provider = manifest.substringAfter("DebugStartup").substringBefore("/>")
        assertTrue("the start-up provider is not exported", provider.contains("android:exported=\"false\""))
        assertTrue("created before WorkManager's provider (L2)", provider.contains("android:initOrder=\"1000\""))
    }

    /**
     * The media session's artwork (2026-11-01, PLAN "The media session's artwork is a `file://` path"): SystemUI reads
     * the session's artwork URI with its own identity and can't open our private cache, so the session gets a
     * `content://` URI of the non-exported FileProvider, which serves only cache/art/ and is read-granted to SystemUI;
     * every `setArtworkUri` takes [artUri]'s URI, and that is always [sessionArtUri]'s. The launcher's snapshot still
     * reads the small copy's file ([artFile]).
     */
    @Test
    fun `the session's artwork is a content URI SystemUI is granted - never a file path`() {
        val manifest = code(moduleFile("src/main/AndroidManifest.xml"))
        val provider = manifest.substringAfter("<provider").substringBefore("</provider>")
        assertTrue(provider.contains("android:name=\"androidx.core.content.FileProvider\""))
        assertTrue(provider.contains("android:authorities=\"\${applicationId}.art\""))
        assertTrue("never exported", provider.contains("android:exported=\"false\""))
        assertTrue("read by a grant", provider.contains("android:grantUriPermissions=\"true\""))
        assertTrue(provider.contains("android:resource=\"@xml/art_paths\""))
        assertEquals("one provider in the main manifest", 1, Regex("<provider").findAll(manifest).count())
        val paths = moduleFile("src/main/res/xml/art_paths.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        val entries = Regex("<([a-z-]+-path) name=\"([a-z]+)\" path=\"([^\"]*)\"").findAll(paths).map { it.groupValues.drop(1) }.toList()
        assertEquals("only the small copies: Store.smallArtDir", listOf(listOf("cache-path", "art", "art/")), entries)
        assertTrue(code(moduleFile("src/main/java/me/vibb/music/data/Store.kt")).contains("val smallArtDir = File(app.cacheDir, \"art\")"))
        assertEquals("me.vibb.music.art", me.vibb.music.logic.sessionArtAuthority("me.vibb.music"))
        assertEquals(listOf("com.android.systemui"), me.vibb.music.logic.SESSION_ART_READERS)
        val service = code(moduleFile("src/main/java/me/vibb/music/playback/PlaybackService.kt"))
        assertEquals(
            "every artwork the session gets is artUri's",
            listOf("artUri(a, item)?.let { meta.setArtworkUri(it) }", "renderer.replaceItem(index, old.buildUpon().setMediaMetadata(old.mediaMetadata.buildUpon().setArtworkUri(uri).build()).build())"),
            service.lines().filter { it.contains("setArtworkUri(") }.map { it.trim() },
        )
        assertTrue(service.contains("val uri = artUri(a, item)"))
        assertTrue(service.contains("private fun artUri(a: Active, item: PlayItem): Uri? = artFile(a, item)?.takeIf { it.isFile }?.let(::sessionArtUri)"))
        val grant = service.substringAfter("private fun sessionArtUri(file: File): Uri {").substringBefore("\n    }\n")
        assertTrue(grant.contains("FileProvider.getUriForFile(this, sessionArtAuthority(packageName), file)"))
        assertTrue("no worse than before when the provider can't name it", grant.contains("?: return Uri.fromFile(file)"))
        assertTrue(grant.contains("grantUriPermission(reader, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)"))
        assertFalse("read only", grant.contains("WRITE"))
        assertFalse("no picture bytes on the queue's metadata", service.contains("setArtworkData("))
    }

    /**
     * qa-30-s3b-code H2: an app targeting API 28+ refuses every cleartext request without a config of its own -
     * Sonos SOAP (http://<ip>:1400), http enclosures, `lan` feeds and the emulator's fakes. Cleartext is allowed
     * for every host (a speaker's LAN address can't be named in advance); the app's own address rules decide
     * what may be fetched. The system's CAs only, one config for every build type.
     */
    @Test
    fun `cleartext is allowed for Sonos, http enclosures, lan feeds and the fakes - the system CAs only`() {
        val manifest = moduleFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertFalse("one place decides it", manifest.contains("usesCleartextTraffic"))
        val config = moduleFile("src/main/res/xml/network_security_config.xml").readText()
            .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        assertTrue(config.contains("<base-config cleartextTrafficPermitted=\"true\""))
        assertEquals("system trust anchors only", listOf("system"), Regex("<certificates src=\"(\\w+)\"").findAll(config).map { it.groupValues[1] }.toList())
        for (narrower in listOf("domain-config", "debug-overrides", "pin-set")) assertFalse(narrower, config.contains(narrower))
        val others = moduleFile("src").walk().filter { it.isFile && it.name == "network_security_config.xml" }.map { it.path }.toList()
        assertEquals(others.toString(), 1, others.size)
        for (variant in listOf("src/debug/AndroidManifest.xml")) assertFalse(moduleFile(variant).readText().contains("networkSecurityConfig"))
    }

    /**
     * Design 53 §2.2's one exception to "the system CAs only": the speaker's certificate, checked against the pinned
     * Sonos root alone and its udn against our uid (53-c), only on the event socket's own client, for the one gated ip
     * literal - nowhere else, and no trust-all anywhere.
     */
    @Test
    fun `d53 - the speaker's trust lives in SonosSocket only, its client is the socket's, and no wss URL is written down`() {
        val main = sources("src/main/java") + sources("src/debug/java")
        val trust = Regex(
            "X509TrustManager|TrustManagerFactory|TrustManager\\b|checkServerTrusted|hostnameVerifier|HostnameVerifier|" +
                "sslSocketFactory|SSLContext|setCertificateEntry|CertificateFactory|CertPath|TrustAnchor",
        )
        val holders = main.filter { trust.containsMatchIn(code(it)) }.map { it.name }
        assertEquals(listOf("SonosSocket.kt"), holders)
        for (f in main) assertFalse("${f.name}: no trust-all", Regex("TrustAll|ALLOW_ALL|InsecureTrust").containsMatchIn(f.readText()))
        val trustCode = code(moduleFile("src/main/java/me/vibb/music/sonos/SonosSocket.kt"))
        // one anchor store: a KeyStore holding the pinned root alone, the factory initialised with it (never null: the system CAs)
        assertEquals(listOf("setCertificateEntry(\"pinned-root\", root)"), Regex("setCertificateEntry\\([^)]*\\)").findAll(trustCode).map { it.value }.toList())
        assertEquals(
            listOf("init(store)"),
            Regex("TrustManagerFactory\\.getInstance\\([^\\n]*\\.apply \\{ (init\\([^)]*\\)) \\}").findAll(trustCode).map { it.groupValues[1] }.toList(),
        )
        assertEquals("one factory", 1, Regex("TrustManagerFactory\\.getInstance\\(").findAll(trustCode).count())
        assertEquals("one SSLContext, over the SpeakerTrust", listOf("init(null, arrayOf(trust), SecureRandom())"), Regex("init\\(null[^\\n]*\\)\\)").findAll(trustCode).map { it.value }.toList())
        val check = trustCode.substringAfter("override fun checkServerTrusted(").substringBefore("override fun getAcceptedIssuers")
        assertTrue("every chain goes through the root and the udn", check.contains("speakerCertRefusal(chain, authType, uid, roots)"))
        assertTrue("a refusal throws", check.contains("throw SpeakerCertificateException(refusal)"))
        assertTrue(trustCode.contains("val trust = SpeakerTrust(uid, roots, log, certLog)"))
        assertTrue("the production anchors: the pinned root's", trustCode.contains("roots: X509TrustManager = sonosTrust(),"))
        assertTrue(trustCode.contains("private val SONOS_TRUST: X509TrustManager by lazy { rootOnlyTrust(SONOS_ROOT) }"))
        assertEquals("one place the root comes from", 1, Regex("pemCertificate\\(SONOS_ROOT_PEM\\)").findAll(trustCode).count())
        // qa-53c-code 6: a plain X509TrustManager calling the 2-argument checkServerTrusted - Conscrypt then hands the
        // network security config's trust manager no host: no per-host policy and no Certificate Transparency, which a
        // private-CA leaf without SCTs would fail on targetSdk 36. An X509ExtendedTrustManager would bring both in.
        assertTrue(trustCode.contains("private class SpeakerTrust(") && trustCode.substringAfter("private class SpeakerTrust(").substringBefore("{").trim().endsWith(") : X509TrustManager"))
        assertFalse(trustCode.contains("X509ExtendedTrustManager"))
        assertEquals(
            "the one check on the anchors: two arguments",
            listOf("roots.checkServerTrusted(chain, authType"),
            Regex("roots\\.check\\w*\\(\\w+, \\w+").findAll(trustCode).map { it.value }.toList(),
        )
        val clients = main.filter { "speakerSocketClient(" in code(it) }.map { it.name }.sorted()
        assertEquals("built in SonosSocket.kt, asked for by SonosHome only", listOf("SonosHome.kt", "SonosSocket.kt"), clients)
        // qa-53c-code 11 (M10): two Strings - named, so a swap can't compile silently into "every speaker refused"
        val home = code(moduleFile("src/main/java/me/vibb/music/sonos/SonosHome.kt"))
        assertTrue(home.contains("fun socketClient(ip: String, uid: String): OkHttpClient ="))
        assertTrue(home.contains("speakerSocketClient(client(), ip = ip, uid = uid, log = ::log, certLog = if (BuildConfig.DEBUG) ::log else null)"))
        assertTrue(code(moduleFile("src/main/java/me/vibb/music/sonos/SonosRenderer.kt")).contains("clientFor = { ip, uid -> home.socketClient(ip, uid) },"))
        assertEquals("used by the renderer's socket only", listOf("SonosRenderer.kt"), main.filter { "socketClient(" in code(it) && it.name != "SonosHome.kt" && it.name != "SonosSocket.kt" }.map { it.name })
        assertTrue("no wss:// literal: every URL is built from the cached ip", main.none { "wss://" in code(it) })
        val socket = code(moduleFile("src/main/java/me/vibb/music/sonos/SonosSocket.kt"))
        assertTrue("the gate before the dial", socket.indexOf("socketGate(url, ip)") in 0 until socket.indexOf("newWebSocket("))
        assertTrue(socket.contains(".hostnameVerifier { name, _ -> host != null && name == host }"))
    }

    /** Design 54 §2.2, §2.14: SoCo's ShareLink template lives in one file; no share-link holder prints a Spotify id. */
    @Test
    fun `d54 - x-rincon-cpcontainer only in ShareLink, and the share link's holders print no id`() {
        val main = sources("src/main/java") + sources("src/debug/java")
        assertEquals(listOf("ShareLink.kt"), main.filter { "x-rincon-cpcontainer" in code(it) }.map { it.name })
        val body = code(moduleFile("src/main/java/me/vibb/music/sonos/PlayBody.kt"))
        assertTrue("a share body prints counts", body.contains("listed=\${listed?.size} uris"))
        val queue = code(moduleFile("src/main/java/me/vibb/music/logic/SonosQueue.kt"))
        assertTrue(queue.contains("override fun toString(): String = \"QueueRead(length="))
        assertTrue(queue.contains("override fun toString(): String = \"QueueMap(listed=\${listed.size}"))
        val transport = code(moduleFile("src/main/java/me/vibb/music/sonos/SonosTransport.kt"))
        val shareLines = Regex("log\\(\"share: [^\\n]*").findAll(transport).map { it.value }.toList()
        assertTrue(shareLines.isNotEmpty())
        assertTrue("a share line names kinds, counts and positions only: $shareLines", shareLines.none { "body.uri" in it || "listed" in it || "want" in it || "link.canonical" in it })
    }

    // Design 52: Bluetooth headphones in "Spill av på".

    /** Decision 4-5: `BLUETOOTH_CONNECT` only; nothing that scans, pairs, turns Bluetooth on or opens a system switcher. */
    @Test
    fun `d52 - BLUETOOTH_CONNECT only, and none of the Never list`() {
        val manifest = code(moduleFile("src/main/AndroidManifest.xml"))
        val permissions = Regex("<uses-permission android:name=\"([^\"]+)\"").findAll(manifest).map { it.groupValues[1] }.toList()
        assertEquals(listOf("android.permission.BLUETOOTH_CONNECT"), permissions.filter { it.contains("BLUETOOTH") })
        val debug = code(moduleFile("src/debug/AndroidManifest.xml"))
        assertFalse("no Bluetooth permission of a debug build's own", debug.contains("BLUETOOTH"))
        val never = listOf(
            "createBond", "startDiscovery", "ACTION_REQUEST_ENABLE", "ACTION_REQUEST_DISCOVERABLE", ".enable()", "setConnectionPolicy",
            "ACTION_MEDIA_OUTPUT", "MEDIA_OUTPUT_DIALOG", "showSystemOutputSwitcher", "MediaRouter", "BluetoothLeAudio",
            "BLUETOOTH_SCAN", "BLUETOOTH_ADMIN", "BLUETOOTH_PRIVILEGED",
        )
        val files = sources("src/main/java") + sources("src/debug/java")
        for (f in files) {
            val text = code(f)
            for (token in never) assertFalse("${f.name} references $token", text.contains(token))
        }
    }

    /**
     * Decision 1-2 (52-2): the glue never blocks a thread for the proxy; the hidden calls are `BluetoothA2dp.connect` and
     * `setActiveDevice` by reflection, never `BluetoothDevice.connect`/`disconnect`/`isConnected`, and no HEADSET or
     * LE proxy (the music app never disconnects).
     */
    @Test
    fun `d52 - the Bluetooth glue - no blocking wait, A2DP's connect and setActiveDevice only`() {
        val files = sources("src/main/java/me/vibb/music/bluetooth")
        assertEquals(setOf("BluetoothAudio.kt", "BluetoothLink.kt"), files.map { it.name }.toSet())
        for (f in files) {
            val text = code(f)
            for (token in listOf("CountDownLatch", "runBlocking", ".await(", "Thread.sleep", ".get()", "isConnected", "\"disconnect\"", "BluetoothProfile.HEADSET", "BluetoothProfile.LE_AUDIO")) {
                assertFalse("${f.name} uses $token", text.contains(token))
            }
        }
        val link = code(moduleFile("src/main/java/me/vibb/music/bluetooth/BluetoothLink.kt"))
        assertEquals(
            listOf("BluetoothA2dp::class.java.getMethod(method, BluetoothDevice::class.java)"),
            Regex("""\S+\.getMethod\([^)]*\)""").findAll(link).map { it.value }.toList(),
        )
        assertEquals(
            // 2026-11-20 (R2): "Telefonen" under the web player is setActiveDevice(null) - the headset's media off
            listOf(
                "callA2dp(BluetoothAudio.A2DP_CONNECT, a2dp, address)", "callA2dp(BluetoothAudio.A2DP_SET_ACTIVE, a2dp, address)",
                "callA2dp(BluetoothAudio.A2DP_SET_ACTIVE, a2dp, null)",
            ),
            Regex("""callA2dp\(BluetoothAudio\.[A-Z0-9_]+, a2dp, (address|null)\)""").findAll(link).map { it.value }.toList(),
        )
        val pure = code(moduleFile("src/main/java/me/vibb/music/bluetooth/BluetoothAudio.kt"))
        assertTrue(pure.contains("const val A2DP_CONNECT = \"connect\"") && pure.contains("const val A2DP_SET_ACTIVE = \"setActiveDevice\""))
        assertTrue("the proxy is awaited, bounded", link.contains("withTimeoutOrNull(BluetoothAudio.PROXY_WAIT_MS) { awaitA2dp(adapter, wait) }"))
        assertTrue("on IO", link.contains("got = withContext(Dispatchers.IO) {"))
        // qa-52-b-code 2: a wait given up by the timeout or by a cancellation closes what came, in a finally
        val open = link.substringAfter("suspend fun openA2dp(): BluetoothA2dp? {").substringBefore("\n    }\n")
        assertTrue(open.contains("} finally {\n            if (got == null) {") && open.contains("wait.abandoned = true") && open.contains("stray?.let { closeQuietly(adapter, it) }"))
        // qa-52-b-code 5: the reflection sits inside callA2dp's try - a blocked method, a revoked grant or a bad address is
        // a false, never an exception through viewModelScope (that would kill the process and the playback service)
        val call = link.substringAfter("private suspend fun callA2dp(").substringBefore("\n    }\n")
        val inTry = call.substringAfter("        try {\n").substringBefore("        } catch (e: Exception) {")
        assertTrue(call.contains("        try {\n") && call.contains("        } catch (e: Exception) {"))
        assertTrue(inTry.contains("BluetoothA2dp::class.java.getMethod(method, BluetoothDevice::class.java).invoke(a2dp, device)"))
        assertTrue(inTry.contains("adapter?.getRemoteDevice(address)"))
        assertTrue(link.contains("suspendCancellableCoroutine { cont ->"))
        // every other Bluetooth call is on IO: each public suspend read or call opens with withContext(Dispatchers.IO)
        for (fn in listOf("suspend fun routed()", "suspend fun pairedAudio(", "private suspend fun callA2dp(")) {
            assertTrue(fn, link.substringAfter(fn).substringBefore("\n").contains("= withContext(Dispatchers.IO) {"))
        }
        assertTrue(link.contains("closer.launch { closeQuietly(adapter, a2dp) }"))
        // the view model calls the glue from its own scope
        val vm = code(moduleFile("src/main/java/me/vibb/music/ui/MusicViewModel.kt"))
        assertTrue(vm.contains("private val bt = BluetoothLink(app)"))
        for (token in listOf("runBlocking", "CountDownLatch", "Log.")) assertFalse("MusicViewModel uses $token", vm.contains(token))
        // the sheet's own files hold names too: no log there either (qa-52-b-code 7)
        for (path in listOf("src/main/java/me/vibb/music/ui/PlayerScreen.kt", "src/main/java/me/vibb/music/ui/OutputRows.kt")) {
            val text = code(moduleFile(path))
            for (token in listOf("Log.", "println(")) assertFalse("$path uses $token", text.contains(token))
        }
        // qa-52-b-code 4: A2DP's state broadcast comes from the Bluetooth stack's uid (1002); BroadcastSkipPolicy's
        // "Exported Denial" drops it for a not-exported receiver, and the action is a protected broadcast - so exported
        assertTrue(vm.contains("app.registerReceiver(a2dpWatch, IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)"))
        assertFalse(vm.contains("RECEIVER_NOT_EXPORTED"))
        assertTrue(vm.contains("registerAudioDeviceCallback(routeWatch, null)"))
        val cleared = vm.substringAfter("override fun onCleared() {").substringBefore("\n    }\n")
        assertTrue("the receiver goes with the view model", cleared.contains("getApplication<Application>().unregisterReceiver(a2dpWatch)"))
        assertTrue("the callback too", cleared.contains("?.unregisterAudioDeviceCallback(routeWatch)"))
        assertTrue("and the proxy", cleared.contains("a2dp?.let { bt.closeLater(it) }"))
    }

    /**
     * Decision 4 (52-6): names and addresses never leave memory - no log line in `bluetooth/` interpolates a value
     * (failures are `failureWords`: the classes only), and nothing outside the sheet's own files names the package,
     * so no name or address reaches the report, `music_state`, now-playing, the state recorder, renderer.json or the
     * bridge.
     */
    @Test
    fun `d52 - no device name or address leaves memory`() {
        val files = sources("src/main/java/me/vibb/music/bluetooth")
        var logs = 0
        for (f in files) {
            for (line in code(f).lines().filter { it.contains("Log.") || it.contains("println(") || it.contains("print(") }) {
                logs++
                assertFalse("${f.name}: $line", line.contains("$"))
                assertTrue("${f.name}: $line", Regex("""Log\.w\(TAG, BluetoothAudio\.failureWords\("?\w+"?, e\)\)""").containsMatchIn(line))
            }
        }
        assertTrue(logs >= 4)
        val readers = setOf("MusicViewModel.kt", "PlayerScreen.kt", "OutputRows.kt", "BluetoothAudio.kt", "BluetoothLink.kt")
        val outside = (sources("src/main/java") + sources("src/debug/java")).filter { it.extension == "kt" && it.name !in readers }
        for (f in outside) {
            val text = code(f)
            assertFalse("${f.name} names the Bluetooth package", text.contains("me.vibb.music.bluetooth") || text.contains("BluetoothDevice") || text.contains("getBondedDevices") || text.contains("bondedDevices"))
        }
        // the routed outputs keep their AudioDeviceInfo id and product name only - no address in Output or the hub
        for (path in listOf("src/main/java/me/vibb/music/playback/PlayerModel.kt", "src/main/java/me/vibb/music/playback/PlayerHub.kt", "src/main/java/me/vibb/music/playback/PlaybackService.kt")) {
            val text = code(moduleFile(path))
            assertFalse(path, text.contains(".address") || text.contains("address:"))
        }
    }

    @Test
    fun `d52 - nb has the headset words`() {
        val nb = strings("src/main/res/values-nb/strings.xml")
        assertEquals("Koble til", nb["headset_connect"])
        assertEquals("Bytt til", nb["headset_switch"])
        assertEquals("Kobler til…", nb["headset_connecting"])
        assertEquals("Fikk ikke kontakt med %1\$s - er den på?", nb["headset_no_contact_row"])
        assertEquals("Fikk ikke kontakt med hodetelefonene - er de på?", nb["headset_no_contact"])
        val en = strings("src/main/res/values/strings.xml")
        assertEquals("Couldn\\'t reach %1\$s - is it switched on?", en["headset_no_contact_row"])
        assertEquals("Couldn\\'t reach the headphones - are they switched on?", en["headset_no_contact"])
    }

    @Test
    fun `d53 - the grouping words of the approved sketch in both languages, design 52's no-contact wording`() {
        val nb = strings("src/main/res/values-nb/strings.xml")
        val en = strings("src/main/res/values/strings.xml")
        val words = mapOf(
            "room_switch_here" to ("Trykk for å bytte hit" to "Tap to switch here"),
            "room_playing_now" to ("Spiller nå" to "Playing now"),
            "group_playing_both" to ("Spiller nå i begge" to "Playing in both"),
            "group_playing_all" to ("Spiller nå i alle %1\$d" to "Playing in all %1\$d"),
            "room_busy" to ("Spiller noe annet" to "Playing something else"),
            "room_join" to ("Spill også i %1\$s" to "Also play in %1\$s"),
            "room_leave" to ("Ta %1\$s ut av gruppen" to "Take %1\$s out of the group"),
            "group_volume_both" to ("Begge" to "Both"),
            "group_volume_all" to ("Alle" to "All"),
            "group_volume_cd_both" to ("Volum i begge rommene" to "Volume in both rooms"),
            "group_volume_cd_all" to ("Volum i alle rommene" to "Volume in all rooms"),
            "room_volume_cd" to ("Volum i %1\$s" to "Volume in %1\$s"),
        )
        for ((name, pair) in words) {
            assertEquals(name, pair.first, nb[name])
            assertEquals(name, pair.second, en[name])
        }
        assertEquals(nb["headset_no_contact_row"], nb["room_no_contact"])
        assertEquals(en["headset_no_contact_row"], en["room_no_contact"])
    }

    /**
     * Music round r13 (qa-music-r13-code Q-5): the room hand-over's `VibbHandover` lines log in a release build too, so
     * they carry step names, kinds, counts, states and positions only - no call's text interpolates a title, a name, a
     * uri, a url, a key, an id, a token, a link or a message (the identifiers themselves, or one ending in them).
     */
    @Test
    fun `r13 - the hand-over timing lines never format a title, url, id or token`() {
        val banned = setOf("title", "name", "uri", "url", "key", "id", "token", "link", "message")
        val suffixes = listOf("Title", "Uri", "Url", "Key", "Id", "Token", "Link", "Message")
        val call = Regex("""HandOverTiming\.(tap|play|step|done|first|until)\(""")
        val interpolation = Regex("""\$\{([^}]*)}|\$([A-Za-z_][A-Za-z0-9_.]*)""")
        val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
        var calls = 0
        for (f in sources("src/main/java")) {
            val text = code(f)
            for (m in call.findAll(text)) {
                // the call's arguments: up to its closing parenthesis (the lines' own parentheses are balanced)
                var depth = 1
                var i = m.range.last + 1
                while (depth > 0 && i < text.length) {
                    when (text[i]) {
                        '(' -> depth++
                        ')' -> depth--
                    }
                    i++
                }
                val args = text.substring(m.range.last + 1, i - 1)
                calls++
                for (x in interpolation.findAll(args)) {
                    val expr = x.groupValues[1].ifEmpty { x.groupValues[2] }
                    for (id in identifier.findAll(expr).map { it.value }) {
                        val bad = id.lowercase() in banned || suffixes.any { id.endsWith(it) }
                        assertFalse("${f.name}: a timing line formats `$id` ($args)", bad)
                    }
                }
            }
        }
        assertTrue("the timing calls were found ($calls)", calls >= 20)
    }
}
