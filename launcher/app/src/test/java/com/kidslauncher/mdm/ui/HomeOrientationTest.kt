package com.kidslauncher.mdm.ui

import com.kidslauncher.mdm.server.CachedPolicy
import com.kidslauncher.mdm.server.dto.LauncherUi
import com.kidslauncher.mdm.server.dto.PolicyResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Design 157 D8: Home follows the kid's auto-rotate only when an accepted policy turns "Alltid stående" off. */
class HomeOrientationTest {
    private fun ok(portrait: Boolean?) = CachedPolicy.Ok(
        PolicyResponse(launcherUi = portrait?.let { LauncherUi(homePortrait = it) }),
    )

    @Test
    fun `only an accepted policy with the switch off follows`() {
        assertEquals(HomeOrientation.NATURAL, homeOrientation(ok(true)))
        assertEquals(HomeOrientation.FOLLOW, homeOrientation(ok(false)))
        assertEquals("no launcher_ui", HomeOrientation.NATURAL, homeOrientation(ok(null)))
        assertEquals(HomeOrientation.NATURAL, homeOrientation(CachedPolicy.Absent))
        assertEquals(HomeOrientation.NATURAL, homeOrientation(CachedPolicy.Corrupt("SerializationException")))
    }

    /** D6: the four screens outside `UIObject` are always upright; Home turns in place when the parent lets it. */
    @Test
    fun `the four screens outside UIObject are nosensor, Home reflows in place`() {
        val ns = "http://schemas.android.com/apk/res/android"
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        val nodes = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(manifest).getElementsByTagName("activity")
        val activities = (0 until nodes.length).map { nodes.item(it) as Element }.associateBy { it.getAttributeNS(ns, "name") }
        for (name in listOf(".calls.InCallActivity", ".lock.BootCoverActivity", ".portal.PortalWindowActivity", ".play.PlayLinkBlockedActivity")) {
            assertEquals(name, "nosensor", activities.getValue(name).getAttributeNS(ns, "screenOrientation"))
        }
        val home = activities.getValue(".ui.HomeActivity")
        assertEquals("", home.getAttributeNS(ns, "screenOrientation"))
        assertTrue(home.getAttributeNS(ns, "configChanges").split('|').containsAll(listOf("orientation", "screenSize", "smallestScreenSize", "screenLayout")))
    }
}
