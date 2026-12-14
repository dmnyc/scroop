package com.scroop.app.ui.component

import com.scroop.app.repo.ScrupleTipDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrupleTipGroupingTest {

    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val carol = "c".repeat(64)

    @Test
    fun `empty input yields empty list`() {
        assertTrue(groupScrupleTips(emptyList()).isEmpty())
    }

    @Test
    fun `single tip keeps message when present and empty when absent`() {
        val withMessage = groupScrupleTips(
            listOf(ScrupleTipDetail(alice, 10_000L, "  great post!  ", tipEventId = "1".repeat(64)))
        )
        assertEquals(1, withMessage.size)
        assertEquals(alice, withMessage[0].pubkey)
        assertEquals(10_000L, withMessage[0].totalGrains)
        assertEquals(1, withMessage[0].count)
        assertEquals("great post!", withMessage[0].primaryMessage)
        assertEquals("1".repeat(64), withMessage[0].firstTipEventId)

        val withoutMessage = groupScrupleTips(
            listOf(ScrupleTipDetail(bob, 5_000L, "   ", tipEventId = "2".repeat(64)))
        )
        assertEquals(1, withoutMessage.size)
        assertEquals("", withoutMessage[0].primaryMessage)
    }

    @Test
    fun `groups multiple tips by sender, sums grains, picks first non-blank message, and sorts descending`() {
        val groups = groupScrupleTips(
            listOf(
                ScrupleTipDetail(alice, 1_000L, "", tipEventId = "1".repeat(64)),
                ScrupleTipDetail(bob, 25_000L, "awesome", tipEventId = "2".repeat(64)),
                ScrupleTipDetail(alice, 50_000L, "first real msg", tipEventId = "3".repeat(64)),
                ScrupleTipDetail(alice, 2_000L, "second msg", tipEventId = "4".repeat(64)),
                ScrupleTipDetail(carol, 10_000L, "", tipEventId = "5".repeat(64)),
            )
        )

        assertEquals(listOf(alice, bob, carol), groups.map { it.pubkey })

        assertEquals(53_000L, groups[0].totalGrains)
        assertEquals(3, groups[0].count)
        assertEquals("first real msg", groups[0].primaryMessage)
        assertEquals("1".repeat(64), groups[0].firstTipEventId)

        assertEquals(25_000L, groups[1].totalGrains)
        assertEquals(1, groups[1].count)
        assertEquals("awesome", groups[1].primaryMessage)

        assertEquals(10_000L, groups[2].totalGrains)
        assertEquals(1, groups[2].count)
        assertEquals("", groups[2].primaryMessage)
    }
}
