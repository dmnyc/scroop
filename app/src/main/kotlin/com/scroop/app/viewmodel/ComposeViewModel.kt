package com.scroop.app.viewmodel

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.SystemClock
import android.webkit.MimeTypeMap
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.scroop.app.media.MediaNotCleanException
import com.scroop.app.media.uploadErrorText
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Keys
import com.scroop.app.nostr.Nip10
import com.scroop.app.nostr.Nip30
import com.scroop.app.nostr.Nip18
import com.scroop.app.nostr.Nip22
import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.Nip37
import com.scroop.app.nostr.Nip68
import com.scroop.app.nostr.Nip69
import com.scroop.app.nostr.Nip71
import com.scroop.app.nostr.Nip88
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.NostrUriData
import com.scroop.app.nostr.toHex
import com.scroop.app.relay.OutboxRouter
import com.scroop.app.relay.RelayPool
import com.scroop.app.repo.Gif
import com.scroop.app.repo.BlossomRepository
import com.scroop.app.repo.ContactRepository
import com.scroop.app.repo.DmRepository
import com.scroop.app.repo.KeyRepository
import com.scroop.app.repo.PrivateReplyPublisher
import com.scroop.app.repo.MentionCandidate
import com.scroop.app.repo.MentionSearchRepository
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.InterfacePreferences
import com.scroop.app.repo.ProfileRepository
import com.scroop.app.repo.RelayListRepository
import com.scroop.app.R
import com.scroop.app.ui.component.ComposerMedia
import com.scroop.app.ui.component.attachableUrls
import com.scroop.app.ui.component.composeNoteContent
import com.scroop.app.ui.component.draftMediaTags
import com.scroop.app.ui.component.draftText
import com.scroop.app.ui.component.imetaTags
import com.scroop.app.ui.component.moveItem
import com.scroop.app.ui.component.noteReferenceRange
import com.scroop.app.ui.component.parseDraftMedia
import com.scroop.app.ui.component.pastedNoteReference
import com.scroop.app.ui.component.removalRange
import com.scroop.app.ui.component.trackedLinks
import com.scroop.app.ui.component.sanitizeAltText
import com.scroop.app.ui.component.toImetaEntry
import com.scroop.app.ui.component.toVideoMeta
import com.scroop.app.ui.util.GifToMp4Converter
import com.scroop.app.ui.util.MediaCompressor
import com.scroop.app.util.MediaProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val NOSTR_URI_REGEX = Regex("nostr:(npub1[a-z0-9]{58}|nprofile1[a-z0-9]+|note1[a-z0-9]{58}|nevent1[a-z0-9]+)")
// Matches bare bech32 IDs not already preceded by "nostr:" or embedded in a URL
private val BARE_BECH32_REGEX = Regex("(?<!nostr:)(?<![a-z0-9/.:#])((note1|nevent1|npub1|nprofile1|naddr1)[a-z0-9]{10,})")
private val HASHTAG_REGEX = Regex("(?:^|(?<=\\s))#([\\p{L}\\p{M}0-9_]+)")

/** Tracks an inserted @mention as a range in the compose text, mapped to its pubkey. */
data class Mention(val start: Int, val end: Int, val pubkey: String)

private fun restoreMentionsFromState(state: SavedStateHandle): List<Mention> {
    val raw = state.get<Array<String>>("draft_mentions") ?: return emptyList()
    return raw.mapNotNull { entry ->
        val parts = entry.split(',', limit = 3)
        if (parts.size != 3) return@mapNotNull null
        val start = parts[0].toIntOrNull() ?: return@mapNotNull null
        val end = parts[1].toIntOrNull() ?: return@mapNotNull null
        Mention(start, end, parts[2])
    }
}

private fun restoreMediaFromState(state: SavedStateHandle): List<ComposerMedia> =
    state.get<String>("draft_media")?.let {
        runCatching { Json.decodeFromString<List<ComposerMedia>>(it) }.getOrNull()
    }.orEmpty()

private fun restoreQuoteFromState(state: SavedStateHandle): NostrEvent? =
    state.get<String>("draft_quote")?.let { runCatching { NostrEvent.fromJson(it) }.getOrNull() }

class ComposeViewModel(app: Application, private val savedStateHandle: SavedStateHandle) : AndroidViewModel(app) {
    private val keyRepo = KeyRepository(app)
    private val interfacePrefs = InterfacePreferences(app)
    val blossomRepo = BlossomRepository(app, keyRepo.getPubkeyHex())

    fun reloadBlossomRepo() {
        blossomRepo.reload(keyRepo.getPubkeyHex())
    }

    private val _content = MutableStateFlow(
        TextFieldValue(savedStateHandle.get<String>("draft_content") ?: "")
    )
    val content: StateFlow<TextFieldValue> = _content

    /**
     * Goes up each time the app changes the text, rather than the user. A change that puts back what
     * was there before leaves [content] equal, so without this the text field wouldn't hear of it.
     */
    private val _contentSyncVersion = MutableStateFlow(0)
    val contentSyncVersion: StateFlow<Int> = _contentSyncVersion

    private fun replaceContent(value: TextFieldValue) {
        _content.value = value
        savedStateHandle["draft_content"] = value.text
        _contentSyncVersion.value++
    }

    private val _publishing = MutableStateFlow(false)
    val publishing: StateFlow<Boolean> = _publishing

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _uploadProgress = MutableStateFlow<String?>(null)
    val uploadProgress: StateFlow<String?> = _uploadProgress

    /** The draft's images and videos in publish order. Their URLs aren't in the text. */
    private val _media = MutableStateFlow(restoreMediaFromState(savedStateHandle))
    val media: StateFlow<List<ComposerMedia>> = _media

    private fun setMedia(media: List<ComposerMedia>) {
        _media.value = media
        savedStateHandle["draft_media"] = Json.encodeToString(media)
    }

    /** A note quoted by pasting its link, as opposed to one the composer was opened to quote. */
    private val _pastedQuote = MutableStateFlow(restoreQuoteFromState(savedStateHandle))
    val pastedQuote: StateFlow<NostrEvent?> = _pastedQuote

    private val _lookingUpQuote = MutableStateFlow(false)
    val lookingUpQuote: StateFlow<Boolean> = _lookingUpQuote
    private var quoteLookup: Job? = null
    private var openedToQuote = false

    private fun setPastedQuote(quote: NostrEvent?) {
        _pastedQuote.value = quote
        // Saved state is limited to about 1 MB for the whole app, so only what the preview needs of a
        // long note is kept. Publishing uses just its id and author.
        savedStateHandle["draft_quote"] =
            quote?.let { it.copy(content = it.content.take(10_000), tags = it.tags.take(100)) }?.toJson()
    }

    /** Called when the screen opens, with whether it was opened to quote a note. */
    fun configureForQuote(quoting: Boolean) {
        openedToQuote = quoting
    }

    private val _countdownSeconds = MutableStateFlow<Int?>(null)
    val countdownSeconds: StateFlow<Int?> = _countdownSeconds

    private val _countdownTotalSeconds = MutableStateFlow(0)
    val countdownTotalSeconds: StateFlow<Int> = _countdownTotalSeconds

    /** When the undo countdown began, in [SystemClock.elapsedRealtime] time. */
    private val _countdownStartedAt = MutableStateFlow(0L)
    val countdownStartedAt: StateFlow<Long> = _countdownStartedAt

    private val _mentionQuery = MutableStateFlow<String?>(null)
    val mentionQuery: StateFlow<String?> = _mentionQuery

    private val _mentionCandidates = MutableStateFlow<List<MentionCandidate>>(emptyList())
    val mentionCandidates: StateFlow<List<MentionCandidate>> = _mentionCandidates

    private val _mentions = MutableStateFlow<List<Mention>>(restoreMentionsFromState(savedStateHandle))
    val mentions: StateFlow<List<Mention>> = _mentions

    private val _hashtags = MutableStateFlow<List<String>>(emptyList())
    val hashtags: StateFlow<List<String>> = _hashtags

    private val _explicit = MutableStateFlow(false)
    val explicit: StateFlow<Boolean> = _explicit

    fun toggleExplicit() {
        _explicit.value = !_explicit.value
    }

    private val _privateReply = MutableStateFlow(false)
    val privateReply: StateFlow<Boolean> = _privateReply

    // Locked = the user is replying to a private reply, so the new reply must also be private
    // (sending publicly would attach an e-tag to the rumor id on public relays, leaking metadata).
    private val _privateReplyLocked = MutableStateFlow(false)
    val privateReplyLocked: StateFlow<Boolean> = _privateReplyLocked

    fun togglePrivateReply() {
        if (_privateReplyLocked.value) return
        _privateReply.value = !_privateReply.value
    }

    /** Called by ComposeScreen when the screen mounts with [replyTo]; auto-enables
     *  + locks the private toggle if [replyTo] is itself a private reply we received. */
    fun configureForReply(replyTo: NostrEvent?) {
        val isReplyingToPrivate = replyTo != null && eventRepo?.isPrivate(replyTo.id) == true
        _privateReplyLocked.value = isReplyingToPrivate
        if (isReplyingToPrivate) _privateReply.value = true
    }

    private val _powEnabled = MutableStateFlow(false)
    val powEnabled: StateFlow<Boolean> = _powEnabled

    fun initPowState(enabled: Boolean) {
        _powEnabled.value = enabled
    }

    fun togglePow(powPrefs: com.scroop.app.repo.PowPreferences) {
        val newValue = !_powEnabled.value
        _powEnabled.value = newValue
        powPrefs.setNotePowEnabled(newValue)
    }

    private val _galleryMode = MutableStateFlow(false)
    val galleryMode: StateFlow<Boolean> = _galleryMode

    /**
     * Set (or clear, when blank-after-trim) the alt text for [url]. The
     * trimmed, ALT_TEXT_MAX_CHARS-capped value is what gets stored and
     * later emitted.
     */
    fun setAltText(url: String, rawAlt: String) {
        val alt = sanitizeAltText(rawAlt)
        setMedia(_media.value.map { if (it.url == url) it.copy(alt = alt) else it })
    }

    companion object {
        const val MAX_GALLERY_IMAGES = 21
        private const val QUOTE_LOOKUP_MS = 8_000L
        private const val MEDIA_LOOKUP_MS = 8_000L
    }

    fun toggleGalleryMode() {
        _galleryMode.value = !_galleryMode.value
        if (_galleryMode.value) _pollEnabled.value = false
    }

    private val _pollEnabled = MutableStateFlow(false)
    val pollEnabled: StateFlow<Boolean> = _pollEnabled

    private val _pollOptions = MutableStateFlow(listOf("", ""))
    val pollOptions: StateFlow<List<String>> = _pollOptions

    private val _pollType = MutableStateFlow(Nip88.PollType.SINGLECHOICE)
    val pollType: StateFlow<Nip88.PollType> = _pollType

    private val _isZapPoll = MutableStateFlow(false)
    val isZapPoll: StateFlow<Boolean> = _isZapPoll

    private val _zapPollMinSats = MutableStateFlow<Long?>(null)
    val zapPollMinSats: StateFlow<Long?> = _zapPollMinSats

    private val _zapPollMaxSats = MutableStateFlow<Long?>(null)
    val zapPollMaxSats: StateFlow<Long?> = _zapPollMaxSats

    private val _zapPollConsensus = MutableStateFlow<Int?>(null)
    val zapPollConsensus: StateFlow<Int?> = _zapPollConsensus

    fun togglePoll() {
        _pollEnabled.value = !_pollEnabled.value
        if (_pollEnabled.value) _galleryMode.value = false
    }

    fun updatePollOption(index: Int, text: String) {
        val options = _pollOptions.value.toMutableList()
        if (index in options.indices) {
            options[index] = text
            _pollOptions.value = options
        }
    }

    fun addPollOption() {
        if (_pollOptions.value.size < 10) {
            _pollOptions.value = _pollOptions.value + ""
        }
    }

    fun removePollOption(index: Int) {
        if (_pollOptions.value.size > 2 && index in _pollOptions.value.indices) {
            _pollOptions.value = _pollOptions.value.toMutableList().apply { removeAt(index) }
        }
    }

    fun togglePollType() {
        _pollType.value = if (_pollType.value == Nip88.PollType.SINGLECHOICE)
            Nip88.PollType.MULTIPLECHOICE else Nip88.PollType.SINGLECHOICE
    }

    fun toggleZapPoll() {
        _isZapPoll.value = !_isZapPoll.value
        if (_isZapPoll.value) {
            _pollType.value = Nip88.PollType.SINGLECHOICE
        }
    }

    fun setZapPollMinSats(value: Long?) { _zapPollMinSats.value = value }
    fun setZapPollMaxSats(value: Long?) { _zapPollMaxSats.value = value }
    fun setZapPollConsensus(value: Int?) { _zapPollConsensus.value = value?.coerceIn(0, 100) }

    private var mentionStartIndex: Int = -1
    private var countdownJob: Job? = null
    private var pendingPublish: (() -> Unit)? = null
    private var mentionSearchRepo: MentionSearchRepository? = null
    private var eventRepo: EventRepository? = null
    private var dmRepo: DmRepository? = null
    private var relayListRepo: RelayListRepository? = null
    private var initialized = false

    var currentDraftId: String? = null
        private set

    /** Called once a post that came from a saved draft is out, to delete that draft. */
    var onDraftPublished: ((dTag: String, relayPool: RelayPool, signer: NostrSigner) -> Unit)? = null

    fun init(
        profileRepo: ProfileRepository,
        contactRepo: ContactRepository,
        relayPool: RelayPool,
        eventRepo: EventRepository? = null,
        eventPersistence: com.scroop.app.db.EventPersistence? = null,
        dmRepo: DmRepository? = null,
        relayListRepo: RelayListRepository? = null
    ) {
        if (initialized) return
        initialized = true
        this.eventRepo = eventRepo
        this.dmRepo = dmRepo
        this.relayListRepo = relayListRepo
        mentionSearchRepo = MentionSearchRepository(profileRepo, contactRepo, relayPool, keyRepo).also {
            it.eventPersistence = eventPersistence
        }
        // Forward candidates from search repo
        viewModelScope.launch {
            mentionSearchRepo!!.candidates.collect { _mentionCandidates.value = it }
        }
    }

    fun uploadMedia(uris: List<Uri>, contentResolver: ContentResolver, signer: NostrSigner? = null) {
        _error.value = null
        viewModelScope.launch {
            val total = uris.size
            for ((index, uri) in uris.withIndex()) {
                // Gallery mode limits: 1 video max, 21 images max, no mixing
                if (_galleryMode.value) {
                    val mime = contentResolver.getType(uri) ?: ""
                    // GIFs are transcoded to MP4 during upload, so treat them as video for gallery constraints.
                    val isVideo = mime.startsWith("video/") || mime == "image/gif"
                    val current = _media.value
                    if (isVideo && current.isNotEmpty()) {
                        _error.value = "Video gallery posts can only contain one video"
                        break
                    }
                    if (isVideo && total > 1) {
                        _error.value = "Video gallery posts can only contain one video"
                        break
                    }
                    if (!isVideo && current.any { it.isVideo }) {
                        _error.value = "Cannot mix images and videos in a gallery post"
                        break
                    }
                    if (!isVideo && current.size >= MAX_GALLERY_IMAGES) {
                        _error.value = "Gallery posts can contain up to $MAX_GALLERY_IMAGES images"
                        break
                    }
                }
                try {
                    _uploadProgress.value = if (total > 1) "Uploading ${index + 1}/$total..." else "Uploading..."
                    val (rawBytes, rawMime, rawExt) = readFileFromUri(contentResolver, uri)
                    val (bytes, mime, ext) = when {
                        rawMime == "image/gif" -> GifToMp4Converter.convert(rawBytes, getApplication())
                        rawMime.startsWith("image/") -> MediaCompressor.compressForContent(rawBytes, rawMime).asTriple()
                        else -> Triple(rawBytes, rawMime, rawExt)
                    }
                    // Probe the processed bytes so the imeta describes what's uploaded.
                    val probed = MediaProbe.probe(bytes, mime, getApplication<Application>().cacheDir)
                    val url = blossomRepo.uploadMedia(bytes, mime, ext, signer)
                    val item = ComposerMedia(url, probed.mimeType, probed.dim, probed.thumbhash, probed.blurhash)
                    setMedia(_media.value + item)
                } catch (e: MediaNotCleanException) {
                    // Keep going: the others can still be uploaded.
                    _error.value = uploadErrorText(getApplication(), e)
                } catch (e: Exception) {
                    _error.value = uploadErrorText(getApplication(), e)
                    break
                }
            }
            _uploadProgress.value = null
        }
    }

    fun removeMedia(index: Int) {
        val url = _media.value.getOrNull(index)?.url ?: return
        setMedia(_media.value.filterIndexed { i, _ -> i != index })
        // Publishing waits for lookups, so don't leave one running for nothing.
        if (_media.value.none { it.url == url }) mediaLookups.remove(url)?.cancel()
    }

    fun moveMedia(from: Int, to: Int) {
        setMedia(moveItem(_media.value, from, to))
    }

    /** Pasted media and GIFs still being read for its `imeta` details, by URL. */
    private val mediaLookups = mutableMapOf<String, Job>()

    /** Turns the first pasted image or video link still in the text into an attachment. */
    fun attachPastedUrl() {
        val text = _content.value.text
        val range = attachableUrls(text).firstOrNull() ?: return
        val url = text.substring(range)
        setMedia(_media.value + ComposerMedia(url))
        removeFromText(range)
        lookUpMedia(url)
    }

    /** Attaches a [gif] from the picker. It's already hosted, so nothing is uploaded. */
    fun attachGif(gif: Gif) {
        setMedia(_media.value + ComposerMedia(gif))
        lookUpMedia(gif.url)
    }

    /** Reads what the `imeta` tag says about [url] from the file itself. */
    private fun lookUpMedia(url: String) {
        if (mediaLookups[url]?.isActive == true) return
        mediaLookups[url] = viewModelScope.launch {
            val probed = MediaProbe.fetch(url, getApplication<Application>().cacheDir) ?: return@launch
            setMedia(_media.value.map {
                if (it.url != url || it.thumbhash != null || it.blurhash != null) it
                else it.copy(
                    mimeType = probed.mimeType ?: it.mimeType,
                    dim = probed.dim ?: it.dim,
                    thumbhash = probed.thumbhash,
                    blurhash = probed.blurhash
                )
            })
        }
    }

    /** A post holds one quote, and private replies and gallery posts can't carry any. */
    private fun canQuotePastedNote(): Boolean =
        !openedToQuote && _pastedQuote.value == null && !_privateReply.value && !_galleryMode.value

    /**
     * Quotes the note [bech32] links to. The link stays in the text until the note is found, so if
     * it never is, the post still has the link.
     */
    private fun quotePastedNote(bech32: String) {
        val repo = eventRepo ?: return
        val ref = Nip19.decodeNostrUri("nostr:$bech32") as? NostrUriData.NoteRef ?: return
        if (!canQuotePastedNote() || quoteLookup?.isActive == true) return
        quoteLookup = viewModelScope.launch {
            _lookingUpQuote.value = true
            try {
                val note = repo.getEvent(ref.eventId) ?: withTimeoutOrNull(QUOTE_LOOKUP_MS) {
                    repo.requestQuotedEvent(ref.eventId, ref.relays)
                    repo.observeEvent(ref.eventId).filterNotNull().first()
                }
                val range = noteReferenceRange(_content.value.text, bech32) ?: return@launch
                if (note == null) {
                    _error.value = getApplication<Application>().getString(R.string.compose_quote_not_found)
                } else if (canQuotePastedNote() && !repo.isPrivate(note.id)) {
                    setPastedQuote(note)
                    removeFromText(range)
                }
            } finally {
                _lookingUpQuote.value = false
            }
        }
    }

    fun removePastedQuote() = setPastedQuote(null)

    private fun removeFromText(token: IntRange) {
        val value = _content.value
        val range = removalRange(value.text, token)
        val removed = range.last + 1 - range.first
        shiftMentions(range.first, range.last + 1, -removed)
        fun moved(position: Int) = when {
            position <= range.first -> position
            position > range.last -> position - removed
            else -> range.first
        }
        val text = value.text.removeRange(range)
        val updated = TextFieldValue(text, TextRange(moved(value.selection.start), moved(value.selection.end)))
        replaceContent(updated)
        detectMentionQuery(updated)
        detectHashtags(text)
    }

    /** Takes the tracking codes off these [urls] wherever they are in the text. */
    fun cleanTrackedLinks(urls: Set<String>) {
        val value = _content.value
        var text = value.text
        var selection = value.selection
        // Last one first, so the earlier ones stay where they are.
        for (link in trackedLinks(text).filter { it.url in urls }.asReversed()) {
            val start = link.range.first
            val end = link.range.last + 1
            val delta = link.clean.length - link.url.length
            fun moved(position: Int) = when {
                position <= start -> position
                position >= end -> position + delta
                else -> minOf(position, start + link.clean.length)
            }
            shiftMentions(start, end, delta)
            text = text.replaceRange(start, end, link.clean)
            selection = TextRange(moved(selection.start), moved(selection.end))
        }
        if (text == value.text) return
        val updated = TextFieldValue(text, selection)
        replaceContent(updated)
        // The list of people to mention may be open, and its @ may have moved.
        detectMentionQuery(updated)
        detectHashtags(text)
    }

    /** Moves mentions after an edit of [start] until [end] that changed the length by [delta]. */
    private fun shiftMentions(start: Int, end: Int, delta: Int) {
        _mentions.value = _mentions.value.mapNotNull { m ->
            when {
                end <= m.start -> m.copy(start = m.start + delta, end = m.end + delta)
                start >= m.end -> m
                else -> null // edit overlaps the mention range — user is breaking it; drop
            }
        }
        saveMentionsToState()
    }

    fun updateContent(value: TextFieldValue) {
        val prev = _content.value
        // Shift/drop tracked mention ranges based on the edit delta between prev and value.
        if (prev.text != value.text) {
            val (editStart, oldEnd, newEnd) = diffRange(prev.text, value.text)
            if (editStart >= 0) {
                shiftMentions(editStart, oldEnd, newEnd - oldEnd)
            }
        }

        // Auto-prefix bare bech32 IDs with nostr:
        val prefixed = prefixBareBech32(value)
        if (prefixed.text != value.text) {
            val (start, end, _) = diffRange(value.text, prefixed.text)
            shiftMentions(start, end, prefixed.text.length - value.text.length)
        }
        if (prefixed.text != value.text) {
            replaceContent(prefixed)
        } else {
            _content.value = prefixed
            savedStateHandle["draft_content"] = prefixed.text
        }
        detectMentionQuery(prefixed)
        detectHashtags(prefixed.text)
        pastedNoteReference(prev.text, value.text, value.selection.end)?.let { quotePastedNote(it) }
    }

    /** Returns (editStart, oldEnd, newEnd) for the minimal edit between [old] and [new].
     *  editStart is the first differing index; oldEnd/newEnd are the exclusive ends of the
     *  changed regions in [old] and [new] respectively. Returns (-1,-1,-1) if strings are equal. */
    private fun diffRange(old: String, new: String): Triple<Int, Int, Int> {
        if (old == new) return Triple(-1, -1, -1)
        val maxPrefix = minOf(old.length, new.length)
        var prefix = 0
        while (prefix < maxPrefix && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        val maxSuffix = minOf(old.length - prefix, new.length - prefix)
        while (suffix < maxSuffix && old[old.length - 1 - suffix] == new[new.length - 1 - suffix]) suffix++
        return Triple(prefix, old.length - suffix, new.length - suffix)
    }

    private fun prefixBareBech32(value: TextFieldValue): TextFieldValue {
        val text = value.text
        val match = BARE_BECH32_REGEX.find(text) ?: return value
        // Validate it's actually a decodable bech32 before prefixing
        val bare = match.groupValues[1]
        val valid = try {
            Nip19.decodeNostrUri("nostr:$bare") != null
        } catch (_: Exception) { false }
        if (!valid) return value

        val newText = text.substring(0, match.range.first) + "nostr:" + text.substring(match.range.first)
        val cursorShift = if (value.selection.start > match.range.first) 6 else 0
        return TextFieldValue(newText, TextRange(value.selection.start + cursorShift))
    }

    private fun detectMentionQuery(value: TextFieldValue) {
        val text = value.text
        val cursor = value.selection.start

        if (cursor == 0 || text.isEmpty()) {
            clearMentionState()
            return
        }

        // Walk backwards from cursor to find @ trigger
        var atIndex = -1
        for (i in (cursor - 1) downTo 0) {
            val c = text[i]
            if (c == '@') {
                // Valid trigger: at start of text or preceded by whitespace/newline
                if (i == 0 || text[i - 1].isWhitespace()) {
                    atIndex = i
                }
                break
            }
            if (c.isWhitespace()) break
        }

        if (atIndex == -1) {
            clearMentionState()
            return
        }

        mentionStartIndex = atIndex
        val query = text.substring(atIndex + 1, cursor)
        _mentionQuery.value = query
        mentionSearchRepo?.search(query, viewModelScope)
    }

    private fun detectHashtags(text: String) {
        _hashtags.value = HASHTAG_REGEX.findAll(text)
            .map { it.groupValues[1].lowercase() }
            .distinct()
            .toList()
    }

    private fun clearMentionState() {
        _mentionQuery.value = null
        mentionStartIndex = -1
        mentionSearchRepo?.clear()
    }

    fun selectMention(candidate: MentionCandidate) {
        val value = _content.value
        val text = value.text
        val cursor = value.selection.start

        if (mentionStartIndex < 0 || mentionStartIndex > text.length) {
            clearMentionState()
            return
        }

        val displayName = sanitizeMentionDisplay(candidate)
        val insert = "@$displayName"
        val before = text.substring(0, mentionStartIndex)
        val after = if (cursor < text.length) text.substring(cursor) else ""
        val newText = before + insert + after
        val newCursor = before.length + insert.length

        // The replaced range is [mentionStartIndex, cursor); new content has length `insert.length` there.
        val replacedLen = cursor - mentionStartIndex
        val lenDelta = insert.length - replacedLen
        val shifted = _mentions.value.mapNotNull { m ->
            when {
                m.end <= mentionStartIndex -> m
                m.start >= cursor -> m.copy(start = m.start + lenDelta, end = m.end + lenDelta)
                else -> null // range overlaps replaced @query — drop (shouldn't normally happen)
            }
        }
        val newMention = Mention(before.length, before.length + insert.length, candidate.profile.pubkey)
        _mentions.value = shifted + newMention
        saveMentionsToState()

        replaceContent(TextFieldValue(newText, TextRange(newCursor)))
        clearMentionState()
    }

    private fun sanitizeMentionDisplay(candidate: MentionCandidate): String {
        val raw = candidate.profile.displayName?.takeIf { it.isNotBlank() }
            ?: candidate.profile.name?.takeIf { it.isNotBlank() }
            ?: return candidate.profile.pubkey.take(8) + "…" + candidate.profile.pubkey.takeLast(4)
        // Strip whitespace and leading @ so the mention remains a single token and mention detection
        // can't re-trigger on a name that itself contains spaces.
        return raw.trim().removePrefix("@").replace(Regex("\\s+"), "_")
    }


    fun publish(
        relayPool: RelayPool,
        replyTo: NostrEvent? = null,
        quoteTo: NostrEvent? = null,
        onSuccess: () -> Unit = {},
        outboxRouter: OutboxRouter? = null,
        signer: NostrSigner? = null,
        onNotePublished: (() -> Unit)? = null,
        powManager: PowManager? = null,
        powPrefs: com.scroop.app.repo.PowPreferences? = null,
        resolvedEmojis: Map<String, String> = emptyMap()
    ) {
        val rawText = _content.value.text
        val (materialized, _) = materializeMentions(rawText, _mentions.value)
        // A gallery post's media goes in its tags and its text is only the caption.
        val text = if (_galleryMode.value) materialized.trim() else composeNoteContent(materialized, _media.value)
        val quote = quoteTo ?: _pastedQuote.value

        // Gallery posts can have an empty caption — the media is the content
        if (text.isBlank() && !_galleryMode.value && _pastedQuote.value == null) {
            _error.value = getApplication<Application>().getString(R.string.error_post_empty)
            return
        }
        if (_galleryMode.value && _media.value.isEmpty()) {
            _error.value = "Gallery post requires at least one uploaded image or video"
            return
        }

        val s = signer
        if (s == null) {
            _error.value = getApplication<Application>().getString(R.string.error_not_logged_in)
            return
        }

        val interfacePrefs = InterfacePreferences(getApplication())
        val isReply = replyTo != null
        val useTimer = interfacePrefs.isPostUndoTimerEnabled() && (!isReply || interfacePrefs.isPostUndoTimerForReplies())
        val timerSeconds = interfacePrefs.getPostUndoTimerSeconds()

        _publishing.value = true
        if (!useTimer || timerSeconds <= 0) {
            viewModelScope.launch {
                try {
                    val sentCount = publishNote(text, s, relayPool, replyTo, quote, outboxRouter, powManager, powPrefs, resolvedEmojis)
                    if (sentCount == 0) return@launch
                    onNotePublished?.invoke()
                    onSuccess()
                } catch (e: Exception) {
                    _error.value = getApplication<Application>().getString(R.string.error_publish_failed, e.message ?: "Unknown error")
                    _publishing.value = false
                }
            }
            return
        }
        startCountdown(text, s, relayPool, replyTo, quote, outboxRouter, onSuccess, onNotePublished, powManager, powPrefs, resolvedEmojis, timerSeconds)
    }

    private fun startCountdown(
        content: String,
        signer: NostrSigner,
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        quoteTo: NostrEvent?,
        outboxRouter: OutboxRouter?,
        onSuccess: () -> Unit,
        onNotePublished: (() -> Unit)? = null,
        powManager: PowManager? = null,
        powPrefs: com.scroop.app.repo.PowPreferences? = null,
        resolvedEmojis: Map<String, String> = emptyMap(),
        seconds: Int = 10
    ) {
        countdownJob?.cancel()
        pendingPublish = {
            viewModelScope.launch {
                try {
                    val sentCount = publishNote(content, signer, relayPool, replyTo, quoteTo, outboxRouter, powManager, powPrefs, resolvedEmojis)
                    if (sentCount == 0) return@launch
                    onNotePublished?.invoke()
                    onSuccess()
                } catch (e: Exception) {
                    _error.value = getApplication<Application>().getString(R.string.error_publish_failed, e.message ?: "Unknown error")
                    _publishing.value = false
                }
            }
        }
        _countdownTotalSeconds.value = seconds
        _countdownStartedAt.value = SystemClock.elapsedRealtime()
        _countdownSeconds.value = seconds
        countdownJob = viewModelScope.launch {
            for (i in (seconds - 1) downTo 1) {
                delay(1000)
                _countdownSeconds.value = i
            }
            delay(1000)
            _countdownSeconds.value = null
            pendingPublish?.invoke()
            pendingPublish = null
        }
    }

    fun cancelPublish() {
        countdownJob?.cancel()
        countdownJob = null
        pendingPublish = null
        _countdownSeconds.value = null
        _publishing.value = false
    }

    fun publishNow() {
        countdownJob?.cancel()
        countdownJob = null
        _countdownSeconds.value = null
        pendingPublish?.invoke()
        pendingPublish = null
    }

    /** Publishes a note and stores the event ID. Returns the number of relays sent to (0 = failure, -1 = handed to PowManager). */
    private suspend fun publishNote(
        content: String,
        signer: NostrSigner,
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        quoteTo: NostrEvent? = null,
        outboxRouter: OutboxRouter? = null,
        powManager: PowManager? = null,
        powPrefs: com.scroop.app.repo.PowPreferences? = null,
        resolvedEmojis: Map<String, String> = emptyMap()
    ): Int {
        // Give pasted media a moment to be read, so its details make it into the note.
        withTimeoutOrNull(MEDIA_LOOKUP_MS) { mediaLookups.values.toList().joinAll() }
        val tags = mutableListOf<List<String>>()
        if (_explicit.value) {
            tags.add(listOf("content-warning", ""))
        }
        // Null unless this is a public text reply to a comment. Private replies are always
        // kind 1, and polls and gallery posts have their own kinds.
        var commentTags: List<List<String>>? = null
        if (replyTo != null) {
            val hint = outboxRouter?.getRelayHint(replyTo.pubkey) ?: ""
            if (!_privateReply.value && !_galleryMode.value && !_pollEnabled.value) {
                commentTags = Nip22.buildReplyTags(replyTo, hint)
            }
            tags.addAll(commentTags ?: Nip10.buildReplyTags(replyTo, hint))
        }

        val (mentionedPubkeys, _) = extractNostrRefs(content)
        val existingPubkeys = tags.filter { it.firstOrNull() == "p" }.map { it[1] }.toSet()
        for (pubkey in mentionedPubkeys) {
            if (pubkey !in existingPubkeys) {
                tags.add(listOf("p", pubkey))
            }
        }

        // NIP-17 private reply: gift-wrap to the recipient's DM relays instead of publishing
        // publicly. The compose UI hides the toggle in gallery/poll/schedule/quote modes, so we
        // branch before those tag-building paths and emit just the reply + mentions + hashtags
        // + emojis inside the encrypted rumor.
        if (replyTo != null && _privateReply.value) {
            for (hashtag in _hashtags.value) tags.add(listOf("t", hashtag))
            tags.addAll(imetaTags(_media.value))
            tags.addAll(Nip30.buildEmojiTagsForContent(content, resolvedEmojis))
            if (interfacePrefs.isClientTagEnabled()) tags.add(listOf("client", "Scroop"))
            return publishPrivateReply(content, replyTo, tags, signer, relayPool, powPrefs)
        }

        val finalContent = if (quoteTo != null) {
            val quoteHint = outboxRouter?.getRelayHint(quoteTo.pubkey) ?: ""
            tags.addAll(Nip18.buildQuoteTags(quoteTo, quoteHint))
            val relayHints = if (quoteHint.isNotEmpty()) listOf(quoteHint) else emptyList()
            Nip18.appendNoteUri(content, quoteTo.id, relayHints, quoteTo.pubkey)
        } else {
            content
        }

        for (hashtag in _hashtags.value) {
            tags.add(listOf("t", hashtag))
        }

        // Build poll tags if poll is enabled
        val eventKind: Int
        if (_galleryMode.value) {
            val media = _media.value
            if (media.isEmpty()) {
                _error.value = "Gallery post requires at least one uploaded image or video"
                _publishing.value = false
                return 0
            }
            val video = media.firstOrNull { it.isVideo }
            if (video != null) {
                val size = video.dim?.split('x')?.mapNotNull { it.toIntOrNull() }
                val isVertical = size?.size == 2 && size[1] > size[0]
                tags.addAll(Nip71.buildVideoTags(title = null, media = listOf(video.toVideoMeta()), hashtags = _hashtags.value))
                eventKind = if (isVertical) Nip71.KIND_VIDEO_VERTICAL else Nip71.KIND_VIDEO_HORIZONTAL
            } else {
                tags.addAll(Nip68.buildPictureTags(title = null, media = media.map { it.toImetaEntry() }, hashtags = _hashtags.value))
                eventKind = Nip68.KIND_PICTURE
            }
        } else if (_pollEnabled.value) {
            val nonBlankOptions = _pollOptions.value
                .filter { it.isNotBlank() }
            if (nonBlankOptions.size < 2) {
                _error.value = getApplication<Application>().getString(R.string.error_poll_options)
                _publishing.value = false
                return 0
            }
            val pollRelays = relayPool.getWriteRelayUrls()
            if (_isZapPoll.value) {
                val zapPollOptions = nonBlankOptions.mapIndexed { i, label ->
                    Nip69.ZapPollOption(i, label.trim())
                }
                tags.addAll(Nip69.buildZapPollTags(
                    options = zapPollOptions,
                    valueMinimum = _zapPollMinSats.value,
                    valueMaximum = _zapPollMaxSats.value,
                    consensusThreshold = _zapPollConsensus.value,
                    relayUrls = pollRelays
                ))
                eventKind = Nip69.KIND_ZAP_POLL
            } else {
                val nip88Options = nonBlankOptions.mapIndexed { i, label ->
                    Nip88.PollOption(i.toString(), label.trim())
                }
                tags.addAll(Nip88.buildPollTags(nip88Options, _pollType.value, relayUrls = pollRelays))
                eventKind = Nip88.KIND_POLL
            }
        } else {
            eventKind = if (commentTags != null) Nip22.KIND_COMMENT else 1
        }

        if (!_galleryMode.value) tags.addAll(imetaTags(_media.value))

        // Add emoji tags for any :shortcode: references in the content
        tags.addAll(Nip30.buildEmojiTagsForContent(content, resolvedEmojis))

        if (interfacePrefs.isClientTagEnabled()) {
            tags.add(listOf("client", "Scroop"))
        }

        // Pubkeys whose inbox relays should also receive this note: the reply target plus
        // anyone mentioned in the content. Dedup happens inside OutboxRouter.publishToInbox.
        val inboxPubkeys = buildSet {
            replyTo?.pubkey?.let { add(it) }
            if (commentTags != null) {
                replyTo?.let { Nip22.getRootAuthor(it) }?.let { add(it) }
            }
            addAll(mentionedPubkeys)
        }

        // Hand off to PowManager for background mining if PoW enabled
        if (_powEnabled.value && powManager != null) {
            val draftId = takeDraftId()
            powManager.submitNote(
                signer = signer,
                content = finalContent,
                tags = tags,
                kind = eventKind,
                inboxPubkeys = inboxPubkeys,
                onPublished = {
                    // Only now: mining can fail or be canceled, and the draft is the only copy left.
                    deleteDraftOnPublish(relayPool, signer, draftId)
                    if (replyTo != null) {
                        eventRepo?.addReplyCount(replyTo.id, "pow-pending")
                        val rootId = Nip22.getRootScopeId(replyTo) ?: Nip10.getRootId(replyTo)
                        if (rootId != null && rootId != replyTo.id) {
                            eventRepo?.addReplyCount(rootId, "pow-pending")
                        }
                    }
                }
            )
            replaceContent(TextFieldValue())
            _mentions.value = emptyList()
            savedStateHandle.remove<String>("draft_content")
            savedStateHandle.remove<Array<String>>("draft_mentions")
            clearAttachments()
            _error.value = null
            _publishing.value = false
            return -1
        }

        val event = signer.signEvent(kind = eventKind, content = finalContent, tags = tags)
        android.util.Log.d("GALLERY", "[ComposeVM] publishNote kind=$eventKind id=${event.id.take(12)} content='${finalContent.take(50)}' tags=${tags.size} galleryMode=${_galleryMode.value} media=${_media.value.size}")
        val msg = ClientMessage.event(event)
        val doSend = {
            if (outboxRouter != null && inboxPubkeys.isNotEmpty()) {
                outboxRouter.publishToInbox(msg, inboxPubkeys)
            } else {
                relayPool.sendToWriteRelays(msg)
            }
        }
        // Success is gated on a NIP-20 OK from at least one relay. A send that
        // merely enqueued into OkHttp is not delivery: after device sleep the
        // sockets can be half-open, where isConnected is stale and the enqueue
        // "succeeds" into a connection the relay already dropped.
        var outcome = relayPool.publishWithConfirmation(event.id, send = doSend)
        // If no relays were reachable, try reconnecting write relays and retry once
        if (outcome.sentCount == 0) {
            val reconnected = relayPool.ensureWriteRelaysConnected()
            if (reconnected > 0) {
                outcome = relayPool.publishWithConfirmation(event.id, send = doSend)
            }
        }
        if (outcome.sentCount == 0) {
            _error.value = getApplication<Application>().getString(R.string.error_no_relays_connected)
            _publishing.value = false
            return 0
        }
        if (!outcome.confirmed) {
            // Sent but nothing acknowledged: recycle the write sockets and
            // resend the same signed event. Relays dedupe by event id, so a
            // resend can never duplicate the note.
            if (relayPool.cycleWriteRelays() > 0) {
                outcome = relayPool.publishWithConfirmation(event.id, send = doSend)
            }
        }
        if (!outcome.confirmed) {
            // Keep the composed text and publishing state intact so the user
            // can retry instead of silently losing the note.
            _error.value = getApplication<Application>().getString(R.string.error_publish_unconfirmed)
            _publishing.value = false
            return 0
        }
        // Insert into feed so the note appears immediately without waiting for relay echo
        eventRepo?.addEvent(event)
        if (replyTo != null) {
            // Increment on direct parent so the PostCard showing replyTo updates
            eventRepo?.addReplyCount(replyTo.id, event.id)
            // Also increment on root so the thread root PostCard updates
            val rootId = Nip22.getRootScopeId(replyTo) ?: Nip10.getRootId(replyTo)
            if (rootId != null && rootId != replyTo.id) {
                eventRepo?.addReplyCount(rootId, event.id)
            }
        }
        deleteDraftOnPublish(relayPool, signer)
        replaceContent(TextFieldValue())
        savedStateHandle.remove<String>("draft_content")
        clearAttachments()
        _error.value = null
        _publishing.value = false
        return outcome.sentCount
    }

    private suspend fun publishPrivateReply(
        content: String,
        replyTo: NostrEvent,
        replyTags: List<List<String>>,
        signer: NostrSigner,
        relayPool: RelayPool,
        powPrefs: com.scroop.app.repo.PowPreferences? = null
    ): Int {
        val dmRepoLocal = dmRepo
        if (dmRepoLocal == null) {
            _error.value = getApplication<Application>().getString(R.string.error_publish_failed, "DM repo unavailable")
            _publishing.value = false
            return 0
        }

        val difficulty = if (_powEnabled.value && powPrefs != null) powPrefs.getNoteDifficulty() else 0

        val result = try {
            PrivateReplyPublisher.send(
                signer = signer,
                relayPool = relayPool,
                dmRepo = dmRepoLocal,
                relayListRepo = relayListRepo,
                eventRepo = eventRepo,
                replyTo = replyTo,
                content = content,
                baseTags = replyTags,
                targetDifficulty = difficulty
            )
        } catch (e: Exception) {
            _error.value = getApplication<Application>().getString(R.string.error_publish_failed, e.message ?: "wrap failed")
            _publishing.value = false
            return 0
        }

        if (result.sentCount == 0) {
            _error.value = getApplication<Application>().getString(R.string.error_no_relays_connected)
            _publishing.value = false
            return 0
        }

        deleteDraftOnPublish(relayPool, signer)
        replaceContent(TextFieldValue())
        _mentions.value = emptyList()
        savedStateHandle.remove<String>("draft_content")
        savedStateHandle.remove<Array<String>>("draft_mentions")
        clearAttachments()
        _error.value = null
        _publishing.value = false
        _privateReply.value = false

        return result.sentCount
    }

    private fun saveMentionsToState() {
        savedStateHandle["draft_mentions"] = _mentions.value.map { "${it.start},${it.end},${it.pubkey}" }.toTypedArray()
    }

    /** Builds the publish-ready content by splicing tracked mention ranges into nostr:nprofile URIs.
     *  Stale ranges (beyond text length) are skipped defensively. */
    private fun materializeMentions(text: String, mentions: List<Mention>): Pair<String, Set<String>> {
        if (mentions.isEmpty()) return text to emptySet()
        val sorted = mentions.filter { it.start in 0..text.length && it.end in it.start..text.length }
            .sortedByDescending { it.start }
        var out = text
        val pubkeys = mutableSetOf<String>()
        for (m in sorted) {
            val uri = "nostr:" + Nip19.nprofileEncode(m.pubkey)
            out = out.substring(0, m.start) + uri + out.substring(m.end)
            pubkeys.add(m.pubkey)
        }
        return out to pubkeys
    }

    private fun extractNostrRefs(content: String): Pair<Set<String>, Set<String>> {
        val pubkeys = mutableSetOf<String>()
        val eventIds = mutableSetOf<String>()
        for (match in NOSTR_URI_REGEX.findAll(content)) {
            val bech32 = match.groupValues[1]
            try {
                when (val data = Nip19.decodeNostrUri("nostr:$bech32")) {
                    is com.scroop.app.nostr.NostrUriData.ProfileRef -> pubkeys.add(data.pubkey)
                    is com.scroop.app.nostr.NostrUriData.NoteRef -> eventIds.add(data.eventId)
                    is com.scroop.app.nostr.NostrUriData.AddressRef -> {}
                    null -> {}
                }
            } catch (_: Exception) {}
        }
        return pubkeys to eventIds
    }

    private fun readFileFromUri(
        contentResolver: ContentResolver,
        uri: Uri
    ): Triple<ByteArray, String, String> {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw Exception("Cannot read file")
        val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin"
        return Triple(bytes, mimeType, ext)
    }

    fun loadDraft(draft: Nip37.Draft) {
        currentDraftId = draft.dTag
        clearAttachments()
        openedToQuote = false
        // Drafts are plain notes. The screen turns private replies back on if this answers one.
        _galleryMode.value = false
        _pollEnabled.value = false
        _privateReply.value = false
        _privateReplyLocked.value = false
        val media = parseDraftMedia(draft.tags)
        // A pasted quote is saved as a link on the last line.
        val quoteId = draft.tags.firstOrNull { it.size >= 2 && it[0] == "q" }?.get(1)
        val quoteLink = draft.content.substringAfterLast('\n').removePrefix("nostr:").takeIf {
            quoteId != null && (Nip19.decodeNostrUri("nostr:$it") as? NostrUriData.NoteRef)?.eventId == quoteId
        }
        val body = if (quoteLink == null) draft.content else draft.content.removeSuffix(quoteLink).removeSuffix("nostr:").removeSuffix("\n")
        val text = listOfNotNull(draftText(body, media).ifEmpty { null }, quoteLink?.let { "nostr:$it" }).joinToString("\n")
        replaceContent(TextFieldValue(text, TextRange(text.length)))
        detectHashtags(text)
        // Any left over belong to the text this replaces. A draft has its mentions spelled out.
        _mentions.value = emptyList()
        saveMentionsToState()
        setMedia(media)
        quoteLink?.let { quotePastedNote(it) }
    }

    private fun clearAttachments() {
        setMedia(emptyList())
        mediaLookups.values.forEach { it.cancel() }
        mediaLookups.clear()
        quoteLookup?.cancel()
        setPastedQuote(null)
    }

    /** Whether there's anything worth saving as a draft. */
    fun hasDraftContent(): Boolean =
        _content.value.text.isNotBlank() || _media.value.isNotEmpty() || _pastedQuote.value != null

    fun saveDraft(
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        signer: NostrSigner?,
        resolvedEmojis: Map<String, String> = emptyMap()
    ) {
        // Materialize @mentions into nostr:nprofile URIs so the draft is restorable as a standalone text.
        val (materialized, _) = materializeMentions(_content.value.text, _mentions.value)
        val media = _media.value
        val quote = _pastedQuote.value
        if (signer == null || !hasDraftContent()) return
        // The same content the post would have, so other apps show the draft in full.
        val body = composeNoteContent(materialized, media)
        val text = if (quote == null) body else Nip18.appendNoteUri(body, quote.id, authorHex = quote.pubkey)

        val draftId = currentDraftId ?: Nip37.newDraftId()
        currentDraftId = draftId

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            try {
                val innerTags = mutableListOf<List<String>>()
                if (replyTo != null) {
                    innerTags.addAll(Nip10.buildReplyTags(replyTo))
                }
                innerTags.addAll(draftMediaTags(media))
                quote?.let { innerTags.add(listOf("q", it.id)) }
                innerTags.addAll(Nip30.buildEmojiTagsForContent(text, resolvedEmojis))
                val innerJson = Nip37.serializeDraftContent(
                    pubkeyHex = signer.pubkeyHex,
                    innerKind = 1,
                    content = text,
                    tags = innerTags
                )
                val encrypted = signer.nip44Encrypt(innerJson, signer.pubkeyHex)
                val wrapperTags = Nip37.buildDraftTags(draftId, 1)
                val event = signer.signEvent(
                    kind = Nip37.KIND_DRAFT,
                    content = encrypted,
                    tags = wrapperTags
                )
                relayPool.sendToWriteRelays(ClientMessage.event(event))
            } catch (_: Exception) {
                // Best effort
            }
        }
    }

    /** Hands off the draft being edited, so later edits start a new one. */
    private fun takeDraftId(): String? = currentDraftId.also { currentDraftId = null }

    private fun deleteDraftOnPublish(relayPool: RelayPool, signer: NostrSigner, dTag: String? = takeDraftId()) {
        if (dTag != null) onDraftPublished?.invoke(dTag, relayPool, signer)
    }

    /**
     * A new post holding [ecash], a token as text or hidden in an emoji. Text gets an empty line on
     * each side to write on, since anything typed right next to a token would break it.
     */
    fun startWithEcash(ecash: String) {
        clear()
        val text = if (ecash.startsWith("scashA")) "\n$ecash\n" else ecash
        replaceContent(TextFieldValue(text, TextRange(text.length)))
    }

    fun clear() {
        currentDraftId = null
        replaceContent(TextFieldValue())
        _mentions.value = emptyList()
        savedStateHandle.remove<String>("draft_content")
        savedStateHandle.remove<Array<String>>("draft_mentions")
        _error.value = null
        clearAttachments()
        openedToQuote = false
        _uploadProgress.value = null
        _explicit.value = false
        _hashtags.value = emptyList()
        _powEnabled.value = false
        _privateReply.value = false
        _privateReplyLocked.value = false
        _galleryMode.value = false
        _pollEnabled.value = false
        _pollOptions.value = listOf("", "")
        _pollType.value = Nip88.PollType.SINGLECHOICE
        _isZapPoll.value = false
        _zapPollMinSats.value = null
        _zapPollMaxSats.value = null
        _zapPollConsensus.value = null
        clearMentionState()
    }
}
