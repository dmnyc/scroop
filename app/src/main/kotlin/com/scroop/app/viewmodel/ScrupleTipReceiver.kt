package com.scroop.app.viewmodel

import android.content.Context
import android.util.Log
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.repo.scruple.ScrupleRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * `(fed_id, tree_id, leaf_index)` per the NIP's dedupe rule), then hand the token to the
 * SDK which performs the mandatory swap-on-receipt into a fresh seed-derived HD note.
 *
 * Also tracks claimed tip event IDs reactively via [claimedEventIds] and [claimingEventIds]
 * so the Notifications screen can show a "Redeemed" pill or a manual "Redeem to wallet"
 * button for any tip that wasn't auto-claimed (e.g. wallet disconnected, new federation, or
 * transient mint error).
 */
class ScrupleTipReceiver(
    context: Context,
    private val scrupleRepo: ScrupleRepository,
    private val getUserPubkey: () -> String?
) {
    companion object {
        private const val PREFS_BASE = "wisp_scruple_claimed_"
        private const val KEY_CLAIMED = "claimed_notes"
        private const val KEY_CLAIMED_EVENTS = "claimed_events"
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

    private val mutex = Mutex()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** Refresh reactive claimed state after switching Nostr accounts. */
    fun reload(pubkeyHex: String?) {
        _claimingEventIds.value = emptySet()
        _claimedEventIds.value = pubkeyHex?.let { readClaimedEvents(it) } ?: emptySet()
    }

    fun isClaimed(eventId: String): Boolean = eventId in _claimedEventIds.value

    /** Handles one event from the `tips`/`notif` subscription; ignores anything not addressed to us. */
    suspend fun handleTipEvent(event: NostrEvent) {
        if (event.kind != NipScrupleTips.KIND) return
        val myPubkey = getUserPubkey() ?: return
        val tip = NipScrupleTips.parse(event) ?: return
        if (tip.recipientPubkey != myPubkey) return
        if (!inFlight.add(event.id)) return
        _claimingEventIds.value = _claimingEventIds.value + event.id
        try {
            claim(tip, myPubkey)
        } catch (e: Exception) {
            // Leave the tip unclaimed: the user can tap "Redeem to wallet" in Notifications,
            // or the subscription re-delivers on next session.
            Log.w("ScrupleTips", "Claim failed for ${event.id.take(8)}: ${e.message}")
        } finally {
            _claimingEventIds.value = _claimingEventIds.value - event.id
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
            _claimedEventIds.value = _claimedEventIds.value + eventId
            return RedeemResult.AlreadyRedeemed
        }
        if (!inFlight.add(eventId)) {
            return RedeemResult.Failed("Redeem already in progress")
        }
        _claimingEventIds.value = _claimingEventIds.value + eventId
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
                scrupleRepo.joinFederation(fedUrl)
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

            val keys = NipScrupleTips.noteKeys(effectiveFedId, valid)
            if (keys.isEmpty()) return RedeemResult.Failed("No claimable notes in token")

            mutex.withLock {
                val claimedSet = readClaimed(myPubkey)
                if (claimedSet.containsAll(keys)) {
                    markEventClaimedLocked(myPubkey, eventId)
                    return RedeemResult.AlreadyRedeemed
                }
            }

            scrupleRepo.receive(token, isTip = true, tipperPubkey = senderPubkey)

            mutex.withLock {
                val claimedSet = readClaimed(myPubkey).toMutableSet()
                claimedSet.addAll(keys)
                writeClaimed(myPubkey, claimedSet)
                markEventClaimedLocked(myPubkey, eventId)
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
            _claimingEventIds.value = _claimingEventIds.value - eventId
            inFlight.remove(eventId)
        }
    }

    private suspend fun claim(tip: NipScrupleTips.ScrupleTip, myPubkey: String) {
        if (!scrupleRepo.isConnected.value) return
        val myScruplePk = scrupleRepo.sqisignPubkeyHex ?: return

        // Strict offline decode is a native call — keep it off the caller's thread.
        val info = withContext(Dispatchers.Default) { scrupleRepo.inspectToken(tip.token) } ?: return
        val accepted = scrupleRepo.joinedFedIds.toSet()
        val valid = NipScrupleTips.validateForRecipient(tip, info, myScruplePk, accepted) ?: return

        val keys = NipScrupleTips.noteKeys(tip.fedId, valid)
        if (keys.isEmpty()) return

        mutex.withLock {
            val claimedSet = readClaimed(myPubkey)
            if (claimedSet.containsAll(keys)) {
                markEventClaimedLocked(myPubkey, tip.eventId)
                return
            }
        }

        // SDK swaps every note in the token into our HD keychain in one STARK swap.
        scrupleRepo.receive(tip.token, isTip = true, tipperPubkey = tip.senderPubkey)

        mutex.withLock {
            val claimedSet = readClaimed(myPubkey).toMutableSet()
            claimedSet.addAll(keys)
            writeClaimed(myPubkey, claimedSet)
            markEventClaimedLocked(myPubkey, tip.eventId)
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
    }

    private fun readClaimedEvents(pubkey: String): Set<String> =
        prefsFor(pubkey).getStringSet(KEY_CLAIMED_EVENTS, emptySet())?.toSet() ?: emptySet()

    private fun writeClaimedEvents(pubkey: String, eventIds: Set<String>) {
        prefsFor(pubkey).edit().putStringSet(KEY_CLAIMED_EVENTS, eventIds).apply()
    }
}
