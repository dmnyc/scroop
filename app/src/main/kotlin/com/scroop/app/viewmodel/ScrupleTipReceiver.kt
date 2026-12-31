package com.scroop.app.viewmodel

import android.content.Context
import android.util.Log
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.repo.scruple.ScrupleRepository
import com.scroop.app.repo.scruple.SentNote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives, auto-claims, and manually redeems Scruple Tips (`kind:9322`) addressed to the
 * current account.
 *
 * For each incoming tip: parse the event, strictly decode the `scashA...` token offline,
 * verify the token's federation matches the `u` tag and a joined federation, verify every
 * note is P2PK-locked to this wallet's SQIsign key, skip notes already claimed (tracked by
 * spend nullifier `nf` / commitment `cm` per Appendix F of the Scruple Tips NIP), then hand
 * the token to the SDK which performs the mandatory swap-on-receipt into a fresh HD note.
 *
 * Also tracks claimed tip event IDs reactively via [claimedEventIds] and [claimingEventIds]
 * so the Notifications screen can offer a manual "Redeem to wallet" action for any tip that
 * wasn't auto-claimed (e.g. wallet disconnected, new federation, or transient mint error).
 */
class ScrupleTipReceiver(
    context: Context,
    private val scrupleRepo: ScrupleRepository,
    private val getUserPubkey: () -> String?
) {
    companion object {
        private const val PREFS_BASE = "wisp_scruple_mainnet_claimed_"
        private const val KEY_CLAIMED = "claimed_notes"
        private const val KEY_CLAIMED_EVENTS = "claimed_events"
        private const val NOTE_CHECK_INTERVAL_MS = 60_000L
    }

    private val appContext = context.applicationContext

    data class ClaimedTip(
        val amountGrains: Long,
        val senderPubkey: String,
        val tipEventId: String,
        val targetEventId: String?
    )

    sealed class RedeemResult {
        data class Redeemed(val amountGrains: Long) : RedeemResult()
        object AlreadyRedeemed : RedeemResult()
        object NoWallet : RedeemResult()
        data class Failed(val message: String) : RedeemResult()
    }

    sealed class NoteTokenRedeemResult {
        data class Redeemed(val amountGrains: Long) : NoteTokenRedeemResult()
        object AlreadyRedeemed : NoteTokenRedeemResult()
        object AlreadySpent : NoteTokenRedeemResult()
        object NoWallet : NoteTokenRedeemResult()
        object LockedToOther : NoteTokenRedeemResult()
        data class Failed(val message: String) : NoteTokenRedeemResult()
    }

    private val _claimed = MutableSharedFlow<ClaimedTip>(extraBufferCapacity = 16)
    /** Emits once per successfully claimed tip; drives balance refresh + notifications. */
    val claimed: SharedFlow<ClaimedTip> = _claimed

    private val _claimedEventIds = MutableStateFlow<Set<String>>(
        getUserPubkey()?.let { readClaimedEvents(it) } ?: emptySet()
    )
    /** Tip `kind:9322` event IDs already claimed into this account's Scruple wallet. */
    val claimedEventIds: StateFlow<Set<String>> = _claimedEventIds.asStateFlow()

    private val _claimingEventIds = MutableStateFlow<Set<String>>(emptySet())
    /** Tip `kind:9322` event IDs currently being redeemed (for row-level loading indicators). */
    val claimingEventIds: StateFlow<Set<String>> = _claimingEventIds.asStateFlow()

    private val _claimedNoteKeys = MutableStateFlow<Set<String>>(
        getUserPubkey()?.let { readClaimed(it) } ?: emptySet()
    )
    /** Note claim keys (`nf:<nullifier>` or `cm:<commitment>`) already claimed into this wallet. */
    val claimedNoteKeys: StateFlow<Set<String>> = _claimedNoteKeys.asStateFlow()

    private val _spentNoteKeys = MutableStateFlow<Set<String>>(emptySet())
    /** Note keys known to have already been spent/claimed by someone else on the mint. */
    val spentNoteKeys: StateFlow<Set<String>> = _spentNoteKeys.asStateFlow()

    private val mutex = Mutex()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val noteKeyLock = Any()
    private val noteChecks = ConcurrentHashMap<String, Long>()
    private val inFlightNoteKeys = HashSet<String>()

    private fun tryAcquireNoteKeys(keys: List<String>): Boolean = synchronized(noteKeyLock) {
        if (keys.any { it in inFlightNoteKeys }) return false
        inFlightNoteKeys.addAll(keys)
        true
    }

    private fun releaseNoteKeys(keys: List<String>) = synchronized(noteKeyLock) {
        inFlightNoteKeys.removeAll(keys.toSet())
    }

    /** Refresh reactive claimed state after switching Nostr accounts. */
    fun reload(pubkeyHex: String?) {
        _claimingEventIds.value = emptySet()
        _claimedEventIds.value = pubkeyHex?.let { readClaimedEvents(it) } ?: emptySet()
        _claimedNoteKeys.value = pubkeyHex?.let { readClaimed(it) } ?: emptySet()
        _spentNoteKeys.value = emptySet()
        noteChecks.clear()
    }

    fun isClaimed(eventId: String): Boolean = eventId in _claimedEventIds.value

    /**
     * Records a `kind:9322` tip (and its note claim keys) as claimed — used by wallet restore
     * after claiming pending tips or identifying already-spent historical tips so notifications
     * and note cards stay in sync.
     */
    suspend fun markTipClaimed(eventId: String, claimKeys: List<String>) {
        val myPubkey = getUserPubkey() ?: return
        mutex.withLock {
            if (claimKeys.isNotEmpty()) {
                val claimedSet = readClaimed(myPubkey).toMutableSet()
                if (claimedSet.addAll(claimKeys)) {
                    writeClaimed(myPubkey, claimedSet)
                }
            }
            markEventClaimedLocked(myPubkey, eventId)
        }
    }

    /** Handles one event from the `tips`/`notif` subscription; ignores anything not addressed to us. */
    suspend fun handleTipEvent(event: NostrEvent) {
        if (event.kind != NipScrupleTips.KIND) return
        val myPubkey = getUserPubkey() ?: return
        val tip = NipScrupleTips.parse(event) ?: return
        if (tip.recipientPubkey != myPubkey) return
        if (!inFlight.add(event.id)) return
        _claimingEventIds.update { it + event.id }
        try {
            claim(tip, myPubkey)
        } catch (e: Exception) {
            val lower = (e.message ?: "").lowercase()
            if ("already" in lower && ("spent" in lower || "claimed" in lower || "redeemed" in lower)) {
                mutex.withLock { markEventClaimedLocked(myPubkey, event.id) }
            } else {
                // Leave the tip unclaimed: the user can tap "Redeem to wallet" in Notifications,
                // or the subscription re-delivers on next session.
                Log.w("ScrupleTips", "Claim failed for ${event.id.take(8)}: ${e.message}")
            }
        } finally {
            _claimingEventIds.update { it - event.id }
            inFlight.remove(event.id)
        }
    }

    /**
     * Explicitly redeem a Scruple tip from the Notifications screen.
     * Connects the existing Scruple wallet on demand if needed, joins the tip's advertised
     * federation URL if not yet joined, validates the P2PK lock, and swaps the token into
     * the user's HD wallet.
     */
    suspend fun redeemTip(
        eventId: String,
        token: String,
        senderPubkey: String,
        fedId: String? = null,
        fedUrl: String? = null,
        targetEventId: String? = null
    ): RedeemResult {
        val myPubkey = getUserPubkey() ?: return RedeemResult.Failed("Not logged in")
        if (eventId in readClaimedEvents(myPubkey)) {
            _claimedEventIds.update { it + eventId }
            return RedeemResult.AlreadyRedeemed
        }
        if (!inFlight.add(eventId)) {
            return RedeemResult.Failed("Redeem already in progress")
        }
        _claimingEventIds.update { it + eventId }
        try {
            if (!scrupleRepo.isConnected.value) {
                if (!scrupleRepo.hasWallet()) {
                    return RedeemResult.NoWallet
                }
                scrupleRepo.openOrCreate()
            }
            val myScruplePk = scrupleRepo.sqisignPubkeyHex
                ?: return RedeemResult.NoWallet

            // Join the tip's federation on explicit user action if we aren't a member yet.
            if (!fedId.isNullOrBlank() && fedId !in scrupleRepo.joinedFedIds && !fedUrl.isNullOrBlank()) {
                scrupleRepo.ensureFederationJoined(fedId, fedUrl)
            }

            val info = withContext(Dispatchers.Default) { scrupleRepo.inspectToken(token) }
                ?: return RedeemResult.Failed("Invalid eCash token")

            val effectiveFedId = fedId?.lowercase() ?: info.federationId.lowercase()
            val syntheticTip = NipScrupleTips.ScrupleTip(
                eventId = eventId,
                senderPubkey = senderPubkey,
                recipientPubkey = myPubkey,
                token = token,
                fedId = effectiveFedId,
                fedUrl = fedUrl,
                amountGrains = info.totalAmount.value,
                targetEventId = targetEventId,
                targetATag = null,
                targetKind = null,
                message = "",
                createdAt = System.currentTimeMillis() / 1000
            )
            val accepted = scrupleRepo.joinedFedIds.toSet()
            val valid = NipScrupleTips.validateForRecipient(syntheticTip, info, myScruplePk, accepted)
                ?: return RedeemResult.Failed(
                    if (effectiveFedId !in accepted) "Join the tip's federation first"
                    else "Tip is locked to a different Scruple wallet key"
                )

            val keys = NipScrupleTips.claimKeys(effectiveFedId, valid)
            if (keys.isEmpty()) return RedeemResult.Failed("No claimable notes in token")

            if (!tryAcquireNoteKeys(keys)) {
                return RedeemResult.Failed("Redeem already in progress")
            }
            try {
                mutex.withLock {
                    val claimedSet = readClaimed(myPubkey)
                    if (claimedSet.containsAll(keys)) {
                        markEventClaimedLocked(myPubkey, eventId)
                        return RedeemResult.AlreadyRedeemed
                    }
                }

                scrupleRepo.receive(
                    token = token,
                    isTip = true,
                    tipperPubkey = senderPubkey,
                    historyId = "tip-rx:${eventId.lowercase()}",
                )

                mutex.withLock {
                    val claimedSet = readClaimed(myPubkey).toMutableSet()
                    claimedSet.addAll(keys)
                    writeClaimed(myPubkey, claimedSet)
                    markEventClaimedLocked(myPubkey, eventId)
                }
            } finally {
                releaseNoteKeys(keys)
            }

            val amount = valid.notes.sumOf { it.amount.value }
            Log.i("ScrupleTips", "Manually redeemed $amount grains from ${senderPubkey.take(8)}")
            _claimed.tryEmit(ClaimedTip(amount, senderPubkey, eventId, targetEventId))
            return RedeemResult.Redeemed(amount)
        } catch (e: Exception) {
            val msg = e.message ?: "Redeem failed"
            val lower = msg.lowercase()
            if ("already" in lower && ("spent" in lower || "claimed" in lower || "redeemed" in lower)) {
                mutex.withLock { markEventClaimedLocked(myPubkey, eventId) }
                return RedeemResult.AlreadyRedeemed
            }
            Log.w("ScrupleTips", "Manual redeem failed for ${eventId.take(8)}: $msg")
            return RedeemResult.Failed(msg)
        } finally {
            _claimingEventIds.update { it - eventId }
            inFlight.remove(eventId)
        }
    }

    /**
     * Redeem a raw `scashA...` eCash token pasted into a note (bearer token or P2PK-locked to
     * this wallet). Connects the existing Scruple wallet on demand, auto-joins the token's
     * advertised gateway federation if needed, swaps the notes into this wallet's HD keychain,
     * and records the claimed note keys so the card stays marked redeemed across restarts.
     */
    suspend fun redeemNoteToken(rawToken: String): NoteTokenRedeemResult {
        val token = rawToken.trim()
        val info = withContext(Dispatchers.Default) { scrupleRepo.inspectToken(token) }
            ?: return NoteTokenRedeemResult.Failed("Invalid eCash token")

        val fedId = info.federationId.lowercase()
        val keys = NipScrupleTips.claimKeys(fedId, info)
        if (keys.isEmpty()) return NoteTokenRedeemResult.Failed("Token contains no notes")

        if (!tryAcquireNoteKeys(keys)) {
            return NoteTokenRedeemResult.Failed("Redeem already in progress")
        }

        try {
            val myPubkey = getUserPubkey()
            if (myPubkey != null) {
                mutex.withLock {
                    if (readClaimed(myPubkey).containsAll(keys)) {
                        _claimedNoteKeys.update { it + keys }
                        return NoteTokenRedeemResult.AlreadyRedeemed
                    }
                }
            } else if (_claimedNoteKeys.value.containsAll(keys)) {
                return NoteTokenRedeemResult.AlreadyRedeemed
            }

            if (!scrupleRepo.isConnected.value) {
                if (!scrupleRepo.hasWallet()) {
                    return NoteTokenRedeemResult.NoWallet
                }
                scrupleRepo.openOrCreate()
            }

            if (info.hasHtlc) {
                return NoteTokenRedeemResult.Failed("HTLC tokens cannot be redeemed here")
            }

            if (info.hasP2pk) {
                val myScruplePk = scrupleRepo.sqisignPubkeyHex?.lowercase()
                    ?: return NoteTokenRedeemResult.NoWallet
                val lockedToOther = info.notes.any { note ->
                    val lock = note.lock as? money.scruple.ecash.TokenLockInfo.P2pk
                    lock != null && lock.receiverPubkeyHex.lowercase() != myScruplePk
                }
                if (lockedToOther) {
                    return NoteTokenRedeemResult.LockedToOther
                }
            }

            if (fedId.isNotBlank() && fedId !in scrupleRepo.joinedFedIds) {
                if (info.gatewayUrl.isNotBlank()) {
                    scrupleRepo.ensureFederationJoined(fedId, info.gatewayUrl)
                } else {
                    return NoteTokenRedeemResult.Failed("Join this token's federation first")
                }
            }

            val receipt = scrupleRepo.receive(token, isTip = false)

            mutex.withLock {
                if (myPubkey != null) {
                    val claimedSet = readClaimed(myPubkey).toMutableSet()
                    claimedSet.addAll(keys)
                    writeClaimed(myPubkey, claimedSet)
                } else {
                    _claimedNoteKeys.update { it + keys }
                }
            }

            scrupleRepo.refresh()
            val amount = receipt.note.amount.value
            Log.i("ScrupleTips", "Redeemed $amount grains from note eCash token")
            return NoteTokenRedeemResult.Redeemed(amount)
        } catch (e: Exception) {
            val msg = e.message ?: "Redeem failed"
            if (isAlreadySpentError(msg)) {
                // Of several notes it isn't known which one was spent.
                if (keys.size == 1) _spentNoteKeys.update { it + keys }
                return NoteTokenRedeemResult.AlreadySpent
            }
            Log.w("ScrupleTips", "Note token redeem failed: $msg")
            return NoteTokenRedeemResult.Failed(msg)
        } finally {
            releaseNoteKeys(keys)
        }
    }

    /** Ask the token's mint whether it was claimed, unless that is known, and update [spentNoteKeys]. */
    suspend fun checkNoteToken(info: money.scruple.ecash.TokenInfo) {
        val account = getUserPubkey()
        val keys = NipScrupleTips.claimKeys(info.federationId.lowercase(), info)
        if (keys.isEmpty() || keys.all { it in _claimedNoteKeys.value } || keys.any { it in _spentNoteKeys.value }) return
        val now = System.currentTimeMillis()
        noteChecks.values.removeAll { now - it >= NOTE_CHECK_INTERVAL_MS }
        val check = keys.joinToString()
        if (noteChecks.putIfAbsent(check, now) != null) return
        var answered = false
        try {
            val spent = scrupleRepo.spentNotesOf(info) ?: return
            answered = true
            // Only the spent ones: anyone can put someone else's note in a token next to a spent one.
            val spentNotes = info.notes.filter { SentNote(it.treeId, it.nullifierHex.trim().lowercase()) in spent }
            val spentKeys = NipScrupleTips.claimKeys(info.federationId.lowercase(), info.copy(notes = spentNotes))
            if (getUserPubkey() == account) _spentNoteKeys.update { it + spentKeys }
        } finally {
            // Not answered, or the reader scrolled on: ask again next time.
            if (!answered) noteChecks.remove(check, now)
        }
    }

    private fun isAlreadySpentError(message: String): Boolean {
        val lower = message.lowercase()
        return ("already" in lower && ("spent" in lower || "claimed" in lower || "redeemed" in lower)) ||
            "double spend" in lower ||
            "double-spend" in lower ||
            ("nullifier" in lower && ("used" in lower || "spent" in lower || "exists" in lower || "seen" in lower))
    }

    private suspend fun claim(tip: NipScrupleTips.ScrupleTip, myPubkey: String) {
        if (!scrupleRepo.isConnected.value) return
        val myScruplePk = scrupleRepo.sqisignPubkeyHex ?: return

        // Strict offline decode is a native call — keep it off the caller's thread.
        val info = withContext(Dispatchers.Default) { scrupleRepo.inspectToken(tip.token) } ?: return
        val accepted = scrupleRepo.joinedFedIds.toSet()
        val valid = NipScrupleTips.validateForRecipient(tip, info, myScruplePk, accepted) ?: return

        val keys = NipScrupleTips.claimKeys(tip.fedId, valid)
        if (keys.isEmpty()) return

        // Reserve claim keys across concurrent events (e.g. original + forum-mirror kind:9322
        // sharing the same eCash notes) so only one coroutine calls scrupleRepo.receive().
        if (!tryAcquireNoteKeys(keys)) return
        try {
            mutex.withLock {
                val claimedSet = readClaimed(myPubkey)
                if (claimedSet.containsAll(keys)) {
                    markEventClaimedLocked(myPubkey, tip.eventId)
                    return
                }
            }

            // SDK swaps every note in the token into our HD keychain in one STARK swap.
            scrupleRepo.receive(
                token = tip.token,
                isTip = true,
                tipperPubkey = tip.senderPubkey,
                historyId = "tip-rx:${tip.eventId.lowercase()}",
                historyMemo = tip.message.trim(),
                timestampSec = tip.createdAt,
            )

            mutex.withLock {
                val claimedSet = readClaimed(myPubkey).toMutableSet()
                claimedSet.addAll(keys)
                writeClaimed(myPubkey, claimedSet)
                markEventClaimedLocked(myPubkey, tip.eventId)
            }
        } finally {
            releaseNoteKeys(keys)
        }

        val amount = valid.notes.sumOf { it.amount.value }
        Log.i("ScrupleTips", "Claimed ${amount} grains from ${tip.senderPubkey.take(8)}")
        _claimed.tryEmit(ClaimedTip(amount, tip.senderPubkey, tip.eventId, tip.targetEventId))
    }

    private fun markEventClaimedLocked(pubkey: String, eventId: String) {
        val current = readClaimedEvents(pubkey)
        if (eventId !in current) {
            val updated = current + eventId
            writeClaimedEvents(pubkey, updated)
            if (getUserPubkey() == pubkey) {
                _claimedEventIds.value = updated
            }
        } else if (getUserPubkey() == pubkey && eventId !in _claimedEventIds.value) {
            _claimedEventIds.value = current
        }
    }

    private fun prefsFor(pubkey: String) =
        appContext.getSharedPreferences(PREFS_BASE + pubkey, Context.MODE_PRIVATE)

    private fun readClaimed(pubkey: String): Set<String> =
        prefsFor(pubkey).getStringSet(KEY_CLAIMED, emptySet())?.toSet() ?: emptySet()

    private fun writeClaimed(pubkey: String, keys: Set<String>) {
        prefsFor(pubkey).edit().putStringSet(KEY_CLAIMED, keys).apply()
        if (getUserPubkey() == pubkey) {
            _claimedNoteKeys.value = keys.toSet()
        }
    }

    private fun readClaimedEvents(pubkey: String): Set<String> =
        prefsFor(pubkey).getStringSet(KEY_CLAIMED_EVENTS, emptySet())?.toSet() ?: emptySet()

    private fun writeClaimedEvents(pubkey: String, eventIds: Set<String>) {
        prefsFor(pubkey).edit().putStringSet(KEY_CLAIMED_EVENTS, eventIds).apply()
    }
}
