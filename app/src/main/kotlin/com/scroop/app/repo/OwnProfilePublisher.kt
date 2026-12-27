package com.scroop.app.repo

import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.ProfileEdit
import com.scroop.app.relay.OwnProfileReader
import com.scroop.app.relay.RelayPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Publishes a change to the signed-in user's profile (kind 0). A profile is replaced as a whole, so
 * this starts from their newest one and changes only what it's told to ([ProfileEdit]). When that
 * profile can't be confirmed, nothing is published.
 */
class OwnProfilePublisher(
    private val relayPool: RelayPool,
    private val eventRepo: EventRepository,
) {
    enum class Result { PUBLISHED, PROFILE_NOT_LOADED, NOT_CONFIRMED }

    /** @param changes field name to new value. A blank value removes the field. */
    suspend fun publish(signer: NostrSigner, changes: Map<String, String>): Result = mutex.withLock {
        val pubkey = signer.pubkeyHex
        relayPool.ensureWriteRelaysConnected(timeoutMs = 5_000)
        val read = OwnProfileReader(relayPool).read(pubkey)
        val saved = withContext(Dispatchers.IO) { eventRepo.getStoredProfileEvents(pubkey) }
        val draft = ProfileEdit.draft(
            found = read.events + saved,
            complete = read.complete,
            knownAt = eventRepo.getProfileData(pubkey)?.updatedAt,
            changes = changes,
            now = System.currentTimeMillis() / 1000,
        ) ?: return Result.PROFILE_NOT_LOADED

        val event = signer.signEvent(kind = 0, content = draft.content, tags = draft.tags, createdAt = draft.createdAt)
        val message = ClientMessage.event(event)
        val outcome = relayPool.publishWithConfirmation(event.id) { relayPool.sendToWriteAndIndexers(message) }
        if (!outcome.confirmed) return Result.NOT_CONFIRMED
        eventRepo.cacheEvent(event)
        Result.PUBLISHED
    }

    private companion object {
        /** Two saves at once would both start from the same profile, and the second would undo the first. */
        val mutex = Mutex()
    }
}
