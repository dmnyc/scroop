package com.scroop.app.nostr

data class CustomEmoji(val shortcode: String, val url: String)

data class EmojiSet(
    val pubkey: String,
    val dTag: String,
    val title: String,
    val emojis: List<CustomEmoji>,
    val createdAt: Long
) {
    val reference: String get() = Nip30.buildSetReference(pubkey, dTag)
}

data class UserEmojiList(
    val emojis: List<CustomEmoji>,
    val setReferences: List<String>,
    val createdAt: Long
)

object Nip30 {
    const val KIND_EMOJI_SET = 30030
    const val KIND_USER_EMOJI_LIST = 10030
    val shortcodeRegex = Regex(""":([a-zA-Z0-9_-]+):""")

    fun parseEmojiTags(event: NostrEvent): Map<String, String> = parseEmojiTags(event.tags)

    fun parseEmojiTags(tags: List<List<String>>): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (tag in tags) {
            if (tag.size >= 3 && tag[0] == "emoji") {
                map[tag[1]] = tag[2]
            }
        }
        return map
    }

    fun parseEmojiSet(event: NostrEvent): EmojiSet? {
        if (event.kind != KIND_EMOJI_SET) return null
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return null
        // Many published packs use "name" instead of "title".
        val title = listOf("title", "name").firstNotNullOfOrNull { key ->
            event.tags.firstOrNull { it.size >= 2 && it[0] == key && it[1].isNotBlank() }?.get(1)
        } ?: dTag
        val emojis = mutableListOf<CustomEmoji>()
        for (tag in event.tags) {
            if (tag.size >= 3 && tag[0] == "emoji") {
                emojis.add(CustomEmoji(tag[1], tag[2]))
            }
        }
        return EmojiSet(
            pubkey = event.pubkey,
            dTag = dTag,
            title = title,
            emojis = emojis,
            createdAt = event.created_at
        )
    }

    fun parseUserEmojiList(event: NostrEvent): UserEmojiList {
        val emojis = mutableListOf<CustomEmoji>()
        val setRefs = mutableListOf<String>()
        for (tag in event.tags) {
            if (tag.size < 2) continue
            when (tag[0]) {
                "emoji" -> if (tag.size >= 3) emojis.add(CustomEmoji(tag[1], tag[2]))
                "a" -> if (tag[1].startsWith("$KIND_EMOJI_SET:")) setRefs.add(tag[1])
            }
        }
        // A list edited elsewhere can link the same pack twice, with different relay hints.
        return UserEmojiList(emojis, setRefs.distinct(), event.created_at)
    }

    fun buildEmojiSetTags(dTag: String, title: String, emojis: List<CustomEmoji>): List<List<String>> {
        val tags = mutableListOf<List<String>>()
        tags.add(listOf("d", dTag))
        if (title != dTag) tags.add(listOf("title", title))
        for (emoji in emojis) {
            tags.add(listOf("emoji", emoji.shortcode, emoji.url))
        }
        return tags
    }

    fun buildUserEmojiListTags(emojis: List<CustomEmoji>, setRefs: List<String>): List<List<String>> {
        val tags = mutableListOf<List<String>>()
        for (emoji in emojis) {
            tags.add(listOf("emoji", emoji.shortcode, emoji.url))
        }
        for (ref in setRefs) {
            tags.add(listOf("a", ref))
        }
        return tags
    }

    fun buildEmojiTag(emoji: CustomEmoji): List<String> {
        return listOf("emoji", emoji.shortcode, emoji.url)
    }

    fun parseSetReference(ref: String): Triple<Int, String, String>? {
        val parts = ref.split(":", limit = 3) // d-tags may contain colons
        if (parts.size < 3) return null
        val kind = parts[0].toIntOrNull() ?: return null
        return Triple(kind, parts[1], parts[2])
    }

    fun buildSetReference(pubkey: String, dTag: String): String {
        return "$KIND_EMOJI_SET:$pubkey:$dTag"
    }

    /**
     * Apply the change from [before] to [after] onto [tags], the newest known kind 10030 tags.
     * Entries added elsewhere since [before] was loaded, and tags we don't understand, survive.
     */
    fun applyListEdit(tags: List<List<String>>, before: UserEmojiList?, after: UserEmojiList): List<List<String>> {
        val oldTags = before?.let { buildUserEmojiListTags(it.emojis, it.setReferences) }.orEmpty().toSet()
        val newTags = buildUserEmojiListTags(after.emojis, after.setReferences)
        val removed = oldTags - newTags.toSet()
        // Compare only the parts we model: tags can carry extra elements such as relay hints.
        fun key(tag: List<String>) = tag.take(if (tag.firstOrNull() == "emoji") 3 else 2)
        val kept = tags.filter { key(it) !in removed }
        val present = kept.map(::key).toSet()
        return kept + newTags.filter { it !in oldTags && it !in present }.distinct()
    }

    /**
     * Remove [shortcodes] from a user's list. A pack can't be referenced minus some emojis, so only
     * packs containing a removed emoji are replaced by their remaining emojis; the rest stay linked.
     * [sets] is keyed by set reference.
     */
    fun removeFromList(list: UserEmojiList, sets: Map<String, EmojiSet>, shortcodes: Set<String>): UserEmojiList {
        val (unpacked, kept) = list.setReferences.partition { ref ->
            sets[ref]?.emojis.orEmpty().any { it.shortcode in shortcodes }
        }
        val emojis = (list.emojis + unpacked.flatMap { sets[it]?.emojis.orEmpty() })
            .filter { it.shortcode !in shortcodes }
            .distinctBy { it.shortcode }
        return list.copy(emojis = emojis, setReferences = kept)
    }

    /** Only the emojis that are safe to load and possible to insert. */
    fun usableEmojis(emojis: List<CustomEmoji>): List<CustomEmoji> = emojis
        .filter { shortcodeRegex.matches(":${it.shortcode}:") && it.url.startsWith("https://") }
        .distinctBy { it.shortcode }

    /**
     * Someone else's pack, with only its [usableEmojis]. A deleted pack has none left, and is still
     * returned so that it replaces the version from before it was deleted.
     */
    fun parseUntrustedPack(event: NostrEvent): EmojiSet? {
        val set = parseEmojiSet(event) ?: return null
        val deleted = event.tags.any { it.firstOrNull() == "deleted" }
        return set.copy(emojis = if (deleted) emptyList() else usableEmojis(set.emojis))
    }

    /** A pack worth browsing, or null if it has nothing usable in it. */
    fun parseBrowsablePack(event: NostrEvent): EmojiSet? =
        parseUntrustedPack(event)?.takeIf { it.emojis.isNotEmpty() }

    private val naddrRegex = Regex("naddr1[02-9ac-hj-np-z]+")

    /** Find an emoji pack address in pasted text: a bare naddr, a nostr: URI, or a web link. */
    fun parsePackLink(text: String): NostrUriData.AddressRef? {
        val naddr = naddrRegex.find(text.lowercase())?.value ?: return null
        val ref = Nip19.decodeNostrUri(naddr) as? NostrUriData.AddressRef ?: return null
        return ref.takeIf { it.kind == KIND_EMOJI_SET && it.author != null }
    }

    /** Extract emoji tags for all :shortcode: references found in content. */
    fun buildEmojiTagsForContent(content: String, resolvedEmojis: Map<String, String>): List<List<String>> {
        if (resolvedEmojis.isEmpty()) return emptyList()
        val tags = mutableListOf<List<String>>()
        val seen = mutableSetOf<String>()
        for (match in shortcodeRegex.findAll(content)) {
            val shortcode = match.groupValues[1]
            if (shortcode in seen) continue
            val url = resolvedEmojis[shortcode] ?: continue
            tags.add(listOf("emoji", shortcode, url))
            seen.add(shortcode)
        }
        return tags
    }
}
