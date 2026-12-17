package com.scroop.app.nostr

import kotlinx.serialization.Serializable
import money.scruple.ecash.ScrupleToken
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.TokenLockInfo
import money.scruple.ecash.TokenNoteInfo
import java.io.ByteArrayOutputStream

/**
 * Scruple Tips (`kind:10022` configuration + `kind:9322` tip events) — server-less,
 * asynchronous eCash tips that embed a P2PK-locked SIP-0002 `scashA...` token directly in
 * a Nostr event, so the locked payment itself is the receipt and the recipient can claim it
 * while offline.
 *
 * Spec: https://github.com/nostr-protocol/nips/pull/2579
 *
 * Discovery (`kind:10022`, replaceable — Appendix A):
 *  - `["pubkey", "<sqisign-pk-166-hex>"]`           required, exactly one (active key for new tips)
 *  - `["pubkey_prev", "<old-sqisign-pk-166-hex>"]`  optional, 0..N (historical keys after rotation)
 *  - `["mint", "<fed_id>", "<gateway_url>"]`        required, 1..N (accepted SIP-0002 federations)
 *  - `["relay", "<wss://...>"]`                     optional, 0..N (preferred tip relays; fallback NIP-65)
 *
 * Tip event (`kind:9322` — Appendix B):
 *  - `["scash", "<scashA...>"]`                     required, exactly one
 *  - `["salt", "<64-hex>"]`                         recommended, SIP-0002 §3.7 attribution salt
 *  - `["p", "<recipient-nostr-pubkey>"]`            required, exactly one
 *  - `["u", "<fed_id>", "<gateway-url>?"]`          required, exactly one (fed_id matches token)
 *  - `["amount", "<grains>"]`                       optional, informational only
 *  - `["e", "<event-id>", "<relay-hint>?"]`         optional, tipped event
 *  - `["a", "<kind>:<pubkey>:<d>", "<hint>?"]`      optional, tipped addressable event
 *  - `["k", "<kind>"]`                              optional, kind of the tipped event
 *
 * The `content` carries an optional human-readable message.
 */
object NipScrupleTips {
    /** Replaceable Scruple Tip configuration event (analogous to NIP-61 `kind:10019`). */
    const val KIND_CONFIG = 10022

    /** Regular Scruple Tip event carrying a P2PK-locked `scashA...` token. */
    const val KIND = 9322

    private val CONTEXT_DOMAIN = "scruple-nostr-tip-v1".toByteArray(Charsets.UTF_8)

    /** Parsed `kind:10022` Scruple Tip discovery configuration for a Nostr pubkey. */
    @Serializable
    data class ScrupleTipConfig(
        /** Active 83-byte SQIsign Round-3 L1 pubkey (166 lowercase hex chars) for new tips. */
        val pubkey: String,
        /** Retired SQIsign pubkeys retained so observers keep validating historical tips. */
        val prevPubkeys: List<String> = emptyList(),
        /** Accepted SIP-0002 federations. */
        val mints: List<ScrupleMintEntry> = emptyList(),
        /** Optional preferred relays for `kind:9322` delivery; falls back to NIP-65 when empty. */
        val relays: List<String> = emptyList(),
        val updatedAt: Long = 0L
    ) {
        /** Active key plus all retired keys accepted when validating historical tips. */
        val allPubkeys: Set<String>
            get() = buildSet {
                add(pubkey.lowercase())
                prevPubkeys.forEach { add(it.lowercase()) }
            }

        val isValid: Boolean
            get() = pubkey.length == 166 && mints.isNotEmpty()
    }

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
        val message: String,
        val salt: String? = null
    )

    /** Parses a replaceable `kind:10022` event, returning null if `pubkey` or `mint` tags are missing/invalid. */
    fun parseConfig(event: NostrEvent): ScrupleTipConfig? {
        if (event.kind != KIND_CONFIG) return null
        val activePk = event.tags
            .firstOrNull { it.size >= 2 && it[0] == "pubkey" }
            ?.get(1)?.trim()?.lowercase()
            ?.let(::parseScruplePk)
            ?: return null

        val prevPks = event.tags
            .filter { it.size >= 2 && it[0] == "pubkey_prev" }
            .mapNotNull { parseScruplePk(it[1].trim().lowercase()) }
            .filter { it != activePk }
            .distinct()

        val mints = event.tags
            .filter { it.size >= 3 && it[0] == "mint" }
            .mapNotNull { tag ->
                val fedId = tag[1].trim().lowercase()
                if (fedId.length != 64 || !fedId.isHex()) return@mapNotNull null
                val url = tag[2].trim().trimEnd('/')
                if (!isValidMintUrl(url)) {
                    return@mapNotNull null
                }
                ScrupleMintEntry(fedId, url)
            }
            .distinctBy { it.fedId }

        if (mints.isEmpty()) return null

        val relays = event.tags
            .filter { it.size >= 2 && it[0] == "relay" }
            .mapNotNull { tag ->
                val url = tag[1].trim().trimEnd('/')
                if (url.startsWith("wss://") || url.startsWith("ws://")) url else null
            }
            .distinct()

        return ScrupleTipConfig(
            pubkey = activePk,
            prevPubkeys = prevPks,
            mints = mints,
            relays = relays,
            updatedAt = event.created_at
        )
    }

    /** Builds the tag list for a `kind:10022` Scruple Tip Configuration event. */
    fun buildConfigTags(
        pubkey: String,
        mints: List<ScrupleMintEntry>,
        prevPubkeys: List<String> = emptyList(),
        relays: List<String> = emptyList()
    ): List<List<String>> {
        val active = pubkey.trim().lowercase()
        val tags = mutableListOf<List<String>>()
        tags.add(listOf("pubkey", active))
        prevPubkeys
            .map { it.trim().lowercase() }
            .filter { it.length == 166 && it.isHex() && it != active }
            .distinct()
            .forEach { tags.add(listOf("pubkey_prev", it)) }
        mints
            .map { ScrupleMintEntry(it.fedId.trim().lowercase(), it.url.trim().trimEnd('/')) }
            .filter { it.fedId.length == 64 && it.fedId.isHex() && it.url.isNotBlank() }
            .distinctBy { it.fedId }
            .forEach { tags.add(listOf("mint", it.fedId, it.url)) }
        relays
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("wss://") || it.startsWith("ws://") }
            .distinct()
            .forEach { tags.add(listOf("relay", it)) }
        return tags
    }

    /** Stable signature for a `kind:10022` configuration so redundant publishes are skipped. */
    fun configSignature(
        pubkey: String,
        mints: List<ScrupleMintEntry>,
        prevPubkeys: List<String> = emptyList(),
        relays: List<String> = emptyList()
    ): String {
        val active = pubkey.trim().lowercase()
        val normPrev = prevPubkeys
            .map { it.trim().lowercase() }
            .filter { it.length == 166 && it.isHex() && it != active }
            .distinct()
            .sorted()
            .joinToString(",")
        val normMints = mints
            .map { "${it.fedId.trim().lowercase()}=${it.url.trim().trimEnd('/')}" }
            .distinct()
            .sorted()
            .joinToString(",")
        val normRelays = relays
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("wss://") || it.startsWith("ws://") }
            .distinct()
            .sorted()
            .joinToString(",")
        return "v2|$active|$normPrev|$normMints|$normRelays"
    }

    /** Returns true when [event] is a valid `kind:10022` matching the exact advertised config. */
    fun matchesConfig(
        event: NostrEvent?,
        pubkey: String,
        mints: List<ScrupleMintEntry>,
        prevPubkeys: List<String> = emptyList(),
        relays: List<String> = emptyList()
    ): Boolean {
        val parsed = event?.let(::parseConfig) ?: return false
        return configSignature(parsed.pubkey, parsed.mints, parsed.prevPubkeys, parsed.relays) ==
            configSignature(pubkey, mints, prevPubkeys, relays)
    }

    /** Builds the tag set for a `kind:9322` tip event carrying [token] (already P2PK-locked). */
    fun buildTags(
        token: String,
        recipientPubkey: String,
        fedId: String,
        fedUrl: String?,
        amountGrains: Long,
        targetEventId: String? = null,
        targetRelayHint: String? = null,
        targetATag: String? = null,
        targetKind: Int? = null,
        salt: String? = null
    ): List<List<String>> {
        val tags = mutableListOf<List<String>>()
        tags.add(listOf("scash", token.trim()))
        if (!salt.isNullOrBlank()) {
            val normalizedSalt = salt.trim().lowercase()
            if (normalizedSalt.length == 64 && normalizedSalt.isHex()) {
                tags.add(listOf("salt", normalizedSalt))
            }
        }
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
        val saltTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "salt" }
        val salt = saltTag?.get(1)?.trim()?.lowercase()
        // If a salt tag is explicitly present, require it to be valid 64-char hex.
        if (saltTag != null && (salt == null || salt.length != 64 || !salt.isHex())) return null
        return ScrupleTip(
            eventId = event.id,
            senderPubkey = event.pubkey.lowercase(),
            createdAt = event.created_at,
            token = scash,
            recipientPubkey = recipient,
            fedId = fedId,
            fedUrl = fedUrl,
            amountGrains = amount,
            targetEventId = eTag?.get(1)?.lowercase()?.takeIf { it.length == 64 && it.isHex() },
            targetATag = aTag,
            targetKind = kTag,
            message = event.content,
            salt = salt
        )
    }

    /**
     * Canonical preimage for NIP-XX Appendix D `context_hash`:
     * ```
     * "scruple-nostr-tip-v1"
     * || sender_pubkey (32 B)
     * || recipient_pubkey (32 B)
     * || u32_le(e_val.len()) || utf8(e_val)
     * || u32_le(a_val.len()) || utf8(a_val)
     * ```
     */
    fun buildContextHashPayload(
        senderPubkey: String,
        recipientPubkey: String,
        targetEventId: String? = null,
        targetATag: String? = null
    ): ByteArray {
        val senderBytes = hexToBytes32(senderPubkey)
        val recipientBytes = hexToBytes32(recipientPubkey)
        val eBytes = (targetEventId?.trim()?.lowercase() ?: "").toByteArray(Charsets.UTF_8)
        val aBytes = (targetATag ?: "").toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(
            CONTEXT_DOMAIN.size + 32 + 32 + 4 + eBytes.size + 4 + aBytes.size
        )
        out.write(CONTEXT_DOMAIN)
        out.write(senderBytes)
        out.write(recipientBytes)
        writeU32Le(out, eBytes.size)
        out.write(eBytes)
        writeU32Le(out, aBytes.size)
        out.write(aBytes)
        return out.toByteArray()
    }

    /** Computes the 64-hex BLAKE3 `context_hash` binding `(senderPubkey, recipientPubkey, e, a)`. */
    fun computeContextHash(
        senderPubkey: String,
        recipientPubkey: String,
        targetEventId: String? = null,
        targetATag: String? = null,
        blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
    ): String {
        val payload = buildContextHashPayload(senderPubkey, recipientPubkey, targetEventId, targetATag)
        return blake3Fn(payload).lowercase()
    }

    /**
     * Verifies `salt` attribution on [tip] if present. Returns `true` when no `salt` tag is
     * attached, or when `salt` matches every note's secret via `scruple-ecash-context-v1`.
     */
    fun verifyTipAttribution(
        tip: ScrupleTip,
        contextVerifier: ((token: String, contextHashHex: String, saltHex: String) -> Boolean)? = ScrupleToken::verifyContext,
        blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
    ): Boolean {
        val salt = tip.salt ?: return true
        val verifier = contextVerifier ?: return true
        return try {
            val ctxHash = computeContextHash(
                senderPubkey = tip.senderPubkey,
                recipientPubkey = tip.recipientPubkey,
                targetEventId = tip.targetEventId,
                targetATag = tip.targetATag,
                blake3Fn = blake3Fn
            )
            verifier(tip.token, ctxHash, salt)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Mode-1 fast offline validation (Appendix E) against a single receiving key.
     * Prefer the [recipientValidPks] overload when historical rotated keys (`pubkey_prev`) may apply.
     */
    fun validateForRecipient(
        tip: ScrupleTip,
        info: TokenInfo,
        recipientScruplePk: String,
        acceptedFedIds: Set<String>,
        contextVerifier: ((token: String, contextHashHex: String, saltHex: String) -> Boolean)? = null,
        blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
    ): TokenInfo? = validateForRecipient(
        tip = tip,
        info = info,
        recipientValidPks = setOf(recipientScruplePk),
        acceptedFedIds = acceptedFedIds,
        contextVerifier = contextVerifier,
        blake3Fn = blake3Fn
    )

    /**
     * Mode-1 fast offline validation (Appendix E): checks a strictly-decoded [info] against the
     * recipient's valid SQIsign keys (`pubkey` + any `pubkey_prev`), accepted federation ids,
     * and optional `salt` context binding.
     */
    fun validateForRecipient(
        tip: ScrupleTip,
        info: TokenInfo,
        recipientValidPks: Set<String>,
        acceptedFedIds: Set<String>,
        contextVerifier: ((token: String, contextHashHex: String, saltHex: String) -> Boolean)? = null,
        blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
    ): TokenInfo? {
        val fedId = tip.fedId
        if (fedId.length != 64 || !fedId.isHex()) return null
        if (info.federationId.lowercase() != fedId) return null
        if (fedId !in acceptedFedIds) return null
        if (info.notes.isEmpty()) return null
        val validPks = recipientValidPks.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (validPks.isEmpty()) return null
        for (note in info.notes) {
            val lock = note.lock as? TokenLockInfo.P2pk ?: return null
            if (lock.receiverPubkeyHex.lowercase() !in validPks) return null
        }
        if (tip.salt != null && !verifyTipAttribution(tip, contextVerifier, blake3Fn)) {
            return null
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

    /**
     * Observer deduplication key per NIP-XX Appendix E step 6: the note commitment `cm`
     * (64 lowercase hex chars), falling back to `(fed_id, tree_id, leaf_index)` only if
     * `commitmentHex` was not populated (e.g. hand-constructed test fixtures).
     */
    fun noteKey(fedId: String, note: TokenNoteInfo): String {
        val cm = note.commitmentHex.trim().lowercase()
        if (cm.length == 64 && cm.isHex()) return "cm:$cm"
        return "$fedId:${note.treeId}:${note.leafIndex}"
    }

    /** Observer deduplication keys (`cm`) for all notes in [info]. */
    fun noteKeys(fedId: String, info: TokenInfo): List<String> =
        info.notes.map { noteKey(fedId, it) }

    /**
     * Recipient claim-tracking key per NIP-XX Appendix F: the spend nullifier `nf`
     * (64 lowercase hex chars), falling back to `cm` and then `(fed_id, tree_id, leaf_index)`.
     */
    fun claimKey(fedId: String, note: TokenNoteInfo): String {
        val nf = note.nullifierHex.trim().lowercase()
        if (nf.length == 64 && nf.isHex()) return "nf:$nf"
        return noteKey(fedId, note)
    }

    /** Recipient claim-tracking keys (`nf`) for all notes in [info]. */
    fun claimKeys(fedId: String, info: TokenInfo): List<String> =
        info.notes.map { claimKey(fedId, it) }

    /** Per-note observer deduplication state for NIP-XX Appendix E step 6. */
    data class CountedNoteRecord(
        val eventId: String,
        val attributed: Boolean
    )

    /** Result of validating and deduplicating a `kind:9322` tip for observer display. */
    data class VerifiedTipAggregation(
        /** Newly counted grains to add to the target's total (never double-counts an existing `cm`). */
        val addedGrains: Long,
        /** Grains attributable to this tip event (includes grains upgraded from unattributed -> salt-verified). */
        val displayGrains: Long,
        /** Prior unattributed event IDs superseded because this salt-attributed event proved ownership of the same `cm`. */
        val supersededEventIds: Set<String> = emptySet()
    )

    /**
     * Validates a decoded [info] for observer note-total aggregation per NIP-XX Appendix E:
     * - Enforces federation match, P2PK locks, `kind:10022` (or legacy `kind:0`) recipient keys & mints,
     *   and `salt` context binding when present.
     * - Ignores refundable notes with `locktime > 0` (Appendix E step 5).
     * - Deduplicates notes by commitment `cm` (Appendix E step 6), and when a verified `salt`-attributed
     *   event arrives for a `cm` previously recorded only by an unattributed event, transfers attribution
     *   to the attributed event without double-counting grains.
     */
    fun collectVerifiedTip(
        tip: ScrupleTip,
        info: TokenInfo,
        recipientConfig: ScrupleTipConfig?,
        recipientProfile: ProfileData?,
        countedNotesByCm: MutableMap<String, CountedNoteRecord>,
        contextVerifier: ((token: String, contextHashHex: String, saltHex: String) -> Boolean)? = null,
        blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
    ): VerifiedTipAggregation {
        val empty = VerifiedTipAggregation(addedGrains = 0L, displayGrains = 0L)
        if (info.federationId.lowercase() != tip.fedId || info.notes.isEmpty()) return empty
        if (info.notes.any { it.lock !is TokenLockInfo.P2pk }) return empty
        if (tip.salt != null && !verifyTipAttribution(tip, contextVerifier, blake3Fn)) return empty

        val validPks: Set<String>?
        val acceptedFeds: Set<String>?
        when {
            recipientConfig != null && recipientConfig.isValid -> {
                validPks = recipientConfig.allPubkeys
                acceptedFeds = recipientConfig.mints.map { it.fedId.lowercase() }.toSet()
            }
            recipientProfile != null && recipientProfile.supportsScrupleTips -> {
                validPks = recipientProfile.allScruplePks
                acceptedFeds = recipientProfile.scrupleMints.map { it.fedId.lowercase() }.toSet()
            }
            else -> {
                validPks = null
                acceptedFeds = null
            }
        }
        if (validPks != null && acceptedFeds != null) {
            validateForRecipient(
                tip = tip,
                info = info,
                recipientValidPks = validPks,
                acceptedFedIds = acceptedFeds,
                contextVerifier = contextVerifier,
                blake3Fn = blake3Fn
            ) ?: return empty
        }

        val isAttributed = tip.salt != null
        var addedGrains = 0L
        var displayGrains = 0L
        val superseded = mutableSetOf<String>()
        for (note in info.notes) {
            val lock = note.lock as? TokenLockInfo.P2pk ?: continue
            // Appendix E step 5: ignore refundable notes with locktime > 0 in observer tallies.
            if (lock.locktime != 0L) continue
            val key = noteKey(tip.fedId, note)
            val existing = countedNotesByCm[key]
            when {
                existing == null -> {
                    countedNotesByCm[key] = CountedNoteRecord(tip.eventId, attributed = isAttributed)
                    addedGrains += note.amount.value
                    displayGrains += note.amount.value
                }
                !existing.attributed && isAttributed -> {
                    // Appendix E step 6: prefer the salt-attributed event on cm collision
                    // without double-counting the note's grains.
                    countedNotesByCm[key] = CountedNoteRecord(tip.eventId, attributed = true)
                    displayGrains += note.amount.value
                    if (existing.eventId != tip.eventId) {
                        superseded.add(existing.eventId)
                    }
                }
            }
        }
        return VerifiedTipAggregation(
            addedGrains = addedGrains,
            displayGrains = displayGrains,
            supersededEventIds = superseded
        )
    }

    /**
     * Validates a decoded [info] for note-total aggregation and returns the sum of grains
     * from notes not already present in [countedNoteKeys] (mutating [countedNoteKeys] with
     * newly accepted `cm` keys). Returns 0 when the token fails federation/P2PK/recipient/salt
     * checks or every note was already counted.
     */
    fun collectVerifiedGrains(
        tip: ScrupleTip,
        info: TokenInfo,
        recipientProfile: ProfileData?,
        countedNoteKeys: MutableSet<String>,
        contextVerifier: ((token: String, contextHashHex: String, saltHex: String) -> Boolean)? = null,
        blake3Fn: (ByteArray) -> String = ScrupleToken::blake3Hex
    ): Long {
        val mapView = countedNoteKeys.associateWith { CountedNoteRecord(eventId = "", attributed = true) }.toMutableMap()
        val result = collectVerifiedTip(
            tip = tip,
            info = info,
            recipientConfig = null,
            recipientProfile = recipientProfile,
            countedNotesByCm = mapView,
            contextVerifier = contextVerifier,
            blake3Fn = blake3Fn
        )
        countedNoteKeys.addAll(mapView.keys)
        return result.addedGrains
    }

    /** True when [tip] targets [eventId] via its `e` tag or the addressable coordinate [aTag]. */
    fun targets(tip: ScrupleTip, eventId: String? = null, aTag: String? = null): Boolean {
        if (eventId != null && tip.targetEventId == eventId.lowercase()) return true
        if (aTag != null && tip.targetATag == aTag) return true
        return false
    }

    private fun hexToBytes32(hex: String): ByteArray {
        val clean = hex.trim().lowercase()
        require(clean.length == 64 && clean.isHex()) { "Expected 64-char hex pubkey" }
        val out = ByteArray(32)
        for (i in 0 until 32) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun writeU32Le(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun isValidMintUrl(url: String): Boolean {
        if (url.isEmpty()) return false
        if (url.startsWith("https://")) return true
        if (url.endsWith(".onion")) return true
        val host = url.removePrefix("http://").substringBefore('/').substringBefore(':')
        return host.endsWith(".onion") && host.length > ".onion".length
    }

    private fun String.isHex(): Boolean = all { it in '0'..'9' || it in 'a'..'f' }
}
