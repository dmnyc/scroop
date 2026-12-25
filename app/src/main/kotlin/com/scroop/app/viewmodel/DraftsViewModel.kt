package com.scroop.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.Nip09
import com.scroop.app.nostr.Nip37
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.DeletedEventsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Tracks the newest event seen per draft, so a relay with an old copy can't bring it back. */
internal class DraftVersions {
    private val newest = HashMap<String, Long>()

    /** Whether an event is at least as new as anything seen for [dTag]. */
    @Synchronized
    fun accept(dTag: String, createdAt: Long): Boolean {
        if (createdAt < (newest[dTag] ?: Long.MIN_VALUE)) return false
        newest[dTag] = createdAt
        return true
    }
}

class DraftsViewModel(app: Application) : AndroidViewModel(app) {

    private val _drafts = MutableStateFlow<List<Nip37.Draft>>(emptyList())
    val drafts: StateFlow<List<Nip37.Draft>> = _drafts

    private val versions = DraftVersions()
    private var draftsLoaded = false
    private val draftsSubId = "drafts_${System.currentTimeMillis()}"

    fun loadDrafts(relayPool: RelayPool, signer: NostrSigner?, deletedEventsRepo: DeletedEventsRepository? = null) {
        if (draftsLoaded || signer == null) return
        draftsLoaded = true

        val filter = Filter(
            kinds = listOf(Nip37.KIND_DRAFT),
            authors = listOf(signer.pubkeyHex),
            limit = 50
        )
        relayPool.sendToWriteRelays(ClientMessage.req(draftsSubId, filter))

        viewModelScope.launch(Dispatchers.Default) {
            relayPool.events.collect { event ->
                if (event.kind != Nip37.KIND_DRAFT) return@collect
                if (event.pubkey != signer.pubkeyHex) return@collect

                val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
                if (dTag != null &&
                    deletedEventsRepo?.isAddressDeleted(Nip37.KIND_DRAFT, signer.pubkeyHex, dTag) == true) {
                    _drafts.value = _drafts.value.filter { it.dTag != dTag }
                    return@collect
                }

                if (dTag != null && !versions.accept(dTag, event.created_at)) return@collect
                if (Nip37.isDeleted(event)) {
                    if (dTag != null) removeDraftLocally(dTag)
                    return@collect
                }

                try {
                    val decrypted = signer.nip44Decrypt(event.content, signer.pubkeyHex)
                    if (decrypted.isBlank()) {
                        if (dTag != null) {
                            _drafts.value = _drafts.value.filter { it.dTag != dTag }
                        }
                        return@collect
                    }
                    val draft = Nip37.parseDraft(event, decrypted) ?: return@collect
                    val current = _drafts.value.toMutableList()
                    val idx = current.indexOfFirst { it.dTag == draft.dTag }
                    if (idx >= 0) {
                        current[idx] = draft
                    } else {
                        current.add(draft)
                    }
                    _drafts.value = current.sortedByDescending { it.createdAt }
                } catch (_: Exception) {
                    // Decryption failed, skip
                }
            }
        }
    }

    fun deleteDraft(
        dTag: String,
        relayPool: RelayPool,
        signer: NostrSigner?,
        deletedEventsRepo: DeletedEventsRepository? = null
    ) {
        if (signer == null) return
        removeDraftLocally(dTag)
        // Persist locally first so any future relay response for this coord is silently dropped,
        // even before the kind 5 deletion propagates.
        deletedEventsRepo?.markDeletedAddress(Nip37.KIND_DRAFT, signer.pubkeyHex, dTag)

        viewModelScope.launch(Dispatchers.Default) {
            try {
                // NIP-09: publish an addressable-delete (kind 5 with "a" tag) so relays drop the draft.
                val deletionTags = Nip09.buildAddressableDeletionTags(Nip37.KIND_DRAFT, signer.pubkeyHex, dTag)
                val deleteEvent = signer.signEvent(kind = 5, content = "", tags = deletionTags)
                relayPool.sendToWriteRelays(ClientMessage.event(deleteEvent))

                // Also publish an empty-content replacement so clients that don't honor NIP-09
                // (or that use the replace-by-address semantics of NIP-37) still observe deletion.
                val replacement = signer.signEvent(
                    kind = Nip37.KIND_DRAFT,
                    content = "",
                    tags = Nip37.buildDraftTags(dTag, 1)
                )
                relayPool.sendToWriteRelays(ClientMessage.event(replacement))
            } catch (_: Exception) {
                // Best effort
            }
        }
    }

    fun addDraftLocally(draft: Nip37.Draft) {
        val current = _drafts.value.toMutableList()
        val idx = current.indexOfFirst { it.dTag == draft.dTag }
        if (idx >= 0) {
            current[idx] = draft
        } else {
            current.add(draft)
        }
        _drafts.value = current.sortedByDescending { it.createdAt }
    }

    fun removeDraftLocally(dTag: String) {
        _drafts.value = _drafts.value.filter { it.dTag != dTag }
    }

    fun resetLoadState() {
        draftsLoaded = false
    }
}
