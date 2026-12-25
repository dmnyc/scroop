package com.scroop.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InlineEmojiTest {
    private val emojis = setOf("scroop", "lol")
    private val note = "nostr:note1" + "q".repeat(58)

    private fun items(raw: String) = displayReplacements(raw, emojis, emojiBlanks = 2)

    private fun display(raw: String) = StringBuilder(raw).apply {
        for (r in items(raw).asReversed()) replace(r.start, r.end, r.display)
    }.toString()

    /** The raw text after a keyboard replaces [start, end) with [inserted]. */
    private fun edit(raw: String, start: Int, end: Int, inserted: String): String {
        val fix = restoreRawText(raw, items(raw), start, end, inserted) ?: RestoredEdit(start, end, inserted)
        return raw.replaceRange(fix.start, fix.end, fix.text)
    }

    @Test
    fun `displayed text lines up with the raw text`() {
        val raw = "hi :scroop: $note :nope: :lol: end"
        val shown = display(raw)
        assertEquals(raw.length, shown.length)
        assertEquals(raw.indexOf("end"), shown.indexOf("end"))
        assertEquals(listOf(null, "lol", "scroop"), items(raw).map { it.shortcode }.sortedBy { it ?: "" })
        items(raw).forEach { assertEquals(it.display, shown.substring(it.start, it.end)) }
    }

    @Test
    fun `a keyboard writing back what it sees changes nothing`() {
        for (raw in listOf("Scroop. :scroop: ", "a :lol::scroop: b", "see $note ok")) {
            assertEquals(raw, edit(raw, 0, raw.length, display(raw)))
            for (r in items(raw)) assertEquals(raw, edit(raw, r.start, r.end, r.display))
        }
    }

    @Test
    fun `autocorrecting around an emoji keeps it`() {
        val raw = "helo :scroop: wrld"
        val fixed = display(raw).replace("helo", "hello").replace("wrld", "world")
        assertEquals("hello :scroop: world", edit(raw, 0, raw.length, fixed))
    }

    @Test
    fun `an emoji survives a keyboard dropping its padding`() {
        assertEquals("a :scroop: b", edit("a :scroop: b", 2, 10, items(":scroop:").single().visible))
    }

    @Test
    fun `backspacing into an emoji or quote removes all of it`() {
        // One character, as deleteSurroundingText(1, 0)
        assertEquals("hi ", edit("hi :scroop:", 10, 11, ""))
        assertEquals("see ", edit("see $note", 3 + note.length, 4 + note.length, ""))
        // Rewriting the word without its last character
        assertEquals("hi ", edit("hi :scroop:", 3, 11, items(":scroop:").single().display.dropLast(1)))
        assertEquals("a  b", edit("a :lol: b", 2, 7, ""))
    }

    @Test
    fun `typing against an emoji does not repeat it`() {
        val shown = items(":scroop:").single().display
        assertEquals("hi :scroop:yo", edit("hi :scroop:y", 12, 12, shown + "yo"))
        assertEquals("hi :scroop:", edit("hi :scroop:y", 12, 12, shown))
    }

    @Test
    fun `replacing or deleting plain text is left alone`() {
        val raw = "hi :scroop: there"
        assertNull(restoreRawText(raw, items(raw), 12, 17, "you"))
        assertNull(restoreRawText(raw, items(raw), 11, 12, ""))
        assertNull(restoreRawText(raw, items(raw), 11, 11, "x"))
        assertEquals("yo", edit(raw, 0, raw.length, "yo"))
    }
}
