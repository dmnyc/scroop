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

    // Replaced, never changed in place, because other threads read them. The rest of the state is
    // only used while holding the lock.
    @Volatile private var blockedSet: Set<String> = emptySet()
    @Volatile private var wordSet: Set<String> = emptySet()
    @Volatile private var threadSet: Set<String> = emptySet()
    private var publicTags: List<List<String>> = emptyList()
    private var privateTags: List<List<String>> = emptyList()
    private var lastUpdated: Long = 0

    /** created_at of a newer list whose private part hasn't been read; 0 when there is none. */
    private var unreadAt: Long = 0
    private var unreadEvent: NostrEvent? = null
    private var attemptedId: String? = null

    private val pubkeyEdits = PendingEdits("mute_pubkeys")
    private val wordEdits = PendingEdits("mute_words")

    /** Counts changes, to notice one made while the list is being signed. */
    private var version = 0L
    private var publishedVersion = -1L

    /** Which account's lists these are. Changes when the account does. */
    @Volatile
    var session = 0
        private set

    /** This session has seen the account's list, or found that it has none. */
    private var synced = false

    /** False in a private session, whose mutes must not end up in the account's list. */
    private var attached = true

    /** False while publishing could erase mutes that haven't been read yet. */
    private val _canPublish = MutableStateFlow(false)
    val canPublish: StateFlow<Boolean> = _canPublish

    enum class Unreadable { FAILED, OLD_ENCRYPTION }

    /** Why the list can't be read. Null when it can, or when the signer hasn't answered yet. */
    private val _unreadable = MutableStateFlow<Unreadable?>(null)
    val unreadable: StateFlow<Unreadable?> = _unreadable

    /** Called when edits that had to wait can be published. */
    var onEditsReady: () -> Unit = {}

    init {
        loadFromPrefs()
    }

    /**
     * Loads the account's mute list. If its private part can't be read, the mutes already here are
     * kept and [canPublish] turns false, because publishing would erase what couldn't be read.
     */
    suspend fun loadFromEvent(event: NostrEvent, signer: NostrSigner?) {
        if (event.kind != Nip51.KIND_MUTE_LIST) return
        val publicMutes = Nip51.parseMuteList(event)
        val loading = synchronized(this) { startLoading(event, publicMutes, signer) }
        sendWaitingEdits()
        if (loading == null || signer == null) return
        val privateTags = try {
            Nip51.parsePrivateTagsOrNull(signer.nip44Decrypt(event.content, signer.pubkeyHex))
        } catch (e: CancellationException) {
            synchronized(this) { if (attemptedId == event.id) attemptedId = null }
            throw e
        } catch (_: Exception) {
            null
        }
        synchronized(this) {
            // The account was switched, or a newer list arrived, while decrypting.
            if (session != loading || event.created_at <= lastUpdated || event.created_at < unreadAt) return
            if (privateTags == null) {
                _unreadable.value = Unreadable.FAILED
            } else {
                applyMutes(event.created_at, publicMutes, Nip51.parseMuteTags(privateTags))
            }
        }
        sendWaitingEdits()
    }

    /** Returns the [session] if the private part has to be decrypted next. */
    private fun startLoading(event: NostrEvent, publicMutes: MuteList, signer: NostrSigner?): Int? {
        if (!attached) return null
        if (event.created_at == lastUpdated) markSynced()
        if (event.created_at <= lastUpdated || event.created_at < unreadAt) return null
        if (event.content.isBlank()) {
            applyMutes(event.created_at, publicMutes, MuteList())
            return null
        }
        // Several relays send the same event. Ask the signer once per session.
        if (event.id == attemptedId) return null
        // Set before decrypting, which can take a while with a remote signer.
        markUnread(event, publicMutes)
        // Anon mode signs with another key, which can't read this account's list.
        if (signer == null || signer.pubkeyHex != event.pubkey) return null
        attemptedId = event.id
        if ("?iv=" in event.content) {
            _unreadable.value = Unreadable.OLD_ENCRYPTION
            return null
        }
        return session
    }

    /**
     * Reads a list that arrived before the signer was ready. With [askAgain], also one that the
     * signer already failed to read.
     */
    suspend fun retryUnread(signer: NostrSigner, askAgain: Boolean = false) {
        val event = synchronized(this) {
            if (askAgain) attemptedId = null
            unreadEvent
        } ?: return
        loadFromEvent(event, signer)
    }

    /** The relays have answered. If none sent a list, there is none to protect. */
    fun onFetched() {
        synchronized(this) { markSynced() }
        sendWaitingEdits()
    }

    private fun markSynced() {
        if (!attached || synced) return
        synced = true
        _canPublish.value = unreadAt == 0L
    }

    /** Publishes edits that had to wait, if there are any and it's safe. */
    fun sendWaitingEdits() {
        val waiting = synchronized(this) { attached && _canPublish.value && !(pubkeyEdits.isEmpty() && wordEdits.isEmpty()) }
        if (waiting) onEditsReady()
    }

    /** Until the private part is read, the mutes already here stay and the public ones are added. */
    private fun markUnread(event: NostrEvent, publicMutes: MuteList) {
        unreadAt = event.created_at
        unreadEvent = event
        _unreadable.value = null
        _canPublish.value = false
        setMutes(blockedSet + publicMutes.pubkeys, wordSet + publicMutes.words)
    }

    private fun applyMutes(createdAt: Long, publicMutes: MuteList, privateMutes: MuteList) {
        publicTags = publicMutes.otherTags
        privateTags = privateMutes.otherTags
        lastUpdated = createdAt
        unreadAt = 0
        unreadEvent = null
        synced = true
        setMutes(publicMutes.pubkeys + privateMutes.pubkeys, publicMutes.words + privateMutes.words)
        _unreadable.value = null
        _canPublish.value = true
    }

    /** Edits that haven't been published are applied on top of [pubkeys] and [words]. */
    private fun setMutes(pubkeys: Set<String>, words: Set<String>) {
        version++
        blockedSet = pubkeyEdits.applyTo(pubkeys)
        wordSet = wordEdits.applyTo(words)
        _blockedPubkeys.value = blockedSet
        _mutedWords.value = wordSet
        saveToPrefs()
    }

    /** The whole list, to sign and publish. */
    class Draft internal constructor(
        internal val version: Long,
        /** Public tags the app doesn't use. */
        val publicTags: List<List<String>>,
        val privateMutes: MuteList,
        /** Later than the list it replaces, or relays could keep that one. */
        val createdAt: Long,
    )

    /**
     * The list to publish. Null if publishing could erase something, if it has been published, or
     * if [session] is over.
     */
    @Synchronized
    fun draft(session: Int, now: Long = System.currentTimeMillis() / 1000): Draft? =
        if (session != this.session || !_canPublish.value || version == publishedVersion) null
        else Draft(version, publicTags, getPrivateMutes(), maxOf(now, lastUpdated + 1))

    /**
     * Call right before sending. False if the list changed since the [draft], for example because a
     * newer one arrived: then the event must not be sent. Relays send it back after publishing. It
     * came from here, so it needn't be decrypted.
     */
    @Synchronized
    fun markPublished(event: NostrEvent, draft: Draft): Boolean {
        if (!_canPublish.value || version != draft.version) return false
        publishedVersion = version
        if (!attached) return true
        lastUpdated = maxOf(lastUpdated, event.created_at)
        pubkeyEdits.clear()
        wordEdits.clear()
        saveToPrefs()
        return true
    }

    /** All mutes, including the private tags the app doesn't use. */
    @Synchronized
    fun getPrivateMutes(): MuteList = MuteList(blockedSet, wordSet, privateTags)

    @Synchronized
    fun getPublicTags(): List<List<String>> = publicTags

    @Synchronized
    fun blockUser(pubkey: String) {
        version++
        blockedSet = blockedSet + pubkey
        if (attached) pubkeyEdits.add(pubkey)
        _blockedPubkeys.value = blockedSet
        saveToPrefs()
    }

    @Synchronized
    fun unblockUser(pubkey: String) {
        version++
        blockedSet = blockedSet - pubkey
        if (attached) pubkeyEdits.remove(pubkey)
        _blockedPubkeys.value = blockedSet
        saveToPrefs()
    }

    fun isBlocked(pubkey: String): Boolean = blockedSet.contains(pubkey)

    @Synchronized
    fun addMutedWord(word: String) {
        version++
        wordSet = wordSet + word.lowercase()
        if (attached) wordEdits.add(word.lowercase())
        _mutedWords.value = wordSet
        saveToPrefs()
    }

    @Synchronized
    fun removeMutedWord(word: String) {
        version++
        wordSet = wordSet - word.lowercase()
        if (attached) wordEdits.remove(word.lowercase())
        _mutedWords.value = wordSet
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
        val wordSet = wordSet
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

    @Synchronized
    fun muteThread(rootEventId: String) {
        threadSet = threadSet + rootEventId
        _mutedThreads.value = threadSet
        saveToPrefs()
    }

    @Synchronized
    fun unmuteThread(rootEventId: String) {
        threadSet = threadSet - rootEventId
        _mutedThreads.value = threadSet
        saveToPrefs()
    }

    fun isThreadMuted(rootEventId: String): Boolean = threadSet.contains(rootEventId)

    fun getBlockedPubkeys(): Set<String> = blockedSet

    fun getMutedWords(): Set<String> = wordSet

    @Synchronized
    fun clear(clearPersisted: Boolean = true) {
        // The sets go first, because observers of the flows look things up in them.
        blockedSet = emptySet()
        wordSet = emptySet()
        threadSet = emptySet()
        _blockedPubkeys.value = emptySet()
        _mutedWords.value = emptySet()
        _mutedThreads.value = emptySet()
        publicTags = emptyList()
        privateTags = emptyList()
        lastUpdated = 0
        version++
        session++
        unreadAt = 0
        unreadEvent = null
        attemptedId = null
        pubkeyEdits.clear()
        wordEdits.clear()
        synced = false
        attached = false
        _unreadable.value = null
        _canPublish.value = true
        if (clearPersisted) prefs.edit().clear().apply()
    }

    @Synchronized
    fun reload(pubkeyHex: String?) {
        clear(clearPersisted = false)
        prefs = openPrefs(prefsName(pubkeyHex))
        attached = true
        _canPublish.value = false
        loadFromPrefs()
    }

    private fun saveToPrefs() {
        if (!attached) return
        prefs.edit()
            .also { pubkeyEdits.save(it); wordEdits.save(it) }
            .putStringSet("blocked_pubkeys", blockedSet)
            .putStringSet("muted_words", wordSet)
            .putStringSet("muted_threads", threadSet)
            .putString("mute_public_tags", Nip51.buildPrivateContent(publicTags))
            .putString("mute_private_tags", Nip51.buildPrivateContent(privateTags))
            .putLong("mute_updated", lastUpdated)
            .putLong("mute_unread", unreadAt)
            .apply()
    }

    private fun loadFromPrefs() {
        lastUpdated = prefs.getLong("mute_updated", 0)
        // Saved before other apps' tags were kept: accept the same list again to pick them up.
        if (lastUpdated > 0 && !prefs.contains("mute_private_tags")) lastUpdated--
        publicTags = Nip51.parsePrivateTagsGeneric(prefs.getString("mute_public_tags", null).orEmpty())
        privateTags = Nip51.parsePrivateTagsGeneric(prefs.getString("mute_private_tags", null).orEmpty())
        unreadAt = prefs.getLong("mute_unread", 0)
        pubkeyEdits.load(prefs)
        wordEdits.load(prefs)
        val pubkeys = prefs.getStringSet("blocked_pubkeys", null)
        if (pubkeys != null) {
            blockedSet = pubkeys.toSet()
            _blockedPubkeys.value = blockedSet
        }
        val words = prefs.getStringSet("muted_words", null)
        if (words != null) {
            wordSet = words.toSet()
            _mutedWords.value = wordSet
        }
        val threads = prefs.getStringSet("muted_threads", null)
        if (threads != null) {
            threadSet = threads.toSet()
            _mutedThreads.value = threadSet
        }
    }

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_mutes_$pubkeyHex" else "wisp_mutes"
    }
}
