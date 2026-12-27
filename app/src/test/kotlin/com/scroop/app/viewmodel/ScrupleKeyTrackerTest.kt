package com.scroop.app.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrupleKeyTrackerTest {
    @Test
    fun tryAcquireExclusive_preventsConcurrentDuplicateAcquisitionForSameKey() {
        val tracker = ScrupleKeyTracker()
        assertTrue(tracker.tryAcquireExclusive("note-1"))
        assertEquals(setOf("note-1"), tracker.activeKeys.value)

        // Rapid second attempt for the same target is rejected
        assertFalse(tracker.tryAcquireExclusive("note-1"))
        // Distinct target succeeds
        assertTrue(tracker.tryAcquireExclusive("note-2"))
        assertEquals(setOf("note-1", "note-2"), tracker.activeKeys.value)

        // After releasing, the key can be acquired again
        tracker.release("note-1")
        assertEquals(setOf("note-2"), tracker.activeKeys.value)
        assertTrue(tracker.tryAcquireExclusive("note-1"))
        tracker.release("note-1")
        tracker.release("note-2")
        assertTrue(tracker.activeKeys.value.isEmpty())
    }
}
