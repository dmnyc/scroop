package com.scroop.app.repo.scruple

import android.content.Context
import android.util.Log
import com.scroop.app.repo.scruple.ScrupleRepository.Companion.DEFAULT_FEDERATION_URL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import money.scruple.ecash.FederationInfo
import money.scruple.ecash.Grains
import money.scruple.ecash.MeltSpeed
import money.scruple.ecash.MeltSubmission
import money.scruple.ecash.MintProgress
import money.scruple.ecash.MintQuote
import money.scruple.ecash.MintQuoteState
import money.scruple.ecash.MintReceipt
import money.scruple.ecash.OpenOrCreateResult
import money.scruple.ecash.ReceiveReceipt
import money.scruple.ecash.RecoverySummary
import money.scruple.ecash.RestoredWallet
import money.scruple.ecash.ScrupleAddress
import money.scruple.ecash.ScrupleMnemonic
import money.scruple.ecash.ScrupleNetwork
import money.scruple.ecash.ScrupleToken
import money.scruple.ecash.ScrupleWallet
import money.scruple.ecash.SendReceipt
import money.scruple.ecash.WalletSnapshot
import money.scruple.ecash.android.ScrupleAndroidWallet

/** 1 XSL = 100,000,000 grains (the federation's default unit scale). */
const val GRAINS_PER_XSL = 100_000_000L

/**
 * Format a grain amount for display with thousands separators, e.g.
 * 1000000 -> "1,000,000 grains". Scroop shows raw grains rather than XSL
 * decimals: tip amounts are small fractions of an XSL and read far
 * better as whole grains.
 */
fun formatGrains(grains: Long): String =
    "%,d".format(grains) + if (grains == 1L) " grain" else " grains"

/**
 * Unitless compact grain count for tight icon-column badges (e.g. notification rows),
 * matching Bitcoin zap's short numeric layout: 500 -> "500", 1_000 -> "1k",
 * 1_500 -> "1.5k", 100_000 -> "100k", 1_000_000 -> "1M".
 */
fun formatGrainsCompact(grains: Long): String = when {
    grains >= 1_000_000_000L -> formatCompactScaled(grains / 1_000_000_000.0, "B")
    grains >= 1_000_000L -> formatCompactScaled(grains / 1_000_000.0, "M")
    grains >= 1_000L -> formatCompactScaled(grains / 1_000.0, "k")
    else -> grains.toString()
}

/**
 * Compact grain count for note action bars, e.g. 500 -> "500 gr",
 * 1_000 -> "1k gr", 1_500 -> "1.5k gr", 100_000 -> "100k gr", 1_000_000 -> "1M gr".
 */
fun formatGrainsShort(grains: Long): String = "${formatGrainsCompact(grains)} gr"

private fun formatCompactScaled(scaled: Double, suffix: String): String {
    val rounded = kotlin.math.round(scaled * 10.0) / 10.0
    return if (rounded % 1.0 == 0.0) {
        "${rounded.toLong()}$suffix"
    } else {
        String.format(java.util.Locale.US, "%.1f%s", rounded, suffix)
    }
}

/**
 * App-facing wrapper around the Scruple SIP-0002 eCash SDK
 * (`money.scruple:scruple-cash-android`).
 *
 * One [ScrupleWallet] per Nostr account: the SDK stores wallet state under
 * `filesDir/scruple-ecash/<walletName>` with a hardware-Keystore-encrypted passphrase, and
 * this repository names that directory after the network and account pubkey (`mainnet_<pubkey>`)
 * so switching accounts swaps wallets and upgrading from testnet never collides with legacy
 * testnet wallet files. New wallets auto-join [DEFAULT_FEDERATION_URL] (the default mainnet mint),
 * which makes Scruple a zero-config default wallet.
 *
 * All SDK calls are suspend functions run on [ioDispatcher] (`Dispatchers.IO`) and serialized
 * through [operationGate]. Running UniFFI async calls off `Dispatchers.Main.immediate` avoids a
 * re-entrant deadlock in UniFFI's `RustFuture::wake` when two wallet calls contend on the
 * underlying Rust mutex (and keeps Argon2id wallet saves + fsync off the UI thread).
 */
class ScrupleRepository(
    private val context: Context,
    pubkeyHex: String? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    companion object {
        private const val TAG = "ScrupleRepo"

        /** Default (mainnet) federation shipped with Scroop and advertised via `kind:10022`. */
        const val DEFAULT_FEDERATION_URL = "https://scruple.grownostr.org"

        /** Active Scruple network for Scroop's built-in eCash wallet and tips. */
        val NETWORK: ScrupleNetwork = ScrupleNetwork.MAINNET

        private const val PREFS_BASE = "wisp_scruple_mainnet_"
    }

    private var prefsName = pubkeyHex?.let { PREFS_BASE + it } ?: PREFS_BASE
    private val prefs
        get() = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    private val operationGate = ScrupleOperationGate(ioDispatcher)
    private val mirrorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var snapshotJob: Job? = null

    /** Quote ids already recorded as deposits, so a re-watched flow doesn't double-log. */
    private val mintedRecorded = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile
    private var wallet: ScrupleWallet? = null

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _snapshot = MutableStateFlow<WalletSnapshot?>(null)
    /** Live wallet snapshot (balances, federations, pending ops), or null while closed. */
    val snapshot: StateFlow<WalletSnapshot?> = _snapshot.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _depositClaimed = MutableSharedFlow<ClaimedDeposit>(extraBufferCapacity = 16)
    /** Emitted whenever an L1 deposit is minted — either via active watch or passive recovery. */
    val depositClaimed: SharedFlow<ClaimedDeposit> = _depositClaimed.asSharedFlow()

    private val _isCheckingPending = MutableStateFlow(false)
    /** True while actively polling/recovering pending L1 deposits or interrupted operations. */
    val isCheckingPending: StateFlow<Boolean> = _isCheckingPending.asStateFlow()

    private val _blockedMintQuotes = MutableStateFlow<Map<String, MintClaimFailureKind>>(emptyMap())
    /**
     * Pending deposit `quoteId`s that failed with a terminal owner-auth or legacy-unbound error
     * (`HTTP 401 / 1007 MINT_AUTH_FAILED` or pre-upgrade `claim_pubkey == None`) and require
     * operator-assisted recovery rather than repeated automatic retries.
     */
    val blockedMintQuotes: StateFlow<Map<String, MintClaimFailureKind>> = _blockedMintQuotes.asStateFlow()

    private val pendingMonitor = ScruplePendingMonitor(
        scope = mirrorScope,
        hasActiveWork = {
            (wallet?.state?.value ?: _snapshot.value)?.hasActivePendingWork(
                blockedQuoteIds = _blockedMintQuotes.value.keys
            ) == true
        },
        runCheck = { recoverPending() },
    )

    /** App-side transaction log (the SDK keeps none): see [ScrupleTxHistory]. */
    val history = ScrupleTxHistory(context)

    /** Recorded wallet operations, newest first. */
    val transactions: StateFlow<List<ScrupleTx>> get() = history.entries

    init {
        history.reload(pubkeyHex)
    }

    /** This wallet's SQIsign Round-3 L1 public key (166 hex chars) — advertised via `kind:10022`. */
    val sqisignPubkeyHex: String? get() = wallet?.sqisignPubkeyHex

    /** Federation ids currently joined, for `#u` tip subscriptions and `kind:10022` `mint` tags. */
    val joinedFedIds: List<String>
        get() = (wallet?.state?.value ?: _snapshot.value)?.federations?.map { it.federationId } ?: emptyList()

    /**
     * Joined federations formatted for `kind:10022` `mint` tags. Reads directly from the
     * SDK's `StateFlow.value` when attached so callers right after [openOrCreate] or
     * [joinFederation] never observe a stale pre-join [_snapshot].
     */
    val advertisedMints: List<com.scroop.app.nostr.ScrupleMintEntry>
        get() = (wallet?.state?.value ?: _snapshot.value)?.federations?.mapNotNull { fed ->
            fed.guardianUrls.firstOrNull()?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { url ->
                com.scroop.app.nostr.ScrupleMintEntry(fed.federationId, url)
            }
        } ?: emptyList()

    /** Federation `swap_fee_grains` for a joined federation, or null if not joined / unknown. */
    fun swapFeeGrains(federationId: String): Long? =
        (wallet?.state?.value ?: _snapshot.value)?.federations
            ?.firstOrNull { it.federationId.equals(federationId, ignoreCase = true) }
            ?.info?.swapFee?.value

    /** Spendable unspent balance in grains on a specific joined federation. */
    fun balanceForFederation(federationId: String): Long =
        (wallet?.state?.value ?: _snapshot.value)?.balances
            ?.firstOrNull { it.federationId.equals(federationId, ignoreCase = true) }
            ?.unspent?.value ?: 0L

    val balance: Grains? get() = (wallet?.state?.value ?: _snapshot.value)?.totalUnspent

    fun reload(pubkeyHex: String?) {
        if (_isConnected.value) return
        prefsName = pubkeyHex?.let { PREFS_BASE + it } ?: PREFS_BASE
        history.reload(pubkeyHex)
    }

    /** True when a wallet directory already exists on this device for the current account. */
    fun hasWallet(): Boolean = ScrupleAndroidWallet.exists(context, walletName())

    /**
     * Open the account's wallet, creating a fresh 24-word wallet on first launch and joining
     * [DEFAULT_FEDERATION_URL] when it has no federations yet. Returns the mnemonic only when
     * the wallet was just created (the caller should prompt for backup).
     */
    suspend fun openOrCreate(): String? = withWalletLock {
        wallet?.let { existing ->
            attach(existing)
            return@withWalletLock null
        }
        try {
            when (val result = ScrupleAndroidWallet.openOrCreate(context, NETWORK, walletName())) {
                is OpenOrCreateResult.Created -> {
                    Log.i(TAG, "Created new Scruple wallet")
                    attach(result.wallet)
                    ensureDefaultFederation(result.wallet)
                    result.mnemonic
                }
                is OpenOrCreateResult.Opened -> {
                    attach(result.wallet)
                    ensureDefaultFederation(result.wallet)
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "openOrCreate failed", e)
            _lastError.value = e.message ?: "Failed to open Scruple wallet"
            throw e
        }
    }

    /** Restore the account's wallet from a 24-word mnemonic, scanning the given federation URLs. */
    suspend fun restore(mnemonic: String, federationUrls: List<String>): RestoredWallet = withWalletLock {
        val fedUrls = federationUrls.filter { it.isNotBlank() }.ifEmpty { listOf(DEFAULT_FEDERATION_URL) }
        val result = ScrupleAndroidWallet.restore(context, NETWORK, mnemonic.trim(), fedUrls, walletName())
        attach(result.wallet)
        result
    }

    suspend fun validateMnemonic(phrase: String): Boolean = withContext(Dispatchers.Default) {
        ScrupleMnemonic.validate(phrase)
    }

    /** Join a federation by guardian gateway URL (validates quorum + federation_id in the SDK). */
    suspend fun joinFederation(url: String): FederationInfo = withWalletLock {
        val w = requireWallet()
        val info = w.joinFederation(url.trim().trimEnd('/'))
        _snapshot.value = w.state.value
        info
    }

    /** Join [url] only if [fedId] is not already joined, serialized with other wallet ops. */
    suspend fun ensureFederationJoined(fedId: String, url: String) = withWalletLock {
        val w = requireWallet()
        val alreadyJoined = w.state.value.federations.any { it.federationId.equals(fedId, ignoreCase = true) }
        if (!alreadyJoined) {
            w.joinFederation(url.trim().trimEnd('/'))
            _snapshot.value = w.state.value
        }
    }

    /** Send a bearer `scashA...` token worth [amount] (recipient claims with no key setup). */
    suspend fun send(amount: Grains, memo: String = "", federationId: String? = null): SendReceipt = withWalletLock {
        val receipt = requireWallet().send(amount, memo, federationId)
        history.record(ScrupleTxKind.SENT, amount.value, memo, federationId)
        receipt
    }

    /** Lock [amount] to a recipient SQIsign pubkey — the payment half of a Scruple Tip. */
    suspend fun sendP2pk(
        amount: Grains,
        receiverPubkeyHex: String,
        federationId: String? = null,
        nostrRecipient: String? = null
    ): SendReceipt = withWalletLock {
        val receipt = requireWallet().sendP2pk(amount, receiverPubkeyHex, federationId = federationId)
        history.record(
            ScrupleTxKind.TIP_SENT,
            amount.value,
            federationId = federationId,
            counterpartyPubkey = nostrRecipient
        )
        receipt
    }

    /**
     * Lock [amount] to a recipient SQIsign pubkey with a SIP-0002 §3.7 `scruple-ecash-context-v1`
     * attributed note secret bound to `(contextHashHex, note_index = 0, saltHex)`.
     */
    suspend fun sendP2pkWithContext(
        amount: Grains,
        receiverPubkeyHex: String,
        contextHashHex: String,
        saltHex: String,
        federationId: String? = null,
        nostrRecipient: String? = null
    ): SendReceipt = withWalletLock {
        val receipt = requireWallet().sendP2pkWithContext(
            amount = amount,
            receiverPubkeyHex = receiverPubkeyHex,
            contextHashHex = contextHashHex,
            saltHex = saltHex,
            federationId = federationId
        )
        history.record(
            ScrupleTxKind.TIP_SENT,
            amount.value,
            federationId = federationId,
            counterpartyPubkey = nostrRecipient
        )
        receipt
    }

    /** Claim an incoming token (bearer or P2PK-locked to this wallet) with mandatory swap-on-receipt. */
    suspend fun receive(token: String, isTip: Boolean = false, tipperPubkey: String? = null): ReceiveReceipt =
        withWalletLock {
            Log.i(TAG, "receive: token prefix=${token.take(12)}… len=${token.length} tip=$isTip")
            try {
                val receipt = requireWallet().receive(token)
                Log.i(TAG, "receive ok: ${receipt.note.amount.value} grains (fed=${receipt.note.federationId.take(12)})")
                history.record(
                    if (isTip) ScrupleTxKind.TIP_RECEIVED else ScrupleTxKind.RECEIVED,
                    receipt.note.amount.value,
                    federationId = receipt.note.federationId,
                    counterpartyPubkey = if (isTip) tipperPubkey else null
                )
                receipt
            } catch (e: Exception) {
                Log.e(TAG, "receive failed", e)
                throw e
            }
        }

    suspend fun requestMintQuote(amount: Grains, federationId: String? = null): MintQuote = withWalletLock {
        val w = requireWallet()
        val quote = w.requestMintQuote(amount, federationId)
        _snapshot.value = w.state.value
        pendingMonitor.notifyWorkChanged()
        quote
    }

    /** Poll a single L1 deposit quote against the federation, updating the persisted snapshot. */
    suspend fun pollMintQuote(quoteId: String, federationId: String? = null): MintQuote = withWalletLock {
        val w = requireWallet()
        val quote = w.pollMintQuote(quoteId, federationId)
        if (!quote.isPendingForUi()) {
            clearBlockedMintQuote(quoteId)
        }
        _snapshot.value = w.state.value
        pendingMonitor.notifyWorkChanged()
        quote
    }

    /** Claim eCash notes for a `PAID` deposit quote, recording history and notifying observers once. */
    suspend fun mintQuote(quoteId: String, federationId: String? = null): MintReceipt = withWalletLock {
        val w = requireWallet()
        val receipt = try {
            w.mint(quoteId, federationId)
        } catch (e: Exception) {
            classifyMintClaimFailure(e)?.let { kind ->
                markBlockedMintQuote(quoteId, kind)
                pendingMonitor.notifyWorkChanged()
            }
            throw e
        }
        clearBlockedMintQuote(quoteId)
        _snapshot.value = w.state.value
        recordMintedDeposit(
            quoteId = quoteId,
            amountGrains = receipt.note.amount.value,
            federationId = receipt.note.federationId.ifBlank { federationId },
        )
        receipt
    }

    /**
     * Stream deposit progress for a mint quote; the note is minted automatically when paid.
     *
     * Every SDK call runs through [operationGate] on [ioDispatcher] while releasing the lock
     * between polls, so watching a deposit never deadlocks with concurrent tips or recovery.
     */
    fun watchMintQuote(
        quoteId: String,
        federationId: String? = null,
        pollIntervalMs: Long = 5_000L,
    ): Flow<MintProgress> = flow {
        while (currentCoroutineContext().isActive) {
            val quote = pollMintQuote(quoteId, federationId)
            when (quote.state) {
                MintQuoteState.UNPAID -> emit(MintProgress.WaitingForPayment(quote))
                MintQuoteState.SEEN_MEMPOOL -> {
                    if (quote.confirmations > 0) {
                        emit(
                            MintProgress.Confirming(
                                confirmations = quote.confirmations,
                                requiredConfirmations = quote.requiredConfirmations,
                                quote = quote,
                            )
                        )
                    } else {
                        emit(MintProgress.SeenInMempool(quote))
                    }
                }
                MintQuoteState.PAID -> {
                    emit(MintProgress.Paid(quote))
                    emit(MintProgress.Minting(quote))
                    val receipt = mintQuote(quoteId, federationId)
                    emit(MintProgress.Minted(receipt))
                    return@flow
                }
                MintQuoteState.ISSUED -> {
                    emit(MintProgress.AlreadyIssued(quote))
                    return@flow
                }
                MintQuoteState.EXPIRED -> {
                    emit(MintProgress.Expired(quote))
                    return@flow
                }
                MintQuoteState.DOUBLE_SPEND_DETECTED -> {
                    emit(MintProgress.DoubleSpendDetected(quote))
                    return@flow
                }
            }
            delay(pollIntervalMs)
        }
    }

    /** Withdraw eCash to a Scruple L1 Bech32m address. */
    suspend fun melt(address: String, amount: Grains, federationId: String? = null): MeltSubmission = withWalletLock {
        val submission = requireWallet().melt(address.trim(), amount, MeltSpeed.BATCHED, federationId = federationId)
        history.record(ScrupleTxKind.WITHDRAW, amount.value, address.trim(), federationId)
        submission
    }

    fun isValidL1Address(address: String): Boolean = ScrupleAddress.isValid(address.trim(), NETWORK)

    /** The wallet's 24-word recovery phrase. Keep on screen only — never in logs or relays. */
    suspend fun mnemonic(): String = withWalletLock { requireWallet().mnemonic() }

    suspend fun refresh() = withWalletLock {
        try {
            wallet?.refresh()
        } catch (e: Exception) {
            Log.w(TAG, "refresh failed: ${e.message}")
        }
    }

    /**
     * Replay interrupted sends/mints/receives/melts and auto-mint any newly `PAID` L1 deposits
     * (including deposits confirmed while the app was closed or backgrounded).
     */
    suspend fun recoverPending(): RecoverySummary? = withWalletLock {
        val w = wallet ?: return@withWalletLock null
        _isCheckingPending.value = true
        try {
            val beforeSnap = w.state.value
            val beforeNoteIds = beforeSnap.notes.map { it.id }.toSet()
            val beforeQuotesById = beforeSnap.pendingMints.associateBy { it.quoteId }
            val beforeUnspent = beforeSnap.totalUnspent.value

            val summary = w.recoverPending()
            val afterSnap = w.state.value
            _snapshot.value = afterSnap

            if (summary.errors.isNotEmpty()) {
                Log.w(TAG, "recoverPending errors: ${summary.errors.joinToString("; ")}")
            }
            reconcileBlockedMintQuotes(
                recoveryErrors = summary.errors,
                recoveredMints = summary.recoveredMints,
                afterPendingMints = afterSnap.pendingMints,
            )
            if (summary.totalRecoveredCount > 0) {
                Log.i(
                    TAG,
                    "Recovered ${summary.totalRecoveredCount} pending ops " +
                        "(mints=${summary.recoveredMints.size}, sends=${summary.recoveredSends.size}, " +
                        "receives=${summary.recoveredReceives.size}, melts=${summary.recoveredMelts.size})"
                )
            }

            val unrecordedMints = summary.recoveredMints.filter { mintedRecorded.add(it) }
            if (unrecordedMints.isNotEmpty()) {
                val hadOtherRecoveries = summary.recoveredSends.isNotEmpty() ||
                    summary.recoveredReceives.isNotEmpty() ||
                    summary.recoveredMelts.isNotEmpty()
                val deposits = extractRecoveredDeposits(
                    recoveredQuoteIds = unrecordedMints,
                    hadOtherRecoveries = hadOtherRecoveries,
                    beforeNoteIds = beforeNoteIds,
                    afterNotes = afterSnap.notes,
                    beforeQuotesById = beforeQuotesById,
                    fallbackDeltaGrains = (afterSnap.totalUnspent.value - beforeUnspent).coerceAtLeast(0L),
                )
                for (deposit in deposits) {
                    history.record(
                        ScrupleTxKind.DEPOSIT,
                        deposit.amountGrains,
                        "L1 deposit",
                        deposit.federationId,
                    )
                    _depositClaimed.tryEmit(deposit)
                }
            }

            summary
        } catch (e: Exception) {
            Log.w(TAG, "recoverPending failed: ${e.message}")
            null
        } finally {
            _isCheckingPending.value = false
        }
    }

    /**
     * Actively check pending deposits now: runs [recoverPending] to mint any `PAID` quotes,
     * and when [pollQuoteStates] is true, refreshes confirmation status (`SEEN_MEMPOOL` /
     * `confirmations` / `EXPIRED`) for remaining open quotes so the Deposit UI stays live.
     *
     * Returns any non-fatal error messages encountered (empty on full success).
     */
    suspend fun checkPendingDepositsNow(pollQuoteStates: Boolean = false): List<String> {
        val errors = linkedSetOf<String>()
        val summary = recoverPending()
        if (summary != null) {
            summary.errors.forEach { err ->
                errors.add(formatRecoveryErrorForUser(err))
            }
        }
        if (pollQuoteStates) {
            val openQuotes = (_snapshot.value?.pendingMints ?: emptyList()).filter { it.isPendingForUi() }
            for (quote in openQuotes) {
                try {
                    val updated = pollMintQuote(quote.quoteId, quote.federationId)
                    if (updated.state == MintQuoteState.PAID) {
                        val blocked = _blockedMintQuotes.value[updated.quoteId]
                        if (blocked != null) {
                            errors.add(blocked.userMessage())
                        } else {
                            mintQuote(updated.quoteId, updated.federationId ?: quote.federationId)
                        }
                    }
                } catch (e: Exception) {
                    val msg = formatMintErrorForUser(e, "Could not check deposit ${quote.quoteId.take(8)}")
                    Log.w(TAG, "pollMintQuote(${quote.quoteId}) failed: ${e.message ?: msg}")
                    errors.add(msg)
                }
            }
        }
        return errors.toList()
    }

    /** Notify the passive deposit monitor that the app moved to the background. */
    fun onAppPause() {
        pendingMonitor.onAppPause()
    }

    /**
     * Notify the passive deposit monitor that the app returned to the foreground.
     * Triggers an immediate non-blocking check so deposits confirmed while away land automatically.
     */
    fun onAppResume() {
        pendingMonitor.onAppResume()
    }

    /** Schedule a non-blocking coalesced check for pending deposits and interrupted ops. */
    fun triggerPendingCheck(force: Boolean = false) {
        if (wallet != null) {
            pendingMonitor.triggerCheck(force = force)
        }
    }

    fun disconnect() {
        pendingMonitor.stop()
        snapshotJob?.cancel()
        snapshotJob = null
        wallet = null
        mintedRecorded.clear()
        _blockedMintQuotes.value = emptyMap()
        _isConnected.value = false
        _isCheckingPending.value = false
        _snapshot.value = null
    }

    /** Delete the wallet directory and prefs. The mnemonic must have been removed by the user first. */
    fun deleteWallet() {
        disconnect()
        val dir = ScrupleAndroidWallet.walletDir(context, walletName())
        runCatching { dir.deleteRecursively() }.onFailure { Log.e(TAG, "Failed to delete wallet dir", it) }
        prefs.edit().clear().apply()
        history.clear()
    }

    fun isSeedBackupAcknowledged(): Boolean = prefs.getBoolean("seed_backup_acked", false)

    fun setSeedBackupAcknowledged(acked: Boolean) {
        prefs.edit().putBoolean("seed_backup_acked", acked).apply()
    }

    /** Last `kind:10022` configuration signature confirmed published to at least one relay. */
    fun getLastPublishedProfileSignature(): String? = prefs.getString("published_profile_sig", null)

    fun setLastPublishedProfileSignature(sig: String) {
        prefs.edit().putString("published_profile_sig", sig).apply()
    }

    /** Inspect a `scashA...` token offline (strict BLAKE3 checksum + structure). Null if invalid. */
    fun inspectToken(token: String): money.scruple.ecash.TokenInfo? = ScrupleToken.inspectOrNull(token)

    /** Extract the first valid `scashA...` token from free-form text (clipboard, QR payload). */
    fun extractToken(text: String): String? = ScrupleToken.extractFromText(text)

    private fun walletName(): String {
        val pub = prefsName.removePrefix(PREFS_BASE)
        val base = if (pub.isBlank() || pub == prefsName) "default" else pub
        return "mainnet_$base"
    }

    /**
     * Runs a wallet SDK operation off any immediate dispatcher (such as `Dispatchers.Main.immediate`)
     * and serializes access across callers so concurrent operations never contend on UniFFI's
     * internal mutex from the UI thread or stall an earlier send's post-swap `refresh()`.
     */
    private suspend inline fun <T> withWalletLock(crossinline block: suspend () -> T): T =
        operationGate.run { block() }

    private fun requireWallet(): ScrupleWallet =
        wallet ?: throw IllegalStateException("Scruple wallet is not open")

    private fun markBlockedMintQuote(quoteId: String, kind: MintClaimFailureKind) {
        val current = _blockedMintQuotes.value
        if (current[quoteId] != kind) {
            _blockedMintQuotes.value = current + (quoteId to kind)
        }
    }

    private fun clearBlockedMintQuote(quoteId: String) {
        val current = _blockedMintQuotes.value
        if (quoteId in current) {
            _blockedMintQuotes.value = current - quoteId
        }
    }

    private fun reconcileBlockedMintQuotes(
        recoveryErrors: List<String>,
        recoveredMints: List<String>,
        afterPendingMints: List<MintQuote>,
    ) {
        val activePendingIds = afterPendingMints.filter { it.isPendingForUi() }.map { it.quoteId }.toSet()
        val updated = _blockedMintQuotes.value.toMutableMap()
        updated.keys.retainAll(activePendingIds)
        for (recovered in recoveredMints) {
            updated.remove(recovered)
        }
        for (errorLine in recoveryErrors) {
            val parsed = parseRecoveryMintError(errorLine) ?: continue
            updated[parsed.first] = parsed.second
        }
        if (updated != _blockedMintQuotes.value) {
            _blockedMintQuotes.value = updated.toMap()
            pendingMonitor.notifyWorkChanged()
        }
    }

    private fun recordMintedDeposit(quoteId: String, amountGrains: Long, federationId: String?) {
        if (mintedRecorded.add(quoteId)) {
            history.record(
                ScrupleTxKind.DEPOSIT,
                amountGrains,
                "L1 deposit",
                federationId,
            )
            _depositClaimed.tryEmit(
                ClaimedDeposit(
                    amountGrains = amountGrains,
                    quoteIds = listOf(quoteId),
                    federationId = federationId,
                )
            )
        }
    }

    private fun attach(w: ScrupleWallet) {
        if (wallet === w && _isConnected.value) return
        wallet = w
        _snapshot.value = w.state.value
        _isConnected.value = true
        _lastError.value = null
        // Mirror the SDK's reactive snapshot into our nullable flow.
        snapshotJob?.cancel()
        snapshotJob = mirrorScope.launch {
            w.state.collect {
                val prev = _snapshot.value?.totalUnspent?.value
                if (prev != it.totalUnspent.value) {
                    Log.i(TAG, "snapshot balance ${prev} -> ${it.totalUnspent.value} grains")
                }
                _snapshot.value = it
                if (it.hasActivePendingWork(blockedQuoteIds = _blockedMintQuotes.value.keys)) {
                    pendingMonitor.notifyWorkChanged()
                }
            }
        }
        pendingMonitor.start(runImmediately = false)
    }

    private suspend fun ensureDefaultFederation(w: ScrupleWallet) {
        if (w.state.value.federations.isEmpty()) {
            try {
                w.joinFederation(DEFAULT_FEDERATION_URL)
                _snapshot.value = w.state.value
                Log.i(TAG, "Joined default federation $DEFAULT_FEDERATION_URL")
            } catch (e: Exception) {
                // Non-fatal: the user can join from the wallet screen; balance stays 0.
                Log.w(TAG, "Could not join default federation: ${e.message}")
            }
        }
    }
}

/**
 * Serializes Scruple SDK operations on a non-immediate dispatcher ([Dispatchers.IO]).
 *
 * Moving off `Dispatchers.Main.immediate` prevents a re-entrant deadlock in UniFFI 0.29's
 * `RustFuture::wake` (which invokes Kotlin's continuation callback while holding a non-reentrant
 * `std::sync::Mutex<Scheduler>`) when concurrent calls contend on `FfiWallet`'s internal mutex,
 * and keeps Argon2id wallet saves + fsync off the UI thread.
 */
internal class ScrupleOperationGate(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val mutex = Mutex()

    suspend fun <T> run(block: suspend () -> T): T =
        withContext(dispatcher) {
            mutex.withLock {
                block()
            }
        }
}
