package com.scroop.app.nostr

enum class NotificationType { REACTION, ZAP, REPOST, REPLY, QUOTE, MENTION, VOTE, DM, DM_REACTION, DM_ZAP, PROFILE_ZAP }

data class FlatNotificationItem(
    val id: String,
    val type: NotificationType,
    val actorPubkey: String,
    val referencedEventId: String,
    val timestamp: Long,
    val emoji: String? = null,
    val emojiUrl: String? = null,
    val zapSats: Long = 0,
    val zapMessage: String = "",
    val isPrivateZap: Boolean = false,
    val isPrivateReply: Boolean = false,
    val isPrivateReaction: Boolean = false,
    val replyEventId: String? = null,
    val quoteEventId: String? = null,
    val voteOptionIds: List<String> = emptyList(),
    val dmContent: String? = null,
    val dmPeerPubkey: String? = null,
    val dmRumorId: String? = null,
    /** NIP-29 group ID (from h-tag) — when set, clicking navigates to the group room. */
    val groupChatId: String? = null,
    /** Scruple Talk forum topic ID (`kind:11`) — when set, clicking navigates to the forum thread. */
    val forumTopicId: String? = null,
    /** Scruple Talk forum post ID (`kind:11` or `kind:1111`) for scrolling to a specific reply. */
    val forumPostId: String? = null,
    /** Cached topic title for Scruple Talk forum notifications. */
    val forumTopicTitle: String? = null,
    /** Cached post body for Scruple Talk forum notifications (private NIP-70 events aren't on public relays). */
    val forumPostContent: String? = null,
    /** Zap poll option index — when set, this zap was a vote on a kind 6969 zap poll. */
    val zapPollOptionIndex: Int? = null,
    /**
     * Scruple eCash tip (`kind:9322`) metadata. When [isScrupleTip] is true, the notification
     * represents an eCash zap denominated in grains rather than Lightning sats, and carries
     * the `scashA...` token so the user can redeem it to their wallet directly from the row.
     */
    val scrupleGrains: Long = 0,
    val scrupleTipEventId: String? = null,
    val scrupleToken: String? = null,
    val scrupleFedId: String? = null,
    val scrupleFedUrl: String? = null,
    /**
     * Additional zaps from the same actor against the same referenced event,
     * folded into this row by NotificationsViewModel so a spammer can't push
     * everything else off-screen. Always empty on freshly ingested items
     * inside the repository — populated only at the view-model filter step.
     */
    val mergedZaps: List<FlatNotificationItem> = emptyList(),
) {
    /** True when this notification is a Scruple eCash tip (`kind:9322`). */
    val isScrupleTip: Boolean
        get() = scrupleTipEventId != null || scrupleToken != null || scrupleGrains > 0

    /**
     * Total sats across the primary zap and every merged duplicate. Used by
     * the row + bolt-icon label so the displayed amount reflects the full
     * contribution from this actor on this note.
     */
    val totalZapSats: Long
        get() = zapSats + mergedZaps.sumOf { it.zapSats }
}

data class NotificationSummary(
    val replyCount: Int = 0,
    val reactionCount: Int = 0,
    val zapCount: Int = 0,
    val zapSats: Long = 0,
    val repostCount: Int = 0,
    val mentionCount: Int = 0,
    val quoteCount: Int = 0,
    val dmCount: Int = 0
)

data class ZapEntry(
    val pubkey: String,
    val sats: Long,
    val message: String,
    val createdAt: Long,
    val receiptEventId: String? = null,
    val isPrivate: Boolean = false
)

sealed class NotificationGroup {
    abstract val groupId: String
    abstract val latestTimestamp: Long

    companion object {
        /** Sentinel key used in ReactionGroup.reactions to represent reposts. */
        const val REPOST_EMOJI = "__repost__"
        /** Sentinel key used in ReactionGroup.reactions to represent zaps. */
        const val ZAP_EMOJI = "__zap__"
    }

    data class ReactionGroup(
        override val groupId: String,
        val referencedEventId: String,
        val reactions: Map<String, List<String>>, // emoji -> list of pubkeys
        val reactionTimestamps: Map<String, Long> = emptyMap(), // pubkey -> created_at
        val emojiUrls: Map<String, String> = emptyMap(), // ":shortcode:" -> url for custom emojis
        val zapEntries: List<ZapEntry> = emptyList(),
        val relayHints: List<String> = emptyList(), // relay hints for referencedEventId
        override val latestTimestamp: Long
    ) : NotificationGroup()

    data class ReplyNotification(
        override val groupId: String,
        val senderPubkey: String,
        val replyEventId: String,
        val referencedEventId: String?,
        val referencedEventHints: List<String> = emptyList(), // relay hints for referencedEventId
        override val latestTimestamp: Long
    ) : NotificationGroup()

    data class QuoteNotification(
        override val groupId: String,
        val senderPubkey: String,
        val quoteEventId: String,
        val relayHints: List<String> = emptyList(), // relay hints for quoteEventId
        override val latestTimestamp: Long
    ) : NotificationGroup()

    data class MentionNotification(
        override val groupId: String,
        val senderPubkey: String,
        val eventId: String,
        val relayHints: List<String> = emptyList(), // relay hints for eventId
        override val latestTimestamp: Long
    ) : NotificationGroup()

}
