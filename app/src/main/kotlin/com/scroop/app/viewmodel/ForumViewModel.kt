package com.scroop.app.viewmodel

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.media.MediaNotCleanException
import com.scroop.app.media.uploadErrorText
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.Nip7D
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.NotificationType
import com.scroop.app.nostr.ProfileData
import com.scroop.app.nostr.hexToByteArray
import com.scroop.app.relay.OutboxRouter
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.ForumAdmissionStatus
import com.scroop.app.repo.ForumApiClient
import com.scroop.app.repo.ForumApiException
import com.scroop.app.repo.ForumAppConfig
import com.scroop.app.repo.ForumConnectionState
import com.scroop.app.repo.ForumRelayClient
import com.scroop.app.repo.MetadataFetcher
import com.scroop.app.repo.NotificationRepository
import com.scroop.app.repo.scruple.ScrupleRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import money.scruple.ecash.Grains

@Immutable
data class ForumTopicWithStats(
    val topic: Nip7D.ForumTopic,
    val replyCount: Int,
    val reactionCount: Int,
    val lastActivityAt: Long,
    val lastAuthorPubkey: String
)

@Immutable
data class ForumCategorySummary(
    val category: Nip7D.ForumCategory,
    val topicCount: Int,
    val replyCount: Int,
    val latestTopic: Nip7D.ForumTopic?,
    val latestAuthorPubkey: String?,
    val latestActivityAt: Long?
)

@Immutable
data class ForumMentionCandidate(
    val pubkey: String,
    val profile: ProfileData?,
    val postCount: Int,
    val isThreadParticipant: Boolean
)

class ForumViewModel(app: Application) : AndroidViewModel(app) {
    companion object {
        private const val TAG = "ForumVM"
        private const val PREFS_NAME = "scroop_forum_prefs"
        private const val KEY_SERVER_URL = "forum_server_url"
        private const val MAX_EXTRA_TIP_RELAYS = 8
    }

    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val accountScope = AccountSessionScope(viewModelScope)
    private val apiClient = ForumApiClient()
    private val relayClient = ForumRelayClient(viewModelScope)

    private var metadataFetcher: MetadataFetcher? = null
    private var eventRepo: EventRepository? = null
    private var notifRepo: NotificationRepository? = null
    private var relayPool: RelayPool? = null
    private var outboxRouter: OutboxRouter? = null
    private var scrupleTipReceiver: ScrupleTipReceiver? = null
    private var scrupleRepo: ScrupleRepository? = null
    private var activeSigner: NostrSigner? = null
    private var activePubkeyHex: String? = null
    private val serverMemberPubkeys = ConcurrentHashMap.newKeySet<String>()

    private var indexUnsub: (() -> Unit)? = null
    private val topicSubLock = Any()
    private val topicSubSeq = AtomicLong(0L)
    @Volatile private var activeTopicToken: Long = 0L
    private var activeTopicUnsub: (() -> Unit)? = null
    @Volatile private var activeTopicId: String? = null
    private val activePublicTipSubIds = ConcurrentHashMap.newKeySet<String>()
    private var publicTipCollectorJob: Job? = null
    private var publicTipFetchJob: Job? = null
    private var invoicePollJob: Job? = null

    // On-demand preview fetching for forum event cards (nevent1/note1 & /t/* links)
    private val previewSeq = AtomicInteger(0)
    private val requestedPreviewIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingPreviewIds = LinkedHashSet<String>()
    private val activePreviewUnsubs = ConcurrentHashMap.newKeySet<() -> Unit>()
    private var previewFlushJob: Job? = null

    // Public-relay Scruple tip fetch tracking for the active topic
    private val fetchedPublicTipTargetIds = ConcurrentHashMap.newKeySet<String>()
    private val publicTipSubSeq = AtomicInteger(0)

    private val _serverUrl = MutableStateFlow(
        prefs.getString(KEY_SERVER_URL, ForumApiClient.DEFAULT_BASE_URL)
            ?.trim()?.ifBlank { ForumApiClient.DEFAULT_BASE_URL }
            ?: ForumApiClient.DEFAULT_BASE_URL
    )
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _config = MutableStateFlow(ForumAppConfig())
    val config: StateFlow<ForumAppConfig> = _config.asStateFlow()

    val connectionState: StateFlow<ForumConnectionState> = relayClient.state

    private val _indexLoading = MutableStateFlow(false)
    val indexLoading: StateFlow<Boolean> = _indexLoading.asStateFlow()

    private val _admissionStatus = MutableStateFlow<ForumAdmissionStatus?>(null)
    val admissionStatus: StateFlow<ForumAdmissionStatus?> = _admissionStatus.asStateFlow()

    private val _admissionBusy = MutableStateFlow(false)
    val admissionBusy: StateFlow<Boolean> = _admissionBusy.asStateFlow()

    private val _admissionError = MutableStateFlow<String?>(null)
    val admissionError: StateFlow<String?> = _admissionError.asStateFlow()

    private val _actionError = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val actionError: SharedFlow<String> = _actionError

    private val _actionSuccess = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val actionSuccess: SharedFlow<String> = _actionSuccess

    // Raw event state (guarded by stateLock)
    private val stateLock = Any()
    private val topicsMap = LinkedHashMap<String, Nip7D.ForumTopic>()
    private val repliesMap = LinkedHashMap<String, Nip7D.ForumReply>()
    private val reactionsMap = LinkedHashMap<String, Nip7D.ForumReaction>()
    // targetEventId -> Set<deleterPubkey> so third-party kind:5 can never hide another author's posts
    private val deletedByTarget = HashMap<String, MutableSet<String>>()

    private val _categorySummaries = MutableStateFlow<List<ForumCategorySummary>>(emptyList())
    val categorySummaries: StateFlow<List<ForumCategorySummary>> = _categorySummaries.asStateFlow()

    private val _allTopics = MutableStateFlow<List<ForumTopicWithStats>>(emptyList())
    val allTopics: StateFlow<List<ForumTopicWithStats>> = _allTopics.asStateFlow()

    private val _topicsById = MutableStateFlow<Map<String, Nip7D.ForumTopic>>(emptyMap())
    val topicsById: StateFlow<Map<String, Nip7D.ForumTopic>> = _topicsById.asStateFlow()

    private val _repliesById = MutableStateFlow<Map<String, Nip7D.ForumReply>>(emptyMap())
    val repliesById: StateFlow<Map<String, Nip7D.ForumReply>> = _repliesById.asStateFlow()

    private val _settledPreviewIds = MutableStateFlow<Set<String>>(emptySet())
    val settledPreviewIds: StateFlow<Set<String>> = _settledPreviewIds.asStateFlow()

    private val _repliesByTopicId = MutableStateFlow<Map<String, List<Nip7D.ForumReply>>>(emptyMap())
    val repliesByTopicId: StateFlow<Map<String, List<Nip7D.ForumReply>>> = _repliesByTopicId.asStateFlow()

    private val _reactionsByTargetId = MutableStateFlow<Map<String, List<Nip7D.ForumReaction>>>(emptyMap())
    val reactionsByTargetId: StateFlow<Map<String, List<Nip7D.ForumReaction>>> = _reactionsByTargetId.asStateFlow()

    private val _postCountByAuthor = MutableStateFlow<Map<String, Int>>(emptyMap())
    val postCountByAuthor: StateFlow<Map<String, Int>> = _postCountByAuthor.asStateFlow()

    private val _forumMemberPubkeys = MutableStateFlow<Set<String>>(emptySet())
    val forumMemberPubkeys: StateFlow<Set<String>> = _forumMemberPubkeys.asStateFlow()

    private var initialized = false
    private var rebuildPending = false

    fun init(
        fetcher: MetadataFetcher,
        scruple: ScrupleRepository,
        signer: NostrSigner?,
        pubkeyHex: String?,
        eventRepository: EventRepository? = null,
        pool: RelayPool? = null,
        router: OutboxRouter? = null,
        tipReceiver: ScrupleTipReceiver? = null,
        notificationRepository: NotificationRepository? = null
    ) {
        metadataFetcher = fetcher
        scrupleRepo = scruple
        eventRepo = eventRepository
        notifRepo = notificationRepository
        relayPool = pool
        outboxRouter = router
        scrupleTipReceiver = tipReceiver
        val signerChanged = activeSigner?.pubkeyHex != signer?.pubkeyHex || (activeSigner != null) != (signer != null)
        val pubkeyChanged = activePubkeyHex != pubkeyHex
        activeSigner = signer
        activePubkeyHex = pubkeyHex

        if (!initialized) {
            initialized = true
            accountScope.start()
            recomputeDerivedState()
            observeConnectionState()
            bootstrapServerAndConnect()
        } else if (signerChanged || pubkeyChanged) {
            _admissionStatus.value = null
            _admissionError.value = null
            invoicePollJob?.cancel()
            if (signer != null) {
                bootstrapServerAndConnect()
            } else {
                relayClient.disconnect()
            }
        }
    }

    suspend fun reset() {
        invoicePollJob?.cancel()
        invoicePollJob = null
        previewFlushJob?.cancel()
        previewFlushJob = null
        closePublicTipSubscription()
        indexUnsub?.invoke()
        indexUnsub = null
        val prevTopicUnsub = synchronized(topicSubLock) {
            activeTopicToken = 0L
            activeTopicId = null
            activeTopicUnsub.also { activeTopicUnsub = null }
        }
        prevTopicUnsub?.invoke()
        clearPreviewState()
        relayClient.disconnect()
        accountScope.stop()
        synchronized(stateLock) {
            topicsMap.clear()
            repliesMap.clear()
            reactionsMap.clear()
            deletedByTarget.clear()
        }
        serverMemberPubkeys.clear()
        _forumMemberPubkeys.value = emptySet()
        _admissionStatus.value = null
        _admissionError.value = null
        _admissionBusy.value = false
        _indexLoading.value = false
        activeSigner = null
        activePubkeyHex = null
        initialized = false
        recomputeDerivedState()
    }

    fun setServerUrl(rawUrl: String) {
        val cleaned = rawUrl.trim().trimEnd('/').let { u ->
            when {
                u.isEmpty() -> ForumApiClient.DEFAULT_BASE_URL
                u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true) -> u
                else -> "https://$u"
            }
        }
        if (cleaned == _serverUrl.value) return
        prefs.edit().putString(KEY_SERVER_URL, cleaned).apply()
        _serverUrl.value = cleaned
        clearPreviewState()
        synchronized(stateLock) {
            topicsMap.clear()
            repliesMap.clear()
            reactionsMap.clear()
            deletedByTarget.clear()
        }
        serverMemberPubkeys.clear()
        _forumMemberPubkeys.value = emptySet()
        _admissionStatus.value = null
        _admissionError.value = null
        recomputeDerivedState()
        relayClient.disconnect()
        bootstrapServerAndConnect()
    }

    fun reconnect() {
        _admissionError.value = null
        bootstrapServerAndConnect()
    }

    private fun observeConnectionState() {
        accountScope.launch(Dispatchers.Default) {
            relayClient.state.collect { st ->
                when (st) {
                    is ForumConnectionState.Connected -> {
                        ensureIndexSubscription()
                        invoicePollJob?.cancel()
                    }
                    is ForumConnectionState.Restricted -> {
                        _indexLoading.value = false
                        // Auto-fetch admission status / invoice so the gate renders ready to pay
                        refreshAdmissionStatus(createInvoiceIfMissing = false)
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun bootstrapServerAndConnect() {
        val base = _serverUrl.value
        val signer = activeSigner
        val pubkey = activePubkeyHex
        accountScope.launch(Dispatchers.IO) {
            val cfg = try {
                apiClient.fetchConfig(base).also { _config.value = it }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load /api/config from $base: ${e.message}")
                _config.value
            }
            recomputeDerivedState()

            if (pubkey != null) {
                runCatching { apiClient.fetchStatus(base, pubkey) }
                    .onSuccess { _admissionStatus.value = it }
            }

            if (signer != null) {
                relayClient.configureAndConnect(cfg.relayUrl, signer)
            }
        }
    }

    private fun ensureIndexSubscription() {
        if (indexUnsub != null) return
        _indexLoading.value = true
        val myPk = activePubkeyHex
        val filters = buildList {
            add(Filter(kinds = listOf(Nip7D.KIND_FORUM_TOPIC), limit = 500))
            add(Filter(kinds = listOf(Nip7D.KIND_FORUM_REPLY), limit = 500))
            add(Filter(kinds = listOf(Nip7D.KIND_REACTION), limit = 500))
            add(Filter(kinds = listOf(NipScrupleTips.KIND), limit = 300))
            add(Filter(kinds = listOf(Nip7D.KIND_DELETION), limit = 200))
            if (!myPk.isNullOrBlank()) {
                add(Filter(kinds = listOf(Nip7D.KIND_FORUM_TOPIC), pTags = listOf(myPk), limit = 200))
                add(Filter(kinds = listOf(Nip7D.KIND_FORUM_REPLY), pTags = listOf(myPk), limit = 200))
                add(Filter(kinds = listOf(Nip7D.KIND_FORUM_REPLY), bigPTags = listOf(myPk), limit = 200))
            }
        }
        indexUnsub = relayClient.subscribe(
            subId = "forum-index",
            filters = filters,
            onEvent = { ev -> ingestEvent(ev) },
            onEose = { _indexLoading.value = false },
            onClosed = { _indexLoading.value = false }
        )

        // Silently fetch full whitelisted member pubkeys for `@` mention autocomplete when
        // using a local signer (avoids popping an external remote-signer approval dialog).
        val localSigner = activeSigner as? LocalSigner
        if (localSigner != null) {
            val base = _serverUrl.value
            accountScope.launch(Dispatchers.IO) {
                runCatching { apiClient.fetchForumMemberPubkeys(base, localSigner) }
                    .onSuccess { pks ->
                        if (pks.isNotEmpty()) {
                            serverMemberPubkeys.addAll(pks)
                            for (pk in pks) {
                                metadataFetcher?.queueProfileFetch(pk)
                            }
                            scheduleRebuild()
                        }
                    }
            }
        }
    }

    /**
     * Filter and rank forum members for the `@` mention popout in topic/reply compose boxes.
     * Ranks thread participants first, then prefix/substring matches on display name, handle,
     * NIP-05, or npub, breaking ties by forum post count.
     */
    fun searchMentionCandidates(
        query: String,
        priorityPubkeys: Set<String> = emptySet(),
        limit: Int = 8
    ): List<ForumMentionCandidate> {
        val cleanQuery = query.trim().lowercase()
        val myPk = activePubkeyHex?.lowercase()
        val counts = _postCountByAuthor.value
        val repo = eventRepo
        val normalizedPriority = priorityPubkeys.map { it.lowercase() }.toSet()

        val allPubkeys = LinkedHashSet<String>()
        for (pk in normalizedPriority) {
            if (pk != myPk) allPubkeys.add(pk)
        }
        for (pk in _forumMemberPubkeys.value) {
            val lower = pk.lowercase()
            if (lower != myPk) allPubkeys.add(lower)
        }

        data class Scored(val candidate: ForumMentionCandidate, val tier: Int)
        val scored = ArrayList<Scored>(allPubkeys.size)

        for (pk in allPubkeys) {
            val profile = repo?.getProfileData(pk)
            if (profile == null) {
                metadataFetcher?.queueProfileFetch(pk)
            }
            val display = profile?.displayString ?: pk.take(8)
            val handle = profile?.name?.trim()
            val nip05 = profile?.nip05?.trim()
            val npub = runCatching { Nip19.npubEncode(pk.hexToByteArray()) }.getOrDefault(pk)

            val tier = if (cleanQuery.isEmpty()) {
                3
            } else {
                val dnLower = display.lowercase()
                val handleLower = handle?.lowercase().orEmpty()
                val nip05Lower = nip05?.lowercase().orEmpty()
                val npubLower = npub.lowercase()
                when {
                    dnLower.startsWith(cleanQuery) || handleLower.startsWith(cleanQuery) -> 0
                    nip05Lower.startsWith(cleanQuery) || npubLower.startsWith(cleanQuery) || pk.startsWith(cleanQuery) -> 1
                    dnLower.contains(cleanQuery) || handleLower.contains(cleanQuery) ||
                        nip05Lower.contains(cleanQuery) || npubLower.contains(cleanQuery) -> 2
                    else -> continue
                }
            }

            scored.add(
                Scored(
                    candidate = ForumMentionCandidate(
                        pubkey = pk,
                        profile = profile,
                        postCount = counts[pk] ?: 0,
                        isThreadParticipant = pk in normalizedPriority
                    ),
                    tier = tier
                )
            )
        }

        scored.sortWith(
            compareBy<Scored> { it.tier }
                .thenByDescending { it.candidate.isThreadParticipant }
                .thenByDescending { it.candidate.postCount }
                .thenBy { (it.candidate.profile?.displayString ?: it.candidate.pubkey).lowercase() }
        )
        return scored.take(limit).map { it.candidate }
    }

    /** Resolve a forum topic title & post body for rendering in NotificationsScreen. */
    fun resolveForumPost(topicId: String, postId: String?): Pair<String?, String?> {
        val topic = _topicsById.value[topicId]
        val content = when {
            postId != null && postId != topicId -> _repliesById.value[postId]?.content
            else -> topic?.content
        }
        return topic?.title to content
    }

    fun subscribeToTopic(topicId: String): Long {
        val token = topicSubSeq.incrementAndGet()
        val prevUnsub = synchronized(topicSubLock) {
            activeTopicToken = token
            activeTopicId = topicId
            activeTopicUnsub.also { activeTopicUnsub = null }
        }
        prevUnsub?.invoke()
        closePublicTipSubscription()

        val newUnsub = relayClient.subscribe(
            subId = "thread-${topicId.take(16)}",
            filters = listOf(
                Filter(ids = listOf(topicId), kinds = listOf(Nip7D.KIND_FORUM_TOPIC, Nip7D.KIND_FORUM_REPLY)),
                Filter(kinds = listOf(Nip7D.KIND_FORUM_REPLY), bigETags = listOf(topicId), limit = 500),
                Filter(kinds = listOf(Nip7D.KIND_REACTION), bigETags = listOf(topicId), limit = 500),
                Filter(kinds = listOf(NipScrupleTips.KIND), bigETags = listOf(topicId), limit = 500),
                Filter(kinds = listOf(NipScrupleTips.KIND), eTags = listOf(topicId), limit = 500),
                Filter(kinds = listOf(Nip7D.KIND_DELETION), limit = 200)
            ),
            onEvent = { ev -> ingestEvent(ev) }
        )

        val stillOwner = synchronized(topicSubLock) {
            if (activeTopicToken == token) {
                activeTopicUnsub = newUnsub
                true
            } else {
                false
            }
        }
        if (!stillOwner) {
            newUnsub()
            return token
        }

        // Fetch public-relay kind:9322 Scruple tips targeting the topic and any already-known replies.
        val initialIds = buildList {
            add(topicId)
            _repliesByTopicId.value[topicId]?.forEach { add(it.id) }
        }
        fetchPublicScrupleTipsForTargets(initialIds, expectedToken = token)
        return token
    }

    fun unsubscribeFromTopic(token: Long) {
        val toClose = synchronized(topicSubLock) {
            if (activeTopicToken != token) return
            activeTopicToken = 0L
            activeTopicId = null
            activeTopicUnsub.also { activeTopicUnsub = null }
        }
        toClose?.invoke()
        closePublicTipSubscription()
    }

    /**
     * Requests a forum topic or reply event by ID from the forum relay so preview cards
     * (`ForumPostPreviewCard`) hydrate on demand when an event ID or `/t/<id>` link is shared.
     */
    fun requestPreviewEvent(eventId: String) {
        val normalized = eventId.trim().lowercase()
        if (normalized.length != 64) return
        if (_topicsById.value.containsKey(normalized)) {
            markPreviewSettled(listOf(normalized))
            return
        }
        val existingReply = _repliesById.value[normalized]
        if (existingReply != null) {
            markPreviewSettled(listOf(normalized))
            if (!_topicsById.value.containsKey(existingReply.topicId)) {
                requestPreviewEvent(existingReply.topicId)
            }
            return
        }
        if (relayClient.state.value !is ForumConnectionState.Connected) return
        if (!requestedPreviewIds.add(normalized)) return

        synchronized(pendingPreviewIds) {
            pendingPreviewIds.add(normalized)
            if (previewFlushJob == null || previewFlushJob?.isActive != true) {
                previewFlushJob = accountScope.launch(Dispatchers.Default) {
                    delay(40L)
                    flushPreviewRequests()
                }
            }
        }
    }

    private fun flushPreviewRequests() {
        val batch = synchronized(pendingPreviewIds) {
            val ids = pendingPreviewIds.filter { id ->
                !_topicsById.value.containsKey(id) && !_repliesById.value.containsKey(id)
            }
            pendingPreviewIds.clear()
            ids
        }
        if (batch.isEmpty()) return
        val subId = "forum-preview-${previewSeq.incrementAndGet()}"
        var unsubRef: (() -> Unit)? = null
        var finished = false
        val finish = {
            if (!finished) {
                finished = true
                unsubRef?.let { fn ->
                    activePreviewUnsubs.remove(fn)
                    fn()
                }
                markPreviewSettled(batch)
            }
        }
        val unsub = relayClient.subscribe(
            subId = subId,
            filters = listOf(
                Filter(ids = batch, kinds = listOf(Nip7D.KIND_FORUM_TOPIC, Nip7D.KIND_FORUM_REPLY))
            ),
            onEvent = { ev ->
                ingestEvent(ev)
                if (ev.kind == Nip7D.KIND_FORUM_REPLY) {
                    val parsed = Nip7D.parseReply(ev)
                    if (parsed != null && !_topicsById.value.containsKey(parsed.topicId)) {
                        requestPreviewEvent(parsed.topicId)
                    }
                }
            },
            onEose = finish,
            onClosed = { finish() }
        )
        unsubRef = unsub
        if (finished) {
            unsub()
        } else {
            activePreviewUnsubs.add(unsub)
        }
    }

    private fun markPreviewSettled(ids: List<String>) {
        if (ids.isEmpty()) return
        _settledPreviewIds.update { current ->
            val next = current + ids
            if (next.size != current.size) next else current
        }
    }

    private fun clearPreviewState() {
        previewFlushJob?.cancel()
        previewFlushJob = null
        for (unsub in activePreviewUnsubs.toList()) {
            runCatching { unsub() }
        }
        activePreviewUnsubs.clear()
        requestedPreviewIds.clear()
        synchronized(pendingPreviewIds) { pendingPreviewIds.clear() }
        _settledPreviewIds.value = emptySet()
    }

    suspend fun publishForumScrupleTip(event: NostrEvent): Result<NostrEvent> {
        return relayClient.publish(event).onSuccess { published ->
            ingestEvent(published)
        }
    }

    private fun closePublicTipSubscription() {
        publicTipFetchJob?.cancel()
        publicTipFetchJob = null
        publicTipCollectorJob?.cancel()
        publicTipCollectorJob = null
        val ids = activePublicTipSubIds.toList()
        activePublicTipSubIds.clear()
        for (subId in ids) {
            relayPool?.closeOnAllRelays(subId)
        }
        fetchedPublicTipTargetIds.clear()
    }

    private fun fetchPublicScrupleTipsForTargets(targetIds: List<String>, expectedToken: Long) {
        if (expectedToken == 0L || activeTopicToken != expectedToken) return
        val pool = relayPool ?: return
        val repo = eventRepo ?: return
        val fresh = targetIds
            .map { it.trim().lowercase() }
            .filter { it.length == 64 && fetchedPublicTipTargetIds.add(it) }
        if (fresh.isEmpty()) return

        val batchId = "forum-tips-${publicTipSubSeq.incrementAndGet()}"

        if (publicTipCollectorJob == null || publicTipCollectorJob?.isActive != true) {
            publicTipCollectorJob = accountScope.launch(Dispatchers.Default) {
                pool.relayEvents.collect { (ev, relayUrl, sId) ->
                    if (!sId.startsWith("forum-tips-")) return@collect
                    if (ev.kind != NipScrupleTips.KIND) return@collect
                    repo.addEvent(ev)
                    repo.addEventRelay(ev.id, relayUrl)
                    metadataFetcher?.queueProfileFetch(ev.pubkey)
                    scrupleTipReceiver?.let { receiver ->
                        accountScope.launch(Dispatchers.IO) {
                            receiver.handleTipEvent(ev)
                        }
                    }
                }
            }
        }

        // Send cumulative target set on the latest subId(s) and close previous batch subs.
        val allTargets = fetchedPublicTipTargetIds.toList()
        val defaultIndexers = RelayConfig.DEFAULT_INDEXER_RELAYS
            .map { Nip7D.normalizeRelayUrl(it) }
            .toSet()
        val extraTipRelays = buildSet {
            val tid = activeTopicId
            if (tid != null) {
                _topicsById.value[tid]?.pubkey?.let { pk ->
                    repo.getScrupleTipConfig(pk)?.relays?.let(::addAll)
                }
                _repliesByTopicId.value[tid]?.forEach { reply ->
                    repo.getScrupleTipConfig(reply.pubkey)?.relays?.let(::addAll)
                }
            }
        }
            .mapNotNull { raw ->
                val trimmed = raw.trim()
                if (!trimmed.startsWith("wss://", ignoreCase = true) &&
                    !trimmed.startsWith("ws://", ignoreCase = true)
                ) return@mapNotNull null
                val host = runCatching { java.net.URI(trimmed).host }.getOrNull()
                if (host.isNullOrBlank()) return@mapNotNull null
                Nip7D.normalizeRelayUrl(trimmed)
            }
            .distinct()
            .filter { it !in defaultIndexers }
            .take(MAX_EXTRA_TIP_RELAYS)

        publicTipFetchJob?.cancel()
        publicTipFetchJob = accountScope.launch(Dispatchers.IO) {
            if (!isActive || activeTopicToken != expectedToken) return@launch
            val previousSubIds = activePublicTipSubIds.toList()
            activePublicTipSubIds.removeAll(previousSubIds.toSet())
            for (oldSubId in previousSubIds) {
                pool.closeOnAllRelays(oldSubId)
            }
            allTargets.chunked(80).forEachIndexed { idx, chunk ->
                if (!isActive || activeTopicToken != expectedToken) return@launch
                val chunkSubId = if (idx == 0) batchId else "$batchId-$idx"
                activePublicTipSubIds.add(chunkSubId)
                if (!isActive || activeTopicToken != expectedToken) {
                    activePublicTipSubIds.remove(chunkSubId)
                    pool.closeOnAllRelays(chunkSubId)
                    return@launch
                }
                val filter = Filter(
                    kinds = listOf(NipScrupleTips.KIND),
                    eTags = chunk,
                    limit = 500
                )
                val reqMsg = ClientMessage.req(chunkSubId, filter)
                pool.sendToReadRelays(reqMsg)
                pool.sendToWriteRelays(reqMsg)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    pool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
                }
                for (url in extraTipRelays) {
                    pool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Admission & Payment (eCash Wallet, Manual eCash Token, On-Chain L1)
    // -------------------------------------------------------------------------

    fun refreshAdmissionStatus(createInvoiceIfMissing: Boolean = false) {
        val pubkey = activePubkeyHex ?: return
        val base = _serverUrl.value
        accountScope.launch(Dispatchers.IO) {
            try {
                val status = if (createInvoiceIfMissing) {
                    apiClient.createOrGetInvoice(base, pubkey)
                } else {
                    apiClient.fetchStatus(base, pubkey)
                }
                _admissionStatus.value = status
                _admissionError.value = null
                if (status.whitelisted) {
                    invoicePollJob?.cancel()
                    relayClient.retrySubscriptions()
                }
            } catch (e: Exception) {
                if (createInvoiceIfMissing) {
                    _admissionError.value = e.message ?: "Unable to fetch admission invoice."
                }
            }
        }
    }

    fun requestOnChainInvoice() {
        val pubkey = activePubkeyHex ?: return
        val base = _serverUrl.value
        accountScope.launch(Dispatchers.IO) {
            _admissionBusy.value = true
            _admissionError.value = null
            try {
                val status = apiClient.createOrGetInvoice(base, pubkey)
                _admissionStatus.value = status
                if (status.whitelisted) {
                    relayClient.retrySubscriptions()
                } else {
                    startInvoicePolling()
                }
            } catch (e: Exception) {
                _admissionError.value = e.message ?: "Failed to allocate deposit address."
            } finally {
                _admissionBusy.value = false
            }
        }
    }

    private fun startInvoicePolling() {
        invoicePollJob?.cancel()
        val pubkey = activePubkeyHex ?: return
        val base = _serverUrl.value
        invoicePollJob = accountScope.launch(Dispatchers.IO) {
            repeat(120) {
                delay(3_000L)
                if (!isActive) return@launch
                try {
                    val status = apiClient.fetchStatus(base, pubkey)
                    _admissionStatus.value = status
                    if (status.whitelisted) {
                        relayClient.retrySubscriptions()
                        _actionSuccess.tryEmit("Admitted to Scruple Talk!")
                        return@launch
                    }
                } catch (_: Exception) {
                    // transient network error; continue polling
                }
            }
        }
    }

    /**
     * One-tap admission using the user's built-in Scroop mainnet eCash wallet.
     * Mints a bearer `scashA...` token for `requiredGrains` and redeems it at `/api/pay/ecash`.
     */
    fun payAdmissionWithScrupleWallet() {
        val pubkey = activePubkeyHex ?: run {
            _admissionError.value = "Sign in to pay for admission."
            return
        }
        val scruple = scrupleRepo ?: run {
            _admissionError.value = "Scruple eCash wallet is unavailable."
            return
        }
        val cfg = _config.value
        if (!cfg.isMainnetEcashEnabled) {
            _admissionError.value =
                "Mainnet eCash admission is not enabled on this forum server. Use On-Chain payment or wait for the forum to enable mainnet eCash."
            return
        }
        val requiredGrains = cfg.requiredGrains
        val base = _serverUrl.value

        accountScope.launch(Dispatchers.IO) {
            _admissionBusy.value = true
            _admissionError.value = null
            try {
                if (!scruple.isConnected.value) {
                    scruple.openOrCreate()
                }
                val balanceGrains = scruple.balance?.value ?: 0L
                if (balanceGrains < requiredGrains) {
                    _admissionError.value =
                        "Insufficient mainnet eCash balance (${com.scroop.app.repo.scruple.formatGrains(balanceGrains)}). You need at least ${com.scroop.app.repo.scruple.formatGrains(requiredGrains)}."
                    return@launch
                }

                // Require a mainnet federation accepted by this forum server
                val mainnetMints = cfg.ecash.mints.filter { it.network.equals("mainnet", ignoreCase = true) }
                val walletUrlByFedId = scruple.advertisedMints.associate {
                    it.fedId.lowercase() to ForumApiClient.normalizeMintUrl(it.url)
                }
                val snapshot = scruple.snapshot.value
                val matchingFedId = snapshot?.balances
                    ?.firstOrNull { fed ->
                        val fedIdLower = fed.federationId.lowercase()
                        val matchesMint = mainnetMints.any { mint ->
                            val mintFed = mint.federationId?.lowercase()?.takeIf { it.length == 64 }
                            if (mintFed != null) {
                                fedIdLower == mintFed
                            } else {
                                val mintUrl = ForumApiClient.normalizeMintUrl(mint.url)
                                mintUrl != null && walletUrlByFedId[fedIdLower] == mintUrl
                            }
                        }
                        matchesMint && fed.unspent.value >= requiredGrains
                    }?.federationId

                if (matchingFedId == null) {
                    _admissionError.value =
                        "No funded mainnet eCash federation matching this forum's accepted mints."
                    return@launch
                }

                val sendReceipt = scruple.send(
                    amount = Grains.of(requiredGrains),
                    memo = "Scruple Talk admission",
                    federationId = matchingFedId
                )

                try {
                    val status = apiClient.payWithEcash(base, pubkey, sendReceipt.token)
                    _admissionStatus.value = status
                    if (status.whitelisted) {
                        invoicePollJob?.cancel()
                        relayClient.retrySubscriptions()
                        _actionSuccess.tryEmit("Admitted via Mainnet Scruple eCash!")
                    }
                } catch (e: Exception) {
                    // Reclaim our bearer token back into the user's wallet if the relay rejected it
                    // (e.g. already whitelisted, network error, or federation mismatch) so funds aren't lost!
                    val isSpent = e is ForumApiException && e.errorCode == "ecash_token_spent"
                    if (!isSpent) {
                        runCatching { scruple.receive(sendReceipt.token) }
                            .onSuccess {
                                Log.i(TAG, "Reclaimed unspent eCash token back into user wallet after relay error")
                            }
                    }
                    _admissionError.value = e.message ?: "Failed to redeem mainnet eCash for admission."
                }
            } catch (e: Exception) {
                Log.e(TAG, "Wallet eCash admission failed", e)
                _admissionError.value = e.message ?: "Mainnet eCash payment failed."
            } finally {
                _admissionBusy.value = false
            }
        }
    }

    /** Redeem an externally pasted mainnet `scashA...` eCash token. Testnet tokens are rejected. */
    fun payAdmissionWithManualToken(rawToken: String) {
        val pubkey = activePubkeyHex ?: run {
            _admissionError.value = "Sign in to pay for admission."
            return
        }
        val cfg = _config.value
        if (!cfg.isMainnetEcashEnabled) {
            _admissionError.value =
                "Mainnet eCash admission is not enabled on this forum server."
            return
        }
        val cleaned = rawToken.trim()
        if (cleaned.isEmpty()) {
            _admissionError.value = "Paste a mainnet scashA... eCash token."
            return
        }
        val scruple = scrupleRepo ?: run {
            _admissionError.value = "Scruple eCash validator is unavailable."
            return
        }
        val base = _serverUrl.value

        accountScope.launch(Dispatchers.IO) {
            _admissionBusy.value = true
            _admissionError.value = null
            try {
                // Offline pre-check: fail closed if token cannot be decoded or does not match
                // a configured mainnet federation/mint on this forum server.
                val inspected = scruple.inspectToken(cleaned)
                if (inspected == null) {
                    _admissionError.value =
                        "Invalid eCash token. Paste a valid mainnet scashA... bearer token."
                    return@launch
                }
                val walletFedIdByUrl = scruple.advertisedMints.mapNotNull { entry ->
                    val norm = ForumApiClient.normalizeMintUrl(entry.url) ?: return@mapNotNull null
                    norm to entry.fedId.lowercase()
                }.toMap()
                val validationError = ForumApiClient.validateMainnetAdmissionToken(
                    config = cfg,
                    tokenFedId = inspected.federationId,
                    tokenGatewayUrl = inspected.gatewayUrl,
                    tokenAmountGrains = inspected.totalAmount.value,
                    hasP2pk = inspected.hasP2pk,
                    hasHtlc = inspected.hasHtlc,
                    walletFedIdByUrl = walletFedIdByUrl
                )
                if (validationError != null) {
                    _admissionError.value = validationError
                    return@launch
                }

                val status = apiClient.payWithEcash(base, pubkey, cleaned)
                _admissionStatus.value = status
                if (status.whitelisted) {
                    invoicePollJob?.cancel()
                    relayClient.retrySubscriptions()
                    _actionSuccess.tryEmit("Admitted via Mainnet Scruple eCash!")
                }
            } catch (e: Exception) {
                _admissionError.value = e.message ?: "Failed to redeem mainnet eCash token."
            } finally {
                _admissionBusy.value = false
            }
        }
    }

    // -------------------------------------------------------------------------
    // Publishing Actions (NIP-7D Topics, NIP-22 Replies, NIP-25 Reactions, NIP-09 Deletions)
    // -------------------------------------------------------------------------

    suspend fun createTopic(title: String, categorySlug: String, content: String): Result<Nip7D.ForumTopic> {
        val signer = activeSigner ?: return Result.failure(IllegalStateException("Read-only mode cannot publish."))
        val trimmedTitle = title.trim()
        val trimmedContent = content.trim()
        if (trimmedTitle.isEmpty()) return Result.failure(IllegalArgumentException("Topic title is required."))
        if (trimmedContent.isEmpty()) return Result.failure(IllegalArgumentException("Topic body is required."))

        return try {
            val mentionedPubkeys = Nip7D.extractMentionedPubkeys(trimmedContent)
                .filterNot { it.equals(signer.pubkeyHex, ignoreCase = true) }
            val signed = signer.signEvent(
                kind = Nip7D.KIND_FORUM_TOPIC,
                content = trimmedContent,
                tags = Nip7D.buildTopicTags(
                    title = trimmedTitle,
                    categorySlug = categorySlug,
                    mentionedPubkeys = mentionedPubkeys
                )
            )
            val published = relayClient.publish(signed).getOrThrow()
            ingestEvent(published)
            val parsed = Nip7D.parseTopic(published)
                ?: return Result.failure(IllegalStateException("Published topic could not be parsed."))
            Result.success(parsed)
        } catch (e: Exception) {
            _actionError.tryEmit(e.message ?: "Failed to publish topic.")
            Result.failure(e)
        }
    }

    suspend fun createReply(
        topic: Nip7D.ForumTopic,
        parentId: String,
        parentAuthorPubkey: String,
        parentKind: Int,
        content: String
    ): Result<Nip7D.ForumReply> {
        val signer = activeSigner ?: return Result.failure(IllegalStateException("Read-only mode cannot publish."))
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Reply cannot be empty."))

        return try {
            val mentionedPubkeys = Nip7D.extractMentionedPubkeys(trimmed)
                .filterNot { it.equals(signer.pubkeyHex, ignoreCase = true) }
            val signed = signer.signEvent(
                kind = Nip7D.KIND_FORUM_REPLY,
                content = trimmed,
                tags = Nip7D.buildReplyTags(
                    topicId = topic.id,
                    topicAuthorPubkey = topic.pubkey,
                    parentId = parentId,
                    parentAuthorPubkey = parentAuthorPubkey,
                    parentKind = parentKind,
                    categorySlug = topic.categorySlug,
                    relayUrl = _config.value.relayUrl,
                    mentionedPubkeys = mentionedPubkeys
                )
            )
            val published = relayClient.publish(signed).getOrThrow()
            ingestEvent(published)
            val parsed = Nip7D.parseReply(published)
                ?: return Result.failure(IllegalStateException("Published reply could not be parsed."))
            Result.success(parsed)
        } catch (e: Exception) {
            _actionError.tryEmit(e.message ?: "Failed to publish reply.")
            Result.failure(e)
        }
    }

    fun toggleReaction(
        targetId: String,
        targetAuthorPubkey: String,
        targetKind: Int,
        topicId: String,
        emoji: String,
        existingReactionEventId: String?
    ) {
        val signer = activeSigner ?: return
        accountScope.launch(Dispatchers.IO) {
            try {
                if (existingReactionEventId != null) {
                    val signedDel = signer.signEvent(
                        kind = Nip7D.KIND_DELETION,
                        content = "",
                        tags = Nip7D.buildDeletionTags(listOf(existingReactionEventId), Nip7D.KIND_REACTION)
                    )
                    val published = relayClient.publish(signedDel).getOrThrow()
                    ingestEvent(published)
                } else {
                    val signedReact = signer.signEvent(
                        kind = Nip7D.KIND_REACTION,
                        content = emoji,
                        tags = Nip7D.buildReactionTags(
                            targetId = targetId,
                            targetAuthorPubkey = targetAuthorPubkey,
                            targetKind = targetKind,
                            topicId = topicId,
                            relayUrl = _config.value.relayUrl
                        )
                    )
                    val published = relayClient.publish(signedReact).getOrThrow()
                    ingestEvent(published)
                }
            } catch (e: Exception) {
                _actionError.tryEmit(e.message ?: "Reaction failed.")
            }
        }
    }

    suspend fun deleteOwnEvent(targetId: String, targetKind: Int): Result<Unit> {
        val signer = activeSigner ?: return Result.failure(IllegalStateException("Read-only mode cannot delete."))
        return try {
            val signed = signer.signEvent(
                kind = Nip7D.KIND_DELETION,
                content = "",
                tags = Nip7D.buildDeletionTags(listOf(targetId), targetKind)
            )
            val published = relayClient.publish(signed).getOrThrow()
            ingestEvent(published)
            Result.success(Unit)
        } catch (e: Exception) {
            _actionError.tryEmit(e.message ?: "Failed to delete post.")
            Result.failure(e)
        }
    }

    suspend fun uploadMedia(bytes: ByteArray, mimeType: String): Result<String> {
        val signer = activeSigner ?: return Result.failure(IllegalStateException("Sign in to upload media."))
        val cfg = _config.value
        if (cfg.blossomUrl.isBlank()) {
            return Result.failure(IllegalStateException("Media uploads are not enabled on this forum."))
        }
        if (cfg.blossomUploadMaxBytes > 0 && bytes.size > cfg.blossomUploadMaxBytes) {
            val maxMb = cfg.blossomUploadMaxBytes / (1024 * 1024)
            return Result.failure(IllegalStateException("File exceeds ${maxMb} MiB upload limit."))
        }
        return runCatching {
            try {
                apiClient.uploadMedia(_serverUrl.value, cfg.blossomUrl, bytes, mimeType, signer)
            } catch (e: MediaNotCleanException) {
                throw Exception(uploadErrorText(getApplication(), e), e)
            }
        }.onFailure {
            _actionError.tryEmit(it.message ?: "Media upload failed.")
        }
    }

    // -------------------------------------------------------------------------
    // Event Ingestion & Derived State
    // -------------------------------------------------------------------------

    internal fun ingestEvent(event: NostrEvent) {
        var changed = false
        var pendingNotif: (() -> Unit)? = null
        val deletedNotifIds = ArrayList<String>()
        val myPk = activePubkeyHex?.lowercase()
        val notif = notifRepo

        synchronized(stateLock) {
            when (event.kind) {
                Nip7D.KIND_DELETION -> {
                    val targets = Nip7D.parseDeletionTargetIds(event)
                    for (id in targets) {
                        val set = deletedByTarget.getOrPut(id) { HashSet() }
                        if (set.add(event.pubkey)) changed = true
                        topicsMap[id]?.let {
                            if (it.pubkey == event.pubkey) {
                                topicsMap.remove(id)
                                deletedNotifIds.add(id)
                                changed = true
                            }
                        }
                        repliesMap[id]?.let {
                            if (it.pubkey == event.pubkey) {
                                repliesMap.remove(id)
                                deletedNotifIds.add(id)
                                changed = true
                            }
                        }
                        reactionsMap[id]?.let { if (it.pubkey == event.pubkey) { reactionsMap.remove(id); changed = true } }
                    }
                }
                Nip7D.KIND_FORUM_TOPIC -> {
                    val parsed = Nip7D.parseTopic(event) ?: return
                    if (!topicsMap.containsKey(parsed.id)) {
                        topicsMap[parsed.id] = parsed
                        changed = true
                        if (myPk != null && notif != null &&
                            !parsed.pubkey.equals(myPk, ignoreCase = true) &&
                            !isDeleted(parsed.id, parsed.pubkey) &&
                            myPk in Nip7D.getTopicMentionedPubkeys(event)
                        ) {
                            pendingNotif = {
                                notif.addForumNotification(
                                    event = event,
                                    myPubkey = myPk,
                                    type = NotificationType.MENTION,
                                    topicId = parsed.id,
                                    postId = parsed.id,
                                    topicTitle = parsed.title,
                                    postContent = parsed.content
                                )
                            }
                        }
                    }
                }
                Nip7D.KIND_FORUM_REPLY -> {
                    val parsed = Nip7D.parseReply(event) ?: return
                    if (!repliesMap.containsKey(parsed.id)) {
                        repliesMap[parsed.id] = parsed
                        changed = true
                        val token = activeTopicToken
                        if (activeTopicId == parsed.topicId && token != 0L) {
                            fetchPublicScrupleTipsForTargets(listOf(parsed.id), expectedToken = token)
                        }
                        if (myPk != null && notif != null &&
                            !parsed.pubkey.equals(myPk, ignoreCase = true) &&
                            !isDeleted(parsed.id, parsed.pubkey)
                        ) {
                            val parentTopic = topicsMap[parsed.topicId]
                            val parentReply = if (parsed.parentId != parsed.topicId) {
                                repliesMap[parsed.parentId]
                            } else null
                            val isMention = Nip7D.isReplyMentionForUser(
                                reply = parsed,
                                myPubkey = myPk,
                                topicAuthorPubkey = parentTopic?.pubkey,
                                parentAuthorPubkey = parentReply?.pubkey
                            )
                            val isReplyToMe =
                                parsed.topicAuthorPubkey.equals(myPk, ignoreCase = true) ||
                                    parentTopic?.pubkey.equals(myPk, ignoreCase = true) ||
                                    parsed.parentAuthorPubkey.equals(myPk, ignoreCase = true) ||
                                    parentReply?.pubkey.equals(myPk, ignoreCase = true)
                            val notifType = when {
                                isMention -> NotificationType.MENTION
                                isReplyToMe -> NotificationType.REPLY
                                else -> null
                            }
                            if (notifType != null) {
                                val titleSnapshot = parentTopic?.title
                                pendingNotif = {
                                    notif.addForumNotification(
                                        event = event,
                                        myPubkey = myPk,
                                        type = notifType,
                                        topicId = parsed.topicId,
                                        postId = parsed.id,
                                        topicTitle = titleSnapshot,
                                        postContent = parsed.content
                                    )
                                }
                            }
                        }
                    }
                }
                Nip7D.KIND_REACTION -> {
                    val parsed = Nip7D.parseReaction(event) ?: return
                    if (!reactionsMap.containsKey(parsed.id)) {
                        reactionsMap[parsed.id] = parsed
                        changed = true
                    }
                }
                NipScrupleTips.KIND -> {
                    eventRepo?.addEvent(event)
                    scrupleTipReceiver?.let { receiver ->
                        accountScope.launch(Dispatchers.IO) {
                            receiver.handleTipEvent(event)
                        }
                    }
                }
            }
        }
        pendingNotif?.invoke()
        if (deletedNotifIds.isNotEmpty() && notif != null) {
            for (id in deletedNotifIds) notif.removeForumNotification(id)
        }
        if (event.kind != Nip7D.KIND_DELETION) {
            metadataFetcher?.queueProfileFetch(event.pubkey)
            if (event.kind == Nip7D.KIND_FORUM_TOPIC || event.kind == Nip7D.KIND_FORUM_REPLY) {
                for (mentionedPk in Nip7D.extractMentionedPubkeys(event.content)) {
                    metadataFetcher?.queueProfileFetch(mentionedPk)
                }
            }
        }
        if (changed) {
            scheduleRebuild()
        }
    }

    private fun scheduleRebuild() {
        synchronized(stateLock) {
            if (rebuildPending) return
            rebuildPending = true
        }
        accountScope.launch(Dispatchers.Default) {
            delay(40L)
            synchronized(stateLock) { rebuildPending = false }
            recomputeDerivedState()
        }
    }

    private fun isDeleted(id: String, authorPubkey: String): Boolean =
        deletedByTarget[id]?.contains(authorPubkey) == true

    private fun recomputeDerivedState() {
        val activeTopics: Map<String, Nip7D.ForumTopic>
        val activeRepliesById: Map<String, Nip7D.ForumReply>
        val repliesByTopic: Map<String, List<Nip7D.ForumReply>>
        val reactionsByTarget: Map<String, List<Nip7D.ForumReaction>>
        val postCounts: Map<String, Int>
        val memberPubkeys = LinkedHashSet<String>()
        memberPubkeys.addAll(serverMemberPubkeys)

        synchronized(stateLock) {
            val tMap = LinkedHashMap<String, Nip7D.ForumTopic>()
            val counts = HashMap<String, Int>()
            for (t in topicsMap.values) {
                if (!isDeleted(t.id, t.pubkey)) {
                    tMap[t.id] = t
                    counts[t.pubkey] = (counts[t.pubkey] ?: 0) + 1
                    memberPubkeys.add(t.pubkey)
                }
            }
            activeTopics = tMap

            val rById = LinkedHashMap<String, Nip7D.ForumReply>()
            val rByTopic = HashMap<String, MutableList<Nip7D.ForumReply>>()
            for (r in repliesMap.values) {
                if (!isDeleted(r.id, r.pubkey)) {
                    rById[r.id] = r
                    rByTopic.getOrPut(r.topicId) { ArrayList() }.add(r)
                    counts[r.pubkey] = (counts[r.pubkey] ?: 0) + 1
                    memberPubkeys.add(r.pubkey)
                }
            }
            for (list in rByTopic.values) {
                list.sortWith(compareBy<Nip7D.ForumReply> { it.createdAt }.thenBy { it.id })
            }
            activeRepliesById = rById
            repliesByTopic = rByTopic

            val rxByTarget = HashMap<String, MutableList<Nip7D.ForumReaction>>()
            for (rx in reactionsMap.values) {
                if (!isDeleted(rx.id, rx.pubkey)) {
                    rxByTarget.getOrPut(rx.targetId) { ArrayList() }.add(rx)
                    memberPubkeys.add(rx.pubkey)
                }
            }
            reactionsByTarget = rxByTarget
            postCounts = counts
        }

        val topicsStats = activeTopics.values.map { topic ->
            val replies = repliesByTopic[topic.id].orEmpty()
            val lastReply = replies.lastOrNull()
            val lastActivityAt = if (lastReply != null) maxOf(topic.createdAt, lastReply.createdAt) else topic.createdAt
            val lastAuthor = lastReply?.pubkey ?: topic.pubkey
            val opReactions = reactionsByTarget[topic.id]?.size ?: 0
            ForumTopicWithStats(
                topic = topic,
                replyCount = replies.size,
                reactionCount = opReactions,
                lastActivityAt = lastActivityAt,
                lastAuthorPubkey = lastAuthor
            )
        }.sortedWith(compareByDescending<ForumTopicWithStats> { it.lastActivityAt }.thenBy { it.topic.id })

        val categories = _config.value.categories.sortedBy { it.order }
        val summaries = categories.map { cat ->
            val catTopics = topicsStats.filter { it.topic.categorySlug == cat.slug }
            val replyCount = catTopics.sumOf { it.replyCount }
            val latest = catTopics.maxByOrNull { it.lastActivityAt }
            ForumCategorySummary(
                category = cat,
                topicCount = catTopics.size,
                replyCount = replyCount,
                latestTopic = latest?.topic,
                latestAuthorPubkey = latest?.lastAuthorPubkey,
                latestActivityAt = latest?.lastActivityAt
            )
        }

        _topicsById.value = activeTopics
        _repliesById.value = activeRepliesById
        _repliesByTopicId.value = repliesByTopic
        _reactionsByTargetId.value = reactionsByTarget
        _postCountByAuthor.value = postCounts
        _forumMemberPubkeys.value = memberPubkeys
        _allTopics.value = topicsStats
        _categorySummaries.value = summaries
    }

    override fun onCleared() {
        super.onCleared()
        invoicePollJob?.cancel()
        previewFlushJob?.cancel()
        closePublicTipSubscription()
        clearPreviewState()
        indexUnsub?.invoke()
        val prevTopicUnsub = synchronized(topicSubLock) {
            activeTopicToken = 0L
            activeTopicId = null
            activeTopicUnsub.also { activeTopicUnsub = null }
        }
        prevTopicUnsub?.invoke()
        relayClient.disconnect()
    }
}
