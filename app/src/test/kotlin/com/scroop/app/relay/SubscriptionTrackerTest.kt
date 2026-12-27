package com.scroop.app.relay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionTrackerTest {
    @Test fun `wallet backup checks get through to a busy relay`() {
        val relay = "wss://busy"
        val tracker = SubscriptionTracker()
        repeat(SubscriptionTracker.SOFT_CAP) { tracker.track(relay, "other-$it") }
        assertFalse(tracker.hasCapacity(relay, "other-more"))
        assertTrue(tracker.hasCapacity(relay, "relay-status-scruple-1"))
        assertTrue(tracker.hasCapacity(relay, "wallet-backup-scruple-1"))
    }
}
