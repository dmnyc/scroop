package com.scroop.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.Bolt11
import com.scroop.app.nostr.InvoiceAmountCheck
import com.scroop.app.nostr.InvoiceMismatchException
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.Nip57
import com.scroop.app.nostr.Nip78
import com.scroop.app.nostr.NipA3
import com.scroop.app.nostr.Noffer
import com.scroop.app.nostr.NofferData
import com.scroop.app.nostr.NofferException
import com.scroop.app.nostr.NofferPricing
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.ProfileData
import com.scroop.app.nostr.RemoteSigner
import com.scroop.app.nostr.toHex
import android.content.ContentResolver
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayEvent
import com.scroop.app.repo.WithdrawOnchainQuote
import com.scroop.app.repo.StablecoinBalance
import com.scroop.app.repo.PendingDeposit
import com.scroop.app.repo.PaymentTargetRepository
import com.scroop.app.repo.SigningMode
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.KeyRepository
import com.scroop.app.repo.BalanceUnit
import com.scroop.app.repo.NofferClient
import com.scroop.app.repo.NwcRepository
import com.scroop.app.repo.OwnProfilePublisher
import com.scroop.app.repo.SparkRepository
import com.scroop.app.repo.WalletMode
import com.scroop.app.repo.WalletModeRepository
import com.scroop.app.repo.WalletProvider
import com.scroop.app.repo.WalletTab
import com.scroop.app.repo.scruple.ScrupleRestoreReport
import com.scroop.app.repo.scruple.ScrupleRestoreState
import com.scroop.app.repo.scruple.TipRestoreProgress
import com.scroop.app.repo.scruple.buildRestoredTipTransactions
import com.scroop.app.repo.scruple.normalizeMnemonicPhrase
import com.scroop.app.repo.scruple.normalizeMnemonicWords
import com.scroop.app.repo.scruple.parseFederationUrlsInput
import android.util.Log
import com.scroop.app.repo.WalletTransaction
import com.scroop.app.repo.ZapSender
import com.scroop.app.repo.checkedOfferInvoice
import com.scroop.app.relay.RelayPool
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

sealed class WalletState {
    object NotConnected : WalletState()
    object Connecting : WalletState()
    /**
     * [balanceMsats] is null while the balance isn't known yet, which must never be shown as zero.
     * [syncing] is true while a known balance is still being checked against the network.
     */
    data class Connected(val balanceMsats: Long?, val syncing: Boolean = false) : WalletState()

    /** Scruple eCash wallet connected; balance is in grains (1 XSL = 100,000,000 grains). */
    data class ConnectedScruple(val balanceGrains: Long) : WalletState()
    data class Error(val message: String) : WalletState()
}

sealed class BackupStatus {
    object None : BackupStatus()
    object InProgress : BackupStatus()
    object Success : BackupStatus()
    data class Error(val message: String) : BackupStatus()
}

data class BackupEntry(val mnemonic: String, val walletId: String?, val createdAt: Long)

sealed class RestoreFromRelayStatus {
    object Idle : RestoreFromRelayStatus()
    object Searching : RestoreFromRelayStatus()
    data class Found(val mnemonic: String, val walletId: String?, val createdAt: Long) : RestoreFromRelayStatus()
    data class MultipleFound(val backups: List<BackupEntry>) : RestoreFromRelayStatus()
    object NotFound : RestoreFromRelayStatus()
    data class Error(val message: String) : RestoreFromRelayStatus()
}

data class RelayBackupInfo(val relayUrl: String, val hasBackup: Boolean)

/**
 * Relays worth listing for a backup: the user's write relays, where it gets published, plus any
 * other relay found [holding] a copy. The rest of the pool is only there for reading follows.
 */
internal fun relayBackupInfo(writeRelays: List<String>, holding: Set<String>): List<RelayBackupInfo> =
    (writeRelays + holding).distinct().map { RelayBackupInfo(it, it in holding) }

sealed class DeleteBackupStatus {
    object Idle : DeleteBackupStatus()
    object InProgress : DeleteBackupStatus()
    object Success : DeleteBackupStatus()
    data class Error(val message: String) : DeleteBackupStatus()
}

sealed class AutoCheckState {
    object Idle : AutoCheckState()
    object Checking : AutoCheckState()
    data class Found(val mnemonic: String, val walletId: String?, val createdAt: Long) : AutoCheckState()
    data class MultipleFound(val backups: List<BackupEntry>) : AutoCheckState()
    object NotFound : AutoCheckState()
}

sealed class NwcRestoreState {
    object Idle : NwcRestoreState()
    object Searching : NwcRestoreState()
    data class Found(val uri: String, val createdAt: Long) : NwcRestoreState()
    object NotFound : NwcRestoreState()
}

sealed class FeeState {
    object Idle : FeeState()
    object Loading : FeeState()
    data class Estimated(val feeSats: Long) : FeeState()
    object Unavailable : FeeState()
}

sealed class WalletPage {
    object Home : WalletPage()
    object ModeSelection : WalletPage()
    object NwcSetup : WalletPage()
    object SparkSetup : WalletPage()
    object SparkRestoreSeed : WalletPage()
    data class SparkBackup(val mnemonic: String) : WalletPage()
    object SendInput : WalletPage()
    object ScanQR : WalletPage()
    data class SendAmount(val address: String) : WalletPage()
    data class SendConfirm(
        val invoice: String,
        val amountSats: Long?,
        val paymentHash: String?,
        val description: String?
    ) : WalletPage()
    data class Sending(val invoice: String) : WalletPage()
    data class SendResult(val success: Boolean, val message: String) : WalletPage()
    object ReceiveAmount : WalletPage()
    data class ReceiveInvoice(val invoice: String, val amountSats: Long) : WalletPage()
    data class ReceiveSuccess(val amountSats: Long) : WalletPage()
    object Transactions : WalletPage()
    object Settings : WalletPage()
    object LightningAddressSetup : WalletPage()
    object LightningAddressQR : WalletPage()
    object DeleteWalletConfirm : WalletPage()
    object BackupToRelay : WalletPage()
    object RestoreFromRelay : WalletPage()
}

class WalletViewModel(
    val nwcRepo: NwcRepository,
    val sparkRepo: SparkRepository,
    val walletModeRepo: WalletModeRepository,
    val eventRepo: EventRepository,
    val relayPool: RelayPool,
    val keyRepo: KeyRepository,
    private val contentResolver: ContentResolver? = null,
    private val paymentTargetRepo: PaymentTargetRepository? = null,
    private val getSigner: () -> NostrSigner? = { null },
    val scrupleRepo: com.scroop.app.repo.scruple.ScrupleRepository? = null,
    private val scrupleTipReceiver: ScrupleTipReceiver? = null
) : ViewModel() {
    private val accountScope = AccountSessionScope(viewModelScope)
    private var accountSuspended = false

    /** Configured Bitcoin/Lightning wallet mode ([WalletMode.NONE], [WalletMode.NWC], or [WalletMode.SPARK]). */
    private val _walletMode = MutableStateFlow(walletModeRepo.getBitcoinMode())
    val walletMode: StateFlow<WalletMode> = _walletMode
    val bitcoinWalletMode: StateFlow<WalletMode> = _walletMode

    /** Whether the account's Scruple eCash wallet is active (independent of [bitcoinWalletMode]). */
    private val _scrupleEnabled = MutableStateFlow(walletModeRepo.isScrupleEnabled())
    val scrupleEnabled: StateFlow<Boolean> = _scrupleEnabled

    /** Active tab shown in the Wallet screen ([WalletTab.SCRUPLE] or [WalletTab.BITCOIN]). */
    private val _activeWalletTab = MutableStateFlow(walletModeRepo.getActiveTab())
    val activeWalletTab: StateFlow<WalletTab> = _activeWalletTab

    private val _balanceUnit = MutableStateFlow(walletModeRepo.getBalanceUnit())
    val balanceUnit: StateFlow<BalanceUnit> = _balanceUnit

    fun setBalanceUnit(unit: BalanceUnit) {
        walletModeRepo.setBalanceUnit(unit)
        _balanceUnit.value = unit
    }

    fun selectWalletTab(tab: WalletTab) {
        if (_activeWalletTab.value == tab) return
        walletModeRepo.setActiveTab(tab)
        _activeWalletTab.value = tab
        if (tab == WalletTab.BITCOIN) {
            refreshBitcoinState()
        } else {
            refreshScrupleState()
        }
    }

    private val activeProvider: WalletProvider
        get() = when (_walletMode.value) {
            WalletMode.SPARK -> sparkRepo
            else -> nwcRepo
        }

    /** Bitcoin/Lightning wallet connection state (Spark or NWC). */
    private val _walletState = MutableStateFlow<WalletState>(
        if (_walletMode.value != WalletMode.NONE && activeProvider.hasConnection()) {
            WalletState.Connecting
        } else {
            WalletState.NotConnected
        }
    )
    val walletState: StateFlow<WalletState> = _walletState

    /** Scruple eCash wallet connection state (independent of [walletState]). */
    private val _scrupleWalletState = MutableStateFlow<WalletState>(
        when {
            scrupleRepo?.isConnected?.value == true ->
                WalletState.ConnectedScruple(scrupleRepo.balance?.value ?: 0L)
            _scrupleEnabled.value && scrupleRepo?.hasWallet() == true ->
                WalletState.Connecting
            else ->
                WalletState.NotConnected
        }
    )
    val scrupleWalletState: StateFlow<WalletState> = _scrupleWalletState

    private val _connectionString = MutableStateFlow("")
    val connectionString: StateFlow<String> = _connectionString

    /** Live status lines emitted during connection */
    private val _statusLines = MutableStateFlow<List<String>>(emptyList())
    val statusLines: StateFlow<List<String>> = _statusLines

    // Page navigation
    private val pageStack = mutableListOf<WalletPage>(WalletPage.Home)
    private val _currentPage = MutableStateFlow<WalletPage>(WalletPage.Home)
    val currentPage: StateFlow<WalletPage> = _currentPage

    // Send flow
    private val _sendInput = MutableStateFlow("")
    val sendInput: StateFlow<String> = _sendInput

    private val _sendAmount = MutableStateFlow("")
    val sendAmount: StateFlow<String> = _sendAmount

    private val _sendError = MutableStateFlow<String?>(null)
    val sendError: StateFlow<String?> = _sendError

    // Receive flow
    private val _receiveAmount = MutableStateFlow("")
    val receiveAmount: StateFlow<String> = _receiveAmount

    // Transactions
    private val _transactions = MutableStateFlow<List<WalletTransaction>>(emptyList())
    val transactions: StateFlow<List<WalletTransaction>> = _transactions

    private val _transactionsError = MutableStateFlow<String?>(null)
    val transactionsError: StateFlow<String?> = _transactionsError

    /** Incremented when new profiles arrive for transaction counterparties, to trigger UI refresh. */
    private val _profileRefreshKey = MutableStateFlow(0)
    val profileRefreshKey: StateFlow<Int> = _profileRefreshKey

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    // Fee estimation
    private val _feeState = MutableStateFlow<FeeState>(FeeState.Idle)
    val feeState: StateFlow<FeeState> = _feeState
    private var _preparedPaymentData: Any? = null

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore

    private val _hasMoreTransactions = MutableStateFlow(true)
    val hasMoreTransactions: StateFlow<Boolean> = _hasMoreTransactions

    // Spark setup
    private val _restoreMnemonic = MutableStateFlow("")
    val restoreMnemonic: StateFlow<String> = _restoreMnemonic

    /** The last create, restore or disconnect couldn't save the phrase, so nothing was changed. */
    private val _phraseNotSaved = MutableStateFlow(false)
    val phraseNotSaved: StateFlow<Boolean> = _phraseNotSaved

    // Lightning address
    private val _lightningAddress = MutableStateFlow<String?>(null)
    val lightningAddress: StateFlow<String?> = _lightningAddress

    private val _lightningAddressLoading = MutableStateFlow(false)
    val lightningAddressLoading: StateFlow<Boolean> = _lightningAddressLoading

    private val _lightningAddressError = MutableStateFlow<String?>(null)
    val lightningAddressError: StateFlow<String?> = _lightningAddressError

    // NWC node info (alias + supported methods) — fetched once post-connect.
    val nwcNodeAlias: StateFlow<String?> = nwcRepo.nodeAlias
    val nwcSupportedMethods: StateFlow<List<String>> = nwcRepo.supportedMethods

    // Spark identity pubkey — populated from the SDK's GetInfoResponse.
    val sparkIdentityPubkey: StateFlow<String?> = sparkRepo.identityPubkey

    val stablecoins: StateFlow<List<StablecoinBalance>> = sparkRepo.stablecoins
    val pendingDeposits: StateFlow<List<PendingDeposit>> = sparkRepo.pendingDeposits

    fun retryPendingDeposits() {
        accountScope.launch { sparkRepo.claimPendingDeposits() }
    }

    /**
     * Broadcast a confirmed on-chain withdrawal outside the sheet's own scope, so that dismissing
     * the sheet or leaving the screen can't cancel one that is already being sent.
     */
    fun withdrawOnchain(quote: WithdrawOnchainQuote): Deferred<Result<String>> = accountScope.async {
        val result = sparkRepo.executeWithdrawOnchain(quote)
        if (result.isSuccess) refreshState()
        result
    }

    // NWC connection metadata for the Wallet Info expandable in settings.
    val nwcConnectionInfo: StateFlow<NwcRepository.ConnectionInfo?> = nwcRepo.connectionInfo

    // Delete wallet confirmation
    private val _deleteConfirmText = MutableStateFlow("")
    val deleteConfirmText: StateFlow<String> = _deleteConfirmText

    // Lightning address availability check
    private val _addressAvailable = MutableStateFlow<Boolean?>(null)
    val addressAvailable: StateFlow<Boolean?> = _addressAvailable

    private val _addressCheckLoading = MutableStateFlow(false)
    val addressCheckLoading: StateFlow<Boolean> = _addressCheckLoading

    // Nostr bio update prompt
    private val _showBioPrompt = MutableStateFlow(false)
    val showBioPrompt: StateFlow<Boolean> = _showBioPrompt

    // Relay backup
    private val _backupStatus = MutableStateFlow<BackupStatus>(BackupStatus.None)
    val backupStatus: StateFlow<BackupStatus> = _backupStatus

    private val _restoreFromRelayStatus = MutableStateFlow<RestoreFromRelayStatus>(RestoreFromRelayStatus.Idle)
    val restoreFromRelayStatus: StateFlow<RestoreFromRelayStatus> = _restoreFromRelayStatus

    // Seed backup acknowledgement
    private val _seedBackupAcked = MutableStateFlow(sparkRepo.isSeedBackupAcknowledged())
    val seedBackupAcked: StateFlow<Boolean> = _seedBackupAcked

    // Auto-check for relay backup on SparkSetup entry
    private val _autoCheckState = MutableStateFlow<AutoCheckState>(AutoCheckState.Idle)
    val autoCheckState: StateFlow<AutoCheckState> = _autoCheckState

    // NWC connection-string restore from NIP-78 backup (per NWC_BACKUP_PARITY.md)
    private val _nwcRestoreState = MutableStateFlow<NwcRestoreState>(NwcRestoreState.Idle)
    val nwcRestoreState: StateFlow<NwcRestoreState> = _nwcRestoreState
    private var nwcRestoreJob: Job? = null

    // Per-relay backup status
    private val _relayBackupStatuses = MutableStateFlow<List<RelayBackupInfo>>(emptyList())
    val relayBackupStatuses: StateFlow<List<RelayBackupInfo>> = _relayBackupStatuses

    private val _relayBackupCheckLoading = MutableStateFlow(false)
    val relayBackupCheckLoading: StateFlow<Boolean> = _relayBackupCheckLoading

    // Delete relay backup
    private val _deleteBackupStatus = MutableStateFlow<DeleteBackupStatus>(DeleteBackupStatus.Idle)
    val deleteBackupStatus: StateFlow<DeleteBackupStatus> = _deleteBackupStatus

    // True when relay backup check completed and no relays have the backup
    private val _backupMissing = MutableStateFlow(false)
    val backupMissing: StateFlow<Boolean> = _backupMissing

    /**
     * Wipe per-wallet display state so swapping wallets (Spark mnemonic
     * restored from backup, default-wallet generation, paste a new
     * mnemonic, disconnect, delete) doesn't carry the previous wallet's
     * transactions / pagination / lightning address into the new
     * wallet's UI. Mirrors iOS `WalletStore.clearDisplayState`.
     *
     * The repo-side `_balance` flow is cleared inside `clearMnemonic` /
     * by the new wallet's first balance fetch — only ViewModel-side
     * display state needs explicit clearing here.
     */
    private fun clearWalletDisplayState() {
        _transactions.value = emptyList()
        _transactionsError.value = null
        _hasMoreTransactions.value = true
        _lightningAddress.value = null
        _lightningAddressError.value = null
        _lightningAddressLoading.value = false
        // Reset the seed-backup ack flag — sparkRepo.saveMnemonic clears
        // the underlying prefs key, but the ViewModel-side StateFlow
        // would otherwise stay at the prior wallet's acknowledged value
        // until the next refreshState() call.
        _seedBackupAcked.value = false
    }

    /**
     * Set after [deleteWallet] so a subsequent [navigateHome] doesn't
     * immediately re-derive the default wallet — the user explicitly
     * disconnected to pick a different one. Persisted in
     * [WalletModeRepository] so the choice survives app restarts.
     */
    private var skipAutoCreate: Boolean = walletModeRepo.isAutoCreateSkipped()

    private val _registeredAddress = MutableStateFlow<String?>(null)

    private var connectJob: Job? = null
    private var statusCollectJob: Job? = null
    private var connectionMonitorJob: Job? = null
    private var syncPollJob: Job? = null
    private var scrupleConnectJob: Job? = null
    private var scrupleRestoreJob: Job? = null

    /** Checks an entered recovery phrase. Doesn't touch the wallet or a restore that is running. */
    private var scruplePhraseCheckJob: Job? = null

    /** Closing or deleting the wallet, once whatever was using it has stopped. */
    private var scrupleCleanupJob: Job? = null
    private val httpClient get() = com.scroop.app.relay.HttpClientFactory.createRelayClient()

    init {
        // Wallet backup queries must bypass event dedup so the same event
        // from multiple relays is emitted (needed for per-relay status tracking)
        // and so events already seen earlier in the session are still returned.
        relayPool.registerDedupBypass("relay-status-")
        relayPool.registerDedupBypass("auto-check-")
        relayPool.registerDedupBypass("wallet-backup-")
        relayPool.registerDedupBypass("delete-backup-")
        relayPool.registerDedupBypass("nwc-restore-")
        relayPool.registerDedupBypass("scruple-restore-tips-")

        walletModeRepo.migrateIfNeeded(
            hasSparkMnemonic = sparkRepo.hasMnemonic(),
            hasNwcConnection = nwcRepo.hasConnection(),
            hasScrupleWallet = scrupleRepo?.hasWallet() == true
        )
        _walletMode.value = walletModeRepo.getBitcoinMode()
        _scrupleEnabled.value = walletModeRepo.isScrupleEnabled()
        _activeWalletTab.value = walletModeRepo.getActiveTab()

        // Connect both Bitcoin (Spark/NWC) and Scruple wallets concurrently when configured
        // so non-Scruple recipients can still be zapped with Bitcoin without switching.
        val btcMode = _walletMode.value
        when (btcMode) {
            WalletMode.NWC -> {
                if (nwcRepo.hasConnection()) {
                    _connectionString.value = nwcRepo.getConnectionString() ?: ""
                    connectNwcWallet(nwcRepo.getConnectionString() ?: "", silent = true)
                }
            }
            WalletMode.SPARK -> {
                if (sparkRepo.hasMnemonic()) {
                    connectSparkWallet(silent = true)
                }
            }
            else -> {}
        }
        if (_scrupleEnabled.value && scrupleRepo?.hasWallet() == true) {
            connectScrupleWallet(silent = true)
        }

        // Show the Spark balance as soon as it syncs or changes, without waiting for a refresh.
        viewModelScope.launch {
            combine(sparkRepo.balance, sparkRepo.synced) { balance, _ -> balance }.collect { balance ->
                if (!accountSuspended && _walletMode.value == WalletMode.SPARK && balance != null &&
                    sparkRepo.isConnected.value && _walletState.value is WalletState.Connected
                ) {
                    _walletState.value = connectedState(balance)
                }
            }
        }

        // Keep _scrupleWalletState in sync when passive deposit recovery, tips, or sends update balance.
        if (scrupleRepo != null) {
            viewModelScope.launch {
                scrupleRepo.snapshot.collect { snap ->
                    if (!accountSuspended && _scrupleEnabled.value && snap != null && scrupleRepo.isConnected.value) {
                        val next = WalletState.ConnectedScruple(snap.totalUnspent.value)
                        if (_scrupleWalletState.value != next) {
                            _scrupleWalletState.value = next
                        }
                    }
                }
            }
        }

        // Auto-navigate to success screen when an incoming payment is received
        viewModelScope.launch {
            sparkRepo.paymentReceived.collect { amountMsats ->
                if (!accountSuspended && _walletMode.value == WalletMode.SPARK && _currentPage.value is WalletPage.ReceiveInvoice) {
                    stopSyncPolling()
                    val amountSats = amountMsats / 1000
                    pageStack.removeAt(pageStack.lastIndex)
                    val successPage = WalletPage.ReceiveSuccess(amountSats)
                    pageStack.add(successPage)
                    _currentPage.value = successPage
                    refreshBalance()
                }
            }
        }
        viewModelScope.launch {
            nwcRepo.paymentReceived.collect { amountMsats ->
                if (!accountSuspended && _walletMode.value == WalletMode.NWC && _currentPage.value is WalletPage.ReceiveInvoice) {
                    val amountSats = amountMsats / 1000
                    pageStack.removeAt(pageStack.lastIndex)
                    val successPage = WalletPage.ReceiveSuccess(amountSats)
                    pageStack.add(successPage)
                    _currentPage.value = successPage
                    refreshBalance()
                }
            }
        }

        // Auto-fetch lightning address when Spark connected
        if (btcMode == WalletMode.SPARK && sparkRepo.hasMnemonic()) {
            accountScope.launch {
                sparkRepo.isConnected.first { it }
                fetchLightningAddress()
            }
        }
    }

    // --- NIP-A3 payment targets ---

    private val _paymentTargets = MutableStateFlow<List<NipA3.PaymentTarget>>(emptyList())
    val paymentTargets: StateFlow<List<NipA3.PaymentTarget>> = _paymentTargets

    private val _paymentTargetsLoading = MutableStateFlow(false)
    val paymentTargetsLoading: StateFlow<Boolean> = _paymentTargetsLoading

    private val _paymentTargetsError = MutableStateFlow<String?>(null)
    val paymentTargetsError: StateFlow<String?> = _paymentTargetsError

    private val _paymentTargetsDirty = MutableStateFlow(false)
    val paymentTargetsDirty: StateFlow<Boolean> = _paymentTargetsDirty

    /**
     * Seed from the local cache, then read back the newest kind 10133 from the
     * network before editing — it's a replaceable event, so saving on top of a
     * stale copy would clobber targets added from another client.
     */
    fun loadPaymentTargets() {
        val repo = paymentTargetRepo ?: return
        val me = keyRepo.getPubkeyHex() ?: return
        _paymentTargetsError.value = null
        _paymentTargetsDirty.value = false
        _paymentTargets.value = repo.getTargets(me) ?: emptyList()
        _paymentTargetsLoading.value = true
        accountScope.launch {
            try {
                val subId = "own-paytgt"
                val filter = Filter(kinds = listOf(NipA3.KIND), authors = listOf(me), limit = 1)
                val reqMsg = ClientMessage.req(subId, filter)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
                }
                relayPool.sendToAll(reqMsg)

                val result = withTimeoutOrNull(4000L) {
                    relayPool.relayEvents.first {
                        it.subscriptionId == subId && it.event.kind == NipA3.KIND && it.event.pubkey == me
                    }
                }

                val closeMsg = ClientMessage.close(subId)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    relayPool.sendToRelay(url, closeMsg)
                }
                relayPool.sendToAll(closeMsg)

                if (result != null) {
                    repo.updateFromEvent(result.event)
                    if (!_paymentTargetsDirty.value) {
                        _paymentTargets.value = repo.getTargets(me) ?: emptyList()
                    }
                }
            } finally {
                _paymentTargetsLoading.value = false
            }
        }
    }

    fun addPaymentTarget(typeRaw: String, authority: String): Boolean {
        val type = NipA3.normalizeType(typeRaw)
        if (type == null) {
            _paymentTargetsError.value = "Type may only contain a-z, 0-9 and hyphens"
            return false
        }
        val trimmedAuthority = authority.trim()
        if (!NipA3.isValidAuthority(trimmedAuthority)) {
            _paymentTargetsError.value = "Enter a valid address"
            return false
        }
        if (type == "lightning" && !NipA3.isReusableLightningTarget(trimmedAuthority)) {
            _paymentTargetsError.value =
                "Enter a Lightning address like you@example.com \u2014 invoices and LNURL expire or aren't reusable."
            return false
        }
        // One address per type: replacing an address means removing the existing
        // entry first, so a stale address can never linger alongside its successor.
        if (_paymentTargets.value.any { it.type == type }) {
            _paymentTargetsError.value =
                "You already have a ${NipA3.displayName(type)} address. Remove it before adding another."
            return false
        }
        val target = NipA3.PaymentTarget(type, trimmedAuthority)
        _paymentTargetsError.value = null
        _paymentTargets.value = _paymentTargets.value + target
        _paymentTargetsDirty.value = true
        return true
    }

    fun removePaymentTarget(target: NipA3.PaymentTarget) {
        _paymentTargets.value = _paymentTargets.value - target
        _paymentTargetsDirty.value = true
    }

    /**
     * Signs and publishes the kind 10133 event. Suspends until at least one relay
     * returns a NIP-20 OK, so the caller can report a truthful result: the previous
     * version returned true the moment the coroutine was launched, which said
     * nothing about whether the event actually reached a relay.
     */
    suspend fun publishPaymentTargets(): Boolean {
        val s = getSigner() ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) } ?: return false
        return try {
            val event = s.signEvent(
                kind = NipA3.KIND,
                content = "",
                tags = NipA3.buildTags(_paymentTargets.value)
            )
            val msg = ClientMessage.event(event)
            val outcome = relayPool.publishWithConfirmation(event.id) {
                relayPool.sendToWriteRelays(msg)
            }
            for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                relayPool.sendToRelayOrEphemeral(url, msg)
            }
            if (outcome.confirmed) {
                paymentTargetRepo?.updateFromEvent(event)
                _paymentTargetsDirty.value = false
                _paymentTargetsError.value = null
                true
            } else {
                _paymentTargetsError.value = "No relay confirmed the update. Try again."
                false
            }
        } catch (_: Exception) {
            _paymentTargetsError.value = "Could not publish payment targets."
            false
        }
    }

    // --- Navigation ---

    fun navigateTo(page: WalletPage) {
        _phraseNotSaved.value = false
        pageStack.add(page)
        _currentPage.value = page
        // Auto-check relay backup statuses when entering Settings.
        // Default wallets re-derive from the nsec so they don't use relay backup.
        if (page is WalletPage.Settings
            && _walletMode.value == WalletMode.SPARK
            && keyRepo.isLoggedIn()
        ) {
            checkRelayBackupStatuses()
        }
    }

    fun navigateBack(): Boolean {
        if (pageStack.size <= 1) return false
        _phraseNotSaved.value = false
        val leaving = pageStack.removeAt(pageStack.lastIndex)
        if (leaving is WalletPage.SendConfirm) clearFeeState()
        _currentPage.value = pageStack.last()
        return true
    }

    fun navigateHome() {
        stopSyncPolling()
        pageStack.clear()
        pageStack.add(WalletPage.Home)
        _currentPage.value = WalletPage.Home
        _sendInput.value = ""
        _sendAmount.value = ""
        _sendError.value = null
        _phraseNotSaved.value = false
        _receiveAmount.value = ""
        _restoreMnemonic.value = ""
        _deleteConfirmText.value = ""
        _lightningAddressError.value = null
        _addressAvailable.value = null
    }

    val isOnHome: Boolean get() = pageStack.size <= 1

    // --- Wallet Mode Selection ---

    fun selectNwcMode() {
        navigateTo(WalletPage.NwcSetup)
        searchNwcBackup()
    }

    fun selectSparkMode() {
        navigateTo(WalletPage.SparkSetup)
    }

    private fun autoCheckRelayBackup() {
        val signer = buildSigner() ?: return
        _autoCheckState.value = AutoCheckState.Checking
        accountScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "autoCheck: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val pubkey = signer.pubkeyHex
                val ts = System.currentTimeMillis()
                val subId = "auto-check-$ts"
                val filter = Nip78.backupFilter(pubkey)
                val seenEventIds = mutableSetOf<String>()
                val events = mutableListOf<NostrEvent>()
                var eoseCount = 0
                var foundSparkBackup = false
                Log.d("WalletBackup", "autoCheck: connected=${relayPool.connectedCount.value} all=${relayPool.getRelayUrls().size}")
                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && seenEventIds.add(relayEvent.event.id)) {
                            val dTag = Nip78.extractDTag(relayEvent.event)
                            if (dTag != null && dTag.startsWith("spark-wallet-backup")) {
                                foundSparkBackup = true
                                Log.d("WalletBackup", "autoCheck: spark backup d=$dTag from=${relayEvent.relayUrl} +${System.currentTimeMillis() - tConn}ms")
                            }
                            events.add(relayEvent.event)
                        }
                    }
                }
                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) {
                            eoseCount++
                            Log.d("WalletBackup", "autoCheck: EOSE $eoseCount +${System.currentTimeMillis() - tConn}ms")
                        }
                    }
                }
                yield() // ensure collectors are subscribed before sending REQ
                val allCount = relayPool.getRelayUrls().size
                val minEose = (allCount * 2 + 2) / 3 // 2/3 majority
                relayPool.sendToAll(ClientMessage.req(subId, filter))
                Log.d("WalletBackup", "autoCheck: REQ sent to $allCount relays (need $minEose EOSE) +${System.currentTimeMillis() - tConn}ms")

                // Wait for 2/3 of relays, or early-exit if backup found + majority
                withTimeoutOrNull(10_000) {
                    while (eoseCount < allCount) {
                        delay(200)
                        if (eoseCount >= minEose && (foundSparkBackup || eoseCount >= allCount - 2)) break
                    }
                }
                val tEose = System.currentTimeMillis()
                Log.d("WalletBackup", "autoCheck: EOSE wait done $eoseCount/$allCount events=${events.size} (deduped) took ${tEose - tConn}ms (total ${tEose - t0}ms)")
                collectJob.cancel()
                eoseJob.cancel()
                relayPool.closeOnAllRelays(subId)

                // Filter to spark-wallet-backup events only, group by d-tag
                val sparkEvents = events.filter { event ->
                    val dTag = Nip78.extractDTag(event)
                    dTag != null && dTag.startsWith("spark-wallet-backup") && !Nip78.isDeletedBackup(event)
                }
                Log.d("WalletBackup", "autoCheck: ${sparkEvents.size} valid spark events out of ${events.size} total")

                val newestPerWallet = sparkEvents
                    .groupBy { Nip78.extractDTag(it) }
                    .mapValues { (_, evts) -> evts.maxByOrNull { it.created_at }!! }
                    .values.sortedByDescending { it.created_at }

                if (newestPerWallet.isEmpty()) {
                    Log.d("WalletBackup", "autoCheck: no valid spark backup (total ${System.currentTimeMillis() - t0}ms)")
                    _autoCheckState.value = AutoCheckState.NotFound
                    return@launch
                }

                val tDecrypt = System.currentTimeMillis()
                val decrypted = withContext(Dispatchers.Default) {
                    newestPerWallet.mapNotNull { event ->
                        val mnemonic = Nip78.decryptBackup(signer, event)
                        if (mnemonic != null) {
                            BackupEntry(
                                mnemonic = mnemonic,
                                walletId = Nip78.extractWalletId(event),
                                createdAt = event.created_at
                            )
                        } else {
                            Log.d("WalletBackup", "autoCheck: decrypt FAILED for d=${Nip78.extractDTag(event)}")
                            null
                        }
                    }
                }
                Log.d("WalletBackup", "autoCheck: decrypted ${decrypted.size}/${newestPerWallet.size} in ${System.currentTimeMillis() - tDecrypt}ms")

                when {
                    decrypted.isEmpty() -> {
                        _autoCheckState.value = AutoCheckState.NotFound
                    }
                    decrypted.size == 1 -> {
                        val entry = decrypted.first()
                        Log.d("WalletBackup", "autoCheck: single wallet found, ${entry.mnemonic.split(" ").size} words (total ${System.currentTimeMillis() - t0}ms)")
                        _autoCheckState.value = AutoCheckState.Found(
                            mnemonic = entry.mnemonic,
                            walletId = entry.walletId,
                            createdAt = entry.createdAt
                        )
                    }
                    else -> {
                        Log.d("WalletBackup", "autoCheck: ${decrypted.size} wallets found (total ${System.currentTimeMillis() - t0}ms)")
                        _autoCheckState.value = AutoCheckState.MultipleFound(decrypted)
                    }
                }
            } catch (_: Exception) {
                _autoCheckState.value = AutoCheckState.NotFound
            }
        }
    }

    fun restoreFromAutoCheck() {
        val state = _autoCheckState.value
        if (state is AutoCheckState.Found) {
            _autoCheckState.value = AutoCheckState.Idle
            restoreSparkWallet(state.mnemonic)
        }
    }

    fun selectAutoCheckBackup(entry: BackupEntry) {
        _autoCheckState.value = AutoCheckState.Found(
            mnemonic = entry.mnemonic,
            walletId = entry.walletId,
            createdAt = entry.createdAt
        )
    }

    fun dismissAutoCheck() {
        _autoCheckState.value = AutoCheckState.Idle
    }

    // --- NWC backup (NIP-78 kind 30078, d=nwc-wallet-backup) ---
    //
    // Cross-platform with iOS per `NWC_BACKUP_PARITY.md`. Publish on every
    // successful connect (best-effort); search on NWC setup screen open and
    // surface a "Restore previous wallet" affordance when found.

    private fun searchNwcBackup() {
        val signer = buildSigner() ?: run {
            _nwcRestoreState.value = NwcRestoreState.NotFound
            return
        }
        // Don't re-search while one is in flight or already has a result the
        // user hasn't dismissed yet.
        if (_nwcRestoreState.value is NwcRestoreState.Searching) return
        nwcRestoreJob?.cancel()
        _nwcRestoreState.value = NwcRestoreState.Searching
        nwcRestoreJob = accountScope.launch {
            try {
                relayPool.ensureWriteRelaysConnected()
                val pubkey = signer.pubkeyHex
                val subId = "nwc-restore-${System.currentTimeMillis()}"
                val filter = Nip78.nwcBackupFilter(pubkey)
                val seenIds = mutableSetOf<String>()
                val events = mutableListOf<NostrEvent>()
                var eoseCount = 0
                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && seenIds.add(relayEvent.event.id)) {
                            events.add(relayEvent.event)
                        }
                    }
                }
                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) eoseCount++
                    }
                }
                yield()
                val allCount = relayPool.getRelayUrls().size
                val minEose = (allCount * 2 + 2) / 3
                relayPool.sendToAll(ClientMessage.req(subId, filter))
                withTimeoutOrNull(10_000) {
                    while (eoseCount < allCount) {
                        delay(200)
                        if (eoseCount >= minEose && events.isNotEmpty()) break
                    }
                }
                collectJob.cancel()
                eoseJob.cancel()
                relayPool.closeOnAllRelays(subId)

                val newest = events
                    .filter { !it.content.isBlank() }
                    .maxByOrNull { it.created_at }
                if (newest == null) {
                    _nwcRestoreState.value = NwcRestoreState.NotFound
                    return@launch
                }
                val uri = withContext(Dispatchers.Default) {
                    Nip78.decryptNwcBackup(signer, newest)
                }
                if (uri.isNullOrBlank()) {
                    _nwcRestoreState.value = NwcRestoreState.NotFound
                } else {
                    // Don't offer to restore if it's already the active connection.
                    val active = nwcRepo.getConnectionString()
                    if (active != null && active.trim() == uri.trim()) {
                        _nwcRestoreState.value = NwcRestoreState.NotFound
                    } else {
                        _nwcRestoreState.value = NwcRestoreState.Found(uri, newest.created_at)
                    }
                }
            } catch (_: Exception) {
                _nwcRestoreState.value = NwcRestoreState.NotFound
            }
        }
    }

    fun restoreFromNwcBackup() {
        val state = _nwcRestoreState.value
        if (state is NwcRestoreState.Found) {
            _nwcRestoreState.value = NwcRestoreState.Idle
            _connectionString.value = state.uri
            connectNwcWallet(state.uri)
        }
    }

    fun dismissNwcRestore() {
        nwcRestoreJob?.cancel()
        _nwcRestoreState.value = NwcRestoreState.Idle
    }

    private suspend fun publishNwcBackup(uri: String) {
        val signer = buildSigner() ?: return
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return
        try {
            relayPool.ensureWriteRelaysConnected()
            val event = withContext(Dispatchers.Default) {
                Nip78.createNwcBackupEvent(signer, trimmed)
            }
            val sent = relayPool.sendToWriteRelays(ClientMessage.event(event))
            Log.d("NwcBackup", "publish: sent to $sent relays")
        } catch (e: Exception) {
            Log.d("NwcBackup", "publish failed (non-fatal): ${e.message}")
        }
    }

    // --- NWC Connection ---

    fun updateConnectionString(value: String) {
        _connectionString.value = value
    }

    fun connectNwcWallet(uri: String = _connectionString.value, silent: Boolean = false) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return

        val parsed = com.scroop.app.nostr.Nip47.parseConnectionString(trimmed)
        if (parsed == null) {
            _walletState.value = WalletState.Error("Invalid connection string")
            return
        }

        if (sparkRepo.isConnected.value) {
            sparkRepo.disconnect()
        }
        walletModeRepo.setBitcoinMode(WalletMode.NWC)
        _walletMode.value = WalletMode.NWC
        if (!silent) {
            walletModeRepo.setActiveTab(WalletTab.BITCOIN)
            _activeWalletTab.value = WalletTab.BITCOIN
        }
        skipAutoCreate = false
        walletModeRepo.setAutoCreateSkipped(false)

        _statusLines.value = emptyList()
        if (!silent || _walletState.value is WalletState.NotConnected) {
            _walletState.value = WalletState.Connecting
        }
        nwcRepo.saveConnectionString(trimmed)
        _connectionString.value = trimmed

        // Extract lud16 from NWC URI if present
        if (parsed.lud16 != null) {
            _lightningAddress.value = parsed.lud16
        }

        startStatusCollection(nwcRepo)
        nwcRepo.connect()
        startConnectionMonitor(nwcRepo)
    }

    // --- Spark Connection ---

    /**
     * Save the phrase from [mnemonic] and connect its wallet. A different phrase already stored is
     * kept. False if it couldn't be saved: nothing has changed, and [phraseNotSaved] says so.
     */
    private fun switchSparkWallet(mnemonic: () -> String): Boolean {
        val saved = try {
            sparkRepo.saveMnemonic(mnemonic())
        } catch (e: Exception) {
            Log.e("WalletVM", "could not make the phrase: ${e::class.simpleName}")
            false
        }
        _sendError.value = null
        _phraseNotSaved.value = !saved
        if (!saved) return false
        clearWalletDisplayState()
        skipAutoCreate = false
        walletModeRepo.setAutoCreateSkipped(false)
        connectSparkWallet()
        return true
    }

    fun generateSparkWallet() {
        switchSparkWallet { sparkRepo.newMnemonic() }
    }

    /** Whether [usePreviousSparkWallet] has a wallet to go back to. */
    val hasPreviousSparkWallet: StateFlow<Boolean> = sparkRepo.hasPreviousMnemonic

    /** Go back to the Spark wallet used before this one. Its phrase is still on this phone. */
    fun usePreviousSparkWallet() {
        val previous = sparkRepo.previousMnemonic() ?: return
        switchSparkWallet { previous }
    }

    fun updateRestoreMnemonic(value: String) {
        _restoreMnemonic.value = value
    }

    /** False if the phrase isn't valid or couldn't be saved. The wallet is then unchanged. */
    fun restoreSparkWallet(mnemonic: String = _restoreMnemonic.value): Boolean {
        val trimmed = mnemonic.trim().lowercase()
        Log.d("WalletBackup", "restoreSparkWallet: validating ${trimmed.split(" ").size} words")
        val validationError = sparkRepo.validateMnemonic(trimmed)
        if (validationError != null) {
            Log.e("WalletVM", "restoreSparkWallet: validation failed: $validationError")
            _phraseNotSaved.value = false
            _sendError.value = validationError
            return false
        }
        Log.d("WalletBackup", "restoreSparkWallet: saving and connecting")
        return switchSparkWallet { trimmed }
    }

    fun confirmSparkBackup() {
        connectSparkWallet()
    }

    // --- Scruple Relay Backup / Restore ---
    //
    // Opt-in counterpart to the Spark relay backup. Nothing is published until the user
    // asks for it, and it keeps its own state so the two wallets never show each other's.

    private val _scrupleRelayBackupStatus = MutableStateFlow<BackupStatus>(BackupStatus.None)
    val scrupleRelayBackupStatus: StateFlow<BackupStatus> = _scrupleRelayBackupStatus

    private val _scrupleRelayRestoreStatus = MutableStateFlow<RestoreFromRelayStatus>(RestoreFromRelayStatus.Idle)
    val scrupleRelayRestoreStatus: StateFlow<RestoreFromRelayStatus> = _scrupleRelayRestoreStatus

    private val _scrupleRelayDeleteStatus = MutableStateFlow<DeleteBackupStatus>(DeleteBackupStatus.Idle)
    val scrupleRelayDeleteStatus: StateFlow<DeleteBackupStatus> = _scrupleRelayDeleteStatus

    /** Write relays plus any other relay holding this wallet's backup, or null until a check has completed. */
    private val _scrupleRelayBackupInfo = MutableStateFlow<List<RelayBackupInfo>?>(null)
    val scrupleRelayBackupInfo: StateFlow<List<RelayBackupInfo>?> = _scrupleRelayBackupInfo

    private val _scrupleRelayCheckLoading = MutableStateFlow(false)
    val scrupleRelayCheckLoading: StateFlow<Boolean> = _scrupleRelayCheckLoading

    /** The backup or delete being published. Only one runs at a time. */
    private var scrupleRelayJob: Job? = null
    private var scrupleRelaySearchJob: Job? = null
    private var scrupleRelayCheckJob: Job? = null

    private val scrupleRelayPublishing: Boolean
        get() = _scrupleRelayBackupStatus.value is BackupStatus.InProgress ||
            _scrupleRelayDeleteStatus.value is DeleteBackupStatus.InProgress

    /** Newest `created_at` seen per backup `d` tag, deletes included, so that the next version can beat it. */
    private val scrupleRelayNewest = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun noteScrupleRelayVersion(event: NostrEvent) {
        val dTag = Nip78.extractDTag(event) ?: return
        scrupleRelayNewest.merge(dTag, event.created_at) { a, b -> maxOf(a, b) }
    }

    private class OwnAppData(val events: List<RelayEvent>, val eoseCount: Int)

    /** Collect this account's kind 30078 events matching [filter] from all connected relays. */
    private suspend fun fetchOwnAppData(subId: String, filter: Filter): OwnAppData = coroutineScope {
        val events = java.util.concurrent.ConcurrentLinkedQueue<RelayEvent>()
        val eoseCount = java.util.concurrent.atomic.AtomicInteger(0)
        val author = filter.authors?.singleOrNull()
        val eventJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            relayPool.relayEvents.collect {
                if (it.subscriptionId == subId && it.event.pubkey == author) events.add(it)
            }
        }
        val eoseJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            relayPool.eoseSignals.collect { if (it == subId) eoseCount.incrementAndGet() }
        }
        try {
            val connected = relayPool.ensureAllRelaysConnected(timeoutMs = 3_000)
            relayPool.sendToAll(ClientMessage.req(subId, filter))
            withTimeoutOrNull(8_000) {
                while (eoseCount.get() < connected) delay(100)
            }
            // Events and the end of the answer arrive on separate flows. Let the first catch up.
            delay(100)
            events.forEach { noteScrupleRelayVersion(it.event) }
            OwnAppData(events.toList(), eoseCount.get())
        } finally {
            eventJob.cancel()
            eoseJob.cancel()
            relayPool.closeOnAllRelays(subId)
        }
    }

    /** Encrypt the Scruple recovery phrase to the user's own key and publish it to write relays. */
    fun backupScrupleToRelay() {
        val repo = scrupleRepo ?: return
        val signer = buildSigner() ?: run {
            _scrupleRelayBackupStatus.value = BackupStatus.Error("No signing key available")
            return
        }
        if (scrupleRelayPublishing) return
        _scrupleRelayBackupStatus.value = BackupStatus.InProgress
        scrupleRelayJob = accountScope.launch {
            try {
                val mnemonic = repo.mnemonic()
                // It may be about to find a version that this one has to be newer than.
                scrupleRelayCheckJob?.join()
                val newest = scrupleRelayNewest[Nip78.buildScrupleBackupDTag(mnemonic)]
                val event = withContext(Dispatchers.Default) {
                    Nip78.createScrupleBackupEvent(signer, mnemonic, newerThan = newest)
                }
                noteScrupleRelayVersion(event)
                // After signing, since connections can drop while a signer app is in front.
                relayPool.ensureWriteRelaysConnected()
                // A seed backup only counts once a relay has confirmed storing it.
                val outcome = relayPool.publishWithConfirmation(event.id) {
                    relayPool.sendToWriteRelays(ClientMessage.event(event))
                }
                if (outcome.confirmed) {
                    _scrupleRelayBackupStatus.value = BackupStatus.Success
                    checkScrupleRelayBackup(delayMs = 3_000)
                } else {
                    _scrupleRelayBackupStatus.value = BackupStatus.Error("No relay confirmed the backup")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _scrupleRelayBackupStatus.value = BackupStatus.Error(e.message ?: "Backup failed")
            }
        }
    }

    /** Check which relays currently hold a backup of the open Scruple wallet, after [delayMs]. */
    fun checkScrupleRelayBackup(delayMs: Long = 0) {
        val repo = scrupleRepo ?: return
        val pubkey = keyRepo.getPubkeyHex() ?: return
        scrupleRelayCheckJob?.cancel()
        _scrupleRelayCheckLoading.value = true
        scrupleRelayCheckJob = accountScope.launch {
            try {
                delay(delayMs)
                val dTag = Nip78.buildScrupleBackupDTag(repo.mnemonic())
                val found = fetchOwnAppData(
                    subId = "relay-status-scruple-${System.currentTimeMillis()}",
                    filter = Nip78.backupFilter(pubkey, listOf(dTag))
                )
                if (found.eoseCount > 0) {
                    val holding = found.events.groupBy { it.relayUrl }
                        .filterValues { onRelay -> Nip78.latestScrupleBackups(onRelay.map { it.event }).isNotEmpty() }
                        .keys
                    _scrupleRelayBackupInfo.value = relayBackupInfo(relayPool.getWriteRelayUrls(), holding)
                }
                _scrupleRelayCheckLoading.value = false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WalletBackup", "scruple relay check failed: ${e.message}")
                _scrupleRelayCheckLoading.value = false
            }
        }
    }

    /** Look for encrypted Scruple backups on the user's relays and decrypt them. */
    fun searchScrupleRelayBackup() {
        val signer = buildSigner() ?: run {
            _scrupleRelayRestoreStatus.value = RestoreFromRelayStatus.Error("No signing key available")
            return
        }
        if (_scrupleRelayRestoreStatus.value is RestoreFromRelayStatus.Searching) return
        _scrupleRelayRestoreStatus.value = RestoreFromRelayStatus.Searching
        scrupleRelaySearchJob = accountScope.launch {
            try {
                // Relays can't filter by d-tag prefix, so match Scruple backups client-side.
                val found = fetchOwnAppData(
                    subId = "wallet-backup-scruple-${System.currentTimeMillis()}",
                    filter = Nip78.backupFilter(signer.pubkeyHex)
                )
                if (found.eoseCount == 0 && found.events.isEmpty()) {
                    _scrupleRelayRestoreStatus.value =
                        RestoreFromRelayStatus.Error("No relays responded. Check your connection and try again.")
                    return@launch
                }
                val candidates = Nip78.latestScrupleBackups(found.events.map { it.event })
                val backups = withContext(Dispatchers.Default) {
                    candidates.mapNotNull { event ->
                        Nip78.decryptScrupleBackup(signer, event)?.let {
                            BackupEntry(it, Nip78.extractScrupleWalletId(event), event.created_at)
                        }
                    }
                }
                _scrupleRelayRestoreStatus.value = when {
                    candidates.isEmpty() -> RestoreFromRelayStatus.NotFound
                    backups.isEmpty() -> RestoreFromRelayStatus.Error("Found a backup but couldn't decrypt it")
                    backups.size == 1 -> backups.single().let {
                        RestoreFromRelayStatus.Found(it.mnemonic, it.walletId, it.createdAt)
                    }
                    else -> RestoreFromRelayStatus.MultipleFound(backups)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _scrupleRelayRestoreStatus.value = RestoreFromRelayStatus.Error(e.message ?: "Search failed")
            }
        }
    }

    fun selectScrupleRelayBackup(entry: BackupEntry) {
        _scrupleRelayRestoreStatus.value =
            RestoreFromRelayStatus.Found(entry.mnemonic, entry.walletId, entry.createdAt)
    }

    /** Replace this wallet's relay backup with a tombstone. Other wallets' backups are untouched. */
    fun deleteScrupleRelayBackup() {
        val repo = scrupleRepo ?: return
        val signer = buildSigner() ?: run {
            _scrupleRelayDeleteStatus.value = DeleteBackupStatus.Error("No signing key available")
            return
        }
        if (scrupleRelayPublishing) return
        _scrupleRelayDeleteStatus.value = DeleteBackupStatus.InProgress
        scrupleRelayJob = accountScope.launch {
            try {
                val dTag = Nip78.buildScrupleBackupDTag(repo.mnemonic())
                scrupleRelayCheckJob?.join()
                val newest = scrupleRelayNewest[dTag]
                val tombstone = withContext(Dispatchers.Default) {
                    Nip78.createDeleteEventForDTag(signer, dTag, newerThan = newest)
                }
                noteScrupleRelayVersion(tombstone)
                relayPool.ensureWriteRelaysConnected()
                val writeRelays = relayPool.getWriteRelayUrls().toSet()
                val otherHolders = _scrupleRelayBackupInfo.value.orEmpty()
                    .filter { it.hasBackup && it.relayUrl !in writeRelays }
                    .map { it.relayUrl }
                val outcome = relayPool.publishWithConfirmation(tombstone.id) {
                    val message = ClientMessage.event(tombstone)
                    relayPool.sendToWriteRelays(message) + otherHolders.count {
                        relayPool.sendToRelayOrEphemeral(it, message, write = true)
                    }
                }
                if (outcome.confirmed) {
                    _scrupleRelayBackupStatus.value = BackupStatus.None
                    _scrupleRelayDeleteStatus.value = DeleteBackupStatus.Success
                    checkScrupleRelayBackup(delayMs = 3_000)
                } else {
                    _scrupleRelayDeleteStatus.value = DeleteBackupStatus.Error("No relay confirmed the delete")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _scrupleRelayDeleteStatus.value = DeleteBackupStatus.Error(e.message ?: "Delete failed")
            }
        }
    }

    fun resetScrupleRelayDeleteStatus() {
        _scrupleRelayDeleteStatus.value = DeleteBackupStatus.Idle
    }

    /** Forget how the last backup went, unless one is still being published. */
    fun clearScrupleRelayBackupResult() {
        if (_scrupleRelayBackupStatus.value !is BackupStatus.InProgress) {
            _scrupleRelayBackupStatus.value = BackupStatus.None
        }
    }

    /** Stop searching for backups and drop any decrypted phrase held for restore. */
    fun resetScrupleRelayRestore() {
        scrupleRelaySearchJob?.cancel()
        _scrupleRelayRestoreStatus.value = RestoreFromRelayStatus.Idle
    }

    /** Cancel all relay backup work and forget what it found. */
    private fun resetScrupleRelayBackupState() {
        resetScrupleRelayRestore()
        scrupleRelayJob?.cancel()
        scrupleRelayCheckJob?.cancel()
        scrupleRelayNewest.clear()
        _scrupleRelayBackupStatus.value = BackupStatus.None
        _scrupleRelayDeleteStatus.value = DeleteBackupStatus.Idle
        _scrupleRelayBackupInfo.value = null
        _scrupleRelayCheckLoading.value = false
    }

    // --- Scruple eCash Connection ---

    private val _scrupleBackupMnemonic = MutableStateFlow<String?>(null)

    /** True once the user created their Scruple wallet; drives the wallet screen branch. */
    val scrupleBackupMnemonic: StateFlow<String?> = _scrupleBackupMnemonic

    private val _scrupleRestoreState = MutableStateFlow<ScrupleRestoreState>(ScrupleRestoreState.Idle)
    val scrupleRestoreState: StateFlow<ScrupleRestoreState> = _scrupleRestoreState

    private val _scrupleRestoreReport = MutableStateFlow<ScrupleRestoreReport?>(null)
    val scrupleRestoreReport: StateFlow<ScrupleRestoreReport?> = _scrupleRestoreReport

    /** Set while past tips are still being restored, after the wallet itself is ready. */
    private val _scrupleTipRestoreProgress = MutableStateFlow<TipRestoreProgress?>(null)
    val scrupleTipRestoreProgress: StateFlow<TipRestoreProgress?> = _scrupleTipRestoreProgress

    fun clearScrupleRestoreState() {
        _scrupleRestoreState.value = ScrupleRestoreState.Idle
    }

    fun dismissScrupleRestoreReport() {
        _scrupleRestoreReport.value = null
    }

    /**
     * Restore the account's Scruple eCash wallet from a 24-word BIP-39 recovery phrase:
     * 1. Validates the 24 words offline before touching any on-device wallet state.
     * 2. Discovers any previously advertised federations from the account's `kind:10022` config
     *    to scan alongside [customFederationUrls] and [ScrupleRepository.DEFAULT_FEDERATION_URL].
     * 3. Scans the mint(s) via `/v1/restore` + `/v1/checkstate` to recover unspent balance & notes.
     * 4. Reports success, so the wallet can be used while the rest carries on.
     * 5. Publishes an updated `kind:10022` configuration for the restored wallet key.
     * 6. Restores historical Nostr `kind:9322` tip activity and claims any unclaimed pending tips.
     */
    fun restoreScrupleWallet(mnemonic: String, customFederationUrls: String = "") {
        val repo = scrupleRepo ?: run {
            _scrupleRestoreState.value = ScrupleRestoreState.Error("Scruple wallet unavailable")
            return
        }
        val words = normalizeMnemonicWords(mnemonic)
        if (words.size != 24) {
            _scrupleRestoreState.value = ScrupleRestoreState.Error(
                "Recovery phrase must be 24 words (entered ${words.size})."
            )
            return
        }
        _scrupleRestoreState.value = ScrupleRestoreState.Restoring("Checking your recovery phrase…")
        scruplePhraseCheckJob?.cancel()
        scruplePhraseCheckJob = accountScope.launch {
            val normalizedPhrase = normalizeMnemonicPhrase(mnemonic)
            if (repo.validateMnemonic(normalizedPhrase)) {
                startScrupleRestore(repo, normalizedPhrase, customFederationUrls)
            } else {
                _scrupleRestoreState.value = ScrupleRestoreState.Error(
                    "Invalid 24-word BIP-39 recovery phrase. Check spelling and word order."
                )
            }
        }
    }

    private fun startScrupleRestore(
        repo: com.scroop.app.repo.scruple.ScrupleRepository,
        normalizedPhrase: String,
        customFederationUrls: String,
    ) {
        // An earlier restore may still be checking tips.
        val previousRestore = scrupleRestoreJob
        previousRestore?.cancel()
        _scrupleTipRestoreProgress.value = null
        scrupleRestoreJob = accountScope.launchAfter(previousRestore, scrupleCleanupJob) {
            val thisJob = coroutineContext[Job]
            try {
                // Discover any previously advertised mints from kind:10022 so funds on custom mints are scanned too.
                val me = keyRepo.getPubkeyHex()
                val existingConfig = if (me != null) {
                    eventRepo.getScrupleTipConfig(me) ?: run {
                        _scrupleRestoreState.value = ScrupleRestoreState.Restoring("Looking up your mints…")
                        val (fetched, _) = fetchOwnLatestScrupleConfigEvent(me)
                        fetched?.let { com.scroop.app.nostr.NipScrupleTips.parseConfig(it) }
                    }
                } else {
                    null
                }

                val targetUrls = parseFederationUrlsInput(
                    rawInput = customFederationUrls,
                    defaultUrl = com.scroop.app.repo.scruple.ScrupleRepository.DEFAULT_FEDERATION_URL,
                    extraUrls = existingConfig?.mints?.map { it.url }.orEmpty(),
                )

                val pendingConnect = scrupleConnectJob
                scrupleConnectJob = null
                pendingConnect?.cancel()
                joinAllNonCancellable(pendingConnect)
                ensureActive()
                _scrupleRestoreState.value = ScrupleRestoreState.Restoring("Restoring your balance…")
                val mintReport = repo.restoreFromMnemonic(
                    mnemonic = normalizedPhrase,
                    federationUrls = targetUrls,
                    onProgress = { msg ->
                        if (isActive) _scrupleRestoreState.value = ScrupleRestoreState.Restoring(msg)
                    },
                )

                walletModeRepo.setScrupleEnabled(true)
                _scrupleEnabled.value = true
                walletModeRepo.setActiveTab(WalletTab.SCRUPLE)
                _activeWalletTab.value = WalletTab.SCRUPLE
                skipAutoCreate = false
                walletModeRepo.setAutoCreateSkipped(false)
                _scrupleBackupMnemonic.value = null
                _scrupleWalletState.value = WalletState.ConnectedScruple(repo.balance?.value ?: 0L)

                // The balance is back. Tips can take minutes, so they don't hold up the wallet.
                if (me != null) _scrupleTipRestoreProgress.value = TipRestoreProgress(publishingTipSettings = true)
                _scrupleRestoreReport.value = mintReport
                _scrupleRestoreState.value = ScrupleRestoreState.Success(mintReport)
                publishScrupleProfile(repo, force = true)

                var tipResult = TipHistoryRestoreResult()
                if (me != null) {
                    ensureActive()
                    _scrupleTipRestoreProgress.value = TipRestoreProgress()
                    tipResult = try {
                        restoreScrupleTipHistory(repo, me, existingConfig)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The wallet and mint balance are already restored; don't turn a relay hiccup into a restore failure.
                        Log.w("WalletScruple", "restoreScrupleTipHistory failed (non-fatal): ${e.message}")
                        TipHistoryRestoreResult()
                    }
                }

                try {
                    repo.recoverPending()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("WalletScruple", "post-restore recoverPending failed (non-fatal): ${e.message}")
                }
                _scrupleWalletState.value = WalletState.ConnectedScruple(repo.balance?.value ?: 0L)
                rescanScrupleTips()

                // Stays dismissed if the user already dismissed it.
                _scrupleRestoreReport.update {
                    it?.copy(
                        restoredTipTxCount = tipResult.restoredTipTxCount,
                        claimedPendingTipsCount = tipResult.claimedPendingTipsCount,
                        claimedPendingTipsGrains = tipResult.claimedPendingTipsGrains,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Canceled partway: whatever replaced this job owns the state now.
                ensureActive()
                Log.e("WalletScruple", "restoreScrupleWallet failed", e)
                _scrupleRestoreState.value = ScrupleRestoreState.Error(
                    e.message ?: "Failed to restore Scruple wallet"
                )
            } finally {
                // A later restore may be showing its own progress by now.
                if (scrupleRestoreJob === thisJob) _scrupleTipRestoreProgress.value = null
            }
        }
    }

    private data class TipHistoryRestoreResult(
        val restoredTipTxCount: Int = 0,
        val claimedPendingTipsCount: Int = 0,
        val claimedPendingTipsGrains: Long = 0L,
    )

    /**
     * Queries Nostr relays for historical `kind:9322` Scruple Tip events (both received and sent):
     * - Unclaimed incoming tips locked to this restored wallet's SQIsign key are claimed now.
     * - Previously claimed incoming tips and (when the wallet matches this account's tip identity)
     *   previously sent tips are merged into [ScrupleRepository.history] with exact timestamps.
     *
     * The mint can only be asked about one tip at a time, which takes a few seconds each. Everything
     * that doesn't need asking is added first, and the rest as each answer arrives, so stopping
     * partway keeps what was found.
     */
    private suspend fun restoreScrupleTipHistory(
        repo: com.scroop.app.repo.scruple.ScrupleRepository,
        me: String,
        existingConfig: com.scroop.app.nostr.NipScrupleTips.ScrupleTipConfig?,
    ): TipHistoryRestoreResult {
        val mySqisignPk = repo.sqisignPubkeyHex ?: return TipHistoryRestoreResult()
        val ts = System.currentTimeMillis()
        val rxSubId = "scruple-restore-tips-rx-$ts"
        val txSubId = "scruple-restore-tips-tx-$ts"
        val rxFilter = Filter(
            kinds = listOf(com.scroop.app.nostr.NipScrupleTips.KIND),
            pTags = listOf(me),
            limit = 200,
        )
        val txFilter = Filter(
            kinds = listOf(com.scroop.app.nostr.NipScrupleTips.KIND),
            authors = listOf(me),
            limit = 200,
        )
        val targets = (
            existingConfig?.relays.orEmpty() +
                relayPool.getReadRelayUrls() +
                relayPool.getWriteRelayUrls() +
                RelayConfig.DEFAULT_INDEXER_RELAYS
            ).distinct()
        if (targets.isEmpty()) return TipHistoryRestoreResult()

        val rxEvents = java.util.Collections.synchronizedMap(LinkedHashMap<String, NostrEvent>())
        val txEvents = java.util.Collections.synchronizedMap(LinkedHashMap<String, NostrEvent>())
        val rxReq = ClientMessage.req(rxSubId, rxFilter)
        val txReq = ClientMessage.req(txSubId, txFilter)

        try {
            withTimeoutOrNull(4_500L) {
                coroutineScope {
                    var rxEose = 0
                    var txEose = 0
                    val minEose = minOf(2, targets.size)
                    val collector = launch {
                        relayPool.relayEvents.collect { (event, _, sId) ->
                            if (event.kind != com.scroop.app.nostr.NipScrupleTips.KIND) return@collect
                            when (sId) {
                                rxSubId -> rxEvents.putIfAbsent(event.id, event)
                                txSubId -> txEvents.putIfAbsent(event.id, event)
                            }
                        }
                    }
                    val eoseCollector = launch {
                        relayPool.eoseSignals.collect { sId ->
                            when (sId) {
                                rxSubId -> rxEose++
                                txSubId -> txEose++
                            }
                            if (rxEose >= minEose && txEose >= minEose) {
                                collector.cancel()
                            }
                        }
                    }
                    yield()
                    for (url in targets) {
                        relayPool.sendToRelayOrEphemeral(url, rxReq, skipBadCheck = true)
                        relayPool.sendToRelayOrEphemeral(url, txReq, skipBadCheck = true)
                    }
                    collector.join()
                    eoseCollector.cancel()
                }
            }
        } finally {
            val closeRx = ClientMessage.close(rxSubId)
            val closeTx = ClientMessage.close(txSubId)
            for (url in targets) {
                relayPool.sendToRelay(url, closeRx)
                relayPool.sendToRelay(url, closeTx)
            }
        }

        val parsedRx = synchronized(rxEvents) { rxEvents.values.toList() }
            .mapNotNull { com.scroop.app.nostr.NipScrupleTips.parse(it) }
            .sortedByDescending { it.createdAt }
        val parsedTx = synchronized(txEvents) { txEvents.values.toList() }
            .mapNotNull { com.scroop.app.nostr.NipScrupleTips.parse(it) }
            .sortedByDescending { it.createdAt }

        val spentTips = mutableListOf<com.scroop.app.nostr.NipScrupleTips.ScrupleTip>()
        val uncheckedTips = mutableListOf<Pair<com.scroop.app.nostr.NipScrupleTips.ScrupleTip, List<String>>>()
        val joinedFedSet = repo.joinedFedIds.map { it.lowercase() }.toSet()
        var matchedWalletIncoming = false
        var claimedCount = 0
        var claimedGrains = 0L
        var addedTipHistory = 0

        val swapFee = { fedId: String -> repo.swapFeeGrains(fedId) ?: 0L }

        suspend fun addToHistory(tips: List<com.scroop.app.nostr.NipScrupleTips.ScrupleTip>, includeSentTips: Boolean) {
            val txs = withContext(Dispatchers.Default) {
                buildRestoredTipTransactions(
                    tips = tips,
                    myNostrPubkey = me,
                    restoredSqisignPkHex = mySqisignPk,
                    joinedFedIds = joinedFedSet,
                    includeSentTips = includeSentTips,
                    inspectToken = repo::inspectToken,
                    swapFeeGrains = swapFee,
                )
            }
            addedTipHistory += repo.history.mergeRestored(txs, swapFee)
        }

        for (tip in parsedRx) {
            val info = withContext(Dispatchers.Default) { repo.inspectToken(tip.token) } ?: continue
            // Enforce full NIP-XX validation (joined federation, P2PK lock to restored key, and salt binding).
            // Never auto-join an attacker-chosen federation URL from a third-party kind:9322 event.
            val valid = withContext(Dispatchers.Default) {
                com.scroop.app.nostr.NipScrupleTips.validateForRecipient(
                    tip = tip,
                    info = info,
                    recipientScruplePk = mySqisignPk,
                    acceptedFedIds = joinedFedSet,
                    contextVerifier = money.scruple.ecash.ScrupleToken::verifyContext,
                )
            } ?: continue
            matchedWalletIncoming = true
            val claimKeys = com.scroop.app.nostr.NipScrupleTips.claimKeys(tip.fedId, valid)
            // Claimed on this device before, so the mint would only say that it's spent.
            val claimedHere = scrupleTipReceiver?.claimedNoteKeys?.value.orEmpty()
            if (claimKeys.isNotEmpty() && claimedHere.containsAll(claimKeys)) {
                scrupleTipReceiver?.markTipClaimed(tip.eventId, claimKeys)
                spentTips.add(tip)
            } else {
                uncheckedTips.add(tip to claimKeys)
            }
        }

        val matchesAccountTipKey = existingConfig?.allPubkeys?.any {
            it.equals(mySqisignPk, ignoreCase = true)
        } == true
        addToHistory(spentTips + parsedTx, includeSentTips = matchesAccountTipKey || matchedWalletIncoming)

        for ((index, unchecked) in uncheckedTips.withIndex()) {
            val (tip, claimKeys) = unchecked
            currentCoroutineContext().ensureActive()
            _scrupleTipRestoreProgress.value = TipRestoreProgress(index + 1, uncheckedTips.size)
            try {
                val receipt = repo.receive(
                    token = tip.token,
                    isTip = true,
                    tipperPubkey = tip.senderPubkey,
                    historyId = "tip-rx:${tip.eventId.lowercase()}",
                    historyMemo = tip.message.trim(),
                    timestampSec = tip.createdAt,
                )
                scrupleTipReceiver?.markTipClaimed(tip.eventId, claimKeys)
                claimedCount++
                claimedGrains += receipt.note.amount.value
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val lower = (e.message ?: "").lowercase()
                val alreadySpent = ("already" in lower && ("spent" in lower || "claimed" in lower || "redeemed" in lower)) ||
                    "double spend" in lower ||
                    "double-spend" in lower ||
                    ("nullifier" in lower && ("used" in lower || "spent" in lower || "exists" in lower || "seen" in lower))
                if (alreadySpent) {
                    scrupleTipReceiver?.markTipClaimed(tip.eventId, claimKeys)
                    addToHistory(listOf(tip), includeSentTips = false)
                } else {
                    Log.w("WalletScruple", "Restore tip claim skipped for ${tip.eventId.take(8)}: ${e.message}")
                }
            }
        }

        return TipHistoryRestoreResult(
            restoredTipTxCount = addedTipHistory,
            claimedPendingTipsCount = claimedCount,
            claimedPendingTipsGrains = claimedGrains,
        )
    }

    /**
     * Create (or open) the account's Scruple wallet without disturbing any connected
     * Bitcoin wallet. Zero-config: auto-joins the default mainnet federation, and the
     * fresh mnemonic is surfaced once via [scrupleBackupMnemonic] for the backup prompt.
     */
    fun createScrupleWallet() {
        val repo = scrupleRepo ?: run {
            _scrupleWalletState.value = WalletState.Error("Scruple wallet unavailable")
            return
        }
        walletModeRepo.setActiveTab(WalletTab.SCRUPLE)
        _activeWalletTab.value = WalletTab.SCRUPLE
        skipAutoCreate = false
        walletModeRepo.setAutoCreateSkipped(false)
        _scrupleWalletState.value = WalletState.Connecting
        val previousConnect = scrupleConnectJob
        previousConnect?.cancel()
        scrupleConnectJob = accountScope.launchAfter(previousConnect, scrupleCleanupJob) {
            // Not before the old wallet is gone, or it could be shown again.
            walletModeRepo.setScrupleEnabled(true)
            _scrupleEnabled.value = true
            _scrupleWalletState.value = WalletState.Connecting
            try {
                val mnemonic = repo.openOrCreate()
                if (mnemonic != null) _scrupleBackupMnemonic.value = mnemonic
                _scrupleWalletState.value = WalletState.ConnectedScruple(repo.balance?.value ?: 0L)
                rescanScrupleTips()
                repo.recoverPending()
                _scrupleWalletState.value = WalletState.ConnectedScruple(repo.balance?.value ?: 0L)
                publishScrupleProfile(repo)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Canceled partway: whatever replaced this job owns the state now.
                ensureActive()
                _scrupleWalletState.value = WalletState.Error(e.message ?: "Failed to create Scruple wallet")
            }
        }
    }

    fun acknowledgeScrupleBackup() {
        _scrupleBackupMnemonic.value = null
        scrupleRepo?.setSeedBackupAcknowledged(true)
    }

    /** Re-advertises the user's Scruple Tip configuration via `kind:10022` (e.g. after joining a federation). */
    fun republishScrupleProfile() {
        val repo = scrupleRepo ?: return
        accountScope.launch {
            publishScrupleProfile(repo, force = true)
        }
    }

    fun connectScrupleWallet(silent: Boolean = false) {
        val repo = scrupleRepo ?: return
        if (!silent || _scrupleWalletState.value is WalletState.NotConnected) {
            _scrupleWalletState.value = WalletState.Connecting
        }
        val previousConnect = scrupleConnectJob
        previousConnect?.cancel()
        scrupleConnectJob = accountScope.launchAfter(previousConnect, scrupleCleanupJob) {
            // Not before an old wallet has closed, or it could be shown again.
            walletModeRepo.setScrupleEnabled(true)
            _scrupleEnabled.value = true
            try {
                repo.openOrCreate()
                _scrupleWalletState.value = WalletState.ConnectedScruple(repo.balance?.value ?: 0L)
                rescanScrupleTips()
                repo.recoverPending()
                _scrupleWalletState.value = WalletState.ConnectedScruple(repo.balance?.value ?: 0L)
                publishScrupleProfile(repo)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Canceled partway: whatever replaced this job owns the state now.
                ensureActive()
                if (!silent) _scrupleWalletState.value = WalletState.Error(e.message ?: "Scruple wallet failed to connect")
            }
        }
    }

    /**
     * Fetch the user's newest `kind:10022` Scruple Tip config from write relays +
     * [RelayConfig.DEFAULT_INDEXER_RELAYS] so any previously advertised `pubkey` is preserved
     * in `pubkey_prev` across key rotations.
     */
    private suspend fun fetchOwnLatestScrupleConfigEvent(pubkeyHex: String): Pair<NostrEvent?, Boolean> {
        val subId = "user-own-scruplecfg-${pubkeyHex.take(8)}"
        val filter = Filter(kinds = listOf(com.scroop.app.nostr.NipScrupleTips.KIND_CONFIG), authors = listOf(pubkeyHex), limit = 1)
        val reqMsg = ClientMessage.req(subId, filter)
        val targets = (relayPool.getWriteRelayUrls() + RelayConfig.DEFAULT_INDEXER_RELAYS).distinct()
        var sentAny = false
        for (url in targets) {
            if (relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)) {
                sentAny = true
            }
        }
        if (!sentAny) return null to false

        val collected = java.util.Collections.synchronizedList(mutableListOf<NostrEvent>())
        var eoseCount = 0
        try {
            withTimeoutOrNull(3_500L) {
                coroutineScope {
                    val eventCollector = launch {
                        relayPool.relayEvents.collect { (event, _, sId) ->
                            if (sId == subId && event.kind == com.scroop.app.nostr.NipScrupleTips.KIND_CONFIG && event.pubkey == pubkeyHex) {
                                collected.add(event)
                            }
                        }
                    }
                    val eoseCollector = launch {
                        relayPool.eoseSignals.collect { sId ->
                            if (sId == subId) {
                                eoseCount++
                                if (collected.isNotEmpty() && eoseCount >= minOf(2, targets.size)) {
                                    eventCollector.cancel()
                                }
                            }
                        }
                    }
                    eventCollector.join()
                    eoseCollector.cancel()
                }
            }
        } finally {
            val closeMsg = ClientMessage.close(subId)
            for (url in targets) {
                relayPool.sendToRelay(url, closeMsg)
            }
        }

        val best = synchronized(collected) { collected.maxByOrNull { it.created_at } }
        if (best != null) {
            eventRepo.cacheEvent(best)
        }
        return best to (eoseCount > 0)
    }

    /**
     * Advertise the connected Scruple wallet via replaceable `kind:10022` (NIP-XX Scruple Tips)
     * with `pubkey`, optional `pubkey_prev` (preserving rotated keys), `mint`, and `relay` tags,
     * published to write relays and [RelayConfig.DEFAULT_INDEXER_RELAYS] with NIP-20 confirmation.
     */
    private suspend fun publishScrupleProfile(
        repo: com.scroop.app.repo.scruple.ScrupleRepository,
        force: Boolean = false,
        retryAttempt: Int = 0
    ) {
        val me = keyRepo.getPubkeyHex() ?: return
        try {
            val pk = repo.sqisignPubkeyHex ?: return
            var mints = repo.advertisedMints
            if (mints.isEmpty()) {
                repo.refresh()
                mints = repo.advertisedMints
            }
            if (mints.isEmpty()) {
                Log.w("WalletScruple", "No joined Scruple federations — deferring kind:10022 publish")
                return
            }

            val tipRelays = relayPool.getReadRelayUrls()
                .map { it.trim().trimEnd('/') }
                .filter { it.startsWith("wss://") || it.startsWith("ws://") }
                .distinct()

            var existing = eventRepo.getCachedEventsByAuthor(me, com.scroop.app.nostr.NipScrupleTips.KIND_CONFIG, 1).firstOrNull()
            if (existing == null || force) {
                val (fetched, _) = fetchOwnLatestScrupleConfigEvent(me)
                if (fetched != null && (existing == null || fetched.created_at >= existing.created_at)) {
                    existing = fetched
                }
            }

            val existingConfig = existing?.let { com.scroop.app.nostr.NipScrupleTips.parseConfig(it) }
                ?: eventRepo.getScrupleTipConfig(me)
            val prevPks = buildList {
                if (existingConfig != null) {
                    if (!existingConfig.pubkey.equals(pk, ignoreCase = true)) {
                        add(existingConfig.pubkey)
                    }
                    addAll(existingConfig.prevPubkeys)
                }
            }.filter { !it.equals(pk, ignoreCase = true) }.distinct()

            val desiredSig = com.scroop.app.nostr.NipScrupleTips.configSignature(
                pubkey = pk,
                mints = mints,
                prevPubkeys = prevPks,
                relays = tipRelays
            )

            if (!force &&
                com.scroop.app.nostr.NipScrupleTips.matchesConfig(existing, pk, mints, prevPks, tipRelays) &&
                repo.getLastPublishedProfileSignature() == desiredSig
            ) {
                return
            }

            val signer = getSigner() ?: buildSigner() ?: run {
                Log.w("WalletScruple", "No signer available — skipping kind:10022 publish")
                return
            }

            val tags = com.scroop.app.nostr.NipScrupleTips.buildConfigTags(
                pubkey = pk,
                mints = mints,
                prevPubkeys = prevPks,
                relays = tipRelays
            )

            relayPool.ensureWriteRelaysConnected(timeoutMs = 5_000)
            val event = signer.signEvent(
                kind = com.scroop.app.nostr.NipScrupleTips.KIND_CONFIG,
                content = "",
                tags = tags
            )
            val msg = ClientMessage.event(event)
            val outcome = relayPool.publishWithConfirmation(event.id) {
                relayPool.sendToWriteAndIndexers(msg)
            }
            if (outcome.confirmed) {
                eventRepo.cacheEvent(event)
                repo.setLastPublishedProfileSignature(desiredSig)
                Log.i("WalletScruple", "Published kind:10022 (${mints.size} mints, ${prevPks.size} prev keys, ${tipRelays.size} relays, sent=${outcome.sentCount})")
            } else {
                Log.w("WalletScruple", "kind:10022 publish unconfirmed (sent=${outcome.sentCount}, attempt=$retryAttempt)")
                if (retryAttempt < 2) {
                    accountScope.launch {
                        delay(8_000L * (retryAttempt + 1))
                        publishScrupleProfile(repo, force = true, retryAttempt = retryAttempt + 1)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Non-fatal: tips still work via the wallet; the next connect retries.
            Log.w("WalletScruple", "publishScrupleProfile failed: ${e.message}")
        }
    }

    fun refreshScrupleState() {
        val repo = scrupleRepo
        if (!_scrupleEnabled.value || repo == null) {
            _scrupleWalletState.value = WalletState.NotConnected
            return
        }
        if (repo.isConnected.value) {
            accountScope.launch { repo.refresh() }
            repo.triggerPendingCheck()
            _scrupleWalletState.value = WalletState.ConnectedScruple(repo.balance?.value ?: 0L)
        } else if (repo.hasWallet()) {
            if (scrupleConnectJob?.isActive != true) {
                connectScrupleWallet(silent = _scrupleWalletState.value is WalletState.ConnectedScruple)
            }
        } else {
            _scrupleWalletState.value = WalletState.NotConnected
        }
    }

    /**
     * Re-run the `tips` REQ after the wallet opens: queries our `kind:10022` tip relays
     * (falling back to NIP-65 read relays) + indexers filtering by `#p` and joined `#u`
     * federation IDs per Appendix F so tips that arrived while closed get claimed now.
     */
    private fun rescanScrupleTips() {
        val me = keyRepo.getPubkeyHex() ?: return
        val tipConfig = eventRepo.getScrupleTipConfig(me)
        val acceptedFeds = scrupleRepo?.joinedFedIds?.takeIf { it.isNotEmpty() }
            ?: tipConfig?.mints?.map { it.fedId }?.takeIf { it.isNotEmpty() }
        val filter = com.scroop.app.nostr.Filter(
            kinds = listOf(com.scroop.app.nostr.NipScrupleTips.KIND),
            pTags = listOf(me),
            uTags = acceptedFeds,
            since = System.currentTimeMillis() / 1000 - 30L * 24 * 3600,
            limit = 100
        )
        val reqMsg = com.scroop.app.nostr.ClientMessage.req("tips", filter)
        val configuredTipRelays = tipConfig?.relays.orEmpty()
        val queriedRelays = mutableSetOf<String>()
        for (url in configuredTipRelays) {
            relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
            queriedRelays.add(url)
        }
        relayPool.sendToReadRelays(reqMsg)
        queriedRelays.addAll(relayPool.getReadRelayUrls())
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            if (url !in queriedRelays) {
                relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
            }
        }
    }

    private fun connectSparkWallet(silent: Boolean = false) {
        if (nwcRepo.isConnected.value) {
            nwcRepo.disconnect()
        }
        walletModeRepo.setBitcoinMode(WalletMode.SPARK)
        _walletMode.value = WalletMode.SPARK
        if (!silent) {
            walletModeRepo.setActiveTab(WalletTab.BITCOIN)
            _activeWalletTab.value = WalletTab.BITCOIN
        }

        _statusLines.value = emptyList()
        if (!silent || _walletState.value is WalletState.NotConnected) {
            _walletState.value = WalletState.Connecting
        }

        startStatusCollection(sparkRepo)
        sparkRepo.connect()
        startConnectionMonitor(sparkRepo)

        // Fetch lightning address and check relay backup once connected
        accountScope.launch {
            sparkRepo.isConnected.first { it }
            fetchLightningAddress()
            if (keyRepo.isLoggedIn()) {
                checkRelayBackupStatuses()
            }
        }
    }

    fun showMnemonicBackup() {
        val mnemonic = sparkRepo.getMnemonic() ?: return
        navigateTo(WalletPage.SparkBackup(mnemonic))
    }

    fun acknowledgeSeedBackup() {
        sparkRepo.setSeedBackupAcknowledged(true)
        _seedBackupAcked.value = true
        navigateBack()
    }

    // --- Shared connection helpers ---

    private fun startStatusCollection(provider: WalletProvider) {
        statusCollectJob?.cancel()
        statusCollectJob = accountScope.launch {
            provider.statusLog.collect { line ->
                _statusLines.value = _statusLines.value + line
            }
        }
    }

    /** For Spark, uses what the wallet knows now: it may have synced since [fetchedMsats] was read. */
    private fun connectedState(fetchedMsats: Long?): WalletState.Connected =
        if (_walletMode.value == WalletMode.SPARK) {
            WalletState.Connected(sparkRepo.balance.value ?: fetchedMsats, syncing = !sparkRepo.synced.value)
        } else {
            WalletState.Connected(fetchedMsats)
        }

    private fun startConnectionMonitor(provider: WalletProvider) {
        connectJob?.cancel()
        val timeoutMs = if (_walletMode.value == WalletMode.SPARK) 60_000L else 20_000L
        connectJob = accountScope.launch {
            val connected = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                provider.isConnected.first { it }
            }
            if (connected == null && _walletState.value !is WalletState.Connected) {
                _statusLines.value = _statusLines.value + "Connection timed out"
                _walletState.value = WalletState.Error("Connection timed out")
            }
        }

        connectionMonitorJob?.cancel()
        connectionMonitorJob = accountScope.launch {
            provider.isConnected.collect { connected ->
                if (connected) {
                    val result = provider.fetchBalance()
                    result.fold(
                        onSuccess = { balanceMsats ->
                            _walletState.value = connectedState(balanceMsats)
                        },
                        onFailure = { e ->
                            _walletState.value = WalletState.Error(e.message ?: "Failed to fetch balance")
                        }
                    )
                    // Fetch NWC node info (alias / methods) so the dashboard top
                    // bar and Wallet Info expandable can render it. Spark exposes
                    // its identity via getInfo() on the SDK side; no extra fetch
                    // needed there.
                    if (provider === nwcRepo) {
                        launch { nwcRepo.fetchNodeInfo() }
                        // Best-effort cross-device backup of the URI per
                        // NWC_BACKUP_PARITY.md. Publish each connect so a
                        // reconnect / wallet swap replaces the prior backup.
                        val uri = nwcRepo.getConnectionString()
                        if (!uri.isNullOrBlank()) {
                            launch { publishNwcBackup(uri) }
                        }
                    }
                    // Once the wallet finishes connecting, leave the setup
                    // screen and land on Home — otherwise currentPage stays
                    // at NwcSetup/SparkSetup and the Scaffold's "Wallet"
                    // TopAppBar keeps showing over the dashboard. Guarded
                    // to the setup pages so a connect-during-navigation
                    // doesn't pop the user out of an unrelated sub-page.
                    val page = _currentPage.value
                    if (page is WalletPage.NwcSetup || page is WalletPage.SparkSetup) {
                        pageStack.clear()
                        pageStack.add(WalletPage.Home)
                        _currentPage.value = WalletPage.Home
                    }
                }
            }
        }
    }

    fun refreshBalance() {
        accountScope.launch {
            val result = activeProvider.fetchBalance()
            result.fold(
                onSuccess = { balanceMsats ->
                    _walletState.value = connectedState(balanceMsats)
                },
                onFailure = { e ->
                    _walletState.value = WalletState.Error(e.message ?: "Failed to fetch balance")
                }
            )
        }
    }

    /** Delete / disconnect the configured Bitcoin wallet (Spark or NWC). Leaves Scruple untouched. */
    fun deleteWallet() {
        if (_walletMode.value == WalletMode.SPARK
            && _deleteConfirmText.value != "DELETE"
        ) return

        connectJob?.cancel()
        statusCollectJob?.cancel()
        connectionMonitorJob?.cancel()
        stopSyncPolling()

        when (_walletMode.value) {
            WalletMode.NWC -> {
                nwcRepo.disconnect()
                nwcRepo.clearConnection()
            }
            WalletMode.SPARK -> {
                sparkRepo.disconnect()
                sparkRepo.clearMnemonic()
            }
            WalletMode.SCRUPLE, WalletMode.NONE -> {}
        }

        walletModeRepo.setBitcoinMode(WalletMode.NONE)
        _walletMode.value = WalletMode.NONE
        _walletState.value = WalletState.NotConnected
        _connectionString.value = ""
        _statusLines.value = emptyList()
        clearWalletDisplayState()
        _deleteConfirmText.value = ""

        // Suppress the auto-create on the next navigateHome — the user
        // explicitly disconnected to choose a different Bitcoin wallet.
        skipAutoCreate = true
        walletModeRepo.setAutoCreateSkipped(true)

        pageStack.clear()
        pageStack.add(WalletPage.Home)
        _currentPage.value = WalletPage.Home
    }

    /**
     * Cancel on the NWC page. While a Spark wallet is still connecting the page offers Cancel for
     * that too, so only leave the page then.
     */
    fun cancelNwcSetup() {
        if (_walletMode.value == WalletMode.NWC) disconnectWallet() else navigateHome()
    }

    /**
     * Stop using the configured Bitcoin wallet (Spark or NWC). Leaves Scruple untouched. Offered
     * while a wallet can't connect, with no warning, so a Spark phrase is kept: it may be the
     * only copy. [deleteWallet] is what deletes it.
     */
    fun disconnectWallet() {
        // If the phrase can't be kept, leave everything as it is.
        if (_walletMode.value == WalletMode.SPARK) {
            val saved = sparkRepo.setAsideMnemonic()
            _phraseNotSaved.value = !saved
            if (!saved) return
        }
        connectJob?.cancel()
        statusCollectJob?.cancel()
        connectionMonitorJob?.cancel()
        stopSyncPolling()

        when (_walletMode.value) {
            WalletMode.NWC -> {
                nwcRepo.disconnect()
                nwcRepo.clearConnection()
            }
            WalletMode.SPARK, WalletMode.SCRUPLE, WalletMode.NONE -> {}
        }

        walletModeRepo.setBitcoinMode(WalletMode.NONE)
        _walletMode.value = WalletMode.NONE
        _walletState.value = WalletState.NotConnected
        _connectionString.value = ""
        _statusLines.value = emptyList()
        clearWalletDisplayState()
        navigateHome()
    }

    /** Close the Scruple wallet without erasing its on-device files. Leaves Bitcoin untouched. */
    fun disconnectScrupleWallet() = closeScrupleWallet(delete = false)

    /** Permanently erase the Scruple wallet from this device. Leaves Bitcoin untouched. */
    fun deleteScrupleWallet() {
        _scrupleBackupMnemonic.value = null
        closeScrupleWallet(delete = true)
    }

    private fun closeScrupleWallet(delete: Boolean) {
        val repo = scrupleRepo
        // No new tips or payments from here on, even if closing has to wait.
        repo?.beginClosing(delete)
        val (pendingConnect, pendingRestore) = cancelScrupleJobs()
        walletModeRepo.setScrupleEnabled(false)
        _scrupleEnabled.value = false
        _scrupleWalletState.value = WalletState.NotConnected
        _scrupleRestoreState.value = ScrupleRestoreState.Idle
        _scrupleRestoreReport.value = null
        // A canceled job can still be in the middle of using the wallet.
        scrupleCleanupJob = viewModelScope.launchCleanupAfter(scrupleCleanupJob, pendingConnect, pendingRestore) {
            repo?.finishClosing(delete)
        }
    }

    /** Cancels whatever is using the Scruple wallet and returns the connect and restore jobs to wait for. */
    private fun cancelScrupleJobs(): Pair<Job?, Job?> {
        val pending = scrupleConnectJob to scrupleRestoreJob
        resetScrupleRelayBackupState()
        scruplePhraseCheckJob?.cancel()
        scruplePhraseCheckJob = null
        scrupleConnectJob = null
        scrupleRestoreJob = null
        pending.first?.cancel()
        pending.second?.cancel()
        _scrupleTipRestoreProgress.value = null
        return pending
    }

    /**
     * Suspend active wallet connections for an account switch without clearing
     * stored credentials. The new account's wallets will be loaded by refreshState()
     * after the repo reload completes.
     */
    suspend fun suspendForAccountSwitch() {
        accountSuspended = true
        val (pendingConnect, pendingRestore) = cancelScrupleJobs()
        navigateHome()
        accountScope.stop()
        pendingConnect?.join()
        pendingRestore?.join()
        // It works on whichever account's wallet is current, so it has to finish before the switch.
        scrupleCleanupJob?.join()
        nwcRepo.disconnectAndJoin()
        sparkRepo.disconnectAndJoin()
        scrupleRepo?.disconnectLocked()

        _walletMode.value = WalletMode.NONE
        _scrupleEnabled.value = false
        _walletState.value = WalletState.NotConnected
        _scrupleWalletState.value = WalletState.NotConnected
        _scrupleBackupMnemonic.value = null
        _scrupleRestoreState.value = ScrupleRestoreState.Idle
        _scrupleRestoreReport.value = null
        _connectionString.value = ""
        _statusLines.value = emptyList()
        clearWalletDisplayState()
        navigateHome()
        clearFeeState()
        _isLoading.value = false
        _isLoadingMore.value = false
        _addressCheckLoading.value = false
        _showBioPrompt.value = false
        _registeredAddress.value = null
        _backupStatus.value = BackupStatus.None
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Idle
        _autoCheckState.value = AutoCheckState.Idle
        _nwcRestoreState.value = NwcRestoreState.Idle
        _relayBackupStatuses.value = emptyList()
        _relayBackupCheckLoading.value = false
        _deleteBackupStatus.value = DeleteBackupStatus.Idle
        _backupMissing.value = false
    }

    fun updateDeleteConfirmText(value: String) {
        _deleteConfirmText.value = value
    }

    fun refreshState() {
        accountScope.start()
        accountSuspended = false
        walletModeRepo.migrateIfNeeded(
            hasSparkMnemonic = sparkRepo.hasMnemonic(),
            hasNwcConnection = nwcRepo.hasConnection(),
            hasScrupleWallet = scrupleRepo?.hasWallet() == true
        )
        _balanceUnit.value = walletModeRepo.getBalanceUnit()
        _walletMode.value = walletModeRepo.getBitcoinMode()
        _scrupleEnabled.value = walletModeRepo.isScrupleEnabled()
        _activeWalletTab.value = walletModeRepo.getActiveTab()
        _seedBackupAcked.value = sparkRepo.isSeedBackupAcknowledged()
        skipAutoCreate = walletModeRepo.isAutoCreateSkipped()

        // Refresh both wallets independently so Scruple and Bitcoin stay live side-by-side.
        refreshBitcoinState()
        refreshScrupleState()
    }

    fun refreshBitcoinState() {
        val mode = _walletMode.value
        if (mode != WalletMode.NWC && mode != WalletMode.SPARK) {
            _walletState.value = WalletState.NotConnected
            return
        }
        val provider = activeProvider
        if (!provider.hasConnection()) {
            _walletState.value = WalletState.NotConnected
            return
        }
        if (provider.isConnected.value) {
            if (connectionMonitorJob?.isActive != true) {
                startConnectionMonitor(provider)
            } else {
                refreshBalance()
            }
            if (mode == WalletMode.SPARK) fetchLightningAddress()
        } else if (connectJob?.isActive == true && _walletState.value is WalletState.Connecting) {
            // Connection already in flight.
            return
        } else if (_walletState.value is WalletState.Connected) {
            when (mode) {
                WalletMode.NWC -> connectNwcWallet(nwcRepo.getConnectionString() ?: "", silent = true)
                WalletMode.SPARK -> connectSparkWallet(silent = true)
                else -> {}
            }
        } else {
            when (mode) {
                WalletMode.NWC -> connectNwcWallet(nwcRepo.getConnectionString() ?: "", silent = _activeWalletTab.value != WalletTab.BITCOIN)
                WalletMode.SPARK -> connectSparkWallet(silent = _activeWalletTab.value != WalletTab.BITCOIN)
                else -> {}
            }
        }
    }

    // --- Lightning Address ---

    fun fetchLightningAddress() {
        if (_walletMode.value != WalletMode.SPARK) return
        accountScope.launch {
            _lightningAddressLoading.value = true
            val result = sparkRepo.getLightningAddress()
            result.fold(
                onSuccess = { address ->
                    _lightningAddress.value = address
                },
                onFailure = { /* silently ignore */ }
            )
            _lightningAddressLoading.value = false
        }
    }

    fun checkAddressAvailable(username: String) {
        _addressCheckLoading.value = true
        _addressAvailable.value = null
        _lightningAddressError.value = null
        accountScope.launch {
            val result = sparkRepo.checkLightningAddressAvailable(username)
            result.fold(
                onSuccess = { available ->
                    _addressAvailable.value = available
                    if (!available) {
                        _lightningAddressError.value = "Username is already taken"
                    }
                },
                onFailure = { e ->
                    _lightningAddressError.value = e.message ?: "Check failed"
                }
            )
            _addressCheckLoading.value = false
        }
    }

    fun registerLightningAddress(username: String) {
        _lightningAddressLoading.value = true
        _lightningAddressError.value = null
        accountScope.launch {
            val result = sparkRepo.registerLightningAddress(username)
            result.fold(
                onSuccess = { fullAddress ->
                    _lightningAddress.value = fullAddress
                    _registeredAddress.value = fullAddress
                    _showBioPrompt.value = true
                    _lightningAddressLoading.value = false
                },
                onFailure = { e ->
                    _lightningAddressError.value = e.message ?: "Registration failed"
                    _lightningAddressLoading.value = false
                }
            )
        }
    }

    fun dismissBioPrompt() {
        _showBioPrompt.value = false
        _registeredAddress.value = null
        navigateBack()
    }

    fun addAddressToNostrBio() {
        val address = _registeredAddress.value ?: return
        val signer = buildSigner() ?: return
        _showBioPrompt.value = false
        _registeredAddress.value = null
        _lightningAddressLoading.value = true
        _lightningAddressError.value = null

        accountScope.launch {
            val published = try {
                OwnProfilePublisher(relayPool, eventRepo).publish(signer, mapOf("lud16" to address)) ==
                    OwnProfilePublisher.Result.PUBLISHED
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WalletVM", "Adding the lightning address to the profile failed: ${e.message}")
                false
            } finally {
                _lightningAddressLoading.value = false
            }
            if (!published) {
                _lightningAddressError.value =
                    "Your address is registered, but it couldn't be added to your profile. You can add it in Edit Profile."
            } else if (_currentPage.value is WalletPage.LightningAddressSetup) {
                navigateBack()
            }
        }
    }

    fun deleteLightningAddress() {
        _lightningAddressLoading.value = true
        _lightningAddressError.value = null
        accountScope.launch {
            val result = sparkRepo.deleteLightningAddress()
            result.fold(
                onSuccess = {
                    _lightningAddress.value = null
                },
                onFailure = { e ->
                    _lightningAddressError.value = e.message ?: "Failed to delete address"
                }
            )
            _lightningAddressLoading.value = false
        }
    }

    fun resetAddressSetupState() {
        _addressAvailable.value = null
        _addressCheckLoading.value = false
        _lightningAddressError.value = null
    }

    // --- Send flow ---

    fun updateSendInput(value: String) {
        _sendInput.value = value
        _sendError.value = null
    }

    fun setSendAmount(value: String) {
        _sendAmount.value = value
    }

    fun updateSendAmount(digit: Char) {
        val current = _sendAmount.value
        if (current.length < 10) {
            _sendAmount.value = current + digit
        }
    }

    fun sendAmountBackspace() {
        val current = _sendAmount.value
        if (current.isNotEmpty()) {
            _sendAmount.value = current.dropLast(1)
        }
    }

    fun processInput(input: String = _sendInput.value) {
        val trimmed = input.trim()
            .removePrefix("lightning:").removePrefix("LIGHTNING:")
            .let { it.removePrefix("bitcoin:").removePrefix("BITCOIN:") }
        _sendError.value = null

        when {
            Noffer.isNofferString(trimmed) -> {
                val noffer = Noffer.decodeOrNull(trimmed)
                if (noffer == null) {
                    _sendError.value = "Invalid CLINK offer"
                    return
                }
                // Resolve the offer service's profile so the send pages and
                // transaction history can show the payee by name.
                eventRepo.requestProfileIfMissing(noffer.pubkey)
                if (noffer.pricing == NofferPricing.FIXED) {
                    // Amount is baked into the offer — go straight to the invoice.
                    resolveNofferInvoice(noffer, null)
                } else {
                    _sendAmount.value = ""
                    navigateTo(WalletPage.SendAmount(noffer.raw))
                }
            }
            trimmed.lowercase().startsWith("lnbc") -> {
                val decoded = Bolt11.decode(trimmed)
                if (decoded == null) {
                    _sendError.value = "Invalid BOLT11 invoice"
                    return
                }
                if (decoded.isExpired()) {
                    _sendError.value = "Invoice has expired"
                    return
                }
                navigateTo(WalletPage.SendConfirm(
                    invoice = trimmed,
                    amountSats = decoded.amountSats,
                    paymentHash = decoded.paymentHash,
                    description = decoded.description
                ))
            }
            trimmed.contains("@") && trimmed.contains(".") -> {
                _sendAmount.value = ""
                navigateTo(WalletPage.SendAmount(trimmed))
            }
            else -> {
                _sendError.value = "Enter a lightning address (user@domain), BOLT11 invoice, or CLINK offer"
            }
        }
    }

    fun resolveLightningAddress(address: String, amountSats: Long) {
        // The SendAmount page is shared between lightning addresses and CLINK
        // offers — route noffer-shaped input through the kind-21001 RPC.
        if (Noffer.isNofferString(address)) {
            val noffer = Noffer.decodeOrNull(address)
            if (noffer == null) {
                _sendError.value = "Invalid CLINK offer"
                return
            }
            resolveNofferInvoice(noffer, amountSats)
            return
        }
        _isLoading.value = true
        accountScope.launch {
            try {
                lightningAddressConfirmPage(address, amountSats, httpClient).fold(
                    onSuccess = { navigateTo(it) },
                    onFailure = { _sendError.value = it.message ?: "Failed to resolve address" }
                )
            } catch (e: Exception) {
                _sendError.value = e.message ?: "Failed to resolve address"
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * Request a bolt11 invoice for a CLINK offer via the kind-21001 RPC and
     * move to the confirm page. [amountSats] is null for Fixed offers (the
     * service knows the price).
     */
    private fun resolveNofferInvoice(noffer: NofferData, amountSats: Long?) {
        _isLoading.value = true
        accountScope.launch {
            try {
                val signer = getSigner() ?: buildSigner()
                if (signer == null) {
                    _sendError.value = "Sign in with a key that can sign to pay an offer"
                    return@launch
                }
                val invoice = NofferClient.requestInvoice(noffer, signer, amountSats)
                val payeeName = eventRepo.getProfileData(noffer.pubkey)?.displayString
                navigateTo(offerConfirmPage(noffer, amountSats, invoice, payeeName))
            } catch (e: NofferException) {
                _sendError.value = if (e.code == 5 && e.rangeMin != null && e.rangeMax != null) {
                    "Amount out of range: ${e.rangeMin}-${e.rangeMax} sats"
                } else {
                    e.message ?: "Failed to resolve offer"
                }
            } catch (e: Exception) {
                _sendError.value = e.message ?: "Failed to resolve offer"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun prepareFee(invoice: String) {
        if (_walletMode.value != WalletMode.SPARK) {
            _feeState.value = FeeState.Unavailable
            return
        }
        _feeState.value = FeeState.Loading
        accountScope.launch {
            sparkRepo.prepareSendPayment(invoice).fold(
                onSuccess = { (feeSats, prepareData) ->
                    _preparedPaymentData = prepareData
                    _feeState.value = if (feeSats != null) FeeState.Estimated(feeSats) else FeeState.Unavailable
                },
                onFailure = {
                    _feeState.value = FeeState.Unavailable
                }
            )
        }
    }

    private fun clearFeeState() {
        _feeState.value = FeeState.Idle
        _preparedPaymentData = null
    }

    fun payInvoice(invoice: String) {
        navigateTo(WalletPage.Sending(invoice))
        accountScope.launch {
            val preparedData = _preparedPaymentData
            clearFeeState()

            val result = if (preparedData != null && _walletMode.value == WalletMode.SPARK) {
                sparkRepo.sendPreparedPayment(preparedData)
            } else {
                activeProvider.payInvoice(invoice)
            }

            result.fold(
                onSuccess = {
                    pageStack.removeAt(pageStack.lastIndex)
                    val resultPage = WalletPage.SendResult(true, "Payment sent!")
                    pageStack.add(resultPage)
                    _currentPage.value = resultPage
                    refreshBalance()
                },
                onFailure = { e ->
                    pageStack.removeAt(pageStack.lastIndex)
                    val resultPage = WalletPage.SendResult(false, e.message ?: "Payment failed")
                    pageStack.add(resultPage)
                    _currentPage.value = resultPage
                }
            )
        }
    }

    // --- Receive flow ---

    fun updateReceiveAmount(digit: Char) {
        val current = _receiveAmount.value
        if (current.length >= 12) return
        if (digit == '.') {
            if (current.contains('.')) return
            _receiveAmount.value = if (current.isEmpty()) "0." else "$current."
            return
        }
        _receiveAmount.value = current + digit
    }

    fun receiveAmountBackspace() {
        val current = _receiveAmount.value
        if (current.isNotEmpty()) {
            _receiveAmount.value = current.dropLast(1)
        }
    }

    fun setReceiveAmount(value: String) {
        _receiveAmount.value = value
    }

    fun generateInvoice(amountSats: Long, description: String = "", expirySecs: Int = 3600) {
        _isLoading.value = true
        accountScope.launch {
            val result = activeProvider.makeInvoice(amountSats * 1000, description, expirySecs)
            result.fold(
                onSuccess = { invoice ->
                    navigateTo(WalletPage.ReceiveInvoice(invoice, amountSats))
                    startSyncPolling()
                },
                onFailure = { e ->
                    _sendError.value = e.message ?: "Failed to create invoice"
                }
            )
            _isLoading.value = false
        }
    }

    // --- Transactions ---

    fun loadTransactions() {
        _isLoading.value = true
        _transactionsError.value = null
        _hasMoreTransactions.value = true
        accountScope.launch {
            // Kick off sync + zap receipt fetch in background (don't block)
            if (_walletMode.value == WalletMode.SPARK) {
                launch { sparkRepo.syncWallet() }
            }
            val zapJob = launch { fetchUserZapReceipts() }

            // Show transactions immediately using whatever zap data we already have cached
            val mapped = withContext(Dispatchers.IO) {
                val zapMaps = eventRepo.getZapReceiptCounterparties()
                val result = activeProvider.listTransactions()
                result.map { txs -> enrichTransactions(txs, zapMaps) }
            }
            mapped.fold(
                onSuccess = { txs ->
                    _transactions.value = dedupTransactions(txs)
                    _hasMoreTransactions.value = txs.size >= 50
                    requestMissingProfiles(txs)
                },
                onFailure = { e -> _transactionsError.value = e.message ?: "Failed to load transactions" }
            )
            _isLoading.value = false

            // After zap receipts arrive, re-enrich to pick up newly fetched counterparties
            zapJob.join()
            val current = _transactions.value
            if (current.isNotEmpty()) {
                val reEnriched = withContext(Dispatchers.IO) {
                    val zapMaps = eventRepo.getZapReceiptCounterparties()
                    enrichTransactions(current, zapMaps)
                }
                if (reEnriched != current) {
                    _transactions.value = dedupTransactions(reEnriched)
                    requestMissingProfiles(reEnriched)
                }
            }
        }
    }

    /**
     * Collapse exact backend duplicates and order transactions deterministically.
     *
     * A self-send surfaces as two records sharing one payment hash — one
     * outgoing, one incoming. Both legs must survive (we only drop repeats of
     * the same (paymentHash, type)), and on a timestamp tie the incoming
     * "received" leg sorts above its outgoing "sent" leg so the conclusion of
     * the payment reads on top. Mirrors iOS WalletStore.dedupTransactions.
     */
    private fun dedupTransactions(txs: List<WalletTransaction>): List<WalletTransaction> =
        txs.distinctBy { it.paymentHash to it.type }
            .sortedWith(
                compareByDescending<WalletTransaction> { it.settledAt ?: it.createdAt }
                    .thenBy { if (it.type == "incoming") 0 else 1 }
            )

    private fun enrichTransactions(
        txs: List<WalletTransaction>,
        zapMaps: EventRepository.ZapCounterpartyMaps
    ): List<WalletTransaction> {
        return txs.map { tx ->
            if (tx.counterpartyPubkey != null) tx
            else {
                val pubkey = extractCounterpartyPubkey(tx, zapMaps)
                if (pubkey != null && tx.type == "outgoing") {
                    ZapSender.persistRecipient(tx.paymentHash, pubkey)
                }
                tx.copy(counterpartyPubkey = pubkey)
            }
        }
    }

    private fun requestMissingProfiles(txs: List<WalletTransaction>) {
        val missing = txs.mapNotNull { it.counterpartyPubkey }
            .distinct()
            .filter { eventRepo.getProfileData(it) == null }
        missing.forEach { eventRepo.requestProfileIfMissing(it) }
        if (missing.isNotEmpty()) {
            accountScope.launch {
                delay(3_000)
                _profileRefreshKey.value++
            }
        }
    }

    fun loadMoreTransactions() {
        if (_isLoadingMore.value) return
        _isLoadingMore.value = true
        accountScope.launch {
            val currentSize = _transactions.value.size
            val mapped = withContext(Dispatchers.IO) {
                val zapMaps = eventRepo.getZapReceiptCounterparties()
                val result = activeProvider.listTransactions(limit = 50, offset = currentSize)
                result.map { txs ->
                    txs.map { tx ->
                        if (tx.counterpartyPubkey != null) tx
                        else {
                            val pubkey = extractCounterpartyPubkey(tx, zapMaps)
                            if (pubkey != null && tx.type == "outgoing") {
                                ZapSender.persistRecipient(tx.paymentHash, pubkey)
                            }
                            tx.copy(counterpartyPubkey = pubkey)
                        }
                    }
                }
            }
            mapped.fold(
                onSuccess = { txs ->
                    _transactions.value = dedupTransactions(_transactions.value + txs)
                    _hasMoreTransactions.value = txs.size >= 50
                    val missing = txs.mapNotNull { it.counterpartyPubkey }
                        .distinct()
                        .filter { eventRepo.getProfileData(it) == null }
                    missing.forEach { eventRepo.requestProfileIfMissing(it) }
                    if (missing.isNotEmpty()) {
                        accountScope.launch {
                            delay(3_000)
                            _profileRefreshKey.value++
                        }
                    }
                },
                onFailure = { /* silently ignore pagination errors */ }
            )
            _isLoadingMore.value = false
        }
    }

    /**
     * One-shot relay queries for kind 9735 zap receipts involving the current user.
     * Fetches both incoming (p tag = us) and outgoing (P tag = us) receipts.
     * Events auto-persist to ObjectBox via the normal relay event pipeline.
     */
    private suspend fun fetchUserZapReceipts() {
        val pubkey = keyRepo.getPubkeyHex() ?: run {
            Log.d("WalletBackup", "fetchUserZapReceipts: no pubkey")
            return
        }
        val ts = System.currentTimeMillis()

        // Incoming: receipts where we're the recipient (lowercase p tag)
        val inSubId = "zap-rcpt-in-$ts"
        val inFilter = Filter(kinds = listOf(9735), pTags = listOf(pubkey), limit = 1000)
        relayPool.sendToReadRelays(ClientMessage.req(inSubId, inFilter))

        // Outgoing: receipts where we're the sender (uppercase P tag)
        // Not all relays index #P, but those that do will return our outgoing zap receipts.
        val outSubId = "zap-rcpt-out-$ts"
        val outFilter = Filter(kinds = listOf(9735), bigPTags = listOf(pubkey), limit = 1000)
        relayPool.sendToReadRelays(ClientMessage.req(outSubId, outFilter))

        // Wait for EOSE from both in parallel
        coroutineScope {
            launch { withTimeoutOrNull(5_000) { relayPool.eoseSignals.first { it == inSubId } } }
            launch { withTimeoutOrNull(5_000) { relayPool.eoseSignals.first { it == outSubId } } }
        }
        relayPool.closeOnAllRelays(inSubId)
        relayPool.closeOnAllRelays(outSubId)
    }

    /**
     * Extract the counterparty pubkey from a transaction.
     * Uses persisted zap receipts (kind 9735) from ObjectBox — survives app restarts.
     * Falls back to ZapSender in-memory map and description parsing.
     */
    private fun extractCounterpartyPubkey(
        tx: WalletTransaction,
        zapMaps: EventRepository.ZapCounterpartyMaps
    ): String? {
        if (tx.type == "outgoing") {
            zapMaps.recipients[tx.paymentHash]?.let { return it }
            ZapSender.getZapRecipient(tx.paymentHash)?.let { return it }
        } else {
            zapMaps.senders[tx.paymentHash]?.let { return it }
        }

        // Fuzzy match by amount + timestamp (handles Spark wrapped invoices)
        val bucket = tx.createdAt / 60
        for (off in -5L..5L) {
            val key = "${tx.amountMsats}:${bucket + off}"
            zapMaps.byAmountTime[key]?.let { (sender, recipient) ->
                if (tx.type == "outgoing" && recipient != null) return recipient
                if (tx.type == "incoming" && sender != null) return sender
            }
        }

        // Fallback: try parsing description as kind 9734 zap request
        val desc = tx.description ?: return null
        return try {
            val event = NostrEvent.fromJson(desc)
            if (event.kind != 9734) return null
            if (tx.type == "outgoing") {
                event.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)
            } else {
                event.pubkey
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getProfileData(pubkey: String) = eventRepo.getProfileData(pubkey)

    // --- Sync polling for receive ---

    private fun startSyncPolling() {
        syncPollJob?.cancel()
        if (_walletMode.value != WalletMode.SPARK) return
        syncPollJob = accountScope.launch {
            while (_currentPage.value is WalletPage.ReceiveInvoice) {
                sparkRepo.syncWallet()
                delay(3_000)
            }
        }
    }

    private fun stopSyncPolling() {
        syncPollJob?.cancel()
        syncPollJob = null
    }

    // --- Relay Backup / Restore ---

    private fun buildSigner(): NostrSigner? {
        return when (keyRepo.getSigningMode()) {
            SigningMode.LOCAL -> {
                val keypair = keyRepo.getKeypair() ?: return null
                LocalSigner(keypair.privkey, keypair.pubkey)
            }
            SigningMode.REMOTE -> {
                val pubkey = keyRepo.getPubkeyHex() ?: return null
                val pkg = keyRepo.getSignerPackage() ?: return null
                val cr = contentResolver ?: return null
                RemoteSigner(pubkey, cr, pkg)
            }
            SigningMode.READ_ONLY -> null
        }
    }

    fun backupToRelay() {
        val mnemonic = sparkRepo.getMnemonic() ?: return
        val signer = buildSigner() ?: run {
            _backupStatus.value = BackupStatus.Error("No signing key available")
            return
        }

        _backupStatus.value = BackupStatus.InProgress
        accountScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "backup: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val event = withContext(Dispatchers.Default) {
                    Nip78.createBackupEvent(signer, mnemonic)
                }
                val tEncrypt = System.currentTimeMillis()
                Log.d("WalletBackup", "backup: createBackupEvent (encrypt+sign) took ${tEncrypt - tConn}ms")
                val msg = ClientMessage.event(event)
                val sent = relayPool.sendToWriteRelays(msg)
                Log.d("WalletBackup", "backup: sendToWriteRelays sent=$sent +${System.currentTimeMillis() - tEncrypt}ms (total ${System.currentTimeMillis() - t0}ms)")
                if (sent > 0) {
                    _backupStatus.value = BackupStatus.Success
                    _backupMissing.value = false
                    // Allow relays time to index the event, then refresh statuses
                    delay(3_000)
                    checkRelayBackupStatuses()
                } else {
                    _backupStatus.value = BackupStatus.Error("No relays accepted the backup")
                }
            } catch (e: Exception) {
                _backupStatus.value = BackupStatus.Error(e.message ?: "Backup failed")
            }
        }
    }

    fun resetBackupStatus() {
        _backupStatus.value = BackupStatus.None
    }

    fun searchRelayBackup() {
        val signer = buildSigner() ?: run {
            _restoreFromRelayStatus.value = RestoreFromRelayStatus.Error("No signing key available")
            return
        }

        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Searching
        accountScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "search: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val pubkey = signer.pubkeyHex
                val ts = System.currentTimeMillis()
                val subId = "wallet-backup-$ts"
                val filter = Nip78.backupFilter(pubkey)
                // Collect events until enough relays EOSE
                val seenEventIds = mutableSetOf<String>()
                val events = mutableListOf<NostrEvent>()
                var eoseCount = 0
                var foundSparkBackup = false
                Log.d("WalletBackup", "search: connected=${relayPool.connectedCount.value} read=${relayPool.getReadRelayUrls().size} all=${relayPool.getRelayUrls().size}")
                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && seenEventIds.add(relayEvent.event.id)) {
                            val dTag = Nip78.extractDTag(relayEvent.event)
                            if (dTag != null && dTag.startsWith("spark-wallet-backup")) {
                                foundSparkBackup = true
                                Log.d("WalletBackup", "search: spark backup d=$dTag from=${relayEvent.relayUrl} +${System.currentTimeMillis() - tConn}ms")
                            }
                            events.add(relayEvent.event)
                        }
                    }
                }
                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) {
                            eoseCount++
                            Log.d("WalletBackup", "search: EOSE $eoseCount +${System.currentTimeMillis() - tConn}ms")
                        }
                    }
                }
                yield() // ensure collectors are subscribed before sending REQ
                val allCount = relayPool.getRelayUrls().size
                val minEose = (allCount * 2 + 2) / 3 // 2/3 majority
                relayPool.sendToAll(ClientMessage.req(subId, filter))
                Log.d("WalletBackup", "search: REQ sent to $allCount relays (need $minEose EOSE) +${System.currentTimeMillis() - tConn}ms")

                // Wait for 2/3 of relays, or early-exit if backup found + majority
                withTimeoutOrNull(10_000) {
                    while (eoseCount < allCount) {
                        delay(200)
                        if (eoseCount >= minEose && (foundSparkBackup || eoseCount >= allCount - 2)) break
                    }
                }
                val tEose = System.currentTimeMillis()
                Log.d("WalletBackup", "search: EOSE wait done $eoseCount/$allCount events=${events.size} (deduped) took ${tEose - tConn}ms (total ${tEose - t0}ms)")
                collectJob.cancel()
                eoseJob.cancel()
                relayPool.closeOnAllRelays(subId)

                // Filter to spark-wallet-backup events only, group by d-tag (keep newest per wallet)
                val sparkEvents = events.filter { event ->
                    val dTag = Nip78.extractDTag(event)
                    dTag != null && dTag.startsWith("spark-wallet-backup") && !Nip78.isDeletedBackup(event)
                }
                Log.d("WalletBackup", "search: ${sparkEvents.size} valid spark events out of ${events.size} total")

                // Group by d-tag and keep the newest event per wallet
                val newestPerWallet = sparkEvents
                    .groupBy { Nip78.extractDTag(it) }
                    .mapValues { (_, evts) -> evts.maxByOrNull { it.created_at }!! }
                    .values.sortedByDescending { it.created_at }

                if (newestPerWallet.isEmpty()) {
                    Log.d("WalletBackup", "search: no valid spark backup (total ${System.currentTimeMillis() - t0}ms)")
                    _restoreFromRelayStatus.value = RestoreFromRelayStatus.NotFound
                    return@launch
                }

                // Decrypt all unique wallet backups
                val tDecrypt = System.currentTimeMillis()
                val decrypted = withContext(Dispatchers.Default) {
                    newestPerWallet.mapNotNull { event ->
                        val mnemonic = Nip78.decryptBackup(signer, event)
                        if (mnemonic != null) {
                            BackupEntry(
                                mnemonic = mnemonic,
                                walletId = Nip78.extractWalletId(event),
                                createdAt = event.created_at
                            )
                        } else {
                            Log.d("WalletBackup", "search: decrypt FAILED for d=${Nip78.extractDTag(event)}")
                            null
                        }
                    }
                }
                Log.d("WalletBackup", "search: decrypted ${decrypted.size}/${newestPerWallet.size} in ${System.currentTimeMillis() - tDecrypt}ms")

                when {
                    decrypted.isEmpty() -> {
                        Log.d("WalletBackup", "search: all decryptions failed (total ${System.currentTimeMillis() - t0}ms)")
                        _restoreFromRelayStatus.value = RestoreFromRelayStatus.NotFound
                    }
                    decrypted.size == 1 -> {
                        val entry = decrypted.first()
                        Log.d("WalletBackup", "search: single wallet found, ${entry.mnemonic.split(" ").size} words (total ${System.currentTimeMillis() - t0}ms)")
                        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Found(
                            mnemonic = entry.mnemonic,
                            walletId = entry.walletId,
                            createdAt = entry.createdAt
                        )
                    }
                    else -> {
                        Log.d("WalletBackup", "search: ${decrypted.size} wallets found (total ${System.currentTimeMillis() - t0}ms)")
                        _restoreFromRelayStatus.value = RestoreFromRelayStatus.MultipleFound(decrypted)
                    }
                }
            } catch (e: Exception) {
                Log.e("WalletBackup", "search: error", e)
                _restoreFromRelayStatus.value = RestoreFromRelayStatus.Error(e.message ?: "Search failed")
            }
        }
    }

    fun restoreFromRelayBackup() {
        val status = _restoreFromRelayStatus.value
        Log.d("WalletBackup", "restoreFromRelayBackup: status=${status::class.simpleName}")
        if (status !is RestoreFromRelayStatus.Found) return
        Log.d("WalletBackup", "restoreFromRelayBackup: restoring wallet ${status.walletId}, ${status.mnemonic.split(" ").size} words")
        if (!restoreSparkWallet(status.mnemonic)) return // stay on the page, which shows why
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Idle
        navigateHome()
    }

    fun selectBackupToRestore(entry: BackupEntry) {
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Found(
            mnemonic = entry.mnemonic,
            walletId = entry.walletId,
            createdAt = entry.createdAt
        )
    }

    fun resetRestoreFromRelayStatus() {
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Idle
    }

    // --- Relay Backup Status & Delete ---

    fun checkRelayBackupStatuses() {
        val mnemonic = sparkRepo.getMnemonic() ?: return
        val pubkey = keyRepo.getPubkeyHex() ?: return

        _relayBackupCheckLoading.value = true
        accountScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "statusCheck: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val relayUrls = relayPool.getRelayUrls()
                val filter = Nip78.backupFilterForDTag(pubkey, mnemonic)
                val ts = System.currentTimeMillis()
                val subId = "relay-status-$ts"

                // Track which relays returned a valid backup
                val relaysWithBackup = mutableSetOf<String>()
                // Track EOSE count to know when all relays have responded
                var eoseCount = 0
                val relayCount = relayUrls.size
                val minEose = (relayCount * 2 + 2) / 3 // 2/3 majority

                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && !Nip78.isDeletedBackup(relayEvent.event)) {
                            Log.d("WalletBackup", "statusCheck: backup found on ${relayEvent.relayUrl} +${System.currentTimeMillis() - tConn}ms")
                            relaysWithBackup.add(relayEvent.relayUrl)
                        }
                    }
                }

                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) {
                            eoseCount++
                            Log.d("WalletBackup", "statusCheck: EOSE $eoseCount/$relayCount +${System.currentTimeMillis() - tConn}ms")
                        }
                    }
                }
                yield() // ensure both collectors are subscribed before sending REQ

                relayPool.sendToAll(ClientMessage.req(subId, filter))
                Log.d("WalletBackup", "statusCheck: REQ sent to $relayCount relays (need $minEose EOSE)")

                // Wait until 2/3 of relays respond or timeout
                withTimeoutOrNull(8_000) {
                    while (eoseCount < relayCount) {
                        delay(200)
                        if (eoseCount >= minEose) break
                    }
                }
                Log.d("WalletBackup", "statusCheck: done EOSE=$eoseCount/$relayCount backupOn=${relaysWithBackup.size} relays (total ${System.currentTimeMillis() - t0}ms)")
                collectJob.cancel()
                eoseJob.cancel()
                relayPool.closeOnAllRelays(subId)

                val statuses = relayUrls.map { url ->
                    RelayBackupInfo(relayUrl = url, hasBackup = url in relaysWithBackup)
                }
                _relayBackupStatuses.value = statuses
                // Only flag backup as missing if a majority of relays responded
                val minResponses = (relayCount + 1) / 2 // at least half
                _backupMissing.value = eoseCount >= minResponses && statuses.none { it.hasBackup }
            } catch (_: Exception) {
                // Keep existing statuses on error
            }
            _relayBackupCheckLoading.value = false
        }
    }

    fun deleteRelayBackup() {
        val signer = buildSigner() ?: run {
            _deleteBackupStatus.value = DeleteBackupStatus.Error("No signing key available")
            return
        }

        _deleteBackupStatus.value = DeleteBackupStatus.InProgress
        accountScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                // Query relays for ALL backup events from this author
                val pubkey = signer.pubkeyHex
                val ts = System.currentTimeMillis()
                val subId = "delete-backup-$ts"
                val filter = Nip78.backupFilter(pubkey)

                val seenEventIds = mutableSetOf<String>()
                val events = mutableListOf<NostrEvent>()
                var eoseCount = 0
                val relayCount = relayPool.getReadRelayUrls().size
                val minEose = (relayCount * 2 + 2) / 3 // 2/3 majority
                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && seenEventIds.add(relayEvent.event.id)) {
                            Log.d("WalletBackup", "delete: event d=${Nip78.extractDTag(relayEvent.event)} from=${relayEvent.relayUrl} +${System.currentTimeMillis() - t0}ms")
                            events.add(relayEvent.event)
                        }
                    }
                }
                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) {
                            eoseCount++
                            Log.d("WalletBackup", "delete: EOSE $eoseCount/$relayCount +${System.currentTimeMillis() - t0}ms")
                        }
                    }
                }
                yield()
                relayPool.sendToReadRelays(ClientMessage.req(subId, filter))
                Log.d("WalletBackup", "delete: REQ sent to $relayCount read relays (need $minEose EOSE)")

                withTimeoutOrNull(8_000) {
                    while (eoseCount < relayCount) {
                        delay(200)
                        if (eoseCount >= minEose) break
                    }
                }
                val tQuery = System.currentTimeMillis()
                Log.d("WalletBackup", "delete: query done EOSE=$eoseCount/$relayCount events=${events.size} (deduped) took ${tQuery - t0}ms")
                collectJob.cancel()
                eoseJob.cancel()
                relayPool.closeOnAllRelays(subId)

                // Tombstone every unique d-tag found (skip already-deleted ones)
                val dTags = events
                    .filter { !Nip78.isDeletedBackup(it) }
                    .mapNotNull { Nip78.extractDTag(it) }
                    .distinct()

                if (dTags.isEmpty()) {
                    Log.d("WalletBackup", "delete: no active backups to delete (total ${System.currentTimeMillis() - t0}ms)")
                    _deleteBackupStatus.value = DeleteBackupStatus.Success
                    _relayBackupStatuses.value = emptyList()
                    return@launch
                }

                var totalSent = 0
                for (dTag in dTags) {
                    val tombstone = withContext(Dispatchers.Default) {
                        Nip78.createDeleteEventForDTag(signer, dTag)
                    }
                    totalSent += relayPool.sendToAllRelays(ClientMessage.event(tombstone))
                }
                Log.d("WalletBackup", "delete: sent ${dTags.size} tombstones to $totalSent relay slots (total ${System.currentTimeMillis() - t0}ms)")

                if (totalSent > 0) {
                    _deleteBackupStatus.value = DeleteBackupStatus.Success
                    // Allow relays time to index tombstones, then refresh statuses
                    delay(3_000)
                    checkRelayBackupStatuses()
                } else {
                    _deleteBackupStatus.value = DeleteBackupStatus.Error("No relays accepted the delete")
                }
            } catch (e: Exception) {
                _deleteBackupStatus.value = DeleteBackupStatus.Error(e.message ?: "Delete failed")
            }
        }
    }

    fun resetDeleteBackupStatus() {
        _deleteBackupStatus.value = DeleteBackupStatus.Idle
    }

    /**
     * Tombstone only the NWC connection backup (kind 30078, d-tag
     * `nwc-wallet-backup`) on relays — scoped so it doesn't wipe a Spark
     * mnemonic backup. Shares [_deleteBackupStatus] for UI feedback.
     */
    fun deleteNwcRelayBackup() = tombstoneRelayBackup(Nip78.NWC_BACKUP_D_TAG)

    /**
     * Tombstone only the active Spark wallet's backup (kind 30078, d-tag
     * `spark-wallet-backup:<walletId>`) — scoped so it doesn't wipe an NWC
     * connection backup.
     */
    fun deleteSparkRelayBackup() {
        val mnemonic = sparkRepo.getMnemonic() ?: run {
            _deleteBackupStatus.value = DeleteBackupStatus.Error("No Spark wallet loaded")
            return
        }
        tombstoneRelayBackup(Nip78.buildBackupDTag(Nip78.computeWalletId(mnemonic)))
    }

    /**
     * Publish an empty kind 30078 tombstone (replaceable by d-tag) for [dTag]
     * so relays replace the stored backup with a deleted marker. Scoped
     * counterpart to [deleteRelayBackup] (which nukes every backup d-tag).
     */
    private fun tombstoneRelayBackup(dTag: String) {
        val signer = buildSigner() ?: run {
            _deleteBackupStatus.value = DeleteBackupStatus.Error("No signing key available")
            return
        }
        _deleteBackupStatus.value = DeleteBackupStatus.InProgress
        accountScope.launch {
            try {
                relayPool.ensureWriteRelaysConnected()
                val tombstone = withContext(Dispatchers.Default) {
                    Nip78.createDeleteEventForDTag(signer, dTag)
                }
                val totalSent = relayPool.sendToAllRelays(ClientMessage.event(tombstone))
                Log.d("WalletBackup", "delete: tombstone dTag=$dTag sent to $totalSent relay slots")
                _deleteBackupStatus.value = if (totalSent > 0) {
                    DeleteBackupStatus.Success
                } else {
                    DeleteBackupStatus.Error("No relays accepted the delete")
                }
            } catch (e: Exception) {
                _deleteBackupStatus.value = DeleteBackupStatus.Error(e.message ?: "Delete failed")
            }
        }
    }
}

/**
 * The confirm page for paying [amountSats] to a lightning address. It only opens for an
 * invoice for exactly that amount.
 */
internal suspend fun lightningAddressConfirmPage(
    address: String,
    amountSats: Long,
    httpClient: OkHttpClient
): Result<WalletPage.SendConfirm> {
    fun problem(message: String) = Result.failure<WalletPage.SendConfirm>(Exception(message))

    val amountMsats = InvoiceAmountCheck.askedMsats(amountSats)
        ?: return problem("Amount out of range: 1-${Bolt11.MAX_SATS} sats")
    val payInfo = Nip57.resolveLud16(address, httpClient)
        ?: return problem("Could not resolve lightning address")
    if (amountMsats < payInfo.minSendable || amountMsats > payInfo.maxSendable) {
        return problem("Amount out of range: ${payInfo.minSendable / 1000}-${payInfo.maxSendable / 1000} sats")
    }
    val invoice = Nip57.fetchSimpleInvoice(payInfo.callback, amountMsats, httpClient).getOrElse {
        return if (it is InvoiceMismatchException) Result.failure(it) else problem("Failed to fetch invoice")
    }
    val decoded = Bolt11.decode(invoice)
    return Result.success(WalletPage.SendConfirm(
        invoice = invoice,
        amountSats = amountSats,
        paymentHash = decoded?.paymentHash,
        description = decoded?.description ?: address
    ))
}

/**
 * The confirm page for an offer's invoice, which always shows the invoice's own amount.
 * [typedSats] is null when the service sets the price. Throws [InvoiceMismatchException]
 * when the invoice isn't for the typed amount, or its amount can't be read.
 */
internal fun offerConfirmPage(
    noffer: NofferData,
    typedSats: Long?,
    invoice: String,
    payeeName: String?
): WalletPage.SendConfirm {
    val checked = checkedOfferInvoice(invoice, typedSats)
    val decoded = Bolt11.decode(invoice)
    // Map the payment hash to the offer's service pubkey so the
    // transaction history resolves the payee's profile, same as zaps.
    decoded?.paymentHash?.let { ZapSender.persistRecipient(it, noffer.pubkey) }
    return WalletPage.SendConfirm(
        invoice = invoice,
        // The page shows whole sats: round up, so it never shows less than will be paid.
        amountSats = (checked.msats + 999) / 1000,
        paymentHash = decoded?.paymentHash,
        description = decoded?.description?.takeIf { it.isNotBlank() }
            ?: payeeName?.let { "CLINK offer to $it" }
            ?: "CLINK offer"
    )
}
