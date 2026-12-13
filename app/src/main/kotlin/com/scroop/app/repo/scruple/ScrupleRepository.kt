package com.scroop.app.repo.scruple

import android.content.Context
import android.util.Log
import com.scroop.app.repo.scruple.ScrupleRepository.Companion.DEFAULT_FEDERATION_URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import money.scruple.ecash.FederationInfo
import money.scruple.ecash.Grains
import money.scruple.ecash.MeltSpeed
import money.scruple.ecash.MeltSubmission
import money.scruple.ecash.MintQuote
import money.scruple.ecash.OpenOrCreateResult
import money.scruple.ecash.ReceiveReceipt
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

/** Format a grain amount as a compact XSL string, e.g. 150000000 -> "1.50 XSL". */
fun formatGrainsXsl(grains: Long): String {
    val whole = grains / GRAINS_PER_XSL
    val frac = ((grains % GRAINS_PER_XSL) + GRAINS_PER_XSL / 200) / (GRAINS_PER_XSL / 100)
    return if (frac == 0L) "$whole XSL" else "%d.%02d XSL".format(whole, frac)
}

/**
 * App-facing wrapper around the Scruple SIP-0002 eCash SDK
 * (`money.scruple:scruple-cash-android`).
 *
 * One [ScrupleWallet] per Nostr account: the SDK stores wallet state under
 * `filesDir/scruple-ecash/<walletName>` with a hardware-Keystore-encrypted passphrase, and
 * this repository names that directory after the account's pubkey so switching accounts
 * swaps wallets. New wallets auto-join [DEFAULT_FEDERATION_URL] (the public testnet mint),
 * which makes Scruple a zero-config default wallet.
 *
 * All SDK calls are suspend functions and must be made from a coroutine; the SDK serializes
 * access to the underlying FFI internally, while [openMutex] here guards wallet creation.
 */
class ScrupleRepository(
    private val context: Context,
    pubkeyHex: String? = null
) {
    companion object {
        private const val TAG = "ScrupleRepo"

        /** Default (testnet) federation shipped with Scroop and published in `scruple_mints`. */
        const val DEFAULT_FEDERATION_URL = "https://testmint.scruple.money"

        /** Scroop ships against the public testnet mint; flip to MAINNET for a release build. */
        val NETWORK: ScrupleNetwork = ScrupleNetwork.TESTNET

        private const val PREFS_BASE = "wisp_scruple_"
    }

    private var prefsName = pubkeyHex?.let { PREFS_BASE + it } ?: PREFS_BASE
    private val prefs
        get() = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    private val openMutex = Mutex()
    private val mirrorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var snapshotJob: Job? = null

    @Volatile
    private var wallet: ScrupleWallet? = null

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _snapshot = MutableStateFlow<WalletSnapshot?>(null)
    /** Live wallet snapshot (balances, federations, pending ops), or null while closed. */
    val snapshot: StateFlow<WalletSnapshot?> = _snapshot.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /** This wallet's SQIsign Round-3 L1 public key (166 hex chars) — published as `scruple_pk`. */
    val sqisignPubkeyHex: String? get() = wallet?.sqisignPubkeyHex

    /** Federation ids currently joined, for `#u` tip subscriptions and `scruple_mints` publishing. */
    val joinedFedIds: List<String> get() = _snapshot.value?.federations?.map { it.federationId } ?: emptyList()

    val balance: Grains? get() = _snapshot.value?.totalUnspent

    fun reload(pubkeyHex: String?) {
        if (_isConnected.value) return
        prefsName = pubkeyHex?.let { PREFS_BASE + it } ?: PREFS_BASE
    }

    /** True when a wallet directory already exists on this device for the current account. */
    fun hasWallet(): Boolean = ScrupleAndroidWallet.exists(context, walletName())

    /**
     * Open the account's wallet, creating a fresh 24-word wallet on first launch and joining
     * [DEFAULT_FEDERATION_URL] when it has no federations yet. Returns the mnemonic only when
     * the wallet was just created (the caller should prompt for backup).
     */
    suspend fun openOrCreate(): String? = openMutex.withLock {
        wallet?.let { existing ->
            attach(existing)
            return null
        }
        return try {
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
    suspend fun restore(mnemonic: String, federationUrls: List<String>): RestoredWallet = openMutex.withLock {
        val fedUrls = federationUrls.filter { it.isNotBlank() }.ifEmpty { listOf(DEFAULT_FEDERATION_URL) }
        val result = ScrupleAndroidWallet.restore(context, NETWORK, mnemonic.trim(), fedUrls, walletName())
        attach(result.wallet)
        result
    }

    suspend fun validateMnemonic(phrase: String): Boolean = ScrupleMnemonic.validate(phrase)

    /** Join a federation by guardian gateway URL (validates quorum + federation_id in the SDK). */
    suspend fun joinFederation(url: String): FederationInfo {
        val w = requireWallet()
        return w.joinFederation(url.trim().trimEnd('/'))
    }

    /** Send a bearer `scashA...` token worth [amount] (recipient claims with no key setup). */
    suspend fun send(amount: Grains, memo: String = "", federationId: String? = null): SendReceipt =
        requireWallet().send(amount, memo, federationId)

    /** Lock [amount] to a recipient SQIsign pubkey — the payment half of a Scruple Tip. */
    suspend fun sendP2pk(
        amount: Grains,
        receiverPubkeyHex: String,
        federationId: String? = null
    ): SendReceipt = requireWallet().sendP2pk(amount, receiverPubkeyHex, federationId = federationId)

    /** Claim an incoming token (bearer or P2PK-locked to this wallet) with mandatory swap-on-receipt. */
    suspend fun receive(token: String): ReceiveReceipt = requireWallet().receive(token)

    suspend fun requestMintQuote(amount: Grains, federationId: String? = null): MintQuote =
        requireWallet().requestMintQuote(amount, federationId)

    /** Stream deposit progress for a mint quote; the note is minted automatically when paid. */
    fun watchMintQuote(quoteId: String, federationId: String? = null) =
        requireWallet().watchMintQuote(quoteId, federationId)

    /** Withdraw eCash to a Scruple L1 Bech32m address. */
    suspend fun melt(address: String, amount: Grains, federationId: String? = null): MeltSubmission =
        requireWallet().melt(address.trim(), amount, MeltSpeed.BATCHED, federationId = federationId)

    fun isValidL1Address(address: String): Boolean = ScrupleAddress.isValid(address.trim(), NETWORK)

    /** The wallet's 24-word recovery phrase. Keep on screen only — never in logs or relays. */
    suspend fun mnemonic(): String = requireWallet().mnemonic()

    suspend fun refresh() {
        try {
            wallet?.refresh()
        } catch (e: Exception) {
            Log.w(TAG, "refresh failed: ${e.message}")
        }
    }

    /** Replay interrupted sends/mints/receives/melts after a crash or process death. */
    suspend fun recoverPending() {
        try {
            val summary = wallet?.recoverPending() ?: return
            if (summary.totalRecoveredCount > 0) Log.i(TAG, "Recovered ${summary.totalRecoveredCount} pending ops")
        } catch (e: Exception) {
            Log.w(TAG, "recoverPending failed: ${e.message}")
        }
    }

    fun disconnect() {
        snapshotJob?.cancel()
        snapshotJob = null
        wallet = null
        _isConnected.value = false
        _snapshot.value = null
    }

    /** Delete the wallet directory and prefs. The mnemonic must have been removed by the user first. */
    fun deleteWallet() {
        disconnect()
        val dir = ScrupleAndroidWallet.walletDir(context, walletName())
        runCatching { dir.deleteRecursively() }.onFailure { Log.e(TAG, "Failed to delete wallet dir", it) }
        prefs.edit().clear().apply()
    }

    fun isSeedBackupAcknowledged(): Boolean = prefs.getBoolean("seed_backup_acked", false)

    fun setSeedBackupAcknowledged(acked: Boolean) {
        prefs.edit().putBoolean("seed_backup_acked", acked).apply()
    }

    /** Inspect a `scashA...` token offline (strict BLAKE3 checksum + structure). Null if invalid. */
    fun inspectToken(token: String): money.scruple.ecash.TokenInfo? = ScrupleToken.inspectOrNull(token)

    /** Extract the first valid `scashA...` token from free-form text (clipboard, QR payload). */
    fun extractToken(text: String): String? = ScrupleToken.extractFromText(text)

    private fun walletName(): String {
        val pub = prefsName.removePrefix(PREFS_BASE)
        return if (pub.isBlank() || pub == prefsName) "default" else pub
    }

    private fun requireWallet(): ScrupleWallet =
        wallet ?: throw IllegalStateException("Scruple wallet is not open")

    private fun attach(w: ScrupleWallet) {
        if (wallet === w && _isConnected.value) return
        wallet = w
        _isConnected.value = true
        _lastError.value = null
        // Mirror the SDK's reactive snapshot into our nullable flow.
        snapshotJob?.cancel()
        snapshotJob = mirrorScope.launch { w.state.collect { _snapshot.value = it } }
    }

    private suspend fun ensureDefaultFederation(w: ScrupleWallet) {
        if (w.state.value.federations.isEmpty()) {
            try {
                w.joinFederation(DEFAULT_FEDERATION_URL)
                Log.i(TAG, "Joined default federation $DEFAULT_FEDERATION_URL")
            } catch (e: Exception) {
                // Non-fatal: the user can join from the wallet screen; balance stays 0.
                Log.w(TAG, "Could not join default federation: ${e.message}")
            }
        }
    }
}
