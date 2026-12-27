package com.scroop.app.relay

import com.scroop.app.relay.OwnProfileReader.Companion.isComplete
import com.scroop.app.relay.OwnProfileReader.RelayRead
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnProfileReaderTest {
    private fun sent(write: Boolean = true) = RelayRead(write, done = true, found = true)
    private fun empty(write: Boolean = true) = RelayRead(write, done = true, found = false)
    private fun silent(write: Boolean = true) = RelayRead(write, done = false, found = false)

    @Test fun `silence is not an answer`() {
        assertFalse(isComplete(emptyList()))
        assertFalse(isComplete(listOf(silent(), silent(), silent(false))))
    }

    @Test fun `a found profile is trusted unless too many write relays are silent`() {
        assertTrue(isComplete(listOf(sent(), empty(), silent(false))))
        assertTrue(isComplete(listOf(sent(), silent())))
        assertTrue(isComplete(listOf(sent(false), sent(false), silent(), silent())))
        assertFalse(isComplete(listOf(sent(), silent(), silent())))
        // It sent something but was cut off before finishing.
        assertFalse(isComplete(listOf(RelayRead(true, done = false, found = true))))
    }

    @Test fun `no profile takes most relays to say so`() {
        assertTrue(isComplete(listOf(empty(), empty(), empty(false))))
        assertTrue(isComplete(listOf(empty(), silent(), empty(false))))
        assertFalse(isComplete(listOf(empty(), silent())))
        // The only relay the user saves to might have one.
        assertFalse(isComplete(listOf(silent(), empty(false), empty(false), empty(false))))
    }
}
