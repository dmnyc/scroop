package com.scroop.app.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.Nip02
import com.scroop.app.nostr.Nip09
import com.scroop.app.nostr.Nip10
import com.scroop.app.nostr.Nip22
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.Nip65
import com.scroop.app.nostr.NipA3
import com.scroop.app.nostr.SimpleGroupEntry
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.ProfileData
import com.scroop.app.relay.OutboxRouter
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.ContactRepository
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.DiscoveryState
import com.scroop.app.repo.ExtendedNetworkRepository
import com.scroop.app.repo.KeyRepository
import com.scroop.app.repo.PaymentTargetRepository
import com.scroop.app.repo.RelayHintStore
import com.scroop.app.repo.RelayListRepository
import com.scroop.app.relay.SubscriptionManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class ProfileSortMode(val labelResId: Int) {
    RECENCY(com.scroop.app.R.string.profile_sort_recent),
    LIKES(com.scroop.app.R.string.profile_sort_likes),
    REPOSTS(com.scroop.app.R.string.profile_sort_reposts),
    ZAPS(com.scroop.app.R.string.profile_sort_zaps),
    REPLIES(com.scroop.app.R.string.profile_sort_replies)
}

class UserProfileViewModel(app: Application) : AndroidViewModel(app) {
    private val keyRepo = KeyRepository(app)

    private val _profile = MutableStateFlow<ProfileData?>(null)
    val profile: StateFlow<ProfileData?> = _profile

    private val _isFollowing = MutableStateFlow(false)
    val isFollowing: StateFlow<Boolean> = _isFollowing

    private val _rootNotes = MutableStateFlow<List<NostrEvent>>(emptyList())
    val rootNotes: StateFlow<List<NostrEvent>> = _rootNotes

    private val _replies = MutableStateFlow<List<NostrEvent>>(emptyList())
    val replies: StateFlow<List<NostrEvent>> = _replies

    // Track which root notes are reposts: inner event id -> reposter pubkey
    private val _repostAuthors = mutableMapOf<String, String>()
    val repostAuthors: Map<String, String> get() = _repostAuthors

    // Track each profile repost event so NIP-09 can remove the correct embedded note.
    private val _repostSortTime = mutableMapOf<String, Long>()
    private val _repostEventIdsByTarget = mutableMapOf<String, MutableSet<String>>()
    private val _repostEventTargets = mutableMapOf<String, String>()
    private val _repostEventTimes = mutableMapOf<String, MutableMap<String, Long>>()
    private val _deletedRepostEventIds = mutableSetOf<String>()

    private val _followList = MutableStateFlow<List<Nip02.FollowEntry>>(emptyList())
    val followList: StateFlow<List<Nip02.FollowEntry>> = _followList

    private val _relayList = MutableStateFlow<List<RelayConfig>>(emptyList())
    val relayList: StateFlow<List<RelayConfig>> = _relayList

    private val _paymentTargets = MutableStateFlow<List<NipA3.PaymentTarget>>(emptyList())
    val paymentTargets: StateFlow<List<NipA3.PaymentTarget>> = _paymentTargets

    private val _pinnedNoteIds = MutableStateFlow<Set<String>>(emptySet())
    val pinnedNoteIds: StateFlow<Set<String>> = _pinnedNoteIds

    private val _relayHints = MutableStateFlow<Set<String>>(emptySet())
    val relayHints: StateFlow<Set<String>> = _relayHints

    private val _followedBy = MutableStateFlow<List<String>>(emptyList())
    val followedBy: StateFlow<List<String>> = _followedBy

    private val _followProfileVersion = MutableStateFlow(0)
    val followProfileVersion: StateFlow<Int> = _followProfileVersion

    private val _notesSortMode = MutableStateFlow(ProfileSortMode.RECENCY)
    val notesSortMode: StateFlow<ProfileSortMode> = _notesSortMode

    private val _repliesSortMode = MutableStateFlow(ProfileSortMode.RECENCY)
    val repliesSortMode: StateFlow<ProfileSortMode> = _repliesSortMode

    private val _sortedNotes = MutableStateFlow<List<NostrEvent>>(emptyList())
    val sortedNotes: StateFlow<List<NostrEvent>> = _sortedNotes

    private val _sortedReplies = MutableStateFlow<List<NostrEvent>>(emptyList())
    val sortedReplies: StateFlow<List<NostrEvent>> = _sortedReplies

    private val _followers = MutableStateFlow<List<ProfileData>>(emptyList())
    val followers: StateFlow<List<ProfileData>> = _followers

    private val _followersLoading = MutableStateFlow(false)
    val followersLoading: StateFlow<Boolean> = _followersLoading

    private val _galleryPosts = MutableStateFlow<List<NostrEvent>>(emptyList())
    val galleryPosts: StateFlow<List<NostrEvent>> = _galleryPosts

    private val _groups = MutableStateFlow<List<SimpleGroupEntry>>(emptyList())
    val groups: StateFlow<List<SimpleGroupEntry>> = _groups

    private val _groupsLoading = MutableStateFlow(false)
    val groupsLoading: StateFlow<Boolean> = _groupsLoading

    private var targetPubkey: String = ""
    private var eventRepoRef: EventRepository? = null
    private var relayPoolRef: RelayPool? = null
    private var outboxRouterRef: OutboxRouter? = null
    private var subManagerRef: SubscriptionManager? = null
    private var relayHintStoreRef: RelayHintStore? = null
    private var paymentTargetRepoRef: PaymentTargetRepository? = null
    private val activeEngagementSubIds = mutableListOf<String>()
    private val activeFollowProfileSubIds = mutableListOf<String>()
    private var topRelayUrls: List<String> = emptyList()

    private var extendedNetworkRepoRef: ExtendedNetworkRepository? = null
    private var isLoadingMoreNotes = false
    private var isLoadingMoreReplies = false
    private var profileFollowersGen = 0
    private var profileFollowersJob: Job? = null
    private var resortJob: Job? = null
    private val activeFollowerSubIds = mutableListOf<String>()
    // Track oldest event timestamps from the target user (kind 1/6) for pagination.
    // rootNotes contains repost inner events with different authors/timestamps,
    // so we track the user's own event timestamps separately.
    private var oldestNoteTimestamp: Long = Long.MAX_VALUE
    private var oldestReplyTimestamp: Long = Long.MAX_VALUE
    private var latestProfileTimestamp: Long = 0
    private var latestFollowListTimestamp: Long = 0
    private var latestRelayListTimestamp: Long = 0

    companion object {
        private val SUB_IDS = setOf("userprofile", "userposts", "usergallery", "userfollows", "userrelays", "userpins", "usergroups", "userpaytargets", "followprofiles")
    }

    fun loadProfile(
        pubkey: String,
        eventRepo: EventRepository,
        contactRepo: ContactRepository,
        relayPool: RelayPool,
        outboxRouter: OutboxRouter? = null,
        relayListRepo: RelayListRepository? = null,
        subManager: SubscriptionManager? = null,
        topRelayUrls: List<String> = emptyList(),
        relayHintStore: RelayHintStore? = null,
        extendedNetworkRepo: ExtendedNetworkRepository? = null,
        paymentTargetRepo: PaymentTargetRepository? = null
    ) {
        targetPubkey = pubkey
        _repostAuthors.clear()
        _repostSortTime.clear()
        _repostEventIdsByTarget.clear()
        _repostEventTargets.clear()
        _repostEventTimes.clear()
        _deletedRepostEventIds.clear()
        eventRepoRef = eventRepo
        relayPoolRef = relayPool
        outboxRouterRef = outboxRouter
        subManagerRef = subManager
        relayHintStoreRef = relayHintStore
        this.topRelayUrls = topRelayUrls
        oldestNoteTimestamp = Long.MAX_VALUE
        oldestReplyTimestamp = Long.MAX_VALUE
        latestProfileTimestamp = 0
        latestFollowListTimestamp = 0
        latestRelayListTimestamp = 0
        _notesSortMode.value = ProfileSortMode.RECENCY
        _repliesSortMode.value = ProfileSortMode.RECENCY
        _sortedNotes.value = emptyList()
        _sortedReplies.value = emptyList()
        _followers.value = emptyList()
        _followersLoading.value = false
        _galleryPosts.value = emptyList()
        _groups.value = emptyList()
        _groupsLoading.value = false
        _profile.value = eventRepo.getProfileData(pubkey)
        paymentTargetRepoRef = paymentTargetRepo
        _paymentTargets.value = paymentTargetRepo?.getTargets(pubkey) ?: emptyList()
        _relayHints.value = relayHintStore?.getHints(pubkey) ?: emptySet()
        _isFollowing.value = contactRepo.isFollowing(pubkey)
        extendedNetworkRepoRef = extendedNetworkRepo
        _followedBy.value = extendedNetworkRepo?.getFollowedBy(pubkey)?.toList() ?: emptyList()
        Log.d("UserProfileVM", "loadProfile: followedBy=${_followedBy.value.size} for $pubkey, discoveryState=${extendedNetworkRepo?.discoveryState?.value}")

        // If social graph is still being computed, re-query when discovery completes
        if (_followedBy.value.isEmpty() && extendedNetworkRepo != null) {
            viewModelScope.launch {
                extendedNetworkRepo.discoveryState.first { it is DiscoveryState.Complete || it is DiscoveryState.Failed }
                val result = extendedNetworkRepo.getFollowedBy(pubkey).toList()
                Log.d("UserProfileVM", "Discovery finished, followedBy=${result.size} for $pubkey")
                _followedBy.value = result
            }
        }

        // Close any prior subs (e.g. re-subscribe after relay list discovery)
        closeAllSubs(relayPool)

        // Request relay list for this user
        outboxRouter?.requestMissingRelayLists(listOf(pubkey))

        // Request fresh profile, posts, follow list, and relay list
        val profileFilter = Filter(kinds = listOf(0, NipScrupleTips.KIND_CONFIG), authors = listOf(pubkey), limit = 4)
        val postsFilter = Filter(kinds = listOf(1, Nip22.KIND_COMMENT, 5, 6, 1068, 6969, 30023, 20, 21, 22), authors = listOf(pubkey), limit = 50)
        // Gallery posts can be old and curated — fetch separately with no since filter, higher limit
        val galleryFilter = Filter(kinds = listOf(20, 21, 22), authors = listOf(pubkey), limit = 100)
        val followFilter = Filter(kinds = listOf(3), authors = listOf(pubkey), limit = 1)
        val relayFilter = Filter(kinds = listOf(10002), authors = listOf(pubkey), limit = 1)
        val pinFilter = Filter(kinds = listOf(10001), authors = listOf(pubkey), limit = 1)
        val groupsFilter = Filter(kinds = listOf(Nip51.KIND_SIMPLE_GROUPS), authors = listOf(pubkey), limit = 1)
        val payTargetsFilter = Filter(kinds = listOf(NipA3.KIND), authors = listOf(pubkey), limit = 1)

        if (outboxRouter != null) {
            outboxRouter.subscribeToUserWriteRelays("userprofile", pubkey, profileFilter)
            outboxRouter.subscribeToUserWriteRelays("userposts", pubkey, postsFilter)
            outboxRouter.subscribeToUserWriteRelays("usergallery", pubkey, galleryFilter)
            outboxRouter.subscribeToUserWriteRelays("userfollows", pubkey, followFilter)
            outboxRouter.subscribeToUserWriteRelays("userrelays", pubkey, relayFilter)
            outboxRouter.subscribeToUserWriteRelays("userpins", pubkey, pinFilter)
            outboxRouter.subscribeToUserWriteRelays("usergroups", pubkey, groupsFilter)
            outboxRouter.subscribeToUserWriteRelays("userpaytargets", pubkey, payTargetsFilter)
        } else {
            relayPool.sendToAll(ClientMessage.req("userprofile", profileFilter))
            relayPool.sendToAll(ClientMessage.req("userposts", postsFilter))
            relayPool.sendToAll(ClientMessage.req("usergallery", galleryFilter))
            relayPool.sendToAll(ClientMessage.req("userfollows", followFilter))
            relayPool.sendToAll(ClientMessage.req("userrelays", relayFilter))
            relayPool.sendToAll(ClientMessage.req("userpins", pinFilter))
            relayPool.sendToAll(ClientMessage.req("usergroups", groupsFilter))
            relayPool.sendToAll(ClientMessage.req("userpaytargets", payTargetsFilter))
        }
        // Also query top scored relays as safety net
        for (url in topRelayUrls) {
            relayPool.sendToRelayOrEphemeral(url, ClientMessage.req("userposts", postsFilter))
            relayPool.sendToRelayOrEphemeral(url, ClientMessage.req("usergallery", galleryFilter))
            relayPool.sendToRelayOrEphemeral(url, ClientMessage.req("userprofile", profileFilter))
            relayPool.sendToRelayOrEphemeral(url, ClientMessage.req("userfollows", followFilter))
        }
        // Query indexer relays (damus, primal, nos.lol, coracle, nos.social) as a safety net
        // for profile metadata (kind 0), tip config (kind 10022), relay list (kind 10002), and groups list (kind 10009),
        // so we find newly published profiles and Scruple tip configs even when the user isn't on our pool.
        _groupsLoading.value = true
        val indexerProfileReq = ClientMessage.req("userprofile", profileFilter)
        val indexerRelayListReq = ClientMessage.req("userrelays", relayFilter)
        val indexerGroupsReq = ClientMessage.req("usergroups", groupsFilter)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelayOrEphemeral(url, indexerProfileReq, skipBadCheck = true)
            relayPool.sendToRelayOrEphemeral(url, indexerRelayListReq, skipBadCheck = true)
            relayPool.sendToRelayOrEphemeral(url, indexerGroupsReq, skipBadCheck = true)
        }

        // After posts EOSE, subscribe for engagement data
        if (subManager != null) {
            viewModelScope.launch {
                withTimeoutOrNull(15_000) {
                    relayPool.eoseSignals.first { it == "userposts" }
                }
                subscribeEngagementForProfile(relayPool)
            }
        }

        // Stop groups loading after EOSE or timeout
        viewModelScope.launch {
            withTimeoutOrNull(8_000) {
                relayPool.eoseSignals.first { it == "usergroups" }
            }
            _groupsLoading.value = false
        }

        viewModelScope.launch {
            relayPool.relayEvents.collect { (event, relayUrl, subscriptionId) ->
                // Track relay hints for all events we see
                relayHintStore?.addAuthorRelay(event.pubkey, relayUrl)
                relayHintStore?.extractHintsFromTags(event)
                // Refresh hints for the profile being viewed
                if (event.pubkey == pubkey) {
                    _relayHints.value = relayHintStore?.getHints(pubkey) ?: emptySet()
                }
                // Only process events from our own subscriptions
                if (subscriptionId !in SUB_IDS && !subscriptionId.startsWith("followprofiles") && !subscriptionId.startsWith("user-engage") && subscriptionId != "userposts-more" && subscriptionId != "userreplies-more") return@collect
                if (event.id in _deletedRepostEventIds) return@collect

                // Route engagement events — reactions, reposts, zaps, reply counts
                if (subscriptionId.startsWith("user-engage")) {
                    when (event.kind) {
                        6 -> eventRepo.addEvent(event)
                        7 -> eventRepo.addEvent(event)
                        9735 -> eventRepo.addEvent(event)
                        NipScrupleTips.KIND -> eventRepo.addEvent(event)
                        1, Nip22.KIND_COMMENT -> {
                            val parentId = Nip10.getReplyTarget(event)
                            if (parentId != null) eventRepo.addReplyCount(parentId, event.id)
                        }
                    }
                    scheduleResortIfNeeded()
                    return@collect
                }

                if (event.kind == 10002 && event.pubkey == pubkey) {
                    relayListRepo?.updateFromEvent(event)
                }
                if (event.kind == NipA3.KIND && event.pubkey == pubkey) {
                    paymentTargetRepoRef?.updateFromEvent(event)
                    _paymentTargets.value =
                        paymentTargetRepoRef?.getTargets(pubkey) ?: NipA3.parse(event)
                }
                if (event.pubkey == pubkey) {
                    when (event.kind) {
                        0 -> {
                            if (event.created_at > latestProfileTimestamp) {
                                latestProfileTimestamp = event.created_at
                                eventRepo.cacheEvent(event)
                                _profile.value = eventRepo.getProfileData(pubkey)
                            }
                        }
                        1, Nip22.KIND_COMMENT -> {
                            eventRepo.cacheEvent(event)
                            if (Nip10.getReplyTarget(event) == null) {
                                if (event.created_at < oldestNoteTimestamp) oldestNoteTimestamp = event.created_at
                                val current = _rootNotes.value.toMutableList()
                                if (current.none { it.id == event.id }) {
                                    current.add(event)
                                    current.sortByDescending { _repostSortTime[it.id] ?: it.created_at }
                                    _rootNotes.value = current
                                    scheduleResortIfNeeded()
                                }
                            } else {
                                if (event.created_at < oldestReplyTimestamp) oldestReplyTimestamp = event.created_at
                                val current = _replies.value.toMutableList()
                                if (current.none { it.id == event.id }) {
                                    current.add(event)
                                    current.sortByDescending { it.created_at }
                                    _replies.value = current
                                    scheduleResortIfNeeded()
                                }
                            }
                        }
                        30023, 1068, 6969 -> {
                            eventRepo.cacheEvent(event)
                            if (event.created_at < oldestNoteTimestamp) oldestNoteTimestamp = event.created_at
                            val current = _rootNotes.value.toMutableList()
                            if (current.none { it.id == event.id }) {
                                current.add(event)
                                current.sortByDescending { _repostSortTime[it.id] ?: it.created_at }
                                _rootNotes.value = current
                                scheduleResortIfNeeded()
                            }
                        }
                        20, 21, 22 -> {
                            eventRepo.cacheEvent(event)
                            if (event.created_at < oldestNoteTimestamp) oldestNoteTimestamp = event.created_at
                            // Add to gallery posts
                            val gallery = _galleryPosts.value.toMutableList()
                            if (gallery.none { it.id == event.id }) {
                                gallery.add(event)
                                gallery.sortByDescending { it.created_at }
                                _galleryPosts.value = gallery
                            }
                            // Also show in root notes feed
                            val current = _rootNotes.value.toMutableList()
                            if (current.none { it.id == event.id }) {
                                current.add(event)
                                current.sortByDescending { _repostSortTime[it.id] ?: it.created_at }
                                _rootNotes.value = current
                                scheduleResortIfNeeded()
                            }
                        }
                        5 -> {
                            // Feed the deletion through the shared repository as well, so
                            // the timeline and repost counters reconcile with this profile.
                            eventRepo.addEvent(event)
                            val currentRoots = _rootNotes.value.toMutableList()
                            val currentReplies = _replies.value.toMutableList()
                            var rootsChanged = false
                            var repliesChanged = false

                            for (deletedId in Nip09.getDeletedEventIds(event)) {
                                _deletedRepostEventIds.add(deletedId)
                                val targetId = _repostEventTargets.remove(deletedId)
                                if (targetId != null) {
                                    val repostIds = _repostEventIdsByTarget[targetId]
                                    repostIds?.remove(deletedId)
                                    _repostEventTimes[targetId]?.remove(deletedId)
                                    if (repostIds.isNullOrEmpty()) {
                                        _repostEventIdsByTarget.remove(targetId)
                                        _repostEventTimes.remove(targetId)
                                        _repostAuthors.remove(targetId)
                                        _repostSortTime.remove(targetId)
                                        val original = currentRoots.firstOrNull { it.id == targetId }
                                            ?: eventRepo.getEvent(targetId)
                                        // If the embedded note was authored by this profile,
                                        // it remains a normal note after its repost is undone.
                                        if (original?.pubkey != pubkey) {
                                            if (currentRoots.removeAll { it.id == targetId }) rootsChanged = true
                                        }
                                    } else {
                                        _repostSortTime[targetId] =
                                            _repostEventTimes[targetId]?.values?.maxOrNull() ?: 0L
                                    }
                                    rootsChanged = true
                                } else {
                                    if (currentRoots.removeAll { it.id == deletedId }) rootsChanged = true
                                    if (currentReplies.removeAll { it.id == deletedId }) repliesChanged = true
                                }
                            }

                            if (rootsChanged) {
                                currentRoots.sortByDescending { _repostSortTime[it.id] ?: it.created_at }
                                _rootNotes.value = currentRoots
                                recomputeSortedNotes()
                            }
                            if (repliesChanged) {
                                _replies.value = currentReplies
                                recomputeSortedReplies()
                            }
                        }
                        6 -> {
                            if (event.id in _deletedRepostEventIds) return@collect
                            eventRepo.addEvent(event)
                            if (event.created_at < oldestNoteTimestamp) oldestNoteTimestamp = event.created_at
                            // Show the reposted event in profile's root notes and retain the
                            // wrapper IDs/timestamps so a later kind-5 deletion can undo it.
                            if (event.content.isNotBlank()) {
                                try {
                                    val inner = NostrEvent.fromJson(event.content)
                                    eventRepo.cacheEvent(inner)
                                    _repostEventTargets[event.id] = inner.id
                                    _repostEventIdsByTarget.getOrPut(inner.id) { mutableSetOf() }.add(event.id)
                                    val times = _repostEventTimes.getOrPut(inner.id) { mutableMapOf() }
                                    times[event.id] = event.created_at
                                    _repostAuthors[inner.id] = event.pubkey
                                    _repostSortTime[inner.id] = times.values.maxOrNull() ?: event.created_at
                                    val current = _rootNotes.value.toMutableList()
                                    current.removeAll { it.id == inner.id }
                                    current.add(inner)
                                    current.sortByDescending { _repostSortTime[it.id] ?: it.created_at }
                                    _rootNotes.value = current
                                    scheduleResortIfNeeded()
                                } catch (_: Exception) {}
                            }
                        }
                        3 -> {
                            if (event.created_at <= latestFollowListTimestamp) return@collect
                            latestFollowListTimestamp = event.created_at
                            val follows = Nip02.parseFollowList(event)
                            _followList.value = follows
                            // Request profiles for followed users we haven't cached
                            val uncached = follows
                                .map { it.pubkey }
                                .filter { eventRepo.getProfileData(it) == null }
                            if (uncached.isNotEmpty()) {
                                // Close any prior follow profile subs
                                for (subId in activeFollowProfileSubIds) relayPool.closeOnAllRelays(subId)
                                activeFollowProfileSubIds.clear()
                                // Chunk into batches to stay within relay filter limits
                                val batches = uncached.chunked(50)
                                batches.forEachIndexed { index, batch ->
                                    val subId = if (index == 0) "followprofiles" else "followprofiles-$index"
                                    activeFollowProfileSubIds.add(subId)
                                    val profileReq = Filter(
                                        kinds = listOf(0),
                                        authors = batch,
                                        limit = batch.size
                                    )
                                    relayPool.sendToAll(
                                        ClientMessage.req(subId, profileReq)
                                    )
                                }
                                // Close all followprofiles subs after EOSE or timeout
                                viewModelScope.launch {
                                    withTimeoutOrNull(15_000) {
                                        relayPool.eoseSignals.first { it == "followprofiles" }
                                    }
                                    for (subId in activeFollowProfileSubIds) {
                                        relayPool.closeOnAllRelays(subId)
                                    }
                                    activeFollowProfileSubIds.clear()
                                }
                            }
                        }
                        10001 -> {
                            _pinnedNoteIds.value = Nip51.parsePinList(event)
                        }
                        10002 -> {
                            if (event.created_at <= latestRelayListTimestamp) return@collect
                            latestRelayListTimestamp = event.created_at
                            _relayList.value = Nip65.parseRelayList(event)
                            // Re-subscribe now that we know the user's write relays
                            outboxRouterRef?.let { router ->
                                // Close old subs before re-subscribing
                                relayPool.closeOnAllRelays("userposts")
                                relayPool.closeOnAllRelays("userprofile")
                                relayPool.closeOnAllRelays("userfollows")
                                router.subscribeToUserWriteRelays("userposts", pubkey, postsFilter)
                                router.subscribeToUserWriteRelays("userprofile", pubkey, profileFilter)
                                router.subscribeToUserWriteRelays("userfollows", pubkey, followFilter)
                            }
                        }
                        Nip51.KIND_SIMPLE_GROUPS -> {
                            val parsed = Nip51.parseSimpleGroups(event)
                            if (parsed.isNotEmpty()) {
                                _groups.value = parsed
                            }
                            _groupsLoading.value = false
                        }
                    }
                } else if (event.kind == 0) {
                    // Profile for a followed user
                    eventRepo.cacheEvent(event)
                    _followProfileVersion.value++
                }
            }
        }
    }

    private fun subscribeEngagementForProfile(relayPool: RelayPool) {
        for (subId in activeEngagementSubIds) relayPool.closeOnAllRelays(subId)
        activeEngagementSubIds.clear()

        val eventIds = (_rootNotes.value.map { it.id } +
            _replies.value.map { it.id }).distinct()
        if (eventIds.isEmpty()) return

        // All events belong to targetPubkey — route to their inbox relays
        val router = outboxRouterRef
        if (router != null) {
            val eventsByAuthor = mapOf(targetPubkey to eventIds)
            router.subscribeEngagementByAuthors("user-engage", eventsByAuthor, activeEngagementSubIds)
        } else {
            // Fallback: no router available, use read relays
            eventIds.chunked(50).forEachIndexed { index, batch ->
                val subId = if (index == 0) "user-engage" else "user-engage-$index"
                activeEngagementSubIds.add(subId)
                val filters = listOf(
                    Filter(kinds = listOf(7), eTags = batch),
                    Filter(kinds = listOf(6), eTags = batch),
                    Filter(kinds = listOf(9735, NipScrupleTips.KIND), eTags = batch),
                    Filter(kinds = listOf(1, Nip22.KIND_COMMENT), eTags = batch)
                )
                relayPool.sendToReadRelays(ClientMessage.req(subId, filters))
            }
        }
        // Also query top scored relays for engagement
        eventIds.chunked(50).forEachIndexed { index, batch ->
            val subId = "user-engage-top-$index"
            activeEngagementSubIds.add(subId)
            val filters = listOf(
                Filter(kinds = listOf(7), eTags = batch),
                Filter(kinds = listOf(6), eTags = batch),
                Filter(kinds = listOf(9735, NipScrupleTips.KIND), eTags = batch),
                Filter(kinds = listOf(1, Nip22.KIND_COMMENT), eTags = batch)
            )
            for (url in topRelayUrls) {
                relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(subId, filters))
            }
        }
    }

    private fun closeAllSubs(relayPool: RelayPool) {
        for (subId in SUB_IDS) {
            relayPool.closeOnAllRelays(subId)
        }
        relayPool.closeOnAllRelays("userposts-more")
        relayPool.closeOnAllRelays("userreplies-more")
        for (subId in activeFollowProfileSubIds) {
            relayPool.closeOnAllRelays(subId)
        }
        activeFollowProfileSubIds.clear()
        for (subId in activeEngagementSubIds) {
            relayPool.closeOnAllRelays(subId)
        }
        activeEngagementSubIds.clear()
        for (subId in activeFollowerSubIds) {
            relayPool.closeOnAllRelays(subId)
        }
        activeFollowerSubIds.clear()
        resortJob?.cancel()
        resortJob = null
        profileFollowersJob?.cancel()
        profileFollowersJob = null
    }

    override fun onCleared() {
        super.onCleared()
        relayPoolRef?.let { closeAllSubs(it) }
    }

    fun loadMoreNotes() {
        if (isLoadingMoreNotes) return
        isLoadingMoreNotes = true
        if (oldestNoteTimestamp == Long.MAX_VALUE) { isLoadingMoreNotes = false; return }

        val pool = relayPoolRef ?: run { isLoadingMoreNotes = false; return }
        val filter = Filter(kinds = listOf(1, Nip22.KIND_COMMENT, 5, 6, 1068, 6969, 30023, 20, 21, 22), authors = listOf(targetPubkey), until = oldestNoteTimestamp - 1, limit = 50)

        val router = outboxRouterRef
        if (router != null) {
            router.subscribeToUserWriteRelays("userposts-more", targetPubkey, filter)
        } else {
            pool.sendToAll(ClientMessage.req("userposts-more", filter))
        }
        for (url in topRelayUrls) {
            pool.sendToRelayOrEphemeral(url, ClientMessage.req("userposts-more", filter))
        }

        viewModelScope.launch {
            withTimeoutOrNull(10_000) {
                pool.eoseSignals.first { it == "userposts-more" }
            }
            pool.closeOnAllRelays("userposts-more")
            isLoadingMoreNotes = false
            subscribeEngagementForProfile(pool)
            recomputeSortedNotes()
        }
    }

    fun loadMoreReplies() {
        if (isLoadingMoreReplies) return
        isLoadingMoreReplies = true
        if (oldestReplyTimestamp == Long.MAX_VALUE) { isLoadingMoreReplies = false; return }

        val pool = relayPoolRef ?: run { isLoadingMoreReplies = false; return }
        val filter = Filter(kinds = listOf(1, Nip22.KIND_COMMENT), authors = listOf(targetPubkey), until = oldestReplyTimestamp - 1, limit = 50)

        val router = outboxRouterRef
        if (router != null) {
            router.subscribeToUserWriteRelays("userreplies-more", targetPubkey, filter)
        } else {
            pool.sendToAll(ClientMessage.req("userreplies-more", filter))
        }
        for (url in topRelayUrls) {
            pool.sendToRelayOrEphemeral(url, ClientMessage.req("userreplies-more", filter))
        }

        viewModelScope.launch {
            withTimeoutOrNull(10_000) {
                pool.eoseSignals.first { it == "userreplies-more" }
            }
            pool.closeOnAllRelays("userreplies-more")
            isLoadingMoreReplies = false
            subscribeEngagementForProfile(pool)
            recomputeSortedReplies()
        }
    }

    fun setNotesSortMode(mode: ProfileSortMode) {
        _notesSortMode.value = mode
        if (mode == ProfileSortMode.RECENCY) {
            _sortedNotes.value = emptyList()
        } else {
            recomputeSortedNotes()
            if (activeEngagementSubIds.isEmpty()) {
                relayPoolRef?.let { subscribeEngagementForProfile(it) }
            }
        }
    }

    fun setRepliesSortMode(mode: ProfileSortMode) {
        _repliesSortMode.value = mode
        if (mode == ProfileSortMode.RECENCY) {
            _sortedReplies.value = emptyList()
        } else {
            recomputeSortedReplies()
            if (activeEngagementSubIds.isEmpty()) {
                relayPoolRef?.let { subscribeEngagementForProfile(it) }
            }
        }
    }

    private fun scheduleResortIfNeeded() {
        if (_notesSortMode.value == ProfileSortMode.RECENCY && _repliesSortMode.value == ProfileSortMode.RECENCY) return
        resortJob?.cancel()
        resortJob = viewModelScope.launch {
            delay(350)
            recomputeSortedNotes()
            recomputeSortedReplies()
        }
    }

    private fun recomputeSortedNotes() {
        val mode = _notesSortMode.value
        if (mode == ProfileSortMode.RECENCY) return
        _sortedNotes.value = sortEvents(_rootNotes.value, mode, eventRepoRef)
    }

    private fun recomputeSortedReplies() {
        val mode = _repliesSortMode.value
        if (mode == ProfileSortMode.RECENCY) return
        _sortedReplies.value = sortEvents(_replies.value, mode, eventRepoRef)
    }

    private fun sortEvents(
        events: List<NostrEvent>,
        mode: ProfileSortMode,
        repo: EventRepository?
    ): List<NostrEvent> {
        if (repo == null || mode == ProfileSortMode.RECENCY) return events
        return when (mode) {
            ProfileSortMode.RECENCY -> events
            ProfileSortMode.LIKES -> events.sortedWith(
                compareByDescending<NostrEvent> { repo.getReactionCount(it.id) }
                    .thenByDescending { it.created_at }
            )
            ProfileSortMode.REPOSTS -> events.sortedWith(
                compareByDescending<NostrEvent> { repo.getRepostCount(it.id) }
                    .thenByDescending { it.created_at }
            )
            ProfileSortMode.ZAPS -> events.sortedWith(
                compareByDescending<NostrEvent> { repo.getZapSats(it.id) }
                    .thenByDescending { it.created_at }
            )
            ProfileSortMode.REPLIES -> events.sortedWith(
                compareByDescending<NostrEvent> { repo.getReplyCount(it.id) }
                    .thenByDescending { it.created_at }
            )
        }
    }

    fun loadFollowers() {
        val pool = relayPoolRef ?: return
        if (_followersLoading.value && _followers.value.isNotEmpty()) return

        profileFollowersJob?.cancel()
        for (subId in activeFollowerSubIds) pool.closeOnAllRelays(subId)
        activeFollowerSubIds.clear()

        val pubkey = targetPubkey
        profileFollowersGen++
        val gen = profileFollowersGen
        val subId = "profile-followers-$gen"
        activeFollowerSubIds.add(subId)

        // Seed immediately from local social graph (known followers in network)
        val seenPubkeys = LinkedHashSet<String>()
        val initialProfiles = mutableListOf<ProfileData>()
        for (pk in extendedNetworkRepoRef?.getFollowedBy(pubkey).orEmpty()) {
            if (seenPubkeys.add(pk)) {
                initialProfiles.add(eventRepoRef?.getProfileData(pk) ?: stubProfile(pk))
            }
        }
        _followers.value = initialProfiles
        _followersLoading.value = true

        profileFollowersJob = viewModelScope.launch {
            val filter = Filter(kinds = listOf(3), pTags = listOf(pubkey), limit = 500)
            val reqMsg = ClientMessage.req(subId, filter)

            val collectJob = launch {
                pool.relayEvents.collect { (event, _, subscriptionId) ->
                    if (subscriptionId != subId) return@collect
                    if (profileFollowersGen != gen) return@collect
                    if (event.kind == 3 &&
                        event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == pubkey } &&
                        seenPubkeys.add(event.pubkey)
                    ) {
                        val profileData = eventRepoRef?.getProfileData(event.pubkey)
                            ?: stubProfile(event.pubkey)
                        _followers.value = _followers.value + profileData
                    }
                }
            }

            pool.sendToReadRelays(reqMsg)
            val readUrls = pool.getReadRelayUrls().toSet()
            val extraRelays = (topRelayUrls + RelayConfig.DEFAULT_INDEXER_RELAYS)
                .distinct()
                .filter { it !in readUrls }
            for (url in extraRelays) {
                pool.sendToRelayOrEphemeral(url, reqMsg)
            }

            // Wait for up to 3 relays to EOSE or timeout
            var eoseCount = 0
            val targetEose = (readUrls.size + extraRelays.size).coerceIn(1, 3)
            withTimeoutOrNull(6_000) {
                pool.eoseSignals.first { id ->
                    if (id == subId) eoseCount++
                    eoseCount >= targetEose
                }
            }
            delay(500)
            collectJob.cancel()
            pool.closeOnAllRelays(subId)
            activeFollowerSubIds.remove(subId)
            _followersLoading.value = false

            if (profileFollowersGen != gen) return@launch

            // Batch-fetch kind-0 metadata for any discovered followers not yet cached
            val missingProfilePubkeys = seenPubkeys.filter { eventRepoRef?.getProfileData(it) == null }
            if (missingProfilePubkeys.isEmpty()) return@launch

            val profileSubPrefix = "profile-follower-meta-$gen-"
            val profileSubIds = mutableListOf<String>()
            val profileCollectJob = launch {
                pool.relayEvents.collect { (event, _, subscriptionId) ->
                    if (!subscriptionId.startsWith(profileSubPrefix)) return@collect
                    if (profileFollowersGen != gen) return@collect
                    if (event.kind == 0 && event.pubkey in seenPubkeys) {
                        eventRepoRef?.cacheEvent(event)
                        val updated = ProfileData.fromEvent(event) ?: return@collect
                        val current = _followers.value
                        val idx = current.indexOfFirst { it.pubkey == event.pubkey }
                        if (idx >= 0) {
                            val mutable = current.toMutableList()
                            mutable[idx] = updated
                            _followers.value = mutable
                        }
                    }
                }
            }

            missingProfilePubkeys.chunked(50).forEachIndexed { index, batch ->
                val metaSubId = "$profileSubPrefix$index"
                profileSubIds.add(metaSubId)
                activeFollowerSubIds.add(metaSubId)
                val metaReq = ClientMessage.req(
                    metaSubId,
                    Filter(kinds = listOf(0), authors = batch, limit = batch.size)
                )
                pool.sendToAll(metaReq)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    if (url !in readUrls) pool.sendToRelayOrEphemeral(url, metaReq)
                }
            }

            withTimeoutOrNull(8_000) {
                var metaEose = 0
                pool.eoseSignals.first { id ->
                    if (id in profileSubIds) metaEose++
                    metaEose >= profileSubIds.size
                }
            }
            delay(500)
            profileCollectJob.cancel()
            for (metaSubId in profileSubIds) {
                pool.closeOnAllRelays(metaSubId)
                activeFollowerSubIds.remove(metaSubId)
            }
        }
    }

    private fun stubProfile(pubkey: String) = ProfileData(
        pubkey = pubkey,
        name = null,
        displayName = null,
        about = null,
        picture = null,
        banner = null,
        nip05 = null,
        lud16 = null,
        updatedAt = 0L
    )

    fun toggleFollow(
        contactRepo: ContactRepository,
        relayPool: RelayPool,
        signer: NostrSigner? = null
    ) {
        val s = signer ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) } ?: return
        val currentList = contactRepo.getFollowList()
        val newList = if (contactRepo.isFollowing(targetPubkey)) {
            Nip02.removeFollow(currentList, targetPubkey)
        } else {
            Nip02.addFollow(currentList, targetPubkey)
        }

        val tags = Nip02.buildFollowTags(newList)
        viewModelScope.launch {
            val event = s.signEvent(kind = 3, content = "", tags = tags)
            relayPool.sendToWriteRelays(ClientMessage.event(event))
            contactRepo.updateFromEvent(event)
            _isFollowing.value = contactRepo.isFollowing(targetPubkey)
        }
    }
}
