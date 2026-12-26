package com.scroop.app.viewmodel

import android.util.Log
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Keys
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.Nip7D
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.ScrupleMintEntry
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.OutboxRouter
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.scruple.ScrupleRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import money.scruple.ecash.Grains
import java.security.SecureRandom

/**
 * Sends Scruple Tips (`kind:9322`): locks eCash to the recipient's advertised `kind:10022`
 * active SQIsign `pubkey` via [ScrupleRepository.sendP2pkWithContext], embeds the resulting
 * `scashA...` token and attribution `salt` in a tip event, and publishes it to the recipient's
 * `kind:10022` relays (plus NIP-65 inbox fallback, write relays, and indexers).
 *
 * Tips coexist with zaps: callers show this flow when the recipient advertises a valid Scruple
 * tip configuration (`kind:10022`, with legacy `kind:0` fallback), and fall back to the NIP-57
 * zap flow otherwise.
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

    private val inFlightTracker = ScrupleKeyTracker()
    val tipInProgress: StateFlow<Set<String>> = inFlightTracker.activeKeys

    private val animatingTracker = ScrupleKeyTracker()
    val tipAnimating: StateFlow<Set<String>> = animatingTracker.activeKeys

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
        eventKind: Int? = null,
        forumTopicId: String? = null,
        forumRelayUrl: String? = null,
        publishToForumRelay: (suspend (NostrEvent) -> Result<NostrEvent>)? = null
    ) {
        val profile = eventRepo.getProfileData(recipientPubkey)
        val scrupleConfig = eventRepo.getScrupleTipConfig(recipientPubkey)
        val scruplePk = scrupleConfig?.pubkey ?: profile?.scruplePk
        if (scruplePk == null) {
            _tipError.tryEmit("This user has no Scruple tip key")
            return
        }
        val mints = scrupleConfig?.mints?.takeIf { it.isNotEmpty() } ?: profile?.scrupleMints.orEmpty()
        if (mints.isEmpty()) {
            _tipError.tryEmit("This user advertises no Scruple mints")
            return
        }
        val tipRelays = scrupleConfig?.relays?.takeIf { it.isNotEmpty() } ?: profile?.scrupleRelays.orEmpty()
        if (!scrupleRepo.isConnected.value) {
            _tipError.tryEmit("Scruple wallet is not connected")
            return
        }
        if (amountGrains <= 0L) {
            _tipError.tryEmit("Tip amount must be positive")
            return
        }
        val inFlightKey = eventId ?: aTag ?: recipientPubkey
        if (!inFlightTracker.tryAcquireExclusive(inFlightKey)) {
            return
        }
        val job = scope.launch(Dispatchers.IO) {
            try {
                val fed = pickFederation(mints, amountGrains)
                val swapFee = scrupleRepo.swapFeeGrains(fed.fedId)
                if (swapFee != null && amountGrains <= swapFee) {
                    _tipError.tryEmit("Tip amount must exceed federation swap fee ($swapFee grains)")
                    return@launch
                }
                // Choose the signing identity before creating the note so context_hash binds
                // the exact `kind:9322` pubkey (including ephemeral keys for anonymous tips).
                val eventSigner: NostrSigner = if (isAnonymous) {
                    val kp = Keys.generate()
                    LocalSigner(kp.privkey, kp.pubkey)
                } else {
                    getSigner() ?: error("No signer available")
                }
                val saltBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
                val saltHex = saltBytes.joinToString("") { "%02x".format(it) }
                val contextHash = NipScrupleTips.computeContextHash(
                    senderPubkey = eventSigner.pubkeyHex,
                    recipientPubkey = recipientPubkey,
                    targetEventId = eventId,
                    targetATag = aTag
                )
                val receipt = scrupleRepo.sendP2pkWithContext(
                    amount = Grains.of(amountGrains),
                    receiverPubkeyHex = scruplePk,
                    contextHashHex = contextHash,
                    saltHex = saltHex,
                    federationId = fed.fedId,
                    nostrRecipient = recipientPubkey
                )
                val relayHint = eventId?.let {
                    tipRelays.firstOrNull() ?: outboxRouter.getRelayHint(recipientPubkey)
                }
                val tags = NipScrupleTips.buildTags(
                    token = receipt.token,
                    recipientPubkey = recipientPubkey,
                    fedId = fed.fedId,
                    fedUrl = fed.url,
                    amountGrains = amountGrains,
                    targetEventId = eventId,
                    targetRelayHint = relayHint,
                    targetATag = aTag,
                    targetKind = eventKind,
                    salt = saltHex
                )
                val event = eventSigner.signEvent(NipScrupleTips.KIND, message, tags)
                val msg = ClientMessage.event(event)
                for (url in tipRelays) {
                    relayPool.sendToRelayOrEphemeral(url, msg)
                }
                outboxRouter.publishToInbox(msg, recipientPubkey)
                relayPool.sendToWriteRelays(msg)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    relayPool.sendToRelayOrEphemeral(url, msg)
                }
                eventRepo.addEvent(event)
                if (eventId != null) {
                    eventRepo.markUserScrupleTipped(eventId)
                }
                // Mirror to the NIP-70 forum relay when signing locally (including anonymous
                // tips, which always use a fresh local ephemeral LocalSigner). Non-anonymous
                // remote-signer accounts skip mirroring to avoid prompting an external signer
                // twice for one tip; the tip is still fetched into the thread via public relays.
                if (forumTopicId != null && publishToForumRelay != null && eventSigner is LocalSigner) {
                    runCatching {
                        val normalizedForumRelay = forumRelayUrl?.let { Nip7D.normalizeRelayUrl(it) }
                        val forumTags = buildList {
                            add(Nip7D.PROTECTED_TAG)
                            addAll(tags)
                            if (!normalizedForumRelay.isNullOrBlank()) {
                                add(listOf("E", forumTopicId.lowercase(), normalizedForumRelay))
                            } else {
                                add(listOf("E", forumTopicId.lowercase()))
                            }
                        }
                        val forumEvent = eventSigner.signEvent(NipScrupleTips.KIND, message, forumTags)
                        publishToForumRelay(forumEvent).getOrThrow()
                    }.onFailure { err ->
                        Log.w("ScrupleTips", "Forum relay mirror publish failed: ${err.message}")
                    }
                } else if (forumTopicId != null && publishToForumRelay != null) {
                    Log.d("ScrupleTips", "Skipping NIP-70 forum relay mirror for remote signer; tip published to public relays")
                }
                Log.i("ScrupleTips", "Sent tip ${amountGrains} grains to ${recipientPubkey.take(8)} event=${event.id.take(8)}")
                _tipSent.tryEmit(TipSuccess(inFlightKey, recipientPubkey, amountGrains))
                scope.launch {
                    animatingTracker.acquire(inFlightKey)
                    try {
                        delay(1500L)
                    } finally {
                        animatingTracker.release(inFlightKey)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ScrupleTips", "Tip failed", e)
                _tipError.tryEmit(e.message ?: "Tip failed")
            } catch (e: LinkageError) {
                Log.e("ScrupleTips", "Tip failed (native linkage)", e)
                _tipError.tryEmit("Scruple native library error: ${e.message ?: e::class.simpleName}")
            }
        }
        job.invokeOnCompletion {
            inFlightTracker.release(inFlightKey)
        }
    }

    /**
     * Picks a federation from the recipient's advertised `kind:10022` `mint` tags: prefers one
     * we have already joined (favoring one with enough balance for [amountGrains]), otherwise
     * tries joining each advertised gateway in order (the SDK validates network match,
     * `3M > 2N` quorum safety, and deterministic `federation_id` before accepting).
     */
    private suspend fun pickFederation(
        mints: List<ScrupleMintEntry>,
        amountGrains: Long
    ): ScrupleMintEntry {
        val joined = scrupleRepo.joinedFedIds.map { it.lowercase() }.toSet()
        val joinedCandidates = mints.filter { it.fedId.lowercase() in joined }
        if (joinedCandidates.isNotEmpty()) {
            val funded = joinedCandidates.firstOrNull { candidate ->
                val fee = scrupleRepo.swapFeeGrains(candidate.fedId) ?: 0L
                scrupleRepo.balanceForFederation(candidate.fedId) >= amountGrains + fee
            }
            return funded ?: joinedCandidates.first()
        }
        var lastError: Exception? = null
        for (target in mints) {
            try {
                Log.i("ScrupleTips", "Joining recipient federation ${target.url}")
                scrupleRepo.ensureFederationJoined(target.fedId, target.url)
                return target
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ScrupleTips", "Failed to join recipient federation ${target.url}: ${e.message}")
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Could not join any of the recipient's Scruple mints")
    }
}

/**
 * Thread-safe reference-counted set of active keys exposed as a [StateFlow].
 * Prevents overlapping tips on the same target from prematurely clearing the active state
 * when the first tip finishes while a second is still running.
 */
internal class ScrupleKeyTracker {
    private val lock = Any()
    private val counts = HashMap<String, Int>()
    private val _activeKeys = MutableStateFlow<Set<String>>(emptySet())
    val activeKeys: StateFlow<Set<String>> = _activeKeys.asStateFlow()

    fun acquire(key: String) {
        synchronized(lock) {
            counts[key] = (counts[key] ?: 0) + 1
            _activeKeys.value = counts.keys.toSet()
        }
    }

    /** Atomically acquires [key] only if not currently active; prevents double-sends on rapid re-taps. */
    fun tryAcquireExclusive(key: String): Boolean = synchronized(lock) {
        if ((counts[key] ?: 0) > 0) return false
        counts[key] = 1
        _activeKeys.value = counts.keys.toSet()
        true
    }

    fun release(key: String) {
        synchronized(lock) {
            val remaining = (counts[key] ?: 0) - 1
            if (remaining <= 0) counts.remove(key) else counts[key] = remaining
            _activeKeys.value = counts.keys.toSet()
        }
    }
}
