package com.scroop.app.nostr

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
     * SQIsign Round-3 Level 1 public key (166 lowercase hex chars) advertised in kind-0
     * for receiving Scruple Tips (`kind:9322`). Null when the user does not accept tips.
     * Spec: nostr-protocol/nips PR #2579 (Scruple Tips).
     */
    val scruplePk: String? = null,
    /** Federations (`fed_id` + guardian gateway URL) the user accepts Scruple Tips on. */
    val scrupleMints: List<ScrupleMintEntry> = emptyList(),
    val updatedAt: Long
) {
    val displayString: String
        get() = displayName.takeUnlessBlank()
            ?: name.takeUnlessBlank()
            ?: "${pubkey.take(8)}...${pubkey.takeLast(4)}"

    /** True when this user advertises a valid `scruple_pk` and at least one Scruple mint. */
    val supportsScrupleTips: Boolean
        get() = scruplePk != null && scrupleMints.isNotEmpty()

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
    }
}
