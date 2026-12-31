package com.scroop.app.repo.scruple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What a [ScrupleTx] represents from the wallet owner's point of view. */
enum class ScrupleTxKind {
    /** Bearer token created and handed to someone (Send screen). */
    SENT,

    /** Bearer token claimed from a paste/scan (Receive screen). */
    RECEIVED,

    /** L1 deposit minted into eCash (mint quote paid). */
    DEPOSIT,

    /** eCash melted out to a Scruple L1 address (Withdraw screen). */
    WITHDRAW,

    /** Scruple Tip (kind:9322) sent to someone's `kind:10022` SQIsign key. */
    TIP_SENT,

    /** Scruple Tip auto-claimed from the relay feed. */
    TIP_RECEIVED,

    /** Unspent eCash note recovered from a mint during 24-word restore or federation rescan. */
    RESTORED;

    val incoming: Boolean
        get() = this == RECEIVED || this == DEPOSIT || this == TIP_RECEIVED || this == RESTORED
}

/** One recorded wallet operation. Newest-first in storage, capped at [MAX_ENTRIES]. */
@Serializable
data class ScrupleTx(
    val id: String,
    val kind: ScrupleTxKind,
    val amountGrains: Long,
    val memo: String = "",
    val timestampSec: Long,
    val federationId: String? = null,
    /** Nostr pubkey of the other side for tips: who tipped us, or who we tipped. */
    val counterpartyPubkey: String? = null,
    /** The note a mint restore found for this entry, which is not listed separately. */
    val restoredNoteId: String? = null,
    /** For a sent token or tip: what became of it. Null if it was sent before this was tracked. */
    val tokenState: SentTokenState? = null,
    /** For a sent token or tip: its notes, to ask the mint about. */
    val sentNotes: List<SentNote> = emptyList(),
)

/** The first [max] entries, and any later token that is still unclaimed, since it can be taken back. */
internal fun capped(entries: List<ScrupleTx>, max: Int): List<ScrupleTx> =
    if (entries.size <= max) entries
    else entries.filterIndexed { i, tx ->
        i < max || (tx.kind == ScrupleTxKind.SENT && tx.tokenState == SentTokenState.UNCLAIMED)
    }

/**
 * Newest first by the time each entry shows. Entries without a time, which are notes recovered
 * from a mint, go last. Entries with the same time keep their order.
 */
internal fun newestFirst(entries: List<ScrupleTx>): List<ScrupleTx> {
    val (dated, undated) = entries.partition { it.timestampSec > 0L }
    return dated.sortedByDescending { it.timestampSec } + undated
}

/**
 * App-side transaction log for the Scruple wallet.
 *
 * The SDK exposes no history API (notes carry no timestamps and swaps make the
 * raw note list meaningless), so every operation that goes through
 * [ScrupleRepository] records an entry here instead. Persisted per account in
 * SharedPreferences as JSON; only transactions made on this device appear.
 */
class ScrupleTxHistory(private val context: Context) {

    companion object {
        const val MAX_ENTRIES = 200
        private const val PREFS_BASE = "wisp_scruple_mainnet_tx_"
        private const val KEY = "tx_history_v1"
        private val json = Json { ignoreUnknownKeys = true }
    }

    private var prefsName = PREFS_BASE

    private val _entries = MutableStateFlow<List<ScrupleTx>>(emptyList())
    val entries: StateFlow<List<ScrupleTx>> = _entries.asStateFlow()

    init {
        load()
    }

    /** Point the log at another account's storage (account switch). */
    @Synchronized
    fun reload(pubkeyHex: String?) {
        prefsName = pubkeyHex?.let { PREFS_BASE + it } ?: PREFS_BASE
        load()
    }

    /**
     * Add one entry in date order and persist. A tip carries the time it was sent, which can be
     * well before it was claimed. Thread-safe across IO and Main callers.
     */
    @Synchronized
    fun record(
        kind: ScrupleTxKind,
        amountGrains: Long,
        memo: String = "",
        federationId: String? = null,
        counterpartyPubkey: String? = null,
        id: String? = null,
        timestampSec: Long = System.currentTimeMillis() / 1000,
        sentNotes: List<SentNote> = emptyList(),
    ) {
        val entryId = id ?: "${System.nanoTime()}-${kind.name.lowercase()}"
        if (_entries.value.any { it.id == entryId }) return
        val tx = ScrupleTx(
            id = entryId,
            kind = kind,
            amountGrains = amountGrains,
            memo = memo,
            timestampSec = timestampSec,
            federationId = federationId,
            counterpartyPubkey = counterpartyPubkey,
            tokenState = SentTokenState.UNCLAIMED.takeIf { sentNotes.isNotEmpty() },
            sentNotes = sentNotes,
        )
        val updated = capped(newestFirst(listOf(tx) + _entries.value), MAX_ENTRIES)
        _entries.value = updated
        persist(updated)
    }

    /**
     * Merge recovered transactions (from mint restore or Nostr tip history) into the log
     * without duplicating existing entries. Returns the number of newly added entries.
     * See [mergeRestoredTransactions] for [swapFeeGrains].
     */
    @Synchronized
    fun mergeRestored(restored: List<ScrupleTx>, swapFeeGrains: (federationId: String) -> Long = { 0L }): Int {
        val (merged, addedCount) =
            mergeRestoredTransactions(_entries.value, restored, MAX_ENTRIES, swapFeeGrains)
        if (merged != _entries.value) {
            _entries.value = merged
            persist(merged)
        }
        return addedCount
    }

    /** The unclaimed tokens and tips that hold any of [notes]. */
    fun unclaimedWith(notes: Set<SentNote>): List<ScrupleTx> = _entries.value
        .filter { tx -> tx.tokenState == SentTokenState.UNCLAIMED && tx.sentNotes.any { it in notes } }

    /**
     * Mark the unclaimed tokens that hold any of [spent]. A token's notes are always claimed
     * together. Returns the ids of the entries that changed.
     */
    @Synchronized
    fun settleSentTokens(spent: Set<SentNote>, state: SentTokenState): List<String> {
        val changed = unclaimedWith(spent).map { it.id }
        if (changed.isNotEmpty()) {
            val updated = _entries.value.map { if (it.id in changed) it.copy(tokenState = state) else it }
            _entries.value = updated
            persist(updated)
        }
        return changed
    }

    /** [keepUnclaimedTokens] for a wallet being replaced: the new one can still take them back. */
    @Synchronized
    fun clear(keepUnclaimedTokens: Boolean = false) {
        val kept = if (keepUnclaimedTokens) capped(_entries.value, 0) else emptyList()
        _entries.value = kept
        if (kept.isEmpty()) {
            context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().remove(KEY).apply()
        } else {
            persist(kept)
        }
    }

    private fun load() {
        val raw = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).getString(KEY, null)
        val saved = raw?.let {
            runCatching { json.decodeFromString<List<ScrupleTx>>(it) }.getOrNull()
        } ?: emptyList()
        // Earlier versions saved tips in the order they were claimed.
        _entries.value = newestFirst(saved)
    }

    private fun persist(entries: List<ScrupleTx>) {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putString(KEY, json.encodeToString(entries))
            .apply()
    }
}
