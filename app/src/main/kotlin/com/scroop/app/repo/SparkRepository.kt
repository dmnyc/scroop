package com.scroop.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import breez_sdk_spark.Bolt11InvoiceDescription
import breez_sdk_spark.CheckLightningAddressRequest
import breez_sdk_spark.ClaimDepositRequest
import breez_sdk_spark.ConnectRequest
import breez_sdk_spark.DepositClaimError
import breez_sdk_spark.DepositInfo
import breez_sdk_spark.EventListener
import breez_sdk_spark.GetInfoRequest
import breez_sdk_spark.ListPaymentsRequest
import breez_sdk_spark.MaxFee
import breez_sdk_spark.MaxOnchainFee
import breez_sdk_spark.Network
import breez_sdk_spark.PaymentDetails
import breez_sdk_spark.PaymentMethod
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.OptimizationMode
import breez_sdk_spark.OptimizeLeavesRequest
import breez_sdk_spark.OnchainConfirmationSpeed
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.PaymentRequest
import breez_sdk_spark.PaymentType
import breez_sdk_spark.PrepareSendPaymentRequest
import breez_sdk_spark.ReceivePaymentMethod
import breez_sdk_spark.ReceivePaymentRequest
import breez_sdk_spark.RegisterLightningAddressRequest
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.Seed
import breez_sdk_spark.SendPaymentOptions
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SendPaymentRequest
import breez_sdk_spark.SyncWalletRequest
import breez_sdk_spark.connect
import breez_sdk_spark.defaultConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.scroop.app.BuildConfig
import com.scroop.app.nostr.Keys
import java.io.File
import java.security.SecureRandom

private const val KEY_MNEMONIC = "spark_mnemonic"
private const val KEY_SEED_ACKED = "seed_backup_acked"

/** Phrases that were current before, one per line, the next to go back to last. In the same file as the current one. */
private const val KEY_KEPT_PHRASES = "spark_kept_mnemonics"

private fun normalizePhrase(phrase: String): String =
    phrase.trim().lowercase().replace(Regex("\\s+"), " ")

/** Phrases that were current before, the next to go back to last. Empty if they can't be read. */
internal fun keptPhrases(prefs: SharedPreferences): List<String> =
    runCatching { prefs.getString(KEY_KEPT_PHRASES, null) }.getOrNull().orEmpty().lines().filter { it.isNotBlank() }

/**
 * Make [mnemonic] the current phrase, or null to have none. A different phrase already stored may
 * be the only copy of a wallet's money, so it is kept, in the same write. The backup ack was for
 * the old phrase, so it goes.
 *
 * Going back to the last kept phrase puts the old one first instead of last, so that going back
 * again reaches every kept phrase in turn.
 *
 * False if the old phrase can't be read or either one can't be saved. Then nothing has changed.
 */
internal fun replacePhrase(prefs: SharedPreferences, mnemonic: String?): Boolean {
    val old: String?
    val oldKept: String?
    val oldAcked: Boolean
    try {
        old = prefs.getString(KEY_MNEMONIC, null)
        oldKept = prefs.getString(KEY_KEPT_PHRASES, null)
        oldAcked = prefs.getBoolean(KEY_SEED_ACKED, false)
    } catch (e: Exception) {
        return false // stored, but it can't be decrypted
    }
    val current = mnemonic?.let(::normalizePhrase)
    val before = oldKept.orEmpty().lines().filter { it.isNotBlank() }
    val replaced = listOfNotNull(old).map(::normalizePhrase)
    val goingBack = current != null && before.lastOrNull() == current
    val kept = (if (goingBack) replaced + before else before + replaced)
        .filter { it.isNotBlank() && it != current }
        .distinct()
        .joinToString("\n")
        .ifEmpty { null }

    fun write(phrase: String?, keptPhrases: String?, acked: Boolean): Boolean = try {
        val edit = prefs.edit()
            .putOrRemove(KEY_MNEMONIC, phrase)
            .putOrRemove(KEY_KEPT_PHRASES, keptPhrases)
        if (acked) edit.putBoolean(KEY_SEED_ACKED, true) else edit.remove(KEY_SEED_ACKED)
        // commit, not apply: only commit says whether it reached the disk.
        edit.commit() &&
            prefs.getString(KEY_MNEMONIC, null) == phrase &&
            prefs.getString(KEY_KEPT_PHRASES, null) == keptPhrases
    } catch (e: Exception) {
        false
    }

    if (write(current, kept, acked = false)) return true
    // A commit that fails has still changed the copy in memory, so put that back.
    write(old, oldKept, oldAcked)
    return false
}

/**
 * Delete the current phrase, and with [kept] also the ones kept by [replacePhrase]. False if that
 * didn't reach the disk.
 */
internal fun deletePhrases(prefs: SharedPreferences, kept: Boolean): Boolean {
    val edit = prefs.edit().remove(KEY_MNEMONIC).remove(KEY_SEED_ACKED)
    if (kept) edit.remove(KEY_KEPT_PHRASES)
    return edit.commit()
}

private fun SharedPreferences.Editor.putOrRemove(key: String, value: String?): SharedPreferences.Editor =
    if (value != null) putString(key, value) else remove(key)

class SparkRepository(
    private val context: Context,
    pubkeyHex: String? = null
) : WalletProvider {
    private val TAG = "SparkRepository"

    companion object {
        private val BREEZ_API_KEY: String get() = BuildConfig.BREEZ_API_KEY

        // BIP39 English wordlist subset is large; for mnemonic generation we use
        // the SDK's Seed.Mnemonic which validates the mnemonic on connect.
        // We generate a 16-byte entropy and convert to mnemonic externally.
        // For now, we'll generate a random 12-word phrase placeholder that the user
        // should replace with a proper BIP39 mnemonic from the SDK's built-in generator.

        private val BIP39_WORDS: List<String> by lazy {
            // Load the BIP39 wordlist from the bundled resource, or use a minimal fallback
            try {
                val stream = SparkRepository::class.java.getResourceAsStream("/bip39-english.txt")
                stream?.bufferedReader()?.readLines()?.filter { it.isNotBlank() } ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private var encPrefs = createEncPrefs(pubkeyHex)
    private var ownerPubkey = pubkeyHex

    fun reload(pubkeyHex: String?) {
        if (ownerPubkey == pubkeyHex) return
        check(scope == null && sdk == null) { "Disconnect Spark before reloading account credentials" }
        encPrefs = createEncPrefs(pubkeyHex)
        ownerPubkey = pubkeyHex
        updateHasPrevious()
        _balance.value = null
        _synced.value = false
        _stablecoins.value = emptyList()
        _pendingDeposits.value = emptyList()
    }

    private fun createEncPrefs(pubkeyHex: String?) = EncryptedSharedPreferences.create(
        context,
        if (pubkeyHex != null) "wisp_spark_$pubkeyHex" else "wisp_spark",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    @Volatile private var sdk: breez_sdk_spark.BreezSdk? = null
    private var eventListenerId: String? = null
    private var scope: CoroutineScope? = null
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private var teardownJob: Job? = null
    @Volatile private var generation = 0L

    private val _balance = MutableStateFlow<Long?>(null)
    override val balance: StateFlow<Long?> = _balance

    /** False until the first sync after connecting finishes. */
    private val _synced = MutableStateFlow(false)
    val synced: StateFlow<Boolean> = _synced

    private val _hasPreviousMnemonic = MutableStateFlow(previousMnemonic() != null)
    /** Whether [previousMnemonic] has a phrase to return. */
    val hasPreviousMnemonic: StateFlow<Boolean> = _hasPreviousMnemonic

    private fun updateHasPrevious() {
        _hasPreviousMnemonic.value = previousMnemonic() != null
    }

    private val _isConnected = MutableStateFlow(false)
    override val isConnected: StateFlow<Boolean> = _isConnected

    private val _statusLog = MutableSharedFlow<String>(extraBufferCapacity = 32)
    override val statusLog: SharedFlow<String> = _statusLog

    private val _paymentReceived = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    override val paymentReceived: SharedFlow<Long> = _paymentReceived

    private val _transactionsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val transactionsChanged: SharedFlow<Unit> = _transactionsChanged

    // Identity pubkey from the SDK's GetInfoResponse — exposed for the
    // Wallet Info expandable in settings. Populated on first balance fetch
    // after connect.
    private val _identityPubkey = MutableStateFlow<String?>(null)
    val identityPubkey: StateFlow<String?> = _identityPubkey

    private val _stablecoins = MutableStateFlow<List<StablecoinBalance>>(emptyList())
    val stablecoins: StateFlow<List<StablecoinBalance>> = _stablecoins

    private val _pendingDeposits = MutableStateFlow<List<PendingDeposit>>(emptyList())
    val pendingDeposits: StateFlow<List<PendingDeposit>> = _pendingDeposits

    private fun emitStatus(msg: String) {
        Log.d(TAG, msg)
        _statusLog.tryEmit(msg)
    }

    // --- Mnemonic management ---

    fun hasMnemonic(): Boolean = encPrefs.getString(KEY_MNEMONIC, null) != null

    override fun hasConnection(): Boolean = hasMnemonic()

    fun newMnemonic(): String {
        val wordlist = requireWordlist()
        val random = SecureRandom()
        val entropy = ByteArray(16) // 128 bits → 12 words
        random.nextBytes(entropy)
        return entropyToMnemonic(entropy, wordlist)
    }

    private fun requireWordlist(): List<String> {
        val wordlist = BIP39_WORDS
        if (wordlist.size < 2048) {
            error("BIP39 wordlist not available. Bundle bip39-english.txt in resources.")
        }
        return wordlist
    }

    private fun entropyToMnemonic(entropy: ByteArray, wordlist: List<String>): String {
        // SHA-256 hash of entropy for checksum
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(entropy)
        val checksumBits = entropy.size / 4 // 4 bits for 16 bytes

        // Convert entropy + checksum to bits
        val bits = StringBuilder()
        for (b in entropy) bits.append(String.format("%8s", Integer.toBinaryString(b.toInt() and 0xFF)).replace(' ', '0'))
        val hashBits = String.format("%8s", Integer.toBinaryString(hash[0].toInt() and 0xFF)).replace(' ', '0')
        bits.append(hashBits.substring(0, checksumBits))

        // Split into 11-bit groups
        val words = mutableListOf<String>()
        val bitStr = bits.toString()
        for (i in bitStr.indices step 11) {
            val end = minOf(i + 11, bitStr.length)
            val index = Integer.parseInt(bitStr.substring(i, end), 2)
            words.add(wordlist[index])
        }
        return words.joinToString(" ")
    }

    /** Validate a mnemonic: correct word count, all words in BIP39 wordlist, valid checksum. */
    fun validateMnemonic(mnemonic: String): String? {
        val words = mnemonic.trim().lowercase().split(Regex("\\s+"))
        if (words.size !in listOf(12, 15, 18, 21, 24)) {
            return "Recovery phrase must be 12, 15, 18, 21, or 24 words"
        }
        val wordlist = BIP39_WORDS
        if (wordlist.size < 2048) return null // can't validate without wordlist
        val invalid = words.filter { it !in wordlist }
        if (invalid.isNotEmpty()) {
            return "Invalid word${if (invalid.size > 1) "s" else ""}: ${invalid.take(3).joinToString(", ")}"
        }
        // Checksum validation
        val indices = words.map { wordlist.indexOf(it) }
        val bits = StringBuilder()
        for (idx in indices) {
            bits.append(String.format("%11s", Integer.toBinaryString(idx)).replace(' ', '0'))
        }
        val totalBits = words.size * 11
        val checksumBits = totalBits / 33
        val entropyBits = totalBits - checksumBits
        val entropyBytes = ByteArray(entropyBits / 8)
        for (i in entropyBytes.indices) {
            entropyBytes[i] = Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2).toByte()
        }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(entropyBytes)
        val hashBits = String.format("%8s", Integer.toBinaryString(hash[0].toInt() and 0xFF)).replace(' ', '0')
        val expectedChecksum = hashBits.substring(0, checksumBits)
        val actualChecksum = bits.substring(entropyBits, entropyBits + checksumBits)
        if (expectedChecksum != actualChecksum) {
            return "Invalid recovery phrase (checksum mismatch)"
        }
        return null
    }

    /**
     * Save a Spark mnemonic. Resets the seed-backup ack flag because
     * the previous acknowledgement applied to whatever mnemonic was in
     * place before — a newly-restored / newly-pasted wallet should be
     * treated as un-acked so the welcome / backup banner renders for
     * the new seed. Mirrors iOS `SparkWallet.saveMnemonic` which clears
     * the equivalent `spark_seed_acked_<pubkey>` UserDefaults key.
     *
     * A different phrase already stored is kept, see [replacePhrase]. Also stops the old wallet.
     * False if the phrase couldn't be saved: then the old phrase and wallet are as they were.
     */
    fun saveMnemonic(mnemonic: String): Boolean {
        if (!replacePhrase(encPrefs, mnemonic)) return false
        updateHasPrevious()
        disconnect()
        return true
    }

    /**
     * Stop using the current wallet without deleting its phrase. [previousMnemonic] returns it.
     * False if it couldn't be saved: then the phrase is still the current one.
     */
    fun setAsideMnemonic(): Boolean {
        if (!replacePhrase(encPrefs, null)) return false
        updateHasPrevious()
        disconnect()
        return true
    }

    /** The phrase that was current most recently before this one, if there is one. */
    fun previousMnemonic(): String? = keptPhrases(encPrefs).lastOrNull()

    fun getMnemonic(): String? = encPrefs.getString(KEY_MNEMONIC, null)

    /** Delete the current phrase. Phrases kept by [saveMnemonic] and [setAsideMnemonic] stay. */
    fun clearMnemonic() = deleteMnemonics(kept = false)

    /**
     * Delete every phrase of this account, for logging out. Anyone can sign in again with just the
     * public key, and must not find a wallet to spend from.
     */
    fun clearAllMnemonics() = deleteMnemonics(kept = true)

    private fun deleteMnemonics(kept: Boolean) {
        if (!deletePhrases(encPrefs, kept)) Log.e(TAG, "could not delete the recovery phrase")
        updateHasPrevious()
        _balance.value = null
        _synced.value = false
        _stablecoins.value = emptyList()
        _pendingDeposits.value = emptyList()
        _isConnected.value = false
    }

    fun isSeedBackupAcknowledged(): Boolean =
        encPrefs.getBoolean(KEY_SEED_ACKED, false)

    fun setSeedBackupAcknowledged(acked: Boolean) {
        encPrefs.edit().putBoolean(KEY_SEED_ACKED, acked).apply()
    }

    // --- SDK lifecycle ---

    private val storageDir: File
        get() = File(context.filesDir, "spark_data").also { it.mkdirs() }

    override fun connect() {
        val mnemonic = getMnemonic() ?: run {
            emitStatus("No mnemonic configured")
            return
        }

        disconnect()
        val teardown = teardownJob
        val connectGeneration = generation
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope

        newScope.launch {
            teardown?.join()
            lifecycleMutex.withLock {
            try {
                emitStatus("Initializing Spark SDK...")

                val config = defaultConfig(Network.MAINNET)
                config.apiKey = BREEZ_API_KEY

                val seed = Seed.Mnemonic(mnemonic, null)
                val request = ConnectRequest(
                    config = config,
                    seed = seed,
                    storageDir = storageDir.absolutePath
                )

                // Native connect may finish after cancellation. Retain its handle so
                // the queued teardown can always disconnect it before another connect.
                val instance = withContext(NonCancellable) {
                    connect(request).also { sdk = it }
                }
                currentCoroutineContext().ensureActive()

                // Register event listener
                val listener = object : EventListener {
                    override suspend fun onEvent(e: SdkEvent) {
                        if (connectGeneration != generation) return
                        newScope.launch {
                        if (connectGeneration != generation) return@launch
                        when (e) {
                            is SdkEvent.Synced -> {
                                emitStatus("Synced")
                                _synced.value = true
                                refreshBalanceInternal()
                            }
                            is SdkEvent.PaymentSucceeded -> {
                                emitStatus("Payment succeeded")
                                refreshBalanceInternal()
                                _transactionsChanged.tryEmit(Unit)
                                // A token's amount is in its own units, not sats.
                                val isToken = e.payment.method == PaymentMethod.TOKEN ||
                                    e.payment.details is PaymentDetails.Token
                                if (e.payment.paymentType == PaymentType.RECEIVE && !isToken) {
                                    _paymentReceived.tryEmit(e.payment.amount.toLong() * 1000)
                                }
                            }
                            is SdkEvent.PaymentFailed -> {
                                emitStatus("Payment failed")
                                _transactionsChanged.tryEmit(Unit)
                            }
                            is SdkEvent.PaymentPending -> {
                                emitStatus("Payment pending")
                                refreshBalanceInternal()
                                _transactionsChanged.tryEmit(Unit)
                            }
                            is SdkEvent.UnclaimedDeposits -> {
                                claimDeposits(e.unclaimedDeposits)
                            }
                            else -> {}
                        }
                        }
                    }
                }
                eventListenerId = instance.addEventListener(listener)
                currentCoroutineContext().ensureActive()
                _isConnected.value = true
                emitStatus("Connected to Spark")

                refreshBalanceInternal()
                newScope.launch { awaitFirstSync(instance) }
                claimPendingDeposits()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (connectGeneration != generation) return@withLock
                emitStatus("Connection failed: ${e.message}")
                Log.e(TAG, "Spark connect failed", e)
                _isConnected.value = false
            }
            }
        }
    }

    override fun disconnect() {
        generation++
        val oldJob = scope?.coroutineContext?.get(Job)
        val previousTeardown = teardownJob
        scope?.cancel()
        scope = null
        _isConnected.value = false
        _balance.value = null
        _synced.value = false
        _stablecoins.value = emptyList()
        _pendingDeposits.value = emptyList()
        _identityPubkey.value = null
        preparedWithdrawal = null

        teardownJob = lifecycleScope.launch {
            previousTeardown?.join()
            oldJob?.join()
            lifecycleMutex.withLock {
                val instance = sdk
                val listenerId = eventListenerId
                sdk = null
                eventListenerId = null
                if (instance == null) return@withLock
                try {
                    if (listenerId != null) {
                        instance.removeEventListener(listenerId)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Spark listener removal error", e)
                } finally {
                    try {
                        instance.disconnect()
                    } catch (e: Exception) {
                        Log.e(TAG, "Spark disconnect error", e)
                    }
                }
            }
        }
    }

    suspend fun disconnectAndJoin() {
        disconnect()
        teardownJob?.join()
        _isConnected.value = false
        _balance.value = null
        _synced.value = false
        _stablecoins.value = emptyList()
        _pendingDeposits.value = emptyList()
        _identityPubkey.value = null
        preparedWithdrawal = null
    }

    // --- Balance ---

    private suspend fun refreshBalanceInternal() {
        try {
            val instance = sdk ?: return
            val info = instance.getInfo(GetInfoRequest(ensureSynced = false))
            currentCoroutineContext().ensureActive()
            if (instance !== sdk) return
            _balance.value = knownBalance(info.balanceSats.toLong() * 1000, _synced.value)
            _identityPubkey.value = info.identityPubkey
            _stablecoins.value = stablecoinsIn(info)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh balance", e)
        }
    }

    /** Doesn't rely on [SdkEvent.Synced] alone, which can fire before the listener is added. */
    private suspend fun awaitFirstSync(instance: breez_sdk_spark.BreezSdk) {
        try {
            instance.getInfo(GetInfoRequest(ensureSynced = true))
            currentCoroutineContext().ensureActive()
            if (instance !== sdk) return
            _synced.value = true
            refreshBalanceInternal()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Waiting for the first sync failed: ${e.message}")
        }
    }

    private fun stablecoinsIn(info: breez_sdk_spark.GetInfoResponse): List<StablecoinBalance> =
        info.tokenBalances.values.mapNotNull {
            StablecoinBalance.of(
                it.tokenMetadata.identifier,
                it.balance.toString(),
                it.tokenMetadata.decimals.toInt()
            )
        }

    override suspend fun fetchBalance(): Result<Long?> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val info = instance.getInfo(GetInfoRequest(ensureSynced = false))
            currentCoroutineContext().ensureActive()
            if (instance !== sdk) return@withContext Result.failure(Exception("Wallet changed"))
            val balanceMsats = knownBalance(info.balanceSats.toLong() * 1000, _synced.value)
            _balance.value = balanceMsats
            _identityPubkey.value = info.identityPubkey
            _stablecoins.value = stablecoinsIn(info)
            Result.success(balanceMsats)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // --- Send ---

    /**
     * Map an SDK payment to a settlement outcome.
     *
     * `sendPayment` waits up to `completionTimeoutSecs` and then returns
     * whatever status it has: a payment that cannot settle — a second attempt
     * on an already-settled invoice, for instance — comes back PENDING, and
     * FAILED comes back without throwing. Reading only `payment.id` and
     * calling every non-throwing response a success told the user sats had
     * left their wallet when they had not.
     */
    private fun settlementOf(payment: breez_sdk_spark.Payment): Result<WalletPayment> =
        when (payment.status) {
            breez_sdk_spark.PaymentStatus.COMPLETED -> {
                emitStatus("Payment completed")
                Result.success(WalletPayment(payment.id, PaymentSettlement.COMPLETED))
            }
            breez_sdk_spark.PaymentStatus.PENDING -> {
                emitStatus("Payment pending")
                Result.success(WalletPayment(payment.id, PaymentSettlement.PENDING))
            }
            else -> {
                emitStatus("Payment failed (${payment.status})")
                Result.failure(Exception("Payment failed"))
            }
        }

    // ---- Withdraw on-chain ----

    /**
     * The most recent quote and its signed-off SDK request. Execution reuses
     * this so the amount and destination the user confirmed are exactly what
     * gets sent, and so the SDK request type never leaves this file.
     */
    private var preparedWithdrawal: Pair<WithdrawOnchainQuote, PrepareSendPaymentResponse>? = null

    /**
     * Quote draining the entire spendable balance to a Bitcoin address.
     *
     * Uses FeePolicy.FEES_INCLUDED with amount = balance, which the SDK
     * documents as the way to drain: the wallet spends exactly the balance and
     * the fee comes out of it. The default FEES_EXCLUDED adds the fee on top,
     * so a send of the full balance could never succeed.
     *
     * Nothing is signed or broadcast here - this exists so the confirmation
     * screen can show a real fee from the SDK rather than an estimate.
     */
    suspend fun prepareWithdrawOnchain(
        address: String,
        speed: WithdrawOnchainSpeed
    ): Result<WithdrawOnchainQuote> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))

            // Synced read: quoting against a stale cached balance produces a
            // fee for an amount that no longer exists.
            val info = instance.getInfo(GetInfoRequest(ensureSynced = true))
            val balanceSats = info.balanceSats.toLong()
            if (balanceSats <= 0L) {
                return@withContext Result.failure(Exception("This wallet has no spendable balance."))
            }

            emitStatus("Quoting withdrawal...")
            val prepared = instance.prepareSendPayment(
                PrepareSendPaymentRequest(
                    paymentRequest = PaymentRequest.Input(address),
                    amount = java.math.BigInteger.valueOf(balanceSats),
                    feePolicy = FeePolicy.FEES_INCLUDED
                )
            )

            val method = prepared.paymentMethod
            if (method !is SendPaymentMethod.BitcoinAddress) {
                // Parsed as something else - a Lightning invoice or Spark
                // address pasted into the field. Refuse rather than silently
                // sending somewhere the user didn't intend.
                return@withContext Result.failure(Exception("That isn't a Bitcoin address."))
            }

            val tier = when (speed) {
                WithdrawOnchainSpeed.SLOW -> method.feeQuote.speedSlow
                WithdrawOnchainSpeed.MEDIUM -> method.feeQuote.speedMedium
                WithdrawOnchainSpeed.FAST -> method.feeQuote.speedFast
            }
            // Both components are real cost: the service fee and the L1
            // broadcast fee.
            val feeSats = tier.userFeeSat.toLong() + tier.l1BroadcastFeeSat.toLong()

            val quote = WithdrawOnchainQuote(
                address = address,
                spendSats = balanceSats,
                feeSats = feeSats,
                speed = speed
            )
            preparedWithdrawal = quote to prepared
            Result.success(quote)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Broadcast a quoted withdrawal. Returns the payment id.
     *
     * Retries once through optimizeLeaves on an insufficient-funds error:
     * Spark spends from individual leaves, so a nominally sufficient balance
     * can still fail leaf selection - most often right after a conversion
     * credits many small leaves. Consolidating and retrying is what makes a
     * full drain land instead of failing on arithmetic that looks correct.
     */
    suspend fun executeWithdrawOnchain(
        quote: WithdrawOnchainQuote
    ): Result<String> = withContext(Dispatchers.IO) {
        val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))

        // Only ever send the quote the user actually confirmed. If the held
        // quote doesn't match, the screen has drifted from what was signed
        // off - re-quote rather than send different terms.
        val held = preparedWithdrawal
        if (held == null || held.first != quote) {
            return@withContext Result.failure(
                Exception("This quote expired. Check the amount and try again.")
            )
        }

        val sdkSpeed = when (quote.speed) {
            WithdrawOnchainSpeed.SLOW -> OnchainConfirmationSpeed.SLOW
            WithdrawOnchainSpeed.MEDIUM -> OnchainConfirmationSpeed.MEDIUM
            WithdrawOnchainSpeed.FAST -> OnchainConfirmationSpeed.FAST
        }

        // Broadcast and judge the outcome in one place. A FAILED payment comes
        // back WITHOUT throwing - the same trap payInvoice documents - so the
        // status is inspected, not trusted. Shared by the initial send and the
        // post-consolidation retry so the check and its copy can't drift.
        suspend fun sendAndCheck(prepared: PrepareSendPaymentResponse): Result<String> {
            val response = instance.sendPayment(
                SendPaymentRequest(
                    prepareResponse = prepared,
                    options = SendPaymentOptions.BitcoinAddress(confirmationSpeed = sdkSpeed)
                )
            )
            if (response.payment.status == PaymentStatus.FAILED) {
                emitStatus("Withdrawal failed")
                return Result.failure(
                    Exception("The withdrawal failed - your funds were not sent.")
                )
            }
            return Result.success(response.payment.id)
        }

        try {
            emitStatus("Sending on-chain...")
            return@withContext sendAndCheck(held.second)
        } catch (e: Exception) {
            if (e.message?.contains("insufficient funds", ignoreCase = true) != true) {
                emitStatus("Withdrawal failed")
                return@withContext Result.failure(e)
            }

            emitStatus("Consolidating leaves...")
            runCatching { instance.optimizeLeaves(OptimizeLeavesRequest(mode = OptimizationMode.FULL)) }

            // Re-quote after consolidation: the spendable balance can differ,
            // and the old prepare response references an arrangement of
            // leaves that no longer exists.
            val requote = prepareWithdrawOnchain(quote.address, quote.speed)
            val rehead = preparedWithdrawal
            if (requote.isFailure || rehead == null) {
                return@withContext Result.failure(
                    requote.exceptionOrNull()
                        ?: Exception("Couldn't re-quote the withdrawal after consolidating.")
                )
            }
            // The same invariant the primary path enforces above: only ever
            // broadcast terms the user actually approved. Consolidating can
            // move the spendable balance and the fee, and the confirm screen
            // still shows the figure that was signed off - sending the new one
            // would spend an amount nobody agreed to. Bounce back for a fresh
            // confirmation instead.
            if (rehead.first != quote) {
                emitStatus("Amount changed - confirm again")
                return@withContext Result.failure(
                    Exception(
                        "The amount changed while consolidating your funds. " +
                            "Check the new total and confirm again."
                    )
                )
            }
            try {
                emitStatus("Retrying on-chain send...")
                sendAndCheck(rehead.second)
            } catch (retry: Exception) {
                emitStatus("Withdrawal failed")
                Result.failure(retry)
            }
        }
    }

    override suspend fun payInvoice(bolt11: String): Result<WalletPayment> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            emitStatus("Preparing payment...")

            val prepareReq = PrepareSendPaymentRequest(paymentRequest = PaymentRequest.Input(bolt11))
            val prepareResponse = instance.prepareSendPayment(prepareReq)

            emitStatus("Sending payment...")
            val options = SendPaymentOptions.Bolt11Invoice(
                preferSpark = false,
                completionTimeoutSecs = 30u
            )
            val sendResponse = instance.sendPayment(
                SendPaymentRequest(prepareResponse, options)
            )

            settlementOf(sendResponse.payment)
        } catch (e: Exception) {
            emitStatus("Payment failed: ${e.message}")
            Result.failure(e)
        }
    }

    /** Prepare a bolt11 payment and extract fee estimate. Returns (feeSats, prepareResponse). */
    suspend fun prepareSendPayment(bolt11: String): Result<Pair<Long?, Any>> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val prepareReq = PrepareSendPaymentRequest(paymentRequest = PaymentRequest.Input(bolt11))
            val prepareResponse = instance.prepareSendPayment(prepareReq)

            val feeSats = when (val method = prepareResponse.paymentMethod) {
                is SendPaymentMethod.Bolt11Invoice -> {
                    val spark = method.sparkTransferFeeSats?.toLong() ?: 0L
                    val lightning = method.lightningFeeSats?.toLong() ?: 0L
                    spark + lightning
                }
                is SendPaymentMethod.SparkAddress -> method.fee.toLong()
                is SendPaymentMethod.SparkInvoice -> method.fee.toLong()
                else -> null
            }

            Result.success(Pair(feeSats, prepareResponse as Any))
        } catch (e: Exception) {
            Log.e(TAG, "Prepare payment failed", e)
            Result.failure(e)
        }
    }

    /** Send using a previously prepared response (avoids double-prepare). */
    suspend fun sendPreparedPayment(prepareData: Any): Result<WalletPayment> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val prepareResponse = prepareData as breez_sdk_spark.PrepareSendPaymentResponse

            emitStatus("Sending payment...")
            val options = SendPaymentOptions.Bolt11Invoice(
                preferSpark = false,
                completionTimeoutSecs = 30u
            )
            val sendResponse = instance.sendPayment(
                SendPaymentRequest(prepareResponse, options)
            )

            settlementOf(sendResponse.payment)
        } catch (e: Exception) {
            emitStatus("Payment failed: ${e.message}")
            Result.failure(e)
        }
    }

    // --- Receive ---

    override suspend fun makeInvoice(amountMsats: Long, description: String, expirySecs: Int): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
                emitStatus("Creating invoice...")

                val amountSats = (amountMsats / 1000).toULong()
                val method = ReceivePaymentMethod.Bolt11Invoice(
                    description = Bolt11InvoiceDescription.Memo(description.ifEmpty { "Scroop wallet" }),
                    amountSats = amountSats,
                    expirySecs = expirySecs.toUInt(),
                    paymentHash = null,
                    receiverIdentityPublicKey = null,
                    preimage = null
                )
                val response = instance.receivePayment(ReceivePaymentRequest(method))
                emitStatus("Invoice created")
                Result.success(response.paymentRequest)
            } catch (e: Exception) {
                emitStatus("Invoice creation failed: ${e.message}")
                Result.failure(e)
            }
        }


    // --- Sync polling ---

    /** Trigger an SDK sync to speed up payment detection. */
    suspend fun syncWallet() {
        withContext(Dispatchers.IO) {
            try {
                sdk?.syncWallet(SyncWalletRequest)
            } catch (e: Exception) {
                Log.d(TAG, "Sync failed: ${e.message}")
            }
        }
    }

    // --- On-chain deposit claiming ---

    /**
     * On-chain deposits sit unclaimed (and show as "Pending" in history) until
     * explicitly claimed once they have enough confirmations. The SDK emits
     * [SdkEvent.UnclaimedDeposits] when deposits become claimable; claim them
     * automatically so they settle without user action.
     */
    private suspend fun claimDeposits(deposits: List<DepositInfo>) {
        val instance = sdk ?: return
        var claimedAny = false
        val waiting = mutableListOf<PendingDeposit>()
        for (deposit in deposits) {
            val pending = PendingDeposit(deposit.txid, deposit.amountSats.toLong(), deposit.isMature)
            if (!deposit.isMature) {
                waiting += pending
                continue
            }
            try {
                instance.claimDeposit(
                    ClaimDepositRequest(
                        txid = deposit.txid,
                        vout = deposit.vout,
                        maxFee = MaxFee(
                            onchain = MaxOnchainFee.NetworkRecommended(leewaySatPerVbyte = 5UL),
                            // The provider's part grows with the deposit; 0.1% is the SDK's default.
                            proportionalPpm = 1_000u
                        )
                    )
                )
                claimedAny = true
                emitStatus("Claimed on-chain deposit")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emitStatus("Failed to claim deposit: ${e.message}")
                Log.e(TAG, "claimDeposit failed for ${deposit.txid}", e)
                waiting += pending.copy(problem = claimProblem(deposit.claimError))
            }
        }
        currentCoroutineContext().ensureActive()
        if (instance !== sdk) return
        _pendingDeposits.value = waiting
        if (claimedAny) {
            refreshBalanceInternal()
            _transactionsChanged.tryEmit(Unit)
        }
    }

    private fun claimProblem(error: DepositClaimError?): String = when (error) {
        is DepositClaimError.DepositTooSmall -> "It's too small to cover the network fee."
        is DepositClaimError.MaxDepositClaimFeeExceeded -> "Network fees are high right now."
        else -> "It couldn't be added to your balance yet."
    }

    /** Claim any deposits that became claimable while the app was closed. */
    suspend fun claimPendingDeposits() {
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext
                claimDeposits(instance.listUnclaimedDeposits(breez_sdk_spark.ListUnclaimedDepositsRequest).deposits)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "listUnclaimedDeposits failed: ${e.message}")
            }
        }
    }

    // --- Transactions ---

    override suspend fun listTransactions(limit: Int, offset: Int): Result<List<WalletTransaction>> =
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
                val response = instance.listPayments(ListPaymentsRequest(
                    limit = limit.toUInt(),
                    offset = offset.toUInt(),
                    sortAscending = false
                ))
                val transactions = response.payments.map { payment ->
                    val lightningDetails = payment.details as? PaymentDetails.Lightning
                    val depositDetails = payment.details as? PaymentDetails.Deposit
                    val withdrawDetails = payment.details as? PaymentDetails.Withdraw
                    val onchain = depositDetails != null || withdrawDetails != null

                    val paymentHash = when {
                        onchain -> depositDetails?.txId ?: withdrawDetails?.txId ?: payment.id
                        else -> {
                            // Prefer bolt11-decoded hash (matches ZapSender records), fall back to HTLC hash, then payment ID
                            val decoded = lightningDetails?.invoice?.let {
                                com.scroop.app.nostr.Bolt11.decode(it)
                            }
                            val htlcHash = lightningDetails?.htlcDetails?.paymentHash?.lowercase()
                            decoded?.paymentHash ?: htlcHash ?: payment.id
                        }
                    }
                    // Prefer Spark's description, fall back to bolt11 description
                    // (bolt11 tag 13 may contain the kind 9734 zap request JSON)
                    val description = lightningDetails?.description
                        ?: lightningDetails?.invoice?.let { com.scroop.app.nostr.Bolt11.decode(it)?.description }

                    // Non-bitcoin assets. Payment.amount is documented as
                    // "satoshis OR token base units", so a token payment's
                    // amount must never reach the sats fields below. Property
                    // access rather than destructuring keeps this working
                    // across SDK versions that changed the case's arity.
                    val tokenDetails = payment.details as? PaymentDetails.Token
                    var assetTicker: String? = tokenDetails?.metadata?.ticker
                    var assetAmount: String? = tokenDetails?.let {
                        TokenAmounts.scale(payment.amount.toString(), it.metadata.decimals.toInt())
                    }
                    var assetFee: String? = tokenDetails?.let {
                        val raw = payment.fees.toString()
                        if (raw == "0") null else TokenAmounts.scale(raw, it.metadata.decimals.toInt())
                    }
                    // `method` is the fallback discriminator - the SDK notes
                    // the details can be empty. Without metadata there are no
                    // decimals to scale by, so show base units under a neutral
                    // label rather than passing them off as sats.
                    if (assetTicker == null && payment.method == PaymentMethod.TOKEN) {
                        assetTicker = "tokens"
                        assetAmount = payment.amount.toString()
                        assetFee = payment.fees.toString().takeIf { it != "0" }
                    }
                    // One leg of a conversion. The step list is ordered
                    // [cross-chain, AMM] for receives and [AMM, cross-chain]
                    // for sends, so the FIRST step's source is the true origin
                    // asset in both directions rather than an intermediate hop.
                    val conversionFromAsset = payment.conversionDetails
                        ?.conversions?.firstOrNull()?.from?.asset?.ticker

                    val isToken = assetTicker != null
                    // Zero for token rows: there is no honest sats value for a
                    // token transfer. `.toLong()` on a u128 BigInteger also
                    // wraps silently past Long.MAX_VALUE.
                    val satsAmount = if (isToken) 0L else payment.amount.toLong()
                    val satsFees = if (isToken) 0L else payment.fees.toLong()

                    val reported = when (payment.status) {
                        PaymentStatus.COMPLETED -> TransactionStatus.COMPLETED
                        PaymentStatus.PENDING -> TransactionStatus.PENDING
                        else -> TransactionStatus.FAILED
                    }
                    val status = if (onchain) {
                        onchainStatus(reported, payment.timestamp.toLong(), System.currentTimeMillis() / 1000)
                    } else reported

                    WalletTransaction(
                        type = when (payment.paymentType) {
                            PaymentType.SEND -> "outgoing"
                            else -> "incoming"
                        },
                        description = description,
                        paymentHash = paymentHash,
                        amountMsats = satsAmount * 1000,
                        feeMsats = satsFees * 1000,
                        createdAt = payment.timestamp.toLong(),
                        // Unsettled payments have no settle time yet — stamping
                        // one made a failed payment look like it had landed.
                        settledAt = if (status == TransactionStatus.COMPLETED) payment.timestamp.toLong() else null,
                        status = status,
                        isOnchain = onchain,
                        assetTicker = assetTicker,
                        assetAmount = assetAmount,
                        assetFee = assetFee,
                        conversionFromAsset = conversionFromAsset
                    )
                }
                Result.success(transactions)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // --- Lightning Address ---

    suspend fun getLightningAddress(): Result<String?> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val info = instance.getLightningAddress()
            Result.success(info?.lightningAddress)
        } catch (e: Exception) {
            Result.success(null)
        }
    }

    suspend fun checkLightningAddressAvailable(username: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
                val available = instance.checkLightningAddressAvailable(
                    CheckLightningAddressRequest(username)
                )
                Result.success(available)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun deleteLightningAddress(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            instance.deleteLightningAddress()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun registerLightningAddress(
        username: String,
        description: String = "Scroop wallet"
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val info = instance.registerLightningAddress(
                RegisterLightningAddressRequest(username, description)
            )
            Result.success(info.lightningAddress)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
