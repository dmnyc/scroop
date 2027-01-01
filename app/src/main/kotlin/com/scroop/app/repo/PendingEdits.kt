package com.scroop.app.repo

import android.content.SharedPreferences

/**
 * What was added to and removed from a list here since it was last published. Adding these to the
 * list from relays keeps changes made in other apps too, which replacing it would undo.
 */
internal class PendingEdits(private val key: String) {
    private var added = emptySet<String>()
    private var removed = emptySet<String>()

    fun isEmpty() = added.isEmpty() && removed.isEmpty()

    fun add(item: String) {
        added = added + item
        removed = removed - item
    }

    fun remove(item: String) {
        removed = removed + item
        added = added - item
    }

    fun applyTo(items: Set<String>): Set<String> = items - removed + added

    fun clear() {
        added = emptySet()
        removed = emptySet()
    }

    fun save(editor: SharedPreferences.Editor) {
        editor.putStringSet("${key}_added", added)
        editor.putStringSet("${key}_removed", removed)
    }

    fun load(prefs: SharedPreferences) {
        added = prefs.getStringSet("${key}_added", null).orEmpty().toSet()
        removed = prefs.getStringSet("${key}_removed", null).orEmpty().toSet()
    }
}
