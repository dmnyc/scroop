package com.scroop.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.EmojiSet
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.Nip30
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrUriData
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayPool
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

internal const val EMOJI_PACKS_SUB_PREFIX = "emoji-packs-"

/**
 * Relays named by someone else, such as in a pasted link. Leaves out local addresses and unencrypted
 * connections, which are only for relays the user added.
 */
internal fun untrustedRelays(urls: List<String>, max: Int): List<String> =
    urls.map { it.trimEnd('/') }.filter { RelayConfig.isValidUrl(it) }.distinct().take(max)

internal class PackEvents(val events: List<NostrEvent>, val eoseCount: Int)

/**
 * Query [relays] once and collect the results, until all have answered or [timeoutMs] passes.
 * With [settleMs], slow relays only get that much longer once half have answered.
 */
internal suspend fun fetchPackEvents(
    relayPool: RelayPool,
    subId: String,
    filters: List<Filter>,
    relays: List<String>,
    timeoutMs: Long,
    settleMs: Long? = null
): PackEvents = coroutineScope {
    require(subId.startsWith(EMOJI_PACKS_SUB_PREFIX))
    relayPool.registerDedupBypass(EMOJI_PACKS_SUB_PREFIX)
    val events = ConcurrentLinkedQueue<NostrEvent>()
    val eoseCount = AtomicInteger()
    val eventJob = launch(start = CoroutineStart.UNDISPATCHED) {
        relayPool.relayEvents.collect { if (it.subscriptionId == subId) events.add(it.event) }
    }
    val eoseJob = launch(start = CoroutineStart.UNDISPATCHED) {
        relayPool.eoseSignals.collect { if (it == subId) eoseCount.incrementAndGet() }
    }
    try {
        val message = ClientMessage.req(subId, filters)
        val asked = relays.count { relayPool.sendToRelayOrEphemeral(it, message, skipBadCheck = true) }
        withTimeoutOrNull(timeoutMs) {
            while (eoseCount.get() * 2 < asked) delay(50)
            withTimeoutOrNull(settleMs ?: timeoutMs) {
                while (eoseCount.get() < asked) delay(50)
            }
        }
        PackEvents(events.toList(), eoseCount.get())
    } finally {
        eventJob.cancel()
        eoseJob.cancel()
        relayPool.closeOnAllRelays(subId)
    }
}

/** Newest version of each pack, with packs by people the user follows first. */
internal fun rankPacks(
    events: List<NostrEvent>,
    isFollowing: (String) -> Boolean,
    isBlocked: (String) -> Boolean
): List<EmojiSet> = events
    .filter { it.kind == Nip30.KIND_EMOJI_SET && !isBlocked(it.pubkey) }
    .groupBy { event -> event.pubkey to event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) }
    .mapNotNull { (_, versions) -> Nip30.parseBrowsablePack(versions.maxBy { it.created_at }) }
    .sortedWith(compareByDescending<EmojiSet> { isFollowing(it.pubkey) }.thenByDescending { it.createdAt })

/** Browse, look up, add and remove NIP-30 emoji packs. */
class EmojiPacksViewModel : ViewModel() {
    private lateinit var feed: FeedViewModel

    val linkedSets get() = feed.customEmojiRepo.linkedSets

    /** Discovered packs, or null until the first load finishes. */
    private val _packs = MutableStateFlow<List<EmojiSet>?>(null)
    val packs: StateFlow<List<EmojiSet>?> = _packs

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    sealed interface Lookup {
        data object Idle : Lookup
        data object Loading : Lookup
        data object NotFound : Lookup
        data class Found(val pack: EmojiSet) : Lookup
    }

    private val _lookup = MutableStateFlow<Lookup>(Lookup.Idle)
    val lookup: StateFlow<Lookup> = _lookup
    private var lookupJob: Job? = null

    /** References of packs being added or removed right now. */
    private val _saving = MutableStateFlow<Set<String>>(emptySet())
    val saving: StateFlow<Set<String>> = _saving

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun init(feedViewModel: FeedViewModel) {
        feed = feedViewModel
    }

    /** Retry packs on the user's list that no relay had when the app started. */
    fun loadMissingPacks() {
        feed.listCrud.fetchEmojiSets(linkedSets.value.filter { it.second == null }.map { it.first })
    }

    fun loadPacks() {
        if (_loading.value) return
        _loading.value = true
        viewModelScope.launch {
            try {
                val follows = feed.contactRepo.getFollowList().map { it.pubkey }.take(500)
                val filters = buildList {
                    add(Filter(kinds = listOf(Nip30.KIND_EMOJI_SET), limit = 300))
                    // Follows' packs may be too old to make the newest 300.
                    if (follows.isNotEmpty()) {
                        add(Filter(kinds = listOf(Nip30.KIND_EMOJI_SET), authors = follows, limit = 200))
                    }
                }
                val result = fetchPackEvents(
                    feed.relayPool, "${EMOJI_PACKS_SUB_PREFIX}explore-${System.nanoTime()}", filters, browseRelays(), 8_000, settleMs = 1_500
                )
                if (result.eoseCount == 0 && result.events.isEmpty()) {
                    _error.value = "No relays responded. Check your connection and try again."
                    return@launch
                }
                _packs.value = withContext(Dispatchers.Default) {
                    rankPacks(result.events, feed.contactRepo::isFollowing, feed.muteRepo::isBlocked)
                }
            } finally {
                _loading.value = false
            }
        }
    }

    fun lookUp(ref: NostrUriData.AddressRef?) {
        lookupJob?.cancel()
        val author = ref?.author
        if (ref == null || author == null) {
            _lookup.value = Lookup.Idle
            return
        }
        _lookup.value = Lookup.Loading
        lookupJob = viewModelScope.launch {
            val filter = Filter(
                kinds = listOf(Nip30.KIND_EMOJI_SET), authors = listOf(author), dTags = listOf(ref.dTag), limit = 1
            )
            val relays = untrustedRelays(ref.relays, max = 5) +
                untrustedRelays(feed.relayListRepo.getWriteRelays(author).orEmpty(), max = 5) + browseRelays()
            val result = fetchPackEvents(
                feed.relayPool, "${EMOJI_PACKS_SUB_PREFIX}link-${System.nanoTime()}", listOf(filter), relays.distinct(), 6_000
            )
            val newest = result.events
                .filter { event ->
                    event.kind == Nip30.KIND_EMOJI_SET && event.pubkey == author &&
                        event.tags.any { it.size >= 2 && it[0] == "d" && it[1] == ref.dTag }
                }
                .maxByOrNull { it.created_at }
            _lookup.value = newest?.let { Nip30.parseBrowsablePack(it) }?.let { Lookup.Found(it) } ?: Lookup.NotFound
        }
    }

    fun add(pack: EmojiSet) = save(pack.reference, linked = true, pack = pack)

    fun remove(ref: String) = save(ref, linked = false, pack = null)

    fun clearError() {
        _error.value = null
    }

    fun requestProfile(pubkey: String) {
        if (feed.eventRepo.getProfileData(pubkey) == null) feed.queueProfileFetch(pubkey)
    }

    private fun save(ref: String, linked: Boolean, pack: EmojiSet?) {
        if (ref in _saving.value) return
        if (feed.keyRepo.isReadOnly()) {
            _error.value = "This account is read-only. Log in with your key or a signer to change your packs."
            return
        }
        _saving.update { it + ref }
        viewModelScope.launch {
            try {
                if (feed.listCrud.setPackLinked(ref, linked)) {
                    // Your own packs are already loaded, unfiltered, so don't replace them.
                    pack?.takeIf { it.pubkey != feed.getUserPubkey() }?.let { feed.customEmojiRepo.addSet(it) }
                } else {
                    _error.value = "Couldn't update your emoji list. Your relays may be unreachable. Try again."
                }
            } finally {
                _saving.update { it - ref }
            }
        }
    }

    private fun browseRelays(): List<String> =
        (feed.keyRepo.getRelays().filter { it.read }.map { it.url } + RelayConfig.DEFAULT_INDEXER_RELAYS).distinct()
}
