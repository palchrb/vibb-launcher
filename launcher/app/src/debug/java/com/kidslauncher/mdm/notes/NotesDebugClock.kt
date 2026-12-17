package com.kidslauncher.mdm.notes

/** Design 162 §13: the debug build's offset on the notes' clock ([ParentNotesStore.now]), set by
 * [ParentNotesDebugReceiver] for the 06:00 row (E2). Midnight and zones use the emulator's real clock. */
internal object NotesDebugClock {
    @Volatile
    var offset: Long = 0L

    fun offsetMs(): Long = offset
}
