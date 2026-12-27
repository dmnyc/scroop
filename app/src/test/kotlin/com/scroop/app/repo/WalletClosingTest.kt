package com.scroop.app.repo

import com.scroop.app.repo.scruple.WalletClosing
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletClosingTest {

    @Test
    fun `disconnecting closes without deleting`() {
        val closing = WalletClosing()
        closing.begin(delete = false)
        assertTrue(closing.isClosing)
        assertFalse(closing.isDeleting)
        closing.finish(delete = false)
        assertFalse(closing.isClosing)
    }

    @Test
    fun `deleting during a disconnect stays closed until both finish`() {
        val closing = WalletClosing()
        closing.begin(delete = false)
        closing.begin(delete = true)
        closing.finish(delete = false)
        assertTrue(closing.isClosing)
        assertTrue(closing.isDeleting)
        closing.finish(delete = true)
        assertFalse(closing.isClosing)
        assertFalse(closing.isDeleting)
    }
}
