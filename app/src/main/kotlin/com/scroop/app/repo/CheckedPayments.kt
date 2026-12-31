package com.scroop.app.repo

import com.scroop.app.nostr.Bolt11
import com.scroop.app.nostr.InvoiceAmountCheck
import com.scroop.app.nostr.InvoiceMismatchException
import com.scroop.app.nostr.NofferData
import java.math.BigDecimal

/**
 * Paying an offer for an amount the user chose or was shown. The offer's service makes the invoice.
 * Its amount is checked before the wallet sees it, and nothing is retried here.
 */

/** An invoice from an offer's service, and its own amount. */
internal data class OfferInvoice(val bolt11: String, val msats: Long)

internal sealed class OfferStep {
    data class Paid(val success: Boolean) : OfferStep()

    /** The amount isn't the one the user was shown, so they have to agree to it first. */
    data class Ask(val invoice: OfferInvoice) : OfferStep()
}

/**
 * The invoice an offer's service sent back, once its amount is known to be right:
 * exactly [typedSats] when the user typed an amount, and any readable amount when the
 * service sets the price. Throws [InvoiceMismatchException] otherwise.
 */
internal fun checkedOfferInvoice(bolt11: String, typedSats: Long?): OfferInvoice {
    val msats = InvoiceAmountCheck.msats(bolt11) ?: throw InvoiceMismatchException()
    if (typedSats != null && msats != InvoiceAmountCheck.askedMsats(typedSats)) throw InvoiceMismatchException()
    return OfferInvoice(bolt11, msats)
}

/** The price the offer shows, in millisats. Null when it shows none, or one in another currency. */
internal fun shownPriceMsats(offer: NofferData): Long? {
    val inSats = offer.currency.isNullOrBlank() || offer.currency.lowercase() in setOf("sat", "sats")
    return if (inSats) offer.price?.let(InvoiceAmountCheck::askedMsats) else null
}

/**
 * Pays an offer. [typedSats] is the amount the user typed, or null when the service sets the
 * price: then it is paid at once only for the price that was shown, and otherwise asked about.
 */
internal suspend fun payOffer(
    offer: NofferData,
    typedSats: Long?,
    requestInvoice: suspend () -> String,
    payInvoice: suspend (String) -> Boolean
): OfferStep {
    if (typedSats != null && InvoiceAmountCheck.askedMsats(typedSats) == null) throw InvoiceMismatchException()
    val invoice = checkedOfferInvoice(requestInvoice(), typedSats)
    if (typedSats == null && invoice.msats != shownPriceMsats(offer)) return OfferStep.Ask(invoice)
    return OfferStep.Paid(payOfferInvoice(offer, invoice, payInvoice))
}

/** Pays an invoice [payOffer] checked, or one the user agreed to. */
internal suspend fun payOfferInvoice(
    offer: NofferData,
    invoice: OfferInvoice,
    payInvoice: suspend (String) -> Boolean
): Boolean {
    // Map the payment hash to the offer's service pubkey so the wallet
    // transaction history resolves the payee, same as zaps.
    Bolt11.decode(invoice.bolt11)?.paymentHash?.let { ZapSender.persistRecipient(it, offer.pubkey) }
    return payInvoice(invoice.bolt11)
}

/** "21", or "21.5" for an amount that isn't in whole sats. */
internal fun formatMsatsAsSats(msats: Long): String =
    java.text.DecimalFormat("#,##0.###").format(BigDecimal.valueOf(msats, 3))
