package com.scroop.app.repo

/**
 * A stablecoin balance held next to the sats. Scroop doesn't convert to or send stablecoins, but
 * another app using the same recovery phrase can leave some in the wallet.
 */
data class StablecoinBalance(
    val ticker: String,
    /** Scaled by the token's decimals, at full precision. */
    val amount: String
) {
    /** "$15.77 in USDB" */
    val label: String get() = "$${TokenAmounts.compact(amount)} in $ticker"

    companion object {
        /** Anyone can issue a token called USDB, so it is recognized by its identifier. */
        const val USDB_IDENTIFIER = "btkn1xgrvjwey5ngcagvap2dzzvsy4uk8ua9x69k82dwvt5e7ef9drm9qztux87"

        /** Null when there is none of it, or the token isn't a stablecoin we know. */
        fun of(identifier: String, baseUnits: String, decimals: Int): StablecoinBalance? {
            if (identifier != USDB_IDENTIFIER || baseUnits.all { it == '0' }) return null
            return StablecoinBalance("USDB", TokenAmounts.scale(baseUnits, decimals))
        }
    }
}

/** An on-chain deposit that isn't part of the balance yet. */
data class PendingDeposit(
    val txid: String,
    val amountSats: Long,
    /** It has enough confirmations to be claimed. */
    val mature: Boolean,
    /** Why claiming it failed, or null if it hasn't. */
    val problem: String? = null
)

/**
 * The balance to show for what the SDK reports, or null while it can't be trusted. Before the first
 * sync the SDK reports zero for a wallet it hasn't loaded, with nothing to tell that apart from an
 * empty one. Any other amount is a real one, from this session or an earlier one.
 */
fun knownBalance(reportedMsats: Long, synced: Boolean): Long? =
    reportedMsats.takeIf { it != 0L || synced }

private const val PENDING_LIMIT_SECS = 3 * 24 * 60 * 60L

/**
 * Status to show for an on-chain payment. One made by another app on the same recovery phrase can
 * be reported as pending long after it confirmed, so after a few days that is no longer believed.
 */
fun onchainStatus(reported: TransactionStatus, timestamp: Long, now: Long): TransactionStatus =
    if (reported == TransactionStatus.PENDING && now - timestamp > PENDING_LIMIT_SECS) TransactionStatus.COMPLETED
    else reported
