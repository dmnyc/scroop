package com.scroop.app.nostr

import money.scruple.ecash.Grains
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.TokenLockInfo
import money.scruple.ecash.TokenNoteInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-codec tests for Scruple Tips (`kind:9322`): tag building, tolerant parsing,
 * Mode-1 offline validation, claimable-amount filtering and the (fed_id, tree_id,
 * leaf_index) dedupe keys. Token decoding itself is a native SDK call and is not
 * exercised here — tests hand-construct [TokenInfo] instead.
 */
class NipScrupleTipsTest {

    private val fedId = "a".repeat(64)
    private val recipient = "b".repeat(64)
    private val sender = "c".repeat(64)
    private val scruplePk = "01".repeat(83) // SQIsign R3 L1 pubkey = 166 hex chars

    private fun event(tags: List<List<String>>, content: String = "gm") = NostrEvent(
        id = "d".repeat(64), pubkey = sender, created_at = 1_700_000_000L,
        kind = NipScrupleTips.KIND, tags = tags, content = content, sig = "s"
    )

    private fun p2pkNote(
        treeId: Int,
        leafIndex: Long,
        amount: Long,
        locktime: Long = 0L,
        receiverPk: String = scruplePk,
        commitmentHex: String = "",
        nullifierHex: String = ""
    ) = TokenNoteInfo(
        treeId = treeId,
        leafIndex = leafIndex,
        amount = Grains.of(amount),
        lock = TokenLockInfo.P2pk(receiverPk, locktime, ""),
        commitmentHex = commitmentHex,
        nullifierHex = nullifierHex
    )

    private fun tokenInfo(notes: List<TokenNoteInfo>, fed: String = fedId) = TokenInfo(
        version = 4, suiteId = 0, federationId = fed, gatewayUrl = "https://scruple.grownostr.org",
        memo = "", totalAmount = Grains.of(notes.sumOf { it.amount.value }),
        noteCount = notes.size, notes = notes
    )

    @Test
    fun `buildTags emits scash p u amount and lowercases ids`() {
        val tags = NipScrupleTips.buildTags(
            token = " scashA1abc ", recipientPubkey = recipient.uppercase(),
            fedId = fedId.uppercase(), fedUrl = "https://scruple.grownostr.org/",
            amountGrains = 100_000_000L, targetEventId = "e".repeat(64).uppercase(),
            targetRelayHint = "wss://relay.damus.io", targetKind = 1
        )
        assertEquals("scashA1abc", tags.first { it[0] == "scash" }[1])
        assertEquals(recipient, tags.first { it[0] == "p" }[1])
        val u = tags.first { it[0] == "u" }
        assertEquals(fedId, u[1])
        assertEquals("https://scruple.grownostr.org", u[2])
        assertEquals("100000000", tags.first { it[0] == "amount" }[1])
        val e = tags.first { it[0] == "e" }
        assertEquals("e".repeat(64), e[1])
        assertEquals("wss://relay.damus.io", e[2])
        assertEquals("1", tags.first { it[0] == "k" }[1])
    }

    @Test
    fun `buildTags omits url when absent and target tags when untipped`() {
        val tags = NipScrupleTips.buildTags(
            token = "scashA1x", recipientPubkey = recipient,
            fedId = fedId, fedUrl = null, amountGrains = 1L
        )
        assertEquals(listOf("u", fedId), tags.first { it[0] == "u" })
        assertNull(tags.firstOrNull { it[0] == "e" })
        assertNull(tags.firstOrNull { it[0] == "a" })
        assertNull(tags.firstOrNull { it[0] == "k" })
    }

    @Test
    fun `parse round-trips a full tip and rejects malformed events`() {
        val tags = NipScrupleTips.buildTags(
            token = "scashA1token", recipientPubkey = recipient, fedId = fedId,
            fedUrl = "https://testmint.scruple.money", amountGrains = 5_000L,
            targetEventId = "e".repeat(64), targetKind = 1
        )
        val tip = NipScrupleTips.parse(event(tags))
        assertNotNull(tip)
        assertEquals("scashA1token", tip!!.token)
        assertEquals(recipient, tip.recipientPubkey)
        assertEquals(fedId, tip.fedId)
        assertEquals("https://testmint.scruple.money", tip.fedUrl)
        assertEquals(5_000L, tip.amountGrains)
        assertEquals("e".repeat(64), tip.targetEventId)
        assertEquals(1, tip.targetKind)
        assertEquals("gm", tip.message)

        // Missing scash tag, bad p tag, wrong kind all parse to null.
        assertNull(NipScrupleTips.parse(event(tags.filterNot { it[0] == "scash" })))
        assertNull(NipScrupleTips.parse(event(tags.map { if (it[0] == "p") listOf("p", "nope") else it })))
        assertNull(
            NipScrupleTips.parse(
                event(tags).copy(kind = 1)
            )
        )
    }

    @Test
    fun `validateForRecipient enforces fed match, joined set and P2PK lock`() {
        val tip = NipScrupleTips.parse(
            event(NipScrupleTips.buildTags("scashA1t", recipient, fedId, null, 3L))
        )!!
        val good = tokenInfo(listOf(p2pkNote(3, 0, 1L), p2pkNote(3, 1, 2L)))

        assertEquals(good, NipScrupleTips.validateForRecipient(tip, good, scruplePk.uppercase(), setOf(fedId)))
        // Federation mismatch between token and u tag.
        assertNull(NipScrupleTips.validateForRecipient(tip, tokenInfo(good.notes, fed = "f".repeat(64)), scruplePk, setOf(fedId)))
        // Federation not joined.
        assertNull(NipScrupleTips.validateForRecipient(tip, good, scruplePk, emptySet()))
        // A bearer note is not claimable by this recipient.
        val bearer = tokenInfo(listOf(p2pkNote(3, 0, 1L), TokenNoteInfo(3, 1, Grains.of(2L), TokenLockInfo.Bearer)))
        assertNull(NipScrupleTips.validateForRecipient(tip, bearer, scruplePk, setOf(fedId)))
        // Locked to someone else's SQIsign key.
        val other = tokenInfo(listOf(p2pkNote(3, 0, 1L)).map {
            TokenNoteInfo(it.treeId, it.leafIndex, it.amount, TokenLockInfo.P2pk("ff".repeat(83), 0L, ""))
        })
        assertNull(NipScrupleTips.validateForRecipient(tip, other, scruplePk, setOf(fedId)))
        // Empty token.
        assertNull(NipScrupleTips.validateForRecipient(tip, tokenInfo(emptyList()), scruplePk, setOf(fedId)))
    }

    @Test
    fun `claimableGrains excludes locktime notes`() {
        val info = tokenInfo(
            listOf(
                p2pkNote(3, 0, 100L),
                p2pkNote(3, 1, 50L, locktime = 1_800_000_000L),
                p2pkNote(3, 2, 25L)
            )
        )
        assertEquals(125L, NipScrupleTips.claimableGrains(info))
    }

    @Test
    fun `noteKeys produce fed-tree-leaf dedupe keys`() {
        val info = tokenInfo(listOf(p2pkNote(3, 7, 1L), p2pkNote(4, 0, 2L)))
        assertEquals(listOf("$fedId:3:7", "$fedId:4:0"), NipScrupleTips.noteKeys(fedId, info))
    }

    @Test
    fun `targets matches e and a tags case-insensitively for event ids`() {
        val tip = NipScrupleTips.parse(
            event(
                NipScrupleTips.buildTags(
                    "scashA1t", recipient, fedId, null, 1L,
                    targetEventId = "e".repeat(64), targetATag = "30023:$sender:post"
                )
            )
        )!!
        assertTrue(NipScrupleTips.targets(tip, eventId = "E".repeat(64)))
        assertTrue(NipScrupleTips.targets(tip, aTag = "30023:$sender:post"))
        assertFalse(NipScrupleTips.targets(tip, eventId = "f".repeat(64)))
        assertFalse(NipScrupleTips.targets(tip))
    }

    @Test
    fun `ProfileData supportsScrupleTips requires both scruple_pk and advertised mint`() {
        val base = ProfileData(
            pubkey = recipient, name = "alice", displayName = null, about = null,
            picture = null, banner = null, nip05 = null, lud16 = null, updatedAt = 1L
        )
        assertFalse(base.supportsScrupleTips)
        assertFalse(base.copy(scruplePk = scruplePk).supportsScrupleTips)
        assertFalse(
            base.copy(scrupleMints = listOf(ScrupleMintEntry(fedId, "https://testmint.scruple.money"))).supportsScrupleTips
        )
        assertTrue(
            base.copy(
                scruplePk = scruplePk,
                scrupleMints = listOf(ScrupleMintEntry(fedId, "https://testmint.scruple.money"))
            ).supportsScrupleTips
        )
    }

    @Test
    fun `formatGrainsCompact formats unitless compact grain totals cleanly`() {
        assertEquals("1", com.scroop.app.repo.scruple.formatGrainsCompact(1L))
        assertEquals("500", com.scroop.app.repo.scruple.formatGrainsCompact(500L))
        assertEquals("1k", com.scroop.app.repo.scruple.formatGrainsCompact(1_000L))
        assertEquals("1.5k", com.scroop.app.repo.scruple.formatGrainsCompact(1_500L))
        assertEquals("100k", com.scroop.app.repo.scruple.formatGrainsCompact(100_000L))
        assertEquals("1M", com.scroop.app.repo.scruple.formatGrainsCompact(1_000_000L))
        assertEquals("2.5M", com.scroop.app.repo.scruple.formatGrainsCompact(2_500_000L))
        assertEquals("1B", com.scroop.app.repo.scruple.formatGrainsCompact(1_000_000_000L))
    }

    @Test
    fun `formatGrainsShort formats compact grain totals cleanly`() {
        assertEquals("1 gr", com.scroop.app.repo.scruple.formatGrainsShort(1L))
        assertEquals("500 gr", com.scroop.app.repo.scruple.formatGrainsShort(500L))
        assertEquals("1k gr", com.scroop.app.repo.scruple.formatGrainsShort(1_000L))
        assertEquals("1.5k gr", com.scroop.app.repo.scruple.formatGrainsShort(1_500L))
        assertEquals("100k gr", com.scroop.app.repo.scruple.formatGrainsShort(100_000L))
        assertEquals("1M gr", com.scroop.app.repo.scruple.formatGrainsShort(1_000_000L))
        assertEquals("2.5M gr", com.scroop.app.repo.scruple.formatGrainsShort(2_500_000L))
    }

    @Test
    fun `collectVerifiedGrains sums authoritative amounts, dedupes notes, and rejects invalid tokens`() {
        val tip1 = NipScrupleTips.parse(
            event(NipScrupleTips.buildTags("scashA1a", recipient, fedId, null, 999_999L, targetEventId = "e".repeat(64)))
        )!!
        val tip2 = NipScrupleTips.parse(
            event(NipScrupleTips.buildTags("scashA1b", recipient, fedId, null, 1L, targetEventId = "e".repeat(64)))
        )!!
        val profile = ProfileData(
            pubkey = recipient, name = "alice", displayName = null, about = null,
            picture = null, banner = null, nip05 = null, lud16 = null,
            scruplePk = scruplePk,
            scrupleMints = listOf(ScrupleMintEntry(fedId, "https://testmint.scruple.money")),
            updatedAt = 1L
        )
        val seen = mutableSetOf<String>()

        // Authoritative token amount (150) wins over informational amount tag (999_999).
        val first = NipScrupleTips.collectVerifiedGrains(
            tip1, tokenInfo(listOf(p2pkNote(3, 1, 100L), p2pkNote(3, 2, 50L))), profile, seen
        )
        assertEquals(150L, first)

        // Replaying note (3, 1) alongside a fresh note (3, 3) only counts the fresh note.
        val second = NipScrupleTips.collectVerifiedGrains(
            tip2, tokenInfo(listOf(p2pkNote(3, 1, 100L), p2pkNote(3, 3, 250L))), profile, seen
        )
        assertEquals(250L, second)

        // Bearer token or wrong recipient key is rejected (0 grains).
        val bearer = NipScrupleTips.collectVerifiedGrains(
            tip2, tokenInfo(listOf(TokenNoteInfo(3, 4, Grains.of(500L), TokenLockInfo.Bearer))), profile, seen
        )
        assertEquals(0L, bearer)
        val wrongKey = NipScrupleTips.collectVerifiedGrains(
            tip2,
            tokenInfo(listOf(TokenNoteInfo(3, 5, Grains.of(500L), TokenLockInfo.P2pk("ff".repeat(83), 0L, "")))),
            profile,
            seen
        )
        assertEquals(0L, wrongKey)
    }

    @Test
    fun `kind 10022 config round-trips pubkey, pubkey_prev, mints, and relays`() {
        val oldPk = "02".repeat(83)
        val mint1 = ScrupleMintEntry(fedId, "https://testmint.scruple.money")
        val mint2 = ScrupleMintEntry("e".repeat(64), "https://mint2.scruple.money/")
        val tags = NipScrupleTips.buildConfigTags(
            pubkey = scruplePk.uppercase(),
            mints = listOf(mint1, mint2),
            prevPubkeys = listOf(oldPk.uppercase(), scruplePk),
            relays = listOf("wss://relay.damus.io/", "wss://nos.lol")
        )
        val cfgEvent = NostrEvent(
            id = "1".repeat(64),
            pubkey = recipient,
            created_at = 1_800_000_000L,
            kind = NipScrupleTips.KIND_CONFIG,
            tags = tags,
            content = "",
            sig = "s"
        )
        val parsed = NipScrupleTips.parseConfig(cfgEvent)
        assertNotNull(parsed)
        assertEquals(scruplePk, parsed!!.pubkey)
        assertEquals(listOf(oldPk), parsed.prevPubkeys)
        assertEquals(2, parsed.mints.size)
        assertEquals("https://mint2.scruple.money", parsed.mints[1].url)
        assertEquals(listOf("wss://relay.damus.io", "wss://nos.lol"), parsed.relays)
        assertTrue(NipScrupleTips.matchesConfig(cfgEvent, scruplePk, listOf(mint2, mint1), listOf(oldPk), listOf("wss://nos.lol", "wss://relay.damus.io")))
    }

    @Test
    fun `validateForRecipient and collectVerifiedGrains accept rotated pubkey_prev keys`() {
        val oldPk = "02".repeat(83)
        val tip = NipScrupleTips.parse(
            event(NipScrupleTips.buildTags("scashA1old", recipient, fedId, null, 42L, targetEventId = "e".repeat(64)))
        )!!
        val oldNote = p2pkNote(0, 1, 42L, receiverPk = oldPk, commitmentHex = "11".repeat(32))
        val profile = ProfileData(
            pubkey = recipient, name = "alice", displayName = null, about = null,
            picture = null, banner = null, nip05 = null, lud16 = null,
            scruplePk = scruplePk,
            scruplePrevPks = listOf(oldPk),
            scrupleMints = listOf(ScrupleMintEntry(fedId, "https://testmint.scruple.money")),
            updatedAt = 1L
        )
        assertNotNull(NipScrupleTips.validateForRecipient(tip, tokenInfo(listOf(oldNote)), profile.allScruplePks, setOf(fedId)))
        assertEquals(42L, NipScrupleTips.collectVerifiedGrains(tip, tokenInfo(listOf(oldNote)), profile, mutableSetOf()))
    }

    @Test
    fun `cm deduplication prevents leaf-index shadowing and altered leaf-index inflation`() {
        val cmFake = "10".repeat(32)
        val cmReal = "20".repeat(32)
        val nfReal = "30".repeat(32)
        val profile = ProfileData(
            pubkey = recipient, name = "alice", displayName = null, about = null,
            picture = null, banner = null, nip05 = null, lud16 = null,
            scruplePk = scruplePk,
            scrupleMints = listOf(ScrupleMintEntry(fedId, "https://testmint.scruple.money")),
            updatedAt = 1L
        )
        val tipFake = NipScrupleTips.parse(
            event(NipScrupleTips.buildTags("scashA1fake", recipient, fedId, null, 1L, targetEventId = "e".repeat(64)))
        )!!
        val tipReal = NipScrupleTips.parse(
            event(NipScrupleTips.buildTags("scashA1real", recipient, fedId, null, 5000L, targetEventId = "e".repeat(64)))
        )!!
        val seen = mutableSetOf<String>()

        // Attacker posts a fake note claiming leaf_index = 42 first.
        val fakeGrains = NipScrupleTips.collectVerifiedGrains(
            tipFake, tokenInfo(listOf(p2pkNote(0, 42, 1L, commitmentHex = cmFake))), profile, seen
        )
        assertEquals(1L, fakeGrains)

        // Real tip at the SAME leaf_index = 42 has a different cm and is NOT shadowed!
        val realGrains = NipScrupleTips.collectVerifiedGrains(
            tipReal, tokenInfo(listOf(p2pkNote(0, 42, 5000L, commitmentHex = cmReal, nullifierHex = nfReal))), profile, seen
        )
        assertEquals(5000L, realGrains)

        // Re-posting the real note with a forged leaf_index = 99 still has the same cm -> deduped (0)!
        val inflated = NipScrupleTips.collectVerifiedGrains(
            tipReal, tokenInfo(listOf(p2pkNote(0, 99, 5000L, commitmentHex = cmReal, nullifierHex = nfReal))), profile, seen
        )
        assertEquals(0L, inflated)

        // claimKeys prefers nullifier nf over cm/leaf_index.
        assertEquals(
            listOf("nf:$nfReal"),
            NipScrupleTips.claimKeys(fedId, tokenInfo(listOf(p2pkNote(0, 42, 5000L, commitmentHex = cmReal, nullifierHex = nfReal))))
        )
    }

    @Test
    fun `salt tag round-trips and context attribution rejects mismatched salt`() {
        val salt = "ab".repeat(32)
        val tags = NipScrupleTips.buildTags(
            token = "scashA1ctx", recipientPubkey = recipient, fedId = fedId,
            fedUrl = null, amountGrains = 100L, targetEventId = "e".repeat(64), salt = salt
        )
        val tip = NipScrupleTips.parse(event(tags))!!
        assertEquals(salt, tip.salt)

        // Malformed salt tag must fail parsing.
        assertNull(NipScrupleTips.parse(event(tags.map { if (it[0] == "salt") listOf("salt", "nothex") else it })))

        val profile = ProfileData(
            pubkey = recipient, name = "alice", displayName = null, about = null,
            picture = null, banner = null, nip05 = null, lud16 = null,
            scruplePk = scruplePk,
            scrupleMints = listOf(ScrupleMintEntry(fedId, "https://testmint.scruple.money")),
            updatedAt = 1L
        )
        val note = tokenInfo(listOf(p2pkNote(0, 1, 100L, commitmentHex = "44".repeat(32))))
        val fakeBlake3: (ByteArray) -> String = { "99".repeat(32) }

        // Rejected when verifier returns false (stolen/copied tip under wrong pubkey or post).
        assertEquals(
            0L,
            NipScrupleTips.collectVerifiedGrains(
                tip, note, profile, mutableSetOf(),
                contextVerifier = { _, _, _ -> false },
                blake3Fn = fakeBlake3
            )
        )
        // Accepted when verifier confirms context_hash + salt matches secret.
        assertEquals(
            100L,
            NipScrupleTips.collectVerifiedGrains(
                tip, note, profile, mutableSetOf(),
                contextVerifier = { _, ctx, s -> ctx == "99".repeat(32) && s == salt },
                blake3Fn = fakeBlake3
            )
        )
    }

    @Test
    fun `collectVerifiedTip ignores locktime notes and prefers salt-attributed event on cm collision`() {
        val cm = "55".repeat(32)
        val cmLock = "66".repeat(32)
        val salt = "cd".repeat(32)
        val targetId = "e".repeat(64)
        val config = NipScrupleTips.ScrupleTipConfig(
            pubkey = scruplePk,
            mints = listOf(ScrupleMintEntry(fedId, "https://scruple.grownostr.org")),
            relays = listOf("wss://relay.damus.io"),
            updatedAt = 1_800_000_000L
        )
        val noteWithLocktime = tokenInfo(
            listOf(
                p2pkNote(0, 1, 500L, locktime = 0L, commitmentHex = cm),
                p2pkNote(0, 2, 9_000L, locktime = 1_900_000_000L, commitmentHex = cmLock)
            )
        )
        val unattributedEvent = event(
            NipScrupleTips.buildTags("scashA1copy", recipient, fedId, null, 500L, targetEventId = targetId)
        ).copy(id = "1".repeat(64), pubkey = "2".repeat(64))
        val attributedEvent = event(
            NipScrupleTips.buildTags("scashA1real", recipient, fedId, null, 500L, targetEventId = targetId, salt = salt)
        ).copy(id = "3".repeat(64), pubkey = sender)

        val unattributedTip = NipScrupleTips.parse(unattributedEvent)!!
        val attributedTip = NipScrupleTips.parse(attributedEvent)!!
        val counted = mutableMapOf<String, NipScrupleTips.CountedNoteRecord>()
        val fakeBlake3: (ByteArray) -> String = { "aa".repeat(32) }

        // Validates directly against kind:10022 config even when kind:0 ProfileData is null,
        // and excludes the refundable locktime > 0 note (9,000 grains).
        val first = NipScrupleTips.collectVerifiedTip(
            tip = unattributedTip,
            info = noteWithLocktime,
            recipientConfig = config,
            recipientProfile = null,
            countedNotesByCm = counted,
            contextVerifier = { _, _, _ -> true },
            blake3Fn = fakeBlake3
        )
        assertEquals(500L, first.addedGrains)
        assertEquals(500L, first.displayGrains)
        assertTrue(first.supersededEventIds.isEmpty())

        // Real sender's salt-attributed event arrives later with the same cm:
        // does not double-count grains, supersedes the unattributed copy, and takes credit.
        val second = NipScrupleTips.collectVerifiedTip(
            tip = attributedTip,
            info = noteWithLocktime,
            recipientConfig = config,
            recipientProfile = null,
            countedNotesByCm = counted,
            contextVerifier = { _, ctx, s -> ctx == "aa".repeat(32) && s == salt },
            blake3Fn = fakeBlake3
        )
        assertEquals(0L, second.addedGrains)
        assertEquals(500L, second.displayGrains)
        assertEquals(setOf(unattributedEvent.id), second.supersededEventIds)

        // Another unattributed copy arriving after the attributed event is ignored.
        val third = NipScrupleTips.collectVerifiedTip(
            tip = unattributedTip.copy(eventId = "4".repeat(64)),
            info = noteWithLocktime,
            recipientConfig = config,
            recipientProfile = null,
            countedNotesByCm = counted,
            contextVerifier = { _, _, _ -> true },
            blake3Fn = fakeBlake3
        )
        assertEquals(0L, third.addedGrains)
        assertEquals(0L, third.displayGrains)
        assertTrue(third.supersededEventIds.isEmpty())
    }

    @Test
    fun `parseConfig accepts onion gateway urls with ports and rejects clearnet http`() {
        val onionMint = listOf("mint", fedId, "http://scruplemint1234567890.onion:3338/")
        val badClearnetMint = listOf("mint", "f".repeat(64), "http://insecure.example.com")
        val cfgEvent = NostrEvent(
            id = "9".repeat(64),
            pubkey = recipient,
            created_at = 1_800_000_000L,
            kind = NipScrupleTips.KIND_CONFIG,
            tags = listOf(listOf("pubkey", scruplePk), onionMint, badClearnetMint),
            content = "",
            sig = "s"
        )
        val parsed = NipScrupleTips.parseConfig(cfgEvent)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.mints.size)
        assertEquals("http://scruplemint1234567890.onion:3338", parsed.mints[0].url)
    }

    @Test
    fun `ScrupleRepository defaults to mainnet and scruple grownostr mint`() {
        assertEquals(
            money.scruple.ecash.ScrupleNetwork.MAINNET,
            com.scroop.app.repo.scruple.ScrupleRepository.NETWORK
        )
        assertEquals(
            "https://scruple.grownostr.org",
            com.scroop.app.repo.scruple.ScrupleRepository.DEFAULT_FEDERATION_URL
        )
    }
}
