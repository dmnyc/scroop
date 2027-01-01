package com.scroop.app.ui.component

import com.scroop.app.nostr.NostrEvent
import com.scroop.app.repo.Gif
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerAttachmentsTest {
    private val a = ComposerMedia("https://x/a.png", "image/png", "4x3", "th", "bh", "A cat")
    private val b = ComposerMedia("https://x/b.mp4", "video/mp4", "3x4", blurhash = "bv")
    private val unknown = ComposerMedia("https://x/c.jpg")
    private val note = "note1" + "q".repeat(58)

    @Test
    fun `content is the text then the urls in order`() {
        assertEquals("hi\n\nhttps://x/b.mp4\nhttps://x/a.png", composeNoteContent(" hi ", listOf(b, a)))
        assertEquals("https://x/a.png", composeNoteContent("", listOf(a)))
        assertEquals("hi", composeNoteContent("hi", emptyList()))
    }

    @Test
    fun `imeta carries blurhash and alt`() {
        assertEquals(
            listOf(
                listOf("imeta", "url https://x/a.png", "m image/png", "thumbhash th", "blurhash bh", "dim 4x3", "alt A cat"),
                listOf("imeta", "url https://x/b.mp4", "m video/mp4", "blurhash bv", "dim 3x4")
            ),
            imetaTags(listOf(a, b, a, unknown))
        )
    }

    @Test
    fun `gallery video keeps its blurhash`() {
        assertEquals("bv", b.toVideoMeta().blurhash)
    }

    @Test
    fun `draft round trip restores every attachment and the text`() {
        val media = listOf(b, a, a, unknown)
        assertEquals(media, parseDraftMedia(draftMediaTags(media)))
        for (text in listOf("", "hi", "see https://x/a.png there")) {
            assertEquals(text, draftText(composeNoteContent(text, media), media))
        }
    }

    @Test
    fun `older draft with urls among the text loses only the attached lines`() {
        assertEquals("one\ntwo https://x/a.png", draftText("one\nhttps://x/a.png\ntwo https://x/a.png", listOf(a)))
        assertEquals("https://x/a.png", draftText("https://x/a.png", emptyList()))
    }

    @Test
    fun `move reorders and ignores bad positions`() {
        assertEquals(listOf(2, 3, 1), moveItem(listOf(1, 2, 3), 0, 2))
        assertEquals(listOf(3, 1, 2), moveItem(listOf(1, 2, 3), 2, 0))
        assertEquals(listOf(1, 2), moveItem(listOf(1, 2), 0, 5))
    }

    @Test
    fun `only media links on their own line can be attached`() {
        fun offered(text: String) = attachableUrls(text).map { text.substring(it) }
        assertEquals(listOf("https://x/a.png", "https://x/b.MP4?w=1"), offered("hi\nhttps://x/a.png  https://x/b.MP4?w=1"))
        assertTrue(offered("look https://x/a.png").isEmpty())
        assertTrue(offered("https://example.com/page").isEmpty())
        assertTrue(offered("https://example.com").isEmpty())
    }

    @Test
    fun `pasting a note link is recognized wherever it lands`() {
        assertEquals(note, pastedNoteReference("", note, note.length))
        assertEquals(note, pastedNoteReference("hi ", "hi nostr:$note", 9 + note.length))
        assertEquals(note, pastedNoteReference("a\n\nnb", "a\n$note\nnb", 2 + note.length))
        assertEquals(note, pastedNoteReference("hi SELECTED", "hi $note", 3 + note.length))
        assertEquals(note, pastedNoteReference("", "$note\n", note.length + 1))
    }

    @Test
    fun `other edits aren't a pasted note link`() {
        assertNull(pastedNoteReference(note.dropLast(1), note, note.length))
        assertNull(pastedNoteReference(note, "$note ", note.length + 1))
        assertNull(pastedNoteReference("$note ", note, note.length))
        assertNull(pastedNoteReference("a nostr:$note  b", "a nostr:$note b", 8 + note.length))
        assertNull(pastedNoteReference("", "read $note", 5 + note.length))
        assertNull(pastedNoteReference("", "https://njump.me/$note", 17 + note.length))
        assertNull(pastedNoteReference("", "npub1" + "q".repeat(58), 63))
    }

    @Test
    fun `removing a link tidies its line`() {
        fun removed(text: String) = text.removeRange(removalRange(text, noteReferenceRange(text, note)!!))
        assertEquals("", removed("nostr:$note"))
        assertEquals("a\nb", removed("a\nnostr:$note\nb"))
        assertEquals("a", removed("a\n$note"))
        assertEquals("b", removed("$note\nb"))
        assertEquals("a b", removed("a nostr:$note b"))
        assertEquals("a", removed("a $note"))
    }

    @Test
    fun `quote preview separates the image from the text`() {
        val event = NostrEvent("id", "pk", 0, 1, listOf(listOf("imeta", "url https://x/raw", "m image/png")), "look\nhttps://x/v.mp4\nhttps://x/raw", "")
        val (image, text) = quotePreview(event)
        assertEquals("https://x/raw", image?.url)
        assertEquals("look", text)
    }

    @Test
    fun `a picked GIF is described by its title and size`() {
        val gif = Gif("https://image.nostr.build/a.gif", "https://image.nostr.build/a-240.webp", 480.0, 270.0, " Good morning ", "image/gif")
        val media = ComposerMedia(gif)
        assertEquals(
            listOf(listOf("imeta", "url ${gif.url}", "m image/gif", "dim 480x270", "alt Good morning")),
            imetaTags(listOf(media))
        )
        assertEquals(null, ComposerMedia(gif.copy(title = "  ")).alt)
    }
}
