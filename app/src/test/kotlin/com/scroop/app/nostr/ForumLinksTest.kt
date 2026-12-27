package com.scroop.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForumLinksTest {
    private val topicId = "a".repeat(64)
    private val replyId = "b".repeat(64)
    private val pubkeyHex = "1".repeat(64)

    @Test
    fun parseUrl_handlesTopicReplyCategoryProfileAndHomeLinks() {
        val topicOnly = ForumLinks.parseUrl("https://talk.scruple.money/t/$topicId")
        assertEquals(
            ForumLinkTarget.TopicPost(topicId, null, "https://talk.scruple.money/t/$topicId"),
            topicOnly
        )

        val bareDomain = ForumLinks.parseUrl("talk.scruple.money/t/$topicId/$replyId")
        assertEquals(
            ForumLinkTarget.TopicPost(topicId, replyId, "talk.scruple.money/t/$topicId/$replyId"),
            bareDomain
        )

        val hashPost = ForumLinks.parseUrl("https://talk.scruple.money/t/$topicId#post-$replyId")
        assertEquals(
            ForumLinkTarget.TopicPost(topicId, replyId, "https://talk.scruple.money/t/$topicId#post-$replyId"),
            hashPost
        )

        val hashRaw = ForumLinks.parseUrl("https://talk.scruple.money/topic/$topicId#$replyId")
        assertEquals(
            ForumLinkTarget.TopicPost(topicId, replyId, "https://talk.scruple.money/topic/$topicId#$replyId"),
            hashRaw
        )

        val samePostIgnored = ForumLinks.parseUrl("https://talk.scruple.money/t/$topicId/$topicId")
        assertEquals(
            ForumLinkTarget.TopicPost(topicId, null, "https://talk.scruple.money/t/$topicId/$topicId"),
            samePostIgnored
        )

        val nevent = Nip19.neventEncode(
            eventId = topicId.hexToByteArray(),
            relays = listOf("wss://talk.scruple.money")
        )
        val neventPath = ForumLinks.parseUrl("https://talk.scruple.money/t/$nevent")
        assertEquals(
            ForumLinkTarget.TopicPost(topicId, null, "https://talk.scruple.money/t/$nevent"),
            neventPath
        )

        val category = ForumLinks.parseUrl("https://talk.scruple.money/c/technical-talk")
        assertEquals(
            ForumLinkTarget.Category("technical-talk", "https://talk.scruple.money/c/technical-talk"),
            category
        )

        val npub = Nip19.npubEncode(pubkeyHex.hexToByteArray())
        val profile = ForumLinks.parseUrl("https://talk.scruple.money/u/$npub")
        assertEquals(
            ForumLinkTarget.Profile(pubkeyHex, "https://talk.scruple.money/u/$npub"),
            profile
        )
        assertEquals(
            ForumLinkTarget.Profile(pubkeyHex, "https://talk.scruple.money/p/$npub"),
            ForumLinks.parseUrl("https://talk.scruple.money/p/$npub")
        )
        assertEquals(
            ForumLinkTarget.Profile(pubkeyHex, "https://talk.scruple.money/people/$pubkeyHex"),
            ForumLinks.parseUrl("https://talk.scruple.money/people/$pubkeyHex")
        )

        val home = ForumLinks.parseUrl("https://talk.scruple.money/")
        assertEquals(ForumLinkTarget.Home(latest = false, rawUrl = "https://talk.scruple.money/"), home)
        assertEquals(
            ForumLinkTarget.Home(latest = false, rawUrl = "https://talk.scruple.money"),
            ForumLinks.parseUrl("https://talk.scruple.money")
        )
        assertEquals(
            ForumLinkTarget.Home(latest = false, rawUrl = "https://talk.scruple.money/forums"),
            ForumLinks.parseUrl("https://talk.scruple.money/forums")
        )

        val latest = ForumLinks.parseUrl("https://talk.scruple.money/latest")
        assertEquals(ForumLinkTarget.Home(latest = true, rawUrl = "https://talk.scruple.money/latest"), latest)

        // Extra / malformed subpaths must not match
        assertNull(ForumLinks.parseUrl("https://talk.scruple.money/t/$topicId/$replyId/extra"))
        assertNull(ForumLinks.parseUrl("https://talk.scruple.money/t/not-an-event-id"))
        assertNull(ForumLinks.parseUrl("https://talk.scruple.money/c/general/extra"))
        assertNull(ForumLinks.parseUrl("https://talk.scruple.money/u/$npub/extra"))
    }

    @Test
    fun parseUrl_supportsCustomServerAndRejectsMediaOrForeignHosts() {
        val custom = ForumLinks.parseUrl(
            rawUrl = "https://forum.example.org/t/$topicId",
            configuredServerUrl = "https://forum.example.org",
            relayUrl = "wss://forum.example.org"
        )
        assertEquals(
            ForumLinkTarget.TopicPost(topicId, null, "https://forum.example.org/t/$topicId"),
            custom
        )

        // Blossom media links on talk.scruple.money must NOT be treated as forum navigation links
        assertNull(ForumLinks.parseUrl("https://talk.scruple.money/media/${"c".repeat(64)}.jpg"))
        assertNull(ForumLinks.parseUrl("https://talk.scruple.money/api/config"))

        // Other scruple.money subdomains and foreign hosts must NOT be matched
        assertNull(ForumLinks.parseUrl("https://explorer.scruple.money/t/$topicId"))
        assertNull(ForumLinks.parseUrl("https://scruple.money/"))
        assertNull(ForumLinks.parseUrl("https://example.com/t/$topicId"))
    }

    @Test
    fun isForumRelayHint_matchesTalkScrupleAndConfiguredRelay() {
        assertTrue(ForumLinks.isForumRelayHint(listOf("wss://talk.scruple.money")))
        assertTrue(ForumLinks.isForumRelayHint(listOf("wss://talk.scruple.money:443/")))
        assertTrue(
            ForumLinks.isForumRelayHint(
                relayHints = listOf("wss://custom.forum.test"),
                configuredServerUrl = "https://custom.forum.test",
                relayUrl = "wss://custom.forum.test"
            )
        )
        assertFalse(ForumLinks.isForumRelayHint(listOf("wss://relay.damus.io", "wss://nos.lol")))
    }

    @Test
    fun buildTopicPostUrlAndSummarizeExcerpt_formatCleanly() {
        assertEquals(
            "https://talk.scruple.money/t/$topicId",
            ForumLinks.buildTopicPostUrl("https://talk.scruple.money/", topicId)
        )
        assertEquals(
            "https://talk.scruple.money/t/$topicId/$replyId",
            ForumLinks.buildTopicPostUrl("https://talk.scruple.money", topicId, replyId)
        )
        assertEquals(
            "Heading [diagram] check out link [code] done",
            ForumLinks.summarizeExcerpt(
                "## Heading\n![diagram](https://talk.scruple.money/media/x.png)\n> check out **link**\n```rust\nfn main() {}\n```\ndone"
            )
        )
    }
}
