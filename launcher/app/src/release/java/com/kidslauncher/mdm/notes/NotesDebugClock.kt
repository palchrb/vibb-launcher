package com.kidslauncher.mdm.notes

/** Design 162 §13: a release build's notes run on the wall clock alone (the debug twin moves it for the 06:00 row). */
internal object NotesDebugClock {
    fun offsetMs(): Long = 0L
}
