package com.scroop.app.nostr

/**
 * NIP-22 comments (kind 1111).
 *
 * A comment is scoped to a root by uppercase `E`/`A`/`I` tags, with lowercase
 * tags naming the immediate parent. NIP-22 forbids answering a comment with a
 * kind 1, so a public reply to a comment is itself a comment; see [buildReplyTags].
 */
object Nip22 {
    const val KIND_COMMENT = 1111

    fun isComment(event: NostrEvent): Boolean = event.kind == KIND_COMMENT

    /**
     * Root scope of a comment: the uppercase `E` tag per NIP-22. Lowercase `e`
     * names only the immediate parent, so for a reply-to-a-comment this is the
     * only pointer to the thread root.
     */
    fun getRootScopeId(event: NostrEvent): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == "E" && it[1].isNotBlank() }?.get(1)

    /** Author of the root item (`P` tag), if present on a comment. */
    fun getRootAuthor(event: NostrEvent): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == "P" && it[1].isNotBlank() }?.get(1)

    /**
     * True if the event belongs to the thread rooted at [rootId], either as a
     * direct reply (lowercase `e`) or via NIP-22 root scope (uppercase `E`).
     */
    fun referencesRoot(event: NostrEvent, rootId: String): Boolean =
        event.tags.any { it.size >= 2 && (it[0] == "e" || it[0] == "E") && it[1] == rootId }

    /**
     * Tags for a comment answering [parent], itself a comment: the root scope
     * (`E`/`A`/`I`, `K`, `P`) copied from [parent] as it stands, and the lowercase
     * tags pointing at [parent].
     *
     * Null when [parent] isn't a comment, names no root, or has no usable root kind `K`.
     * The reply is then a kind 1 with [Nip10.buildReplyTags].
     */
    fun buildReplyTags(parent: NostrEvent, relayHint: String = ""): List<List<String>>? {
        if (!isComment(parent)) return null
        val rootScope = parent.tags
            .filter { it.size >= 2 && it[0] in ROOT_SCOPE_TAGS && it[1].isNotBlank() }
            .distinctBy { it[0] }
            .toMutableList()
        if (rootScope.none { it[0] == "E" || it[0] == "A" || it[0] == "I" }) return null
        if (rootScope.none { it[0] == "K" }) {
            val inferredK = inferRootKind(parent, rootScope) ?: return null
            rootScope.add(listOf("K", inferredK))
        }
        return rootScope + listOf(
            listOf("e", parent.id, relayHint, parent.pubkey),
            listOf("k", KIND_COMMENT.toString()),
            listOf("p", parent.pubkey)
        )
    }

    private fun inferRootKind(parent: NostrEvent, rootScope: List<List<String>>): String? {
        rootScope.firstOrNull { it[0] == "A" }?.get(1)?.substringBefore(':')
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?.let { return it }
        val isTopLevel = rootScope.any { tag ->
            val lower = tag[0].lowercase()
            lower in setOf("e", "a", "i") &&
                parent.tags.any { it.size >= 2 && it[0] == lower && it[1] == tag[1] }
        }
        if (isTopLevel) {
            parent.tags.firstOrNull { it.size >= 2 && it[0] == "k" && it[1].isNotBlank() }
                ?.get(1)
                ?.let { return it }
        }
        return null
    }

    private val ROOT_SCOPE_TAGS = setOf("E", "A", "I", "K", "P")
}
