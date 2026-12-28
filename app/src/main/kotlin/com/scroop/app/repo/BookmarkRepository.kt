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

    init {
        loadFromPrefs()
    }

    fun loadFromEvent(event: NostrEvent) {
        if (event.kind != Nip51.KIND_BOOKMARK_LIST) return
        if (event.created_at <= lastUpdated) return
        val bookmarkList = Nip51.parseBookmarkList(event)
        idSet = HashSet(bookmarkList.eventIds)
        coordinateSet = HashSet(bookmarkList.coordinates)
        hashtagSet = HashSet(bookmarkList.hashtags)
        _bookmarkedIds.value = idSet.toSet()
        privateContent = event.content
        lastUpdated = event.created_at
        saveToPrefs()
    }

    fun addBookmark(eventId: String) {
        idSet.add(eventId)
        _bookmarkedIds.value = idSet.toSet()
        saveToPrefs()
    }

    fun removeBookmark(eventId: String) {
        idSet.remove(eventId)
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
    }

    fun reload(pubkeyHex: String?) {
        clear()
        prefs = openPrefs(prefsName(pubkeyHex))
        loadFromPrefs()
    }

    private fun saveToPrefs() {
        prefs.edit()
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
