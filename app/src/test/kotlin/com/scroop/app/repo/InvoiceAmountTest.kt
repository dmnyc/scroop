package com.scroop.app.repo

import com.scroop.app.nostr.Bolt11
import com.scroop.app.nostr.InvoiceAmountCheck
import com.scroop.app.nostr.InvoiceMismatchException
import com.scroop.app.nostr.MadeUpInvoice
import com.scroop.app.nostr.Nip57
import com.scroop.app.nostr.NofferData
import com.scroop.app.nostr.NofferPricing
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.viewmodel.lightningAddressConfirmPage
import com.scroop.app.viewmodel.offerConfirmPage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app pays an invoice only when it is for exactly the amount asked for. Every invoice,
 * server and wallet here is made up, and nothing reaches the network.
 */
class InvoiceAmountTest {
    private val message = "The invoice amount didn't match. Nothing was paid."
    private val exact = MadeUpInvoice.exact
    private val address = "alice@lnurl.test"

    /** What the wallet was asked to pay. */
    private val paid = mutableListOf<String>()
    private val pay: suspend (String) -> Boolean = { paid += it; true }

    /** What the Lightning address server was asked for. */
    private val asked = mutableListOf<String>()

    private fun server(invoice: String, min: Long = 1_000, max: Long = 100_000_000_000) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            asked += url.encodedPath
            val body = if (url.encodedPath == "/pay") """{"pr":${JsonPrimitive(invoice)}}""" else
                """{"callback":"https://${url.host}/pay","allowsNostr":true,"minSendable":$min,"maxSendable":$max}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

    private fun assertRefused(name: String, result: Result<*>) {
        assertTrue("$name: ${result.exceptionOrNull()}", result.exceptionOrNull() is InvoiceMismatchException)
        assertEquals(name, message, result.exceptionOrNull()?.message)
        assertEquals("$name was paid", emptyList<String>(), paid)
    }

    // ---- the check itself -----------------------------------------------------

    @Test fun `an invoice for the amount passes in any usual form`() {
        for (invoice in listOf(exact, exact.uppercase(), "lightning:$exact", "LIGHTNING:${exact.uppercase()}", MadeUpInvoice.make("210000p"))) {
            assertTrue(invoice, InvoiceAmountCheck.passes(invoice, 21_000))
        }
    }

    @Test fun `any other invoice is refused`() {
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertFalse(name, InvoiceAmountCheck.passes(invoice, 21_000))
        }
        assertFalse(InvoiceAmountCheck.passes(MadeUpInvoice.make("0n"), 0))
        assertFalse(InvoiceAmountCheck.passes(exact, -21_000))
    }

    @Test fun `each unit is read exactly`() {
        val amounts = mapOf(
            "1m" to 100_000_000L, "2500u" to 250_000_000L, "210n" to 21_000L, "210010p" to 21_001L, "1" to 100_000_000_000L,
        )
        for ((amount, msats) in amounts) assertEquals(amount, msats, Bolt11.decode(MadeUpInvoice.make(amount))?.amountMsats)
        assertEquals(Bolt11.MAX_SATS, Bolt11.decode(MadeUpInvoice.make("21000000"))?.amountSats)
        for (amount in listOf("210001p", "21000001", "92233720368547758", "99999999999999999999")) {
            assertNull(amount, Bolt11.decode(MadeUpInvoice.make(amount)))
        }
        val none = Bolt11.decode(MadeUpInvoice.make(""))!!
        assertNull(none.amountMsats)
        assertNull(none.amountSats)
    }

    @Test fun `only an amount there can be is asked for`() {
        assertEquals(21_000L, InvoiceAmountCheck.askedMsats(21))
        for (sats in listOf(0L, -21L, Bolt11.MAX_SATS + 1, 18_446_744_073_709_552L, Long.MAX_VALUE)) {
            assertNull("$sats", InvoiceAmountCheck.askedMsats(sats))
        }
    }

    // ---- zaps and lightning addresses -----------------------------------------

    private val callback = "https://lnurl.test/pay"
    private val zapRequest = NostrEvent("", "a".repeat(64), 1, 9734, emptyList(), "", "")

    @Test fun `a zap gets only an invoice for its exact amount`() = runBlocking {
        for (sats in listOf(1L, 21L, 1_000L, 1_000_000L)) {
            val invoice = MadeUpInvoice.make("${sats * 10}n", hash = 'h')
            assertEquals(invoice, Nip57.fetchInvoice(callback, sats * 1000, zapRequest, server(invoice)).getOrThrow())
        }
        for ((name, invoice) in MadeUpInvoice.refused) {
            asked.clear()
            assertRefused(name, Nip57.fetchInvoice(callback, 21_000, zapRequest, server(invoice)))
            assertEquals("asked again: $name", 1, asked.size)
        }
    }

    @Test fun `asking for nothing asks nobody`() = runBlocking {
        for (msats in listOf(0L, -21_000L)) {
            assertRefused("$msats", Nip57.fetchInvoice(callback, msats, zapRequest, server(exact)))
            assertRefused("$msats", Nip57.fetchSimpleInvoice(callback, msats, server(exact)))
        }
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun `the wallet's confirm page opens only for the exact invoice`() = runBlocking {
        val page = lightningAddressConfirmPage(address, 21, server(exact)).getOrThrow()
        assertEquals(exact, page.invoice)
        assertEquals(21L, page.amountSats)
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertRefused(name, lightningAddressConfirmPage(address, 21, server(invoice)))
        }
        asked.clear()
        val range = lightningAddressConfirmPage(address, 21, server(exact, min = 50_000, max = 90_000))
        assertEquals("Amount out of range: 50-90 sats", range.exceptionOrNull()?.message)
        assertFalse("/pay" in asked)
    }

    // ---- offers ---------------------------------------------------------------

    private fun offer(pricing: NofferPricing, price: Long? = 21, currency: String? = null) =
        NofferData("c".repeat(64), "wss://relay.example.com", "jam", pricing, price, currency, "noffer1jam")

    private suspend fun payOffer(offer: NofferData, typed: Long?, invoice: String) =
        payOffer(offer, typed, { asked += "invoice"; invoice }, pay)

    @Test fun `an offer with a typed amount is paid exactly that`() = runBlocking {
        // The price the offer hints at doesn't matter once an amount is typed.
        val offer = offer(NofferPricing.SPONTANEOUS, price = 5)
        assertTrue(payOffer(offer, 21, exact) is OfferStep.Paid)
        assertEquals(listOf(exact), paid)
        assertEquals(offer.pubkey, ZapSender.getZapRecipient(Bolt11.decode(exact)!!.paymentHash!!))
        paid.clear()
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertRefused(name, runCatching { payOffer(offer, 21, invoice) })
            assertRefused(name, runCatching { offerConfirmPage(offer, 21, invoice, null) })
        }
        asked.clear()
        assertRefused("nothing", runCatching { payOffer(offer, 0, exact) })
        assertEquals(emptyList<String>(), asked)
        assertEquals(21L, offerConfirmPage(offer, 21, exact, null).amountSats)
    }

    @Test fun `an offer at the price shown is paid at once`() = runBlocking {
        for (currency in listOf(null, "", "sats", "SAT")) {
            paid.clear()
            val step = payOffer(offer(NofferPricing.FIXED, currency = currency), null, exact)
            assertTrue("$currency", step is OfferStep.Paid)
            assertEquals("$currency", listOf(exact), paid)
        }
    }

    @Test fun `an offer at another price asks first`() = runBlocking {
        val shown = mapOf(
            "another price" to offer(NofferPricing.FIXED, price = 20),
            "no price" to offer(NofferPricing.FIXED, price = null),
            "a price of nothing" to offer(NofferPricing.VARIABLE, price = 0),
            "another currency" to offer(NofferPricing.VARIABLE, currency = "USD"),
        )
        for ((name, offer) in shown) {
            paid.clear()
            assertEquals(name, OfferStep.Ask(OfferInvoice(exact, 21_000)), payOffer(offer, null, exact))
            assertEquals(name, emptyList<String>(), paid)
            payOfferInvoice(offer, OfferInvoice(exact, 21_000), pay)
            assertEquals(name, listOf(exact), paid)
        }
        paid.clear()
        for ((name, invoice) in MadeUpInvoice.otherAmounts) {
            val msats = Bolt11.decode(invoice)!!.amountMsats!!
            assertEquals(name, OfferStep.Ask(OfferInvoice(invoice, msats)), payOffer(offer(NofferPricing.FIXED), null, invoice))
        }
        assertEquals(emptyList<String>(), paid)
    }

    @Test fun `an offer's invoice without a readable amount is refused, not asked about`() = runBlocking {
        for ((name, invoice) in MadeUpInvoice.unreadable) {
            assertRefused(name, runCatching { payOffer(offer(NofferPricing.FIXED), null, invoice) })
            assertRefused(name, runCatching { offerConfirmPage(offer(NofferPricing.FIXED), null, invoice, null) })
        }
    }

    @Test fun `the user sees the invoice's own amount`() {
        // The confirm page shows whole sats, and never less than will be paid.
        val offer = offer(NofferPricing.FIXED)
        assertEquals(2_100_000L, offerConfirmPage(offer, null, MadeUpInvoice.make("21m"), null).amountSats)
        assertEquals(22L, offerConfirmPage(offer, null, MadeUpInvoice.make("210010p"), null).amountSats)
        val separator = java.text.DecimalFormatSymbols.getInstance().decimalSeparator
        assertEquals("21", formatMsatsAsSats(21_000))
        assertEquals("21${separator}001", formatMsatsAsSats(21_001))
        assertEquals("21${separator}5", formatMsatsAsSats(21_500))
    }
}
