package com.scroop.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Test

class DraftEmojiTest {

    @Test
    fun `a saved draft keeps the images for the emojis it uses`() {
        val collection = mapOf(
            "scroop" to "https://example.com/scroop.png",
            "unused" to "https://example.com/unused.png"
        )
        val content = "Just setting up my Scroop. :scroop:"
        val saved = Nip37.serializeDraftContent(
            pubkeyHex = "a".repeat(64),
            innerKind = 1,
            content = content,
            tags = Nip30.buildEmojiTagsForContent(content, collection)
        )
        val wrapper = NostrEvent(
            id = "b".repeat(64),
            pubkey = "a".repeat(64),
            created_at = 1L,
            kind = Nip37.KIND_DRAFT,
            tags = Nip37.buildDraftTags("draft-1", 1),
            content = "",
            sig = ""
        )

        val draft = Nip37.parseDraft(wrapper, saved)!!

        assertEquals(content, draft.content)
        assertEquals(mapOf("scroop" to "https://example.com/scroop.png"), Nip30.parseEmojiTags(draft.tags))
    }
}
