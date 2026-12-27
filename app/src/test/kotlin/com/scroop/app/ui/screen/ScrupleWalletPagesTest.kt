package com.scroop.app.ui.screen

import money.scruple.ecash.MintQuoteState
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrupleWalletPagesTest {

    @Test
    fun `pages opened from settings go back to settings`() {
        listOf("federations", "showbackup", "restore", "delete").forEach {
            assertEquals(it, "settings", scrupleParentPage(it))
        }
    }

    @Test
    fun `settings and pages opened from home go back home`() {
        listOf("settings", "send", "receive", "onchain", "history").forEach {
            assertEquals(it, "home", scrupleParentPage(it))
        }
    }

    @Test
    fun `deposit and withdraw go back to on-chain funds`() {
        assertEquals("onchain", scrupleParentPage("deposit"))
        assertEquals("onchain", scrupleParentPage("withdraw"))
    }

    @Test
    fun `on-chain row puts stuck deposits ahead of pending ones`() {
        assertEquals("Deposit from or withdraw to L1", onChainSummary(pending = 0, blocked = 0))
        assertEquals("1 pending deposit", onChainSummary(pending = 1, blocked = 0))
        assertEquals("3 pending deposits", onChainSummary(pending = 3, blocked = 0))
        assertEquals("1 deposit needs attention", onChainSummary(pending = 3, blocked = 1))
    }

    @Test
    fun `only deposits seen on L1 and not yet credited count as on-chain`() {
        assertEquals(0L, onChainGrains(emptyList()))
        assertEquals(
            listOf(MintQuoteState.SEEN_MEMPOOL, MintQuoteState.PAID),
            listOf(
                MintQuoteState.UNPAID,
                MintQuoteState.SEEN_MEMPOOL,
                MintQuoteState.PAID,
                MintQuoteState.ISSUED
            ).filter(::isOnChain)
        )
    }
}
