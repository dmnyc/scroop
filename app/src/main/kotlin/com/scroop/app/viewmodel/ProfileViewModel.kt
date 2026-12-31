package com.scroop.app.viewmodel

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.media.uploadErrorText
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.Noffer
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.ProfileData
import com.scroop.app.nostr.ProfileEdit
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.BlossomRepository
import com.scroop.app.repo.EventRepository
import com.scroop.app.nostr.toHex
import com.scroop.app.repo.KeyRepository
import com.scroop.app.repo.OwnProfilePublisher
import com.scroop.app.ui.util.GifToMp4Converter
import com.scroop.app.ui.util.MediaCompressor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class ProfileViewModel(app: Application) : AndroidViewModel(app) {
    private val keyRepo = KeyRepository(app)
    private val blossomRepo = BlossomRepository(app, keyRepo.getPubkeyHex())

    private val _name = MutableStateFlow("")
    val name: StateFlow<String> = _name

    private val _about = MutableStateFlow("")
    val about: StateFlow<String> = _about

    private val _picture = MutableStateFlow("")
    val picture: StateFlow<String> = _picture

    private val _nip05 = MutableStateFlow("")
    val nip05: StateFlow<String> = _nip05

    private val _banner = MutableStateFlow("")
    val banner: StateFlow<String> = _banner

    private val _lud16 = MutableStateFlow("")
    val lud16: StateFlow<String> = _lud16

    private val _clinkOffer = MutableStateFlow("")
    val clinkOffer: StateFlow<String> = _clinkOffer

    private val _publishing = MutableStateFlow(false)
    val publishing: StateFlow<Boolean> = _publishing

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun updateName(value: String) { _name.value = value }
    fun updateAbout(value: String) { _about.value = value }
    fun updatePicture(value: String) { _picture.value = value }
    fun updateNip05(value: String) { _nip05.value = value }
    fun updateBanner(value: String) { _banner.value = value }
    fun updateLud16(value: String) { _lud16.value = value }
    fun updateClinkOffer(value: String) { _clinkOffer.value = value }

    private val _uploading = MutableStateFlow<String?>(null)
    val uploading: StateFlow<String?> = _uploading

    private var refreshJob: Job? = null

    private val fields = mapOf(
        ProfileEdit.NAME to _name,
        "about" to _about,
        "picture" to _picture,
        "nip05" to _nip05,
        "banner" to _banner,
        "lud16" to _lud16,
        ProfileEdit.CLINK_OFFER to _clinkOffer,
    )

    /** What the form was filled in with, to tell which fields the user changed. */
    private var loaded: Map<String, String> = emptyMap()
    private var loadedPubkey: String? = null

    /** Goes up each time the screen is opened. */
    private var opened = 0

    private val _saved = MutableSharedFlow<Unit>()

    /** Emits when a save is done and the screen it was made on can close. */
    val saved: SharedFlow<Unit> = _saved

    /** The fields the user changed, ready to publish. */
    private fun changes(): Map<String, String> = fields.mapNotNull { (key, field) ->
        fun clean(value: String) = if (key == ProfileEdit.CLINK_OFFER) Noffer.stripNostrPrefix(value) else value.trim()
        val value = clean(field.value)
        if (value == clean(loaded[key].orEmpty())) null else key to value
    }.toMap()

    /** Fills in the form, leaving out fields the user has already changed if [keepChanges]. */
    private fun fillIn(profile: ProfileData?, keepChanges: Boolean) {
        val fresh = mapOf(
            ProfileEdit.NAME to (profile?.displayName?.ifBlank { null } ?: profile?.name),
            "about" to profile?.about,
            "picture" to profile?.picture,
            "nip05" to profile?.nip05,
            "banner" to profile?.banner,
            "lud16" to profile?.lud16,
            ProfileEdit.CLINK_OFFER to profile?.clinkOffer,
        ).mapValues { it.value.orEmpty() }
        val changed = if (keepChanges) changes().keys else emptySet()
        for ((key, field) in fields) if (key !in changed) field.value = fresh.getValue(key)
        loaded = fresh
    }

    fun uploadImage(contentResolver: ContentResolver, uri: Uri, target: ImageTarget, signer: NostrSigner? = null) {
        _error.value = null
        viewModelScope.launch {
            try {
                _uploading.value = when (target) {
                    ImageTarget.PICTURE -> "Uploading avatar..."
                    ImageTarget.BANNER -> "Uploading banner..."
                }
                val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw Exception("Cannot read file")
                val srcMime = contentResolver.getType(uri) ?: "application/octet-stream"
                val (bytes, mime, ext) = when {
                    srcMime == "image/gif" -> GifToMp4Converter.convert(raw, getApplication())
                    srcMime.startsWith("image/") -> MediaCompressor.compressForProfile(raw, srcMime).asTriple()
                    else -> Triple(raw, srcMime, MimeTypeMap.getSingleton().getExtensionFromMimeType(srcMime) ?: "bin")
                }
                val url = blossomRepo.uploadMedia(bytes, mime, ext, signer)
                when (target) {
                    ImageTarget.PICTURE -> _picture.value = url
                    ImageTarget.BANNER -> _banner.value = url
                }
                _uploading.value = null
            } catch (e: Exception) {
                _error.value = uploadErrorText(getApplication(), e)
                _uploading.value = null
            }
        }
    }

    enum class ImageTarget { PICTURE, BANNER }

    fun loadCurrentProfile(eventRepo: EventRepository, relayPool: RelayPool? = null) {
        val pubkeyHex = keyRepo.getPubkeyHex() ?: return

        // Load from cache immediately
        opened++
        loadedPubkey = pubkeyHex
        _error.value = null
        fillIn(eventRepo.getProfileData(pubkeyHex), keepChanges = false)

        // Request fresh profile from relays + public indexers
        if (relayPool == null) return
        val subId = "editprofile"
        relayPool.closeOnAllRelays(subId)
        val filter = Filter(kinds = listOf(0), authors = listOf(pubkeyHex), limit = 1)
        val reqMsg = ClientMessage.req(subId, filter)
        relayPool.sendToAll(reqMsg)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
        }

        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            relayPool.relayEvents.collect { (event, _, subscriptionId) ->
                if (subscriptionId != subId) return@collect
                if (event.kind == 0 && event.pubkey == pubkeyHex) {
                    eventRepo.addEvent(event)
                    val updated = eventRepo.getProfileData(pubkeyHex) ?: return@collect
                    if (!_publishing.value) fillIn(updated, keepChanges = true)
                }
            }
        }
    }

    /** Saves the fields the user changed. [saved] emits when it's done, and [error] says why not. */
    fun publishProfile(relayPool: RelayPool, eventRepo: EventRepository, signer: NostrSigner? = null) {
        if (_publishing.value) return
        val s = signer ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) }
        if (s == null) {
            _error.value = "Not logged in"
            return
        }
        // While posting anonymously, this would put the account's details under the anonymous key.
        if (s.pubkeyHex != loadedPubkey) {
            _error.value = "This isn't the account you're posting as right now, so nothing was changed."
            return
        }
        val screen = opened
        val changes = changes()
        _publishing.value = true
        _error.value = null
        viewModelScope.launch {
            var failure: String? = null
            try {
                if (changes.isNotEmpty()) {
                    failure = when (OwnProfilePublisher(relayPool, eventRepo).publish(s, changes)) {
                        OwnProfilePublisher.Result.PUBLISHED -> null
                        OwnProfilePublisher.Result.PROFILE_NOT_LOADED ->
                            "Couldn't load your current profile, so nothing was changed. Check your connection and try again."
                        OwnProfilePublisher.Result.NOT_CONFIRMED ->
                            "No relay confirmed the change. Check your connection and try again."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = "Failed to publish: ${e.message}"
            } finally {
                _publishing.value = false
            }
            // The screen may have been closed and opened again meanwhile, even for another account.
            if (screen == opened) {
                if (failure == null) _saved.emit(Unit) else _error.value = failure
            } else if (failure == null && loadedPubkey == s.pubkeyHex) {
                fillIn(eventRepo.getProfileData(s.pubkeyHex), keepChanges = true)
            }
        }
    }
}
