package com.scroop.app.viewmodel

import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.NostrUriData
import com.scroop.app.relay.RelayConfig

/**
 * Something a search query points at directly, rather than text to send to a
 * NIP-50 relay: a pasted NIP-19 entity, a hex id, or a NIP-05 address.
 */
sealed class DirectTarget {
    data class Entity(val data: NostrUriData) : DirectTarget()
    /** 64-char hex: could be an event id or a pubkey, so both are looked up. */
    data class Hex(val hex: String) : DirectTarget()
    data class Nip05Address(val identifier: String) : DirectTarget()
}

object SearchQueryParser {
    private val BECH32_ENTITY = Regex(
        "(npub1|nprofile1|note1|nevent1|naddr1)[02-9ac-hj-np-z]+",
        RegexOption.IGNORE_CASE
    )
    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
    private val NIP05 = Regex("^[A-Za-z0-9._+-]*@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}$")

    /**
     * Returns the target a query refers to, or null for plain text search.
     * Accepts bare entities, `nostr:` URIs, and web links that embed an entity
     * (njump.me, primal.net/e/..., etc).
     */
    fun parse(query: String): DirectTarget? {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null

        BECH32_ENTITY.findAll(trimmed)
            .firstNotNullOfOrNull { Nip19.decodeNostrUri("nostr:${it.value.lowercase()}") }
            ?.let { return DirectTarget.Entity(it) }
        val bare = if (trimmed.startsWith("nostr:", ignoreCase = true)) trimmed.substring(6) else trimmed
        if (HEX_64.matches(bare)) return DirectTarget.Hex(bare.lowercase())
        if (NIP05.matches(bare)) return DirectTarget.Nip05Address(bare.lowercase())
        return null
    }
}

/**
 * The relay [hints] of a pasted reference that are safe to connect to, at most [max]. Whoever made
 * the reference chose them, so they must not reach this phone's own network or skip encryption.
 */
internal fun safeRelayHints(hints: List<String>, max: Int): List<String> = hints
    .map { it.trim().trimEnd('/') }
    .filter { RelayConfig.isValidUrl(it) }
    .distinct()
    .take(max)
