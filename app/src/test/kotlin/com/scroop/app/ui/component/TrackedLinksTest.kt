package com.scroop.app.ui.component

import com.scroop.app.repo.scruple.HiddenEcash
import org.junit.Assert.assertEquals
import org.junit.Test

class TrackedLinksTest {
    private fun cleans(url: String, clean: String) = assertEquals(clean, stripTrackingParams(url))
    private fun stays(url: String) = cleans(url, url)

    @Test
    fun `tracking codes go and the rest of the link doesn't move`() {
        cleans("https://example.com/a/b?id=7&utm_source=news&utm_medium=email", "https://example.com/a/b?id=7")
        cleans("https://example.com/a?utm_campaign=x", "https://example.com/a")
        cleans("https://docs.example.com/guide?utm_source=x&v=2#install", "https://docs.example.com/guide?v=2#install")
        cleans("https://example.com/?z=1&utm_medium=m&a=2", "https://example.com/?z=1&a=2")
        cleans("https://u.example.com:8443/deep?x=1&ScCid=7", "https://u.example.com:8443/deep?x=1")
        cleans("https://example.com/?a=1&igsh=x&%75tm_source=y", "https://example.com/?a=1")
    }

    @Test
    fun `what stays keeps its encoding`() {
        cleans("https://example.com/s?q=one%20two&utm_source=x", "https://example.com/s?q=one%20two")
        cleans("https://example.com/s?q=a+b&k=%5Bc%5D&d=[e]&fbclid=1", "https://example.com/s?q=a+b&k=%5Bc%5D&d=[e]")
    }

    @Test
    fun `other links stay as they are`() {
        stays("https://example.com/a")
        stays("https://example.com/a?id=7&&ref=home&100%=1")
        stays("https://example.com/utm_source/page")
        stays("https://example.com/a#part?utm_source=x")
        stays("https://www.amazon.com/dp/B000?tag=someone-20")
        stays("nostr:npub1abc?utm_source=x")
        stays("mailto:someone@example.com?utm_source=x")
        stays("")
    }

    @Test
    fun `short codes only go on the sites that use them`() {
        cleans("https://x.com/someone/status/123?s=20&t=AbCd", "https://x.com/someone/status/123")
        cleans("https://www.youtube.com/watch?v=dQw4w9WgXcQ&si=xyz", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        cleans("https://youtu.be/dQw4w9WgXcQ?si=xyz&t=43", "https://youtu.be/dQw4w9WgXcQ?t=43")
        cleans("https://open.spotify.com/track/1?si=abc", "https://open.spotify.com/track/1")
        cleans("https://www.reddit.com/r/a/comments/1?share_id=q", "https://www.reddit.com/r/a/comments/1")
        cleans("https://www.tiktok.com/@a/video/1?is_from_webapp=1&sender_device=pc", "https://www.tiktok.com/@a/video/1")
        cleans("https://www.linkedin.com/posts/a?trk=public_post&trackingId=x", "https://www.linkedin.com/posts/a")
        stays("https://open.spotify.com/track/1?nd=1")
        stays("https://example.com/search?s=20&t=AbCd&si=1")
        stays("https://notx.com/search?s=20&t=AbCd")
        stays("https://example.com/?u=https://x.com/a&s=1")
    }

    @Test
    fun `links in a sentence are found without its punctuation`() {
        val text = "see https://example.com/a?utm_source=x. (or https://en.wikipedia.org/wiki/Foo_(bar)?utm_source=x), not https://example.com/b?id=1"
        val links = trackedLinks(text)
        assertEquals(listOf("https://example.com/a", "https://en.wikipedia.org/wiki/Foo_(bar)"), links.map { it.clean })
        assertEquals(links.map { it.url }, links.map { text.substring(it.range) })
        assertEquals(emptyList<TrackedLink>(), trackedLinks("nothing here"))
    }

    @Test
    fun `one link inside another and repeats are cleaned in place`() {
        val text = "https://example.com/a?utm_source=x https://example.com/a?utm_source=xy&id=1 https://example.com/a?utm_source=x"
        val cleaned = trackedLinks(text).asReversed().fold(text) { t, link -> t.replaceRange(link.range, link.clean) }
        assertEquals("https://example.com/a https://example.com/a?id=1 https://example.com/a", cleaned)
    }

    @Test
    fun `an emoji right after a link isn't part of it`() {
        val emoji = HiddenEcash.hide("scashA" + "0123456789".repeat(4), "\uD83C\uDF3E")
        val link = trackedLinks("https://example.com/a?utm_source=x$emoji").single()
        assertEquals("https://example.com/a?utm_source=x", link.url)
    }

    @Test
    fun `every kind of emoji after a link stays, and so does the eCash in it`() {
        for (emoji in listOf("⚡", "☕", "✨", "⭐", "✅", "❤️", "❤", "↔️", "‼️", "1️⃣", "⌚", "\uD83D\uDC69\u200D\uD83C\uDF3E")) {
            for (after in listOf(emoji, HiddenEcash.hide("scashA" + "0123456789".repeat(4), emoji))) {
                val link = trackedLinks("https://example.com/a?utm_source=x$after").single()
                assertEquals(emoji, "https://example.com/a?utm_source=x", link.url)
            }
        }
    }

    @Test
    fun `quotes, dashes and full-width punctuation after a link stay`() {
        for (after in listOf("”", "’", "—and", "…", "。", "）", "、")) {
            assertEquals(after, "https://example.com/a?utm_source=x", trackedLinks("https://example.com/a?utm_source=x$after").single().url)
        }
    }

    @Test
    fun `only known Matomo codes go`() {
        cleans("https://example.com/?pk_campaign=x&pk_id=7", "https://example.com/?pk_id=7")
    }
}
