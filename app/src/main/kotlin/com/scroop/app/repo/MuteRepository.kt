package com.scroop.app.repo

import android.content.Context
import android.content.SharedPreferences
import com.scroop.app.nostr.MuteList
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class MuteRepository internal constructor(
    pubkeyHex: String?,
    private val openPrefs: (name: String) -> SharedPreferences
) {
    constructor(context: Context, pubkeyHex: String? = null) :
        this(pubkeyHex, { context.getSharedPreferences(it, Context.MODE_PRIVATE) })

    private var prefs: SharedPreferences = openPrefs(prefsName(pubkeyHex))

    private val _blockedPubkeys = MutableStateFlow<Set<String>>(emptySet())
    val blockedPubkeys: StateFlow<Set<String>> = _blockedPubkeys

    private val _mutedWords = MutableStateFlow<Set<String>>(emptySet())
    val mutedWords: StateFlow<Set<String>> = _mutedWords

    private val _mutedThreads = MutableStateFlow<Set<String>>(emptySet())
    val mutedThreads: StateFlow<Set<String>> = _mutedThreads

    private var blockedSet = HashSet<String>()
    private var wordSet = HashSet<String>()
    private var threadSet = HashSet<String>()
    private var publicTags: List<List<String>> = emptyList()
    private var privateTags: List<List<String>> = emptyList()
    private var lastUpdated: Long = 0

    /** created_at of a newer list whose private part hasn't been read; 0 when there is none. */
    private var unreadAt: Long = 0
    private var attemptedId: String? = null

    /** Mutes were changed while the list couldn't be published, so they exist only on this device. */
    private var unpublishedEdits = false

    private val _canPublish = MutableStateFlow(true)
    val canPublish: StateFlow<Boolean> = _canPublish

    /** True when the signer failed to read the list, unlike when it hasn't answered yet. */
    private val _unreadable = MutableStateFlow(false)
    val unreadable: StateFlow<Boolean> = _unreadable

    init {
        loadFromPrefs()
    }

    /**
     * Loads the account's mute list. If its private part can't be read, the mutes already here are
     * kept and [canPublish] turns false, because publishing would erase what couldn't be read.
     */
    suspend fun loadFromEvent(event: NostrEvent, signer: NostrSigner?) {
        if (event.kind != Nip51.KIND_MUTE_LIST) return
        if (event.created_at <= lastUpdated || event.created_at < unreadAt) return
        val publicMutes = Nip51.parseMuteList(event)
        if (event.content.isBlank()) {
            applyMutes(event.created_at, publicMutes, MuteList())
            return
        }
        // Anon mode signs with another key, which can't read this account's list.
        if (signer == null || signer.pubkeyHex != event.pubkey) {
            markUnread(event.created_at)
            setMutes(publicMutes, keepCurrent = unpublishedEdits)
            return
        }
        // Several relays send the same event. Ask the signer once per session.
        if (event.id == attemptedId) return
        attemptedId = event.id
        // Set before decrypting, which can take a while with a remote signer.
        markUnread(event.created_at)
        val account = prefs
        val privateTags = try {
            Nip51.parsePrivateTagsOrNull(signer.nip44Decrypt(event.content, signer.pubkeyHex))
        } catch (e: CancellationException) {
            if (attemptedId == event.id) attemptedId = null
            throw e
        } catch (_: Exception) {
            null
        }
        // The account was switched, or a newer list arrived, while decrypting.
        if (prefs !== account || event.created_at <= lastUpdated || event.created_at < unreadAt) return
        if (privateTags == null) {
            setMutes(publicMutes, keepCurrent = true)
            _unreadable.value = true
        } else {
            applyMutes(event.created_at, publicMutes, Nip51.parseMuteTags(privateTags))
        }
    }

    private fun markUnread(createdAt: Long) {
        unreadAt = createdAt
        _canPublish.value = false
        saveToPrefs()
    }

    private fun applyMutes(createdAt: Long, publicMutes: MuteList, privateMutes: MuteList) {
        publicTags = publicMutes.otherTags
        privateTags = privateMutes.otherTags
        lastUpdated = createdAt
        unreadAt = 0
        val keepCurrent = unpublishedEdits
        unpublishedEdits = false
        setMutes(
            MuteList(publicMutes.pubkeys + privateMutes.pubkeys, publicMutes.words + privateMutes.words),
            keepCurrent
        )
        _unreadable.value = false
        // Last, because a publish may be waiting for it.
        _canPublish.value = true
    }

    private fun setMutes(mutes: MuteList, keepCurrent: Boolean) {
        blockedSet = HashSet(if (keepCurrent) blockedSet + mutes.pubkeys else mutes.pubkeys)
        wordSet = HashSet(if (keepCurrent) wordSet + mutes.words else mutes.words)
        _blockedPubkeys.value = blockedSet.toSet()
        _mutedWords.value = wordSet.toSet()
        saveToPrefs()
    }

    /** Relays send the list back after publishing. It came from here, so it needn't be decrypted. */
    fun markPublished(event: NostrEvent) {
        if (!_canPublish.value || event.created_at <= lastUpdated) return
        lastUpdated = event.created_at
        saveToPrefs()
    }

    /** The list to publish, including the tags the app doesn't use. */
    fun getPrivateMutes(): MuteList = MuteList(blockedSet.toSet(), wordSet.toSet(), privateTags)

    /** Public tags the app doesn't use, to republish with the list. */
    fun getPublicTags(): List<List<String>> = publicTags

    private fun noteEdit() {
        if (!_canPublish.value) unpublishedEdits = true
    }

    fun blockUser(pubkey: String) {
        blockedSet.add(pubkey)
        noteEdit()
        _blockedPubkeys.value = blockedSet.toSet()
        saveToPrefs()
    }

    fun unblockUser(pubkey: String) {
        blockedSet.remove(pubkey)
        noteEdit()
        _blockedPubkeys.value = blockedSet.toSet()
        saveToPrefs()
    }

    fun isBlocked(pubkey: String): Boolean = blockedSet.contains(pubkey)

    fun addMutedWord(word: String) {
        wordSet.add(word.lowercase())
        noteEdit()
        _mutedWords.value = wordSet.toSet()
        saveToPrefs()
    }

    fun removeMutedWord(word: String) {
        wordSet.remove(word.lowercase())
        noteEdit()
        _mutedWords.value = wordSet.toSet()
        saveToPrefs()
    }

    /**
     * True if [event] matches any muted word or hashtag rule:
     *  - a muted word entered with a leading "#" matches the event's lowercase
     *    `t` tag values (the "#" stripped), or appears literally in the content;
     *  - any other muted word is matched as a case-insensitive substring of the
     *    content.
     *
     * Hashtags are usually carried in `t` tags rather than the raw text, so
     * checking the content alone misses tag-based hashtags like "#657".
     */
    fun isEventMuted(event: NostrEvent): Boolean {
        if (wordSet.isEmpty()) return false
        val lowerContent = event.content.lowercase()
        val hashtags: Set<String> =
            if (wordSet.any { it.startsWith("#") }) {
                event.tags.asSequence()
                    .filter { it.size >= 2 && it[0] == "t" }
                    .mapTo(HashSet()) { it[1].lowercase() }
            } else {
                emptySet()
            }
        for (word in wordSet) {
            if (word.startsWith("#")) {
                val tag = word.substring(1)
                if (tag.isNotEmpty() && tag in hashtags) return true
                if (lowerContent.contains(word)) return true
            } else if (lowerContent.contains(word)) {
                return true
            }
        }
        return false
    }

    fun muteThread(rootEventId: String) {
        threadSet.add(rootEventId)
        _mutedThreads.value = threadSet.toSet()
        saveToPrefs()
    }

    fun unmuteThread(rootEventId: String) {
        threadSet.remove(rootEventId)
        _mutedThreads.value = threadSet.toSet()
        saveToPrefs()
    }

    fun isThreadMuted(rootEventId: String): Boolean = threadSet.contains(rootEventId)

    fun getBlockedPubkeys(): Set<String> = blockedSet.toSet()

    fun getMutedWords(): Set<String> = wordSet.toSet()

    fun clear(clearPersisted: Boolean = true) {
        // The sets go first, because observers of the flows look things up in them.
        blockedSet = HashSet()
        wordSet = HashSet()
        threadSet = HashSet()
        _blockedPubkeys.value = emptySet()
        _mutedWords.value = emptySet()
        _mutedThreads.value = emptySet()
        publicTags = emptyList()
        privateTags = emptyList()
        lastUpdated = 0
        unreadAt = 0
        attemptedId = null
        unpublishedEdits = false
        _unreadable.value = false
        _canPublish.value = true
        if (clearPersisted) prefs.edit().clear().apply()
    }

    fun reload(pubkeyHex: String?) {
        clear(clearPersisted = false)
        prefs = openPrefs(prefsName(pubkeyHex))
        loadFromPrefs()
    }

    private fun saveToPrefs() {
        prefs.edit()
            .putStringSet("blocked_pubkeys", blockedSet.toSet())
            .putStringSet("muted_words", wordSet.toSet())
            .putStringSet("muted_threads", threadSet.toSet())
            .putString("mute_public_tags", Nip51.buildPrivateContent(publicTags))
            .putString("mute_private_tags", Nip51.buildPrivateContent(privateTags))
            .putLong("mute_updated", lastUpdated)
            .putLong("mute_unread", unreadAt)
            .putBoolean("mute_unpublished", unpublishedEdits)
            .apply()
    }

    private fun loadFromPrefs() {
        lastUpdated = prefs.getLong("mute_updated", 0)
        // Saved before other apps' tags were kept: accept the same list again to pick them up.
        if (lastUpdated > 0 && !prefs.contains("mute_private_tags")) lastUpdated--
        publicTags = Nip51.parsePrivateTagsGeneric(prefs.getString("mute_public_tags", null).orEmpty())
        privateTags = Nip51.parsePrivateTagsGeneric(prefs.getString("mute_private_tags", null).orEmpty())
        unreadAt = prefs.getLong("mute_unread", 0)
        unpublishedEdits = prefs.getBoolean("mute_unpublished", false)
        _canPublish.value = unreadAt == 0L
        val pubkeys = prefs.getStringSet("blocked_pubkeys", null)
        if (pubkeys != null) {
            blockedSet = HashSet(pubkeys)
            _blockedPubkeys.value = blockedSet.toSet()
        }
        val words = prefs.getStringSet("muted_words", null)
        if (words != null) {
            wordSet = HashSet(words)
            _mutedWords.value = wordSet.toSet()
        }
        val threads = prefs.getStringSet("muted_threads", null)
        if (threads != null) {
            threadSet = HashSet(threads)
            _mutedThreads.value = threadSet.toSet()
        }
    }

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_mutes_$pubkeyHex" else "wisp_mutes"
    }
}
