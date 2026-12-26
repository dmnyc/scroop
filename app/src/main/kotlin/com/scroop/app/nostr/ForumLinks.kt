package com.scroop.app.nostr

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

sealed interface ForumLinkTarget {
    val rawUrl: String

    data class TopicPost(
        val topicId: String,
        val targetPostId: String? = null,
        override val rawUrl: String
    ) : ForumLinkTarget

    data class Category(
        val slug: String,
        override val rawUrl: String
    ) : ForumLinkTarget

    data class Profile(
        val pubkeyHex: String,
        override val rawUrl: String
    ) : ForumLinkTarget

    data class Home(
        val latest: Boolean = false,
        override val rawUrl: String
    ) : ForumLinkTarget
}

/**
 * Parser and URL helpers for Scruple Talk forum links (`talk.scruple.money/t/...`,
 * `/c/...`, `/u/...`, `/forums`, `/latest`, and custom configured forum server hosts)
 * so Scroop navigates in-app instead of opening an external browser.
 */
object ForumLinks {
    private val HEX_64_RE = Regex("^[0-9a-f]{64}$", RegexOption.IGNORE_CASE)
    private val TOPIC_POST_RE = Regex("^/(?:t|topic)/([^/]+)/([^/]+)$")
    private val TOPIC_ONLY_RE = Regex("^/(?:t|topic)/([^/]+)$")
    private val CATEGORY_RE = Regex("^/(?:c|forum)/([^/]+)$")
    private val PROFILE_RE = Regex("^/(?:u|p|people)/([^/]+)$")

    fun isAllowedForumHost(
        hostname: String,
        configuredServerUrl: String? = null,
        relayUrl: String? = null
    ): Boolean {
        val host = hostname.trim().lowercase().trimEnd('.')
        if (host.isEmpty()) return false
        if (host == "talk.scruple.money") return true

        val serverHost = extractHost(configuredServerUrl)
        if (serverHost != null && host == serverHost) return true

        val relayHost = extractHost(relayUrl)
        if (relayHost != null) {
            if (host == relayHost) return true
            if (relayHost.startsWith("relay.") && host == relayHost.removePrefix("relay.")) {
                return true
            }
        }
        return false
    }

    fun parseUrl(
        rawUrl: String,
        configuredServerUrl: String? = null,
        relayUrl: String? = null
    ): ForumLinkTarget? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }

        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (!isAllowedForumHost(host, configuredServerUrl, relayUrl)) return null

        val rawPath = uri.rawPath.orEmpty().trimEnd('/').ifEmpty { "/" }
        val fragment = uri.rawFragment.orEmpty()

        // /t/<topicId>/<postId> or /topic/<topicId>/<postId>
        TOPIC_POST_RE.matchEntire(rawPath)?.let { m ->
            val topicId = resolveEventId(safeDecode(m.groupValues[1])) ?: return null
            val postId = resolveEventId(safeDecode(m.groupValues[2])) ?: return null
            val targetPostId = if (postId != topicId) postId else null
            return ForumLinkTarget.TopicPost(
                topicId = topicId,
                targetPostId = targetPostId,
                rawUrl = rawUrl
            )
        }

        // /t/<topicId>[#post-<postId> | #<postId>] or /topic/<topicId>
        TOPIC_ONLY_RE.matchEntire(rawPath)?.let { m ->
            val topicId = resolveEventId(safeDecode(m.groupValues[1])) ?: return null
            val fragPostId = parsePostHash(fragment)?.takeIf { it != topicId }
            return ForumLinkTarget.TopicPost(
                topicId = topicId,
                targetPostId = fragPostId,
                rawUrl = rawUrl
            )
        }

        // /c/<slug> or /forum/<slug>
        CATEGORY_RE.matchEntire(rawPath)?.let { m ->
            val slug = safeDecode(m.groupValues[1]).trim().lowercase()
            if (slug.isEmpty()) return null
            return ForumLinkTarget.Category(slug = slug, rawUrl = rawUrl)
        }

        // /u/<npub|hex>, /p/<npub|hex>, /people/<npub|hex>
        PROFILE_RE.matchEntire(rawPath)?.let { m ->
            val pubkey = resolvePubkey(safeDecode(m.groupValues[1])) ?: return null
            return ForumLinkTarget.Profile(pubkeyHex = pubkey, rawUrl = rawUrl)
        }

        // Forum home / latest (leave /media/*, /api/*, /trade, etc. untouched)
        if (rawPath == "/" || rawPath == "/forums") {
            return ForumLinkTarget.Home(latest = false, rawUrl = rawUrl)
        }
        if (rawPath == "/latest") {
            return ForumLinkTarget.Home(latest = true, rawUrl = rawUrl)
        }

        return null
    }

    fun isForumRelayHint(
        relayHints: List<String>,
        configuredServerUrl: String? = null,
        relayUrl: String? = null
    ): Boolean {
        val normalizedForumRelay = relayUrl?.let { Nip7D.normalizeRelayUrl(it) }
        return relayHints.any { hint ->
            val norm = Nip7D.normalizeRelayUrl(hint)
            if (normalizedForumRelay != null && norm == normalizedForumRelay) {
                true
            } else {
                val host = extractHost(hint) ?: return@any false
                isAllowedForumHost(host, configuredServerUrl, relayUrl)
            }
        }
    }

    fun buildTopicPostUrl(
        serverBaseUrl: String,
        topicId: String,
        postId: String? = null
    ): String {
        val base = serverBaseUrl.trim().trimEnd('/').ifEmpty { "https://talk.scruple.money" }
        val encodedTopic = URLEncoder.encode(topicId, "UTF-8")
        return if (postId.isNullOrBlank() || postId == topicId) {
            "$base/t/$encodedTopic"
        } else {
            "$base/t/$encodedTopic/${URLEncoder.encode(postId, "UTF-8")}"
        }
    }

    /**
     * Converts Markdown-ish forum post text into a concise plain-text excerpt
     * suitable for preview cards.
     */
    fun summarizeExcerpt(content: String, maxLen: Int = 180): String {
        val cleaned = content
            .replace(Regex("```[\\s\\S]*?```"), " [code] ")
            .replace(Regex("!\\[([^\\]]*)\\]\\([^)]+\\)")) { m ->
                val alt = m.groupValues[1].trim()
                if (alt.isNotEmpty()) "[$alt]" else "[image]"
            }
            .replace(Regex("\\[([^\\]]+)\\]\\([^)]+\\)"), "$1")
            .replace(Regex("^#{1,6}\\s+", RegexOption.MULTILINE), "")
            .replace(Regex("^>\\s?", RegexOption.MULTILINE), "")
            .replace(Regex("(\\*\\*|~~|\\*|`)"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (cleaned.length <= maxLen) cleaned else "${cleaned.take(maxLen - 1).trimEnd()}…"
    }

    internal fun parsePostHash(rawHash: String): String? {
        val hash = rawHash.removePrefix("#").trim()
        if (hash.isEmpty()) return null
        if (hash.startsWith("post-")) {
            val rest = safeDecode(hash.removePrefix("post-")).trim()
            return resolveEventId(rest)
        }
        return resolveEventId(safeDecode(hash).trim())
    }

    private fun resolveEventId(raw: String): String? {
        val trimmed = raw.trim()
        if (HEX_64_RE.matches(trimmed)) return trimmed.lowercase()
        val decoded = Nip19.decodeNostrUri(if (trimmed.startsWith("nostr:", ignoreCase = true)) trimmed else "nostr:$trimmed")
        return (decoded as? NostrUriData.NoteRef)?.eventId?.lowercase()
    }

    private fun resolvePubkey(raw: String): String? {
        val trimmed = raw.trim()
        if (HEX_64_RE.matches(trimmed)) return trimmed.lowercase()
        val decoded = Nip19.decodeNostrUri(if (trimmed.startsWith("nostr:", ignoreCase = true)) trimmed else "nostr:$trimmed")
        return (decoded as? NostrUriData.ProfileRef)?.pubkey?.lowercase()
    }

    private fun extractHost(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        return runCatching {
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            URI(withScheme).host?.lowercase()?.trimEnd('.')
        }.getOrNull()
    }

    private fun safeDecode(segment: String): String =
        runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)
}
