package com.scroop.app.viewmodel

import android.content.Context
import android.util.Log
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.repo.scruple.ScrupleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives and auto-claims Scruple Tips (`kind:9322`) addressed to the current account.
 *
 * For each incoming tip: parse the event, strictly decode the `scashA...` token offline,
 * verify the token's federation matches the `u` tag and a joined federation, verify every
 * note is P2PK-locked to this wallet's SQIsign key, skip notes already claimed (tracked by
 * `(fed_id, tree_id, leaf_index)` per the NIP's dedupe rule), then hand the token to the
 * SDK which performs the mandatory swap-on-receipt into a fresh seed-derived HD note.
 */
class ScrupleTipReceiver(
    context: Context,
    private val scrupleRepo: ScrupleRepository,
    private val getUserPubkey: () -> String?
) {
    companion object {
        private const val PREFS_BASE = "wisp_scruple_claimed_"
        private const val KEY_CLAIMED = "claimed_notes"
    }

    private val appContext = context.applicationContext

    data class ClaimedTip(
        val amountGrains: Long,
        val senderPubkey: String,
        val tipEventId: String,
        val targetEventId: String?
    )

    private val _claimed = MutableSharedFlow<ClaimedTip>(extraBufferCapacity = 16)
    /** Emits once per successfully claimed tip; drives balance refresh + notifications. */
    val claimed: SharedFlow<ClaimedTip> = _claimed

    private val mutex = Mutex()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** Handles one event from the `tips` subscription; ignores anything not addressed to us. */
    suspend fun handleTipEvent(event: NostrEvent) {
        if (event.kind != NipScrupleTips.KIND) return
        val myPubkey = getUserPubkey() ?: return
        val tip = NipScrupleTips.parse(event) ?: return
        if (tip.recipientPubkey != myPubkey) return
        if (!inFlight.add(event.id)) return
        try {
            claim(tip, myPubkey)
        } catch (e: Exception) {
            // Leave the tip unclaimed: the subscription re-delivers on next session, and
            // the SDK's write-ahead recovery handles interrupted receives.
            Log.w("ScrupleTips", "Claim failed for ${event.id.take(8)}: ${e.message}")
        } finally {
            inFlight.remove(event.id)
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
            if (claimedSet.containsAll(keys)) return
        }

        // SDK swaps every note in the token into our HD keychain in one STARK swap.
        scrupleRepo.receive(tip.token, isTip = true, tipperPubkey = tip.senderPubkey)

        mutex.withLock {
            val claimedSet = readClaimed(myPubkey).toMutableSet()
            claimedSet.addAll(keys)
            writeClaimed(myPubkey, claimedSet)
        }

        val amount = valid.notes.sumOf { it.amount.value }
        Log.i("ScrupleTips", "Claimed ${amount} grains from ${tip.senderPubkey.take(8)}")
        _claimed.tryEmit(ClaimedTip(amount, tip.senderPubkey, tip.eventId, tip.targetEventId))
    }

    private fun prefsFor(pubkey: String) =
        appContext.getSharedPreferences(PREFS_BASE + pubkey, Context.MODE_PRIVATE)

    private fun readClaimed(pubkey: String): Set<String> =
        prefsFor(pubkey).getStringSet(KEY_CLAIMED, emptySet()) ?: emptySet()

    private fun writeClaimed(pubkey: String, keys: Set<String>) {
        prefsFor(pubkey).edit().putStringSet(KEY_CLAIMED, keys).apply()
    }
}
