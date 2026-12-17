package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/*
 * Design 162 §5: the kid's ticks on the parents' notes on the wire (`contracts/core/parent_notes.json`,
 * `ParentNotesContractTest`).
 */

/** One tick: the note, the phone's date it is for (`YYYY-MM-DD`), its state, the phone's time of the change. */
@Serializable
data class ParentNoteTickPost(val note: Long, val day: String, val ticked: Boolean, val atMs: Long)

/** `POST /api/devices/parent-notes/ticks`: 1-20 ticks. */
@Serializable
data class ParentNoteTicksBody(val ticks: List<ParentNoteTickPost>)

/** The answer for one posted tick: stored, or refused with a `reason` (`gone`, `not_due`, `stale`, `invalid`). */
@Serializable
data class ParentNoteTickAnswer(val note: Long? = null, val day: String? = null, val stored: Boolean = false, val reason: String? = null)

/** The answer: one entry per posted tick, in its order. */
@Serializable
data class ParentNoteTicksAnswer(val ticks: List<ParentNoteTickAnswer> = emptyList())
