package me.vibb.music.logic

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/*
 * Volume in a Sonos group (design 53 §2.12; the user's answer to Q1, 2026-10-21: "Volum i en gruppe burde ideelt
 * sett kunne styres både sammen og individuelt"). Ours, not vibb's (vibb's volume is the coordinator room's own).
 * The group's value is the mean of its rooms; a group move is the same delta for every room, each clamped to 0..100
 * and to the parents' cap per room - never Sonos' `SetGroupVolume`, which scales the proportions on the speaker and
 * knows no cap per room. Pure; GroupVolumeTest.
 */

/** The group's value: the mean of its rooms' volumes, rounded; null without any. */
fun groupMean(volumes: Collection<Int>): Int? = if (volumes.isEmpty()) null else (volumes.sum().toDouble() / volumes.size).roundToInt()

/**
 * One room moved by [delta] (§2.12): 0..100, never set above the parents' [cap] (1..99, else none) - a raise leaves a
 * room already at or above the cap where it is (a louder volume set elsewhere is never pulled down by a raise, 26a
 * §5.3), a lower clamps to the cap like every set of ours.
 */
fun roomMove(volume: Int, delta: Int, cap: Int?): Int {
    val c = cap?.takeIf { it in 1..99 }
    if (delta >= 0 && c != null && volume >= c) return volume
    val v = (volume + delta).coerceIn(0, 100)
    return if (c != null) minOf(v, c) else v
}

/**
 * The "Begge"/"Alle" slider, the system's slider (§2.12): from the volumes as they were when the drag began ([base],
 * uid -> volume) to the group value [newMean] - the same delta for every room, each clamped ([roomMove]), so dragging
 * back within one drag restores the balance. Empty without a base.
 */
fun groupMove(base: Map<String, Int>, newMean: Int, cap: Int?): Map<String, Int> {
    val mean = groupMean(base.values) ?: return emptyMap()
    val delta = newMean.coerceIn(0, 100) - mean
    return base.mapValues { (_, v) -> roomMove(v, delta, cap) }
}

/** A volume key on a group (§2.12): [delta] (±3) to each room from its own [current] volume, each clamped. */
fun groupStep(current: Map<String, Int>, delta: Int, cap: Int?): Map<String, Int> = current.mapValues { (_, v) -> roomMove(v, delta, cap) }

/*
 * Design 152 §5.3 (the owner, 2026-12-01: the app follows what is done right on the speaker): one verdict per room for
 * every source of its volume - the socket's push, the 60 s aux read, the read before a key press, a member's read - by
 * time against our own last set as it went out ([VolumeAt] `sent`, stamped in the actor right before the SetVolume).
 * A value equal to our last set confirms it whenever it comes; another within [VOLUME_HOLD_MS] of it is a step on its
 * way (vibb's hold), remembered, not taken; anything else newer is the room's value - when it differs from the base, a
 * change made outside the app. Ours, not vibb's (vibb's base is its own last set over any read). Pure; GroupVolumeTest.
 */

/**
 * Design 152 §5.4 (the owner's measurement, 2026-12-01: members 5 and 3 -> group volume 4): the speaker's group value
 * [group] isn't the mean of the rooms' volumes we know ([known]) - neither its floor nor its ceiling, so Sonos' rounding is
 * never a difference. Nothing known: no evidence.
 */
fun groupVolumeDiffers(group: Int, known: Collection<Int>): Boolean {
    if (known.isEmpty()) return false
    val mean = known.sum().toDouble() / known.size
    return group < floor(mean).toInt() || group > ceil(mean).toInt()
}

/** vibb's hold: a value other than our last set within this of its sending is "in between" (33 while 36 is held). */
const val VOLUME_HOLD_MS = 3_000L

/** A volume [value] at [at] (the elapsed clock: an event's receipt, a read's time, a set's sending). */
data class VolumeAt(val value: Int, val at: Long)

/** What one value from the speaker is to the room's verdict. */
enum class VolumeVerdict {
    /** Our own last set's value: confirmed (whenever it comes). */
    CONFIRMED,

    /** Another value within the hold of our set: remembered as the hold's last, not taken. */
    BETWEEN,

    /** Older than our last set or than the value already taken: says nothing. */
    STALE,

    /** The room's value from now on. */
    TAKEN,
}

/** One room's volume as the speaker said it (§5.3): the value taken ([seen], at its time) and the hold's last in-between value ([held]). */
data class RoomVolumeState(val seen: VolumeAt? = null, val held: VolumeAt? = null)

/** A verdict: the room's new [state], the [verdict], and whether the room's base moved by a change made outside the app ([outside]). */
data class VolumeFact(val state: RoomVolumeState, val verdict: VolumeVerdict, val outside: Boolean = false)

/** §5.3: the speaker's [value] at [at] against our last set as it went out ([sent]; null: none this session). */
fun volumeFact(state: RoomVolumeState, sent: VolumeAt?, value: Int, at: Long): VolumeFact {
    val v = value.coerceIn(0, 100)
    val seen = state.seen
    if (sent != null && v == sent.value) {
        val taken = if (seen == null || at >= seen.at) VolumeAt(v, at) else seen
        val held = state.held?.takeIf { it.at > at }
        return VolumeFact(RoomVolumeState(taken, held), VolumeVerdict.CONFIRMED)
    }
    if ((sent != null && at < sent.at) || (seen != null && at < seen.at)) return VolumeFact(state, VolumeVerdict.STALE)
    if (sent != null && at - sent.at < VOLUME_HOLD_MS) return VolumeFact(state.copy(held = VolumeAt(v, at)), VolumeVerdict.BETWEEN)
    val before = volumeBase(null, sent, state, at)
    return VolumeFact(RoomVolumeState(VolumeAt(v, at), null), VolumeVerdict.TAKEN, outside = before != null && before != v)
}

/**
 * §5.3, the end of a hold ([now] at or past [sent]'s + [VOLUME_HOLD_MS]): the last value seen during it that nothing
 * confirmed is taken - an outside change made inside the hold is never lost. A held value older than a newer set of
 * ours (or than a value taken since) is dropped. Null: nothing held, or the hold isn't over yet.
 */
fun holdEnd(state: RoomVolumeState, sent: VolumeAt?, now: Long): VolumeFact? {
    val held = state.held ?: return null
    if (sent == null || held.at < sent.at) return VolumeFact(state.copy(held = null), VolumeVerdict.STALE)
    if (now - sent.at < VOLUME_HOLD_MS) return null
    val seen = state.seen
    if (seen != null && seen.at > held.at) return VolumeFact(state.copy(held = null), VolumeVerdict.STALE)
    return VolumeFact(RoomVolumeState(held, null), VolumeVerdict.TAKEN, outside = held.value != sent.value)
}

/**
 * §5.3, the base of the next press, the slider, the group mean and "Begge"/"Alle": a press's value while it is unsent
 * ([queued]); during a hold our set; else the newest of our set and the speaker's value by time. Null: nothing known.
 */
fun volumeBase(queued: Int?, sent: VolumeAt?, state: RoomVolumeState, now: Long): Int? {
    if (queued != null) return queued
    val seen = state.seen
    return when {
        sent == null -> seen?.value
        now - sent.at < VOLUME_HOLD_MS -> sent.value
        seen != null && seen.at > sent.at -> seen.value
        else -> sent.value
    }
}

/**
 * §5.3, the cap (26a §5.3 unchanged): the base when it is our own - a press, or our last set not outranked by another
 * value the speaker said since - else null. Only such a base is ever pulled down to a lower cap; an outside value never.
 */
fun ownVolumeBase(queued: Int?, sent: VolumeAt?, state: RoomVolumeState, now: Long): Int? {
    if (queued != null) return queued
    val s = sent ?: return null
    val seen = state.seen
    val ours = now - s.at < VOLUME_HOLD_MS || seen == null || seen.at <= s.at || seen.value == s.value
    return s.value.takeIf { ours }
}
