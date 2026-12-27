package com.scroop.app.repo

import com.scroop.app.repo.scruple.formatScruples
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrupleBalanceUnitTest {

    @Test
    fun `scruples keep every grain and drop trailing zeros`() {
        mapOf(
            0L to "0",
            1L to "0.00000001",
            100_000L to "0.001",
            150_000_000L to "1.5",
            123_456_789_012_345_678L to "1,234,567,890.12345678"
        ).forEach { (grains, expected) ->
            assertEquals(expected, formatScruples(grains, Locale.US))
        }
    }

    @Test
    fun `tapping switches between grains and scruples`() {
        assertEquals(ScrupleBalanceUnit.SCRUPLES, ScrupleBalanceUnit.GRAINS.next())
        assertEquals(ScrupleBalanceUnit.GRAINS, ScrupleBalanceUnit.SCRUPLES.next())
    }

    @Test
    fun `labels are singular only for exactly one`() {
        assertEquals("grain", ScrupleBalanceUnit.GRAINS.label(1L))
        assertEquals("grains", ScrupleBalanceUnit.GRAINS.label(0L))
        assertEquals("scruple", ScrupleBalanceUnit.SCRUPLES.label(100_000_000L))
        assertEquals("scruples", ScrupleBalanceUnit.SCRUPLES.label(150_000_000L))
    }
}
