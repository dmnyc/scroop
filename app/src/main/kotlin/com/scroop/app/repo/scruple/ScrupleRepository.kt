package com.scroop.app.repo.scruple

import android.content.Context
import android.util.Log
import com.scroop.app.R
import com.scroop.app.repo.scruple.ScrupleRepository.Companion.DEFAULT_FEDERATION_URL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import money.scruple.ecash.RestoreSummary
import money.scruple.ecash.RestoredWallet
import money.scruple.ecash.ScrupleAddress
import money.scruple.ecash.ScrupleMnemonic
import money.scruple.ecash.ScrupleNetwork
import money.scruple.ecash.ScrupleToken
import money.scruple.ecash.ScrupleWallet
import money.scruple.ecash.SendReceipt
import money.scruple.ecash.WalletSnapshot
import money.scruple.ecash.android.ScrupleAndroidWallet
import java.io.File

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
 * Exact whole-coin amount without a unit, trailing zeros dropped, e.g.
 * 150_000_000 -> "1.5", 1 -> "0.00000001". BigDecimal keeps every grain.
 */
fun formatScruples(
    grains: Long,
    locale: java.util.Locale = java.util.Locale.getDefault()
): String = java.text.DecimalFormat(
    "#,##0.########",
    java.text.DecimalFormatSymbols.getInstance(locale)
).format(java.math.BigDecimal.valueOf(grains, 8))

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
 * Compact grain count for places without a Scruple icon to name the unit, e.g. 500 -> "500 gr",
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

    private val closing = WalletClosing()

    private val _walletExists = MutableStateFlow(false)
    /** Observable [hasWallet]. False as soon as a delete is requested. */
    val walletExists: StateFlow<Boolean> = _walletExists.asStateFlow()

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

    private val blockedMintQuoteTracker = BlockedMintQuoteTracker(
        onChanged = { notifyPendingWorkChanged() },
    )
    /**
     * Pending deposit `quoteId`s that failed with a terminal owner-auth or legacy-unbound error
     * (`HTTP 401 / 1007 MINT_AUTH_FAILED` or pre-upgrade `claim_pubkey == None`) and require
     * operator-assisted recovery rather than repeated automatic retries.
     */
    val blockedMintQuotes: StateFlow<Map<String, MintClaimFailureKind>> = blockedMintQuoteTracker.blocked

    private val pendingMonitor = ScruplePendingMonitor(
        scope = mirrorScope,
        hasActiveWork = {
            (wallet?.state?.value ?: _snapshot.value)?.hasActivePendingWork(
                blockedQuoteIds = blockedMintQuoteTracker.blockedIds
            ) == true
        },
        runCheck = { recoverPending() },
    )

    /** App-side transaction log (the SDK keeps none): see [ScrupleTxHistory]. */
    val history = ScrupleTxHistory(context)

    /** Recorded wallet operations, newest first. */
    val transactions: StateFlow<List<ScrupleTx>> get() = history.entries

    private val sentTokens = SentTokenStore(context)
    private val spentNoteChecker = SpentNoteChecker()

    init {
        history.reload(pubkeyHex)
        sentTokens.reload(pubkeyHex)
        updateWalletExists()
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
        sentTokens.reload(pubkeyHex)
        updateWalletExists()
    }

    /**
     * True when a wallet directory (or an interrupted restore backup) exists for the current account,
     * unless it is waiting to be deleted.
     */
    fun hasWallet(): Boolean {
        if (closing.isDeleting) return false
        val wName = walletName()
        return ScrupleAndroidWallet.exists(context, wName) || restoreBackupDir(wName).exists()
    }

    private fun updateWalletExists() {
        _walletExists.value = hasWallet()
    }

    /**
     * Open the account's wallet, creating a fresh 24-word wallet on first launch and joining
     * [DEFAULT_FEDERATION_URL] when it has no federations yet. Returns the mnemonic only when
     * the wallet was just created (the caller should prompt for backup).
     */
    suspend fun openOrCreate(): String? = withWalletLock {
        checkNotClosing()
        wallet?.let { existing ->
            attach(existing)
            return@withWalletLock null
        }
        val wName = walletName()
        reconcileOrphanedRestoreBackup(wName)
        try {
            when (val result = ScrupleAndroidWallet.openOrCreate(context, NETWORK, wName, autoRecover = false)) {
                is OpenOrCreateResult.Created -> {
                    Log.i(TAG, "Created new Scruple wallet")
                    attach(result.wallet)
                    ensureDefaultFederation(result.wallet)
                    result.mnemonic
                }
                is OpenOrCreateResult.Opened -> {
                    attach(result.wallet)
                    ensureDefaultFederation(result.wallet)
                    if (result.wallet.state.value.hasPendingOperations) {
                        recoverPendingLocked(result.wallet)
                    }
                    null
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "openOrCreate failed", e)
            _lastError.value = e.message ?: "Failed to open Scruple wallet"
            throw e
        }
    }

    /**
     * Restore the account's wallet from a 24-word BIP-39 mnemonic, scanning [federationUrls]
     * (defaulting to [DEFAULT_FEDERATION_URL]) via `/v1/restore` + `/v1/checkstate`, restoring
     * balance and populating recovered mint notes in [history].
     *
     * Safely backs up any existing wallet directory before replacing a different wallet and
     * rolls back automatically if no federation can be reached. When the phrase matches the
     * wallet already on this device, preserves local state and rescans the target federations.
     */
    suspend fun restoreFromMnemonic(
        mnemonic: String,
        federationUrls: List<String> = listOf(DEFAULT_FEDERATION_URL),
        onProgress: (String) -> Unit = {},
    ): ScrupleRestoreReport = withWalletLock {
        checkNotClosing()
        val words = normalizeMnemonicWords(mnemonic)
        if (words.size != 24) {
            throw IllegalArgumentException("Recovery phrase must be 24 words (entered ${words.size}).")
        }
        val normalized = words.joinToString(" ")
        if (!ScrupleMnemonic.validate(normalized)) {
            throw IllegalArgumentException("Invalid 24-word BIP-39 recovery phrase. Check spelling and word order.")
        }

        val fedUrls = federationUrls
            .mapNotNull(::normalizeFederationUrl)
            .distinctBy { it.lowercase() }
            .ifEmpty { listOf(DEFAULT_FEDERATION_URL) }

        val wName = walletName()
        reconcileOrphanedRestoreBackup(wName)
        val wDir = ScrupleAndroidWallet.walletDir(context, wName)
        val wasConnected = wallet != null

        // Check whether an existing on-device wallet already uses the exact same mnemonic.
        val existingMnemonic = wallet?.let { openWallet ->
            runCatching { openWallet.mnemonic() }.getOrNull()
        } ?: if (ScrupleAndroidWallet.exists(context, wName)) {
            val probed = runCatching {
                ScrupleAndroidWallet.open(context, NETWORK, wName, autoRecover = false)
            }.getOrNull()
            try {
                probed?.let { runCatching { it.mnemonic() }.getOrNull() }
            } finally {
                runCatching { probed?.close() }
            }
        } else {
            null
        }

        val isSameWallet = existingMnemonic != null && normalizeMnemonicPhrase(existingMnemonic) == normalized

        if (isSameWallet) {
            onProgress("Opening your wallet…")
            val openedHere = wallet == null
            val w = wallet ?: ScrupleAndroidWallet.open(context, NETWORK, wName, autoRecover = false)
            try {
                val summaries = mutableListOf<RestoreSummary>()
                val failed = LinkedHashMap<String, String>()
                val scannedFedIds = HashSet<String>()
                var firstError: Exception? = null

                // Scan all target URLs plus any already-joined federations.
                for (url in fedUrls) {
                    val host = formatFederationHost(url) ?: url
                    onProgress("Restoring your balance from $host…")
                    try {
                        val info = w.joinFederation(url)
                        if (scannedFedIds.add(info.federationId.lowercase())) {
                            summaries.add(w.restoreFederation(info.federationId))
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Restore scan failed for $url: ${e.message}")
                        if (firstError == null) firstError = e
                        failed[url] = e.message ?: "Could not reach federation"
                    }
                }
                for (fed in w.state.value.federations) {
                    val fedLower = fed.federationId.lowercase()
                    if (scannedFedIds.add(fedLower)) {
                        val host = formatFederationHost(fed.guardianUrls.firstOrNull()) ?: fed.federationId.take(12)
                        onProgress("Restoring your balance from $host…")
                        try {
                            summaries.add(w.restoreFederation(fed.federationId))
                        } catch (e: Exception) {
                            Log.w(TAG, "Restore scan failed for ${fed.federationId.take(12)}: ${e.message}")
                            if (firstError == null) firstError = e
                            failed[fed.guardianUrls.firstOrNull() ?: fed.federationId] = e.message ?: "Scan failed"
                        }
                    }
                }
                if (summaries.isEmpty()) {
                    throw firstError ?: IllegalStateException("Could not reach any Scruple federation to restore.")
                }

                val snap = w.refresh()
                attach(w)
                _snapshot.value = snap
                setSeedBackupAcknowledged(true)

                val addedMintTxs = recordRestoredMintNotes(snap)
                return@withWalletLock buildRestoreReport(
                    summaries = summaries,
                    snapshot = snap,
                    addedMintTxs = addedMintTxs,
                    failedFederations = failed,
                    replacedExistingWallet = false,
                )
            } catch (e: Exception) {
                if (openedHere && wallet !== w) {
                    runCatching { w.close() }
                }
                throw e
            }
        }

        // Replacing an existing wallet (or restoring onto a clean device):
        // stage the previous directory aside so any network/mint error rolls back cleanly.
        val hadExistingDir = wDir.exists()
        val backupDir: File? = if (hadExistingDir) restoreBackupDir(wName) else null

        pendingMonitor.stop()
        snapshotJob?.cancel()
        snapshotJob = null
        runCatching { wallet?.close() }
        wallet = null
        _isConnected.value = false
        _snapshot.value = null

        if (backupDir != null) {
            runCatching { backupDir.deleteRecursively() }
            if (!moveDirectory(wDir, backupDir)) {
                if (wasConnected) {
                    runCatching {
                        val reopened = ScrupleAndroidWallet.open(context, NETWORK, wName, autoRecover = false)
                        attach(reopened)
                    }
                }
                throw IllegalStateException("Could not back up existing Scruple wallet before restore.")
            }
        }

        var restoredWallet: ScrupleWallet? = null
        val summaries = mutableListOf<RestoreSummary>()
        val failed = LinkedHashMap<String, String>()
        val scannedFedIds = HashSet<String>()
        var firstError: Exception? = null

        val committedWallet: ScrupleWallet
        val committedSnap: WalletSnapshot
        try {
            for (url in fedUrls) {
                val host = formatFederationHost(url) ?: url
                onProgress("Restoring your balance from $host…")
                val current = restoredWallet
                if (current == null) {
                    try {
                        val res = ScrupleAndroidWallet.restore(context, NETWORK, normalized, listOf(url), wName)
                        restoredWallet = res.wallet
                        for (summary in res.summaries) {
                            scannedFedIds.add(summary.federationId.lowercase())
                            summaries.add(summary)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Restore bootstrap failed for $url: ${e.message}")
                        if (firstError == null) firstError = e
                        failed[url] = e.message ?: "Could not reach federation"
                        // Clean up any partial wallet dir created before trying the next URL.
                        runCatching { wDir.deleteRecursively() }
                    }
                } else {
                    try {
                        val info = current.joinFederation(url)
                        if (scannedFedIds.add(info.federationId.lowercase())) {
                            summaries.add(current.restoreFederation(info.federationId))
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Additional federation restore failed for $url: ${e.message}")
                        failed[url] = e.message ?: "Could not reach federation"
                    }
                }
            }

            committedWallet = restoredWallet
                ?: throw (firstError ?: IllegalStateException("Could not reach any Scruple federation to restore."))
            // Obtain the snapshot BEFORE mutating local prefs/history or deleting the backup dir.
            committedSnap = committedWallet.refresh()
        } catch (e: Exception) {
            runCatching { restoredWallet?.close() }
            runCatching { wDir.deleteRecursively() }
            if (backupDir != null && backupDir.exists()) {
                val rolledBack = moveDirectory(backupDir, wDir)
                if (!rolledBack) {
                    Log.e(TAG, "CRITICAL: failed to roll back wallet backup ${backupDir.name} -> ${wDir.name}")
                } else if (wasConnected) {
                    runCatching {
                        val previous = ScrupleAndroidWallet.open(context, NETWORK, wName, autoRecover = false)
                        attach(previous)
                    }.onFailure { reopenErr ->
                        Log.e(TAG, "Failed to re-open previous wallet after restore rollback", reopenErr)
                    }
                }
            }
            if (wallet == null) {
                _isConnected.value = false
                _snapshot.value = null
            }
            Log.e(TAG, "restoreFromMnemonic failed", e)
            throw e
        }

        // Point of no return: the new wallet is persisted and snapshotted.
        // Attach and update app-side metadata BEFORE deleting the staged backup directory.
        mintedRecorded.clear()
        blockedMintQuoteTracker.clearAll()
        prefs.edit()
            .remove("published_profile_sig")
            .putBoolean("seed_backup_acked", true)
            .apply()
        history.clear(keepUnclaimedTokens = true)

        attach(committedWallet)
        _snapshot.value = committedSnap
        val addedMintTxs = runCatching { recordRestoredMintNotes(committedSnap) }
            .onFailure { Log.w(TAG, "Failed to record restored mint notes in history: ${it.message}") }
            .getOrDefault(0)

        // Delete the previous wallet backup only after the restored wallet is attached.
        backupDir?.let { runCatching { it.deleteRecursively() } }

        Log.i(
            TAG,
            "Restored Scruple wallet: balance=${committedSnap.totalUnspent.value} grains, " +
                "unspentNotes=${summaries.sumOf { it.unspentNotesRestored }}, " +
                "hintsFound=${summaries.sumOf { it.totalHintsFound }}, " +
                "feds=${summaries.size}"
        )
        buildRestoreReport(
            summaries = summaries,
            snapshot = committedSnap,
            addedMintTxs = addedMintTxs,
            failedFederations = failed,
            replacedExistingWallet = hadExistingDir,
        )
    }

    /** Restore the account's wallet from a 24-word mnemonic, scanning the given federation URLs. */
    suspend fun restore(mnemonic: String, federationUrls: List<String>): RestoredWallet = withWalletLock {
        val fedUrls = federationUrls.filter { it.isNotBlank() }.ifEmpty { listOf(DEFAULT_FEDERATION_URL) }
        val result = ScrupleAndroidWallet.restore(context, NETWORK, mnemonic.trim(), fedUrls, walletName())
        attach(result.wallet)
        result
    }

    /**
     * Rescan a joined federation via `/v1/restore` + `/v1/checkstate`, recovering any unspent
     * notes derived from this wallet's 24-word seed and merging them into [history].
     */
    suspend fun restoreFederation(federationId: String): RestoreSummary = withWalletLock {
        val w = requireWallet()
        val summary = w.restoreFederation(federationId)
        val snap = w.refresh()
        _snapshot.value = snap
        recordRestoredMintNotes(snap, federationIdFilter = federationId)
        summary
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
        recordSent(ScrupleTxKind.SENT, amount, receipt, memo, federationId)
        receipt
    }

    /** Record a sent token or tip so that it can be followed until it is claimed. */
    private fun recordSent(
        kind: ScrupleTxKind,
        amount: Grains,
        receipt: SendReceipt,
        memo: String = "",
        federationId: String? = null,
        nostrRecipient: String? = null,
    ) {
        val id = "${System.nanoTime()}-${kind.name.lowercase()}"
        val info = inspectToken(receipt.token)
        // A tip is locked to its recipient, so there is nothing to copy again or take back.
        val saved = kind != ScrupleTxKind.SENT || try {
            sentTokens.save(id, receipt.token)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save the sent token", e)
            false
        }
        history.record(
            kind = kind,
            amountGrains = amount.value,
            memo = memo,
            federationId = federationId ?: info?.federationId,
            counterpartyPubkey = nostrRecipient,
            id = id,
            sentNotes = if (saved) info?.sentNotes().orEmpty() else emptyList(),
        )
    }

    /** The token sent in history entry [id], while it is unclaimed. */
    suspend fun sentToken(id: String): String? = withContext(ioDispatcher) {
        try {
            sentTokens.get(id)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read the sent token", e)
            null
        }
    }

    /**
     * Put an unclaimed token back in this wallet. The mint takes its usual fee. Once started it runs
     * to the end, even if the screen that asked for it is closed.
     */
    suspend fun takeBackSentToken(id: String): ReceiveReceipt = mirrorScope.async {
        withWalletLock {
            val token = sentToken(id) ?: throw IllegalStateException(context.getString(R.string.scruple_token_missing))
            receiveLocked(token, historyMemo = context.getString(R.string.scruple_token_taken_back))
        }
    }.await()

    /** Ask the mints which sent tokens and tips have been claimed. */
    suspend fun refreshSentTokens() {
        val waiting = transactions.value.filter { it.tokenState == SentTokenState.UNCLAIMED }
        for ((federationId, sent) in waiting.groupBy { it.federationId }) {
            val spent = spentNotes(federationId ?: continue, sent.flatMap { it.sentNotes }) ?: continue
            if (spent.isEmpty()) continue
            // Waits for any receive to finish, which may be what spent them.
            withWalletLock { settleSpentTokens(spent) }
        }
    }

    /** Record who spent the sent tokens that hold any of [spent]. Call with the wallet locked. */
    private suspend fun settleSpentTokens(spent: Set<SentNote>) {
        val w = wallet ?: return
        for (tx in history.unclaimedWith(spent)) {
            val notes = tx.sentNotes.toSet()
            try {
                val token = sentTokens.get(tx.id)
                val swapPending = token != null && w.isReceiving(token)
                val state = spentTokenState(swapPending)
                if (state != null) {
                    settleSentTokens(notes, state)
                } else if (token != null) {
                    // The mint gives the same answer to the same request, so this brings the money in
                    // if it was us. It says no if it wasn't.
                    receiveLocked(token, historyMemo = context.getString(R.string.scruple_token_taken_back))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isAlreadySpent(e)) settleSentTokens(notes, SentTokenState.CLAIMED)
                else Log.w(TAG, "Couldn't tell who claimed a sent token: ${e.message}")
            }
        }
    }

    /** Whether the SDK has a swap of [token] that hasn't finished. */
    private fun ScrupleWallet.isReceiving(token: String): Boolean {
        val trimmed = token.trim()
        return state.value.pendingReceives.any { it.token.trim() == trimmed }
    }

    /** The notes of a token that have already been claimed, or null if its mint isn't joined or can't say. */
    suspend fun spentNotesOf(info: money.scruple.ecash.TokenInfo): Set<SentNote>? =
        spentNotes(info.federationId, info.sentNotes().ifEmpty { return null })

    /**
     * The ones of [notes] that are spent, or null if unknown. Only a joined mint is asked: a token's
     * own address could be anything, and reading a post shouldn't contact it.
     */
    private suspend fun spentNotes(federationId: String, notes: List<SentNote>): Set<SentNote>? {
        val federation = (wallet?.state?.value ?: _snapshot.value)?.federations
            ?.firstOrNull { it.federationId.equals(federationId, ignoreCase = true) } ?: return null
        // One normalized address per guardian, so that none of them is counted twice.
        val guardians = federation.info.guardians.distinctBy { it.guardianId }
            .map { it.url.trim().trimEnd('/') }
            .filter { it.isNotBlank() }
            .distinct()
            .ifEmpty {
                federation.guardianUrls.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()
            }
        return withContext(ioDispatcher) {
            try {
                spentNoteChecker.spent(guardians, federation.info.threshold, notes)
            } catch (e: java.io.IOException) {
                Log.w(TAG, "Couldn't check for claimed tokens: ${e.message}")
                null
            }
        }
    }

    private suspend fun settleSentTokens(spent: Set<SentNote>, state: SentTokenState) =
        withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
            val settled = history.settleSentTokens(spent, state)
            try {
                sentTokens.remove(settled)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove settled tokens", e)
            }
        }

    /** Lock [amount] to a recipient SQIsign pubkey — the payment half of a Scruple Tip. */
    suspend fun sendP2pk(
        amount: Grains,
        receiverPubkeyHex: String,
        federationId: String? = null,
        nostrRecipient: String? = null
    ): SendReceipt = withWalletLock {
        val receipt = requireWallet().sendP2pk(amount, receiverPubkeyHex, federationId = federationId)
        recordSent(
            ScrupleTxKind.TIP_SENT,
            amount,
            receipt,
            federationId = federationId,
            nostrRecipient = nostrRecipient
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
        recordSent(
            ScrupleTxKind.TIP_SENT,
            amount,
            receipt,
            federationId = federationId,
            nostrRecipient = nostrRecipient
        )
        receipt
    }

    /** Claim an incoming token (bearer or P2PK-locked to this wallet) with mandatory swap-on-receipt. */
    suspend fun receive(
        token: String,
        isTip: Boolean = false,
        tipperPubkey: String? = null,
        historyId: String? = null,
        historyMemo: String = "",
        timestampSec: Long = System.currentTimeMillis() / 1000,
    ): ReceiveReceipt =
        withWalletLock { receiveLocked(token, isTip, tipperPubkey, historyId, historyMemo, timestampSec) }

    /** [receive] for a caller that already holds the wallet lock. */
    private suspend fun receiveLocked(
        token: String,
        isTip: Boolean = false,
        tipperPubkey: String? = null,
        historyId: String? = null,
        historyMemo: String = "",
        timestampSec: Long = System.currentTimeMillis() / 1000,
    ): ReceiveReceipt {
        Log.i(TAG, "receive: token prefix=${token.take(12)}… len=${token.length} tip=$isTip")
        val w = requireWallet()
        // One of our own tokens, that nobody else has claimed yet as far as we know.
        val ownNotes = inspectToken(token)?.sentNotes().orEmpty().toSet()
        val own = history.unclaimedWith(ownNotes).map { it.id }
        try {
            val receipt = w.receive(token)
            Log.i(TAG, "receive ok: ${receipt.note.amount.value} grains (fed=${receipt.note.federationId.take(12)})")
            withContext(kotlinx.coroutines.NonCancellable) {
                history.record(
                    kind = if (isTip) ScrupleTxKind.TIP_RECEIVED else ScrupleTxKind.RECEIVED,
                    amountGrains = receipt.note.amount.value,
                    memo = historyMemo,
                    federationId = receipt.note.federationId,
                    counterpartyPubkey = if (isTip) tipperPubkey else null,
                    id = historyId,
                    timestampSec = timestampSec,
                )
                if (own.isNotEmpty()) settleSentTokens(ownNotes, SentTokenState.TAKEN_BACK)
            }
            return receipt
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException) {
                Log.e(TAG, "receive failed", e)
            }
            withContext(kotlinx.coroutines.NonCancellable) {
                if (own.isNotEmpty() && isAlreadySpent(e)) {
                    // The mint returns 200 OK on an idempotent retry of our own swap, so 409/4002
                    // means someone else claimed this token first.
                    settleSentTokens(ownNotes, SentTokenState.CLAIMED)
                }
                runCatching { w.refresh() }.onSuccess { _snapshot.value = it }
            }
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
        blockedMintQuoteTracker.onQuotePolled(quote)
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
            blockedMintQuoteTracker.onMintFailure(quoteId, e)
            throw e
        }
        blockedMintQuoteTracker.onMintSuccess(quoteId)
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

    /**
     * The wallet's 24-word recovery phrase. Never log it, and never send it anywhere except as
     * the NIP-44 encrypted relay backup the user explicitly opts in to.
     */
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
        recoverPendingLocked(w)
    }

    /** [recoverPending] for a caller that already holds the wallet lock. */
    private suspend fun recoverPendingLocked(w: ScrupleWallet): RecoverySummary? {
        if (closing.isClosing) return null
        _isCheckingPending.value = true
        try {
            val initialSnap = w.refresh()
            _snapshot.value = initialSnap

            // Resolve pending receives for our own sent tokens individually before bulk recovery
            // so each token gets an exact 1-to-1 outcome (exact amount after any fee/tree change
            // on 200 OK, immediate CLAIMED on 409/4002) without misattributing unrelated notes.
            val takenBackMemo = context.getString(R.string.scruple_token_taken_back)
            recoverOwnPendingReceives(
                pendingTokens = initialSnap.pendingReceives.map { it.token },
                isOwnUnclaimedToken = { token ->
                    val notes = inspectToken(token)?.sentNotes().orEmpty().toSet()
                    notes.isNotEmpty() && history.unclaimedWith(notes).isNotEmpty()
                },
                receive = { token -> receiveLocked(token, historyMemo = takenBackMemo) },
                onFailure = { _, e ->
                    Log.w(TAG, "Pending take-back recovery deferred: ${e.message}")
                },
            )

            val beforeSnap = w.refresh()
            _snapshot.value = beforeSnap
            val beforeNoteIds = beforeSnap.notes.map { it.id }.toSet()
            val beforeQuotesById = beforeSnap.pendingMints.associateBy { it.quoteId }
            val beforeUnspent = beforeSnap.totalUnspent.value

            val summary = w.recoverPending()
            withContext(kotlinx.coroutines.NonCancellable) {
                val afterSnap = w.state.value
                _snapshot.value = afterSnap

                if (summary.errors.isNotEmpty()) {
                    Log.w(TAG, "recoverPending errors: ${summary.errors.joinToString("; ")}")
                }
                blockedMintQuoteTracker.reconcileRecovery(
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
            }

            return summary
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "recoverPending failed: ${e.message}")
            return null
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
    suspend fun checkPendingDepositsNow(pollQuoteStates: Boolean = false): List<String> =
        runCheckPendingDeposits(
            pollQuoteStates = pollQuoteStates,
            blockedTracker = blockedMintQuoteTracker,
            recoverPending = { recoverPending() },
            currentPendingMints = { _snapshot.value?.pendingMints ?: emptyList() },
            pollMintQuote = { quoteId, fedId -> pollMintQuote(quoteId, fedId) },
            mintQuote = { quoteId, fedId -> mintQuote(quoteId, fedId) },
            onQuoteError = { quoteId, e, msg ->
                Log.w(TAG, "pollMintQuote($quoteId) failed: ${e.message ?: msg}")
            },
        )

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
        blockedMintQuoteTracker.clearAll()
        _isConnected.value = false
        _isCheckingPending.value = false
        _snapshot.value = null
    }

    /** Delete the wallet directory, any staged restore backup, and prefs. */
    private fun deleteWallet() {
        disconnect()
        val wName = walletName()
        val dir = ScrupleAndroidWallet.walletDir(context, wName)
        val backupDir = restoreBackupDir(wName)
        runCatching { dir.deleteRecursively() }.onFailure { Log.e(TAG, "Failed to delete wallet dir", it) }
        runCatching { backupDir.deleteRecursively() }.onFailure { Log.e(TAG, "Failed to delete restore backup dir", it) }
        prefs.edit().clear().apply()
        history.clear()
        runCatching { sentTokens.clear() }.onFailure { Log.e(TAG, "Failed to clear sent tokens", it) }
    }

    /** Disconnect serialized with [operationGate] so an in-flight restore cannot race and re-attach. */
    suspend fun disconnectLocked() = withWalletLock {
        val current = wallet
        disconnect()
        runCatching { current?.close() }
        updateWalletExists()
    }

    /**
     * Stops new use of the wallet right away, before whatever is using it has finished. Nothing can be
     * received into it from here on. Must be followed by [finishClosing] with the same [delete].
     */
    fun beginClosing(delete: Boolean) {
        closing.begin(delete)
        _isConnected.value = false
        updateWalletExists()
    }

    /**
     * Closes the wallet, and erases it if [delete], once no other operation is using it.
     * Serialized with [operationGate] so an in-flight restore cannot re-attach it or recreate files.
     */
    suspend fun finishClosing(delete: Boolean) {
        try {
            withWalletLock {
                val current = wallet
                if (delete) deleteWallet() else disconnect()
                runCatching { current?.close() }
            }
        } finally {
            closing.finish(delete)
            updateWalletExists()
        }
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

    /**
     * Extract the first valid `scashA...` token from free-form text (clipboard, QR payload),
     * including one hidden inside an emoji.
     */
    fun extractToken(text: String): String? = ScrupleToken.extractFromText(text)
        ?: HiddenEcash.reveal(text)?.tokens?.firstOrNull { ScrupleToken.isValid(it) }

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

    private fun requireWallet(): ScrupleWallet {
        checkNotClosing()
        return wallet ?: throw IllegalStateException("Scruple wallet is not open")
    }

    private fun checkNotClosing() {
        check(!closing.isClosing) { "Scruple wallet is closing" }
    }

    private fun notifyPendingWorkChanged() {
        pendingMonitor.notifyWorkChanged()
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

    private fun recordRestoredMintNotes(
        snapshot: WalletSnapshot,
        federationIdFilter: String? = null,
    ): Int {
        val hostsByFedId = snapshot.federations.mapNotNull { fed ->
            val host = formatFederationHost(fed.guardianUrls.firstOrNull()) ?: return@mapNotNull null
            fed.federationId.lowercase() to host
        }.toMap()
        val notes = if (federationIdFilter != null) {
            snapshot.notes.filter { it.federationId.equals(federationIdFilter, ignoreCase = true) }
        } else {
            snapshot.notes
        }
        val mintTxs = buildRestoredMintTransactions(notes, hostsByFedId)
        return history.mergeRestored(mintTxs)
    }

    private fun buildRestoreReport(
        summaries: List<RestoreSummary>,
        snapshot: WalletSnapshot,
        addedMintTxs: Int,
        failedFederations: Map<String, String>,
        replacedExistingWallet: Boolean,
    ): ScrupleRestoreReport = ScrupleRestoreReport(
        summaries = summaries,
        restoredBalanceGrains = snapshot.totalUnspent.value,
        unspentNotesRestored = summaries.sumOf { it.unspentNotesRestored },
        totalHintsFound = summaries.sumOf { it.totalHintsFound },
        federationsScanned = summaries.size,
        restoredMintTxCount = addedMintTxs,
        failedFederations = failedFederations,
        replacedExistingWallet = replacedExistingWallet,
    )

    private fun restoreBackupDir(wName: String): File {
        val wDir = ScrupleAndroidWallet.walletDir(context, wName)
        return File(wDir.parentFile, "${wName}_restore_backup")
    }

    /**
     * Recovers from a process kill during a previous wallet replacement:
     * - If the live wallet dir is missing but a restore backup exists, restores the backup.
     * - If the live wallet dir already exists alongside a stale backup, removes the stale backup.
     */
    private fun reconcileOrphanedRestoreBackup(wName: String) {
        val wDir = ScrupleAndroidWallet.walletDir(context, wName)
        val backupDir = restoreBackupDir(wName)
        if (!backupDir.exists()) return
        if (!wDir.exists()) {
            val recovered = moveDirectory(backupDir, wDir)
            if (recovered) {
                Log.w(TAG, "Recovered orphaned Scruple wallet backup ${backupDir.name}")
            } else {
                Log.e(TAG, "Failed to recover orphaned Scruple wallet backup ${backupDir.name}")
            }
        } else {
            runCatching { backupDir.deleteRecursively() }
        }
    }

    private fun moveDirectory(src: File, dst: File): Boolean {
        if (src.renameTo(dst)) return true
        return runCatching {
            src.copyRecursively(dst, overwrite = true) && src.deleteRecursively()
        }.getOrDefault(false)
    }

    private fun attach(w: ScrupleWallet) {
        if (wallet === w && _isConnected.value) return
        wallet = w
        _snapshot.value = w.state.value
        // A wallet that finishes opening after it was asked to close stays unavailable.
        _isConnected.value = !closing.isClosing
        updateWalletExists()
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
                if (it.hasActivePendingWork(blockedQuoteIds = blockedMintQuoteTracker.blockedIds)) {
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

/** Whether the mint refused a token because it was claimed before. */
internal fun isAlreadySpent(e: Throwable): Boolean =
    e is money.scruple.ecash.ScrupleError.ApiError && e.code == NULLIFIER_ALREADY_SPENT

/** The SIP-0002 gateway's error code for it. */
private const val NULLIFIER_ALREADY_SPENT = 4002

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
