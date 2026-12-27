package com.scroop.app.repo

import com.scroop.app.repo.TransactionStatus.COMPLETED
import com.scroop.app.repo.TransactionStatus.FAILED
import com.scroop.app.repo.TransactionStatus.PENDING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SparkExtrasTest {
    private val usdb = StablecoinBalance.USDB_IDENTIFIER

    @Test fun `USDB is shown in dollars`() {
        assertEquals("$15.77 in USDB", StablecoinBalance.of(usdb, "15766673", 6)?.label)
        assertEquals("$3 in USDB", StablecoinBalance.of(usdb, "3000000", 6)?.label)
        assertEquals("$0.000001 in USDB", StablecoinBalance.of(usdb, "1", 6)?.label)
    }

    @Test fun `nothing held and unknown tokens are left out`() {
        assertNull(StablecoinBalance.of(usdb, "0", 6))
        assertNull(StablecoinBalance.of("btkn1lookalike", "15766673", 6))
    }

    @Test fun `on-chain status is believed unless it has been pending for days`() {
        val day = 86_400L
        assertEquals(PENDING, onchainStatus(PENDING, timestamp = 0, now = day))
        assertEquals(COMPLETED, onchainStatus(PENDING, timestamp = 0, now = 4 * day))
        assertEquals(FAILED, onchainStatus(FAILED, timestamp = 0, now = 4 * day))
        assertEquals(COMPLETED, onchainStatus(COMPLETED, timestamp = 0, now = 1))
    }

    @Test
    fun `a zero is only believed after the first sync`() {
        assertNull(knownBalance(0, synced = false))
        assertEquals(0L, knownBalance(0, synced = true))
    }

    @Test
    fun `a balance from an earlier session shows before the first sync`() {
        assertEquals(21_000L, knownBalance(21_000, synced = false))
        assertEquals(21_000L, knownBalance(21_000, synced = true))
    }
}
