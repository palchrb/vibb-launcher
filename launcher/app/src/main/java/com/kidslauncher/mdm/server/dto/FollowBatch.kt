package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** A batch's fixes at most (the server answers 400 above), and its body (413 above): 20 fixes always fit. */
const val FOLLOW_MAX_FIXES = 20
const val FOLLOW_BODY_MAX = 8 * 1024

/** The lengths a parent picks; the phone never runs one past the longest plus a minute (D2's cap). */
val FOLLOW_MINUTES = listOf(10, 30, 60)

/** The server takes a session's fixes this long after its end; the phone's queue drops older ones (D7, D8). */
const val FOLLOW_LATE_HOURS = 24

/** Design 167 §3: a batch of Følg's fixes, `POST /api/devices/follow` - the session it belongs to, 0-20 fixes in the
 * status report's shape (oldest first, `age_ms` included), and [searching] while the phone has no fix (an empty batch
 * every 30 s after 45 s without one, D6). Every key always sent. Pinned by `location_follow.json`. */
@Serializable
data class FollowBatch(
    val session: Long,
    val fixes: List<LocationReport>,
    val searching: Boolean,
)

/** The route's answer: `on` with the session's end, or `over` (the session ended, or isn't this phone's: 404). */
@Serializable
data class FollowAnswer(
    val state: String,
    val untilMs: Long? = null,
)
