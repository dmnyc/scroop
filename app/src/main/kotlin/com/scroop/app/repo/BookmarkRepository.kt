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

    private var idSet = HashSet<String>()
    private var coordinateSet = HashSet<String>()
    private var hashtagSet = HashSet<String>()

    /** The list's encrypted private bookmarks, kept as they are so an edit here doesn't delete them. */
    private var privateContent: String = ""
    private var lastUpdated: Long = 0

    private val edits = PendingEdits("bookmark_ids")

    /** False in a private session, whose bookmarks must not end up in the account's list. */
    private var attached = true

    /**
     * True once this session has seen the account's list, or found that it has none. Publishing
     * before that could erase bookmarks that haven't been read yet.
     */
    var canPublish = false
        private set

    /** Called when edits that had to wait can be published. */
    var onEditsReady: () -> Unit = {}

    init {
        loadFromPrefs()
    }

    fun loadFromEvent(event: NostrEvent) {
        if (event.kind != Nip51.KIND_BOOKMARK_LIST || !attached) return
        if (event.created_at < lastUpdated) return
        if (event.created_at > lastUpdated) replaceWith(event)
        onFetched()
    }

    /** Edits that haven't been published are applied on top of the list. */
    @Synchronized
    private fun replaceWith(event: NostrEvent) {
        val bookmarkList = Nip51.parseBookmarkList(event)
        idSet = HashSet(edits.applyTo(bookmarkList.eventIds.toSet()))
        coordinateSet = HashSet(bookmarkList.coordinates)
        hashtagSet = HashSet(bookmarkList.hashtags)
        _bookmarkedIds.value = idSet.toSet()
        privateContent = event.content
        lastUpdated = event.created_at
        saveToPrefs()
    }

    /** The relays have answered. If none sent a list, there is none to protect. */
    fun onFetched() {
        if (!attached || canPublish) return
        canPublish = true
        sendWaitingEdits()
    }

    /** Publishes edits that had to wait, if there are any and it's safe. */
    fun sendWaitingEdits() {
        if (canPublish && !edits.isEmpty()) onEditsReady()
    }

    @Synchronized
    fun markPublished(event: NostrEvent) {
        if (!attached) return
        lastUpdated = maxOf(lastUpdated, event.created_at)
        edits.clear()
        saveToPrefs()
    }

    @Synchronized
    fun addBookmark(eventId: String) {
        idSet.add(eventId)
        if (attached) edits.add(eventId)
        _bookmarkedIds.value = idSet.toSet()
        saveToPrefs()
    }

    @Synchronized
    fun removeBookmark(eventId: String) {
        idSet.remove(eventId)
        if (attached) edits.remove(eventId)
        _bookmarkedIds.value = idSet.toSet()
        saveToPrefs()
    }

    fun isBookmarked(eventId: String): Boolean = idSet.contains(eventId)

    fun getBookmarkedIds(): Set<String> = idSet.toSet()
    fun getCoordinates(): Set<String> = coordinateSet.toSet()
    fun getHashtags(): Set<String> = hashtagSet.toSet()

    /** The encrypted private bookmarks, to republish with the list. Blank when there are none. */
    fun getPrivateContent(): String = privateContent

    fun clear() {
        _bookmarkedIds.value = emptySet()
        idSet = HashSet()
        coordinateSet = HashSet()
        hashtagSet = HashSet()
        privateContent = ""
        lastUpdated = 0
        edits.clear()
        attached = false
        canPublish = true
    }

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
            .putStringSet("bookmark_ids", idSet.toSet())
            .putStringSet("bookmark_coords", coordinateSet.toSet())
            .putStringSet("bookmark_hashtags", hashtagSet.toSet())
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
            idSet = HashSet(ids)
            _bookmarkedIds.value = idSet.toSet()
        }
        val coords = prefs.getStringSet("bookmark_coords", null)
        if (coords != null) coordinateSet = HashSet(coords)
        val tags = prefs.getStringSet("bookmark_hashtags", null)
        if (tags != null) hashtagSet = HashSet(tags)
    }

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_bookmarks_$pubkeyHex" else "wisp_bookmarks"
    }
}
