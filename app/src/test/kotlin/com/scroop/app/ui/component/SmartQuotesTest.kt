package com.scroop.app.ui.component

import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Test

class SmartQuotesTest {
    private fun TextFieldState.input(quoteMarks: Boolean = true, change: TextFieldBuffer.() -> Unit) = edit {
        change()
        with(smartQuotesInputTransformation(quoteMarks)) { transformInput() }
    }

    /** [text] typed one character at a time. */
    private fun type(text: String, into: String = "", quoteMarks: Boolean = true): String {
        val state = TextFieldState(into)
        for (c in text) state.input(quoteMarks) { append(c.toString()) }
        assertEquals(TextRange(state.text.length), state.selection)
        return state.text.toString()
    }

    /** [text] typed on a keyboard that sends the whole word again, straight quotes and all, for each letter. */
    private fun compose(text: String): String {
        val state = TextFieldState("")
        var word = ""
        for (c in text) {
            val from = state.text.length - word.length
            word += c
            state.input { replace(from, length, word) }
            if (c == ' ') word = ""
        }
        return state.text.toString()
    }

    private val typed = mapOf(
        "\"hello\"" to "“hello”",
        "don't" to "don’t",
        "the dogs' bowls" to "the dogs’ bowls",
        "she said 'hi'" to "she said ‘hi’",
        "\"she said 'hi'\"" to "“she said ‘hi’”",
        "\"Really?\" yes" to "“Really?” yes",
        "(\"hi\")" to "(“hi”)",
        "well—\"hi\"" to "well—“hi”",
        "*\"hi\"* and \"*hi*\"" to "*“hi”* and “*hi*”",
        "a\n\"b\"" to "a\n“b”",
        // Apostrophes that start a word
        "the '90s" to "the ’90s",
        "the 1990's" to "the 1990’s",
        "'til then, 'cause" to "’til then, ‘cause",
        "'til then, 'cause I" to "’til then, ’cause I",
        "rock 'n' roll" to "rock ’n’ roll",
        "\"'tis me\"" to "“’tis me”",
        "'cause'" to "‘cause’",
        // Measurements
        "a 9\" pan" to "a 9\" pan",
        "5'10\" tall" to "5'10\" tall",
        "\"in 1999\"" to "“in 1999”",
        // Empty and nested quotes
        "\"\"" to "“”",
        "''" to "‘’",
        "\"'hi'\"" to "“‘hi’”",
        "'\"hi\"'" to "‘“hi”’",
        // Links and code
        "https://a.com/?q='x' it's" to "https://a.com/?q='x' it’s",
        "\"https://a.com\"" to "“https://a.com”",
        "(\"https://a.com\")" to "(“https://a.com”)",
        "*\"https://a.com\"*" to "*“https://a.com”*",
        "(\"https://a.com/?q='x'\")" to "(“https://a.com/?q='x'”)",
        "`say \"hi\"` \"hi\"" to "`say \"hi\"` “hi”",
        "```\nit's\n```\nit's" to "```\nit's\n```\nit’s",
    )

    @Test
    fun `quotes curl as they are typed`() {
        for ((text, expected) in typed) assertEquals(expected, type(text))
    }

    @Test
    fun `quotes curl on a keyboard that sends the whole word again`() {
        for ((text, expected) in typed) if ('\n' !in text) assertEquals(expected, compose(text))
    }

    @Test
    fun `curly quotes from the keyboard stay`() {
        assertEquals("“it’s”", type("“it’s”"))
        assertEquals("„so“", type("„so“"))
    }

    @Test
    fun `other languages get only the apostrophe`() {
        assertEquals("l’eau \"oui\" 'non'".dropLast(1) + "’", type("l'eau \"oui\" 'non'", quoteMarks = false))
    }

    @Test
    fun `an autocorrected word gets its apostrophe`() {
        val state = TextFieldState("I dont")
        state.input { replace(2, 6, "don't ") }
        assertEquals("I don’t ", state.text.toString())
    }

    @Test
    fun `swiped and predicted contractions with a leading space curl`() {
        for ((word, expected) in listOf(
            " don't" to " don’t",
            " I'm" to " I’m",
            " can't" to " can’t",
            " it's" to " it’s",
            " you're" to " you’re",
            " don't " to " don’t ",
        )) {
            val state = TextFieldState("Hello")
            state.input { append(word) }
            assertEquals("Hello$expected", state.text.toString())
        }
        val pasted = TextFieldState("Hello")
        pasted.input { append(" don't can't") }
        assertEquals("Hello don't can't", pasted.text.toString())
    }

    @Test
    fun `autocorrects that keep trailing letters curl`() {
        for ((before, after, expected) in listOf(
            Triple("im", "I'm", "I’m"),
            Triple("ive", "I've", "I’ve"),
            Triple("ill", "I'll", "I’ll"),
            Triple("dont", "Don't", "Don’t"),
            Triple("cant", "Can't", "Can’t"),
            Triple("dnot", "don't", "don’t"),
        )) {
            val state = TextFieldState(before)
            state.input { replace(0, length, after) }
            assertEquals(expected, state.text.toString())
        }
    }

    @Test
    fun `pasted text stays as it was`() {
        val pasted = "{\"a\": 'b'} it's \"here\""
        val state = TextFieldState("see ")
        state.input { append(pasted) }
        assertEquals("see $pasted", state.text.toString())
        val json = TextFieldState("")
        json.input { append("{\"a\":'b'}") }
        assertEquals("{\"a\":'b'}", json.text.toString())
    }

    @Test
    fun `typing in the middle keeps the cursor and the text around it`() {
        val state = TextFieldState("dont \"x\"", TextRange(3))
        state.input { replace(3, 3, "'") }
        assertEquals("don’t \"x\"", state.text.toString())
        assertEquals(TextRange(4), state.selection)
    }

    @Test
    fun `deleting changes nothing`() {
        val state = TextFieldState("say \"hi\"x")
        state.input { replace(8, 9, "") }
        assertEquals("say \"hi\"", state.text.toString())
    }

    @Test
    fun `names match whichever apostrophe was typed`() {
        assertEquals("O'Brien \"x\"", straightenQuotes("O’Brien “x”"))
    }
}
