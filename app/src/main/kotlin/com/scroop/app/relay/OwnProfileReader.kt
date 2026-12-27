package com.scroop.app.relay

import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Copies of one user's profile, and whether enough relays answered to trust there is nothing newer. */
class OwnProfileCopies(val events: List<NostrEvent>, val complete: Boolean)

/**
 * Reads the signed-in user's profile before it is replaced. A relay that times out, refuses, or
 * can't be reached has not said that there is no profile.
 */
class OwnProfileReader(private val relayPool: RelayPool) {
    /** How far one relay has been read. */
    data class RelayRead(
        /** The user saves to this relay. */
        val write: Boolean,
        /** It said it had sent everything. */
        val done: Boolean,
        /** It sent a profile. */
        val found: Boolean,
    )

    suspend fun read(pubkey: String): OwnProfileCopies = coroutineScope {
        val writeUrls = relayPool.getWriteRelayUrls().toSet()
        // The pool doesn't say which relay finished, so each one gets a subscription of its own.
        val batch = counter.getAndIncrement()
        val urls = (writeUrls + RelayConfig.DEFAULT_INDEXER_RELAYS).withIndex()
            .associate { (i, url) -> "$SUB_PREFIX$batch-$i" to url }

        val events = ConcurrentLinkedQueue<NostrEvent>()
        val found = ConcurrentHashMap.newKeySet<String>()
        val done = ConcurrentHashMap.newKeySet<String>()
        fun reads() = urls.map { (subId, url) -> RelayRead(url in writeUrls, subId in done, subId in found) }

        // Listening starts before asking, so that no answer is missed.
        val eventJob = launch(start = CoroutineStart.UNDISPATCHED) {
            relayPool.relayEvents.collect { (event, _, subId) ->
                if (subId in urls && event.kind == 0 && event.pubkey == pubkey) {
                    events.add(event)
                    found.add(subId)
                }
            }
        }
        val doneJob = launch(start = CoroutineStart.UNDISPATCHED) {
            relayPool.eoseSignals.collect { if (it in urls) done.add(it) }
        }
        try {
            val filter = Filter(kinds = listOf(0), authors = listOf(pubkey), limit = 1)
            val asked = urls.filter { (subId, url) ->
                relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(subId, filter), skipBadCheck = true)
            }
            val started = now()
            var enoughSince: Long? = null
            while (now() - started < TIMEOUT_MS) {
                val pending = asked.filterKeys { it !in done }
                if (pending.isEmpty()) break
                if (isComplete(reads())) {
                    // Enough is known. Give the rest a moment, since one may hold something newer.
                    val since = enoughSince ?: now().also { enoughSince = it }
                    val slow = pending.values.any(relayPool::isRelayConnected)
                    if (now() - since >= if (slow) SLOW_GRACE_MS else DOWN_GRACE_MS) break
                }
                delay(50)
            }
            // A profile and the end of the answer arrive on separate flows. Let the first catch up.
            delay(100)
        } finally {
            eventJob.cancel()
            doneJob.cancel()
            urls.keys.forEach(relayPool::closeOnAllRelays)
        }
        OwnProfileCopies(events.toList(), isComplete(reads()))
    }

    private fun now() = System.nanoTime() / 1_000_000

    companion object {
        /** The pool drops events it has already seen, except on subscriptions named `editprofile`. */
        private const val SUB_PREFIX = "editprofile-save-"
        private const val TIMEOUT_MS = 10_000L

        /** How long the remaining relays get once enough have answered: connected, or not. */
        private const val SLOW_GRACE_MS = 2_000L
        private const val DOWN_GRACE_MS = 1_000L

        private val counter = AtomicInteger()

        /**
         * - A profile was found: at least as many relays must have sent one as there are relays the
         *   user saves to that never finished, and so could hold a newer one.
         * - None was found: most relays must say so, and at least half of those the user saves to.
         */
        fun isComplete(reads: Collection<RelayRead>): Boolean {
            val writes = reads.filter { it.write }
            if (reads.any { it.found }) {
                val answered = reads.count { it.found && it.done }
                return answered > 0 && answered >= writes.count { !it.done }
            }
            return reads.count { it.done } * 2 > reads.size && writes.count { it.done } * 2 >= writes.size
        }
    }
}
