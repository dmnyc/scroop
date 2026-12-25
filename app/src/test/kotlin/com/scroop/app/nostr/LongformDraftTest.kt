package com.scroop.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongformDraftTest {

    private fun wrapper(kind: Int) = NostrEvent(
        id = "b".repeat(64),
        pubkey = "a".repeat(64),
        created_at = 1L,
        kind = Nip37.KIND_DRAFT,
        tags = Nip37.buildDraftTags("draft-1", kind),
        content = "",
        sig = ""
    )

    private fun draft(kind: Int, tags: List<List<String>> = emptyList()) =
        Nip37.parseDraft(wrapper(kind), Nip37.serializeDraftContent("a".repeat(64), kind, "text", tags))!!

    @Test
    fun `notes open in the composer`() {
        assertTrue(draft(1).isEditable)
        assertFalse(draft(1).isArticle)
    }

    @Test
    fun `articles are labeled and never open in the note composer`() {
        val article = draft(30023, listOf(listOf("title", "Biscuits"), listOf("summary", "")))
        assertTrue(article.isArticle)
        assertFalse(article.isEditable)
        assertEquals("Biscuits", article.tagValue("title"))
        assertNull(article.tagValue("summary"))
    }

    @Test
    fun `other kinds are not editable either`() {
        assertFalse(draft(1111).isEditable)
    }

    @Test
    fun `a draft without its own kind uses the wrapper's`() {
        assertTrue(Nip37.parseDraft(wrapper(30023), """{"content":"text","tags":[]}""")!!.isArticle)
    }
}
