package me.vibb.music.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design 53 §2.12 (the user's answer to Q1): a group's volume - together and per room, the parents' cap per room. Design
 * 152 §5.3: one verdict by time for every source of a room's volume.
 */
class GroupVolumeTest {
    @Test
    fun `the group's value is the mean of its rooms`() {
        assertEquals("the sketch's board 4", 45, groupMean(listOf(55, 35)))
        assertEquals(51, groupMean(listOf(50, 51)))
        assertNull(groupMean(emptyList()))
    }

    @Test
    fun `a group move adds the same delta to every room from the drag's base, each clamped to 0-100 and the cap`() {
        val base = mapOf("stua" to 55, "kjokken" to 35)
        assertEquals("up 10", mapOf("stua" to 65, "kjokken" to 45), groupMove(base, 55, cap = null))
        assertEquals("with the cap 60 Stua never goes above it, Kjøkken still rises", mapOf("stua" to 60, "kjokken" to 45), groupMove(base, 55, cap = 60))
        assertEquals("dragging back within the drag restores the balance", base, groupMove(base, 45, cap = 60))
        assertEquals("a room at 0 stays at 0 on a lower", mapOf("stua" to 15, "kjokken" to 0), groupMove(base, 5, cap = null))
        assertEquals(mapOf("stua" to 100, "kjokken" to 90), groupMove(base, 100, cap = null))
    }

    @Test
    fun `a room at the cap stays there while the others rise, and a louder one set elsewhere is never pulled down by a raise`() {
        assertEquals(mapOf("stua" to 60, "kjokken" to 43), groupStep(mapOf("stua" to 60, "kjokken" to 40), 3, cap = 60))
        assertEquals("above the cap (the Sonos app's): a raise leaves it", mapOf("stua" to 80, "kjokken" to 43), groupStep(mapOf("stua" to 80, "kjokken" to 40), 3, cap = 60))
        assertEquals("a lower is our own set: clamped to the cap like every set of ours", mapOf("stua" to 60, "kjokken" to 37), groupStep(mapOf("stua" to 80, "kjokken" to 40), -3, cap = 60))
    }

    @Test
    fun `a key press is 3 to each room from its own volume`() {
        assertEquals(mapOf("stua" to 58, "kjokken" to 38), groupStep(mapOf("stua" to 55, "kjokken" to 35), 3, cap = null))
        assertEquals(mapOf("stua" to 52, "kjokken" to 0), groupStep(mapOf("stua" to 55, "kjokken" to 2), -3, cap = null))
    }

    @Test
    fun `one room alone is just that room - the controller keeps the lone room's own rule`() {
        assertEquals(mapOf("stua" to 40), groupMove(mapOf("stua" to 55), 40, cap = null))
        assertEquals("a cap outside 1-99 is none (as volumeTarget)", 100, roomMove(98, 3, cap = 100))
        assertEquals(emptyMap<String, Int>(), groupMove(emptyMap(), 40, cap = null))
    }

    // -- design 152 §5.3: one verdict for every source --

    private val ours30 = VolumeAt(30, 1_000)

    @Test
    fun `d152 a value equal to our set confirms whenever it comes, another within the hold is in between, after it taken`() {
        val s0 = RoomVolumeState()
        val between = volumeFact(s0, ours30, 27, 1_500)
        assertEquals(VolumeVerdict.BETWEEN, between.verdict)
        assertEquals(VolumeAt(27, 1_500), between.state.held)
        assertEquals("the base stays ours in the hold", 30, volumeBase(null, ours30, between.state, 1_600))
        val confirmed = volumeFact(between.state, ours30, 30, 1_700)
        assertEquals(VolumeVerdict.CONFIRMED, confirmed.verdict)
        assertNull("a confirm ends what the hold remembered", confirmed.state.held)
        assertEquals("late, still a confirm", VolumeVerdict.CONFIRMED, volumeFact(s0, ours30, 30, 60_000).verdict)
        val outside = volumeFact(s0, ours30, 15, 1_000 + VOLUME_HOLD_MS)
        assertEquals(VolumeVerdict.TAKEN, outside.verdict)
        assertTrue(outside.outside)
        assertEquals(15, volumeBase(null, ours30, outside.state, 1_000 + VOLUME_HOLD_MS))
        assertEquals("older than our set: says nothing", VolumeVerdict.STALE, volumeFact(s0, ours30, 15, 900).verdict)
        assertEquals("older than the value taken: says nothing", VolumeVerdict.STALE, volumeFact(outside.state, ours30, 40, 3_000).verdict)
        assertFalse("the first value with nothing of ours is no outside change", volumeFact(s0, null, 20, 5).outside)
    }

    @Test
    fun `d152 the hold's end takes its last unconfirmed value, never one a newer set of ours replaced`() {
        val held = volumeFact(RoomVolumeState(), ours30, 15, 1_200).state
        assertNull("not over yet", holdEnd(held, ours30, 2_000))
        val end = holdEnd(held, ours30, 1_000 + VOLUME_HOLD_MS)!!
        assertEquals(VolumeVerdict.TAKEN, end.verdict)
        assertTrue("an outside change inside the hold is never lost", end.outside)
        assertEquals(VolumeAt(15, 1_200), end.state.seen)
        assertEquals(15, volumeBase(null, ours30, end.state, 5_000))
        assertEquals("a newer set of ours went out after it", VolumeVerdict.STALE, holdEnd(held, VolumeAt(33, 1_500), 9_000)!!.verdict)
        assertNull("nothing held", holdEnd(RoomVolumeState(), ours30, 9_000))
    }

    @Test
    fun `d152 the base - a press first, our set in its hold, else the newest by time - and only our own base is capped`() {
        val read = RoomVolumeState(seen = VolumeAt(15, 70_000))
        assertEquals("a press on its way", 42, volumeBase(42, ours30, read, 80_000))
        assertEquals("the aux read newer than our set", 15, volumeBase(null, ours30, read, 80_000))
        assertEquals("our set newer than the read", 30, volumeBase(null, ours30, RoomVolumeState(seen = VolumeAt(15, 500)), 80_000))
        assertNull(volumeBase(null, null, RoomVolumeState(), 1))
        assertNull("a newer outside value is never ours to pull down", ownVolumeBase(null, ours30, read, 80_000))
        assertEquals("confirmed: still ours", 30, ownVolumeBase(null, ours30, RoomVolumeState(seen = VolumeAt(30, 70_000)), 80_000))
        assertEquals(30, ownVolumeBase(null, ours30, RoomVolumeState(), 80_000))
        assertNull(ownVolumeBase(null, null, read, 80_000))
    }

    @Test
    fun `d152 the group's value differs from the mean we know only outside Sonos' rounding (measured 5 and 3 - 4)`() {
        assertFalse(groupVolumeDiffers(4, listOf(5, 3)))
        assertFalse("4.5 rounds either way", groupVolumeDiffers(4, listOf(5, 4)))
        assertFalse(groupVolumeDiffers(5, listOf(5, 4)))
        assertTrue(groupVolumeDiffers(3, listOf(5, 4)))
        assertTrue("a member turned down in the Sonos app", groupVolumeDiffers(20, listOf(30, 35)))
        assertFalse("nothing known: no evidence", groupVolumeDiffers(20, emptyList()))
    }
}
