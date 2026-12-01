package me.vibb.music.sonos

import me.vibb.music.logic.VolumeAt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/*
 * Design 152 §5.3 (QA M2): our own SetVolumes, recorded right before each goes out - in the room's actor
 * (`SonosTransport.volume`, the start's cap inside the play job, a ramp's steps and its restore, a joiner's cap), in the
 * members' sender (`RoomVolumes`) and in a "+" job's cap (`GroupVerbs`) - so the controller's verdict on main compares a
 * value the speaker says with the set as it went out, never with when it was pressed: a press queued behind a busy actor
 * or the start's cap before its result reaches main is still ours. One per process (`SonosHome`); any thread writes,
 * main reads. Ours, not vibb's.
 */
class OwnVolumes(private val clock: () -> Long) {
    /** One set: its [value], when it went out ([at], the elapsed clock), and its order among all sets ([seq]). */
    data class Sent(val value: Int, val at: Long, val seq: Long) {
        val volumeAt: VolumeAt get() = VolumeAt(value, at)
    }

    private val sets = ConcurrentHashMap<String, Sent>()
    private val counter = AtomicLong()

    /** The order of the last set recorded (a controller ignores what came before its own start, a follow or a drop). */
    val seq: Long get() = counter.get()

    /** Our own [value] goes out to [uid] now. */
    fun sent(uid: String, value: Int, at: Long = clock()) {
        sets[uid] = Sent(value.coerceIn(0, 100), at, counter.incrementAndGet())
    }

    /** Our last set of [uid], or null. */
    fun of(uid: String): Sent? = sets[uid]
}
