package com.scroop.app.ui.component

import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InlineEmojiTest {
    private val emojis = setOf("scroop", "lol", "wow", "x")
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

    @Test
    fun `repeating a word leaves earlier uses of the emoji alone`() {
        val shown = display(":scroop:")
        assertEquals(":scroop: hello world :scroop:", edit(":scroop: hello world :scroop:y", 30, 30, shown))
        assertEquals(":scroop:\n:scroop:yo", edit(":scroop:\n:scroop:y", 18, 18, shown + "yo"))
        assertEquals(":scroop: hello ", edit(":scroop: hello ", 15, 15, shown))
        assertEquals("a :lol::scroop:yo", edit("a :lol::scroop:y", 16, 16, display(":lol::scroop:") + "yo"))
    }

    @Test
    fun `deleting one of several emojis keeps the others`() {
        val scroop = display(":scroop:")
        val lol = display(":lol:")
        assertEquals(" :scroop:", edit(":lol: :scroop:", 0, 14, " $scroop"))
        assertEquals(" :scroop:", edit(":lol::scroop:", 0, 13, " $scroop"))
        assertEquals(" :lol:", edit(":scroop: :lol:", 0, 14, " $lol"))
        assertEquals(" :lol:", edit(":scroop::lol:", 0, 13, " $lol"))
        assertEquals(":lol: ", edit(":lol: :scroop:", 0, 14, "$lol "))
        assertEquals(" :lol: :scroop:", edit(":scroop: :lol: :scroop:", 0, 23, " $lol $scroop"))
        assertEquals(":scroop: ", edit(":scroop: :lol:", 0, 14, "$scroop ${lol.dropLast(1)}"))
        // The same length, so only what is around them tells which is left.
        assertEquals(" :wow:", edit(":lol: :wow:", 0, 11, " $lol"))
        assertEquals(":lol: ", edit(":lol: :wow:", 0, 11, "$lol "))
    }

    @Test
    fun `no edit leaves display characters in the post`() {
        // No two neighbors of the same length: with one of those gone, the text is the same either way.
        val raws = listOf(":lol: :scroop:", ":scroop::lol:", ":x: :lol::scroop: :wow:", "a :lol: b :lol:")
        for (raw in raws) {
            val shown = display(raw)
            // Every word-by-word rewrite that is missing one stretch of what was displayed.
            for (r in items(raw)) for (end in listOf(r.end, if (raw.getOrNull(r.end) == ' ') r.end + 1 else r.end)) {
                val result = edit(raw, 0, raw.length, shown.removeRange(r.start, end))
                assertEquals(raw.removeRange(r.start, end).filter { it != ' ' }, result.filter { it != ' ' })
            }
        }
    }

    @Test
    fun `a one-letter emoji survives losing padding but not a backspace`() {
        val item = items(":x:").single()
        assertEquals("a :x: b", edit("a :x: b", 2, 5, item.visible))
        assertEquals("a  b", edit("a :x: b", 2, 5, item.display.dropLast(1)))
        assertEquals(":x::x:", edit(":x::x:", 0, 6, display(":x::x:")))
    }

    /** The raw text after the input transformation sees [change] made to it. */
    private fun transform(raw: String, change: TextFieldBuffer.() -> Unit): String {
        val state = TextFieldState(raw)
        val transformation = rawTextInputTransformation(emojis.associateWith { "" }, emojiBlanks = 2)
        state.edit {
            change()
            with(transformation) { transformInput() }
        }
        return state.text.toString()
    }

    @Test
    fun `several changes at once are corrected together`() {
        // Two changes in the same emoji, the first of which moves the second
        assertEquals("", transform(":scroop:") { replace(6, 8, ""); replace(0, 3, "") })
        // Around an emoji that neither touches
        assertEquals("hello :scroop: world", transform("helo :scroop: wrld") {
            replace(14, 18, "world")
            replace(0, 4, "hello")
        })
        // A rewritten emoji after a longer change
        assertEquals("much longer :scroop: :lol:", transform("a :scroop: :lol:") {
            replace(11, 16, display(":lol:"))
            replace(0, 1, "much longer")
        })
    }

    @Test
    fun `an emoji split by a line wrap stays on one line`() {
        assertEquals(4..6, longestOnOneLine(4, 7) { 0 })
        assertEquals(5..6, longestOnOneLine(4, 7) { if (it < 5) 0 else 1 })
        assertEquals(4..4, longestOnOneLine(4, 6) { if (it < 5) 0 else 1 })
    }
}
