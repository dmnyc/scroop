package com.scroop.app.viewmodel

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.LocalSigner
import com.scroop.app.nostr.Noffer
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.ProfileData
import com.scroop.app.relay.RelayConfig
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.BlossomRepository
import com.scroop.app.repo.EventRepository
import com.scroop.app.nostr.toHex
import com.scroop.app.repo.KeyRepository
import com.scroop.app.ui.util.GifToMp4Converter
import com.scroop.app.ui.util.MediaCompressor
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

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

    // Scruple advertisement carried through profile edits so editing name/bio never
    // silently drops `scruple_pk` / `scruple_mints` from kind:0. Overwritten from the
    // live wallet in publishProfile when the Scruple wallet is connected.
    private var scruplePk: String? = null
    private var scrupleMints: List<com.scroop.app.nostr.ScrupleMintEntry> = emptyList()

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

    fun uploadImage(contentResolver: ContentResolver, uri: Uri, target: ImageTarget, signer: NostrSigner? = null) {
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
                _error.value = "Upload failed: ${e.message}"
                _uploading.value = null
            }
        }
    }

    enum class ImageTarget { PICTURE, BANNER }

    fun loadCurrentProfile(eventRepo: EventRepository, relayPool: RelayPool? = null) {
        val pubkeyHex = keyRepo.getPubkeyHex() ?: return

        // Load from cache immediately
        val profile = eventRepo.getProfileData(pubkeyHex)
        if (profile != null) {
            _name.value = profile.displayName?.ifBlank { null } ?: profile.name ?: ""
            _about.value = profile.about ?: ""
            _picture.value = profile.picture ?: ""
            _nip05.value = profile.nip05 ?: ""
            _banner.value = profile.banner ?: ""
            _lud16.value = profile.lud16 ?: ""
            _clinkOffer.value = profile.clinkOffer ?: ""
            scruplePk = profile.scruplePk
            scrupleMints = profile.scrupleMints
        }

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
                    _name.value = updated.displayName?.ifBlank { null } ?: updated.name ?: ""
                    _about.value = updated.about ?: ""
                    _picture.value = updated.picture ?: ""
                    _nip05.value = updated.nip05 ?: ""
                    _banner.value = updated.banner ?: ""
                    _lud16.value = updated.lud16 ?: ""
                    _clinkOffer.value = updated.clinkOffer ?: ""
                    scruplePk = updated.scruplePk
                    scrupleMints = updated.scrupleMints
                }
            }
        }
    }

    fun publishProfile(
        relayPool: RelayPool,
        signer: NostrSigner? = null,
        scrupleRepo: com.scroop.app.repo.scruple.ScrupleRepository? = null,
        eventRepo: EventRepository? = null
    ): Boolean {
        val s = signer ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) }
        if (s == null) {
            _error.value = "Not logged in"
            return false
        }

        return try {
            _publishing.value = true

            // Live Scruple wallet wins: publish its key and joined federations.
            if (scrupleRepo?.isConnected?.value == true) {
                scrupleRepo.sqisignPubkeyHex?.let { pk ->
                    scruplePk = pk
                    val liveMints = scrupleRepo.advertisedMints
                    if (liveMints.isNotEmpty()) scrupleMints = liveMints
                }
            }

            val content = buildJsonObject {
                if (_name.value.isNotBlank()) {
                    put("display_name", JsonPrimitive(_name.value))
                    put("name", JsonPrimitive(_name.value))
                }
                if (_about.value.isNotBlank()) put("about", JsonPrimitive(_about.value))
                if (_picture.value.isNotBlank()) put("picture", JsonPrimitive(_picture.value))
                if (_nip05.value.isNotBlank()) put("nip05", JsonPrimitive(_nip05.value))
                if (_banner.value.isNotBlank()) put("banner", JsonPrimitive(_banner.value))
                if (_lud16.value.isNotBlank()) put("lud16", JsonPrimitive(_lud16.value))
                if (_clinkOffer.value.isNotBlank()) {
                    put("clink_offer", JsonPrimitive(Noffer.stripNostrPrefix(_clinkOffer.value)))
                }
                scruplePk?.let { pk ->
                    put("scruple_pk", JsonPrimitive(pk))
                    if (scrupleMints.isNotEmpty()) {
                        put("scruple_mints", kotlinx.serialization.json.buildJsonArray {
                            scrupleMints.forEach { m ->
                                add(buildJsonObject {
                                    put("fed_id", JsonPrimitive(m.fedId))
                                    put("url", JsonPrimitive(m.url))
                                })
                            }
                        })
                    }
                }
            }.toString()

            val advertisedPk = scruplePk
            val advertisedMints = scrupleMints
            viewModelScope.launch {
                try {
                    relayPool.ensureWriteRelaysConnected(timeoutMs = 5_000)
                    val event = s.signEvent(kind = 0, content = content)
                    val msg = ClientMessage.event(event)
                    val outcome = relayPool.publishWithConfirmation(event.id) {
                        relayPool.sendToWriteAndIndexers(msg)
                    }
                    eventRepo?.cacheEvent(event)
                    if (outcome.confirmed && advertisedPk != null && advertisedMints.isNotEmpty()) {
                        scrupleRepo?.setLastPublishedProfileSignature(
                            ProfileData.scrupleAdvertisementSignature(advertisedPk, advertisedMints)
                        )
                    }
                    _error.value = null
                } catch (e: Exception) {
                    _error.value = "Failed to publish: ${e.message}"
                } finally {
                    _publishing.value = false
                }
            }
            true
        } catch (e: Exception) {
            _error.value = "Failed to publish: ${e.message}"
            _publishing.value = false
            false
        }
    }
}
