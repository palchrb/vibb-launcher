package com.kidslauncher.mdm.places

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design 159 D3 (L8, L-5): the places slot on the JVM. */
class PlacesSlotTest {
    @Test
    fun `tryWithSlot while held is busy, withSlot waits for the holder or times out`() = runBlocking {
        val slot = PlacesSlot()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = async {
            slot.tryWithSlot {
                entered.complete(Unit)
                release.await()
                "series"
            }
        }
        entered.await()
        assertNull("busy", slot.tryWithSlot { "teach" })
        assertNull("the wait timed out", slot.withSlot(50) { "sync" })
        val waiting = async { slot.withSlot(10_000) { "sync" } }
        release.complete(Unit)
        assertEquals("series", holder.await()?.value)
        assertEquals("sync", waiting.await()?.value)
        // Free again; a block's own null is told apart from busy.
        val free = slot.tryWithSlot<String?> { null }
        assertTrue(free != null && free.value == null)
    }

    @Test
    fun `a throw inside either frees the slot`() = runBlocking {
        val slot = PlacesSlot()
        runCatching { slot.tryWithSlot { error("boom") } }
        runCatching { slot.withSlot(1_000) { error("boom") } }
        assertEquals(1, slot.tryWithSlot { 1 }?.value)
        assertEquals(2, slot.withSlot(1_000) { 2 }?.value)
        // Code QA L1: a wait that wins the lock always frees it, however short the bound.
        repeat(50) { slot.withSlot(1) { } }
        assertEquals(3, slot.tryWithSlot { 3 }?.value)
    }
}
