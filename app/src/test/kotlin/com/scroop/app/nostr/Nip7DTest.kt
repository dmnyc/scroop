package com.scroop.app.nostr

import com.scroop.app.repo.ForumApiClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Nip7DTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun normalizeRelayUrl_stripsDefaultPortsAndTrailingSlash() {
        assertEquals("wss://talk.scruple.money", Nip7D.normalizeRelayUrl("WSS://Talk.Scruple.Money:443/"))
        assertEquals("ws://localhost:3001", Nip7D.normalizeRelayUrl("ws://localhost:3001///"))
        assertEquals("ws://example.com/ws", Nip7D.normalizeRelayUrl("ws://Example.COM:80/ws/"))
    }

    @Test
    fun buildTopicReplyReactionDeletion_alwaysIncludeNip70ProtectedTag() {
        val topicTags = Nip7D.buildTopicTags("  Mining Rig Setup  ", "Mining")
        assertTrue(Nip7D.hasProtectedTag(topicTags))
        assertEquals(listOf("-"), topicTags.first())
        assertTrue(topicTags.contains(listOf("title", "Mining Rig Setup")))
        assertTrue(topicTags.contains(listOf("t", "mining")))

        val topicEv = NostrEvent(
            id = "a".repeat(64),
            pubkey = "1".repeat(64),
            created_at = 1700000100L,
            kind = Nip7D.KIND_FORUM_TOPIC,
            tags = topicTags,
            content = "Benchmark numbers inside.",
            sig = "0".repeat(128)
        )
        val parsedTopic = Nip7D.parseTopic(topicEv)
        assertNotNull(parsedTopic)
        assertEquals("Mining Rig Setup", parsedTopic!!.title)
        assertEquals("mining", parsedTopic.categorySlug)

        val replyTags = Nip7D.buildReplyTags(
            topicId = "a".repeat(64),
            topicAuthorPubkey = "1".repeat(64),
            parentId = "b".repeat(64),
            parentAuthorPubkey = "2".repeat(64),
            parentKind = Nip7D.KIND_FORUM_REPLY,
            categorySlug = "mining",
            relayUrl = "wss://talk.scruple.money:443/"
        )
        assertTrue(Nip7D.hasProtectedTag(replyTags))
        assertTrue(replyTags.contains(listOf("E", "a".repeat(64), "wss://talk.scruple.money", "1".repeat(64))))
        assertTrue(replyTags.contains(listOf("e", "b".repeat(64), "wss://talk.scruple.money", "2".repeat(64))))
        assertTrue(replyTags.contains(listOf("k", "1111")))

        val replyEv = NostrEvent(
            id = "c".repeat(64),
            pubkey = "3".repeat(64),
            created_at = 1700000200L,
            kind = Nip7D.KIND_FORUM_REPLY,
            tags = replyTags,
            content = "Great hash rate!",
            sig = "0".repeat(128)
        )
        val parsedReply = Nip7D.parseReply(replyEv)
        assertNotNull(parsedReply)
        assertEquals("a".repeat(64), parsedReply!!.topicId)
        assertEquals("b".repeat(64), parsedReply.parentId)
        assertEquals(Nip7D.KIND_FORUM_REPLY, parsedReply.parentKind)

        val reactTags = Nip7D.buildReactionTags(
            targetId = "c".repeat(64),
            targetAuthorPubkey = "3".repeat(64),
            targetKind = Nip7D.KIND_FORUM_REPLY,
            topicId = "a".repeat(64),
            relayUrl = "wss://talk.scruple.money/"
        )
        assertTrue(Nip7D.hasProtectedTag(reactTags))
        val reactEv = NostrEvent(
            id = "d".repeat(64),
            pubkey = "4".repeat(64),
            created_at = 1700000300L,
            kind = Nip7D.KIND_REACTION,
            tags = reactTags,
            content = "+",
            sig = "0".repeat(128)
        )
        val parsedReact = Nip7D.parseReaction(reactEv)
        assertNotNull(parsedReact)
        assertEquals("👍", parsedReact!!.emoji)
        assertEquals("c".repeat(64), parsedReact.targetId)
        assertEquals("a".repeat(64), parsedReact.topicId)

        val delTags = Nip7D.buildDeletionTags(listOf("c".repeat(64)), Nip7D.KIND_FORUM_REPLY)
        assertTrue(Nip7D.hasProtectedTag(delTags))
        val delEv = NostrEvent(
            id = "e".repeat(64),
            pubkey = "3".repeat(64),
            created_at = 1700000400L,
            kind = Nip7D.KIND_DELETION,
            tags = delTags,
            content = "",
            sig = "0".repeat(128)
        )
        assertEquals(listOf("c".repeat(64)), Nip7D.parseDeletionTargetIds(delEv))
    }

    @Test
    fun parseAppConfigAndAdmissionStatus_enforceMainnetOnlyEcash() {
        val api = ForumApiClient()
        val configJson = json.parseToJsonElement(
            """
            {
              "relayUrl": "wss://talk.scruple.money",
              "requiredGrains": 5000,
              "network": "mainnet",
              "blossomUrl": "https://talk.scruple.money/media",
              "blossomUploadMaxBytes": 104857600,
              "categories": [
                {"slug": "general-discussion", "name": "General Discussion", "description": "General", "order": 1}
              ],
              "ecash": {
                "enabled": true,
                "acceptedNetworks": ["mainnet", "testnet"],
                "mints": [
                  {"network": "mainnet", "url": "https://scruple.grownostr.org", "federationId": "927995125a1100a2e1ee6d56d048632008d18a52911047bec85b2f7ffbf0f9f5"},
                  {"network": "testnet", "url": "https://testmint.scruple.money", "federationId": "b5786e95336b32259468f7fd2ccf0dfed3619d51896bffcddd17a5f4f0028d5f"}
                ]
              }
            }
            """.trimIndent()
        ).jsonObject

        val cfg = api.parseAppConfig(configJson, "https://talk.scruple.money")
        assertEquals("wss://talk.scruple.money", cfg.relayUrl)
        assertEquals(5000L, cfg.requiredGrains)
        assertTrue(cfg.ecash.enabled)
        assertTrue(cfg.isMainnetEcashEnabled)
        assertEquals(listOf("mainnet"), cfg.ecash.acceptedNetworks)
        assertEquals(1, cfg.ecash.mints.size)
        assertEquals("mainnet", cfg.ecash.mints.first().network)
        assertEquals("https://scruple.grownostr.org", cfg.ecash.mints.first().url)

        // A server that only advertises testnet eCash must not enable eCash admission in Scroop
        val testnetOnlyJson = json.parseToJsonElement(
            """
            {
              "relayUrl": "wss://talk.scruple.money",
              "requiredGrains": 5000,
              "network": "mainnet",
              "ecash": {
                "enabled": true,
                "acceptedNetworks": ["testnet"],
                "mints": [
                  {"network": "testnet", "url": "https://testmint.scruple.money", "federationId": null}
                ]
              }
            }
            """.trimIndent()
        ).jsonObject
        val testnetOnlyCfg = api.parseAppConfig(testnetOnlyJson, "https://talk.scruple.money")
        assertFalse(testnetOnlyCfg.ecash.enabled)
        assertFalse(testnetOnlyCfg.isMainnetEcashEnabled)
        assertTrue(testnetOnlyCfg.ecash.acceptedNetworks.isEmpty())
        assertTrue(testnetOnlyCfg.ecash.mints.isEmpty())

        val statusJson = json.parseToJsonElement(
            """
            {
              "pubkey": "${"a".repeat(64)}",
              "npub": "npub1test",
              "whitelisted": true,
              "whitelistedAt": 1700000500,
              "grantReason": "payment",
              "invoice": null,
              "ecashPayment": {
                "id": "pay-1",
                "network": "mainnet",
                "federationId": "927995125a1100a2e1ee6d56d048632008d18a52911047bec85b2f7ffbf0f9f5",
                "grossGrains": 5000,
                "feeGrains": 1,
                "netGrains": 4999,
                "receivedAt": 1700000500
              }
            }
            """.trimIndent()
        ).jsonObject

        val status = api.parseAdmissionStatus(statusJson)
        assertTrue(status.whitelisted)
        assertNull(status.invoice)
        assertNotNull(status.ecashPayment)
        assertEquals("mainnet", status.ecashPayment!!.network)
        assertEquals(4999L, status.ecashPayment!!.netGrains)
        assertFalse(Nip7D.hasProtectedTag(listOf(listOf("-", "extra"))))
    }
}
