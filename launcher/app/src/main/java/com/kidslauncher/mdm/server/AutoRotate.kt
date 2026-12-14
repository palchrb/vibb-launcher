package com.kidslauncher.mdm.server

/*
 * The kid's "Roter skjermen" (design 157 §3.1, docs/design/157-screen-rotation.md at the monorepo root) - pure, no
 * Android imports, tested in AutoRotateTest. QuickControls reads the phone and writes; KidSettingsActivity and
 * Snarveier render.
 *
 * Android's own auto-rotate for the whole phone (`Settings.System.ACCELEROMETER_ROTATION`), nothing of Vibb's. Written
 * with the "Modify system settings" app-op the setup already asks for; without it the row shows the phone's state,
 * read-only. Not a restriction: the override, the pause and the parent's bit going off change nothing.
 */

/** What the row shows: whether auto-rotate is on and whether a tap may change it. */
data class AutoRotateRow(val on: Boolean, val writable: Boolean)

/** The row from the phone's state: the key's value (`null` = missing or unreadable, which reads as off, Android's
 * own default for the key) and `Settings.System.canWrite` (`null` = unreadable, not writable). */
fun autoRotateRow(accelerometer: Int?, writable: Boolean?): AutoRotateRow =
    AutoRotateRow(on = accelerometer == 1, writable = writable == true)
