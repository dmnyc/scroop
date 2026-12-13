package com.scroop.app.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayPool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * UI state for the onboarding topics step. Discovers active hashtags from
 * standard Nostr relays (recent kind 1 notes and kind 30015 interest sets),
 * ranked by unique author frequency, and tracks the user's selections.
 * Publishing is delegated to FeedViewModel.followHashtags once the user
 * continues — this class only owns the pick-list UI state.
 */
class TopicOnboardingViewModel(app: Application) : AndroidViewModel(app) {

    private val _popularTopics = MutableStateFlow<List<String>>(emptyList())
    val popularTopics: StateFlow<List<String>> = _popularTopics

    private val _loadingPopular = MutableStateFlow(true)
    val loadingPopular: StateFlow<Boolean> = _loadingPopular

    private var allTopics: List<String> = FALLBACK_TOPICS

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions

    private val _selectedTopics = MutableStateFlow<Set<String>>(emptySet())
    val selectedTopics: StateFlow<Set<String>> = _selectedTopics

    private var loadJob: Job? = null

    fun load(relayPool: RelayPool) {
        if (loadJob != null) return
        loadJob = viewModelScope.launch {
            discoverTopicsFromRelays(relayPool)
        }
    }

    private suspend fun discoverTopicsFromRelays(relayPool: RelayPool) {
        val subId = "topics-discover"
        try {
            val authorsByTag = LinkedHashMap<String, MutableSet<String>>()
            val seenEvents = mutableSetOf<String>()

            val filters = listOf(
                Filter(kinds = listOf(1), limit = 300),
                Filter(kinds = listOf(Nip51.KIND_INTEREST_SET), limit = 50)
            )
            val reqMsg = ClientMessage.req(subId, filters)

            val done = CompletableDeferred<Unit>()
            val readUrls = relayPool.getReadRelayUrls().toSet()
            val extraRelays = RelayConfig.DEFAULT_INDEXER_RELAYS.filter { it !in readUrls }
            val expectedEose = (readUrls.size + extraRelays.size).coerceIn(1, 3)
            var eoseCount = 0

            val collectJob = viewModelScope.launch {
                relayPool.relayEvents.collect { relayEvent ->
                    if (relayEvent.subscriptionId != subId) return@collect
                    val event = relayEvent.event
                    if (!seenEvents.add(event.id)) return@collect
                    extractHashtags(event, authorsByTag)
                }
            }
            val eoseJob = viewModelScope.launch {
                relayPool.eoseSignals.collect { id ->
                    if (id == subId) {
                        eoseCount++
                        if (eoseCount >= expectedEose) done.complete(Unit)
                    }
                }
            }

            relayPool.sendToReadRelays(reqMsg)
            for (url in extraRelays) {
                relayPool.sendToRelayOrEphemeral(url, reqMsg)
            }

            withTimeoutOrNull(6_000) { done.await() }
            collectJob.cancel()
            eoseJob.cancel()
            relayPool.closeOnAllRelays(subId)

            val ranked = authorsByTag.entries
                .sortedWith(compareByDescending<Map.Entry<String, MutableSet<String>>> { it.value.size }.thenBy { it.key })
                .map { it.key }

            val popular = ranked.take(40).ifEmpty { FALLBACK_TOPICS }
            allTopics = (ranked + FALLBACK_TOPICS).distinct()
            _popularTopics.value = popular
            _loadingPopular.value = false
            filterSuggestions(_query.value)
        } catch (e: Exception) {
            Log.e(TAG, "discoverTopicsFromRelays failed: ${e.message}")
            relayPool.closeOnAllRelays(subId)
            _popularTopics.value = FALLBACK_TOPICS
            allTopics = FALLBACK_TOPICS
            _loadingPopular.value = false
            filterSuggestions(_query.value)
        }
    }

    private fun extractHashtags(
        event: NostrEvent,
        authorsByTag: MutableMap<String, MutableSet<String>>
    ) {
        for (tag in event.tags) {
            if (tag.size >= 2 && tag[0] == "t") {
                val clean = tag[1].trim().lowercase().removePrefix("#")
                if (clean.length in 2..30 && VALID_TAG_REGEX.matches(clean)) {
                    authorsByTag.getOrPut(clean) { mutableSetOf() }.add(event.pubkey)
                }
            }
        }
    }

    fun updateQuery(q: String) {
        _query.value = q
        filterSuggestions(q)
    }

    private fun filterSuggestions(q: String) {
        val trimmed = q.trim().lowercase().removePrefix("#")
        if (trimmed.isEmpty()) {
            _suggestions.value = emptyList()
            return
        }
        val selected = _selectedTopics.value
        _suggestions.value = allTopics.asSequence()
            .filter { it.contains(trimmed) && it !in selected }
            .sortedWith(compareBy({ !it.startsWith(trimmed) }, { it.length }, { it }))
            .take(20)
            .toList()
    }

    fun toggleTopic(topic: String) {
        val clean = topic.trim().lowercase().removePrefix("#")
        if (clean.isEmpty()) return
        val current = _selectedTopics.value
        _selectedTopics.value = if (clean in current) current - clean else current + clean
        filterSuggestions(_query.value)
    }

    fun addCustomTopic() {
        val clean = _query.value.trim().lowercase().removePrefix("#")
        if (clean.isEmpty()) return
        _selectedTopics.value = _selectedTopics.value + clean
        _query.value = ""
        _suggestions.value = emptyList()
    }

    fun reset() {
        loadJob?.cancel()
        loadJob = null
        _popularTopics.value = emptyList()
        _loadingPopular.value = true
        allTopics = FALLBACK_TOPICS
        _query.value = ""
        _suggestions.value = emptyList()
        _selectedTopics.value = emptySet()
    }

    companion object {
        private const val TAG = "TopicOnboarding"
        private val VALID_TAG_REGEX = Regex("^[\\p{L}\\p{N}_-]+$")
        private val FALLBACK_TOPICS = listOf(
            "nostr", "bitcoin", "grownostr", "photography", "art", "music",
            "tech", "coffee", "memes", "foodstr", "bookstr", "dev",
            "linux", "foss", "privacy", "freedom", "gaming", "travel",
            "nature", "fitness", "science", "news", "plebchain", "design"
        )
    }
}
