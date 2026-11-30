package com.kidslauncher.mdm.logins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Design 119b D1-D2: the Custom Tabs stub - installed disabled, exported with no permission in the main process, one
 * filter with the action alone (no TWA, Auth Tab or feature category) - and its code, which reaches nothing.
 */
class LoginManifestTest {
    private val ns = "http://schemas.android.com/apk/res/android"
    private val doc = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        .let { DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it) }

    private fun Element.children(tag: String): List<Element> = getElementsByTagName(tag).let { n -> (0 until n.length).map { n.item(it) as Element } }

    private fun Element.attr(name: String) = getAttributeNS(ns, name)

    @Test
    fun `the stub is disabled, exported, unguarded, in the main process, and takes the action alone`() {
        val stub = doc.documentElement.children("service").single { it.attr("name") == ".logins.CustomTabsStub" }
        assertEquals("false", stub.attr("enabled"))
        assertEquals("true", stub.attr("exported"))
        assertEquals("", stub.attr("permission"))
        assertEquals("", stub.attr("process"))
        val filter = stub.children("intent-filter").single()
        assertEquals(listOf("android.support.customtabs.action.CustomTabsService"), filter.children("action").map { it.attr("name") })
        assertTrue(filter.children("category").isEmpty())
        assertTrue(filter.children("data").isEmpty())
    }

    @Test
    fun `the stub starts, binds and reaches nothing`() {
        val text = listOf("src/main/java", "app/src/main/java").map { File(it, "com/kidslauncher/mdm/logins/CustomTabsStub.kt") }
            .first { it.exists() }.readText()
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("//[^\\n]*"), "")
        for (token in listOf(
            "startActivity", "startService", "startForegroundService", "bindService", "sendBroadcast", "Intent(", "Intent.",
            "PendingIntent", "CHROME_PACKAGE", "com.android.chrome", "CustomTabsClient", "URL(", "OkHttp", "Socket",
            "HttpURLConnection", "java.net", "okhttp3", "getParcelable", "getString", "keySet",
        )) {
            assertTrue(token, !text.contains(token))
        }
    }
}
