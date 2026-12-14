package com.scroop.app.nostr

import com.scroop.app.relay.RelayConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrupleProfileTest {

    private val pk = "ab".repeat(83) // 166 hex chars (83-byte SQIsign Round-3 L1 pubkey)
    private val fed1 = ScrupleMintEntry("1".repeat(64), "https://testmint.scruple.money")
    private val fed2 = ScrupleMintEntry("2".repeat(64), "https://mint2.scruple.money")

    @Test
    fun `default indexer relays include damus, primal, and nos lol`() {
        val indexers = RelayConfig.DEFAULT_INDEXER_RELAYS
        assertTrue("Expected wss://relay.damus.io in DEFAULT_INDEXER_RELAYS", "wss://relay.damus.io" in indexers)
        assertTrue("Expected wss://relay.primal.net in DEFAULT_INDEXER_RELAYS", "wss://relay.primal.net" in indexers)
        assertTrue("Expected wss://nos.lol in DEFAULT_INDEXER_RELAYS", "wss://nos.lol" in indexers)
    }

    @Test
    fun `mergeScrupleFields preserves existing raw JSON including unknown fields`() {
        val existing = """{"name":"alice","about":"hi","lud16":"alice@example.com","custom_field":"keep-me","scruple_pk":"deadbeef"}"""
        val merged = ProfileData.mergeScrupleFields(
            existingRawJson = existing,
            fallbackProfile = null,
            scruplePk = pk,
            scrupleMints = listOf(fed1)
        )
        val obj = Json.parseToJsonElement(merged).jsonObject
        assertEquals("alice", obj["name"]?.jsonPrimitive?.content)
        assertEquals("hi", obj["about"]?.jsonPrimitive?.content)
        assertEquals("alice@example.com", obj["lud16"]?.jsonPrimitive?.content)
        assertEquals("keep-me", obj["custom_field"]?.jsonPrimitive?.content)

        val parsed = ProfileData.fromEvent(
            NostrEvent(
                id = "0".repeat(64),
                pubkey = "f".repeat(64),
                created_at = 1_700_000_000L,
                kind = 0,
                tags = emptyList(),
                content = merged,
                sig = "s"
            )
        )!!
        assertEquals(pk, parsed.scruplePk)
        assertEquals(listOf(fed1), parsed.scrupleMints)
        assertTrue(parsed.supportsScrupleTips)
    }

    @Test
    fun `mergeScrupleFields falls back to cached ProfileData when raw JSON is missing`() {
        val cached = ProfileData(
            pubkey = "f".repeat(64),
            name = "bob",
            displayName = "Bob",
            about = "bio",
            picture = "https://example.com/pic.png",
            banner = null,
            nip05 = "bob@example.com",
            lud16 = "bob@walletofsatoshi.com",
            clinkOffer = "noffer1abc",
            updatedAt = 1_700_000_000L
        )
        val merged = ProfileData.mergeScrupleFields(
            existingRawJson = null,
            fallbackProfile = cached,
            scruplePk = pk,
            scrupleMints = listOf(fed1, fed2)
        )
        val parsed = ProfileData.fromEvent(
            NostrEvent(
                id = "0".repeat(64),
                pubkey = cached.pubkey,
                created_at = 1_700_000_001L,
                kind = 0,
                tags = emptyList(),
                content = merged,
                sig = "s"
            )
        )!!
        assertEquals("bob", parsed.name)
        assertEquals("Bob", parsed.displayName)
        assertEquals("bob@walletofsatoshi.com", parsed.lud16)
        assertEquals("noffer1abc", parsed.clinkOffer)
        assertEquals(pk, parsed.scruplePk)
        assertEquals(listOf(fed1, fed2), parsed.scrupleMints)
        assertTrue(parsed.supportsScrupleTips)
    }

    @Test
    fun `matchesScrupleAdvertisement rejects missing or changed mints even when scruple_pk matches`() {
        val pkOnly = """{"name":"alice","scruple_pk":"$pk"}"""
        assertFalse(ProfileData.matchesScrupleAdvertisement(pkOnly, pk, listOf(fed1)))

        val singleMint = ProfileData.mergeScrupleFields(
            existingRawJson = """{"name":"alice"}""",
            fallbackProfile = null,
            scruplePk = pk,
            scrupleMints = listOf(fed1)
        )
        assertTrue(ProfileData.matchesScrupleAdvertisement(singleMint, pk, listOf(fed1)))
        // Different mint set must trigger a republish
        assertFalse(ProfileData.matchesScrupleAdvertisement(singleMint, pk, listOf(fed1, fed2)))

        // Order-independent and trailing-slash tolerant match
        val twoMints = ProfileData.mergeScrupleFields(
            existingRawJson = """{"name":"alice"}""",
            fallbackProfile = null,
            scruplePk = pk,
            scrupleMints = listOf(fed2, ScrupleMintEntry(fed1.fedId.uppercase(), "${fed1.url}/"))
        )
        assertTrue(ProfileData.matchesScrupleAdvertisement(twoMints, pk, listOf(fed1, fed2)))
    }

    @Test
    fun `FlatNotificationItem distinguishes Scruple tips from Lightning zaps`() {
        val lnZap = FlatNotificationItem(
            id = "zap:1",
            type = NotificationType.ZAP,
            actorPubkey = "a".repeat(64),
            referencedEventId = "b".repeat(64),
            timestamp = 1_700_000_000L,
            zapSats = 21L
        )
        assertFalse(lnZap.isScrupleTip)

        val scrupleTip = FlatNotificationItem(
            id = "scrupletip:2",
            type = NotificationType.ZAP,
            actorPubkey = "a".repeat(64),
            referencedEventId = "b".repeat(64),
            timestamp = 1_700_000_001L,
            scrupleGrains = 100_000L,
            scrupleTipEventId = "2".repeat(64),
            scrupleToken = "scashA1token",
            scrupleFedId = fed1.fedId,
            scrupleFedUrl = fed1.url
        )
        assertTrue(scrupleTip.isScrupleTip)
    }

    @Test
    fun `ProfileData withScrupleTipConfig overlays kind 10022 without mutating kind 0 fields`() {
        val oldPk = "cd".repeat(83)
        val base = ProfileData(
            pubkey = "f".repeat(64),
            name = "alice",
            displayName = "Alice",
            about = "bio",
            picture = null,
            banner = null,
            nip05 = null,
            lud16 = "alice@example.com",
            updatedAt = 1_700_000_000L
        )
        val cfg = NipScrupleTips.ScrupleTipConfig(
            pubkey = pk,
            prevPubkeys = listOf(oldPk),
            mints = listOf(fed1, fed2),
            relays = listOf("wss://relay.damus.io"),
            updatedAt = 1_800_000_000L
        )
        val merged = base.withScrupleTipConfig(cfg)
        assertEquals("alice", merged.name)
        assertEquals("alice@example.com", merged.lud16)
        assertEquals(pk, merged.scruplePk)
        assertEquals(listOf(oldPk), merged.scruplePrevPks)
        assertEquals(setOf(pk, oldPk), merged.allScruplePks)
        assertEquals(listOf(fed1, fed2), merged.scrupleMints)
        assertEquals(listOf("wss://relay.damus.io"), merged.scrupleRelays)
        assertTrue(merged.supportsScrupleTips)
    }
}
