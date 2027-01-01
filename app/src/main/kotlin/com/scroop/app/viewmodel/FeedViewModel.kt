package com.scroop.app.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.Keys
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.util.AnonNameGenerator
import com.scroop.app.relay.HttpClientFactory
import com.scroop.app.relay.Relay
import com.scroop.app.relay.RelayLifecycleManager
import com.scroop.app.relay.OutboxRouter
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayHealthTracker
import com.scroop.app.relay.RelayPool
import com.scroop.app.relay.RelayScoreBoard
import com.scroop.app.relay.ScoredRelay
import com.scroop.app.relay.SubscriptionManager
import com.scroop.app.repo.BlossomRepository
import com.scroop.app.repo.BookmarkRepository
import com.scroop.app.repo.BookmarkSetRepository
import com.scroop.app.repo.ContactRepository
import com.scroop.app.repo.DmRepository
import com.scroop.app.repo.GroupRepository
import com.scroop.app.db.EventPersistence
import com.scroop.app.db.WispObjectBox
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.ExtendedNetworkRepository
import com.scroop.app.repo.SocialGraphDb
import com.scroop.app.repo.Nip05Repository
import com.scroop.app.repo.KeyRepository
import com.scroop.app.repo.InterestRepository
import com.scroop.app.repo.ListRepository
import com.scroop.app.repo.MetadataFetcher
import com.scroop.app.repo.DeletedEventsRepository
import com.scroop.app.repo.LiveStreamRepository
import com.scroop.app.repo.MuteRepository
import com.scroop.app.repo.NotificationRepository
import com.scroop.app.repo.PinRepository
import com.scroop.app.repo.ProfileRepository
import com.scroop.app.repo.NwcRepository
import com.scroop.app.repo.SparkRepository
import com.scroop.app.repo.WalletMode
import com.scroop.app.repo.WalletModeRepository
import com.scroop.app.repo.WalletProvider
import com.scroop.app.repo.CustomEmojiRepository
import com.scroop.app.repo.InterfacePreferences
import com.scroop.app.repo.PowPreferences
import com.scroop.app.repo.SafetyPreferences
import com.scroop.app.repo.ZapPreferences
import com.scroop.app.repo.RelayHintStore
import com.scroop.app.repo.RelayInfoRepository
import com.scroop.app.repo.TranslationRepository
import com.scroop.app.repo.PaymentTargetRepository
import com.scroop.app.repo.RelayListRepository
import com.scroop.app.repo.RelaySetRepository
import com.scroop.app.repo.ZapSender
import kotlinx.coroutines.Dispatchers
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.NipA3
import com.scroop.app.nostr.RelaySet
import android.content.Context
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.toHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class FeedType { FOR_YOU, FOLLOWS, EXTENDED_FOLLOWS, RELAY, LIST }

sealed interface RelayFeedStatus {
    data object Idle : RelayFeedStatus
    data object Connecting : RelayFeedStatus
    data object Subscribing : RelayFeedStatus
    data object Streaming : RelayFeedStatus
    data object NoEvents : RelayFeedStatus
    data object TimedOut : RelayFeedStatus
    data object RateLimited : RelayFeedStatus
    data class BadRelay(val reason: String) : RelayFeedStatus
    data class Cooldown(val remainingSeconds: Int) : RelayFeedStatus
    data class ConnectionFailed(val message: String) : RelayFeedStatus
    data object Disconnected : RelayFeedStatus
}

sealed class InitLoadingState {
    // Cold-start only (skipped when cached):
    data object SearchingProfile : InitLoadingState()
    data class FoundProfile(val name: String, val picture: String?) : InitLoadingState()
    data class FindingFriends(val found: Int, val total: Int) : InitLoadingState()

    // Common path (both cold and warm):
    data class DiscoveringNetwork(val fetched: Int, val total: Int) : InitLoadingState()
    data class ExpandingRelays(val relayCount: Int) : InitLoadingState()

    // Warm-start path (no progress bar, rotating text):
    data object WarmLoading : InitLoadingState()

    data object Subscribing : InitLoadingState()
    data object Done : InitLoadingState()
}

data class AnonSession(
    val keypair: Keys.Keypair,
    val name: String
)

class FeedViewModel(app: Application) : AndroidViewModel(app) {
    private val accountScope = AccountSessionScope(viewModelScope)
    private val _accountSwitching = MutableStateFlow(false)
    val accountSwitching: StateFlow<Boolean> = _accountSwitching
    private val _accountGeneration = MutableStateFlow(0L)
    val accountGeneration: StateFlow<Long> = _accountGeneration
    // -- Infrastructure --
    val keyRepo = KeyRepository(app)
    private val pubkeyHex: String? = keyRepo.getPubkeyHex()

    /** True when the account has a local private key (i.e. not a remote/NIP-07 signer).
     *  DIP-03 private zaps require local signing for both ephemeral derivation and
     *  ECDH decryption, so this gates the UI toggle. Read live so account switches
     *  with different signing modes report correctly. */
    val hasLocalKeypair: Boolean get() = keyRepo.getKeypair() != null

    var signer: NostrSigner? = null
        private set

    private var savedSigner: NostrSigner? = null

    private val _anonMode = MutableStateFlow<AnonSession?>(null)
    val anonMode: StateFlow<AnonSession?> = _anonMode.asStateFlow()

    fun setSigner(s: NostrSigner) {
        if (_accountSwitching.value) return
        // Anon sessions sign with an ephemeral key that differs from the stored account pubkey.
        if (_anonMode.value == null && s.pubkeyHex != getUserPubkey()) return
        val changed = signer?.pubkeyHex != s.pubkeyHex
        signer = s
        zapSender.signer = s
        registerAuthSigner()
        if (changed && s.pubkeyHex == getUserPubkey()) {
            accountScope.launch(processingDispatcher) {
                bookmarkRepo.sendWaitingEdits()
                // In this order, because reading the list sends the edits that waited for it.
                muteRepo.sendWaitingEdits()
                muteRepo.retryUnread(s)
            }
        }
    }

    /** Asks the signer again to read a mute list that it failed to read. */
    fun retryMuteList() {
        val s = signer ?: return
        accountScope.launch(processingDispatcher) { muteRepo.retryUnread(s, askAgain = true) }
    }

    fun clearSigner() {
        signer = null
        zapSender.signer = null
        relayPool.setAuthSigner(null)
    }

    fun enterAnonMode() {
        if (_anonMode.value != null) return
        val anonKeypair = Keys.generate()
        val anonName = AnonNameGenerator.generate()
        if (savedSigner == null) {
            savedSigner = signer
        }
        val anonSigner = LocalSigner(anonKeypair.privkey, anonKeypair.pubkey)
        setSigner(anonSigner)
        _anonMode.value = AnonSession(anonKeypair, anonName)
        keyRepo.setAnonSessionActive(anonKeypair.pubkey.toHex(), anonName)
    }

    fun exitAnonMode() {
        val session = _anonMode.value ?: return
        session.keypair.wipe()
        _anonMode.value = null
        keyRepo.clearAnonSession()
        savedSigner?.let { setSigner(it) }
        savedSigner = null
    }

    private fun registerAuthSigner() {
        val s = signer ?: return
        relayPool.setAuthSigner { relayUrl, challenge ->
            s.signEvent(
                kind = 22242,
                content = "",
                tags = listOf(
                    listOf("relay", relayUrl),
                    listOf("challenge", challenge)
                )
            )
        }
    }

    val relayPool = RelayPool(
        prefs = app.getSharedPreferences("relay_auth_prefs_$pubkeyHex", android.content.Context.MODE_PRIVATE)
    )
    val healthTracker = RelayHealthTracker(app, pubkeyHex)
    val profileRepo = ProfileRepository(app)
    val muteRepo = MuteRepository(app, pubkeyHex)
    val nip05Repo = Nip05Repository()
    val relayHintStore = RelayHintStore(app)
    val deletedEventsRepo = DeletedEventsRepository(app, pubkeyHex)
    val eventPersistence: EventPersistence? = if (WispObjectBox.isInitialized) {
        EventPersistence(pubkeyHex)
    } else null
    val dmPersistence: com.scroop.app.db.DmPersistence? = if (WispObjectBox.isInitialized) {
        com.scroop.app.db.DmPersistence()
    } else null
    val eventRepo = EventRepository(profileRepo, muteRepo, relayHintStore).also {
        it.currentUserPubkey = pubkeyHex
        it.deletedEventsRepo = deletedEventsRepo
        it.eventPersistence = eventPersistence
        it.keyRepo = keyRepo
    }
    val contactRepo = ContactRepository(app, pubkeyHex).also {
        eventRepo.contactRepo = it
    }
    val listRepo = ListRepository(app, pubkeyHex)
    val dmRepo = DmRepository(app, pubkeyHex, dmPersistence)
    val groupRepo = GroupRepository(app, pubkeyHex)
    val liveStreamRepo = LiveStreamRepository()
    val notifRepo = NotificationRepository(app, pubkeyHex, muteRepo, eventRepo)
    val relayListRepo = RelayListRepository(app)
    val paymentTargetRepo = PaymentTargetRepository(app)
    val bookmarkRepo = BookmarkRepository(app, pubkeyHex).also {
        it.onEditsReady = { signer?.let(::publishBookmarkList) }
    }
    val bookmarkSetRepo = BookmarkSetRepository(app, pubkeyHex)
    val relaySetRepo = RelaySetRepository(app, pubkeyHex)
    val pinRepo = PinRepository(app, pubkeyHex)
    val blossomRepo = BlossomRepository(app, pubkeyHex)
    val interestRepo = InterestRepository(app, pubkeyHex, deletedEventsRepo)
    val relayInfoRepo = RelayInfoRepository()
    val relayScoreBoard = RelayScoreBoard(app, relayListRepo, contactRepo, pubkeyHex)
    val outboxRouter = OutboxRouter(relayPool, relayListRepo, relayHintStore, relayScoreBoard)
    val subManager = SubscriptionManager(relayPool)
    val lifecycleManager = RelayLifecycleManager(
        context = app,
        relayPool = relayPool,
        scope = viewModelScope,
        onReconnected = { force ->
            Log.d("RLC", "[FeedVM] onReconnected(force=$force) feedType=${feedSub.feedType.value} selectedRelay=${feedSub.selectedRelay.value} feedSize=${eventRepo.feed.value.size}")
            feedSub.subscribeFeed()
            val myPubkey = getUserPubkey()
            if (myPubkey != null) startup.subscribeDmsAndNotifications(myPubkey)
            if (force) {
                startup.fetchRelayListsForFollows()
                // After a long pause, NIP-51 lists (bookmarks, hashtag sets, media servers, etc.)
                // may be stale. Re-fetch self-data so they're up to date.
                startup.refreshSelfData()
            }
            onGroupReconnect?.invoke()
        }
    )
    val socialGraphDb = SocialGraphDb(app, pubkeyHex)
    val extendedNetworkRepo = ExtendedNetworkRepository(
        app, contactRepo, muteRepo, relayListRepo, relayPool, subManager, relayScoreBoard, pubkeyHex, socialGraphDb
    )
    val safetyPrefs = SafetyPreferences(app, pubkeyHex)
    val spamAuthorCache = com.scroop.app.repo.SpamAuthorCache()
    @Volatile
    var nspamClassifier: com.scroop.app.ml.NSpamClassifier? = null
        private set

    init {
        eventRepo.safetyPrefs = safetyPrefs
        eventRepo.extendedNetworkRepo = extendedNetworkRepo
        notifRepo.spamAuthorCache = spamAuthorCache
        notifRepo.safetyPrefs = safetyPrefs
        notifRepo.contactRepo = contactRepo
        notifRepo.extendedNetworkRepo = extendedNetworkRepo
        viewModelScope.launch(Dispatchers.Default) {
            nspamClassifier = try {
                val weights = com.scroop.app.ml.NSpamWeights.loadFromAssets(app)
                com.scroop.app.ml.NSpamClassifier(weights)
            } catch (e: Exception) {
                Log.e("FeedVM", "Failed to load nspam weights", e)
                null
            }
            notifRepo.spamClassifier = nspamClassifier
        }
    }
    val customEmojiRepo = CustomEmojiRepository(app, pubkeyHex)
    val translationRepo = TranslationRepository()
    val zapPrefs = ZapPreferences(app, pubkeyHex)
    val powPrefs = PowPreferences(app)
    private val processingDispatcher = Dispatchers.Default

    val metadataFetcher = MetadataFetcher(
        relayPool, outboxRouter, subManager, profileRepo, eventRepo,
        accountScope, processingDispatcher
    ).also {
        eventRepo.metadataFetcher = it
        it.quoteRelayProvider = {
            relayScoreBoard.getScoredRelays().take(5).map { sr -> sr.url }
        }
    }

    val interfacePrefs = InterfacePreferences(app)
    val nwcRepo = NwcRepository(app, relayPool, pubkeyHex)
    val sparkRepo = SparkRepository(app, pubkeyHex)
    val scrupleRepo = com.scroop.app.repo.scruple.ScrupleRepository(app, pubkeyHex)
    val scrupleTipReceiver = ScrupleTipReceiver(app, scrupleRepo, { getUserPubkey() })
    val walletModeRepo = WalletModeRepository(app, pubkeyHex).also { repo ->
        repo.migrateIfNeeded(
            hasSparkMnemonic = sparkRepo.hasMnemonic(),
            hasNwcConnection = nwcRepo.hasConnection(),
            hasScrupleWallet = scrupleRepo.hasWallet()
        )
    }

    val activeWalletProvider: WalletProvider
        get() = when (walletModeRepo.getBitcoinMode()) {
            WalletMode.SPARK -> sparkRepo
            else -> nwcRepo
        }

    /** True when a Bitcoin/Lightning wallet (Spark or NWC) is configured for zaps. */
    val hasBitcoinWallet: Boolean
        get() = when (walletModeRepo.getBitcoinMode()) {
            WalletMode.SPARK -> sparkRepo.hasConnection()
            WalletMode.NWC -> nwcRepo.hasConnection()
            else -> false
        }

    val zapSender = ZapSender(keyRepo, { activeWalletProvider }, relayPool, relayListRepo, { HttpClientFactory.getGeneralClient() }, interfacePrefs)
    val powManager = PowManager(powPrefs, relayPool, outboxRouter, eventRepo, accountScope)

    // -- Manager classes --
    val feedSub: FeedSubscriptionManager = FeedSubscriptionManager(
        relayPool, outboxRouter, subManager, eventRepo, contactRepo, listRepo, notifRepo,
        extendedNetworkRepo, interestRepo, keyRepo, healthTracker, relayScoreBoard, profileRepo,
        metadataFetcher, accountScope, processingDispatcher, pubkeyHex,
        getApplication<Application>().getSharedPreferences("wisp_feed", android.content.Context.MODE_PRIVATE)
    )

    val eventRouter: EventRouter = EventRouter(
        relayPool, eventRepo, contactRepo, muteRepo, notifRepo, listRepo, bookmarkRepo,
        bookmarkSetRepo, pinRepo, blossomRepo, customEmojiRepo, relayListRepo, paymentTargetRepo, interestRepo, relaySetRepo,
        relayScoreBoard, relayHintStore, keyRepo, dmRepo, extendedNetworkRepo, groupRepo, liveStreamRepo, metadataFetcher,
        getUserPubkey = { getUserPubkey() },
        getSigner = { signer },
        getFeedSubId = { feedSub.feedSubId },
        getRelayFeedSubId = { feedSub.relayFeedSubId },
        onRelayFeedEventReceived = { feedSub.onRelayFeedEventReceived() },
        scrupleTipReceiver = scrupleTipReceiver
    )

    val socialActions: SocialActionManager = SocialActionManager(
        relayPool, outboxRouter, eventRepo, contactRepo, muteRepo, notifRepo, dmRepo,
        pinRepo, deletedEventsRepo, { activeWalletProvider }, customEmojiRepo, zapSender, powPrefs, interfacePrefs,
        relayListRepo, accountScope,
        getSigner = { signer },
        getUserPubkey = { getUserPubkey() }
    )

    /** Scruple Tips (kind:9322) — send side; the receive side is `scrupleTipReceiver`. */
    val scrupleTips: ScrupleTipManager = ScrupleTipManager(
        relayPool, outboxRouter, eventRepo, scrupleRepo, accountScope,
        getSigner = { signer },
        getUserPubkey = { getUserPubkey() }
    )

    val listCrud: ListCrudManager = ListCrudManager(
        relayPool, subManager, eventRepo, listRepo, interestRepo, bookmarkSetRepo, customEmojiRepo,
        metadataFetcher, outboxRouter, relayListRepo, accountScope, processingDispatcher,
        getSigner = { signer },
        getUserPubkey = { getUserPubkey() }
    )

    val startup: StartupCoordinator = StartupCoordinator(
        relayPool, outboxRouter, subManager, eventRepo, eventPersistence, contactRepo, muteRepo, notifRepo,
        listRepo, bookmarkRepo, bookmarkSetRepo, relaySetRepo, pinRepo, blossomRepo, deletedEventsRepo, interestRepo, customEmojiRepo,
        relayListRepo, relayScoreBoard, relayHintStore, healthTracker, keyRepo,
        extendedNetworkRepo, metadataFetcher, profileRepo, relayInfoRepo, nip05Repo,
        nwcRepo, sparkRepo, walletModeRepo, dmRepo, liveStreamRepo, zapPrefs, lifecycleManager, eventRouter, feedSub,
        accountScope, processingDispatcher,
        getUserPubkey = { getUserPubkey() },
        registerAuthSigner = { registerAuthSigner() },
        fetchEmojiSets = { refs -> listCrud.fetchEmojiSets(refs) },
        getSigner = { signer },
        scrupleRepo = scrupleRepo
    )

    // -- Exposed state --
    val feed: StateFlow<List<NostrEvent>> = combine(
        feedSub.feedType, eventRepo.feed, eventRepo.relayFeed, accountSwitching
    ) { type, main, relay, switching ->
        if (switching) emptyList()
        else if (type == FeedType.RELAY) relay else main
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val liveNowStreams: StateFlow<List<com.scroop.app.repo.LiveStream>> = liveStreamRepo.liveStreams
        .map { streams ->
            streams.values
                .filter { it.chatters.isNotEmpty() }
                .sortedByDescending { it.chatters.size }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val newNoteCount: StateFlow<Int> = eventRepo.newNoteCount

    // -- New notes button visibility --
    private val settingsPrefs = app.getSharedPreferences("wisp_settings", Context.MODE_PRIVATE)
    private val _newNotesButtonHidden = MutableStateFlow(
        settingsPrefs.getBoolean("new_notes_button_hidden", false)
    )
    val newNotesButtonHidden: StateFlow<Boolean> = _newNotesButtonHidden

    fun hideNewNotesButton(permanent: Boolean) {
        _newNotesButtonHidden.value = true
        if (permanent) {
            settingsPrefs.edit().putBoolean("new_notes_button_hidden", true).apply()
        }
    }

    fun showNewNotesButton() {
        _newNotesButtonHidden.value = false
        settingsPrefs.edit().putBoolean("new_notes_button_hidden", false).apply()
    }

    val initialLoadDone: StateFlow<Boolean> = feedSub.initialLoadDone
    val initLoadingState: StateFlow<InitLoadingState> = feedSub.initLoadingState
    val feedType: StateFlow<FeedType> = feedSub.feedType
    val selectedRelay: StateFlow<String?> = feedSub.selectedRelay
    val selectedRelaySet: StateFlow<RelaySet?> = feedSub.selectedRelaySet
    val isRefreshing: StateFlow<Boolean> = feedSub.isRefreshing
    val relayFeedStatus: StateFlow<RelayFeedStatus> = feedSub.relayFeedStatus
    val loadingScreenComplete: StateFlow<Boolean> = feedSub.loadingScreenComplete
    val feedContentFilter: StateFlow<FeedContentFilter> = feedSub.feedContentFilter
    val selectedList: StateFlow<com.scroop.app.nostr.FollowSet?> = listRepo.selectedList
    val zapInProgress: StateFlow<Set<String>> = socialActions.zapInProgress
    val zapSuccess: SharedFlow<String> = socialActions.zapSuccess
    val zapError: SharedFlow<String> = socialActions.zapError
    val reactionSent: SharedFlow<Unit> = socialActions.reactionSent

    suspend fun payInvoice(bolt11: String): Boolean =
        activeWalletProvider.payInvoice(bolt11).isSuccess
    val pendingFirstFollow: StateFlow<String?> = socialActions.pendingFirstFollow
    val firstFollowCheckDone: StateFlow<Boolean> = socialActions.firstFollowCheckDone

    fun getUserPubkey(): String? = keyRepo.getPubkeyHex()
    fun resetNewNoteCount() = eventRepo.resetNewNoteCount()
    fun translateEvent(eventId: String, content: String) = translationRepo.translate(eventId, content)
    fun queueProfileFetch(pubkey: String) = metadataFetcher.queueProfileFetch(pubkey)
    fun forceProfileFetch(pubkey: String) = metadataFetcher.forceProfileFetch(pubkey)
    fun markLoadingComplete() = feedSub.markLoadingComplete()

    // -- Startup delegates --
    fun initRelays() {
        if (_accountSwitching.value) return
        interfacePrefs.reload(getUserPubkey())
        startup.initRelays()
    }
    fun setTorEnabled(enabled: Boolean) = startup.setTorEnabled(enabled)
    fun resetForAccountSwitch(clearPersisted: Boolean = false) {
        startup.resetForAccountSwitch(clearPersisted)
        groupRepo.clear()
        liveStreamRepo.clear()
    }
    fun resetForAnonSwitch() {
        startup.resetForAnonSwitch()
        groupRepo.clear()
        liveStreamRepo.clear()
    }
    fun reloadForNewAccount() {
        val pk = getUserPubkey()
        safetyPrefs.reload(pk)
        interfacePrefs.reload(pk)
        startup.reloadForNewAccount()
        groupRepo.reload(pk)
        scrupleTipReceiver.reload(pk)
        relayPool.rekeyAuthPrefs(
            getApplication<Application>().getSharedPreferences("relay_auth_prefs_$pk", Context.MODE_PRIVATE)
        )
        accountScope.start()
    }

    /** Blocks until every queued batch write is durable; failures are logged, not fatal. */
    private suspend fun flushPersistedWrites() {
        for ((name, block) in listOf<Pair<String, suspend () -> Unit>>(
            "events" to { eventPersistence?.flush() },
            "profiles" to { profileRepo.flush() },
            "relay lists" to { relayListRepo.flush() }
        )) {
            try {
                block()
            } catch (e: Exception) {
                Log.w("FeedVM", "Persisted write flush failed for $name during account switch", e)
            }
        }
    }

    private var pendingSwitchJob: kotlinx.coroutines.Job? = null

    /** UI callbacks stay on Main; only repository reloads move off-thread. */
    fun beginAccountSwitch(
        beforeKeySwap: suspend () -> Unit,
        swapKey: () -> Unit,
        clearPersisted: Boolean = false,
        afterReload: () -> Unit = {}
    ): Boolean {
        if (_accountSwitching.value) return false
        _accountSwitching.value = true
        _accountGeneration.value++
        clearSigner()
        pendingSwitchJob = viewModelScope.launch {
            // Join every old producer before changing the key or any repository owner.
            lifecycleManager.stopAndJoin()
            accountScope.stop()
            // Drain batched writes under the OLD owner before any repo is cleared or rekeyed.
            kotlinx.coroutines.withContext(Dispatchers.IO) { flushPersistedWrites() }
            beforeKeySwap()
            kotlinx.coroutines.withContext(Dispatchers.IO) { resetForAccountSwitch(clearPersisted) }
            swapKey()
            kotlinx.coroutines.withContext(Dispatchers.IO) { reloadForNewAccount() }
            _accountSwitching.value = false
            afterReload()
        }
        return true
    }

    suspend fun awaitAccountSwitch() { pendingSwitchJob?.join() }
    /** Called after relay reconnect to re-subscribe notified group channels. */
    var onGroupReconnect: (() -> Unit)? = null
    fun onAppPause() {
        startup.onAppPause()
        scrupleRepo.onAppPause()
    }
    fun onAppResume(pausedMs: Long) {
        startup.onAppResume(pausedMs)
        scrupleRepo.onAppResume()
    }
    fun refreshRelays() = startup.refreshRelays()
    fun refreshDmsAndNotifications() = startup.refreshDmsAndNotifications()
    fun integrateExtendedNetwork() = startup.integrateExtendedNetwork()
    fun refreshNotifRepliesEtag() = startup.refreshNotifRepliesEtag()

    // -- Feed subscription delegates --
    fun setFeedType(type: FeedType) = feedSub.setFeedType(type)
    fun setSelectedRelay(url: String) = feedSub.setSelectedRelay(url)
    fun refreshFeed() = feedSub.refreshFeed()
    fun retryRelayFeed() = feedSub.retryRelayFeed()
    fun loadMore() = feedSub.loadMore()
    fun onVisibleRangeChanged(first: Int, last: Int) = feedSub.onViewportChanged(first, last)
    fun onViewportChanged(visibleEventIds: List<String>) = feedSub.onViewportChanged(visibleEventIds)
    fun setFeedContentFilter(filter: FeedContentFilter) = feedSub.setFeedContentFilter(filter)
    fun pauseEngagement() = feedSub.pauseEngagement()
    fun resumeEngagement() = feedSub.resumeEngagement()

    // -- Relay info delegates --
    fun getRelayUrls(): List<String> = relayPool.getRelayUrls()
    fun getScoredRelays(): List<ScoredRelay> = relayScoreBoard.getScoredRelays()

    fun getRelayCoverageCounts(): Map<String, Int> {
        val counts = mutableMapOf<String, Int>()
        for ((url, count) in relayScoreBoard.getCoverageCounts()) {
            counts[url] = (counts[url] ?: 0) + count
        }
        for ((url, count) in extendedNetworkRepo.getCoverageCounts()) {
            counts[url] = (counts[url] ?: 0) + count
        }
        return counts
    }

    suspend fun probeRelay(input: String): String? {
        // If the caller already provided a full URL, try only that
        if (input.startsWith("ws://") || input.startsWith("wss://")) {
            return if (tryConnect(input)) input else null
        }
        // Bare domain — try wss:// first, fall back to ws://
        val wssUrl = "wss://$input"
        if (tryConnect(wssUrl)) return wssUrl
        val wsUrl = "ws://$input"
        if (tryConnect(wsUrl)) return wsUrl
        return null
    }

    private suspend fun tryConnect(url: String): Boolean {
        val client = HttpClientFactory.createRelayClient()
        val relay = Relay(RelayConfig(url, read = true, write = false), { client })
        relay.autoReconnect = false
        return try {
            relay.connect()
            val connected = relay.awaitConnected(timeoutMs = 4_000L)
            relay.disconnect()
            connected
        } catch (e: Exception) {
            relay.disconnect()
            false
        }
    }

    // -- Social action delegates --
    fun toggleFollow(pubkey: String) = socialActions.toggleFollow(pubkey)
    fun confirmFirstFollow() = socialActions.confirmFirstFollow()
    fun dismissFirstFollow() = socialActions.dismissFirstFollow()
    fun blockUser(pubkey: String) = socialActions.blockUser(pubkey)
    fun unblockUser(pubkey: String) = socialActions.unblockUser(pubkey)
    fun updateMutedWords() = socialActions.updateMutedWords()
    fun sendRepost(event: NostrEvent) = socialActions.sendRepost(event)
    fun sendReaction(event: NostrEvent, content: String = "+") = socialActions.toggleReaction(event, content)
    fun toggleReaction(event: NostrEvent, emoji: String) = socialActions.toggleReaction(event, emoji)
    fun sendZap(event: NostrEvent, amountMsats: Long, message: String = "", isAnonymous: Boolean = false, isPrivate: Boolean = false, extraRelayHints: List<String> = emptyList(), recipientOverride: String? = null, eventATag: String? = null) = socialActions.sendZap(event, amountMsats, message, isAnonymous, isPrivate, extraRelayHints, recipientOverride, eventATag)
    fun togglePin(eventId: String) = socialActions.togglePin(eventId)
    fun deleteEvent(eventId: String, kind: Int) = socialActions.deleteEvent(eventId, kind)
    fun followAll(pubkeys: Set<String>) = socialActions.followAll(pubkeys)
    fun muteThread(rootEventId: String) = socialActions.muteThread(rootEventId)
    fun publishPollVote(pollEventId: String, optionIds: List<String>) = socialActions.publishPollVote(pollEventId, optionIds)
    fun sendZapPollVote(pollEvent: NostrEvent, optionIndex: Int, amountMsats: Long, message: String = "", isAnonymous: Boolean = false) =
        socialActions.sendZapPollVote(pollEvent, optionIndex, amountMsats, message, isAnonymous)

    /** Publish a NIP-38 user status (kind 30315). Empty string clears the status. */
    fun publishUserStatus(status: String) {
        val pubkey = getUserPubkey() ?: return
        // Optimistic local update so UI feels instant (before signer check so the
        // UI always responds, even if the signer is momentarily unavailable after
        // process-death recovery).
        eventRepo.setUserStatus(pubkey, status.ifBlank { null })
        val s = signer ?: return
        accountScope.launch {
            val tags = mutableListOf(listOf("d", "general"))
            val event = s.signEvent(kind = 30315, content = status, tags = tags)
            relayPool.sendToWriteRelays(ClientMessage.event(event))
            eventRepo.addEvent(event)
        }
    }

    // -- List CRUD delegates --
    fun createList(name: String, isPrivate: Boolean = false) = listCrud.createList(name, isPrivate)
    fun addToList(dTag: String, pubkey: String) = listCrud.addToList(dTag, pubkey)
    fun removeFromList(dTag: String, pubkey: String) = listCrud.removeFromList(dTag, pubkey)
    fun deleteList(dTag: String) = listCrud.deleteList(dTag)
    fun fetchUserLists(pubkey: String) = listCrud.fetchUserLists(pubkey)
    fun createBookmarkSet(name: String, isPrivate: Boolean = false) = listCrud.createBookmarkSet(name, isPrivate)
    fun addNoteToBookmarkSet(dTag: String, eventId: String) = listCrud.addNoteToBookmarkSet(dTag, eventId)
    fun removeNoteFromBookmarkSet(dTag: String, eventId: String) = listCrud.removeNoteFromBookmarkSet(dTag, eventId)
    fun deleteBookmarkSet(dTag: String) = listCrud.deleteBookmarkSet(dTag)
    fun fetchBookmarkSetEvents(dTag: String) = listCrud.fetchBookmarkSetEvents(dTag)

    fun fetchBookmarkEvents() {
        val ids = bookmarkRepo.getBookmarkedIds().toList()
        if (ids.isEmpty()) return
        val missing = ids.filter { eventRepo.getEvent(it) == null }
        if (missing.isEmpty()) return
        val subId = "fetch-bookmarks"
        val filter = com.scroop.app.nostr.Filter(ids = missing)
        relayPool.sendToTopRelays(com.scroop.app.nostr.ClientMessage.req(subId, filter))
        accountScope.launch {
            subManager.awaitEoseWithTimeout(subId)
            subManager.closeSubscription(subId)
            eventRepo.bumpEventCacheVersion()
            kotlinx.coroutines.withContext(processingDispatcher) {
                metadataFetcher.sweepMissingProfiles()
            }
        }
    }

    fun toggleBookmark(eventId: String) {
        val s = signer ?: return
        if (bookmarkRepo.isBookmarked(eventId)) {
            bookmarkRepo.removeBookmark(eventId)
        } else {
            bookmarkRepo.addBookmark(eventId)
        }
        publishBookmarkList(s)
    }

    fun removeBookmark(eventId: String) {
        val s = signer ?: return
        bookmarkRepo.removeBookmark(eventId)
        publishBookmarkList(s)
    }

    private fun publishBookmarkList(s: com.scroop.app.nostr.NostrSigner) {
        val session = bookmarkRepo.session
        accountScope.launch {
            try {
                bookmarkPublisher.run(
                    // Null until the account's list has been read. The change is kept, and published then.
                    draft = { bookmarkRepo.draft(session) },
                    sign = { draft ->
                        val tags = com.scroop.app.nostr.Nip51.buildBookmarkListTags(
                            draft.ids,
                            draft.coordinates,
                            draft.hashtags,
                            relayHints = eventRepo.getRelayHintsForEvents(draft.ids)
                        )
                        s.signEvent(com.scroop.app.nostr.Nip51.KIND_BOOKMARK_LIST, draft.privateContent, tags, draft.createdAt)
                    },
                    publish = { draft, event ->
                        bookmarkRepo.markPublished(event, draft).also { isCurrent ->
                            if (isCurrent) {
                                eventRepo.cacheEvent(event)
                                relayPool.sendToWriteRelays(com.scroop.app.nostr.ClientMessage.event(event))
                            }
                        }
                    }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The signer declined or didn't answer. The change goes out with the next one.
                android.util.Log.w("FeedViewModel", "Bookmarks not published: ${e.message}")
            }
        }
    }

    private val bookmarkPublisher = com.scroop.app.repo.ListPublisher<com.scroop.app.repo.BookmarkRepository.Draft>()

    fun createEmojiSet(name: String, emojis: List<com.scroop.app.nostr.CustomEmoji>) = listCrud.createEmojiSet(name, emojis)
    fun updateEmojiSet(dTag: String, title: String, emojis: List<com.scroop.app.nostr.CustomEmoji>) = listCrud.updateEmojiSet(dTag, title, emojis)
    fun deleteEmojiSet(dTag: String) = listCrud.deleteEmojiSet(dTag)
    fun publishUserEmojiList(emojis: List<com.scroop.app.nostr.CustomEmoji>, setRefs: List<String>) = listCrud.publishUserEmojiList(emojis, setRefs)
    fun addSetToEmojiList(pubkey: String, dTag: String) = listCrud.addSetToEmojiList(pubkey, dTag)
    fun removeSetFromEmojiList(pubkey: String, dTag: String) = listCrud.removeSetFromEmojiList(pubkey, dTag)

    // -- Interest set CRUD delegates --
    fun followHashtag(tag: String, dTag: String) = listCrud.followHashtag(tag, dTag)
    fun followHashtags(tags: Set<String>, dTag: String, setTitle: String? = null) =
        listCrud.followHashtags(tags, dTag, setTitle)
    fun unfollowHashtag(tag: String, dTag: String) = listCrud.unfollowHashtag(tag, dTag)
    fun createInterestSet(name: String) = listCrud.createInterestSet(name)
    fun renameInterestSet(dTag: String, newName: String) = listCrud.renameInterestSet(dTag, newName)
    fun deleteInterestSet(dTag: String) = listCrud.deleteInterestSet(dTag)

    private val _interestSetsFetched = MutableStateFlow(false)
    val interestSetsFetched: StateFlow<Boolean> = _interestSetsFetched

    private val _hashtagPickerRequested = MutableStateFlow(false)
    val hashtagPickerRequested: StateFlow<Boolean> = _hashtagPickerRequested
    fun requestHashtagPicker() { _hashtagPickerRequested.value = true }
    fun clearHashtagPickerRequest() { _hashtagPickerRequested.value = false }

    /**
     * Fetch interest sets (kind 30015) from relays if none are cached locally.
     * Called when entering hashtag feed to ensure we have up-to-date data.
     */
    suspend fun fetchInterestSetsIfMissing() {
        if (interestRepo.sets.value.isNotEmpty()) {
            _interestSetsFetched.value = true
            return
        }
        val myPubkey = getUserPubkey() ?: run {
            _interestSetsFetched.value = true
            return
        }

        val subId = "interest_fetch_${myPubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(Nip51.KIND_INTEREST_SET),
            authors = listOf(myPubkey),
            limit = 50
        )

        // Query own write (outbox) relays first, with fallback to all connected relays
        outboxRouter.subscribeToUserWriteRelays(subId, myPubkey, filter)
        // Also try indexer relays as safety net
        val reqMsg = ClientMessage.req(subId, filter)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
        }

        // Wait for events or timeout
        withTimeoutOrNull(4000L) {
            relayPool.relayEvents.first { it.subscriptionId == subId }
        }

        val closeMsg = ClientMessage.close(subId)
        relayPool.closeOnAllRelays(subId)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelay(url, closeMsg)
        }
        _interestSetsFetched.value = true
    }

    fun setSelectedList(followSet: com.scroop.app.nostr.FollowSet) {
        listRepo.selectList(followSet)
    }

    // -- Relay set delegates --
    fun setSelectedRelaySet(relaySet: RelaySet) = feedSub.setSelectedRelaySet(relaySet)

    fun toggleFavoriteRelay(url: String) {
        val isFav = relaySetRepo.isFavorite(url)
        val updated = if (isFav) relaySetRepo.removeFavorite(url) else relaySetRepo.addFavorite(url)
        publishFavoriteRelays(updated)
    }

    fun addRelayToSet(url: String, dTag: String) {
        val updated = relaySetRepo.addRelayToSet(url, dTag) ?: return
        publishRelaySet(updated)
    }

    fun removeRelayFromSet(url: String, dTag: String) {
        val updated = relaySetRepo.removeRelayFromSet(url, dTag) ?: return
        publishRelaySet(updated)
    }

    fun createRelaySet(name: String, relays: Set<String> = emptySet()) {
        val set = relaySetRepo.createRelaySet(name, relays) ?: return
        publishRelaySet(set)
    }

    fun removeRelaySet(dTag: String) {
        relaySetRepo.removeRelaySet(dTag)
    }

    private fun publishFavoriteRelays(urls: List<String>) {
        val s = signer ?: return
        accountScope.launch {
            val tags = Nip51.buildRelaySetTags(urls)
            val event = s.signEvent(
                kind = Nip51.KIND_FAVORITE_RELAYS,
                content = "",
                tags = tags
            )
            relayPool.sendToWriteRelays(ClientMessage.event(event))
        }
    }

    private fun publishRelaySet(relaySet: RelaySet) {
        val s = signer ?: return
        accountScope.launch {
            val tags = Nip51.buildRelaySetNamedTags(relaySet.dTag, relaySet.relays, relaySet.name)
            val event = s.signEvent(
                kind = Nip51.KIND_RELAY_SET,
                content = "",
                tags = tags
            )
            relayPool.sendToWriteRelays(ClientMessage.event(event))
        }
    }

    /**
     * Fetch DM relays (kind 10050) for a pubkey if not already cached.
     * Returns true if the pubkey has DM relays (from cache or fresh fetch).
     */
    suspend fun fetchDmRelaysIfMissing(pubkey: String): Boolean {
        if (relayListRepo.hasDmRelays(pubkey)) return true

        val subId = "zap_dm_relay_${pubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(Nip51.KIND_DM_RELAYS),
            authors = listOf(pubkey),
            limit = 1
        )
        val reqMsg = ClientMessage.req(subId, filter)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
        }
        relayPool.sendToAll(reqMsg)

        val result = withTimeoutOrNull(4000L) {
            relayPool.relayEvents.first { it.subscriptionId == subId }
        }

        val closeMsg = ClientMessage.close(subId)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelay(url, closeMsg)
        }
        relayPool.sendToAll(closeMsg)

        if (result != null) {
            relayListRepo.updateDmRelaysFromEvent(result.event)
        }

        return relayListRepo.hasDmRelays(pubkey)
    }

    private val profileRefreshTimestamps =
        java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Fetches the freshest `kind:0` and `kind:10022` Scruple Tip config for [pubkey] from their
     * known write relays AND [RelayConfig.DEFAULT_INDEXER_RELAYS] (damus, primal, nos.lol,
     * coracle, nos.social), updating [EventRepository] / [ProfileRepository] with the newest
     * event by `created_at`.
     *
     * Used on demand when opening [ZapDialog] so a cached pre-wallet or legacy testnet profile
     * refreshes and picks up newly advertised `kind:10022` tip settings (or `lud16`) without
     * requiring the user to visit the recipient's profile screen first. Throttled per pubkey to
     * avoid redundant relay traffic on repeated taps.
     */
    suspend fun refreshProfile(
        pubkey: String,
        force: Boolean = false
    ): com.scroop.app.nostr.ProfileData? {
        val now = System.currentTimeMillis()
        val last = profileRefreshTimestamps[pubkey] ?: 0L
        val cached = eventRepo.getProfileData(pubkey)
        val cachedConfig = eventRepo.getScrupleTipConfig(pubkey)
        if (!force && cachedConfig?.isValid == true && now - last < 60_000L) {
            return cached
        }
        if (!force && now - last < 30_000L) {
            return cached
        }
        profileRefreshTimestamps[pubkey] = now

        // Prefix with "user" so RelayPool's dedupBypassPrefixes lets the event through even if
        // the event ID was seen earlier in this session.
        val subId = "user-profref-${pubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(0, com.scroop.app.nostr.NipScrupleTips.KIND_CONFIG),
            authors = listOf(pubkey),
            limit = 4
        )
        val reqMsg = ClientMessage.req(subId, filter)
        outboxRouter.subscribeToUserWriteRelays(subId, pubkey, filter)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
        }

        val collectedProfiles = java.util.Collections.synchronizedList(mutableListOf<NostrEvent>())
        val collectedConfigs = java.util.Collections.synchronizedList(mutableListOf<NostrEvent>())
        val cachedUpdatedAt = cached?.updatedAt ?: 0L
        val cachedConfigUpdatedAt = eventRepo.getScrupleTipConfig(pubkey)?.updatedAt ?: 0L
        var eoseCount = 0
        try {
            withTimeoutOrNull(2_500L) {
                kotlinx.coroutines.coroutineScope {
                    val eventCollector = launch {
                        relayPool.relayEvents.collect { (event, _, sId) ->
                            if (sId == subId && event.pubkey == pubkey) {
                                when (event.kind) {
                                    0 -> {
                                        collectedProfiles.add(event)
                                        if (event.created_at > cachedUpdatedAt) {
                                            eventRepo.cacheEvent(event)
                                        }
                                    }
                                    com.scroop.app.nostr.NipScrupleTips.KIND_CONFIG -> {
                                        collectedConfigs.add(event)
                                        if (event.created_at > cachedConfigUpdatedAt) {
                                            val parsed = com.scroop.app.nostr.NipScrupleTips.parseConfig(event)
                                            if (parsed?.isValid == true) {
                                                eventRepo.cacheEvent(event)
                                                if (cached != null || collectedProfiles.isNotEmpty()) {
                                                    this@launch.cancel()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val eoseCollector = launch {
                        relayPool.eoseSignals.collect { sId ->
                            if (sId == subId) {
                                eoseCount++
                                if ((collectedProfiles.isNotEmpty() || collectedConfigs.isNotEmpty()) && eoseCount >= 2) {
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
            relayPool.closeOnAllRelays(subId)
        }

        synchronized(collectedProfiles) { collectedProfiles.maxByOrNull { it.created_at } }
            ?.let { eventRepo.cacheEvent(it) }
        synchronized(collectedConfigs) { collectedConfigs.maxByOrNull { it.created_at } }
            ?.let { eventRepo.cacheEvent(it) }
        return eventRepo.getProfileData(pubkey)
    }

    private val paymentTargetFetchAttempted =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Returns the author's NIP-A3 payment targets, fetching their kind 10133 event
     * on demand (write relays + indexers) the first time it's needed this session.
     */
    suspend fun fetchPaymentTargets(pubkey: String): List<NipA3.PaymentTarget> {
        paymentTargetRepo.getTargets(pubkey)?.let { return it }
        if (!paymentTargetFetchAttempted.add(pubkey)) return emptyList()

        val subId = "paytgt_${pubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(NipA3.KIND),
            authors = listOf(pubkey),
            limit = 1
        )
        outboxRouter.subscribeToUserWriteRelays(subId, pubkey, filter)
        val reqMsg = ClientMessage.req(subId, filter)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
        }

        val result = withTimeoutOrNull(4000L) {
            relayPool.relayEvents.first {
                it.subscriptionId == subId && it.event.kind == NipA3.KIND && it.event.pubkey == pubkey
            }
        }

        val closeMsg = ClientMessage.close(subId)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelay(url, closeMsg)
        }
        relayPool.sendToAll(closeMsg)

        if (result != null) {
            paymentTargetRepo.updateFromEvent(result.event)
        }
        return paymentTargetRepo.getTargets(pubkey) ?: emptyList()
    }

    override fun onCleared() {
        super.onCleared()
        nwcRepo.disconnect()
        sparkRepo.disconnect()
        relayPool.disconnectAll()
        notifRepo.shutdown()
        eventRepo.shutdown()
        // viewModelScope is already cancelled here, so drain writers on a detached IO scope.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()).launch(kotlinx.coroutines.Dispatchers.IO) {
            try { eventPersistence?.shutdown() } catch (e: Exception) { Log.w("FeedVM", "Event persistence shutdown failed", e) }
            try { profileRepo.shutdown() } catch (e: Exception) { Log.w("FeedVM", "Profile persistence shutdown failed", e) }
            try { relayListRepo.shutdown() } catch (e: Exception) { Log.w("FeedVM", "Relay list persistence shutdown failed", e) }
        }
    }
}
