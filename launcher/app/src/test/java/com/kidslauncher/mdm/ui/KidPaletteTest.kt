package com.kidslauncher.mdm.ui

import com.kidslauncher.mdm.day.CalendarColor
import com.kidslauncher.mdm.ui.home.EMERGENCY_AVATAR
import com.kidslauncher.mdm.ui.home.TONE_SLATE
import com.kidslauncher.mdm.ui.home.TONE_TEAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.pow

/** The Vibb night palette (fix round 2026-10-06): text colours on the ground stay >= 4.5:1. Since design 78 the kid's
 * pages have a day palette too (`values-notnight`), held to the same numbers. */
class KidPaletteTest {
    private fun resFile(path: String): File =
        listOf("src/main/res/$path", "app/src/main/res/$path").map(::File).first { it.exists() }

    private fun parse(path: String) =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(resFile(path))

    private val colours: Map<String, String> = run {
        val nodes = parse("values/colors_kid.xml").getElementsByTagName("color")
        (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
    }

    /** A colour resource's name, an `@color/` reference or a literal `#...` to its `#[AA]RRGGBB`. */
    private fun resolve(name: String): String {
        if (name.startsWith("#")) return name
        val value = colours.getValue(name.removePrefix("@color/"))
        return if (value.startsWith("@color/")) resolve(value) else value
    }

    private fun alphaOf(hex: String): Double {
        val h = hex.removePrefix("#")
        return if (h.length == 8) h.substring(0, 2).toInt(16) / 255.0 else 1.0
    }

    private fun luminance(hex: String): Double {
        val rgb = hex.removePrefix("#").takeLast(6)
        return listOf(0, 2, 4).map { rgb.substring(it, it + 2).toInt(16) / 255.0 }
            .map { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
            .let { (r, g, b) -> 0.2126 * r + 0.7152 * g + 0.0722 * b }
    }

    /**
     * WCAG contrast of [top] as painted over [under]: a translucent [top] is composited first
     * (qa-34-s3-code N2, it used to be measured as if opaque); [under] must be opaque - composite
     * a translucent ground with [over] first.
     */
    private fun contrast(top: String, under: String): Double {
        val u = resolve(under)
        assertEquals("$under must be opaque here", 1.0, alphaOf(u), 0.0)
        val (l1, l2) = listOf(luminance(over(top, u)), luminance(u)).sortedDescending()
        return (l1 + 0.05) / (l2 + 0.05)
    }

    /** The colour [top] (#AARRGGBB or #RRGGBB) shows painted over the opaque [under], as `#RRGGBB`. */
    private fun over(top: String, under: String): String {
        val t = resolve(top)
        val u = resolve(under).removePrefix("#").takeLast(6)
        val alpha = alphaOf(t)
        val rgb = t.removePrefix("#").takeLast(6)
        return "#" + listOf(0, 2, 4).joinToString("") {
            val c = alpha * rgb.substring(it, it + 2).toInt(16) + (1 - alpha) * u.substring(it, it + 2).toInt(16)
            "%02X".format(Math.round(c).toInt())
        }
    }

    /** Design 79 §3.4: the phone book's row - a solid night tile on any wallpaper - and every ink on it, the buttons'
     * glyphs on their tonal discs over the tile included. */
    @Test
    fun `the phone book row reads - its texts on the tile, the glyphs on their discs`() {
        assertTrue(resolve("kid_call_glyph").equals("#7FC28F", ignoreCase = true))
        val tile = "kid_music_tile"
        for (ink in listOf("kid_ink", "kid_core_dim", "kid_missed_text", "kid_accent")) {
            assertTrue("$ink on the row", contrast(ink, tile) >= 4.5)
        }
        val disc = over("kid_sheet_button", tile)
        assertTrue("Ring's glyph", contrast("kid_call_glyph", disc) >= 6.0)
        assertTrue("Melding's glyph", contrast("kid_accent", disc) >= 6.0)
        assertTrue("an emergency number's Ring", contrast("kid_emergency_text", "kid_emergency_tonal") >= 4.5)
        // The "+" in the night ink on its peach disc; the waiting row's initial in peach on its disc.
        assertTrue(contrast("kid_ground", "kid_accent") >= 4.5)
        assertTrue(contrast("kid_accent", "kid_music_control") >= 4.5)
        assertTrue(contrast("kid_core_dim", "kid_music_control") >= 4.5)
        // The row's layout uses exactly these - as page tokens since design 78 step 2, each at night the colour above
        // (a page in Mørk is today's night, below; Lys has its own pairs there).
        val row = resFile("layout/item_phone_book_row.xml").readText()
        for (needed in listOf("@drawable/bg_day_event", "@color/kid_page_call_glyph", "@color/kid_page_accent", "@color/kid_page_ink", "@color/kid_page_dim")) {
            assertTrue(needed, row.contains(needed))
        }
        assertTrue(resFile("drawable/bg_phone_book_button.xml").readText().contains("@color/kid_page_button"))
        assertTrue(resFile("drawable/bg_phone_book_button_emergency.xml").readText().contains("@color/kid_page_danger"))
    }

    /** Design 75 §5.5 (launcher QA L7): the weather card's two tokens - the mockup's rain blue and the current period's
     * raised tone (white at 6 % over the tile) - and every text on them stays readable. */
    @Test
    fun `the weather card's rain blue and raised tone are readable`() {
        assertTrue(resolve("kid_rain").equals("#7CC4F2", ignoreCase = true))
        assertTrue(resolve("kid_weather_now").equals("#0FFFFFFF", ignoreCase = true))
        val raised = over("kid_weather_now", "kid_music_tile")
        for (ground in listOf(resolve("kid_music_tile"), raised)) {
            assertTrue(contrast("kid_rain", ground) >= 4.5)
            assertTrue(contrast("kid_ink", ground) >= 4.5)
            assertTrue(contrast("kid_core_dim", ground) >= 4.5)
        }
    }

    @Test
    fun `the ground is the Vibb night`() {
        assertTrue(resolve("kid_ground").equals("#0C0C14", ignoreCase = true))
        assertTrue(resolve("vibb_night").equals("#0C0C14", ignoreCase = true))
    }

    @Test
    fun `ink, accent and light text are readable on the ground and its lift`() {
        for (text in listOf("kid_ink", "kid_accent", "kid_core", "kid_slider")) {
            for (ground in listOf("kid_ground", "kid_ground_lift")) {
                val ratio = contrast(text, ground)
                assertTrue("$text on $ground: $ratio", ratio >= 4.5)
            }
        }
    }

    @Test
    fun `the drawer and the parent Settings are Vibb night with the peach accent`() {
        // Design 34 P5: the default colour theme's colours are the kid palette's, not the upstream grey and blue.
        val theme: Map<String, String> = run {
            val nodes = parse("values/colors.xml").getElementsByTagName("color")
            (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
        }
        val background = theme.getValue("finnmglasTheme_background_color")
        val accent = theme.getValue("finnmglasTheme_accent_color")
        val text = theme.getValue("finnmglasTheme_text_color")
        assertEquals("@color/kid_ground", background)
        assertEquals("@color/kid_accent", accent)
        assertEquals("@color/kid_ink", text)
        // Their contrast is the kid palette's, pinned by `ink, accent and light text are readable...`
        // (qa-34-s5-code N2: a loop here could never fail before the equalities above).
        // Both the base theme and the default colour theme (applied over it in UIObject) use them.
        val styles = parse("values/styles.xml").getElementsByTagName("style")
        fun items(name: String): Map<String, String> {
            val style = (0 until styles.length).map { styles.item(it) as Element }.first { it.getAttribute("name") == name }
            val nodes = style.getElementsByTagName("item")
            return (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
        }
        for (name in listOf("launcherBaseTheme", "colorThemeDefault")) {
            val style = items(name)
            assertEquals(name, "@color/finnmglasTheme_background_color", style["android:colorBackground"])
            assertEquals(name, "@color/finnmglasTheme_accent_color", style["colorAccent"])
            assertEquals(name, "@color/finnmglasTheme_text_color", style["android:textColor"])
        }
        // A plain Button sits on the accent: its text is the night ink, not the theme's white.
        assertEquals("@style/accentButton", items("launcherBaseTheme")["android:buttonStyle"])
        // An XML <Button> is an AppCompatButton, which reads AppCompat's own attribute (qa-34-s5-code L1).
        assertEquals("@style/accentButton", items("launcherBaseTheme")["buttonStyle"])
        val buttonText = items("accentButton").getValue("android:textColor")
        val onAccent = contrast(buttonText, accent)
        assertTrue("$buttonText on $accent: $onAccent", onAccent >= 4.5)

        // The default AlertDialogs are night in both system modes (qa-34-s5-code M1): the overlay's
        // panel, its title and message, its buttons and an EditText's accent on it.
        assertEquals("@style/KidAlertDialog", items("launcherBaseTheme")["alertDialogTheme"])
        val dialog = items("KidAlertDialog")
        val panel = "@color/kid_ground_lift"
        assertEquals(panel, dialog["android:colorBackground"])
        assertEquals(panel, dialog["colorBackgroundFloating"])
        val window = dialog.getValue("android:windowBackground")
        val solid = parse("drawable/${window.removePrefix("@drawable/")}.xml").getElementsByTagName("solid").item(0) as Element
        assertEquals(panel, solid.getAttributeNS("http://schemas.android.com/apk/res/android", "color"))
        assertEquals("@style/KidDialogButton", dialog["buttonBarButtonStyle"])
        val dialogInks = mapOf(
            "title/message (textColorPrimary)" to dialog.getValue("android:textColorPrimary"),
            "text" to dialog.getValue("android:textColor"),
            "secondary" to dialog.getValue("android:textColorSecondary"),
            "buttons" to items("KidDialogButton").getValue("android:textColor"),
            "accent (cursor, underline)" to dialog.getValue("colorAccent"),
            "controls activated" to dialog.getValue("colorControlActivated"),
        )
        for ((what, ink) in dialogInks) {
            val ratio = contrast(ink, panel)
            assertTrue("dialog $what $ink on $panel: $ratio", ratio >= 4.5)
        }
        // The drawer's rows take the theme's text colour (text only, no colour of their own).
        val row = parse("layout/list_apps_row_variant_text.xml").getElementsByTagName("TextView").item(0) as Element
        assertEquals("", row.getAttributeNS("http://schemas.android.com/apk/res/android", "textColor"))
    }

    @Test
    fun `the contact sheet is night, never a white surface`() {
        // Design 34 P3 (QA M4): the sheet and its badge ring are the lifted night.
        assertEquals("@color/kid_ground_lift", colours.getValue("kid_sheet"))
        assertEquals("#1C1A2A", resolve("kid_sheet").uppercase())
        // Home's window banner keeps the dark ink (on its own light pill).
        assertEquals("#1B1B1F", resolve("kid_sheet_ink").uppercase())
    }

    @Test
    fun `every text and glyph in the contact sheet's layout is readable on what is under it`() {
        // qa-34-s3-code L3: the colours sheet_contact.xml really uses, not a list kept by hand.
        val android = "http://schemas.android.com/apk/res/android"
        val app = "http://schemas.android.com/apk/res-auto"
        val styleText: Map<String, String?> = run {
            val styles = parse("values/styles.xml").getElementsByTagName("style")
            (0 until styles.length).map { styles.item(it) as Element }.associate { style ->
                val items = style.getElementsByTagName("item")
                style.getAttribute("name") to (0 until items.length).map { items.item(it) as Element }
                    .firstOrNull { it.getAttribute("name") == "android:textColor" }?.textContent?.trim()
            }
        }
        fun glyphColour(drawable: String): String {
            val path = parse("drawable/${drawable.removePrefix("@drawable/")}.xml").getElementsByTagName("path").item(0) as Element
            return path.getAttributeNS(android, "strokeColor").ifEmpty { path.getAttributeNS(android, "fillColor") }
        }
        fun solidOf(drawable: String): String? {
            val solids = parse("drawable/${drawable.removePrefix("@drawable/")}.xml").getElementsByTagName("solid")
            return (solids.item(0) as Element?)?.getAttributeNS(android, "color")
        }
        val sheet = resolve("kid_sheet")
        val root = parse("layout/sheet_contact.xml").documentElement
        assertEquals("@drawable/bg_kid_sheet", root.getAttributeNS(android, "background"))
        assertEquals("@color/kid_sheet", solidOf("@drawable/bg_kid_sheet"))
        val views = root.getElementsByTagName("*")
        var checked = 0
        for (view in (0 until views.length).map { views.item(it) as Element }) {
            val id = view.getAttributeNS(android, "id").removePrefix("@+id/")
            // The missed badge's pill is design 34 step 2's colour (P2: kid_badge, checked there); the unread pill is
            // Meldinger's teal (design 106, checked below).
            if (id == "sheet_badge" || id == "sheet_unread_badge") continue
            val style = view.getAttribute("style").removePrefix("@style/")
            val text = view.getAttributeNS(android, "textColor").ifEmpty { styleText[style].orEmpty() }
            val glyph = view.getAttributeNS(app, "drawableTopCompat")
            if (text.isEmpty() && glyph.isEmpty()) continue
            val tint = view.getAttributeNS(android, "backgroundTint")
            val background = view.getAttributeNS(android, "background")
            val ground = when {
                tint.isNotEmpty() -> over(tint, sheet)
                background.startsWith("@drawable/") -> solidOf(background)?.let { over(it, sheet) } ?: sheet
                else -> sheet
            }
            if (text.isNotEmpty()) {
                val ratio = contrast(text, ground)
                assertTrue("$id text $text on $ground: $ratio", ratio >= 4.5)
                checked++
            }
            if (glyph.isNotEmpty()) {
                val ink = view.getAttributeNS(app, "drawableTint").ifEmpty { glyphColour(glyph) }
                val ratio = contrast(ink, ground)
                assertTrue("$id glyph $ink on $ground: $ratio", ratio >= 4.5)
                checked++
            }
        }
        // The name, missed calls, Call (text and glyph), Message (text and glyph), the hint, Close.
        assertEquals(8, checked)
        // Design 106 §2.2: both pills' ink on their fills.
        assertTrue(contrast("kid_ink", "kid_messages_tile") >= 4.5)
        assertTrue(contrast("kid_ink", "kid_badge") >= 4.5)
        // QA M4's number: missed calls #FF8A8A at 7.5:1. The tonal button stays a quiet field, the handle visible.
        assertEquals(7.5, contrast("kid_missed_text", "kid_sheet"), 0.05)
        assertTrue(contrast("kid_sheet_button", "kid_sheet") < 1.5)
        assertTrue(contrast("kid_sheet_handle", "kid_sheet") >= 1.8)
    }

    @Test
    fun `the call green carries white`() {
        // qa-34-s3-code L1: Call, the answer button and Home's call card share one green, white >= 4.5:1.
        assertTrue(contrast("kid_ink", "kid_call_button") >= 4.5)
        for (drawable in listOf("bg_call_green", "bg_home_call_card")) {
            assertTrue(drawable, resFile("drawable/$drawable.xml").readText().contains("@color/kid_call_button"))
        }
    }

    @Test
    fun `the phone book and settings tiles carry white and stand off the ground`() {
        // Design 34 P1 (QA M3): the Phone book tile is a muted call green, Settings the slate tone.
        assertTrue(resolve("kid_phone_book").equals("#3A7552", ignoreCase = true))
        assertTrue(resolve("kid_settings_tile").equals("#%06X".format(TONE_SLATE and 0xFFFFFF), ignoreCase = true))
        // Design 77 §6.7, the user's bubble colours (2026-11-09): every text and time on its own bubble at 4.5:1 or
        // more, and the kid's own bubble the accent itself.
        assertTrue(resolve("kid_message_out").equals(resolve("kid_accent"), ignoreCase = true))
        assertTrue(resolve("kid_message_in").equals("#34324A", ignoreCase = true))
        for ((ink, bubble) in listOf(
            "kid_message_out_ink" to "kid_message_out", "kid_message_out_dim" to "kid_message_out",
            "kid_ink" to "kid_message_in", "kid_message_in_dim" to "kid_message_in",
        )) {
            assertTrue("$ink on $bubble", contrast(ink, bubble) >= 4.5)
        }
        // The delete ring stands off the bubble it sits on (verification N7), read from the drawables themselves.
        fun drawableColour(name: String, tag: String): String {
            val file = listOf("src/main/res/drawable/$name.xml", "app/src/main/res/drawable/$name.xml").map(::File).first { it.exists() }
            return Regex("<$tag[^>]*android:color=\"([^\"]+)\"").find(file.readText())!!.groupValues[1]
        }
        // In both of the kid's looks (design 78 step 2: the received bubble and its ring are page tokens).
        for (day in listOf(false, true)) {
            for ((ring, bubble) in listOf("bg_message_selected_out" to "bg_message_out", "bg_message_selected_in" to "bg_message_in")) {
                val c = contrast(inLook(drawableColour(ring, "stroke"), day), inLook(drawableColour(bubble, "solid"), day))
                assertTrue("$ring on $bubble: $c", c >= 3.0)
            }
        }
        // Design 77 §6.7: Meldinger's tile is the teal tone.
        assertTrue(resolve("kid_messages_tile").equals("#%06X".format(TONE_TEAL and 0xFFFFFF), ignoreCase = true))
        for (tile in listOf("kid_phone_book", "kid_settings_tile", "kid_messages_tile")) {
            assertTrue(tile, contrast("kid_ink", tile) >= 4.5)
            assertTrue(tile, contrast(tile, "kid_ground") >= 3.5)
        }
        // The legacy icon's light disc: a dark night glyph would show on it, the night stands off it.
        assertTrue(contrast("kid_icon_fallback", "kid_ground") >= 3.0)
    }

    @Test
    fun `the 112 avatar and the tonal emergency colours are one pair`() {
        // qa-34-s3-code N3: EMERGENCY_AVATAR is these two resources, which P7's pill uses too.
        assertEquals(resolve("kid_emergency_tonal").uppercase(), "#%06X".format(EMERGENCY_AVATAR.background and 0xFFFFFF))
        assertEquals(resolve("kid_emergency_text").uppercase(), "#%06X".format(EMERGENCY_AVATAR.ink and 0xFFFFFF))
        assertTrue(contrast("kid_emergency_text", "kid_emergency_tonal") >= 6.6)
    }

    /** Design 73: the emergency menu's inks - white and the pale sub-line on the large red row, the light, the muted
     * line, the peach "follows the call rules" and the red glyph on the other rows (the sheet's tonal button over
     * the sheet). */
    @Test
    fun `the emergency menu's inks read on its rows`() {
        assertTrue(contrast("kid_ink", "kid_emergency_big") >= 4.5)
        assertTrue(contrast("kid_emergency_big_sub", "kid_emergency_big") >= 4.5)
        val row = over("kid_sheet_button", "kid_sheet")
        for (ink in listOf("kid_core", "kid_sheet_muted", "kid_accent", "kid_emergency_text")) {
            assertTrue(ink, contrast(ink, row) >= 4.5)
        }
    }

    /** Design 34 P6: the time-rule screen's inks on its grounds, read from its layouts. */
    @Test
    fun `the time-rule screen reads calmly - every ink against its ground`() {
        val ns = "http://schemas.android.com/apk/res/android"
        fun views(name: String): List<Element> {
            val nodes = parse("layout/$name.xml").getElementsByTagName("*")
            return (0 until nodes.length).map { nodes.item(it) as Element }
        }
        fun colourOf(views: List<Element>, id: String, attr: String) =
            views.single { it.getAttributeNS(ns, "id") == "@+id/$id" }.getAttributeNS(ns, attr)
        val screen = views("activity_lock")
        assertEquals("@color/kid_ground", screen.first().getAttributeNS(ns, "background"))
        // On the night: the glance's clock, date and alarm line (launcher round L6) and the red emergency text.
        for ((id, minimum) in listOf(
            "lock_clock" to 4.5, "lock_date" to 4.5, "lock_alarm" to 4.5,
            "lock_emergency_button" to 4.5,
        )) {
            val ink = colourOf(screen, id, "textColor")
            val ratio = contrast(ink, "kid_ground")
            assertTrue("$id $ink: $ratio", ratio >= minimum)
        }
        assertTrue(contrast("kid_emergency_text", "kid_ground") >= 7.0)
        // The rule card (the glance's, view_lock_rule_card.xml): the kind's glyph, the accent on its peach disc (14 % over
        // the tile), well above a graphic's 3:1; its three lines on the compact tile's ground.
        val ruleCard = views("view_lock_rule_card")
        val tile = (parse("drawable/bg_glance_compact_tile.xml").getElementsByTagName("solid").item(0) as Element).getAttributeNS(ns, "color")
        val disc = over("kid_lock_kind_disc", tile.removePrefix("@color/"))
        assertTrue(contrast(colourOf(ruleCard, "lock_rule_card_glyph", "tint"), disc) >= 4.5)
        for (id in listOf("lock_rule_card_title", "lock_rule_card_until", "lock_rule_card_note")) {
            val ink = colourOf(ruleCard, id, "textColor")
            assertTrue("$id $ink on $tile", contrast(ink, tile.removePrefix("@color/")) >= 4.5)
        }
        assertEquals("#24F0A884", resolve("kid_lock_kind_disc").uppercase())
        // The card is the contact sheet's lifted night (QA M4: one set of colours), its rows' name and chevron on it.
        val card = parse("drawable/bg_lock_card.xml").getElementsByTagName("solid").item(0) as Element
        assertEquals("@color/kid_ground_lift", card.getAttributeNS(ns, "color"))
        val row = views("item_lock_row")
        assertTrue(contrast(colourOf(row, "lock_row_label", "textColor"), "kid_ground_lift") >= 4.5)
        val chevron = row.last().getAttributeNS(ns, "tint")
        assertTrue(contrast(chevron, "kid_ground_lift") >= 3.0)
        // The phone book row's tile carries its white glyph (the Home tile's colour).
        assertTrue(contrast("kid_ink", "kid_phone_book") >= 4.5)
        // The old saturated app-button blue is gone with the buttons.
        assertTrue("kid_message_button" !in colours)
    }

    @Test
    fun `the lock's flashlight is a quiet dark disc while off, peach only while lit (2026-10-21)`() {
        // Off (the layout's default): the music controls' dark ground with the light glyph.
        val android = "http://schemas.android.com/apk/res/android"
        val all = parse("layout/view_lock_glance.xml").getElementsByTagName("*")
        val torch = (0 until all.length).map { all.item(it) as Element }.single { it.getAttributeNS(android, "id") == "@+id/lock_glance_torch" }
        fun solid(drawable: String) = (parse("drawable/$drawable.xml").getElementsByTagName("solid").item(0) as Element).getAttributeNS(android, "color")
        val offGround = solid(torch.getAttributeNS(android, "background").removePrefix("@drawable/"))
        assertEquals("@color/kid_music_control", offGround)
        val offGlyph = torch.getAttributeNS(android, "tint")
        assertEquals("@color/kid_core", offGlyph)
        // The panel's two looks (lock/GlancePanel.kt bindTorch): the same off look, the peach only when lit.
        val panel = listOf("src/main/java", "app/src/main/java").map { File(it, "com/kidslauncher/mdm/lock/GlancePanel.kt") }.first { it.exists() }.readText()
        assertTrue(panel.contains("button.setBackgroundResource(if (lit) R.drawable.bg_music_play else R.drawable.bg_music_control)"))
        assertTrue(panel.contains("activity.getColor(if (lit) R.color.kid_ground else R.color.kid_core)"))
        assertEquals("@color/kid_accent", solid("bg_music_play"))
        // The glyph reads on its ground (a non-text icon needs 3:1; both clear text's 4.5:1) ...
        for ((glyph, ground) in listOf(offGlyph to offGround, "kid_ground" to "kid_accent")) {
            val ratio = contrast(glyph, ground)
            assertTrue("$glyph on $ground: $ratio", ratio >= 4.5)
        }
        // ... and the dark disc is a quiet field on the night, not a second "Lås opp".
        assertTrue(contrast("kid_music_control", "kid_ground") < 1.5)
    }

    @Test
    fun `the lock's music player - plain glyphs and its texts read on the tile (r9 §3)`() {
        val android = "http://schemas.android.com/apk/res/android"
        val all = parse("layout/view_lock_glance.xml").getElementsByTagName("*")
        val views = (0 until all.length).map { all.item(it) as Element }.associateBy { it.getAttributeNS(android, "id").removePrefix("@+id/") }
        val tile = (parse("drawable/bg_music_tile.xml").getElementsByTagName("solid").item(0) as Element).getAttributeNS(android, "color")
        assertEquals("@color/kid_music_tile", tile)
        // No discs any more: the glyph itself is the control, so it must read as text does.
        for (id in listOf("lock_media_previous", "lock_media_play", "lock_media_next")) {
            val glyph = views.getValue(id).getAttributeNS(android, "tint")
            assertTrue("$id: $glyph on $tile", contrast(glyph, tile) >= 4.5)
        }
        for (id in listOf("lock_media_item", "lock_media_entry", "lock_media_elapsed", "lock_media_remaining")) {
            val ink = views.getValue(id).getAttributeNS(android, "textColor")
            assertTrue("$id: $ink on $tile", contrast(ink, tile) >= 4.5)
        }
    }

    @Test
    fun `the lock's tonal emergency pills carry their label and glyph`() {
        // Design 34 P7: what the keypad (activity_pin_lock.xml) and the VoIP ring card
        // (view_voip_ring.xml, qa-34-s8-code L2) really use, from the shared resources.
        val android = "http://schemas.android.com/apk/res/android"
        for ((layout, id) in listOf("activity_pin_lock" to "pin_emergency", "view_voip_ring" to "voip_ring_emergency")) {
            val all = parse("layout/$layout.xml").getElementsByTagName("*")
            val views = (0 until all.length).map { all.item(it) as Element }
                .associateBy { it.getAttributeNS(android, "id").removePrefix("@+id/") }
            val pill = views.getValue(id).getAttributeNS(android, "background").removePrefix("@drawable/")
            val solid = parse("drawable/$pill.xml").getElementsByTagName("solid").item(0) as Element
            val ground = solid.getAttributeNS(android, "color")
            assertEquals(layout, "@color/kid_emergency_tonal", ground)
            val label = views.getValue("${id}_label").getAttributeNS(android, "textColor")
            val glyph = views.getValue("${id}_icon").getAttributeNS(android, "tint")
            for (ink in listOf(label, glyph)) {
                val ratio = contrast(ink, ground)
                assertTrue("$layout: $ink on $ground: $ratio", ratio >= 4.5)
            }
            assertEquals(6.6, contrast(label, ground), 0.1)
        }
        // The press (N4): a ripple of the label's red at 20 % inside the pill - calm, no new colour.
        val ripple = parse("drawable/bg_pin_emergency_tonal.xml").documentElement
        assertEquals("ripple", ripple.tagName)
        val press = ripple.getAttributeNS(android, "color")
        assertEquals(resolve("kid_emergency_text").takeLast(6).uppercase(), press.takeLast(6).uppercase())
        assertEquals(0.2, alphaOf(press), 0.01)
        // The saturated pill is gone with its last user.
        assertTrue(listOf("src/main/res/drawable", "app/src/main/res/drawable").none { File(it, "bg_pin_emergency.xml").exists() })
        // Muted, never garish: the pill is a quiet field on the night (QA N4: about 1.3:1 - its text
        // and glyph identify it), and its red reads on the bare night too.
        assertTrue(contrast("kid_emergency_tonal", "kid_ground") < 1.5)
        assertTrue(contrast("kid_emergency_text", "kid_ground") >= 4.5)
    }

    // Design 78: the kid's pages in Mørk and Lys.

    private fun pageColours(dir: String): Map<String, String> {
        val nodes = parse("$dir/colors_kid_page.xml").getElementsByTagName("color")
        return (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
    }

    private val pageNight = pageColours("values")
    private val pageDay = pageColours("values-notnight")

    /** A page token in that look - or an unqualified token, or a literal - as `#[AA]RRGGBB`. */
    private fun inLook(name: String, day: Boolean): String {
        val value = (if (day) pageDay else pageNight)[name.removePrefix("@color/")] ?: return resolve(name)
        return if (value.startsWith("@color/")) inLook(value, day) else value
    }

    private fun styleItems(name: String): Map<String, String> {
        val styles = parse("values/styles.xml").getElementsByTagName("style")
        val style = (0 until styles.length).map { styles.item(it) as Element }.first { it.getAttribute("name") == name }
        val nodes = style.getElementsByTagName("item")
        return (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
    }

    /** Design 78 D2: Mørk is today's night - every page token a reference to today's token, or today's literal. */
    @Test
    fun `a page in Mørk is today's night, token by token`() {
        val today = mapOf(
            "kid_page_ground" to "@color/kid_ground", "kid_page_tile" to "@color/kid_music_tile", "kid_page_edge" to "#00000000",
            "kid_page_lift" to "@color/kid_ground_lift", "kid_page_control" to "@color/kid_music_control",
            "kid_page_ink" to "@color/kid_ink", "kid_page_core" to "@color/kid_core", "kid_page_dim" to "@color/kid_core_dim",
            "kid_page_accent" to "@color/kid_accent", "kid_page_accent_fill" to "@color/kid_accent",
            "kid_page_selected_out" to "@color/kid_core", "kid_page_button" to "@color/kid_sheet_button",
            "kid_page_back" to "@color/kid_back_button", "kid_page_divider" to "@color/kid_divider",
            // The rows' and the back disc's ripples were these literals in their drawables.
            "kid_page_ripple" to "#1FFFFFFF", "kid_page_ripple_strong" to "#33FFFFFF",
            "kid_page_message_in" to "@color/kid_message_in", "kid_page_message_in_ink" to "@color/kid_ink",
            "kid_page_message_in_dim" to "@color/kid_message_in_dim", "kid_page_alert" to "@color/kid_missed_text",
            "kid_page_line_missed" to "#F08F66", "kid_page_line_unread" to "#6FC7C0",
            "kid_page_danger" to "@color/kid_emergency_tonal", "kid_page_danger_text" to "#FF8A8A",
            // Step 2: the lists' second ink, the sound picker's card (bg_kid_card's literal), the phone book's Ring
            // glyph, the search field's focus ring, an open request's and a missing photo's edge, the request form's
            // field edge.
            "kid_page_ink_dim" to "@color/kid_ink_dim", "kid_page_card" to "#14FFFFFF", "kid_page_call_glyph" to "@color/kid_call_glyph",
            "kid_page_focus" to "#80F0A884", "kid_page_accent_edge" to "#73F0A884", "kid_page_field_edge" to "@color/kid_sheet_button",
            // The brightness sheet (2026-11-19): the kid sheets' handle, kid Settings' empty slider track.
            "kid_page_handle" to "@color/kid_sheet_handle", "kid_page_track" to "#66FFFFFF",
            // Design 161 §4.2: the Skjermtid bars' tones - the peach, a blue, the teal, a quiet white.
            "kid_page_chart_1" to "@color/kid_accent", "kid_page_chart_2" to "#FF7C9CCB", "kid_page_chart_3" to "#FF6FC7C0",
            "kid_page_chart_other" to "#40FFFFFF",
        )
        assertEquals(today, pageNight)
        assertEquals("#FF8A8A", resolve("kid_emergency_text").uppercase())
        // What sits on a peach fill is the night in both looks, the ground's value under its own name.
        assertEquals(resolve("kid_ground"), resolve("kid_on_accent"))
        assertPagePairs(day = false)
    }

    /** Design 78 §4.1: "Vibb dag" - every pair of the table, and its numbers. The values are the resource file's. */
    @Test
    fun `a page in Lys is the warm paper palette, every pair readable`() {
        // Every page token has a day value: one left out would be the night's on the paper.
        assertEquals(pageNight.keys, pageDay.keys)
        assertPagePairs(day = true)
        // The table's numbers: the ink, the dim and the accent on the paper, the night glyph on the peach fill.
        val ground = inLook("kid_page_ground", true)
        assertEquals(15.4, contrast(inLook("kid_page_ink", true), ground), 0.1)
        assertEquals(6.4, contrast(inLook("kid_page_dim", true), ground), 0.1)
        assertEquals(5.2, contrast(inLook("kid_page_accent", true), ground), 0.1)
        assertEquals(7.6, contrast("kid_on_accent", inLook("kid_page_accent_fill", true)), 0.1)
        // A tile is a grouped list's white on the paper: a quiet step, no edge.
        assertEquals(1.11, contrast(inLook("kid_page_tile", true), ground), 0.01)
        // The kid's own bubble is the same peach in both looks.
        for (own in listOf("kid_message_out", "kid_message_out_ink", "kid_message_out_dim")) {
            assertTrue(own, own !in pageDay && own in colours)
        }
    }

    /** §4.1's pairs in one look: a text at 4.5:1 or more on what is under it, a ring at 3:1. */
    private fun assertPagePairs(day: Boolean) {
        fun c(name: String) = inLook(name, day)
        val ground = c("kid_page_ground")
        val tile = c("kid_page_tile")
        val bubble = c("kid_page_message_in")
        val own = c("kid_message_out")
        val texts = listOf(
            "kid_page_ink" to ground, "kid_page_ink" to tile, "kid_page_ink" to c("kid_page_lift"),
            "kid_page_core" to ground, "kid_page_core" to tile,
            "kid_page_dim" to ground, "kid_page_dim" to tile,
            "kid_page_accent" to ground, "kid_page_accent" to tile, "kid_page_accent" to c("kid_page_lift"), "kid_page_accent" to bubble,
            "kid_on_accent" to c("kid_page_accent_fill"),
            // The tonal pill and the back disc, over a tile and the ground.
            "kid_page_ink" to over(c("kid_page_button"), tile), "kid_page_ink" to over(c("kid_page_button"), ground),
            "kid_page_ink" to over(c("kid_page_back"), ground),
            "kid_page_message_in_ink" to bubble, "kid_page_message_in_dim" to bubble,
            "kid_page_alert" to ground, "kid_page_alert" to tile,
            // The phone book row's sub-line (variant D): the missed and unread words on the row.
            "kid_page_line_missed" to ground, "kid_page_line_missed" to tile, "kid_page_line_unread" to ground, "kid_page_line_unread" to tile,
            "kid_page_danger_text" to c("kid_page_danger"),
            "kid_message_out_ink" to own, "kid_message_out_dim" to own,
            // Step 2. Meldinger: the confirm's and the pickers' words on the raised panel, the "Ny melding" mark on its
            // received-bubble surface, the picture's place, a received picture's "try again" on its bubble.
            "kid_page_core" to c("kid_page_lift"), "kid_page_dim" to c("kid_page_lift"), "kid_page_core" to bubble,
            "kid_page_dim" to c("kid_page_control"), "kid_page_alert" to bubble,
            "kid_page_danger_text" to c("kid_page_danger"),
            // The lists and the phone book: the second ink, the sound picker's names on its card, the badge.
            "kid_page_ink_dim" to ground, "kid_page_ink_dim" to tile,
            "kid_page_ink" to over(c("kid_page_card"), ground), "kid_page_dim" to over(c("kid_page_card"), ground),
            "kid_badge_ink" to c("kid_badge"),
            // Design 106 §2.2 (A5): the teal unread pill (Meldinger's tile) carries the same white in both looks; §3.5:
            // the switch's chosen half (kid_on_accent on the accent fill, above) and the other half's dim on the track.
            "kid_badge_ink" to c("kid_messages_tile"), "kid_page_ink_dim" to tile,
            // The request form: its words and fields on the raised panel.
            "kid_page_ink" to c("kid_page_ground"), "kid_page_accent" to c("kid_page_lift"),
        )
        for ((ink, under) in texts) {
            val ratio = contrast(c(ink), under)
            assertTrue("${if (day) "Lys" else "Mørk"}: $ink on $under: $ratio", ratio >= 4.5)
        }
        // "Pågår nå"'s ring on its tile and a selected received bubble's on its bubble. The own bubble's ring is held
        // to 3:1 in Lys only: in Mørk it is today's kid_core on the peach, unchanged by this design (D2).
        val rings = listOf("kid_page_accent" to tile, "kid_page_accent" to bubble) + if (day) listOf("kid_page_selected_out" to own) else emptyList()
        for ((ring, under) in rings) {
            assertTrue("$ring on $under", contrast(c(ring), under) >= 3.0)
        }
        // Step 2's glyphs and dots at 3:1: the unread dot on its row, the phone book's Ring and Melding glyphs on their
        // tonal discs over the row's tile, an emergency Ring's red on its disc, the search glyph on its empty-state
        // tile. The search field's focus ring and an open request's edge are held to 3:1 in Lys only - in Mørk they
        // are today's peach at half strength, unchanged (D2).
        val disc = over(c("kid_page_button"), tile)
        val glyphs = listOf(
            "kid_page_accent" to tile, "kid_page_call_glyph" to disc, "kid_page_accent" to disc,
            "kid_page_danger_text" to c("kid_page_danger"), "kid_page_dim" to tile,
        ) + if (day) listOf("kid_page_focus" to tile, "kid_page_accent_edge" to tile) else emptyList()
        for ((glyph, under) in glyphs) {
            val ratio = contrast(c(glyph), under)
            assertTrue("${if (day) "Lys" else "Mørk"}: $glyph on $under: $ratio", ratio >= 3.0)
        }
    }

    /** Design 78 §5.2 and §4.4: what a theme reference resolves to on a page, and a page's dialogs. */
    @Test
    fun `a page's theme colours and its dialogs read in both looks`() {
        val page = styleItems("KidPageTheme")
        assertEquals("@color/kid_page_ground", page["android:windowBackground"])
        assertEquals("@color/kid_page_ground", page["android:windowSplashScreenBackground"])
        assertEquals("@bool/kid_page_light_bars", page["android:windowLightStatusBar"])
        assertEquals("@bool/kid_page_light_bars", page["android:windowLightNavigationBar"])
        assertEquals("@bool/kid_page_nav_contrast", page["android:enforceNavigationBarContrast"])
        assertEquals("@style/KidPageAlertDialog", page["alertDialogTheme"])
        // §12.2 R3: the light twin's window ground is a colour with one value, for a starting window drawn under
        // the phone's own night mode - the same paper as the page then paints.
        assertEquals(inLook("kid_page_ground", true), resolve("kid_paper"))
        // The bars per look. At night light icons and the system's scrim behind a 3-button navigation bar - the
        // default, what Kalender had before the design (D2); on the paper dark icons and no scrim.
        fun bools(dir: String): Map<String, String> {
            val nodes = parse("$dir/bools_kid_page.xml").getElementsByTagName("bool")
            return (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
        }
        assertEquals(mapOf("kid_page_light_bars" to "false", "kid_page_nav_contrast" to "true"), bools("values"))
        assertEquals(mapOf("kid_page_light_bars" to "true", "kid_page_nav_contrast" to "false"), bools("values-notnight"))

        val overlay = styleItems("PageColors")
        assertEquals(
            setOf(
                "android:colorBackground", "android:textColor", "android:textColorPrimary", "android:textColorSecondary",
                "android:textColorHint", "colorAccent", "colorPrimary", "colorControlNormal", "colorControlActivated", "colorControlHighlight",
            ),
            overlay.keys,
        )
        assertTrue(overlay.values.all { it.startsWith("@color/kid_page_") })
        val dialog = styleItems("KidPageAlertDialog")
        val button = styleItems("KidPageDialogButton").getValue("android:textColor")
        assertEquals("@style/KidPageDialogButton", dialog["buttonBarButtonStyle"])
        val window = dialog.getValue("android:windowBackground")
        val solid = parse("drawable/${window.removePrefix("@drawable/")}.xml").getElementsByTagName("solid").item(0) as Element
        assertEquals(dialog["android:colorBackground"], solid.getAttributeNS("http://schemas.android.com/apk/res/android", "color"))
        for (day in listOf(false, true)) {
            val look = if (day) "Lys" else "Mørk"
            val ground = inLook(overlay.getValue("android:colorBackground"), day)
            for (key in listOf(
                "android:textColor", "android:textColorPrimary", "android:textColorSecondary", "android:textColorHint",
                "colorAccent", "colorControlNormal", "colorControlActivated",
            )) {
                val ratio = contrast(inLook(overlay.getValue(key), day), ground)
                assertTrue("$look: PageColors $key: $ratio", ratio >= 4.5)
            }
            val panel = inLook(dialog.getValue("android:colorBackground"), day)
            assertEquals(panel, inLook(dialog.getValue("colorBackgroundFloating"), day))
            for (ink in listOf(
                dialog.getValue("android:textColorPrimary"), dialog.getValue("android:textColor"), dialog.getValue("android:textColorSecondary"),
                dialog.getValue("colorAccent"), dialog.getValue("colorControlActivated"), button,
            )) {
                val ratio = contrast(inLook(ink, day), panel)
                assertTrue("$look: dialog $ink on $panel: $ratio", ratio >= 4.5)
            }
        }
        // In Mørk the page's dialog is KidAlertDialog, colour by colour.
        val today = styleItems("KidAlertDialog")
        for ((key, value) in dialog.filterValues { it.startsWith("@color/") }) {
            assertEquals(key, resolve(today.getValue(key)), inLook(value, false))
        }
        assertEquals(resolve(styleItems("KidDialogButton").getValue("android:textColor")), inLook(button, false))
    }

    /** Design 78 §4.2: a calendar's dot is a graphic - 3:1 or more on a tile and on the ground, in both looks. */
    @Test
    fun `a calendar's dot stands off the tile and the ground in both looks`() {
        val dayTable = mapOf(
            CalendarColor.SKY to 0x3A76B0, CalendarColor.FOREST to 0x3C8650, CalendarColor.SUN to 0xA87414,
            CalendarColor.BERRY to 0xC24E48, CalendarColor.SEA to 0x2B8580, CalendarColor.LAVENDER to 0x9455A2,
            CalendarColor.SAND to 0x8C7650, CalendarColor.SLATE to 0x6C6C7A, CalendarColor.OWN to 0xC2622C,
        )
        assertEquals(CalendarColor.entries.toSet(), dayTable.keys)
        for (color in CalendarColor.entries) {
            assertEquals(color.name, dayTable.getValue(color), color.dayArgb and 0xFFFFFF)
            assertEquals(color.name, color.argb, color.argb(night = true))
            assertEquals(color.name, color.dayArgb, color.argb(night = false))
            for (day in listOf(false, true)) {
                val dot = "#%06X".format(color.argb(night = !day) and 0xFFFFFF)
                for (under in listOf("kid_page_tile", "kid_page_ground")) {
                    val ratio = contrast(dot, inLook(under, day))
                    assertTrue("${color.name} on $under, ${if (day) "Lys" else "Mørk"}: $ratio", ratio >= 3.0)
                }
            }
        }
        // The kid's own calendar: the accent at night, as before.
        assertEquals(resolve("kid_accent").uppercase(), "#%06X".format(CalendarColor.OWN.argb and 0xFFFFFF))
    }
}
