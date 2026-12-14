package com.scroop.app.repo.scruple

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import money.scruple.ecash.MintQuote
import money.scruple.ecash.MintQuoteState
import money.scruple.ecash.WalletNote
import money.scruple.ecash.WalletSnapshot

/**
 * Pure policy for deciding whether a [WalletSnapshot] has active work that warrants
 * periodic foreground polling (every ~15s) vs. on-demand / on-resume checks only.
 *
 * - Any `SEEN_MEMPOOL` or `PAID` mint quote is always actively polled until settled.
 * - Any `UNPAID` mint quote is actively polled until `expiryUnix + graceWindowSec`
 *   (so an L1 tx broadcast near expiry still lands automatically without spinning forever
 *   on abandoned quotes).
 * - Late deposits after `expiryUnix + graceWindowSec` (up to `monitorUntilUnix`, 30 days)
 *   are still automatically recovered on cold start, app resume, and wallet screen entry.
 * - Interrupted sends/receives/melts (`snapshot.hasPendingOperations`) also keep active polling on.
 */
internal fun WalletSnapshot.hasActivePendingWork(
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    graceWindowSec: Long = 3_600L,
): Boolean {
    if (hasPendingOperations) return true
    return pendingMints.any { it.isActivelyWatchable(nowEpochSec, graceWindowSec) }
}

internal fun MintQuote.isActivelyWatchable(
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    graceWindowSec: Long = 3_600L,
): Boolean = when (state) {
    MintQuoteState.SEEN_MEMPOOL, MintQuoteState.PAID -> true
    MintQuoteState.UNPAID -> expiryUnix <= 0L || nowEpochSec < expiryUnix + graceWindowSec
    MintQuoteState.ISSUED, MintQuoteState.EXPIRED, MintQuoteState.DOUBLE_SPEND_DETECTED -> false
}

/**
 * Quote states shown as active/pending deposits in the wallet UI.
 * Excludes terminal quotes (`ISSUED`, `EXPIRED`, `DOUBLE_SPEND_DETECTED`) so old abandoned
 * quotes don't clutter the wallet forever, while still surfacing any quote awaiting payment,
 * confirming on L1, or ready to mint.
 */
internal fun MintQuote.isPendingForUi(
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
): Boolean = when (state) {
    MintQuoteState.SEEN_MEMPOOL, MintQuoteState.PAID -> true
    MintQuoteState.UNPAID -> expiryUnix <= 0L || nowEpochSec < expiryUnix
    MintQuoteState.ISSUED, MintQuoteState.EXPIRED, MintQuoteState.DOUBLE_SPEND_DETECTED -> false
}

/**
 * Passive foreground monitor for pending Scruple L1 deposits and interrupted operations.
 *
 * - Polls [runCheck] periodically (`activePollIntervalMs`) while the app is in the foreground
 *   and [hasActiveWork] reports active pending mints/ops.
 * - Sleeps with zero network traffic while backgrounded or when nothing active is pending.
 * - Wakes immediately on [onAppResume] or [triggerCheck] (coalescing rapid signals and
 *   debouncing non-forced checks by [minIntervalMs]).
 */
internal class ScruplePendingMonitor(
    private val scope: CoroutineScope,
    private val activePollIntervalMs: Long = 15_000L,
    private val minIntervalMs: Long = 2_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val hasActiveWork: () -> Boolean,
    private val runCheck: suspend () -> Unit,
) {
    private sealed class Signal {
        data object Wake : Signal()
        data class CheckNow(val force: Boolean) : Signal()
    }

    @Volatile
    private var inForeground: Boolean = true

    @Volatile
    private var lastCheckFinishedMs: Long = 0L

    private var job: Job? = null
    private var signals = Channel<Signal>(Channel.UNLIMITED)

    @Synchronized
    fun start(runImmediately: Boolean = false) {
        if (job?.isActive == true) {
            if (runImmediately) triggerCheck(force = true)
            return
        }
        signals = Channel(Channel.UNLIMITED)
        job = scope.launch {
            if (runImmediately && inForeground) {
                executeCheck(force = true)
            }
            while (isActive) {
                if (!inForeground) {
                    val sig = signals.receive()
                    handleSignal(sig)
                    continue
                }

                if (hasActiveWork()) {
                    val pendingSignal = waitWithTimeout(activePollIntervalMs)
                    if (pendingSignal != null) {
                        handleSignal(pendingSignal)
                    } else if (inForeground && hasActiveWork()) {
                        executeCheck(force = false)
                    }
                } else {
                    val sig = signals.receive()
                    handleSignal(sig)
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        signals.close()
    }

    fun onAppPause() {
        inForeground = false
        signals.trySend(Signal.Wake)
    }

    fun onAppResume() {
        inForeground = true
        signals.trySend(Signal.CheckNow(force = false))
    }

    fun triggerCheck(force: Boolean = false) {
        signals.trySend(Signal.CheckNow(force = force))
    }

    fun notifyWorkChanged() {
        signals.trySend(Signal.Wake)
    }

    private suspend fun handleSignal(first: Signal) {
        var shouldCheck = first is Signal.CheckNow
        var force = (first as? Signal.CheckNow)?.force == true
        // Drain any coalesced queued signals so rapid bursts run at most one check.
        while (true) {
            val next = signals.tryReceive().getOrNull() ?: break
            if (next is Signal.CheckNow) {
                shouldCheck = true
                if (next.force) force = true
            }
        }
        if (shouldCheck && inForeground) {
            executeCheck(force = force)
        }
    }

    private suspend fun waitWithTimeout(timeoutMs: Long): Signal? =
        withTimeoutOrNull(timeoutMs) { signals.receiveCatching().getOrNull() }

    private suspend fun executeCheck(force: Boolean) {
        val now = clockMs()
        if (!force && lastCheckFinishedMs > 0L && now - lastCheckFinishedMs < minIntervalMs) {
            return
        }
        try {
            runCheck()
        } finally {
            lastCheckFinishedMs = clockMs()
        }
    }
}

/** One L1 deposit that landed (either via active watch or passive recovery). */
data class ClaimedDeposit(
    val amountGrains: Long,
    val quoteIds: List<String>,
    val federationId: String? = null,
)

/**
 * Pure helper to determine the credited deposit records produced by `wallet.recoverPending()`.
 *
 * Prefers the exact amounts from newly created unspent [WalletNote]s when the recovery only
 * minted deposits (accurately handling overpayments/underpayments), and falls back to the
 * pre-recovery [MintQuote] metadata when mixed operations recovered in the same pass.
 */
internal fun extractRecoveredDeposits(
    recoveredQuoteIds: List<String>,
    hadOtherRecoveries: Boolean,
    beforeNoteIds: Set<String>,
    afterNotes: List<WalletNote>,
    beforeQuotesById: Map<String, MintQuote>,
    fallbackDeltaGrains: Long,
): List<ClaimedDeposit> {
    if (recoveredQuoteIds.isEmpty()) return emptyList()

    if (!hadOtherRecoveries) {
        val newNotes = afterNotes.filter { it.id !in beforeNoteIds }
        if (newNotes.isNotEmpty()) {
            return if (newNotes.size == recoveredQuoteIds.size) {
                newNotes.zip(recoveredQuoteIds).map { (note, qid) ->
                    ClaimedDeposit(
                        amountGrains = note.amount.value,
                        quoteIds = listOf(qid),
                        federationId = note.federationId,
                    )
                }
            } else {
                listOf(
                    ClaimedDeposit(
                        amountGrains = newNotes.sumOf { it.amount.value },
                        quoteIds = recoveredQuoteIds,
                        federationId = newNotes.first().federationId,
                    )
                )
            }
        }
    }

    val fromQuotes = recoveredQuoteIds.mapNotNull { qid ->
        val q = beforeQuotesById[qid] ?: return@mapNotNull null
        val grains = q.credited.value.takeIf { it > 0L } ?: q.amount.value
        if (grains > 0L) ClaimedDeposit(grains, listOf(qid), q.federationId) else null
    }
    if (fromQuotes.isNotEmpty()) return fromQuotes

    return if (fallbackDeltaGrains > 0L) {
        listOf(ClaimedDeposit(fallbackDeltaGrains, recoveredQuoteIds, null))
    } else {
        emptyList()
    }
}
