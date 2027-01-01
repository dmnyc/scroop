package com.scroop.app.repo

import com.scroop.app.nostr.NostrEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Publishes one list. Signing can take a while with a remote signer, and the list can change
 * meanwhile, here or in another app. What was signed is then out of date, so it is dropped and the
 * list is signed again.
 */
internal class ListPublisher<T : Any> {
    private val mutex = Mutex()

    /**
     * [draft] is the list as it is now, or null if there is nothing to publish or it isn't safe.
     * [publish] sends the event, unless the list changed since the draft: then it returns false.
     */
    suspend fun run(draft: () -> T?, sign: suspend (T) -> NostrEvent, publish: (T, NostrEvent) -> Boolean) =
        mutex.withLock {
            while (true) {
                val current = draft() ?: return
                if (publish(current, sign(current))) return
            }
        }
}
