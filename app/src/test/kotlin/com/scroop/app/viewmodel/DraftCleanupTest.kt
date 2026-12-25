package com.scroop.app.viewmodel

import com.scroop.app.nostr.Nip37
import com.scroop.app.nostr.NostrEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftCleanupTest {

    private fun draftEvent(content: String) = NostrEvent(
        id = "b".repeat(64),
        pubkey = "a".repeat(64),
        created_at = 1L,
        kind = Nip37.KIND_DRAFT,
        tags = Nip37.buildDraftTags("draft-1", 1),
        content = content,
        sig = ""
    )

    @Test
    fun `blank content means the draft was deleted`() {
        assertTrue(Nip37.isDeleted(draftEvent("")))
        assertFalse(Nip37.isDeleted(draftEvent("encrypted")))
    }

    @Test
    fun `an old copy from a slow relay is ignored`() {
        val versions = DraftVersions()
        assertTrue(versions.accept("a", 10))
        assertTrue(versions.accept("a", 20))
        assertFalse(versions.accept("a", 10))
        assertTrue(versions.accept("a", 20))
        assertTrue(versions.accept("b", 5))
    }
}
