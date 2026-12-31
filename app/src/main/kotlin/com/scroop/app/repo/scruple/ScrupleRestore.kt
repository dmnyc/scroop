package com.scroop.app.repo.scruple

import com.scroop.app.nostr.NipScrupleTips
import money.scruple.ecash.NoteState
import money.scruple.ecash.RestoreSummary
import money.scruple.ecash.ScrupleToken
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.WalletNote
import java.net.URI
import kotlin.math.abs

/**
 * Outcome of restoring a Scruple eCash wallet from a 24-word BIP-39 phrase across
 * one or more federations (and optionally syncing Nostr `kind:9322` tip history).
 */
data class ScrupleRestoreReport(
    val summaries: List<RestoreSummary>,
    val restoredBalanceGrains: Long,
    val unspentNotesRestored: Long,
    val totalHintsFound: Long,
    val federationsScanned: Int,
    val restoredMintTxCount: Int,
    val restoredTipTxCount: Int = 0,
    val claimedPendingTipsCount: Int = 0,
    val claimedPendingTipsGrains: Long = 0L,
    val failedFederations: Map<String, String> = emptyMap(),
    val replacedExistingWallet: Boolean = false,
)

/** Live UI state for the 24-word Scruple wallet restore flow. */
sealed class ScrupleRestoreState {
    data object Idle : ScrupleRestoreState()
    data class Restoring(val statusMessage: String) : ScrupleRestoreState()
    data class Success(val report: ScrupleRestoreReport) : ScrupleRestoreState()
    data class Error(val message: String) : ScrupleRestoreState()
}

private val NUMBERED_INDEX_TOKEN = Regex("""^\d+[.):\-]$""")
private val LEADING_INDEX_PREFIX = Regex("""^\d+[.):\-]+(?=[a-zA-Z])""")

/**
 * Splits a user-pasted or typed BIP-39 phrase into normalized lowercase words.
 * Tolerates extra whitespace, newlines, commas, and numbered lists like `"1. abandon 2. ability"`.
 */
internal fun normalizeMnemonicWords(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    val tokens = raw.trim()
        .replace(',', ' ')
        .replace(';', ' ')
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }

    val words = ArrayList<String>(tokens.size)
    for (token in tokens) {
        if (NUMBERED_INDEX_TOKEN.matches(token) || token.all { it.isDigit() }) {
            continue
        }
        val stripped = LEADING_INDEX_PREFIX.replace(token, "")
            .trim()
            .lowercase()
        if (stripped.isNotEmpty()) {
            words.add(stripped)
        }
    }
    return words
}

/** Canonical single-space-separated lowercase BIP-39 phrase. */
internal fun normalizeMnemonicPhrase(raw: String): String =
    normalizeMnemonicWords(raw).joinToString(" ")

/**
 * Normalizes a single guardian/federation URL, defaulting bare hostnames to `https://`
 * (or `http://` for `.onion` and loopback hosts). Returns null for blank or invalid inputs.
 */
internal fun normalizeFederationUrl(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return null
    val lower = trimmed.lowercase()
    val withScheme = when {
        lower.startsWith("https://") || lower.startsWith("http://") -> trimmed
        lower.startsWith("127.0.0.1") ||
            lower.startsWith("localhost") ||
            lower.startsWith("[::1]") ||
            lower.substringBefore('/').substringBefore(':').endsWith(".onion") -> "http://$trimmed"
        else -> "https://$trimmed"
    }
    val parsed = runCatching { URI(withScheme) }.getOrNull() ?: return null
    val host = parsed.host?.trim().orEmpty()
    if (host.isEmpty()) return null
    return withScheme.trimEnd('/')
}

/**
 * Builds the ordered, deduplicated list of federation URLs to scan during restore:
 * user-specified URLs first, then [defaultUrl], then any extra discovered URLs (e.g. from `kind:10022`).
 */
internal fun parseFederationUrlsInput(
    rawInput: String,
    defaultUrl: String = ScrupleRepository.DEFAULT_FEDERATION_URL,
    extraUrls: List<String> = emptyList(),
): List<String> {
    val userUrls = rawInput
        .split(Regex("[\\s,;]+"))
        .mapNotNull(::normalizeFederationUrl)
    val candidates = buildList {
        addAll(userUrls)
        normalizeFederationUrl(defaultUrl)?.let(::add)
        extraUrls.mapNotNull(::normalizeFederationUrl).forEach(::add)
    }
    val seen = LinkedHashSet<String>()
    val result = ArrayList<String>(candidates.size)
    for (url in candidates) {
        if (seen.add(url.lowercase())) {
            result.add(url)
        }
    }
    return result
}

/** Extracts a concise host display label from a federation URL (e.g. `scruple.grownostr.org`). */
internal fun formatFederationHost(url: String?): String? {
    val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val host = runCatching { URI(clean).host }.getOrNull()?.takeIf { it.isNotBlank() }
    return host ?: clean.removePrefix("https://").removePrefix("http://").substringBefore('/')
}

/**
 * Reconstructs [ScrupleTx] entries from unspent [WalletNote]s recovered from the mint.
 *
 * SIP-0002 Chaumian eCash recovery hints carry `(tree_id, leaf_index, amount, lock_hash)`
 * without timestamps or counterparties, so each unspent note is recorded with a deterministic
 * ID (`restored-note:<fedId>:<treeId>:<leafIndex>`) and `timestampSec = 0L`, ordered newest
 * leaf first (`treeId DESC, leafIndex DESC`).
 */
internal fun buildRestoredMintTransactions(
    notes: List<WalletNote>,
    federationHostsById: Map<String, String> = emptyMap(),
): List<ScrupleTx> {
    return notes
        .asSequence()
        .filter { it.state == NoteState.Unspent && it.amount.value > 0L }
        .sortedWith(
            compareByDescending<WalletNote> { it.treeId }
                .thenByDescending { it.leafIndex }
        )
        .map { note ->
            val fedLower = note.federationId.lowercase()
            val host = federationHostsById[fedLower]
            val memo = if (!host.isNullOrBlank()) {
                "$host · note #${note.leafIndex}"
            } else {
                "Note #${note.leafIndex}"
            }
            ScrupleTx(
                id = "restored-note:$fedLower:${note.treeId}:${note.leafIndex}",
                kind = ScrupleTxKind.RESTORED,
                amountGrains = note.amount.value,
                memo = memo,
                timestampSec = 0L,
                federationId = note.federationId,
            )
        }
        .toList()
}

/**
 * Validates and converts historical Nostr `kind:9322` Scruple Tip events into [ScrupleTx]
 * entries belonging to the restored wallet.
 *
 * - Incoming tips (`recipientPubkey == myNostrPubkey`) are validated via
 *   [NipScrupleTips.validateForRecipient], enforcing joined-federation membership,
 *   P2PK lock to [restoredSqisignPkHex], and `salt` context binding when present.
 * - Outgoing tips (`senderPubkey == myNostrPubkey`) are included only when [includeSentTips]
 *   is true (the restored wallet matches this Nostr account's tip identity), the tip's
 *   federation is in [joinedFedIds], and any attached `salt` attribution verifies.
 */
internal fun buildRestoredTipTransactions(
    tips: List<NipScrupleTips.ScrupleTip>,
    myNostrPubkey: String,
    restoredSqisignPkHex: String,
    joinedFedIds: Set<String>,
    includeSentTips: Boolean,
    inspectToken: (String) -> TokenInfo?,
    contextVerifier: ((token: String, contextHashHex: String, saltHex: String) -> Boolean)? = ScrupleToken::verifyContext,
    blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex,
    swapFeeGrains: (federationId: String) -> Long = { 0L },
): List<ScrupleTx> {
    val myPubLower = myNostrPubkey.lowercase()
    val fedSet = joinedFedIds.map { it.lowercase() }.toSet()
    val seenIds = HashSet<String>()
    val out = ArrayList<ScrupleTx>()

    for (tip in tips.sortedByDescending { it.createdAt }) {
        val eventIdLower = tip.eventId.lowercase()
        val info = inspectToken(tip.token) ?: continue
        val fedLower = info.federationId.lowercase()
        if (fedLower != tip.fedId.lowercase()) continue
        val amountGrains = info.totalAmount.value
        if (amountGrains <= 0L) continue

        if (tip.recipientPubkey.equals(myPubLower, ignoreCase = true)) {
            val valid = NipScrupleTips.validateForRecipient(
                tip = tip,
                info = info,
                recipientScruplePk = restoredSqisignPkHex,
                acceptedFedIds = fedSet,
                contextVerifier = contextVerifier,
                blake3Fn = blake3Fn,
            ) ?: continue
            val txId = "tip-rx:$eventIdLower"
            if (!seenIds.add(txId)) continue
            // The mint keeps a fee when a tip is claimed, so less arrived than was sent. The fee
            // charged at the time isn't recorded anywhere; the current one is the best estimate.
            val sent = valid.totalAmount.value
            val received = (sent - swapFeeGrains(fedLower).coerceAtLeast(0L)).takeIf { it > 0L } ?: sent
            out.add(
                ScrupleTx(
                    id = txId,
                    kind = ScrupleTxKind.TIP_RECEIVED,
                    amountGrains = received,
                    memo = tip.message.trim(),
                    timestampSec = tip.createdAt,
                    federationId = fedLower,
                    counterpartyPubkey = tip.senderPubkey.lowercase(),
                )
            )
        } else if (includeSentTips &&
            tip.senderPubkey.equals(myPubLower, ignoreCase = true) &&
            fedLower in fedSet &&
            info.notes.isNotEmpty()
        ) {
            if (tip.salt != null && !NipScrupleTips.verifyTipAttribution(tip, contextVerifier, blake3Fn)) {
                continue
            }
            val txId = "tip-tx:$eventIdLower"
            if (!seenIds.add(txId)) continue
            out.add(
                ScrupleTx(
                    id = txId,
                    kind = ScrupleTxKind.TIP_SENT,
                    amountGrains = amountGrains,
                    memo = tip.message.trim(),
                    timestampSec = tip.createdAt,
                    federationId = fedLower,
                    counterpartyPubkey = tip.recipientPubkey.lowercase(),
                )
            )
        }
    }
    return out
}

/**
 * Merges [restored] transactions into [existing] without creating duplicates:
 * - Skips any entry whose exact [ScrupleTx.id] is already present.
 * - For restored tips (`TIP_RECEIVED` / `TIP_SENT`), also skips if [existing] already holds a
 *   matching local entry with the same kind, amount, counterparty, and timestamp within 120s.
 * - Orders dated transactions (`timestampSec > 0`) newest-first ahead of undated recovered mint
 *   notes (`timestampSec == 0`), preserving relative order within ties.
 * - Received tips saved by an earlier restore with the amount sent are corrected to the amount
 *   that arrived, using [swapFeeGrains].
 * - Lists money once: see [hideNotesAlreadyListed].
 */
internal fun mergeRestoredTransactions(
    existing: List<ScrupleTx>,
    restored: List<ScrupleTx>,
    maxEntries: Int = ScrupleTxHistory.MAX_ENTRIES,
    swapFeeGrains: (federationId: String) -> Long = { 0L },
): Pair<List<ScrupleTx>, Int> {
    if (restored.isEmpty()) return capped(existing, maxEntries) to 0

    val existingIds = existing.mapTo(HashSet()) { it.id }
    existing.mapNotNullTo(existingIds) { it.restoredNoteId }
    val restoredById = restored.associateBy { it.id }
    val corrected = existing.map { prev ->
        val rebuilt = restoredById[prev.id]
        if (rebuilt != null && prev.kind == ScrupleTxKind.TIP_RECEIVED && rebuilt.federationId != null &&
            prev.amountGrains == rebuilt.amountGrains + swapFeeGrains(rebuilt.federationId).coerceAtLeast(0L)
        ) prev.copy(amountGrains = rebuilt.amountGrains) else prev
    }
    val added = ArrayList<ScrupleTx>()

    for (candidate in restored) {
        if (candidate.id in existingIds) continue
        if ((candidate.kind == ScrupleTxKind.TIP_RECEIVED || candidate.kind == ScrupleTxKind.TIP_SENT) &&
            candidate.timestampSec > 0L
        ) {
            val dupLocal = existing.any { prev ->
                prev.kind == candidate.kind &&
                    prev.amountGrains == candidate.amountGrains &&
                    prev.counterpartyPubkey.equals(candidate.counterpartyPubkey, ignoreCase = true) &&
                    prev.timestampSec > 0L &&
                    abs(prev.timestampSec - candidate.timestampSec) <= 120L
            }
            if (dupLocal) continue
        }
        existingIds.add(candidate.id)
        added.add(candidate)
    }

    // A scan lists every note in the wallet, so any entry may account for one. Tips merged on their
    // own may only claim notes for themselves: others could have arrived after the scan.
    val isNoteScan = restored.any { it.kind == ScrupleTxKind.RESTORED }
    val combined = hideNotesAlreadyListed(corrected + added) { isNoteScan || it.id in restoredById }
    val combinedIds = combined.mapTo(HashSet()) { it.id }
    val addedCount = added.count { it.id in combinedIds }
    if (combined == existing) return capped(existing, maxEntries) to 0

    val dated = combined
        .filter { it.timestampSec > 0L }
        .sortedByDescending { it.timestampSec }
    val undated = combined.filter { it.timestampSec <= 0L }
    val merged = capped(dated + undated, maxEntries)
    return merged to addedCount
}

/**
 * Drops each [ScrupleTxKind.RESTORED] note that is already listed as the tip, deposit, or claimed
 * token it came from, which says more about it.
 *
 * Mints don't record where a note came from, so they are matched by mint and amount. Each entry
 * accounts for one note and remembers it in [ScrupleTx.restoredNoteId], so that a later merge
 * neither lists the note again nor hides a second one of the same amount.
 */
private fun hideNotesAlreadyListed(
    entries: List<ScrupleTx>,
    canClaim: (ScrupleTx) -> Boolean,
): List<ScrupleTx> {
    fun key(tx: ScrupleTx) = tx.federationId?.lowercase() to tx.amountGrains
    val notes = entries
        .filter { it.kind == ScrupleTxKind.RESTORED && it.federationId != null }
        .groupByTo(HashMap(), ::key)
    if (notes.isEmpty()) return entries

    val hidden = HashSet<String>()
    val claimed = entries.map { tx ->
        if (!tx.kind.incoming || tx.kind == ScrupleTxKind.RESTORED || tx.restoredNoteId != null || !canClaim(tx)) {
            return@map tx
        }
        val note = notes[key(tx)]?.removeFirstOrNull() ?: return@map tx
        hidden.add(note.id)
        tx.copy(restoredNoteId = note.id)
    }
    return claimed.filterNot { it.id in hidden }
}

/**
 * Progress of the last part of a restore, which runs after the wallet is ready to use: asking the
 * mint about each past tip. [total] is 0 while relays are still being searched. Before that,
 * [publishingTipSettings] is set while the restored wallet's key is being advertised.
 */
data class TipRestoreProgress(
    val checked: Int = 0,
    val total: Int = 0,
    val publishingTipSettings: Boolean = false,
)

internal fun formatTipRestoreProgress(progress: TipRestoreProgress): String =
    when {
        progress.publishingTipSettings -> "Updating your tip settings on your relays…"
        progress.total == 0 -> "Looking for past tips on your relays…"
        else -> "Checking past tips with the mint: ${progress.checked} of ${progress.total}"
    }

/** Human-readable summary line for the post-restore banner on the Scruple home screen. */
internal fun formatRestoreSummaryMessage(report: ScrupleRestoreReport): String {
    val parts = ArrayList<String>()
    val totalBalance = report.restoredBalanceGrains + report.claimedPendingTipsGrains
    parts.add("Restored ${formatGrains(totalBalance)}")

    val noteDetail = when {
        report.unspentNotesRestored > 0L && report.totalHintsFound > report.unspentNotesRestored ->
            "${report.unspentNotesRestored} unspent ${pluralize(report.unspentNotesRestored, "note")} " +
                "(${report.totalHintsFound} historical ${pluralize(report.totalHintsFound, "note")} found on mint)"
        report.unspentNotesRestored > 0L ->
            "${report.unspentNotesRestored} unspent ${pluralize(report.unspentNotesRestored, "note")} from mint"
        report.totalHintsFound > 0L ->
            "${report.totalHintsFound} spent ${pluralize(report.totalHintsFound, "note")} found on mint"
        else ->
            "No prior notes found on mint"
    }
    parts.add(noteDetail)

    if (report.claimedPendingTipsCount > 0) {
        parts.add(
            "Claimed ${report.claimedPendingTipsCount} pending " +
                "${pluralize(report.claimedPendingTipsCount.toLong(), "tip")} " +
                "(+${formatGrains(report.claimedPendingTipsGrains)})"
        )
    }
    if (report.restoredTipTxCount > 0) {
        parts.add(
            "Restored ${report.restoredTipTxCount} Nostr " +
                "${pluralize(report.restoredTipTxCount.toLong(), "tip")} to history"
        )
    }
    return parts.joinToString(" · ")
}

private fun pluralize(count: Long, singular: String): String =
    if (count == 1L) singular else "${singular}s"
