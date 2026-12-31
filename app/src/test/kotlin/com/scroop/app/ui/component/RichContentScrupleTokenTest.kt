package com.scroop.app.ui.component

import com.scroop.app.repo.scruple.HiddenEcash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RichContentScrupleTokenTest {

    private val sampleToken = "scashA" + "AbCdEf0123456789_-".repeat(3)

    private fun scrupleTokens(content: String): List<String> =
        parseContent(content).mapNotNull { (it as? ContentSegment.ScrupleTokenSegment)?.token }

    @Test
    fun `standalone scashA token parses as ScrupleTokenSegment`() {
        val segments = parseContent(sampleToken)
        assertEquals(listOf(ContentSegment.ScrupleTokenSegment(sampleToken)), segments)
    }

    @Test
    fun `scashA token embedded in prose splits cleanly around text`() {
        val content = "First to grab it wins!\n\n$sampleToken\n\nEnjoy!"
        val segments = parseContent(content)
        assertEquals(listOf(sampleToken), scrupleTokens(content))
        assertTrue(segments.first() is ContentSegment.TextSegment)
        assertTrue(segments.last() is ContentSegment.TextSegment)
    }

    @Test
    fun `trailing punctuation stays outside the token`() {
        val content = "Here you go: $sampleToken!"
        val segments = parseContent(content)
        assertEquals(listOf(sampleToken), scrupleTokens(content))
        assertTrue(segments.last() is ContentSegment.TextSegment)
        assertEquals("!", (segments.last() as ContentSegment.TextSegment).text)
    }

    @Test
    fun `optional scruple or ecash scheme prefix is stripped`() {
        assertEquals(listOf(sampleToken), scrupleTokens("scruple:$sampleToken"))
        assertEquals(listOf(sampleToken), scrupleTokens("ecash:$sampleToken"))
    }

    @Test
    fun `multiple tokens in one note each become their own segment`() {
        val token2 = "scashA" + "ZzYyXx9876543210_-".repeat(3)
        val content = "One: $sampleToken\nTwo: $token2"
        assertEquals(listOf(sampleToken, token2), scrupleTokens(content))
    }

    @Test
    fun `scashA inside an https URL is not extracted as a token`() {
        val content = "https://scruple.money/#$sampleToken"
        assertEquals(emptyList<String>(), scrupleTokens(content))
        assertFalse(parseContent(content).any { it is ContentSegment.ScrupleTokenSegment })
    }

    @Test
    fun `short scashA lookalike stays plain text`() {
        val content = "prefix scashA12345 is too short"
        assertEquals(emptyList<String>(), scrupleTokens(content))
        assertEquals(1, parseContent(content).size)
        assertTrue(parseContent(content)[0] is ContentSegment.TextSegment)
    }

    @Test
    fun `token hidden in an emoji gets a card after the text`() {
        val segments = parseContent("gm ${HiddenEcash.hide(sampleToken, "🌾")} friends")
        assertEquals(
            listOf(
                ContentSegment.TextSegment("gm 🌾 friends"),
                ContentSegment.ScrupleTokenSegment(sampleToken, hiddenInEmoji = true),
            ),
            segments,
        )
    }

    @Test
    fun `hidden token's card doesn't split a sentence with a hashtag but comes before an image`() {
        val segments = parseContent("gm ${HiddenEcash.hide(sampleToken, "🌾")} #scruple fans\nhttps://example.com/a.jpg")
        assertEquals(
            listOf("TextSegment", "HashtagSegment", "TextSegment", "ScrupleTokenSegment", "ImageSegment"),
            segments.map { it::class.simpleName },
        )
    }

    @Test
    fun `same hidden token repeated gets one card`() {
        val hidden = HiddenEcash.hide(sampleToken, "🌾")
        assertEquals(listOf(sampleToken), scrupleTokens("$hidden #a $hidden\nhttps://example.com/a.jpg\n$hidden"))
    }
}
