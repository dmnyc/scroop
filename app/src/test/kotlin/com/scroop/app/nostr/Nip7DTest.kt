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
    fun mentions_extractAndTagTopicAndReplyAndDetectNotifications() {
        val alice = "1".repeat(64)
        val bob = "2".repeat(64)
        val carol = "3".repeat(64)
        val aliceNpub = Nip19.npubEncode(alice.hexToByteArray())
        val bobNpub = Nip19.npubEncode(bob.hexToByteArray())
        val carolNpub = Nip19.npubEncode(carol.hexToByteArray())

        val body = "Hi nostr:$bobNpub and nostr:$carolNpub (code `nostr:$aliceNpub`)\n```\nnostr:$aliceNpub\n```"
        assertEquals(listOf(bob, carol), Nip7D.extractMentionedPubkeys(body))

        val topicTags = Nip7D.buildTopicTags(
            title = "Mention test",
            categorySlug = "general-discussion",
            mentionedPubkeys = listOf(bob, carol, bob)
        )
        assertEquals(listOf(bob, carol), Nip7D.getPTagPubkeys(topicTags))

        val topicEv = NostrEvent(
            id = "a".repeat(64),
            pubkey = alice,
            created_at = 1700000100L,
            kind = Nip7D.KIND_FORUM_TOPIC,
            tags = topicTags,
            content = body,
            sig = "0".repeat(128)
        )
        assertEquals(setOf(bob, carol), Nip7D.getTopicMentionedPubkeys(topicEv))

        val replyTags = Nip7D.buildReplyTags(
            topicId = topicEv.id,
            topicAuthorPubkey = alice,
            parentId = topicEv.id,
            parentAuthorPubkey = alice,
            parentKind = Nip7D.KIND_FORUM_TOPIC,
            categorySlug = "general-discussion",
            relayUrl = "wss://talk.scruple.money",
            mentionedPubkeys = listOf(alice, carol)
        )
        // Parent author stays first `p` tag and deduplicated; Carol is appended
        assertEquals(listOf(alice, carol), Nip7D.getPTagPubkeys(replyTags))

        val replyEv = NostrEvent(
            id = "b".repeat(64),
            pubkey = bob,
            created_at = 1700000200L,
            kind = Nip7D.KIND_FORUM_REPLY,
            tags = replyTags,
            content = "Looping in nostr:$carolNpub",
            sig = "0".repeat(128)
        )
        val parsedReply = Nip7D.parseReply(replyEv)!!
        assertEquals(alice, parsedReply.parentAuthorPubkey)
        assertTrue(Nip7D.isReplyMentionForUser(parsedReply, carol, topicAuthorPubkey = alice))
        assertFalse(Nip7D.isReplyMentionForUser(parsedReply, alice, topicAuthorPubkey = alice))
        assertFalse(Nip7D.isReplyMentionForUser(parsedReply, bob, topicAuthorPubkey = alice))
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

        // Non-mainnet network variants (testnet4/signet/chipnet) must be stripped by strict allowlist
        val mixedVariantsJson = json.parseToJsonElement(
            """
            {
              "relayUrl": "wss://talk.scruple.money",
              "requiredGrains": 5000,
              "ecash": {
                "enabled": true,
                "acceptedNetworks": ["mainnet", "testnet4", "signet"],
                "mints": [
                  {"network": "mainnet", "url": "https://scruple.grownostr.org", "federationId": "927995125a1100a2e1ee6d56d048632008d18a52911047bec85b2f7ffbf0f9f5"},
                  {"network": "testnet4", "url": "https://t4.example", "federationId": "${"2".repeat(64)}"},
                  {"network": "signet", "url": "https://signet.example", "federationId": "${"3".repeat(64)}"}
                ]
              }
            }
            """.trimIndent()
        ).jsonObject
        val mixedCfg = api.parseAppConfig(mixedVariantsJson, "https://talk.scruple.money")
        assertTrue(mixedCfg.isMainnetEcashEnabled)
        assertEquals(listOf("mainnet"), mixedCfg.ecash.acceptedNetworks)
        assertEquals(1, mixedCfg.ecash.mints.size)

        // Only testnet4/signet -> disabled
        val onlyTestnet4Json = json.parseToJsonElement(
            """
            {
              "relayUrl": "wss://talk.scruple.money",
              "requiredGrains": 5000,
              "ecash": {
                "enabled": true,
                "acceptedNetworks": ["testnet4", "chipnet"],
                "mints": [
                  {"network": "testnet4", "url": "https://t4.example", "federationId": null}
                ]
              }
            }
            """.trimIndent()
        ).jsonObject
        val onlyTestnet4Cfg = api.parseAppConfig(onlyTestnet4Json, "https://talk.scruple.money")
        assertFalse(onlyTestnet4Cfg.ecash.enabled)
        assertFalse(onlyTestnet4Cfg.isMainnetEcashEnabled)

        // Empty mints with acceptedNetworks=["mainnet"] -> disabled (cannot verify federation)
        val emptyMintsJson = json.parseToJsonElement(
            """
            {
              "relayUrl": "wss://talk.scruple.money",
              "requiredGrains": 5000,
              "ecash": {
                "enabled": true,
                "acceptedNetworks": ["mainnet"],
                "mints": []
              }
            }
            """.trimIndent()
        ).jsonObject
        val emptyMintsCfg = api.parseAppConfig(emptyMintsJson, "https://talk.scruple.money")
        assertFalse(emptyMintsCfg.ecash.enabled)
        assertFalse(emptyMintsCfg.isMainnetEcashEnabled)

        // Legacy server with empty acceptedNetworks but configured mainnet mint -> enabled
        val legacyMainnetJson = json.parseToJsonElement(
            """
            {
              "relayUrl": "wss://talk.scruple.money",
              "requiredGrains": 5000,
              "ecash": {
                "enabled": true,
                "acceptedNetworks": [],
                "mints": [
                  {"network": "mainnet", "url": "https://scruple.grownostr.org", "federationId": null}
                ]
              }
            }
            """.trimIndent()
        ).jsonObject
        val legacyCfg = api.parseAppConfig(legacyMainnetJson, "https://talk.scruple.money")
        assertTrue(legacyCfg.ecash.enabled)
        assertTrue(legacyCfg.isMainnetEcashEnabled)
        assertEquals(listOf("mainnet"), legacyCfg.ecash.acceptedNetworks)

        // Direct construction with mixed acceptedNetworks must not pass isMainnetEcashEnabled
        val manualMixedCfg = com.scroop.app.repo.ForumAppConfig(
            ecash = com.scroop.app.repo.ForumEcashConfig(
                enabled = true,
                acceptedNetworks = listOf("mainnet", "testnet4"),
                mints = listOf(com.scroop.app.repo.ForumEcashMintInfo("mainnet", "https://scruple.grownostr.org", null))
            )
        )
        assertFalse(manualMixedCfg.isMainnetEcashEnabled)

        // Admission token validator enforces configured mainnet federation, bearer-only, and amount
        val mainnetFed = "927995125a1100a2e1ee6d56d048632008d18a52911047bec85b2f7ffbf0f9f5"
        val untrustedFed = "fb6ad303".padEnd(64, '0')
        assertNull(
            ForumApiClient.validateMainnetAdmissionToken(
                config = cfg,
                tokenFedId = mainnetFed,
                tokenGatewayUrl = "https://scruple.grownostr.org",
                tokenAmountGrains = 5_000L,
                hasP2pk = false,
                hasHtlc = false
            )
        )
        // Untrusted/testnet federation rejected even if gateway URL has no "testnet" substring
        assertNotNull(
            ForumApiClient.validateMainnetAdmissionToken(
                config = cfg,
                tokenFedId = untrustedFed,
                tokenGatewayUrl = "https://scruple.grownostr.org",
                tokenAmountGrains = 5_000L,
                hasP2pk = false,
                hasHtlc = false
            )
        )
        // Cold-start server (federationId == null): matches normalized URL, and wallet federation cross-check rejects mismatch
        assertNull(
            ForumApiClient.validateMainnetAdmissionToken(
                config = legacyCfg,
                tokenFedId = mainnetFed,
                tokenGatewayUrl = "https://scruple.grownostr.org:443/",
                tokenAmountGrains = 5_000L,
                hasP2pk = false,
                hasHtlc = false
            )
        )
        assertNotNull(
            ForumApiClient.validateMainnetAdmissionToken(
                config = legacyCfg,
                tokenFedId = untrustedFed,
                tokenGatewayUrl = "https://scruple.grownostr.org",
                tokenAmountGrains = 5_000L,
                hasP2pk = false,
                hasHtlc = false,
                walletFedIdByUrl = mapOf("https://scruple.grownostr.org" to mainnetFed)
            )
        )
        // Locked & underpaid tokens rejected
        assertNotNull(
            ForumApiClient.validateMainnetAdmissionToken(
                config = cfg,
                tokenFedId = mainnetFed,
                tokenGatewayUrl = "https://scruple.grownostr.org",
                tokenAmountGrains = 5_000L,
                hasP2pk = true,
                hasHtlc = false
            )
        )
        assertNotNull(
            ForumApiClient.validateMainnetAdmissionToken(
                config = cfg,
                tokenFedId = mainnetFed,
                tokenGatewayUrl = "https://scruple.grownostr.org",
                tokenAmountGrains = 4_999L,
                hasP2pk = false,
                hasHtlc = false
            )
        )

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
