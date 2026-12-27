package com.scroop.app.nostr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Changes the user's own profile (kind 0) without losing the rest of it. The app models
 * only some profile fields. The others (a website, another app's settings) and the tags
 * (custom emoji) have to come from the profile being replaced.
 */
object ProfileEdit {
    /** The one Name field on the edit screen. It covers `display_name` and `name`. */
    const val NAME = "display_name"
    const val CLINK_OFFER = "clink_offer"

    /** Older spelling of `display_name`. Some apps still read it, a few of them first. */
    private const val DEPRECATED_NAME = "displayName"
    private const val USERNAME = "name"
    private val OFFER_ALIASES = listOf("noffer", "offer")

    /**
     * Applies [changes] (a blank value removes the field) to the profile JSON in [content].
     * Everything not named in [changes] stays as it was. Null when [content] isn't a profile.
     */
    fun apply(content: String, changes: Map<String, String>): String? {
        val current = if (content.isBlank()) JsonObject(emptyMap()) else
            runCatching { Json.parseToJsonElement(content) }.getOrNull() as? JsonObject ?: return null
        val next = LinkedHashMap<String, JsonElement>(current)
        fun set(key: String, value: String) {
            if (value.isBlank()) next.remove(key) else next[key] = JsonPrimitive(value.trim())
        }

        for ((key, value) in changes) {
            set(key, value)
            when (key) {
                NAME -> {
                    // A username of its own stays. One that was just the shown name follows it.
                    val shown = current.text(NAME)
                    val username = current.text(USERNAME)
                    if (shown == null || username == null || username == shown) set(USERNAME, value)
                    if (DEPRECATED_NAME in current) set(DEPRECATED_NAME, value)
                }
                // Other apps' keys for the offer. `offer` can mean something else, so check.
                CLINK_OFFER -> for (alias in OFFER_ALIASES) {
                    val offer = current.text(alias)?.let(Noffer::stripNostrPrefix)
                    if (offer?.startsWith("noffer1", ignoreCase = true) == true) set(alias, value)
                }
            }
        }
        // Some apps read the deprecated key first: don't let it show an old name.
        val name = next.text(NAME)
        if (name != null && DEPRECATED_NAME in next) next[DEPRECATED_NAME] = JsonPrimitive(name)
        return JsonObject(next).toString()
    }

    /** The replaced profile's tags, except which app wrote it. */
    fun tags(current: NostrEvent?): List<List<String>> =
        current?.tags.orEmpty().filter { it.firstOrNull() != "client" }

    /** An edited profile, ready to sign. */
    data class Draft(val content: String, val tags: List<List<String>>, val createdAt: Long)

    /**
     * The newest profile in [found] with [changes] applied, or null when the current profile isn't
     * certain. Saving then could erase part of it.
     *
     * @param found copies from the relays and this device.
     * @param complete whether enough relays answered to trust that there is nothing newer.
     * @param knownAt date of the profile this device last showed, if any.
     * @param now in seconds.
     */
    fun draft(
        found: List<NostrEvent>,
        complete: Boolean,
        knownAt: Long?,
        changes: Map<String, String>,
        now: Long,
    ): Draft? {
        if (!complete) return null
        val current = found.maxByOrNull { it.created_at }
        if (knownAt != null && (current == null || current.created_at < knownAt)) return null
        val content = apply(current?.content.orEmpty(), changes) ?: return null
        // Relays keep the newest, so it has to be dated after the one it replaces.
        return Draft(content, tags(current), maxOf(now, (current?.created_at ?: 0L) + 1))
    }

    private fun Map<String, JsonElement>.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
}
