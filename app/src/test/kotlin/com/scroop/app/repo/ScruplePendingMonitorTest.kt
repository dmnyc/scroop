package com.scroop.app.repo

import com.scroop.app.repo.scruple.BlockedMintQuoteTracker
import com.scroop.app.repo.scruple.MintClaimFailureKind
import com.scroop.app.repo.scruple.ScruplePendingMonitor
import com.scroop.app.repo.scruple.classifyMintClaimFailure
import com.scroop.app.repo.scruple.classifyMintClaimFailureMessage
import com.scroop.app.repo.scruple.extractRecoveredDeposits
import com.scroop.app.repo.scruple.formatMintErrorForUser
import com.scroop.app.repo.scruple.formatRecoveryErrorForUser
import com.scroop.app.repo.scruple.hasActivePendingWork
import com.scroop.app.repo.scruple.isActivelyWatchable
import com.scroop.app.repo.scruple.isPendingForUi
import com.scroop.app.repo.scruple.parseRecoveryMintError
import com.scroop.app.repo.scruple.runCheckPendingDeposits
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import money.scruple.ecash.Grains
import money.scruple.ecash.MintQuote
import money.scruple.ecash.MintQuoteState
import money.scruple.ecash.NoteState
import money.scruple.ecash.RecoverySummary
import money.scruple.ecash.ScrupleError
import money.scruple.ecash.ScrupleNetwork
import money.scruple.ecash.WalletNote
import money.scruple.ecash.WalletSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScruplePendingMonitorTest {

    private fun quote(
        id: String = "q1",
        state: MintQuoteState = MintQuoteState.UNPAID,
        amount: Long = 100_000L,
        credited: Long = 0L,
        expiryUnix: Long = 2_000L,
        monitorUntilUnix: Long = 100_000L,
        federationId: String? = "fed1",
    ) = MintQuote(
        quoteId = id,
        federationId = federationId,
        address = "txsl1deposit$id",
        amount = Grains(amount),
        credited = Grains(credited),
        confirmations = 0L,
        requiredConfirmations = 1L,
        state = state,
        expiryUnix = expiryUnix,
        monitorUntilUnix = monitorUntilUnix,
        l1Txid = null,
        additionalQuoteIds = emptyList(),
    )

    private fun snapshot(pendingMints: List<MintQuote> = emptyList()) = WalletSnapshot(
        network = ScrupleNetwork.TESTNET,
        sqisignPubkeyHex = "00",
        totalUnspent = Grains(0L),
        totalPendingSend = Grains(0L),
        totalPendingMelt = Grains(0L),
        totalRetiredTree = Grains(0L),
        federations = emptyList(),
        balances = emptyList(),
        notes = emptyList(),
        pendingMints = pendingMints,
        pendingSends = emptyList(),
        pendingReceives = emptyList(),
        pendingMelts = emptyList(),
    )

    @Test
    fun `active watchable policy covers fresh unpaid, grace period, mempool, and paid quotes`() {
        val now = 1_000L
        assertTrue(quote(state = MintQuoteState.UNPAID, expiryUnix = 2_000L).isActivelyWatchable(now, graceWindowSec = 3_600L))
        // Still actively watched during grace window after expiry (slow block near expiry).
        assertTrue(quote(state = MintQuoteState.UNPAID, expiryUnix = 500L).isActivelyWatchable(now, graceWindowSec = 3_600L))
        // Abandoned quote long past expiry stops spinning active foreground timer.
        assertFalse(quote(state = MintQuoteState.UNPAID, expiryUnix = 500L).isActivelyWatchable(nowEpochSec = 5_000L, graceWindowSec = 3_600L))
        // Mempool and Paid are ALWAYS actively watched regardless of expiry.
        assertTrue(quote(state = MintQuoteState.SEEN_MEMPOOL, expiryUnix = 1L).isActivelyWatchable(nowEpochSec = 99_999L))
        assertTrue(quote(state = MintQuoteState.PAID, expiryUnix = 1L).isActivelyWatchable(nowEpochSec = 99_999L))
        // Terminal states are not actively watched.
        assertFalse(quote(state = MintQuoteState.ISSUED).isActivelyWatchable(now))
        assertFalse(quote(state = MintQuoteState.EXPIRED).isActivelyWatchable(now))
        assertFalse(quote(state = MintQuoteState.DOUBLE_SPEND_DETECTED).isActivelyWatchable(now))
    }

    @Test
    fun `UI pending filter shows active quotes and hides expired or terminal quotes`() {
        val now = 1_000L
        assertTrue(quote(state = MintQuoteState.UNPAID, expiryUnix = 2_000L).isPendingForUi(now))
        assertFalse(quote(state = MintQuoteState.UNPAID, expiryUnix = 500L).isPendingForUi(now))
        assertTrue(quote(state = MintQuoteState.SEEN_MEMPOOL, expiryUnix = 500L).isPendingForUi(now))
        assertTrue(quote(state = MintQuoteState.PAID, expiryUnix = 500L).isPendingForUi(now))
        assertFalse(quote(state = MintQuoteState.ISSUED).isPendingForUi(now))
        assertFalse(quote(state = MintQuoteState.EXPIRED).isPendingForUi(now))
        assertFalse(quote(state = MintQuoteState.DOUBLE_SPEND_DETECTED).isPendingForUi(now))
    }

    @Test
    fun `snapshot hasActivePendingWork reflects pendingMints`() {
        assertFalse(snapshot(emptyList()).hasActivePendingWork(nowEpochSec = 1_000L))
        assertTrue(snapshot(listOf(quote(state = MintQuoteState.UNPAID, expiryUnix = 2_000L))).hasActivePendingWork(nowEpochSec = 1_000L))
        assertFalse(snapshot(listOf(quote(state = MintQuoteState.EXPIRED))).hasActivePendingWork(nowEpochSec = 1_000L))
    }

    @Test
    fun `monitor polls periodically while active work exists and stops polling when work clears`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hasWork = AtomicBoolean(true)
            val checks = AtomicInteger(0)
            val secondCheckDone = CompletableDeferred<Unit>()
            val nowMs = AtomicLong(10_000L)

            val monitor = ScruplePendingMonitor(
                scope = scope,
                activePollIntervalMs = 40L,
                minIntervalMs = 0L,
                clockMs = { nowMs.addAndGet(100L) },
                hasActiveWork = { hasWork.get() },
                runCheck = {
                    val c = checks.incrementAndGet()
                    if (c >= 2) {
                        hasWork.set(false)
                        secondCheckDone.complete(Unit)
                    }
                },
            )

            monitor.start(runImmediately = false)
            withTimeout(2_000L) { secondCheckDone.await() }
            val countAfterDone = checks.get()
            assertTrue("Expected at least 2 passive polls, got $countAfterDone", countAfterDone >= 2)

            // Once work clears, monitor should sleep without polling again.
            delay(150L)
            assertEquals(countAfterDone, checks.get())
            monitor.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `monitor pauses in background and runs immediately on app resume even with no active work`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hasWork = AtomicBoolean(true)
            val checks = AtomicInteger(0)
            val resumeCheckDone = CompletableDeferred<Unit>()
            val nowMs = AtomicLong(10_000L)

            val monitor = ScruplePendingMonitor(
                scope = scope,
                activePollIntervalMs = 30L,
                minIntervalMs = 0L,
                clockMs = { nowMs.addAndGet(100L) },
                hasActiveWork = { hasWork.get() },
                runCheck = {
                    checks.incrementAndGet()
                    resumeCheckDone.complete(Unit)
                },
            )

            monitor.onAppPause()
            monitor.start(runImmediately = true)
            delay(120L)
            assertEquals("Must not poll while app is backgrounded", 0, checks.get())

            // Even if active work became false (e.g. expired quote paid late), resume checks once.
            hasWork.set(false)
            monitor.onAppResume()
            withTimeout(2_000L) { resumeCheckDone.await() }
            assertEquals(1, checks.get())
            monitor.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `extractRecoveredDeposits prefers newly minted note amounts over requested quote amounts`() {
        val beforeNotes = setOf("old-note")
        val afterNotes = listOf(
            WalletNote("old-note", "fed1", 0, 1L, Grains(500L), true, NoteState.Unspent),
            // User overpaid the 100k quote with 150k grains on L1
            WalletNote("new-note", "fed1", 0, 2L, Grains(150_000L), true, NoteState.Unspent),
        )
        val deposits = extractRecoveredDeposits(
            recoveredQuoteIds = listOf("q1"),
            hadOtherRecoveries = false,
            beforeNoteIds = beforeNotes,
            afterNotes = afterNotes,
            beforeQuotesById = mapOf("q1" to quote("q1", amount = 100_000L)),
            fallbackDeltaGrains = 150_000L,
        )
        assertEquals(1, deposits.size)
        assertEquals(150_000L, deposits[0].amountGrains)
        assertEquals(listOf("q1"), deposits[0].quoteIds)
        assertEquals("fed1", deposits[0].federationId)
    }

    @Test
    fun `extractRecoveredDeposits falls back to quote metadata when mixed ops recovered`() {
        val deposits = extractRecoveredDeposits(
            recoveredQuoteIds = listOf("q1"),
            hadOtherRecoveries = true,
            beforeNoteIds = emptySet(),
            afterNotes = emptyList(),
            beforeQuotesById = mapOf("q1" to quote("q1", amount = 250_000L, credited = 250_000L)),
            fallbackDeltaGrains = 0L,
        )
        assertEquals(1, deposits.size)
        assertEquals(250_000L, deposits[0].amountGrains)
        assertEquals("fed1", deposits[0].federationId)
    }

    @Test
    fun `classifyMintClaimFailure recognizes 401-1007 auth failure and legacy unbound quotes`() {
        assertEquals(
            MintClaimFailureKind.MINT_AUTH_FAILED,
            classifyMintClaimFailure(ScrupleError.ApiError(401, 1007, "MINT_AUTH_FAILED: invalid claim_sig")),
        )
        assertEquals(
            MintClaimFailureKind.MINT_AUTH_FAILED,
            classifyMintClaimFailure(ScrupleError.ApiError(401, 1007, "invalid claim_sig")),
        )
        assertEquals(
            MintClaimFailureKind.LEGACY_UNBOUND_QUOTE,
            classifyMintClaimFailure(
                ScrupleError.ApiError(401, 1007, "mint quote mq_legacy has no bound claim_pubkey")
            ),
        )
        assertEquals(
            MintClaimFailureKind.LEGACY_UNBOUND_QUOTE,
            classifyMintClaimFailure(
                ScrupleError.ProtocolError("mint quote mq_0000000000000001 has no bound claim_pubkey and cannot be minted")
            ),
        )
        assertEquals(
            MintClaimFailureKind.MINT_AUTH_FAILED,
            classifyMintClaimFailure(
                ScrupleError.InvalidArgument("wallet does not own the SQIsign claim_pubkey bound to mint quote mq_abcdef")
            ),
        )
        // Upstream ApiError::unauthorized uses HTTP 401 with code 1000 and must NOT be misclassified.
        assertNull(classifyMintClaimFailure(ScrupleError.ApiError(401, 1000, "unauthorized")))
        assertNull(classifyMintClaimFailureMessage("gateway API error (HTTP 401, code 1000): unauthorized"))
        assertNull(parseRecoveryMintError("mint mq_1234: gateway API error (HTTP 401, code 1000): unauthorized"))
        // Non-401 HTTP statuses with code 1007 (without MINT_AUTH_FAILED detail) stay consistent across classifiers.
        assertNull(classifyMintClaimFailure(ScrupleError.ApiError(500, 1007, "internal error")))
        assertNull(classifyMintClaimFailureMessage("gateway API error (HTTP 500, code 1007): internal error"))
        assertNull(classifyMintClaimFailure(ScrupleError.ApiError(503, 5001, "SERVICE_UNAVAILABLE")))
        assertNull(classifyMintClaimFailure(ScrupleError.TransportError("timeout")))
    }

    @Test
    fun `parseRecoveryMintError extracts blocked quoteId and failure kind from recoverPending errors`() {
        val legacy = parseRecoveryMintError(
            "mint mq_000000000000002a: invalid gateway response: mint quote mq_000000000000002a has no bound claim_pubkey and cannot be minted"
        )
        assertEquals("mq_000000000000002a" to MintClaimFailureKind.LEGACY_UNBOUND_QUOTE, legacy)

        val auth = parseRecoveryMintError(
            "mint mq_0123456789abcdef0123456789abcdef: gateway API error (HTTP 401, code 1007): MINT_AUTH_FAILED"
        )
        assertEquals("mq_0123456789abcdef0123456789abcdef" to MintClaimFailureKind.MINT_AUTH_FAILED, auth)

        assertNull(parseRecoveryMintError("mint mq_1234: HTTP transport / failover error: connection reset"))
        assertNull(parseRecoveryMintError("send req_1: timeout"))
    }

    @Test
    fun `blocked PAID quote stops hasActivePendingWork and formats user-friendly recovery guidance`() {
        val legacyPaid = quote(id = "mq_legacy", state = MintQuoteState.PAID, expiryUnix = 1L)
        val freshUnpaid = quote(id = "mq_fresh", state = MintQuoteState.UNPAID, expiryUnix = 2_000L)

        assertTrue(snapshot(listOf(legacyPaid)).hasActivePendingWork(nowEpochSec = 1_000L))
        assertFalse(
            snapshot(listOf(legacyPaid)).hasActivePendingWork(
                nowEpochSec = 1_000L,
                blockedQuoteIds = setOf("mq_legacy"),
            )
        )
        // Other unblocked pending quotes still keep active monitoring running.
        assertTrue(
            snapshot(listOf(legacyPaid, freshUnpaid)).hasActivePendingWork(
                nowEpochSec = 1_000L,
                blockedQuoteIds = setOf("mq_legacy"),
            )
        )

        val legacyMsg = formatMintErrorForUser(
            ScrupleError.ProtocolError("mint quote mq_legacy has no bound claim_pubkey and cannot be minted"),
            fallback = "Mint watch failed",
        )
        assertTrue("Expected operator recovery guidance, got: $legacyMsg", "pre-upgrade" in legacyMsg && "operator" in legacyMsg)

        val authMsg = formatRecoveryErrorForUser(
            "mint mq_abc: gateway API error (HTTP 401, code 1007): MINT_AUTH_FAILED"
        )
        assertTrue("Expected owner auth recovery guidance, got: $authMsg", "401 / 1007" in authMsg && "operator" in authMsg)
    }

    @Test
    fun `BlockedMintQuoteTracker reconciles recovery errors and clears on recovery, poll, and success`() {
        val changeCount = AtomicInteger(0)
        val tracker = BlockedMintQuoteTracker(onChanged = { changeCount.incrementAndGet() })
        val now = 1_000L

        val qLegacy = quote(id = "mq_legacy", state = MintQuoteState.PAID, expiryUnix = 500L)
        val qAuth = quote(id = "mq_auth", state = MintQuoteState.PAID, expiryUnix = 500L)
        val qUnauth1000 = quote(id = "mq_1000", state = MintQuoteState.PAID, expiryUnix = 500L)

        // 1. Reconcile marks terminal errors and ignores HTTP 401/1000 + transient errors.
        assertTrue(
            tracker.reconcileRecovery(
                recoveryErrors = listOf(
                    "mint mq_legacy: mint quote mq_legacy has no bound claim_pubkey and cannot be minted",
                    "mint mq_auth: gateway API error (HTTP 401, code 1007): invalid claim_sig",
                    "mint mq_1000: gateway API error (HTTP 401, code 1000): unauthorized",
                    "mint mq_other: HTTP transport error: connection reset",
                ),
                recoveredMints = emptyList(),
                afterPendingMints = listOf(qLegacy, qAuth, qUnauth1000),
                nowEpochSec = now,
            )
        )
        assertEquals(
            mapOf(
                "mq_legacy" to MintClaimFailureKind.LEGACY_UNBOUND_QUOTE,
                "mq_auth" to MintClaimFailureKind.MINT_AUTH_FAILED,
            ),
            tracker.blocked.value,
        )
        assertEquals(1, changeCount.get())

        // Reconciling with the same state is a no-op (no spurious monitor wakeups).
        assertFalse(
            tracker.reconcileRecovery(
                recoveryErrors = listOf(
                    "mint mq_legacy: mint quote mq_legacy has no bound claim_pubkey and cannot be minted",
                    "mint mq_auth: gateway API error (HTTP 401, code 1007): invalid claim_sig",
                ),
                recoveredMints = emptyList(),
                afterPendingMints = listOf(qLegacy, qAuth),
                nowEpochSec = now,
            )
        )
        assertEquals(1, changeCount.get())

        // 2. Polling a still-PAID quote preserves the blocked marker.
        assertFalse(tracker.onQuotePolled(qAuth, nowEpochSec = now))
        assertEquals(MintClaimFailureKind.MINT_AUTH_FAILED, tracker["mq_auth"])

        // Polling a quote that transitioned to ISSUED clears its blocked marker.
        assertTrue(
            tracker.onQuotePolled(
                quote(id = "mq_auth", state = MintQuoteState.ISSUED, expiryUnix = 500L),
                nowEpochSec = now,
            )
        )
        assertNull(tracker["mq_auth"])
        assertEquals(2, changeCount.get())

        // 3. Reconciling drops quotes reported in recoveredMints or no longer UI-pending.
        tracker.markBlocked("mq_exp", MintClaimFailureKind.MINT_AUTH_FAILED)
        assertTrue(
            tracker.reconcileRecovery(
                recoveryErrors = emptyList(),
                recoveredMints = listOf("mq_legacy"),
                afterPendingMints = listOf(
                    quote(id = "mq_exp", state = MintQuoteState.EXPIRED, expiryUnix = 500L),
                ),
                nowEpochSec = now,
            )
        )
        assertTrue(tracker.blocked.value.isEmpty())

        // 4. Direct mint failure/success lifecycle: 401/1000 does not block; 401/1007 blocks and clears on success.
        assertNull(tracker.onMintFailure("mq_retry", ScrupleError.ApiError(401, 1000, "unauthorized")))
        assertNull(tracker["mq_retry"])

        assertEquals(
            MintClaimFailureKind.MINT_AUTH_FAILED,
            tracker.onMintFailure("mq_retry", ScrupleError.ApiError(401, 1007, "invalid claim_sig")),
        )
        assertEquals(MintClaimFailureKind.MINT_AUTH_FAILED, tracker["mq_retry"])

        assertTrue(tracker.onMintSuccess("mq_retry"))
        assertNull(tracker["mq_retry"])
    }

    @Test
    fun `runCheckPendingDeposits skips blocked PAID quotes, mints unblocked ones, and clears resolved quotes`() = runBlocking {
        val tracker = BlockedMintQuoteTracker()
        val now = 1_000L
        val qBlocked = quote(id = "mq_blocked", state = MintQuoteState.PAID, expiryUnix = 500L)
        val qReady = quote(id = "mq_ready", state = MintQuoteState.PAID, expiryUnix = 500L)
        val mintedIds = mutableListOf<String>()
        val polledIds = mutableListOf<String>()

        var pendingMints = listOf(qBlocked, qReady)

        // First check: recoverPending reports mq_blocked as 401/1007; pollQuoteStates polls both,
        // skips mintQuote for mq_blocked, and mints mq_ready.
        val firstErrors = runCheckPendingDeposits(
            pollQuoteStates = true,
            blockedTracker = tracker,
            recoverPending = {
                val summary = RecoverySummary(
                    recoveredSends = emptyList(),
                    recoveredMints = emptyList(),
                    recoveredReceives = emptyList(),
                    recoveredMelts = emptyList(),
                    errors = listOf("mint mq_blocked: gateway API error (HTTP 401, code 1007): MINT_AUTH_FAILED"),
                )
                tracker.reconcileRecovery(
                    recoveryErrors = summary.errors,
                    recoveredMints = summary.recoveredMints,
                    afterPendingMints = pendingMints,
                    nowEpochSec = now,
                )
                summary
            },
            currentPendingMints = { pendingMints },
            pollMintQuote = { quoteId, _ ->
                polledIds += quoteId
                val updated = pendingMints.first { it.quoteId == quoteId }
                tracker.onQuotePolled(updated, nowEpochSec = now)
                updated
            },
            mintQuote = { quoteId, _ ->
                mintedIds += quoteId
                tracker.onMintSuccess(quoteId)
                pendingMints = pendingMints.filterNot { it.quoteId == quoteId }
            },
            nowEpochSec = { now },
        )

        assertEquals(listOf("mq_blocked", "mq_ready"), polledIds)
        assertEquals(listOf("mq_ready"), mintedIds)
        assertEquals(listOf(MintClaimFailureKind.MINT_AUTH_FAILED.userMessage()), firstErrors)
        assertEquals(mapOf("mq_blocked" to MintClaimFailureKind.MINT_AUTH_FAILED), tracker.blocked.value)

        // Second check: operator manually resolved mq_blocked -> pollMintQuote now returns ISSUED,
        // clearing the blocked state without retrying mintQuote or surfacing an error.
        polledIds.clear()
        mintedIds.clear()
        val secondErrors = runCheckPendingDeposits(
            pollQuoteStates = true,
            blockedTracker = tracker,
            recoverPending = {
                RecoverySummary(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
            },
            currentPendingMints = { pendingMints },
            pollMintQuote = { quoteId, _ ->
                polledIds += quoteId
                val issued = quote(id = quoteId, state = MintQuoteState.ISSUED, expiryUnix = 500L)
                tracker.onQuotePolled(issued, nowEpochSec = now)
                pendingMints = emptyList()
                issued
            },
            mintQuote = { quoteId, _ -> mintedIds += quoteId },
            nowEpochSec = { now },
        )

        assertEquals(listOf("mq_blocked"), polledIds)
        assertTrue("Resolved quote must not trigger mintQuote", mintedIds.isEmpty())
        assertTrue("Resolved quote must not surface errors: $secondErrors", secondErrors.isEmpty())
        assertTrue(tracker.blocked.value.isEmpty())
    }

    @Test
    fun `runCheckPendingDeposits blocks 401-1007 on mint failure while keeping 401-1000 retryable`() = runBlocking {
        val tracker = BlockedMintQuoteTracker()
        val now = 1_000L
        val qAuth = quote(id = "mq_auth_fail", state = MintQuoteState.PAID, expiryUnix = 500L)
        val qUnauth = quote(id = "mq_unauth_1000", state = MintQuoteState.PAID, expiryUnix = 500L)
        val mintAttempts = mutableMapOf<String, Int>()
        var failUnauth = true

        suspend fun runPass(): List<String> = runCheckPendingDeposits(
            pollQuoteStates = true,
            blockedTracker = tracker,
            recoverPending = { null },
            currentPendingMints = { listOf(qAuth, qUnauth) },
            pollMintQuote = { quoteId, _ ->
                val q = if (quoteId == qAuth.quoteId) qAuth else qUnauth
                tracker.onQuotePolled(q, nowEpochSec = now)
                q
            },
            mintQuote = { quoteId, _ ->
                mintAttempts[quoteId] = (mintAttempts[quoteId] ?: 0) + 1
                when (quoteId) {
                    qAuth.quoteId -> {
                        val err = ScrupleError.ApiError(401, 1007, "invalid claim_sig")
                        tracker.onMintFailure(quoteId, err)
                        throw err
                    }
                    qUnauth.quoteId -> {
                        if (failUnauth) {
                            val err = ScrupleError.ApiError(401, 1000, "unauthorized")
                            tracker.onMintFailure(quoteId, err)
                            throw err
                        }
                        tracker.onMintSuccess(quoteId)
                    }
                }
            },
            nowEpochSec = { now },
        )

        val pass1Errors = runPass()
        assertEquals(1, mintAttempts[qAuth.quoteId])
        assertEquals(1, mintAttempts[qUnauth.quoteId])
        assertEquals(MintClaimFailureKind.MINT_AUTH_FAILED, tracker[qAuth.quoteId])
        assertNull("HTTP 401 / code 1000 must NOT block quote", tracker[qUnauth.quoteId])
        assertTrue(MintClaimFailureKind.MINT_AUTH_FAILED.userMessage() in pass1Errors)

        // Second pass: qAuth is skipped (blocked), while qUnauth is retried and succeeds.
        failUnauth = false
        val pass2Errors = runPass()
        assertEquals("Blocked quote must be skipped on subsequent check", 1, mintAttempts[qAuth.quoteId])
        assertEquals("Non-blocked 401/1000 quote must be retried", 2, mintAttempts[qUnauth.quoteId])
        assertEquals(listOf(MintClaimFailureKind.MINT_AUTH_FAILED.userMessage()), pass2Errors)
    }
}
