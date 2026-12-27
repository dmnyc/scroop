package com.scroop.app.repo

import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.repo.scruple.ScrupleRepository
import com.scroop.app.repo.scruple.ScrupleRestoreReport
import com.scroop.app.repo.scruple.ScrupleTx
import com.scroop.app.repo.scruple.ScrupleTxKind
import com.scroop.app.repo.scruple.buildRestoredMintTransactions
import com.scroop.app.repo.scruple.buildRestoredTipTransactions
import com.scroop.app.repo.scruple.TipRestoreProgress
import com.scroop.app.repo.scruple.formatRestoreSummaryMessage
import com.scroop.app.repo.scruple.formatTipRestoreProgress
import com.scroop.app.repo.scruple.mergeRestoredTransactions
import com.scroop.app.repo.scruple.normalizeFederationUrl
import com.scroop.app.repo.scruple.normalizeMnemonicPhrase
import com.scroop.app.repo.scruple.normalizeMnemonicWords
import com.scroop.app.repo.scruple.parseFederationUrlsInput
import money.scruple.ecash.Grains
import money.scruple.ecash.NoteState
import money.scruple.ecash.RestoreSummary
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.TokenLockInfo
import money.scruple.ecash.TokenNoteInfo
import money.scruple.ecash.WalletNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrupleRestoreTest {

    private val fedA = "a".repeat(64)
    private val fedB = "b".repeat(64)
    private val myNostrPk = "1".repeat(64)
    private val aliceNostrPk = "2".repeat(64)
    private val bobNostrPk = "3".repeat(64)
    private val mySqisignPk = "4".repeat(166)
    private val otherSqisignPk = "5".repeat(166)

    @Test
    fun `normalizeMnemonicWords handles whitespace, casing, commas, and numbered word lists`() {
        val sample24 = (1..24).map { "word$it" }
        val numbered = sample24.mapIndexed { idx, w -> "${idx + 1}. ${w.uppercase()}" }.joinToString("\n")
        assertEquals(sample24, normalizeMnemonicWords(numbered))
        assertEquals(sample24.joinToString(" "), normalizeMnemonicPhrase(numbered))

        val parenAndComma = "1) Abandon,  2) Ability;\n3.able   4.about"
        assertEquals(listOf("abandon", "ability", "able", "about"), normalizeMnemonicWords(parenAndComma))

        assertEquals(emptyList<String>(), normalizeMnemonicWords("   \n\t  "))
    }

    @Test
    fun `normalizeFederationUrl and parseFederationUrlsInput normalize schemes and deduplicate in priority order`() {
        assertEquals("https://scruple.grownostr.org", normalizeFederationUrl("scruple.grownostr.org/"))
        assertEquals("https://mint.example.com", normalizeFederationUrl("https://mint.example.com///"))
        assertEquals("http://localhost:8080", normalizeFederationUrl("localhost:8080/"))
        assertEquals("http://127.0.0.1:9000", normalizeFederationUrl("127.0.0.1:9000"))
        assertEquals("http://abcdef123456.onion", normalizeFederationUrl("abcdef123456.onion/"))
        assertNull(normalizeFederationUrl("   "))

        val urls = parseFederationUrlsInput(
            rawInput = "custom.mint.org, https://SCRUPLE.GROWNOSTR.ORG/",
            defaultUrl = ScrupleRepository.DEFAULT_FEDERATION_URL,
            extraUrls = listOf("https://custom.mint.org/", "https://extra.mint.org/"),
        )
        assertEquals(
            listOf(
                "https://custom.mint.org",
                "https://SCRUPLE.GROWNOSTR.ORG",
                "https://extra.mint.org",
            ),
            urls,
        )
    }

    @Test
    fun `buildRestoredMintTransactions includes only unspent positive notes sorted newest leaf first`() {
        val notes = listOf(
            WalletNote("n1", fedA, treeId = 0, leafIndex = 3L, amount = Grains(1_000L), isHdDerived = true, state = NoteState.Unspent),
            WalletNote("n2", fedA, treeId = 0, leafIndex = 9L, amount = Grains(25_000L), isHdDerived = true, state = NoteState.Unspent),
            WalletNote("n3", fedA, treeId = 1, leafIndex = 2L, amount = Grains(5_000L), isHdDerived = true, state = NoteState.Unspent),
            WalletNote("n4", fedA, treeId = 0, leafIndex = 1L, amount = Grains(9_000L), isHdDerived = true, state = NoteState.Spent),
            WalletNote("n5", fedA, treeId = 0, leafIndex = 5L, amount = Grains(4_000L), isHdDerived = true, state = NoteState.PendingSend("req1")),
        )

        val txs = buildRestoredMintTransactions(
            notes = notes,
            federationHostsById = mapOf(fedA to "scruple.grownostr.org"),
        )

        assertEquals(3, txs.size)
        // tree 1 leaf 2 comes first, then tree 0 leaf 9, then tree 0 leaf 3
        assertEquals(listOf(5_000L, 25_000L, 1_000L), txs.map { it.amountGrains })
        assertEquals(
            listOf(
                "restored-note:$fedA:1:2",
                "restored-note:$fedA:0:9",
                "restored-note:$fedA:0:3",
            ),
            txs.map { it.id },
        )
        assertTrue(txs.all { it.kind == ScrupleTxKind.RESTORED && it.kind.incoming && it.timestampSec == 0L })
        assertEquals("scruple.grownostr.org · note #2", txs[0].memo)
    }

    @Test
    fun `buildRestoredTipTransactions filters incoming tips by wallet SQIsign key and respects includeSentTips`() {
        val tipRxMine = NipScrupleTips.ScrupleTip(
            eventId = "e1".repeat(32),
            senderPubkey = aliceNostrPk,
            createdAt = 1_700_000_200L,
            token = "scashA_rx_mine",
            recipientPubkey = myNostrPk,
            fedId = fedA,
            fedUrl = ScrupleRepository.DEFAULT_FEDERATION_URL,
            amountGrains = 999_999L, // untrusted tag; decoded token amount is authoritative
            targetEventId = null,
            targetATag = null,
            targetKind = null,
            message = "nice post!",
        )
        val tipRxOtherKey = tipRxMine.copy(
            eventId = "e2".repeat(32),
            token = "scashA_rx_other_key",
            createdAt = 1_700_000_150L,
        )
        val tipTxMine = NipScrupleTips.ScrupleTip(
            eventId = "e3".repeat(32),
            senderPubkey = myNostrPk,
            createdAt = 1_700_000_100L,
            token = "scashA_tx_mine",
            recipientPubkey = bobNostrPk,
            fedId = fedA,
            fedUrl = ScrupleRepository.DEFAULT_FEDERATION_URL,
            amountGrains = 250L,
            targetEventId = null,
            targetATag = null,
            targetKind = null,
            message = "cheers",
        )
        val tipTxUnjoinedFed = tipTxMine.copy(
            eventId = "e4".repeat(32),
            token = "scashA_tx_fedB",
            fedId = fedB,
        )

        val tokenMap = mapOf(
            "scashA_rx_mine" to tokenInfo(fedA, 500L, TokenLockInfo.P2pk(mySqisignPk, 0L, "")),
            "scashA_rx_other_key" to tokenInfo(fedA, 700L, TokenLockInfo.P2pk(otherSqisignPk, 0L, "")),
            "scashA_tx_mine" to tokenInfo(fedA, 250L, TokenLockInfo.P2pk(otherSqisignPk, 0L, "")),
            "scashA_tx_fedB" to tokenInfo(fedB, 300L, TokenLockInfo.P2pk(otherSqisignPk, 0L, "")),
        )

        val withSent = buildRestoredTipTransactions(
            tips = listOf(tipRxMine, tipRxOtherKey, tipTxMine, tipTxUnjoinedFed),
            myNostrPubkey = myNostrPk,
            restoredSqisignPkHex = mySqisignPk,
            joinedFedIds = setOf(fedA),
            includeSentTips = true,
            inspectToken = { tokenMap[it] },
            contextVerifier = { _, _, _ -> true },
            blake3Fn = { "0".repeat(64) },
        )
        assertEquals(2, withSent.size)
        assertEquals(ScrupleTxKind.TIP_RECEIVED, withSent[0].kind)
        assertEquals(500L, withSent[0].amountGrains)
        assertEquals(aliceNostrPk, withSent[0].counterpartyPubkey)
        assertEquals("tip-rx:${tipRxMine.eventId}", withSent[0].id)
        assertEquals(ScrupleTxKind.TIP_SENT, withSent[1].kind)
        assertEquals(250L, withSent[1].amountGrains)
        assertEquals(bobNostrPk, withSent[1].counterpartyPubkey)
        assertEquals("tip-tx:${tipTxMine.eventId}", withSent[1].id)

        // Received tips show what arrived after the mint's fee; sent tips show what was sent.
        fun amountsWithFee(fee: Long) = buildRestoredTipTransactions(
            tips = listOf(tipRxMine, tipTxMine),
            myNostrPubkey = myNostrPk,
            restoredSqisignPkHex = mySqisignPk,
            joinedFedIds = setOf(fedA),
            includeSentTips = true,
            inspectToken = { tokenMap[it] },
            contextVerifier = { _, _, _ -> true },
            blake3Fn = { "0".repeat(64) },
            swapFeeGrains = { if (it == fedA) fee else 0L },
        ).map { it.amountGrains }
        assertEquals(listOf(499L, 250L), amountsWithFee(1L))
        assertEquals(listOf(500L, 250L), amountsWithFee(0L))
        // A fee that can't be right leaves the amount as sent.
        assertEquals(listOf(500L, 250L), amountsWithFee(500L))
        assertEquals(listOf(500L, 250L), amountsWithFee(501L))
        assertEquals(listOf(500L, 250L), amountsWithFee(-1L))

        // When restoring an unrelated wallet seed (includeSentTips = false), outgoing tips are excluded.
        val withoutSent = buildRestoredTipTransactions(
            tips = listOf(tipRxMine, tipTxMine),
            myNostrPubkey = myNostrPk,
            restoredSqisignPkHex = mySqisignPk,
            joinedFedIds = setOf(fedA),
            includeSentTips = false,
            inspectToken = { tokenMap[it] },
            contextVerifier = { _, _, _ -> true },
            blake3Fn = { "0".repeat(64) },
        )
        assertEquals(1, withoutSent.size)
        assertEquals(ScrupleTxKind.TIP_RECEIVED, withoutSent[0].kind)
    }

    @Test
    fun `buildRestoredTipTransactions rejects unjoined federations and mismatched salt attribution`() {
        val validSalt = "9".repeat(64)
        val badSalt = "8".repeat(64)
        val rxUnjoined = NipScrupleTips.ScrupleTip(
            eventId = "f1".repeat(32),
            senderPubkey = aliceNostrPk,
            createdAt = 1_700_000_300L,
            token = "scashA_rx_unjoined",
            recipientPubkey = myNostrPk,
            fedId = fedB,
            fedUrl = "https://attacker.example",
            amountGrains = 9_999L,
            targetEventId = null,
            targetATag = null,
            targetKind = null,
            message = "spoofed",
        )
        val rxBadSalt = rxUnjoined.copy(
            eventId = "f2".repeat(32),
            token = "scashA_rx_bad_salt",
            fedId = fedA,
            salt = badSalt,
        )
        val rxGoodSalt = rxUnjoined.copy(
            eventId = "f3".repeat(32),
            token = "scashA_rx_good_salt",
            fedId = fedA,
            salt = validSalt,
        )
        val txBadSalt = NipScrupleTips.ScrupleTip(
            eventId = "f4".repeat(32),
            senderPubkey = myNostrPk,
            createdAt = 1_700_000_250L,
            token = "scashA_tx_bad_salt",
            recipientPubkey = bobNostrPk,
            fedId = fedA,
            fedUrl = ScrupleRepository.DEFAULT_FEDERATION_URL,
            amountGrains = 100L,
            targetEventId = null,
            targetATag = null,
            targetKind = null,
            message = "bad salt",
            salt = badSalt,
        )

        val tokenMap = mapOf(
            "scashA_rx_unjoined" to tokenInfo(fedB, 9_999L, TokenLockInfo.P2pk(mySqisignPk, 0L, "")),
            "scashA_rx_bad_salt" to tokenInfo(fedA, 500L, TokenLockInfo.P2pk(mySqisignPk, 0L, "")),
            "scashA_rx_good_salt" to tokenInfo(fedA, 500L, TokenLockInfo.P2pk(mySqisignPk, 0L, "")),
            "scashA_tx_bad_salt" to tokenInfo(fedA, 100L, TokenLockInfo.P2pk(otherSqisignPk, 0L, "")),
        )

        val result = buildRestoredTipTransactions(
            tips = listOf(rxUnjoined, rxBadSalt, rxGoodSalt, txBadSalt),
            myNostrPubkey = myNostrPk,
            restoredSqisignPkHex = mySqisignPk,
            joinedFedIds = setOf(fedA),
            includeSentTips = true,
            inspectToken = { tokenMap[it] },
            contextVerifier = { _, _, salt -> salt == validSalt },
            blake3Fn = { "0".repeat(64) },
        )
        assertEquals(listOf("tip-rx:${rxGoodSalt.eventId}"), result.map { it.id })
    }

    @Test
    fun `mergeRestoredTransactions deduplicates ids and local tips and sorts dated before undated`() {
        val localTip = ScrupleTx(
            id = "99999-tip_received",
            kind = ScrupleTxKind.TIP_RECEIVED,
            amountGrains = 500L,
            timestampSec = 1_700_000_205L,
            federationId = fedA,
            counterpartyPubkey = aliceNostrPk,
        )
        val restoredSameTip = ScrupleTx(
            id = "tip-rx:${"e1".repeat(32)}",
            kind = ScrupleTxKind.TIP_RECEIVED,
            amountGrains = 500L,
            timestampSec = 1_700_000_200L, // within 120s of localTip
            federationId = fedA,
            counterpartyPubkey = aliceNostrPk,
        )
        val restoredOlderTip = ScrupleTx(
            id = "tip-tx:${"e3".repeat(32)}",
            kind = ScrupleTxKind.TIP_SENT,
            amountGrains = 250L,
            timestampSec = 1_700_000_100L,
            federationId = fedA,
            counterpartyPubkey = bobNostrPk,
        )
        val restoredNote = ScrupleTx(
            id = "restored-note:$fedA:0:9",
            kind = ScrupleTxKind.RESTORED,
            amountGrains = 25_000L,
            memo = "scruple.grownostr.org · note #9",
            timestampSec = 0L,
            federationId = fedA,
        )

        val (merged, added) = mergeRestoredTransactions(
            existing = listOf(localTip),
            restored = listOf(restoredNote, restoredSameTip, restoredOlderTip),
        )
        assertEquals(2, added)
        assertEquals(
            listOf(localTip.id, restoredOlderTip.id, restoredNote.id),
            merged.map { it.id },
        )

        // Second merge of the exact same restored items is a pure no-op.
        val (mergedAgain, addedAgain) = mergeRestoredTransactions(
            existing = merged,
            restored = listOf(restoredNote, restoredSameTip, restoredOlderTip),
        )
        assertEquals(0, addedAgain)
        assertEquals(merged, mergedAgain)
    }

    private fun note(leaf: Int, grains: Long, fed: String = fedA) = ScrupleTx(
        id = "restored-note:$fed:0:$leaf", kind = ScrupleTxKind.RESTORED, amountGrains = grains,
        timestampSec = 0L, federationId = fed,
    )

    private fun tip(id: String, grains: Long, sec: Long = 1_700_000_000L) = ScrupleTx(
        id = "tip-rx:$id", kind = ScrupleTxKind.TIP_RECEIVED, amountGrains = grains,
        timestampSec = sec, federationId = fedA, counterpartyPubkey = aliceNostrPk,
    )

    @Test
    fun `a restored note is hidden once per matching tip`() {
        val notes = listOf(note(3, 9_999), note(2, 9_999), note(1, 9_999, fedB), note(0, 40))
        val scanned = mergeRestoredTransactions(emptyList(), notes).first
        val one = mergeRestoredTransactions(scanned, listOf(tip("a", 9_999)))
        assertEquals(1, one.second)
        assertEquals(listOf("tip-rx:a", notes[1].id, notes[2].id, notes[3].id), one.first.map { it.id })

        // Merging the same tip or notes again must neither hide the second note nor bring back the first.
        assertEquals(one.first to 0, mergeRestoredTransactions(one.first, listOf(tip("a", 9_999))))
        assertEquals(one.first to 0, mergeRestoredTransactions(one.first, notes))

        val two = mergeRestoredTransactions(one.first, listOf(tip("b", 9_999, 1_700_009_000L))).first
        assertEquals(listOf("tip-rx:b", "tip-rx:a", notes[2].id, notes[3].id), two.map { it.id })
    }

    @Test
    fun `restoring again corrects amounts and duplicates saved before`() {
        val fee = { _: String -> 1L }
        val saved = listOf(tip("a", 10_000), tip("live", 5_000), note(1, 9_999))
        val (fixed, added) = mergeRestoredTransactions(saved, listOf(tip("a", 9_999)), swapFeeGrains = fee)
        assertEquals(0, added)
        assertEquals(listOf("tip-rx:a" to 9_999L, "tip-rx:live" to 5_000L), fixed.map { it.id to it.amountGrains })
        assertEquals(fixed to 0, mergeRestoredTransactions(fixed, listOf(tip("a", 9_999)), swapFeeGrains = fee))
    }

    @Test
    fun `a rescan does not list a deposit or live tip again`() {
        val deposit = ScrupleTx(
            id = "d", kind = ScrupleTxKind.DEPOSIT, amountGrains = 700, timestampSec = 1_700_000_500L, federationId = fedA
        )
        val (merged, added) = mergeRestoredTransactions(
            listOf(deposit, tip("a", 499)), listOf(note(2, 700), note(1, 499), note(0, 12))
        )
        assertEquals(1, added)
        assertEquals(listOf("d", "tip-rx:a", note(0, 12).id), merged.map { it.id })
    }

    @Test
    fun `merging a tip leaves notes alone that other entries may not have come from`() {
        val log = listOf(tip("live", 9_999), note(1, 9_999))
        assertEquals(3, mergeRestoredTransactions(log, listOf(tip("b", 80, 1_600_000_000L))).first.size)
    }

    @Test
    fun `tip progress says what is happening`() {
        assertEquals(
            "Updating your tip settings on your relays…",
            formatTipRestoreProgress(TipRestoreProgress(publishingTipSettings = true)),
        )
        assertEquals("Looking for past tips on your relays…", formatTipRestoreProgress(TipRestoreProgress()))
        assertEquals("Checking past tips with the mint: 3 of 10", formatTipRestoreProgress(TipRestoreProgress(3, 10)))
    }

    @Test
    fun `tips added to history one at a time match adding them together`() {
        fun tx(id: String, sec: Long) = ScrupleTx(
            id = id, kind = ScrupleTxKind.TIP_RECEIVED, amountGrains = sec, timestampSec = sec, counterpartyPubkey = "a"
        )
        val tips = listOf(tx("b", 2_000), tx("c", 9_000), tx("a", 5_000))
        val together = mergeRestoredTransactions(emptyList(), tips).first
        val oneByOne = tips.fold(emptyList<ScrupleTx>()) { log, tip -> mergeRestoredTransactions(log, listOf(tip)).first }
        assertEquals(listOf("c", "a", "b"), together.map { it.id })
        assertEquals(together, oneByOne)
    }

    @Test
    fun `formatRestoreSummaryMessage covers balance, historical spent notes, and tip sync`() {
        val summary = RestoreSummary(
            federationId = fedA,
            treesScanned = listOf(0),
            totalHintsFound = 5L,
            unspentNotesRestored = 2L,
            restoredBalance = Grains(75_000L),
            nextCounters = mapOf(0 to 21L),
        )
        val withBalanceAndTips = ScrupleRestoreReport(
            summaries = listOf(summary),
            restoredBalanceGrains = 75_000L,
            unspentNotesRestored = 2L,
            totalHintsFound = 5L,
            federationsScanned = 1,
            restoredMintTxCount = 2,
            restoredTipTxCount = 3,
            claimedPendingTipsCount = 1,
            claimedPendingTipsGrains = 500L,
        )
        val msg = formatRestoreSummaryMessage(withBalanceAndTips)
        assertTrue("Expected combined balance 75,500 grains in: $msg", "75,500 grains" in msg)
        assertTrue("Expected 2 unspent notes in: $msg", "2 unspent notes" in msg)
        assertTrue("Expected 5 historical notes in: $msg", "5 historical notes" in msg)
        assertTrue("Expected claimed pending tip in: $msg", "Claimed 1 pending tip (+500 grains)" in msg)
        assertTrue("Expected restored Nostr tips in: $msg", "Restored 3 Nostr tips to history" in msg)

        val allSpent = ScrupleRestoreReport(
            summaries = emptyList(),
            restoredBalanceGrains = 0L,
            unspentNotesRestored = 0L,
            totalHintsFound = 4L,
            federationsScanned = 1,
            restoredMintTxCount = 0,
        )
        val spentMsg = formatRestoreSummaryMessage(allSpent)
        assertTrue("Expected 0 grains in: $spentMsg", "0 grains" in spentMsg)
        assertTrue("Expected spent notes detail in: $spentMsg", "4 spent notes found on mint" in spentMsg)
    }

    private fun tokenInfo(fedId: String, amountGrains: Long, lock: TokenLockInfo): TokenInfo =
        TokenInfo(
            version = 1,
            suiteId = 1,
            federationId = fedId,
            gatewayUrl = ScrupleRepository.DEFAULT_FEDERATION_URL,
            memo = "",
            totalAmount = Grains(amountGrains),
            noteCount = 1,
            notes = listOf(
                TokenNoteInfo(
                    treeId = 0,
                    leafIndex = 1L,
                    amount = Grains(amountGrains),
                    lock = lock,
                )
            ),
        )
}
