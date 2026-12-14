package com.kidslauncher.mdm.places

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Design 159 D3 (`docs/design/159-zone-detection-without-google.md`): one places slot. Every own scan-and-GPS run - the
 * sync's attempt, the moving series' attempt and the teaching fix - runs in it, so two never share the scans, the
 * Apple asks, the readings or the GPS-vs-Wi-Fi state. Pure (no Android imports), tested in PlacesSlotTest.
 */

/** What ran in the slot: [value], the block's own answer (which may be `null`). */
class SlotRun<out R>(val value: R)

/** A slot over a kotlinx [Mutex]; each call frees it in its own `finally`, so no caller holds the lock by hand. */
class PlacesSlot {
    private val mutex = Mutex()

    /** The sync's attempt: waits up to [waitMs] for a running holder, then runs [block]; `null` when the wait timed out
     * (nothing ran). The wait alone is bounded - the block runs to its own end. */
    suspend fun <R> withSlot(waitMs: Long, block: suspend () -> R): SlotRun<R>? {
        // The lock taken counts, not the timeout's answer: a timeout racing a won lock would otherwise leak it.
        var got = false
        withTimeoutOrNull(waitMs) {
            mutex.lock()
            got = true
        }
        if (!got) return null
        try {
            return SlotRun(block())
        } finally {
            mutex.unlock()
        }
    }

    /** The series' attempt and the teaching fix: [block] only when the slot is free now; `null` when it is held (busy). */
    suspend fun <R> tryWithSlot(block: suspend () -> R): SlotRun<R>? {
        if (!mutex.tryLock()) return null
        try {
            return SlotRun(block())
        } finally {
            mutex.unlock()
        }
    }

    companion object {
        /** The phone's one slot. */
        val places = PlacesSlot()

        /** D3: the sync waits this long for a running series attempt or teaching fix (70 s by their timeout). */
        const val SYNC_WAIT_MS = 75_000L
    }
}
