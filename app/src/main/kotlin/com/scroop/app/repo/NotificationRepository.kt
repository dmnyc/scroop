package com.scroop.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import com.scroop.app.nostr.Nip10
import com.scroop.app.nostr.Nip22
import com.scroop.app.nostr.Nip30
import com.scroop.app.nostr.Nip57
import com.scroop.app.nostr.Nip69
import com.scroop.app.nostr.Nip88
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.FlatNotificationItem
import com.scroop.app.nostr.NotificationGroup
import com.scroop.app.nostr.NotificationSummary
import com.scroop.app.nostr.NotificationType
import com.scroop.app.nostr.ProfileData
import com.scroop.app.nostr.ZapEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import money.scruple.ecash.ScrupleToken
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.TokenLockInfo

class NotificationRepository(
    private val context: Context,
    pubkeyHex: String?,
    private val muteRepo: MuteRepository? = null,
    private val eventRepo: EventRepository? = null
) {
    var spamClassifier: com.scroop.app.ml.NSpamClassifier? = null
    var spamAuthorCache: SpamAuthorCache? = null
    var safetyPrefs: SafetyPreferences? = null
    var contactRepo: ContactRepository? = null
    var extendedNetworkRepo: com.scroop.app.repo.ExtendedNetworkRepository? = null

    /** Offline decoder for `kind:9322` Scruple Tip `scashA...` tokens; injectable for JVM unit tests. */
    internal var scrupleTokenInspector: (String) -> TokenInfo? = { token ->
        eventRepo?.scrupleTokenInspector?.invoke(token) ?: try {
            ScrupleToken.inspectOrNull(token)
        } catch (_: Throwable) {
            null
        }
    }

    /** Offline verifier for `kind:9322` `salt` attribution (`scruple-ecash-context-v1`); injectable for JVM unit tests. */
    internal var scrupleContextVerifier: (String, String, String) -> Boolean = { token, ctxHash, salt ->
        eventRepo?.scrupleContextVerifier?.invoke(token, ctxHash, salt) ?: try {
            ScrupleToken.verifyContext(token, ctxHash, salt)
        } catch (_: Throwable) {
            false
        }
    }

    /** Offline BLAKE3-256 hex digest helper for computing `context_hash`; injectable for JVM unit tests. */
    internal var scrupleBlake3: (ByteArray) -> String = { data ->
        eventRepo?.scrupleBlake3?.invoke(data) ?: ScrupleToken.blake3Hex(data)
    }

    @Volatile private var currentPubkeyHex: String? = pubkeyHex

    private var prefs: SharedPreferences =
        context.getSharedPreferences("wisp_notif_${pubkeyHex ?: "anon"}", Context.MODE_PRIVATE)

    private val seenEvents = LruCache<String, Boolean>(2000)

    /**
     * IDs of the user's own recent events, mirrored from EventRouter.myOwnEventIds.
     * Used as a fallback ownership check when the referenced event has been evicted
     * from the LRU cache (so eventRepo.getEvent() returns null).
     */
    @Volatile var myOwnEventIds: Set<String> = emptySet()

    private val lock = Any()
    private val groupMap = mutableMapOf<String, NotificationGroup>()
    private val zapEventIdsByGroup = mutableMapOf<String, MutableSet<String>>()
    private val countedScrupleTipNotesByCm = mutableMapOf<String, NipScrupleTips.CountedNoteRecord>()
    private val rebuildScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rebuildSignals = Channel<Unit>(Channel.CONFLATED)

    private val _notifications = MutableStateFlow<List<NotificationGroup>>(emptyList())
    val notifications: StateFlow<List<NotificationGroup>> = _notifications

    private val flatItems = mutableListOf<FlatNotificationItem>()
    private val flatItemIds = mutableSetOf<String>()
    private val _flatNotifications = MutableStateFlow<List<FlatNotificationItem>>(emptyList())
    val flatNotifications: StateFlow<List<FlatNotificationItem>> = _flatNotifications

    private val _summary24h = MutableStateFlow(NotificationSummary())
    val summary24h: StateFlow<NotificationSummary> = _summary24h

    private val _hasUnread = MutableStateFlow(false)
    val hasUnread: StateFlow<Boolean> = _hasUnread

    private val _zapReceived = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val zapReceived: SharedFlow<Unit> = _zapReceived

    @Volatile var appIsActive: Boolean = true

    /** Only play sounds for events created after this timestamp (app start time). */
    @Volatile var soundEligibleAfter: Long = System.currentTimeMillis() / 1000

    @Volatile var isViewing: Boolean = false

    @Volatile private var lastReadTimestamp: Long = prefs.getLong(KEY_LAST_READ, 0L)
    @Volatile private var latestNotifTs: Long = prefs.getLong(KEY_LATEST_NOTIF_TS, 0L)

    private val _replyReceived = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val replyReceived: SharedFlow<Unit> = _replyReceived

    private val _notifReceived = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val notifReceived: SharedFlow<Int> = _notifReceived

    init {
        rebuildScope.launch {
            for (signal in rebuildSignals) {
                // One frame is enough to coalesce bursts from a single relay
                // batch without making single-arrival updates feel sluggish.
                delay(16)
                while (rebuildSignals.tryReceive().isSuccess) Unit
                synchronized(lock) {
                    rebuildSortedList()
                }
            }
        }
    }

    fun shutdown() {
        rebuildScope.cancel()
    }

    fun getLatestNotifTimestamp(): Long? = if (latestNotifTs > 0) latestNotifTs else null

    /**
     * Add a group chat reply (kind 9) as a reply notification.
     * Called from GroupListViewModel when a kind 9 message with a q-tag reply targets one of our messages.
     */
    fun addGroupChatReply(event: NostrEvent, myPubkey: String, replyToId: String, groupId: String) {
        if (event.pubkey == myPubkey) return
        if (muteRepo?.isBlocked(event.pubkey) == true) return
        synchronized(lock) {
            if (seenEvents.get(event.id) != null) return
            seenEvents.put(event.id, true)
            if (event.created_at > latestNotifTs) {
                latestNotifTs = event.created_at
                prefs.edit().putLong(KEY_LATEST_NOTIF_TS, event.created_at).apply()
            }

            val key = "reply:${event.id}"
            groupMap[key] = NotificationGroup.ReplyNotification(
                groupId = key,
                senderPubkey = event.pubkey,
                replyEventId = event.id,
                referencedEventId = replyToId,
                referencedEventHints = emptyList(),
                latestTimestamp = event.created_at
            )

            val flatReplyId = "reply:${event.id}"
            if (flatItemIds.add(flatReplyId)) {
                flatItems.add(FlatNotificationItem(
                    id = flatReplyId,
                    type = NotificationType.REPLY,
                    actorPubkey = event.pubkey,
                    referencedEventId = replyToId,
                    timestamp = event.created_at,
                    replyEventId = event.id,
                    groupChatId = groupId
                ))
            }

            if (event.created_at > lastReadTimestamp) {
                if (isViewing) {
                    lastReadTimestamp = event.created_at
                    prefs.edit().putLong(KEY_LAST_READ, event.created_at).apply()
                } else {
                    _hasUnread.value = true
                }
                if (event.created_at >= soundEligibleAfter && appIsActive) {
                    _replyReceived.tryEmit(Unit)
                }
            }
            scheduleRebuildSortedList()
        }
    }

    /**
     * Add a Scruple Talk NIP-70 forum mention (`kind:11` or `kind:1111`) or reply (`kind:1111`)
     * notification so forum members receive in-app notifications matching kind 1 notes.
     */
    fun addForumNotification(
        event: NostrEvent,
        myPubkey: String,
        type: NotificationType,
        topicId: String,
        postId: String,
        topicTitle: String?,
        postContent: String
    ) {
        val currentOwner = currentPubkeyHex
        if (currentOwner != null && myPubkey != currentOwner) return
        if (event.pubkey == myPubkey) return
        if (muteRepo?.isBlocked(event.pubkey) == true) return
        if (type != NotificationType.MENTION && type != NotificationType.REPLY) return

        synchronized(lock) {
            if (seenEvents.get(event.id) != null) return
            seenEvents.put(event.id, true)
            if (event.created_at > latestNotifTs) {
                latestNotifTs = event.created_at
                prefs.edit().putLong(KEY_LATEST_NOTIF_TS, event.created_at).apply()
            }

            val key = "forum:${event.id}"
            groupMap[key] = if (type == NotificationType.MENTION) {
                NotificationGroup.MentionNotification(
                    groupId = key,
                    senderPubkey = event.pubkey,
                    eventId = event.id,
                    relayHints = emptyList(),
                    latestTimestamp = event.created_at
                )
            } else {
                NotificationGroup.ReplyNotification(
                    groupId = key,
                    senderPubkey = event.pubkey,
                    replyEventId = event.id,
                    referencedEventId = topicId,
                    referencedEventHints = emptyList(),
                    latestTimestamp = event.created_at
                )
            }

            if (flatItemIds.add(key)) {
                flatItems.add(
                    FlatNotificationItem(
                        id = key,
                        type = type,
                        actorPubkey = event.pubkey,
                        referencedEventId = topicId,
                        timestamp = event.created_at,
                        replyEventId = if (type == NotificationType.REPLY) postId else null,
                        forumTopicId = topicId,
                        forumPostId = postId,
                        forumTopicTitle = topicTitle,
                        forumPostContent = postContent
                    )
                )
            }

            if (event.created_at > lastReadTimestamp) {
                if (isViewing) {
                    lastReadTimestamp = event.created_at
                    prefs.edit().putLong(KEY_LAST_READ, event.created_at).apply()
                } else {
                    _hasUnread.value = true
                }
                if (event.created_at >= soundEligibleAfter && appIsActive) {
                    if (type == NotificationType.REPLY) _replyReceived.tryEmit(Unit)
                    else _notifReceived.tryEmit(event.kind)
                }
            }
            scheduleRebuildSortedList()
        }
    }

    /** Remove a forum notification when its source event is deleted via NIP-09 (`kind:5`). */
    fun removeForumNotification(eventId: String) = synchronized(lock) {
        val key = "forum:$eventId"
        val removedGroup = groupMap.remove(key) != null
        val removedFlat = flatItemIds.remove(key)
        if (removedFlat) {
            flatItems.removeAll { it.id == key }
        }
        if (removedGroup || removedFlat) {
            scheduleRebuildSortedList()
        }
    }

    fun addEvent(event: NostrEvent, myPubkey: String, replyToMyEvent: Boolean = false, source: String = "") {
        // Reject events whose target pubkey does not match the active account.
        // Catches stale in-flight coroutines (e.g. ObjectBox seeding) that captured
        // a pubkey from a previous account and are still running after a switch.
        val currentOwner = currentPubkeyHex
        if (currentOwner != null && myPubkey != currentOwner) {
            if (DiagnosticLogger.isEnabled) {
                DiagnosticLogger.log("NOTIF", "REJECTED:stale_pubkey id=${event.id.take(12)} " +
                    "kind=${event.kind} myPubkey=${myPubkey.take(8)} currentOwner=${currentOwner.take(8)} source=$source")
            }
            return
        }
        if (event.pubkey == myPubkey) return
        // Defense-in-depth: reject events from blocked users even if the caller forgot to check.
        // For zap receipts, event.pubkey is the lightning service — check the actual zapper too.
        if (muteRepo?.isBlocked(event.pubkey) == true) return
        if (event.kind == 9735) {
            val zapperPubkey = eventRepo?.resolveZapSender(event)?.first
            if (zapperPubkey != null && muteRepo?.isBlocked(zapperPubkey) == true) return
        }
        if (safetyPrefs?.wotFilterEnabled?.value == true) {
            val netRepo = extendedNetworkRepo
            if (netRepo != null && netRepo.isNetworkReady()) {
                val pubkeyToCheck = if (event.kind == 9735) {
                    eventRepo?.resolveZapSender(event)?.first ?: event.pubkey
                } else event.pubkey
                if (!netRepo.isInQualifiedNetwork(pubkeyToCheck)) return
            }
        }
        val hasPTag = event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == myPubkey }
        // Kind 6 reposts may omit the p-tag; callers must pre-filter kind 6 ownership.
        // replyToMyEvent bypasses p-tag check for kind 1 / 1111 replies found via e-tag subscription.
        if (!hasPTag && event.kind != 6 && event.kind != Nip88.KIND_POLL_RESPONSE &&
            !(replyToMyEvent && (event.kind == 1 || event.kind == Nip22.KIND_COMMENT))) {
            if (DiagnosticLogger.isEnabled) {
                DiagnosticLogger.log("NOTIF", "REJECTED:no_ptag id=${event.id.take(12)} kind=${event.kind} " +
                    "pubkey=${event.pubkey.take(8)} myPubkey=${myPubkey.take(8)} source=$source " +
                    "hasPTag=false replyToMyEvent=$replyToMyEvent")
            }
            return
        }
        // Kind 1018 poll votes: only notify if the poll is ours
        if (event.kind == Nip88.KIND_POLL_RESPONSE) {
            val pollId = Nip88.getPollEventId(event)
            val pollEvent = pollId?.let { eventRepo?.getEvent(it) }
            if (pollEvent == null || pollEvent.pubkey != myPubkey) return
        }
        // Reactions, reposts, and zaps: only notify if the referenced event is ours.
        // A p-tag on these events can come from thread inheritance (the original note
        // being reacted to was in a thread the user participated in), so a p-tag match
        // alone is not sufficient.
        // If the referenced event is cached we can check authorship directly. If it has
        // been evicted from the LRU cache, we fall back to myOwnEventIds (the set of IDs
        // used to build the notif-replies-etag subscription) — if the ID is not there
        // either, we reject rather than risk a false positive.
        if (event.kind == 6 || event.kind == 7 || event.kind == 9735) {
            val referencedId = event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
            val referencedEvent = referencedId?.let { eventRepo?.getEvent(it) }
            val isOwnEvent = when {
                referencedEvent != null -> referencedEvent.pubkey == myPubkey
                referencedId != null -> referencedId in myOwnEventIds
                // No e-tag: profile/DM zap addressed directly to us via p-tag.
                // The relay subscription already filtered by p-tag = myPubkey so this is safe.
                else -> event.kind == 9735 && event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == myPubkey }
            }
            if (!isOwnEvent) {
                if (DiagnosticLogger.isEnabled) {
                    val refOwner = referencedEvent?.pubkey?.take(8) ?: if (referencedId != null) "not_cached" else "no_ref"
                    DiagnosticLogger.log("NOTIF", "REJECTED:not_our_event id=${event.id.take(12)} kind=${event.kind} " +
                        "refId=${referencedId?.take(12)} refOwner=$refOwner source=$source")
                }
                return
            }
        }

        // Score reply authors for spam *before* taking the lock. Feature
        // extraction runs several regex passes over up to ten notes per
        // author; doing it under the lock stalls every caller — including
        // the main thread — long enough to trip the input-dispatch ANR.
        if (event.kind == 1 || event.kind == Nip22.KIND_COMMENT) warmSpamScore(event)

        // Strictly decode & verify `kind:9322` Scruple Tip `scashA...` tokens (and any
        // `salt` attribution) off-lock before mutating notification state so forged,
        // malformed, wrong-federation, or unparseable events are rejected before touching
        // `seenEvents` or `latestNotifTs` and native FFI never runs while holding `lock`.
        val prevalidatedScrupleTip = if (event.kind == NipScrupleTips.KIND) {
            prevalidateScrupleTipEvent(
                event = event,
                myPubkey = myPubkey,
                tokenInspector = scrupleTokenInspector,
                contextVerifier = scrupleContextVerifier,
                blake3Fn = scrupleBlake3
            ) ?: return
        } else {
            null
        }

        synchronized(lock) {
            // Atomic check-then-put inside lock to prevent race when the same
            // event arrives from multiple relays concurrently (e.g. user-engage
            // subscriptions bypass RelayPool dedup).
            if (seenEvents.get(event.id) != null) return
            seenEvents.put(event.id, true)
            if (event.created_at > latestNotifTs) {
                latestNotifTs = event.created_at
                prefs.edit().putLong(KEY_LATEST_NOTIF_TS, event.created_at).apply()
            }

            val threadRoot = resolveThreadRoot(event)
            if (threadRoot != null && muteRepo?.isThreadMuted(threadRoot) == true) return

            val merged = when (event.kind) {
                6 -> mergeRepost(event)
                7 -> mergeReaction(event)
                1, Nip22.KIND_COMMENT -> mergeKind1(event)
                9735 -> mergeZap(event)
                NipScrupleTips.KIND -> mergeScrupleTip(event, myPubkey, prevalidatedScrupleTip!!)
                Nip88.KIND_POLL_RESPONSE -> mergeVote(event)
                else -> false
            }
            if (!merged) return

            if (DiagnosticLogger.isEnabled) {
                val ownershipStatus = if (event.kind in intArrayOf(6, 7, 9735)) {
                    val refId = event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
                    val refEvent = refId?.let { eventRepo?.getEvent(it) }
                    when {
                        refEvent?.pubkey == myPubkey -> "cached_ours"
                        refEvent != null -> "cached_others"
                        refId != null && refId in myOwnEventIds -> "fallback_ours"
                        else -> "not_cached"
                    }
                } else "n/a"
                val logMsg = "ACCEPTED id=${event.id.take(12)} kind=${event.kind} " +
                    "pubkey=${event.pubkey.take(8)} source=$source " +
                    "hasPTag=$hasPTag ownership=$ownershipStatus"
                DiagnosticLogger.log("NOTIF", logMsg)
                if (!hasPTag) {
                    DiagnosticLogger.log("CANARY", "accepted_without_ptag id=${event.id.take(12)} " +
                        "kind=${event.kind} source=$source replyToMyEvent=$replyToMyEvent")
                }
            }

            if (event.created_at > lastReadTimestamp) {
                if (isViewing) {
                    lastReadTimestamp = event.created_at
                    prefs.edit().putLong(KEY_LAST_READ, event.created_at).apply()
                } else {
                    _hasUnread.value = true
                }
                if (event.created_at >= soundEligibleAfter && appIsActive) {
                    when (event.kind) {
                        9735, NipScrupleTips.KIND -> _zapReceived.tryEmit(Unit)
                        1, Nip22.KIND_COMMENT -> {
                            // Replies get the ICQ flower effect; quotes/mentions get generic blip
                            val isQuote = event.tags.any { it.size >= 2 && it[0] == "q" }
                            val isReply = !isQuote && Nip10.getReplyTarget(event) != null
                            if (isReply) _replyReceived.tryEmit(Unit)
                            else _notifReceived.tryEmit(event.kind)
                        }
                        else -> _notifReceived.tryEmit(event.kind)
                    }
                }
            }
            scheduleRebuildSortedList()
        }
    }

    fun markRead() {
        _hasUnread.value = false
        val latestTimestamp = maxOf(
            _notifications.value.firstOrNull()?.latestTimestamp ?: 0L,
            _flatNotifications.value.firstOrNull()?.timestamp ?: 0L
        )
        if (latestTimestamp > lastReadTimestamp) {
            lastReadTimestamp = latestTimestamp
            prefs.edit().putLong(KEY_LAST_READ, latestTimestamp).apply()
        }
    }

    fun clear(clearPersisted: Boolean = false) {
        synchronized(lock) {
            seenEvents.evictAll()
            groupMap.clear()
            zapEventIdsByGroup.clear()
            countedScrupleTipNotesByCm.clear()
            flatItems.clear()
            flatItemIds.clear()
            _notifications.value = emptyList()
            _flatNotifications.value = emptyList()
            _summary24h.value = NotificationSummary()
            _hasUnread.value = false
            soundEligibleAfter = System.currentTimeMillis() / 1000
            myOwnEventIds = emptySet()
            if (clearPersisted) {
                prefs.edit().clear().apply()
                lastReadTimestamp = 0L
                latestNotifTs = 0L
            }
        }
        // DO NOT reset latestNotifTs or wipe prefs here — `prefs` may still
        // point to the outgoing account during switch. `reload()` re-points
        // prefs and re-reads these timestamps from the correct file.
    }

    /** Re-keys the repository to a new account: wipes in-memory state and
     *  re-points `prefs` to the new account's file. */
    fun reload(newPubkeyHex: String?) {
        clear()
        synchronized(lock) {
            currentPubkeyHex = newPubkeyHex
            prefs = context.getSharedPreferences("wisp_notif_${newPubkeyHex ?: "anon"}", Context.MODE_PRIVATE)
            @Suppress("ktlint:standard:property-naming")
            lastReadTimestamp = prefs.getLong("last_read_timestamp", 0L)
            @Suppress("ktlint:standard:property-naming")
            latestNotifTs = prefs.getLong("latest_notif_ts", 0L)
        }
    }

    fun purgeUser(pubkey: String) = synchronized(lock) {
        val toRemove = mutableListOf<String>()
        val toUpdate = mutableMapOf<String, NotificationGroup>()

        for ((key, group) in groupMap) {
            when (group) {
                is NotificationGroup.ReactionGroup -> {
                    val filtered = group.reactions.mapValues { (_, pks) -> pks.filter { it != pubkey } }
                        .filter { it.value.isNotEmpty() }
                    val filteredZaps = group.zapEntries.filter { it.pubkey != pubkey }
                    if (filtered.isEmpty() && filteredZaps.isEmpty()) toRemove.add(key)
                    else toUpdate[key] = group.copy(
                        reactions = filtered,
                        reactionTimestamps = group.reactionTimestamps - pubkey,
                        zapEntries = filteredZaps
                    )
                }
                is NotificationGroup.ReplyNotification -> {
                    if (group.senderPubkey == pubkey) toRemove.add(key)
                }
                is NotificationGroup.QuoteNotification -> {
                    if (group.senderPubkey == pubkey) toRemove.add(key)
                }
                is NotificationGroup.MentionNotification -> {
                    if (group.senderPubkey == pubkey) toRemove.add(key)
                }
            }
        }

        toRemove.forEach { groupMap.remove(it) }
        toUpdate.forEach { (k, v) -> groupMap[k] = v }
        flatItems.removeAll { item ->
            if (item.actorPubkey == pubkey) { flatItemIds.remove(item.id); true } else false
        }
        if (toRemove.isNotEmpty() || toUpdate.isNotEmpty()) {
            scheduleRebuildSortedList()
        }
    }

    fun refreshSplits() = synchronized(lock) {
        rebuildSortedList()
    }

    private fun scheduleRebuildSortedList() {
        rebuildSignals.trySend(Unit)
    }

    private fun rebuildSortedList() {
        val now = System.currentTimeMillis() / 1000
        val recentCutoff = now - RECENT_WINDOW_SECONDS

        val result = mutableListOf<NotificationGroup>()

        for (group in groupMap.values) {
            when (group) {
                is NotificationGroup.ReactionGroup -> {
                    val recentReactions = mutableMapOf<String, MutableList<String>>()
                    val olderReactions = mutableMapOf<String, MutableList<String>>()
                    val recentTimestamps = mutableMapOf<String, Long>()
                    val olderTimestamps = mutableMapOf<String, Long>()

                    for ((emoji, pubkeys) in group.reactions) {
                        for (pk in pubkeys) {
                            if (muteRepo?.isBlocked(pk) == true) continue
                            val ts = group.reactionTimestamps[pk] ?: 0L
                            if (ts >= recentCutoff) {
                                recentReactions.getOrPut(emoji) { mutableListOf() }.add(pk)
                                recentTimestamps[pk] = ts
                            } else {
                                olderReactions.getOrPut(emoji) { mutableListOf() }.add(pk)
                                olderTimestamps[pk] = ts
                            }
                        }
                    }

                    val recentZaps = group.zapEntries.filter { it.createdAt >= recentCutoff && muteRepo?.isBlocked(it.pubkey) != true }
                    val olderZaps = group.zapEntries.filter { it.createdAt < recentCutoff && muteRepo?.isBlocked(it.pubkey) != true }

                    if (recentReactions.isNotEmpty() || recentZaps.isNotEmpty()) {
                        val ts = maxOf(
                            recentTimestamps.values.maxOrNull() ?: 0L,
                            recentZaps.maxOfOrNull { it.createdAt } ?: 0L
                        )
                        result.add(group.copy(
                            groupId = "${group.groupId}:recent",
                            reactions = recentReactions,
                            reactionTimestamps = recentTimestamps,
                            zapEntries = recentZaps,
                            latestTimestamp = ts
                        ))
                    }
                    if (olderReactions.isNotEmpty() || olderZaps.isNotEmpty()) {
                        val ts = maxOf(
                            olderTimestamps.values.maxOrNull() ?: 0L,
                            olderZaps.maxOfOrNull { it.createdAt } ?: 0L
                        )
                        result.add(group.copy(
                            reactions = olderReactions,
                            reactionTimestamps = olderTimestamps,
                            zapEntries = olderZaps,
                            latestTimestamp = ts
                        ))
                    }
                }
                is NotificationGroup.ReplyNotification -> {
                    if (muteRepo?.isBlocked(group.senderPubkey) != true) result.add(group)
                }
                is NotificationGroup.QuoteNotification -> {
                    if (muteRepo?.isBlocked(group.senderPubkey) != true) result.add(group)
                }
                is NotificationGroup.MentionNotification -> {
                    if (muteRepo?.isBlocked(group.senderPubkey) != true) result.add(group)
                }
            }
        }

        val sorted = result.sortedByDescending { it.latestTimestamp }
        _notifications.value = if (sorted.size > 200) sorted.take(200) else sorted

        val sortedFlat = flatItems.filter { muteRepo?.isBlocked(it.actorPubkey) != true }
            .sortedByDescending { it.timestamp }
        _flatNotifications.value = if (sortedFlat.size > 500) sortedFlat.take(500) else sortedFlat

        // Compute 24h summary from raw groupMap (not the split result)
        val summaryCutoff = now - SUMMARY_WINDOW_SECONDS
        var replyCount = 0
        var reactionCount = 0
        var zapCount = 0
        var zapSats = 0L
        var repostCount = 0
        var mentionCount = 0
        var quoteCount = 0

        for (group in groupMap.values) {
            when (group) {
                is NotificationGroup.ReactionGroup -> {
                    for ((emoji, pubkeys) in group.reactions) {
                        for (pk in pubkeys) {
                            if (muteRepo?.isBlocked(pk) == true) continue
                            val ts = group.reactionTimestamps[pk] ?: 0L
                            if (ts >= summaryCutoff) {
                                when (emoji) {
                                    NotificationGroup.REPOST_EMOJI -> repostCount++
                                    NotificationGroup.ZAP_EMOJI -> {} // counted via zapEntries below
                                    else -> reactionCount++
                                }
                            }
                        }
                    }
                    for (zap in group.zapEntries) {
                        if (muteRepo?.isBlocked(zap.pubkey) == true) continue
                        if (zap.createdAt >= summaryCutoff) {
                            zapCount++
                            zapSats += zap.sats
                        }
                    }
                }
                is NotificationGroup.ReplyNotification -> {
                    if (muteRepo?.isBlocked(group.senderPubkey) != true && group.latestTimestamp >= summaryCutoff) replyCount++
                }
                is NotificationGroup.QuoteNotification -> {
                    if (muteRepo?.isBlocked(group.senderPubkey) != true && group.latestTimestamp >= summaryCutoff) quoteCount++
                }
                is NotificationGroup.MentionNotification -> {
                    if (muteRepo?.isBlocked(group.senderPubkey) != true && group.latestTimestamp >= summaryCutoff) mentionCount++
                }
            }
        }

        // Profile zaps (Lightning + Scruple) live in flatItems only — include them in 24h zap count.
        for (item in flatItems) {
            if (item.type == NotificationType.PROFILE_ZAP &&
                item.timestamp >= summaryCutoff &&
                muteRepo?.isBlocked(item.actorPubkey) != true
            ) {
                zapCount++
                zapSats += item.zapSats
            }
        }

        _summary24h.value = NotificationSummary(
            replyCount = replyCount,
            reactionCount = reactionCount,
            zapCount = zapCount,
            zapSats = zapSats,
            repostCount = repostCount,
            mentionCount = mentionCount,
            quoteCount = quoteCount
        )
    }

    private fun mergeReaction(event: NostrEvent): Boolean {
        val emoji = event.content.ifBlank { "❤️" }
        val eTag = event.tags.lastOrNull { it.size >= 2 && it[0] == "e" } ?: return false
        val referencedId = eTag[1]
        val eTagHint = eTag.getOrNull(2)?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }
        val key = "reactions:$referencedId"
        val existing = groupMap[key] as? NotificationGroup.ReactionGroup

        // Extract custom emoji URLs from event tags
        val eventEmojiUrls = Nip30.parseEmojiTags(event)

        if (existing != null) {
            val currentPubkeys = existing.reactions[emoji] ?: emptyList()
            if (event.pubkey in currentPubkeys) return false
            val updatedReactions = existing.reactions.toMutableMap()
            updatedReactions[emoji] = currentPubkeys + event.pubkey
            val updatedTimestamps = existing.reactionTimestamps.toMutableMap()
            updatedTimestamps[event.pubkey] = event.created_at
            val updatedEmojiUrls = if (eventEmojiUrls.isNotEmpty()) {
                existing.emojiUrls + eventEmojiUrls.map { (k, v) -> ":$k:" to v }
            } else existing.emojiUrls
            groupMap[key] = existing.copy(
                reactions = updatedReactions,
                reactionTimestamps = updatedTimestamps,
                emojiUrls = updatedEmojiUrls,
                latestTimestamp = maxOf(existing.latestTimestamp, event.created_at)
            )
        } else {
            val emojiUrls = eventEmojiUrls.map { (k, v) -> ":$k:" to v }.toMap()
            groupMap[key] = NotificationGroup.ReactionGroup(
                groupId = key,
                referencedEventId = referencedId,
                reactions = mapOf(emoji to listOf(event.pubkey)),
                reactionTimestamps = mapOf(event.pubkey to event.created_at),
                emojiUrls = emojiUrls,
                relayHints = listOfNotNull(eTagHint),
                latestTimestamp = event.created_at
            )
        }

        val shortcode = Nip30.shortcodeRegex.matchEntire(emoji)?.groupValues?.get(1)
        val flatEmojiUrl = eventEmojiUrls[shortcode ?: ""]
        val groupChatId = event.tags.firstOrNull { it.size >= 2 && it[0] == "h" }?.get(1)
        val flatId = "reaction:${referencedId}:${event.pubkey}:${emoji.hashCode()}"
        if (flatItemIds.add(flatId)) {
            flatItems.add(FlatNotificationItem(
                id = flatId,
                type = NotificationType.REACTION,
                actorPubkey = event.pubkey,
                referencedEventId = referencedId,
                timestamp = event.created_at,
                emoji = emoji,
                emojiUrl = flatEmojiUrl,
                isPrivateReaction = eventRepo?.isPrivate(event.id) == true,
                groupChatId = groupChatId
            ))
        }

        return true
    }

    private fun mergeZap(event: NostrEvent): Boolean {
        val amount = Nip57.getZapAmountSats(event)
        if (amount <= 0) return false
        val (zapperPubkey, message) = eventRepo?.resolveZapSender(event) ?: (null to "")
        if (zapperPubkey == null) return false
        val zapETag = event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }
            ?: return mergeProfileZap(event, zapperPubkey, amount)
        val referencedId = zapETag[1]
        val zapHint = zapETag.getOrNull(2)?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }
        val key = "reactions:$referencedId"
        // Secondary dedup: guard against LRU eviction in seenEvents allowing
        // the same 9735 event to be re-processed on periodic refresh cycles.
        val zapEventIds = zapEventIdsByGroup.getOrPut(key) { mutableSetOf() }
        if (!zapEventIds.add(event.id)) return false
        val isPrivate = Nip57.isPrivateZap(event)
        val entry = ZapEntry(pubkey = zapperPubkey, sats = amount, message = message, createdAt = event.created_at, receiptEventId = event.id, isPrivate = isPrivate)
        val emoji = NotificationGroup.ZAP_EMOJI
        val existing = groupMap[key] as? NotificationGroup.ReactionGroup

        if (existing != null) {
            val currentPubkeys = existing.reactions[emoji] ?: emptyList()
            val updatedReactions = existing.reactions.toMutableMap()
            if (zapperPubkey !in currentPubkeys) {
                updatedReactions[emoji] = currentPubkeys + zapperPubkey
            }
            val updatedTimestamps = existing.reactionTimestamps.toMutableMap()
            updatedTimestamps[zapperPubkey] = event.created_at
            groupMap[key] = existing.copy(
                reactions = updatedReactions,
                reactionTimestamps = updatedTimestamps,
                zapEntries = existing.zapEntries + entry,
                latestTimestamp = maxOf(existing.latestTimestamp, event.created_at)
            )
        } else {
            groupMap[key] = NotificationGroup.ReactionGroup(
                groupId = key,
                referencedEventId = referencedId,
                reactions = mapOf(emoji to listOf(zapperPubkey)),
                reactionTimestamps = mapOf(zapperPubkey to event.created_at),
                zapEntries = listOf(entry),
                relayHints = listOfNotNull(zapHint),
                latestTimestamp = event.created_at
            )
        }

        val groupChatId = event.tags.firstOrNull { it.size >= 2 && it[0] == "h" }?.get(1)
        // Check if this zap is a vote on a kind 6969 zap poll
        val referencedEvent = eventRepo?.getEvent(referencedId)
        val zapPollOptionIndex = if (referencedEvent?.kind == Nip69.KIND_ZAP_POLL) {
            Nip69.getZapPollOptionFromZapReceipt(event)
        } else null
        val flatZapId = "zap:${event.id}"
        if (flatItemIds.add(flatZapId)) {
            flatItems.add(FlatNotificationItem(
                id = flatZapId,
                type = NotificationType.ZAP,
                actorPubkey = zapperPubkey,
                referencedEventId = referencedId,
                timestamp = event.created_at,
                zapSats = amount,
                zapMessage = message,
                isPrivateZap = isPrivate,
                groupChatId = groupChatId,
                zapPollOptionIndex = zapPollOptionIndex
            ))
        }

        return true
    }

    private fun mergeProfileZap(event: NostrEvent, zapperPubkey: String, amount: Long): Boolean {
        val message = eventRepo?.resolveZapSender(event)?.second ?: Nip57.getZapMessage(event)
        val recipientPubkey = event.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1) ?: return false
        val flatZapId = "profilezap:${event.id}"
        if (flatItemIds.add(flatZapId)) {
            flatItems.add(FlatNotificationItem(
                id = flatZapId,
                type = NotificationType.PROFILE_ZAP,
                actorPubkey = zapperPubkey,
                referencedEventId = recipientPubkey,
                timestamp = event.created_at,
                zapSats = amount,
                zapMessage = message
            ))
        }
        return true
    }

    private fun mergeScrupleTip(
        event: NostrEvent,
        myPubkey: String,
        prevalidated: Pair<NipScrupleTips.ScrupleTip, TokenInfo>
    ): Boolean {
        val (tip, info) = prevalidated
        val recipientConfig = eventRepo?.getScrupleTipConfig(myPubkey)
        val recipientProfile = eventRepo?.getProfileData(myPubkey)
        return mergeValidatedScrupleTipLocked(
            event = event,
            tip = tip,
            info = info,
            recipientConfig = recipientConfig,
            recipientProfile = recipientProfile,
            countedNotesByCm = countedScrupleTipNotesByCm,
            groupMap = groupMap,
            zapEventIdsByGroup = zapEventIdsByGroup,
            flatItems = flatItems,
            flatItemIds = flatItemIds,
            // `salt` attribution was already cryptographically verified off-lock in
            // `prevalidateScrupleTipEvent` so native FFI never runs while holding `lock`.
            contextVerifier = { _, _, _ -> true },
            blake3Fn = scrupleBlake3
        )
    }

    private fun mergeKind1(event: NostrEvent): Boolean {
        val quotedId = event.tags.firstOrNull { it.size >= 2 && it[0] == "q" }?.get(1)
        if (quotedId != null) return mergeQuote(event, quotedId)

        val replyResult = Nip10.getReplyTargetWithHint(event)
        if (replyResult != null) return mergeReply(event, replyResult.first, replyResult.second)

        return mergeMention(event)
    }

    /**
     * Run the spam classifier for a reply author and cache the score.
     * Called from addEvent before synchronized(lock) — classifier feature
     * extraction is regex-heavy and must never run while holding the lock,
     * or main-thread callers (markRead, getAllPostCardEventIds) block past
     * the 5s input-dispatch deadline. SpamAuthorCache wraps LruCache, which
     * is thread-safe; a concurrent duplicate scoring is harmless.
     */
    private fun warmSpamScore(event: NostrEvent) {
        if (safetyPrefs?.spamFilterEnabled?.value != true) return
        if (contactRepo?.isFollowing(event.pubkey) == true) return
        if (safetyPrefs?.isSpamSafelisted(event.pubkey) == true) return
        // Only replies are spam-scored (see mergeReply); skip quotes/mentions
        if (event.tags.any { it.size >= 2 && it[0] == "q" }) return
        if (Nip10.getReplyTargetWithHint(event) == null) return
        val classifier = spamClassifier ?: return
        val cache = spamAuthorCache ?: return
        val repo = eventRepo ?: return
        val notes = repo.getCachedEventsByAuthor(event.pubkey, 1, 10)
        if (notes.isEmpty()) return
        if (cache.get(event.pubkey, notes.size) != null) return
        val inputs = notes.map { e ->
            com.scroop.app.ml.NoteInput(e.content, e.tags, e.created_at)
        }
        val score = classifier.score(inputs)
        if (score != null) cache.put(event.pubkey, score, inputs.size)
    }

    private fun mergeReply(event: NostrEvent, replyTarget: String, replyTargetHint: String?): Boolean {
        if (safetyPrefs?.spamFilterEnabled?.value == true &&
            contactRepo?.isFollowing(event.pubkey) != true &&
            safetyPrefs?.isSpamSafelisted(event.pubkey) != true
        ) {
            // Score was computed off-lock in warmSpamScore; only consult the cache here
            val noteCount = eventRepo?.getCachedEventsByAuthor(event.pubkey, 1, 10)?.size ?: 0
            val cached = spamAuthorCache?.get(event.pubkey, noteCount)
            if (cached != null && cached >= 0.7f) return false
        }
        val key = "reply:${event.id}"
        val hints = listOfNotNull(replyTargetHint)
        groupMap[key] = NotificationGroup.ReplyNotification(
            groupId = key,
            senderPubkey = event.pubkey,
            replyEventId = event.id,
            referencedEventId = replyTarget,
            referencedEventHints = hints,
            latestTimestamp = event.created_at
        )

        val groupChatId = event.tags.firstOrNull { it.size >= 2 && it[0] == "h" }?.get(1)
        val flatReplyId = "reply:${event.id}"
        if (flatItemIds.add(flatReplyId)) {
            flatItems.add(FlatNotificationItem(
                id = flatReplyId,
                type = NotificationType.REPLY,
                actorPubkey = event.pubkey,
                referencedEventId = replyTarget,
                timestamp = event.created_at,
                replyEventId = event.id,
                isPrivateReply = eventRepo?.isPrivate(event.id) == true,
                groupChatId = groupChatId
            ))
        }

        return true
    }

    private fun mergeQuote(event: NostrEvent, quotedEventId: String): Boolean {
        val key = "quote:${event.id}"
        val qTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "q" && it[1] == quotedEventId }
        val hint = qTag?.getOrNull(2)?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }
        groupMap[key] = NotificationGroup.QuoteNotification(
            groupId = key,
            senderPubkey = event.pubkey,
            quoteEventId = event.id,
            relayHints = listOfNotNull(hint),
            latestTimestamp = event.created_at
        )

        val flatQuoteId = "quote:${event.id}"
        if (flatItemIds.add(flatQuoteId)) {
            flatItems.add(FlatNotificationItem(
                id = flatQuoteId,
                type = NotificationType.QUOTE,
                actorPubkey = event.pubkey,
                referencedEventId = quotedEventId,
                timestamp = event.created_at,
                quoteEventId = event.id
            ))
        }

        return true
    }

    private fun mergeMention(event: NostrEvent): Boolean {
        val key = "mention:${event.id}"
        groupMap[key] = NotificationGroup.MentionNotification(
            groupId = key,
            senderPubkey = event.pubkey,
            eventId = event.id,
            latestTimestamp = event.created_at
        )

        val flatMentionId = "mention:${event.id}"
        if (flatItemIds.add(flatMentionId)) {
            flatItems.add(FlatNotificationItem(
                id = flatMentionId,
                type = NotificationType.MENTION,
                actorPubkey = event.pubkey,
                referencedEventId = event.id,
                timestamp = event.created_at
            ))
        }

        return true
    }

    private fun mergeRepost(event: NostrEvent): Boolean {
        val eTag = event.tags.lastOrNull { it.size >= 2 && it[0] == "e" } ?: return false
        val repostedId = eTag[1]
        val eTagHint = eTag.getOrNull(2)?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }
        val key = "reactions:$repostedId"
        val emoji = NotificationGroup.REPOST_EMOJI
        val existing = groupMap[key] as? NotificationGroup.ReactionGroup

        if (existing != null) {
            val currentPubkeys = existing.reactions[emoji] ?: emptyList()
            if (event.pubkey in currentPubkeys) return false
            val updatedReactions = existing.reactions.toMutableMap()
            updatedReactions[emoji] = currentPubkeys + event.pubkey
            val updatedTimestamps = existing.reactionTimestamps.toMutableMap()
            updatedTimestamps[event.pubkey] = event.created_at
            groupMap[key] = existing.copy(
                reactions = updatedReactions,
                reactionTimestamps = updatedTimestamps,
                latestTimestamp = maxOf(existing.latestTimestamp, event.created_at)
            )
        } else {
            groupMap[key] = NotificationGroup.ReactionGroup(
                groupId = key,
                referencedEventId = repostedId,
                reactions = mapOf(emoji to listOf(event.pubkey)),
                reactionTimestamps = mapOf(event.pubkey to event.created_at),
                relayHints = listOfNotNull(eTagHint),
                latestTimestamp = event.created_at
            )
        }

        val flatRepostId = "repost:${repostedId}:${event.pubkey}"
        if (flatItemIds.add(flatRepostId)) {
            flatItems.add(FlatNotificationItem(
                id = flatRepostId,
                type = NotificationType.REPOST,
                actorPubkey = event.pubkey,
                referencedEventId = repostedId,
                timestamp = event.created_at
            ))
        }

        return true
    }

    private fun mergeVote(event: NostrEvent): Boolean {
        val pollEventId = Nip88.getPollEventId(event) ?: return false
        val optionIds = Nip88.getResponseOptionIds(event)
        if (optionIds.isEmpty()) return false

        val flatVoteId = "vote:${event.id}"
        if (flatItemIds.add(flatVoteId)) {
            flatItems.add(FlatNotificationItem(
                id = flatVoteId,
                type = NotificationType.VOTE,
                actorPubkey = event.pubkey,
                referencedEventId = pollEventId,
                timestamp = event.created_at,
                voteOptionIds = optionIds
            ))
        }

        return true
    }

    /** Returns all event IDs that are rendered as PostCards in the notifications UI. */
    fun getAllPostCardEventIds(): List<String> = synchronized(lock) {
        groupMap.values.map { group ->
            when (group) {
                is NotificationGroup.ReactionGroup -> group.referencedEventId
                is NotificationGroup.ReplyNotification -> group.replyEventId
                is NotificationGroup.QuoteNotification -> group.quoteEventId
                is NotificationGroup.MentionNotification -> group.eventId
            }
        }.distinct()
    }

    fun purgeThread(rootEventId: String) = synchronized(lock) {
        val toRemove = mutableListOf<String>()
        for ((key, group) in groupMap) {
            val root = when (group) {
                is NotificationGroup.ReactionGroup -> {
                    val referenced = eventRepo?.getEvent(group.referencedEventId)
                    if (referenced != null) Nip10.getRootId(referenced) ?: referenced.id
                    else group.referencedEventId
                }
                is NotificationGroup.ReplyNotification -> {
                    val replyEvent = eventRepo?.getEvent(group.replyEventId)
                    if (replyEvent != null) Nip10.getRootId(replyEvent) ?: Nip10.getReplyTarget(replyEvent) ?: replyEvent.id
                    else group.referencedEventId ?: group.replyEventId
                }
                is NotificationGroup.QuoteNotification -> {
                    val quoteEvent = eventRepo?.getEvent(group.quoteEventId)
                    if (quoteEvent != null) Nip10.getRootId(quoteEvent) ?: quoteEvent.id else null
                }
                is NotificationGroup.MentionNotification -> {
                    val mentionEvent = eventRepo?.getEvent(group.eventId)
                    if (mentionEvent != null) Nip10.getRootId(mentionEvent) ?: mentionEvent.id else null
                }
            }
            if (root == rootEventId) toRemove.add(key)
        }
        if (toRemove.isNotEmpty()) {
            toRemove.forEach { groupMap.remove(it) }
            flatItems.removeAll { item ->
                val ref = eventRepo?.getEvent(item.referencedEventId)
                val itemRoot = if (ref != null) Nip10.getRootId(ref) ?: ref.id else item.referencedEventId
                if (itemRoot == rootEventId) { flatItemIds.remove(item.id); true } else false
            }
            scheduleRebuildSortedList()
        }
    }

    private fun resolveThreadRoot(event: NostrEvent): String? {
        return when (event.kind) {
            1 -> Nip10.getRootId(event) ?: Nip10.getReplyTarget(event)
            // NIP-22 replies-to-comments reference the thread root only via
            // uppercase E scope (lowercase e names the parent comment).
            Nip22.KIND_COMMENT -> Nip22.getRootScopeId(event)
                ?: Nip10.getRootId(event) ?: Nip10.getReplyTarget(event)
            7 -> {
                val refId = event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
                    ?: return null
                val refEvent = eventRepo?.getEvent(refId)
                if (refEvent != null) Nip10.getRootId(refEvent) ?: refId else refId
            }
            6 -> {
                val refId = event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
                    ?: return null
                val refEvent = eventRepo?.getEvent(refId)
                if (refEvent != null) Nip10.getRootId(refEvent) ?: refId else refId
            }
            9735 -> {
                val refId = Nip57.getZappedEventId(event) ?: return null
                val refEvent = eventRepo?.getEvent(refId)
                if (refEvent != null) Nip10.getRootId(refEvent) ?: refId else refId
            }
            else -> null
        }
    }

    fun getSeenEventsSize(): Int = seenEvents.size()

    companion object {
        private const val KEY_LAST_READ = "last_read_timestamp"
        private const val KEY_LATEST_NOTIF_TS = "latest_notif_ts"
        private const val RECENT_WINDOW_SECONDS = 600L // 10 minutes
        private const val SUMMARY_WINDOW_SECONDS = 86400L // 24 hours
    }
}

/**
 * Pure, off-lock pre-validation for an incoming `kind:9322` Scruple Tip notification per NIP-XX
 * Appendix B & Appendix E: strictly decodes `scashA...`, verifies federation match and P2PK locks,
 * and verifies `salt` attribution (`scruple-ecash-context-v1`) when a `salt` tag is present.
 */
internal fun prevalidateScrupleTipEvent(
    event: NostrEvent,
    myPubkey: String,
    tokenInspector: (String) -> TokenInfo?,
    contextVerifier: (String, String, String) -> Boolean,
    blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
): Pair<NipScrupleTips.ScrupleTip, TokenInfo>? {
    val tip = NipScrupleTips.parse(event) ?: return null
    if (tip.recipientPubkey != myPubkey.lowercase()) return null
    val info = tokenInspector(tip.token) ?: return null
    if (info.federationId.lowercase() != tip.fedId || info.notes.isEmpty()) return null
    if (info.notes.any { it.lock !is TokenLockInfo.P2pk }) return null
    if (tip.salt != null && !NipScrupleTips.verifyTipAttribution(tip, contextVerifier, blake3Fn)) {
        return null
    }
    return tip to info
}

/**
 * Merges a pre-validated `kind:9322` Scruple Tip into notification state using the decoded
 * `scashA...` note amounts (ignoring the optional/informational `amount` tag per NIP-XX Appendix B
 * & Appendix E step 7), validating recipient `kind:10022` (or legacy `kind:0`) keys & mints,
 * excluding refundable `locktime > 0` notes, and deduplicating by commitment `cm` (superseding
 * prior unattributed copies when a `salt`-attributed tip arrives for the same `cm`).
 */
internal fun mergeValidatedScrupleTipLocked(
    event: NostrEvent,
    tip: NipScrupleTips.ScrupleTip,
    info: TokenInfo,
    recipientConfig: NipScrupleTips.ScrupleTipConfig?,
    recipientProfile: ProfileData?,
    countedNotesByCm: MutableMap<String, NipScrupleTips.CountedNoteRecord>,
    groupMap: MutableMap<String, NotificationGroup>,
    zapEventIdsByGroup: MutableMap<String, MutableSet<String>>,
    flatItems: MutableList<FlatNotificationItem>,
    flatItemIds: MutableSet<String>,
    contextVerifier: (String, String, String) -> Boolean = ScrupleToken::verifyContext,
    blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
): Boolean {
    val result = NipScrupleTips.collectVerifiedTip(
        tip = tip,
        info = info,
        recipientConfig = recipientConfig,
        recipientProfile = recipientProfile,
        countedNotesByCm = countedNotesByCm,
        contextVerifier = contextVerifier,
        blake3Fn = blake3Fn
    )
    val grains = result.displayGrains
    if (grains <= 0L) return false

    if (result.supersededEventIds.isNotEmpty()) {
        removeSupersededScrupleTipsLocked(
            supersededEventIds = result.supersededEventIds,
            groupMap = groupMap,
            zapEventIdsByGroup = zapEventIdsByGroup,
            flatItems = flatItems,
            flatItemIds = flatItemIds
        )
    }

    val targetId = tip.targetEventId
    val emoji = NotificationGroup.ZAP_EMOJI

    if (targetId != null) {
        val key = "reactions:$targetId"
        val zapEventIds = zapEventIdsByGroup.getOrPut(key) { mutableSetOf() }
        if (!zapEventIds.add(event.id)) return false
        val entry = ZapEntry(
            pubkey = tip.senderPubkey,
            sats = 0L,
            message = tip.message,
            createdAt = event.created_at,
            receiptEventId = event.id
        )
        val existing = groupMap[key] as? NotificationGroup.ReactionGroup
        if (existing != null) {
            val currentPubkeys = existing.reactions[emoji] ?: emptyList()
            val updatedReactions = existing.reactions.toMutableMap()
            if (tip.senderPubkey !in currentPubkeys) {
                updatedReactions[emoji] = currentPubkeys + tip.senderPubkey
            }
            val updatedTimestamps = existing.reactionTimestamps.toMutableMap()
            updatedTimestamps[tip.senderPubkey] = event.created_at
            groupMap[key] = existing.copy(
                reactions = updatedReactions,
                reactionTimestamps = updatedTimestamps,
                zapEntries = existing.zapEntries + entry,
                latestTimestamp = maxOf(existing.latestTimestamp, event.created_at)
            )
        } else {
            groupMap[key] = NotificationGroup.ReactionGroup(
                groupId = key,
                referencedEventId = targetId,
                reactions = mapOf(emoji to listOf(tip.senderPubkey)),
                reactionTimestamps = mapOf(tip.senderPubkey to event.created_at),
                zapEntries = listOf(entry),
                latestTimestamp = event.created_at
            )
        }

        val flatId = "scrupletip:${event.id}"
        if (flatItemIds.add(flatId)) {
            flatItems.add(
                FlatNotificationItem(
                    id = flatId,
                    type = NotificationType.ZAP,
                    actorPubkey = tip.senderPubkey,
                    referencedEventId = targetId,
                    timestamp = event.created_at,
                    zapMessage = tip.message,
                    scrupleGrains = grains,
                    scrupleTipEventId = event.id,
                    scrupleToken = tip.token,
                    scrupleFedId = tip.fedId,
                    scrupleFedUrl = tip.fedUrl
                )
            )
        }
    } else {
        val flatId = "scrupleprofiletip:${event.id}"
        if (flatItemIds.add(flatId)) {
            flatItems.add(
                FlatNotificationItem(
                    id = flatId,
                    type = NotificationType.PROFILE_ZAP,
                    actorPubkey = tip.senderPubkey,
                    referencedEventId = tip.recipientPubkey,
                    timestamp = event.created_at,
                    zapMessage = tip.message,
                    scrupleGrains = grains,
                    scrupleTipEventId = event.id,
                    scrupleToken = tip.token,
                    scrupleFedId = tip.fedId,
                    scrupleFedUrl = tip.fedUrl
                )
            )
        }
    }
    return true
}

private fun removeSupersededScrupleTipsLocked(
    supersededEventIds: Set<String>,
    groupMap: MutableMap<String, NotificationGroup>,
    zapEventIdsByGroup: MutableMap<String, MutableSet<String>>,
    flatItems: MutableList<FlatNotificationItem>,
    flatItemIds: MutableSet<String>
) {
    flatItems.removeAll { item ->
        if (item.scrupleTipEventId != null && item.scrupleTipEventId in supersededEventIds) {
            flatItemIds.remove(item.id)
            true
        } else {
            false
        }
    }
    val groupsToRemove = mutableListOf<String>()
    val groupsToUpdate = mutableMapOf<String, NotificationGroup>()
    for ((groupKey, group) in groupMap) {
        if (group !is NotificationGroup.ReactionGroup) continue
        val removedZaps = group.zapEntries.filter { it.receiptEventId in supersededEventIds }
        if (removedZaps.isEmpty()) continue
        zapEventIdsByGroup[groupKey]?.removeAll(supersededEventIds)
        val remainingZaps = group.zapEntries.filterNot { it.receiptEventId in supersededEventIds }
        val removedSenders = removedZaps.map { it.pubkey }.toSet()
        val remainingZapSenders = remainingZaps.map { it.pubkey }.toSet()
        val sendersToPrune = removedSenders - remainingZapSenders
        val updatedReactions = if (sendersToPrune.isEmpty()) {
            group.reactions
        } else {
            val currentZappers = group.reactions[NotificationGroup.ZAP_EMOJI].orEmpty()
            val nextZappers = currentZappers.filterNot { it in sendersToPrune }
            val mutable = group.reactions.toMutableMap()
            if (nextZappers.isEmpty()) {
                mutable.remove(NotificationGroup.ZAP_EMOJI)
            } else {
                mutable[NotificationGroup.ZAP_EMOJI] = nextZappers
            }
            mutable
        }
        if (updatedReactions.isEmpty() && remainingZaps.isEmpty()) {
            groupsToRemove.add(groupKey)
        } else {
            val remainingReactors = updatedReactions.values.flatten().toSet()
            val updatedTimestamps = group.reactionTimestamps.filterKeys { it in remainingReactors }
            val updatedLatest = maxOf(
                updatedTimestamps.values.maxOrNull() ?: 0L,
                remainingZaps.maxOfOrNull { it.createdAt } ?: 0L
            )
            groupsToUpdate[groupKey] = group.copy(
                reactions = updatedReactions,
                reactionTimestamps = updatedTimestamps,
                zapEntries = remainingZaps,
                latestTimestamp = updatedLatest
            )
        }
    }
    groupsToRemove.forEach {
        groupMap.remove(it)
        zapEventIdsByGroup.remove(it)
    }
    groupsToUpdate.forEach { (k, v) -> groupMap[k] = v }
}
