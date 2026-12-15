package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/*
 * Design 161 §5: the screen time history on the wire (`contracts/core/screen_time.json`, `ScreenTimeContractTest`).
 * ServerJson leaves defaults out, so the lists have none: a day always carries `groups` and `apps`.
 */

/** One app of a day: a package or one of Vibb's own screens (`vibb:home` ..., no label), its seconds. */
@Serializable
data class ScreenApp(val pkg: String, val label: String? = null, val s: Long)

/** One app group of a day: its id and seconds. */
@Serializable
data class ScreenGroup(val id: Long, val s: Long)

/** A day (`ScreenDay`): the phone's local date, the unlocked screen-on seconds, its groups, its 20 longest apps of at
 * least a minute, and the rest (`other_s`: the other apps and "no app"). */
@Serializable
data class ScreenDay(
    val day: String,
    val totalS: Long,
    val groups: List<ScreenGroup>,
    val apps: List<ScreenApp>,
    val otherS: Long,
)

/** `POST /api/devices/screen-time`: 1-8 days, oldest first. */
@Serializable
data class ScreenDaysBody(val days: List<ScreenDay>)

/** The answer for one posted day: stored, or refused with a `reason` (`too_old`, `future`, `invalid`). */
@Serializable
data class ScreenDayAnswer(val day: String, val stored: Boolean, val reason: String? = null)

/** The answer: one entry per posted day, in its order. */
@Serializable
data class ScreenDaysAnswer(val days: List<ScreenDayAnswer> = emptyList())
