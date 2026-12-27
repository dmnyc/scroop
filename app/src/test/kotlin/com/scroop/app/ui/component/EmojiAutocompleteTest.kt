package com.scroop.app.ui.component

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EmojiAutocompleteTest {

    private fun detect(text: String, cursor: Int = text.length) =
        detectEmojiAutocomplete(TextFieldValue(text, TextRange(cursor)))

    @Test
    fun `opens while typing a shortcode`() {
        assertEquals(EmojiAutocompleteState(0, ""), detect(":"))
        assertEquals(EmojiAutocompleteState(3, "scr"), detect("hi :scr"))
    }

    @Test
    fun `stays closed after a finished emoji`() {
        assertNull(detect("hi :scroop:"))
        assertNull(detect("hi :scroop: "))
        assertNull(detect("hi :scroop:and"))
        assertNull(detect(":a::b:"))
        assertNull(detect("hi :scroop: there", cursor = 11))
    }

    @Test
    fun `opens for a second emoji right after the first`() {
        assertEquals(EmojiAutocompleteState(8, ""), detect(":scroop::"))
        assertEquals(EmojiAutocompleteState(8, "lol"), detect(":scroop::lol"))
        assertEquals(EmojiAutocompleteState(0, ""), detect("::scroop:", cursor = 1))
    }
}
