package com.scroop.app.repo

import com.scroop.app.nostr.FlatNotificationItem
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NotificationGroup
import com.scroop.app.nostr.NotificationType
import com.scroop.app.nostr.ScrupleMintEntry
import money.scruple.ecash.Grains
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.TokenLockInfo
import money.scruple.ecash.TokenNoteInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for NIP-XX (`kind:9322`) Scruple Tip notification validation, authoritative
 * decoded-token amount extraction, and `cm` deduplication / `salt`-attribution superseding.
 */
class ScrupleTipNotificationTest {

    private val fedId = "a".repeat(64)
    private val recipient = "b".repeat(64)
    private val sender = "c".repeat(64)
    private val attacker = "9".repeat(64)
    private val targetEventId = "e".repeat(64)
    private val activePk = "01".repeat(83)
    private val prevPk = "02".repeat(83)
    private val otherPk = "ff".repeat(83)
    private val fakeBlake3: (ByteArray) -> String = { "aa".repeat(32) }

    private val recipientConfig = NipScrupleTips.ScrupleTipConfig(
        pubkey = activePk,
        prevPubkeys = listOf(prevPk),
        mints = listOf(ScrupleMintEntry(fedId, "https://scruple.grownostr.org")),
        relays = listOf("wss://relay.damus.io"),
        updatedAt = 1_800_000_000L
    )

    private fun p2pkNote(
        amount: Long,
        commitmentHex: String,
        locktime: Long = 0L,
        receiverPk: String = activePk,
        leafIndex: Long = 1L
    ) = TokenNoteInfo(
        treeId = 0,
        leafIndex = leafIndex,
        amount = Grains.of(amount),
        lock = TokenLockInfo.P2pk(receiverPk, locktime, ""),
        commitmentHex = commitmentHex,
        nullifierHex = ""
    )

    private fun tokenInfo(notes: List<TokenNoteInfo>, fed: String = fedId) = TokenInfo(
        version = 1,
        suiteId = 1,
        federationId = fed,
        gatewayUrl = "https://scruple.grownostr.org",
        memo = "",
        totalAmount = Grains.of(notes.sumOf { it.amount.value }),
        noteCount = notes.size,
        notes = notes
    )

    private fun tipEvent(
        id: String,
        senderPubkey: String = sender,
        token: String = "scashA1valid",
        fed: String = fedId,
        amountTag: Long? = 500L,
        targetId: String? = targetEventId,
        salt: String? = null,
        createdAt: Long = 1_800_000_100L,
        content: String = "nice post"
    ): NostrEvent {
        val tags = mutableListOf(
            listOf("scash", token),
            listOf("p", recipient),
            listOf("u", fed, "https://scruple.grownostr.org")
        )
        if (salt != null) tags.add(listOf("salt", salt))
        if (amountTag != null) tags.add(listOf("amount", amountTag.toString()))
        if (targetId != null) tags.add(listOf("e", targetId))
        return NostrEvent(
            id = id,
            pubkey = senderPubkey,
            created_at = createdAt,
            kind = NipScrupleTips.KIND,
            tags = tags,
            content = content,
            sig = "s"
        )
    }

    @Test
    fun `omitted amount tag uses decoded scash token amount`() {
        val ev = tipEvent(id = "1".repeat(64), amountTag = null)
        val info = tokenInfo(listOf(p2pkNote(750L, commitmentHex = "11".repeat(32))))

        val pre = prevalidateScrupleTipEvent(
            event = ev,
            myPubkey = recipient,
            tokenInspector = { info },
            contextVerifier = { _, _, _ -> true },
            blake3Fn = fakeBlake3
        )
        assertNotNull(pre)

        val counted = mutableMapOf<String, NipScrupleTips.CountedNoteRecord>()
        val groupMap = mutableMapOf<String, NotificationGroup>()
        val zapEventIds = mutableMapOf<String, MutableSet<String>>()
        val flatItems = mutableListOf<FlatNotificationItem>()
        val flatItemIds = mutableSetOf<String>()

        val merged = mergeValidatedScrupleTipLocked(
            event = ev,
            tip = pre!!.first,
            info = pre.second,
            recipientConfig = recipientConfig,
            recipientProfile = null,
            countedNotesByCm = counted,
            groupMap = groupMap,
            zapEventIdsByGroup = zapEventIds,
            flatItems = flatItems,
            flatItemIds = flatItemIds,
            contextVerifier = { _, _, _ -> true },
            blake3Fn = fakeBlake3
        )

        assertTrue(merged)
        assertEquals(1, flatItems.size)
        assertEquals(750L, flatItems[0].scrupleGrains)
        assertEquals(NotificationType.ZAP, flatItems[0].type)
    }

    @Test
    fun `forged amount tag is ignored in favor of decoded locktime-zero note sum`() {
        val ev = tipEvent(id = "2".repeat(64), amountTag = 999_999_999L)
        val info = tokenInfo(
            listOf(
                p2pkNote(120L, commitmentHex = "21".repeat(32), locktime = 0L, leafIndex = 1L),
                p2pkNote(80L, commitmentHex = "22".repeat(32), locktime = 0L, leafIndex = 2L),
                // Refundable locktime > 0 note must be excluded per NIP-XX Appendix E step 5.
                p2pkNote(50_000L, commitmentHex = "23".repeat(32), locktime = 1_900_000_000L, leafIndex = 3L)
            )
        )

        val pre = prevalidateScrupleTipEvent(
            event = ev,
            myPubkey = recipient,
            tokenInspector = { info },
            contextVerifier = { _, _, _ -> true },
            blake3Fn = fakeBlake3
        )!!
        val flatItems = mutableListOf<FlatNotificationItem>()

        val merged = mergeValidatedScrupleTipLocked(
            event = ev,
            tip = pre.first,
            info = pre.second,
            recipientConfig = recipientConfig,
            recipientProfile = null,
            countedNotesByCm = mutableMapOf(),
            groupMap = mutableMapOf(),
            zapEventIdsByGroup = mutableMapOf(),
            flatItems = flatItems,
            flatItemIds = mutableSetOf(),
            contextVerifier = { _, _, _ -> true },
            blake3Fn = fakeBlake3
        )

        assertTrue(merged)
        assertEquals(200L, flatItems.single().scrupleGrains)
    }

    @Test
    fun `prevalidation rejects unparseable token, bearer notes, fed mismatch, and bad salt`() {
        val salt = "cd".repeat(32)
        val ev = tipEvent(id = "3".repeat(64), salt = salt)

        // Undecodable token
        assertNull(
            prevalidateScrupleTipEvent(ev, recipient, tokenInspector = { null }, contextVerifier = { _, _, _ -> true }, blake3Fn = fakeBlake3)
        )

        // Bearer note (missing P2PK lock)
        val bearerInfo = tokenInfo(listOf(TokenNoteInfo(0, 1, Grains.of(500L), TokenLockInfo.Bearer)))
        assertNull(
            prevalidateScrupleTipEvent(ev, recipient, tokenInspector = { bearerInfo }, contextVerifier = { _, _, _ -> true }, blake3Fn = fakeBlake3)
        )

        // Federation mismatch between token and u tag
        val wrongFedInfo = tokenInfo(listOf(p2pkNote(500L, "31".repeat(32))), fed = "f".repeat(64))
        assertNull(
            prevalidateScrupleTipEvent(ev, recipient, tokenInspector = { wrongFedInfo }, contextVerifier = { _, _, _ -> true }, blake3Fn = fakeBlake3)
        )

        // Invalid salt context binding
        val goodInfo = tokenInfo(listOf(p2pkNote(500L, "32".repeat(32))))
        assertNull(
            prevalidateScrupleTipEvent(ev, recipient, tokenInspector = { goodInfo }, contextVerifier = { _, _, _ -> false }, blake3Fn = fakeBlake3)
        )
    }

    @Test
    fun `merge rejects wrong receiver key, unlisted mint, and all-locktime tokens, while accepting pubkey_prev`() {
        val wrongKeyEvent = tipEvent(id = "4".repeat(64))
        val wrongKeyInfo = tokenInfo(listOf(p2pkNote(500L, "41".repeat(32), receiverPk = otherPk)))
        assertFalse(
            mergeValidatedScrupleTipLocked(
                event = wrongKeyEvent,
                tip = NipScrupleTips.parse(wrongKeyEvent)!!,
                info = wrongKeyInfo,
                recipientConfig = recipientConfig,
                recipientProfile = null,
                countedNotesByCm = mutableMapOf(),
                groupMap = mutableMapOf(),
                zapEventIdsByGroup = mutableMapOf(),
                flatItems = mutableListOf(),
                flatItemIds = mutableSetOf(),
                contextVerifier = { _, _, _ -> true },
                blake3Fn = fakeBlake3
            )
        )

        val unlistedFed = "7".repeat(64)
        val unlistedEvent = tipEvent(id = "5".repeat(64), fed = unlistedFed)
        val unlistedInfo = tokenInfo(listOf(p2pkNote(500L, "42".repeat(32))), fed = unlistedFed)
        assertFalse(
            mergeValidatedScrupleTipLocked(
                event = unlistedEvent,
                tip = NipScrupleTips.parse(unlistedEvent)!!,
                info = unlistedInfo,
                recipientConfig = recipientConfig,
                recipientProfile = null,
                countedNotesByCm = mutableMapOf(),
                groupMap = mutableMapOf(),
                zapEventIdsByGroup = mutableMapOf(),
                flatItems = mutableListOf(),
                flatItemIds = mutableSetOf(),
                contextVerifier = { _, _, _ -> true },
                blake3Fn = fakeBlake3
            )
        )

        val locktimeOnlyEvent = tipEvent(id = "6".repeat(64))
        val locktimeOnlyInfo = tokenInfo(listOf(p2pkNote(500L, "43".repeat(32), locktime = 1_900_000_000L)))
        assertFalse(
            mergeValidatedScrupleTipLocked(
                event = locktimeOnlyEvent,
                tip = NipScrupleTips.parse(locktimeOnlyEvent)!!,
                info = locktimeOnlyInfo,
                recipientConfig = recipientConfig,
                recipientProfile = null,
                countedNotesByCm = mutableMapOf(),
                groupMap = mutableMapOf(),
                zapEventIdsByGroup = mutableMapOf(),
                flatItems = mutableListOf(),
                flatItemIds = mutableSetOf(),
                contextVerifier = { _, _, _ -> true },
                blake3Fn = fakeBlake3
            )
        )

        // Historical rotated key (`pubkey_prev`) is accepted.
        val prevKeyEvent = tipEvent(id = "7".repeat(64), targetId = null, amountTag = null)
        val prevKeyInfo = tokenInfo(listOf(p2pkNote(333L, "44".repeat(32), receiverPk = prevPk)))
        val flatItems = mutableListOf<FlatNotificationItem>()
        assertTrue(
            mergeValidatedScrupleTipLocked(
                event = prevKeyEvent,
                tip = NipScrupleTips.parse(prevKeyEvent)!!,
                info = prevKeyInfo,
                recipientConfig = recipientConfig,
                recipientProfile = null,
                countedNotesByCm = mutableMapOf(),
                groupMap = mutableMapOf(),
                zapEventIdsByGroup = mutableMapOf(),
                flatItems = flatItems,
                flatItemIds = mutableSetOf(),
                contextVerifier = { _, _, _ -> true },
                blake3Fn = fakeBlake3
            )
        )
        assertEquals(NotificationType.PROFILE_ZAP, flatItems.single().type)
        assertEquals(333L, flatItems.single().scrupleGrains)
    }

    @Test
    fun `salt-attributed tip supersedes unattributed cm duplicate across flat items and reaction groups`() {
        val cm = "55".repeat(32)
        val salt = "ef".repeat(32)
        val info = tokenInfo(listOf(p2pkNote(1_000L, commitmentHex = cm)))

        val spoofEvent = tipEvent(
            id = "8".repeat(64),
            senderPubkey = attacker,
            salt = null,
            createdAt = 1_800_000_200L,
            content = "stolen credit"
        )
        val realEvent = tipEvent(
            id = "9".repeat(64),
            senderPubkey = sender,
            salt = salt,
            createdAt = 1_800_000_150L,
            content = "original tip"
        )
        val replayEvent = tipEvent(
            id = "0".repeat(64),
            senderPubkey = attacker,
            salt = null,
            createdAt = 1_800_000_250L
        )

        val counted = mutableMapOf<String, NipScrupleTips.CountedNoteRecord>()
        val groupMap = mutableMapOf<String, NotificationGroup>()
        val zapEventIds = mutableMapOf<String, MutableSet<String>>()
        val flatItems = mutableListOf<FlatNotificationItem>()
        val flatItemIds = mutableSetOf<String>()

        // 1. Unattributed copy arrives first.
        assertTrue(
            mergeValidatedScrupleTipLocked(
                event = spoofEvent,
                tip = NipScrupleTips.parse(spoofEvent)!!,
                info = info,
                recipientConfig = recipientConfig,
                recipientProfile = null,
                countedNotesByCm = counted,
                groupMap = groupMap,
                zapEventIdsByGroup = zapEventIds,
                flatItems = flatItems,
                flatItemIds = flatItemIds,
                contextVerifier = { _, _, _ -> true },
                blake3Fn = fakeBlake3
            )
        )
        assertEquals(listOf(attacker), flatItems.map { it.actorPubkey })

        // 2. Real sender's salt-attributed event arrives: supersedes attacker's notification.
        assertTrue(
            mergeValidatedScrupleTipLocked(
                event = realEvent,
                tip = NipScrupleTips.parse(realEvent)!!,
                info = info,
                recipientConfig = recipientConfig,
                recipientProfile = null,
                countedNotesByCm = counted,
                groupMap = groupMap,
                zapEventIdsByGroup = zapEventIds,
                flatItems = flatItems,
                flatItemIds = flatItemIds,
                contextVerifier = { _, ctx, s -> ctx == "aa".repeat(32) && s == salt },
                blake3Fn = fakeBlake3
            )
        )
        assertEquals(1, flatItems.size)
        assertEquals(sender, flatItems[0].actorPubkey)
        assertEquals(realEvent.id, flatItems[0].scrupleTipEventId)
        assertEquals(1_000L, flatItems[0].scrupleGrains)
        assertFalse("scrupletip:${spoofEvent.id}" in flatItemIds)

        val group = groupMap["reactions:$targetEventId"] as NotificationGroup.ReactionGroup
        assertEquals(listOf(sender), group.reactions[NotificationGroup.ZAP_EMOJI])
        assertEquals(listOf(realEvent.id), group.zapEntries.map { it.receiptEventId })
        assertEquals(1_800_000_150L, group.latestTimestamp)

        // 3. Subsequent unattributed replay for the same cm is ignored.
        assertFalse(
            mergeValidatedScrupleTipLocked(
                event = replayEvent,
                tip = NipScrupleTips.parse(replayEvent)!!,
                info = info,
                recipientConfig = recipientConfig,
                recipientProfile = null,
                countedNotesByCm = counted,
                groupMap = groupMap,
                zapEventIdsByGroup = zapEventIds,
                flatItems = flatItems,
                flatItemIds = flatItemIds,
                contextVerifier = { _, _, _ -> true },
                blake3Fn = fakeBlake3
            )
        )
        assertEquals(1, flatItems.size)
    }
}
