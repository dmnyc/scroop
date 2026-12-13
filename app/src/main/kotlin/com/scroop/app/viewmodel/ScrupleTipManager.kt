package com.scroop.app.viewmodel

import android.util.Log
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Keys
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.ScrupleMintEntry
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.OutboxRouter
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.scruple.ScrupleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import money.scruple.ecash.Grains

/**
 * Sends Scruple Tips (`kind:9322`): locks eCash to the recipient's advertised `scruple_pk`
 * via [ScrupleRepository.sendP2pk], embeds the resulting `scashA...` token in a tip event,
 * and publishes it to the recipient's inbox relays plus our write/indexer relays.
 *
 * Tips coexist with zaps: callers show this flow when the recipient's kind-0 advertises
 * `scruple_pk`, and fall back to the NIP-57 zap flow otherwise.
 *
 * Anonymous tips are signed with a fresh ephemeral Nostr keypair per the NIP's privacy
 * guidance, so relays cannot link the tip back to the sender's identity.
 */
class ScrupleTipManager(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    private val eventRepo: EventRepository,
    private val scrupleRepo: ScrupleRepository,
    private val scope: CoroutineScope,
    private val getSigner: () -> NostrSigner?,
    private val getUserPubkey: () -> String?
) {
    data class TipSuccess(
        /** The `e` tag target (event id) or the recipient pubkey when tipping a profile. */
        val targetId: String,
        val recipientPubkey: String,
        val amountGrains: Long
    )

    private val _tipSent = MutableSharedFlow<TipSuccess>(extraBufferCapacity = 8)
    val tipSent: SharedFlow<TipSuccess> = _tipSent

    private val _tipError = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val tipError: SharedFlow<String> = _tipError

    private val _tipInProgress = MutableStateFlow<Set<String>>(emptySet())
    val tipInProgress: StateFlow<Set<String>> = _tipInProgress.asStateFlow()

    private val _tipAnimating = MutableStateFlow<Set<String>>(emptySet())
    val tipAnimating: StateFlow<Set<String>> = _tipAnimating.asStateFlow()

    /**
     * Locks [amountGrains] to the recipient's `scruple_pk` and publishes the tip event.
     * [eventId] targets a regular event; [aTag] targets an addressable one; both null tips
     * the profile directly.
     */
    fun sendTip(
        recipientPubkey: String,
        amountGrains: Long,
        message: String = "",
        isAnonymous: Boolean = false,
        eventId: String? = null,
        aTag: String? = null,
        eventKind: Int? = null
    ) {
        val profile = eventRepo.getProfileData(recipientPubkey)
        val scruplePk = profile?.scruplePk
        if (scruplePk == null) {
            _tipError.tryEmit("This user has no scruple_pk")
            return
        }
        val mints = profile.scrupleMints
        if (mints.isEmpty()) {
            _tipError.tryEmit("This user advertises no scruple_mints")
            return
        }
        if (!scrupleRepo.isConnected.value) {
            _tipError.tryEmit("Scruple wallet is not connected")
            return
        }
        if (amountGrains <= 0L) {
            _tipError.tryEmit("Tip amount must be positive")
            return
        }
        val inFlightKey = eventId ?: aTag ?: recipientPubkey
        scope.launch {
            _tipInProgress.value = _tipInProgress.value + inFlightKey
            try {
                val fed = pickFederation(mints)
                val receipt = scrupleRepo.sendP2pk(
                    Grains.of(amountGrains),
                    scruplePk,
                    fed.fedId,
                    nostrRecipient = recipientPubkey
                )
                val relayHint = eventId?.let { outboxRouter.getRelayHint(recipientPubkey) }
                val tags = NipScrupleTips.buildTags(
                    token = receipt.token,
                    recipientPubkey = recipientPubkey,
                    fedId = fed.fedId,
                    fedUrl = fed.url,
                    amountGrains = amountGrains,
                    targetEventId = eventId,
                    targetRelayHint = relayHint,
                    targetATag = aTag,
                    targetKind = eventKind
                )
                val event = if (isAnonymous) {
                    val kp = Keys.generate()
                    LocalSigner(kp.privkey, kp.pubkey).signEvent(NipScrupleTips.KIND, message, tags)
                } else {
                    val signer = getSigner() ?: error("No signer available")
                    signer.signEvent(NipScrupleTips.KIND, message, tags)
                }
                val msg = ClientMessage.event(event)
                outboxRouter.publishToInbox(msg, recipientPubkey)
                relayPool.sendToWriteRelays(msg)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    relayPool.sendToRelayOrEphemeral(url, msg)
                }
                eventRepo.addEvent(event)
                if (eventId != null) {
                    eventRepo.markUserScrupleTipped(eventId)
                }
                Log.i("ScrupleTips", "Sent tip ${amountGrains} grains to ${recipientPubkey.take(8)} event=${event.id.take(8)}")
                _tipSent.tryEmit(TipSuccess(inFlightKey, recipientPubkey, amountGrains))
                scope.launch {
                    _tipAnimating.value = _tipAnimating.value + inFlightKey
                    delay(1500L)
                    _tipAnimating.value = _tipAnimating.value - inFlightKey
                }
            } catch (e: Exception) {
                Log.e("ScrupleTips", "Tip failed", e)
                _tipError.tryEmit(e.message ?: "Tip failed")
            } finally {
                _tipInProgress.value = _tipInProgress.value - inFlightKey
            }
        }
    }

    /**
     * Picks a federation from the recipient's advertised `scruple_mints`: prefers one we have
     * already joined, otherwise joins their first advertised gateway on demand (the SDK
     * validates quorum safety and the deterministic federation id before accepting).
     */
    private suspend fun pickFederation(mints: List<ScrupleMintEntry>): ScrupleMintEntry {
        val joined = scrupleRepo.joinedFedIds.toSet()
        mints.firstOrNull { it.fedId in joined }?.let { return it }
        val target = mints.first()
        Log.i("ScrupleTips", "Joining recipient federation ${target.url}")
        scrupleRepo.joinFederation(target.url)
        return target
    }
}
