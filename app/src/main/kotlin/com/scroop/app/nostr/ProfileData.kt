package com.scroop.app.nostr

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun String?.takeUnlessBlank(): String? = this?.ifBlank { null }

private val HEX_RE = Regex("^[0-9a-f]+$")

/** One entry of the `scruple_mints` kind-0 array: a SIP-0002 federation the user accepts tips on. */
@Serializable
data class ScrupleMintEntry(
    val fedId: String,
    val url: String
)

/**
 * Parses a kind-0 `scruple_pk` value: an 83-byte SQIsign Round-3 Level 1 public key
 * encoded as exactly 166 lowercase hex chars. Returns null for anything else so a
 * malformed profile never offers a tip button that cannot be paid.
 */
internal fun parseScruplePk(raw: String?): String? {
    val v = raw.takeUnlessBlank() ?: return null
    return if (v.length == 166 && v.matches(HEX_RE)) v else null
}

/** Parses the `scruple_mints` kind-0 array, dropping entries with an invalid `fed_id` or `url`. */
internal fun parseScrupleMints(obj: JsonObject): List<ScrupleMintEntry> {
    val arr = obj["scruple_mints"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val fedId = o["fed_id"]?.jsonPrimitive?.content?.trim()?.lowercase() ?: return@mapNotNull null
        if (fedId.length != 64 || !fedId.matches(HEX_RE)) return@mapNotNull null
        val url = o["url"]?.jsonPrimitive?.content?.trim()?.trimEnd('/')?.takeUnlessBlank()
            ?: return@mapNotNull null
        if (!(url.startsWith("https://") || url.endsWith(".onion"))) return@mapNotNull null
        ScrupleMintEntry(fedId, url)
    }
}

@Serializable
data class ProfileData(
    val pubkey: String,
    val name: String?,
    val displayName: String?,
    val about: String?,
    val picture: String?,
    val banner: String?,
    val nip05: String?,
    val lud16: String?,
    /**
     * CLINK offer (`noffer1…`) advertised in kind-0. Read tolerantly from
     * `clink_offer`, `noffer`, or `offer` for cross-client compatibility.
     * Spec: https://github.com/shocknet/CLINK/blob/main/specs/clink-offers.md
     */
    val clinkOffer: String? = null,
    /**
     * Active SQIsign Round-3 Level 1 public key (166 lowercase hex chars) advertised via
     * `kind:10022` (with legacy read-only fallback to `kind:0`) for receiving Scruple Tips.
     * Null when the user does not accept tips.
     * Spec: nostr-protocol/nips PR #2579 (Scruple Tips).
     */
    val scruplePk: String? = null,
    /** Retired SQIsign keys (`pubkey_prev` in `kind:10022`) accepted for historical tips. */
    val scruplePrevPks: List<String> = emptyList(),
    /** Federations (`fed_id` + guardian gateway URL) the user accepts Scruple Tips on. */
    val scrupleMints: List<ScrupleMintEntry> = emptyList(),
    /** Optional preferred relays from `kind:10022` for delivering `kind:9322` tips. */
    val scrupleRelays: List<String> = emptyList(),
    val updatedAt: Long
) {
    val displayString: String
        get() = displayName.takeUnlessBlank()
            ?: name.takeUnlessBlank()
            ?: "${pubkey.take(8)}...${pubkey.takeLast(4)}"

    /** True when this user advertises a valid active SQIsign key and at least one Scruple mint. */
    val supportsScrupleTips: Boolean
        get() = scruplePk != null && scrupleMints.isNotEmpty()

    /** Active key plus retired `pubkey_prev` keys valid for historical tip display. */
    val allScruplePks: Set<String>
        get() = buildSet {
            scruplePk?.let { add(it.lowercase()) }
            scruplePrevPks.forEach { add(it.lowercase()) }
        }

    /** Overlay a replaceable `kind:10022` [config] onto this profile without mutating `kind:0`. */
    fun withScrupleTipConfig(config: NipScrupleTips.ScrupleTipConfig): ProfileData = copy(
        scruplePk = config.pubkey,
        scruplePrevPks = config.prevPubkeys,
        scrupleMints = config.mints,
        scrupleRelays = config.relays
    )

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromEvent(event: NostrEvent): ProfileData? {
            if (event.kind != 0) return null
            return try {
                val obj = json.parseToJsonElement(event.content).jsonObject
                ProfileData(
                    pubkey = event.pubkey,
                    name = obj["name"]?.jsonPrimitive?.content,
                    displayName = obj["display_name"]?.jsonPrimitive?.content,
                    about = obj["about"]?.jsonPrimitive?.content,
                    picture = obj["picture"]?.jsonPrimitive?.content,
                    banner = obj["banner"]?.jsonPrimitive?.content,
                    nip05 = obj["nip05"]?.jsonPrimitive?.content,
                    lud16 = obj["lud16"]?.jsonPrimitive?.content,
                    clinkOffer = (
                        obj["clink_offer"]?.jsonPrimitive?.content
                            ?: obj["noffer"]?.jsonPrimitive?.content
                            ?: obj["offer"]?.jsonPrimitive?.content
                        ).takeUnlessBlank(),
                    scruplePk = parseScruplePk(obj["scruple_pk"]?.jsonPrimitive?.content),
                    scrupleMints = parseScrupleMints(obj),
                    updatedAt = event.created_at
                )
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Stable signature for a `(scruple_pk, scruple_mints)` advertisement so callers can tell
         * whether a profile already carries the wallet's exact key and joined federations.
         */
        fun scrupleAdvertisementSignature(
            scruplePk: String,
            scrupleMints: List<ScrupleMintEntry>
        ): String {
            val normalizedMints = scrupleMints
                .map { "${it.fedId.trim().lowercase()}=${it.url.trim().trimEnd('/')}" }
                .distinct()
                .sorted()
                .joinToString(",")
            return "${scruplePk.trim().lowercase()}|$normalizedMints"
        }

        /**
         * Returns true only when [rawJson] already advertises BOTH the exact [scruplePk] AND the
         * exact [scrupleMints] set (and non-empty mints whenever [scrupleMints] is non-empty).
         */
        fun matchesScrupleAdvertisement(
            rawJson: String?,
            scruplePk: String,
            scrupleMints: List<ScrupleMintEntry>
        ): Boolean {
            if (rawJson.isNullOrBlank()) return false
            val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: return false
            val existingPk = parseScruplePk(obj["scruple_pk"]?.jsonPrimitive?.content) ?: return false
            if (existingPk != scruplePk.trim().lowercase()) return false
            val existingMints = parseScrupleMints(obj)
            if (scrupleMints.isNotEmpty() && existingMints.isEmpty()) return false
            return scrupleAdvertisementSignature(existingPk, existingMints) ==
                scrupleAdvertisementSignature(scruplePk, scrupleMints)
        }

        /**
         * Builds a `kind:0` JSON content string that preserves all existing fields (from
         * [existingRawJson] when available, otherwise from [fallbackProfile]) and sets
         * `scruple_pk` and `scruple_mints`.
         */
        fun mergeScrupleFields(
            existingRawJson: String?,
            fallbackProfile: ProfileData?,
            scruplePk: String,
            scrupleMints: List<ScrupleMintEntry>
        ): String {
            val parsedExisting = existingRawJson?.let { raw ->
                runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }
            return buildJsonObject {
                if (parsedExisting != null) {
                    parsedExisting.forEach { (key, value) ->
                        if (key != "scruple_pk" && key != "scruple_mints") put(key, value)
                    }
                } else if (fallbackProfile != null) {
                    fallbackProfile.name?.takeUnlessBlank()?.let { put("name", JsonPrimitive(it)) }
                    fallbackProfile.displayName?.takeUnlessBlank()?.let { put("display_name", JsonPrimitive(it)) }
                    fallbackProfile.about?.takeUnlessBlank()?.let { put("about", JsonPrimitive(it)) }
                    fallbackProfile.picture?.takeUnlessBlank()?.let { put("picture", JsonPrimitive(it)) }
                    fallbackProfile.banner?.takeUnlessBlank()?.let { put("banner", JsonPrimitive(it)) }
                    fallbackProfile.nip05?.takeUnlessBlank()?.let { put("nip05", JsonPrimitive(it)) }
                    fallbackProfile.lud16?.takeUnlessBlank()?.let { put("lud16", JsonPrimitive(it)) }
                    fallbackProfile.clinkOffer?.takeUnlessBlank()?.let { put("clink_offer", JsonPrimitive(it)) }
                }
                put("scruple_pk", JsonPrimitive(scruplePk.trim().lowercase()))
                if (scrupleMints.isNotEmpty()) {
                    put(
                        "scruple_mints",
                        buildJsonArray {
                            scrupleMints.forEach { mint ->
                                add(
                                    buildJsonObject {
                                        put("fed_id", JsonPrimitive(mint.fedId.trim().lowercase()))
                                        put("url", JsonPrimitive(mint.url.trim().trimEnd('/')))
                                    }
                                )
                            }
                        }
                    )
                }
            }.toString()
        }
    }
}
