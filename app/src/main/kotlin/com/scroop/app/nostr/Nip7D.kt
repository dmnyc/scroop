package com.scroop.app.nostr

import androidx.compose.runtime.Immutable
import java.net.URI

/**
 * NIP-7D forum topics (`kind: 11`), NIP-22 replies (`kind: 1111`), NIP-25 emoji
 * reactions (`kind: 7`), NIP-09 deletions (`kind: 5`), and mandatory NIP-70
 * protected event tags (`["-"]`) for Scruple Talk (`talk.scruple.money`).
 */
object Nip7D {
    const val KIND_FORUM_TOPIC = 11
    const val KIND_FORUM_REPLY = 1111
    const val KIND_REACTION = 7
    const val KIND_DELETION = 5
    const val KIND_AUTH = 22242

    val PROTECTED_TAG: List<String> = listOf("-")

    @Immutable
    data class ForumCategory(
        val slug: String,
        val name: String,
        val description: String,
        val order: Int
    )

    @Immutable
    data class ForumTopic(
        val id: String,
        val pubkey: String,
        val createdAt: Long,
        val title: String,
        val categorySlug: String,
        val content: String,
        val event: NostrEvent
    )

    @Immutable
    data class ForumReply(
        val id: String,
        val pubkey: String,
        val createdAt: Long,
        val topicId: String,
        val topicAuthorPubkey: String?,
        val parentId: String,
        val parentKind: Int,
        val parentAuthorPubkey: String?,
        val categorySlug: String?,
        val content: String,
        val event: NostrEvent
    )

    @Immutable
    data class ForumReaction(
        val id: String,
        val pubkey: String,
        val createdAt: Long,
        val targetId: String,
        val topicId: String?,
        val emoji: String,
        val event: NostrEvent
    )

    val DEFAULT_CATEGORIES: List<ForumCategory> = listOf(
        ForumCategory(
            slug = "general-discussion",
            name = "General Discussion",
            description = "Announcements, introductions, monetary discussion, and general Scruple conversation.",
            order = 1
        ),
        ForumCategory(
            slug = "technical-talk",
            name = "Technical Talk",
            description = "Protocol engineering, cryptography, full nodes, wallets, and Nostr integration.",
            order = 2
        ),
        ForumCategory(
            slug = "mining",
            name = "Mining",
            description = "RandomX proof-of-work, LWMA difficulty, hardware benchmarks, and solo or pool operations.",
            order = 3
        ),
        ForumCategory(
            slug = "mining-pools",
            name = "Mining Pools",
            description = "Pool operators, pool software, payouts, hashrate coordination, and mining pool discussion.",
            order = 4
        ),
        ForumCategory(
            slug = "p2p-trading",
            name = "P2P Trading",
            description = "Peer-to-peer offers, atomic swaps, liquidity coordination, and settlement practices.",
            order = 5
        ),
        ForumCategory(
            slug = "project-showcase",
            name = "Project Showcase",
            description = "Community tools, explorers, merchants, libraries, and software built on Scruple.",
            order = 6
        ),
        ForumCategory(
            slug = "off-topic",
            name = "Off Topic",
            description = "Everything else worth discussing among Scruple holders.",
            order = 7
        )
    )

    /**
     * Normalize a WebSocket relay URL for strict NIP-42 `relay` tag matching:
     * lowercases scheme & host, strips default ports (80/443), and strips trailing slashes.
     */
    fun normalizeRelayUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return trimmed
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return trimmed
            if (scheme != "ws" && scheme != "wss") return trimmed
            val host = uri.host?.lowercase() ?: return trimmed
            val port = uri.port
            val effectivePort = when {
                port < 0 -> ""
                scheme == "ws" && port == 80 -> ""
                scheme == "wss" && port == 443 -> ""
                else -> ":$port"
            }
            val path = (uri.rawPath ?: "").trimEnd('/')
            "$scheme://$host$effectivePort$path"
        } catch (_: Exception) {
            trimmed.trimEnd('/')
        }
    }

    fun hasProtectedTag(tags: List<List<String>>): Boolean =
        tags.any { it.size == 1 && it[0] == "-" }

    fun ensureProtectedTag(tags: List<List<String>>): List<List<String>> =
        if (hasProtectedTag(tags)) tags else listOf(PROTECTED_TAG) + tags

    fun buildAuthTags(relayUrl: String, challenge: String): List<List<String>> = listOf(
        listOf("relay", normalizeRelayUrl(relayUrl)),
        listOf("challenge", challenge)
    )

    fun buildTopicTags(
        title: String,
        categorySlug: String,
        extraTags: List<List<String>> = emptyList()
    ): List<List<String>> {
        val tags = mutableListOf(
            PROTECTED_TAG,
            listOf("title", title.trim()),
            listOf("t", categorySlug.trim().lowercase()),
            listOf("client", "scroop")
        )
        for (tag in extraTags) {
            if (!(tag.size == 1 && tag[0] == "-")) tags.add(tag)
        }
        return tags
    }

    fun buildReplyTags(
        topicId: String,
        topicAuthorPubkey: String,
        parentId: String,
        parentAuthorPubkey: String,
        parentKind: Int,
        categorySlug: String,
        relayUrl: String,
        extraTags: List<List<String>> = emptyList()
    ): List<List<String>> {
        val normalizedRelay = normalizeRelayUrl(relayUrl)
        val tags = mutableListOf(
            PROTECTED_TAG,
            listOf("E", topicId, normalizedRelay, topicAuthorPubkey),
            listOf("K", KIND_FORUM_TOPIC.toString()),
            listOf("P", topicAuthorPubkey),
            listOf("e", parentId, normalizedRelay, parentAuthorPubkey),
            listOf("k", parentKind.toString()),
            listOf("p", parentAuthorPubkey),
            listOf("t", categorySlug.trim().lowercase()),
            listOf("client", "scroop")
        )
        for (tag in extraTags) {
            if (!(tag.size == 1 && tag[0] == "-")) tags.add(tag)
        }
        return tags
    }

    fun buildReactionTags(
        targetId: String,
        targetAuthorPubkey: String,
        targetKind: Int,
        topicId: String,
        relayUrl: String
    ): List<List<String>> {
        val normalizedRelay = normalizeRelayUrl(relayUrl)
        return listOf(
            PROTECTED_TAG,
            listOf("e", targetId, normalizedRelay),
            listOf("p", targetAuthorPubkey),
            listOf("k", targetKind.toString()),
            listOf("E", topicId, normalizedRelay)
        )
    }

    fun buildDeletionTags(targetIds: List<String>, targetKind: Int? = null): List<List<String>> {
        val tags = mutableListOf<List<String>>(PROTECTED_TAG)
        for (id in targetIds) {
            tags.add(listOf("e", id))
        }
        if (targetKind != null) {
            tags.add(listOf("k", targetKind.toString()))
        }
        return tags
    }

    private fun getTagValue(tags: List<List<String>>, name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name && it[1].isNotEmpty() }?.get(1)

    fun parseTopic(event: NostrEvent): ForumTopic? {
        if (event.kind != KIND_FORUM_TOPIC) return null
        val title = getTagValue(event.tags, "title") ?: "Untitled Topic"
        val categorySlug = (getTagValue(event.tags, "t") ?: "general-discussion").lowercase()
        return ForumTopic(
            id = event.id,
            pubkey = event.pubkey,
            createdAt = event.created_at,
            title = title,
            categorySlug = categorySlug,
            content = event.content,
            event = event
        )
    }

    fun parseReply(event: NostrEvent): ForumReply? {
        if (event.kind != KIND_FORUM_REPLY) return null
        val topicId = getTagValue(event.tags, "E") ?: getTagValue(event.tags, "e") ?: return null
        val parentId = getTagValue(event.tags, "e") ?: topicId
        val parentKind = getTagValue(event.tags, "k")?.toIntOrNull() ?: KIND_FORUM_TOPIC
        val topicAuthor = getTagValue(event.tags, "P")
        val parentAuthor = getTagValue(event.tags, "p") ?: topicAuthor
        val categorySlug = getTagValue(event.tags, "t")?.lowercase()
        return ForumReply(
            id = event.id,
            pubkey = event.pubkey,
            createdAt = event.created_at,
            topicId = topicId,
            topicAuthorPubkey = topicAuthor,
            parentId = parentId,
            parentKind = parentKind,
            parentAuthorPubkey = parentAuthor,
            categorySlug = categorySlug,
            content = event.content,
            event = event
        )
    }

    fun parseReaction(event: NostrEvent): ForumReaction? {
        if (event.kind != KIND_REACTION) return null
        val targetId = getTagValue(event.tags, "e") ?: return null
        val topicId = getTagValue(event.tags, "E")
        val rawEmoji = event.content.trim()
        val emoji = if (rawEmoji.isEmpty() || rawEmoji == "+") "👍" else rawEmoji
        return ForumReaction(
            id = event.id,
            pubkey = event.pubkey,
            createdAt = event.created_at,
            targetId = targetId,
            topicId = topicId,
            emoji = emoji,
            event = event
        )
    }

    fun parseDeletionTargetIds(event: NostrEvent): List<String> {
        if (event.kind != KIND_DELETION) return emptyList()
        return event.tags.mapNotNull { tag ->
            if (tag.size >= 2 && tag[0] == "e" && tag[1].isNotEmpty()) tag[1] else null
        }
    }
}
