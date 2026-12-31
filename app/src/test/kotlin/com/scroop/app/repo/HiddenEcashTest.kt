package com.scroop.app.repo

import com.scroop.app.repo.scruple.HiddenEcash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HiddenEcashTest {

    private val token = "scashA" + "AbCdEf0123456789_-".repeat(3)
    private val heart = "\u2764\uFE0F"
    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"

    /** Written out from the encoding's definition, to check [HiddenEcash.hide] against. */
    private fun selectors(text: String) = text.map { String(Character.toChars(0xE0100 + it.code - 16)) }.joinToString("")

    @Test
    fun `hides each character as one variation selector`() {
        assertEquals("🌾" + selectors(token), HiddenEcash.hide(token, "🌾"))
    }

    @Test
    fun `finds the token and leaves the emoji and the text around it`() {
        for (emoji in listOf("🌾", heart, family, "👍🏽", "🇺🇸")) {
            val revealed = HiddenEcash.reveal("gm ${HiddenEcash.hide(token, emoji)} friends")
            assertEquals(HiddenEcash.Revealed("gm $emoji friends", listOf(token)), revealed)
        }
    }

    @Test
    fun `finds a token with other hidden text around it`() {
        val revealed = HiddenEcash.reveal("🌾" + selectors("free money: $token enjoy"))
        assertEquals(HiddenEcash.Revealed("🌾", listOf(token)), revealed)
    }

    @Test
    fun `lists several tokens in order and each only once`() {
        val other = "scashA" + "ZzYyXx9876543210_-".repeat(3)
        val text = HiddenEcash.hide(token, "🌾") + HiddenEcash.hide(other, "🎁") + HiddenEcash.hide(token, "🌾")
        assertEquals(HiddenEcash.Revealed("🌾🎁🌾", listOf(token, other)), HiddenEcash.reveal(text))
    }

    @Test
    fun `ordinary emoji and other hidden text are left alone`() {
        val england = "\uD83C\uDFF4" + "gbeng".map { String(Character.toChars(0xE0000 + it.code)) }.joinToString("") +
            String(Character.toChars(0xE007F))
        for (text in listOf("", "gm", "gm $heart $family", england, "🌾" + selectors("hello"), "🌾" + selectors("scashA123"))) {
            assertNull(HiddenEcash.reveal(text))
        }
    }

    @Test
    fun `broken surrogates don't crash`() {
        assertNull(HiddenEcash.reveal("a\uDB40"))
        assertNull(HiddenEcash.reveal("\uDB40b\uDD00"))
    }
}
