package com.scroop.app.nostr

import money.scruple.ecash.TokenInfo
import money.scruple.ecash.TokenLockInfo

/**
 * Scruple Tips (`kind:9322`) — server-less, asynchronous eCash tips that embed a
 * P2PK-locked SIP-0002 `scashA...` token directly in a Nostr event, so the locked
 * payment itself is the receipt and the recipient can claim it while offline.
 *
 * Spec: https://github.com/nostr-protocol/nips/pull/2579
 *
 * Tag layout (Appendix B):
 *  - `["scash", "<scashA...>"]`                     required, exactly one
 *  - `["p", "<recipient-nostr-pubkey>"]`            required, exactly one
 *  - `["u", "<fed_id>", "<gateway-url>?"]`          required, exactly one (fed_id matches token)
 *  - `["amount", "<grains>"]`                       optional, informational only
 *  - `["e", "<event-id>", "<relay-hint>?"]`         optional, tipped event
 *  - `["a", "<kind>:<pubkey>:<d>", "<hint>?"]`      optional, tipped addressable event
 *  - `["k", "<kind>"]`                              optional, kind of the tipped event
 *
 * The `content` carries an optional human-readable message.
 *
 * Decoding the token itself ([money.scruple.ecash.ScrupleToken.inspect]) is a native
 * SDK call; everything here is pure so it can be validated and unit-tested offline.
 */
object NipScrupleTips {
    const val KIND = 9322

    /** A parsed `kind:9322` event. Amounts stay in raw grains; the decoded token is authoritative. */
    data class ScrupleTip(
        val eventId: String,
        val senderPubkey: String,
        val createdAt: Long,
        val token: String,
        val recipientPubkey: String,
        val fedId: String,
        val fedUrl: String?,
        val amountGrains: Long?,
        val targetEventId: String?,
        val targetATag: String?,
        val targetKind: Int?,
        val message: String
    )

    /** Builds the tag set for a tip event carrying [token] (already P2PK-locked to the recipient). */
    fun buildTags(
        token: String,
        recipientPubkey: String,
        fedId: String,
        fedUrl: String?,
        amountGrains: Long,
        targetEventId: String? = null,
        targetRelayHint: String? = null,
        targetATag: String? = null,
        targetKind: Int? = null
    ): List<List<String>> {
        val tags = mutableListOf<List<String>>()
        tags.add(listOf("scash", token.trim()))
        tags.add(listOf("p", recipientPubkey.lowercase()))
        tags.add(
            if (!fedUrl.isNullOrBlank()) listOf("u", fedId.lowercase(), fedUrl.trim().trimEnd('/'))
            else listOf("u", fedId.lowercase())
        )
        tags.add(listOf("amount", amountGrains.toString()))
        if (!targetEventId.isNullOrBlank()) {
            tags.add(
                if (!targetRelayHint.isNullOrBlank()) listOf("e", targetEventId.lowercase(), targetRelayHint)
                else listOf("e", targetEventId.lowercase())
            )
        }
        if (!targetATag.isNullOrBlank()) tags.add(listOf("a", targetATag))
        if (targetKind != null) tags.add(listOf("k", targetKind.toString()))
        return tags
    }

    /** Parses a `kind:9322` event, returning null when required tags are missing or malformed. */
    fun parse(event: NostrEvent): ScrupleTip? {
        if (event.kind != KIND) return null
        val scash = event.tags.firstOrNull { it.size >= 2 && it[0] == "scash" && it[1].startsWith("scashA") }
            ?.get(1) ?: return null
        val recipient = event.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)?.lowercase()
            ?.takeIf { it.length == 64 && it.isHex() } ?: return null
        val uTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "u" }
        val fedId = uTag?.get(1)?.lowercase()?.takeIf { it.length == 64 && it.isHex() } ?: return null
        val fedUrl = uTag.getOrNull(2)?.takeUnless { it.isBlank() }
        val amount = event.tags.firstOrNull { it.size >= 2 && it[0] == "amount" }
            ?.get(1)?.toLongOrNull()?.takeIf { it > 0 }
        val eTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }
        val aTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "a" }?.get(1)
        val kTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "k" }?.get(1)?.toIntOrNull()
        return ScrupleTip(
            eventId = event.id,
            senderPubkey = event.pubkey,
            createdAt = event.created_at,
            token = scash,
            recipientPubkey = recipient,
            fedId = fedId,
            fedUrl = fedUrl,
            amountGrains = amount,
            targetEventId = eTag?.get(1)?.lowercase()?.takeIf { it.length == 64 && it.isHex() },
            targetATag = aTag,
            targetKind = kTag,
            message = event.content
        )
    }

    /**
     * Mode-1 fast offline validation (Appendix E): checks a strictly-decoded [info] against the
     * recipient's advertised `scruple_pk` and accepted federation ids. Returns null when the tip
     * must be ignored: fed mismatch, federation not in `scruple_mints`, a note without a P2PK
     * lock, or a note locked to someone else's key.
     */
    fun validateForRecipient(
        tip: ScrupleTip,
        info: TokenInfo,
        recipientScruplePk: String,
        acceptedFedIds: Set<String>
    ): TokenInfo? {
        val fedId = tip.fedId
        if (!fedId.matches(Regex("^[0-9a-f]{64}$"))) return null
        if (info.federationId.lowercase() != fedId) return null
        if (fedId !in acceptedFedIds) return null
        if (info.notes.isEmpty()) return null
        val pk = recipientScruplePk.lowercase()
        for (note in info.notes) {
            val lock = note.lock as? TokenLockInfo.P2pk ?: return null
            if (lock.receiverPubkeyHex.lowercase() != pk) return null
        }
        return info
    }

    /**
     * Total grains a recipient may claim right now. Notes with `locktime > 0` are excluded —
     * the sender can still reclaim those until the federation epoch passes the locktime.
     */
    fun claimableGrains(info: TokenInfo): Long =
        info.notes
            .filter { (it.lock as? TokenLockInfo.P2pk)?.locktime == 0L }
            .sumOf { it.amount.value }

    /** Dedupe keys `(fed_id, tree_id, leaf_index)` per Appendix E step 6. */
    fun noteKeys(fedId: String, info: TokenInfo): List<String> =
        info.notes.map { noteKey(fedId, it.treeId, it.leafIndex) }

    fun noteKey(fedId: String, treeId: Int, leafIndex: Long): String = "$fedId:$treeId:$leafIndex"

    /**
     * Validates a decoded [info] for note-total aggregation and returns the sum of grains
     * from notes not already present in [countedNoteKeys] (mutating [countedNoteKeys] with
     * newly accepted keys). Returns 0 when the token fails federation/P2PK/recipient checks
     * or every note was already counted.
     */
    fun collectVerifiedGrains(
        tip: ScrupleTip,
        info: TokenInfo,
        recipientProfile: ProfileData?,
        countedNoteKeys: MutableSet<String>
    ): Long {
        if (info.federationId.lowercase() != tip.fedId || info.notes.isEmpty()) return 0L
        if (info.notes.any { it.lock !is TokenLockInfo.P2pk }) return 0L
        if (recipientProfile != null && recipientProfile.supportsScrupleTips) {
            val acceptedFeds = recipientProfile.scrupleMints.map { it.fedId }.toSet()
            validateForRecipient(tip, info, recipientProfile.scruplePk!!, acceptedFeds) ?: return 0L
        }
        var grains = 0L
        for (note in info.notes) {
            val key = noteKey(tip.fedId, note.treeId, note.leafIndex)
            if (countedNoteKeys.add(key)) {
                grains += note.amount.value
            }
        }
        return grains
    }

    /** True when [tip] targets [eventId] via its `e` tag or the addressable coordinate [aTag]. */
    fun targets(tip: ScrupleTip, eventId: String? = null, aTag: String? = null): Boolean {
        if (eventId != null && tip.targetEventId == eventId.lowercase()) return true
        if (aTag != null && tip.targetATag == aTag) return true
        return false
    }

    private fun String.isHex(): Boolean = all { it in '0'..'9' || it in 'a'..'f' }
}
