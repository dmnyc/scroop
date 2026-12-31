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
        event.tags.firstOrNull { it.size >= 2 && it[0] == "E" }?.get(1)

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
     * Null when [parent] isn't a comment, or names no root. The reply is then a
     * kind 1 with [Nip10.buildReplyTags].
     */
    fun buildReplyTags(parent: NostrEvent, relayHint: String = ""): List<List<String>>? {
        if (!isComment(parent)) return null
        val rootScope = parent.tags
            .filter { it.size >= 2 && it[0] in ROOT_SCOPE_TAGS && it[1].isNotEmpty() }
            .distinctBy { it[0] }
        if (rootScope.none { it[0] == "E" || it[0] == "A" || it[0] == "I" }) return null
        return rootScope + listOf(
            listOf("e", parent.id, relayHint, parent.pubkey),
            listOf("k", KIND_COMMENT.toString()),
            listOf("p", parent.pubkey)
        )
    }

    private val ROOT_SCOPE_TAGS = setOf("E", "A", "I", "K", "P")
}
