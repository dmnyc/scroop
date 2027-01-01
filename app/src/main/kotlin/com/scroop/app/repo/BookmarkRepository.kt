package com.scroop.app.repo

import android.content.Context
import android.content.SharedPreferences
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class BookmarkRepository internal constructor(
    pubkeyHex: String?,
    private val openPrefs: (name: String) -> SharedPreferences
) {
    constructor(context: Context, pubkeyHex: String? = null) :
        this(pubkeyHex, { context.getSharedPreferences(it, Context.MODE_PRIVATE) })

    private var prefs: SharedPreferences = openPrefs(prefsName(pubkeyHex))

    private val _bookmarkedIds = MutableStateFlow<Set<String>>(emptySet())
    val bookmarkedIds: StateFlow<Set<String>> = _bookmarkedIds

    // Replaced, never changed in place, because other threads read them.
    @Volatile private var idSet: Set<String> = emptySet()
    @Volatile private var coordinateSet: Set<String> = emptySet()
    @Volatile private var hashtagSet: Set<String> = emptySet()

    /** The list's encrypted private bookmarks, kept as they are so an edit here doesn't delete them. */
    private var privateContent: String = ""
    private var lastUpdated: Long = 0

    private val edits = PendingEdits("bookmark_ids")

    /** Counts changes, to notice one made while the list is being signed. */
    private var version = 0L
    private var publishedVersion = -1L

    /** Which account's list this is. Changes when the account does. */
    @Volatile
    var session = 0
        private set

    /** False in a private session, whose bookmarks must not end up in the account's list. */
    private var attached = true

    /**
     * True once this session has seen the account's list, or found that it has none. Publishing
     * before that could erase bookmarks that haven't been read yet.
     */
    @Volatile
    var canPublish = false
        private set

    /** Called when edits that had to wait can be published. */
    var onEditsReady: () -> Unit = {}

    init {
        loadFromPrefs()
    }

    fun loadFromEvent(event: NostrEvent) {
        if (event.kind != Nip51.KIND_BOOKMARK_LIST) return
        synchronized(this) {
            if (!attached || event.created_at < lastUpdated) return
            if (event.created_at > lastUpdated) replaceWith(event)
        }
        onFetched()
    }

    /** Edits that haven't been published are applied on top of the list. */
    private fun replaceWith(event: NostrEvent) {
        version++
        val bookmarkList = Nip51.parseBookmarkList(event)
        idSet = edits.applyTo(bookmarkList.eventIds.toSet())
        coordinateSet = bookmarkList.coordinates.toSet()
        hashtagSet = bookmarkList.hashtags.toSet()
        _bookmarkedIds.value = idSet
        privateContent = event.content
        lastUpdated = event.created_at
        saveToPrefs()
    }

    /** The relays have answered. If none sent a list, there is none to protect. */
    fun onFetched() {
        synchronized(this) {
            if (!attached || canPublish) return
            canPublish = true
        }
        sendWaitingEdits()
    }

    /** Publishes edits that had to wait, if there are any and it's safe. */
    fun sendWaitingEdits() {
        if (synchronized(this) { attached && canPublish && !edits.isEmpty() }) onEditsReady()
    }

    /** The whole list, to sign and publish. */
    class Draft internal constructor(
        internal val version: Long,
        val ids: Set<String>,
        val coordinates: Set<String>,
        val hashtags: Set<String>,
        val privateContent: String,
        /** Later than the list it replaces, or relays could keep that one. */
        val createdAt: Long,
    )

    /**
     * The list to publish. Null if publishing could erase something, if it has been published, or
     * if [session] is over.
     */
    @Synchronized
    fun draft(session: Int, now: Long = System.currentTimeMillis() / 1000): Draft? =
        if (session != this.session || !canPublish || version == publishedVersion) null
        else Draft(version, idSet, coordinateSet, hashtagSet, privateContent, maxOf(now, lastUpdated + 1))

    /** Call right before sending. False if the list changed since the [draft]: then don't send the event. */
    @Synchronized
    fun markPublished(event: NostrEvent, draft: Draft): Boolean {
        if (!canPublish || version != draft.version) return false
        publishedVersion = version
        if (!attached) return true
        lastUpdated = maxOf(lastUpdated, event.created_at)
        edits.clear()
        saveToPrefs()
        return true
    }

    @Synchronized
    fun addBookmark(eventId: String) {
        version++
        idSet = idSet + eventId
        if (attached) edits.add(eventId)
        _bookmarkedIds.value = idSet
        saveToPrefs()
    }

    @Synchronized
    fun removeBookmark(eventId: String) {
        version++
        idSet = idSet - eventId
        if (attached) edits.remove(eventId)
        _bookmarkedIds.value = idSet
        saveToPrefs()
    }

    fun isBookmarked(eventId: String): Boolean = idSet.contains(eventId)

    fun getBookmarkedIds(): Set<String> = idSet
    fun getCoordinates(): Set<String> = coordinateSet
    fun getHashtags(): Set<String> = hashtagSet

    /** The encrypted private bookmarks, to republish with the list. Blank when there are none. */
    @Synchronized
    fun getPrivateContent(): String = privateContent

    @Synchronized
    fun clear() {
        version++
        session++
        _bookmarkedIds.value = emptySet()
        idSet = emptySet()
        coordinateSet = emptySet()
        hashtagSet = emptySet()
        privateContent = ""
        lastUpdated = 0
        edits.clear()
        attached = false
        canPublish = true
    }

    @Synchronized
    fun reload(pubkeyHex: String?) {
        clear()
        prefs = openPrefs(prefsName(pubkeyHex))
        attached = true
        canPublish = false
        loadFromPrefs()
    }

    private fun saveToPrefs() {
        if (!attached) return
        prefs.edit()
            .also { edits.save(it) }
            .putStringSet("bookmark_ids", idSet)
            .putStringSet("bookmark_coords", coordinateSet)
            .putStringSet("bookmark_hashtags", hashtagSet)
            .putString("bookmark_private", privateContent)
            .putLong("bookmark_updated", lastUpdated)
            .apply()
    }

    private fun loadFromPrefs() {
        lastUpdated = prefs.getLong("bookmark_updated", 0)
        // Saved before private bookmarks were kept: accept the same list again to pick them up.
        if (lastUpdated > 0 && !prefs.contains("bookmark_private")) lastUpdated--
        privateContent = prefs.getString("bookmark_private", null).orEmpty()
        edits.load(prefs)
        val ids = prefs.getStringSet("bookmark_ids", null)
        if (ids != null) {
            idSet = ids.toSet()
            _bookmarkedIds.value = idSet
        }
        val coords = prefs.getStringSet("bookmark_coords", null)
        if (coords != null) coordinateSet = coords.toSet()
        val tags = prefs.getStringSet("bookmark_hashtags", null)
        if (tags != null) hashtagSet = tags.toSet()
    }

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_bookmarks_$pubkeyHex" else "wisp_bookmarks"
    }
}
