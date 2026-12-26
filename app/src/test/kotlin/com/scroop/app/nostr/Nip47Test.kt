package com.scroop.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Nip47Test {

    @Test
    fun `explicit nulls in get_info are not read as text`() {
        val info = Nip47.parseResponseJson(
            """{"result_type":"get_info","error":null,"result":{"alias":null,"color":null,"pubkey":null,"network":null,"block_height":null,"methods":["pay_invoice",null]}}"""
        ) as Nip47.NwcResponse.NodeInfo
        assertNull(info.alias)
        assertNull(info.color)
        assertNull(info.pubkey)
        assertNull(info.network)
        assertNull(info.blockHeight)
        assertEquals(listOf("pay_invoice"), info.methods)
    }

    @Test
    fun `a wallet name is kept`() {
        val info = Nip47.parseResponseJson(
            """{"result_type":"get_info","result":{"alias":"My Hub","methods":[]}}"""
        ) as Nip47.NwcResponse.NodeInfo
        assertEquals("My Hub", info.alias)
    }

    @Test
    fun `explicit nulls in transactions fall back to defaults`() {
        val list = Nip47.parseResponseJson(
            """{"result_type":"list_transactions","result":{"transactions":[{"type":"incoming","description":null,"payment_hash":null,"amount":1000,"settled_at":null}]}}"""
        ) as Nip47.NwcResponse.ListTransactionsResult
        val tx = list.transactions.single()
        assertEquals("incoming", tx.type)
        assertNull(tx.description)
        assertEquals("", tx.paymentHash)
        assertEquals(1000L, tx.amount)
        assertNull(tx.settledAt)
    }

    @Test
    fun `explicit nulls in payments and errors fall back to defaults`() {
        val paid = Nip47.parseResponseJson(
            """{"result_type":"pay_invoice","result":{"preimage":null}}"""
        ) as Nip47.NwcResponse.PayInvoiceResult
        assertEquals("", paid.preimage)
        val error = Nip47.parseResponseJson(
            """{"result_type":"pay_invoice","error":{"code":null,"message":null}}"""
        ) as Nip47.NwcResponse.Error
        assertEquals("UNKNOWN", error.code)
        assertEquals("Unknown error", error.message)
    }
}
