package com.scroop.app.nostr

import java.security.MessageDigest

/**
 * NIP-78: Arbitrary custom app data (kind 30078).
 * Used for encrypted wallet backup — mnemonic is NIP-44 encrypted to the user's
 * own pubkey and published as an addressable event to relays.
 *
 * Compatible with addy's spark-wallet-backup format for cross-app restore.
 */
object Nip78 {
    const val KIND = 30078
    private const val D_TAG_PREFIX = "spark-wallet-backup"

    /** Normalize mnemonic: trim, lowercase, collapse whitespace. */
    fun normalizeMnemonic(mnemonic: String): String =
        mnemonic.trim().lowercase().replace(Regex("\\s+"), " ")

    /** Deterministic wallet ID from mnemonic — SHA-256 first 16 hex chars. */
    fun computeWalletId(mnemonic: String): String {
        val normalized = normalizeMnemonic(mnemonic)
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(normalized.toByteArray(Charsets.UTF_8))
        return hash.toHex().substring(0, 16)
    }

    fun buildBackupDTag(walletId: String): String = "$D_TAG_PREFIX:$walletId"

    /**
     * Create a kind 30078 backup event with NIP-44 encrypted mnemonic.
     * Uses [NostrSigner] so it works with both local keys and NIP-55 remote signers.
     */
    suspend fun createBackupEvent(signer: NostrSigner, mnemonic: String): NostrEvent {
        val normalized = normalizeMnemonic(mnemonic)
        val walletId = computeWalletId(normalized)
        val dTag = buildBackupDTag(walletId)

        // Encrypt to self (own pubkey)
        val encrypted = signer.nip44Encrypt(normalized, signer.pubkeyHex)

        val tags = listOf(
            listOf("d", dTag),
            listOf("client", "Scroop"),
            listOf("encryption", "nip44")
        )

        return signer.signEvent(kind = KIND, content = encrypted, tags = tags)
    }

    /**
     * Decrypt a backup event's content and validate as a mnemonic.
     * Returns the mnemonic or null if decryption/validation fails.
     */
    suspend fun decryptBackup(signer: NostrSigner, event: NostrEvent): String? {
        if (isDeletedBackup(event)) return null
        return try {
            val decrypted = signer.nip44Decrypt(event.content, event.pubkey)
            val words = decrypted.trim().split(Regex("\\s+"))
            if (words.size in listOf(12, 15, 18, 21, 24)) decrypted.trim() else null
        } catch (_: Exception) {
            null
        }
    }

    /** Check if a backup event has been deleted. */
    fun isDeletedBackup(event: NostrEvent): Boolean {
        if (event.content.isBlank()) return true
        return event.tags.any { it.size >= 2 && it[0] == "deleted" && it[1] == "true" }
    }

    /** Extract wallet ID from a backup event's d tag, or null. */
    fun extractWalletId(event: NostrEvent): String? {
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
            ?: return null
        return if (dTag.startsWith("$D_TAG_PREFIX:")) {
            dTag.removePrefix("$D_TAG_PREFIX:")
        } else if (dTag == D_TAG_PREFIX) {
            null // legacy format without wallet ID
        } else {
            null
        }
    }

    /**
     * Build a filter to fetch spark wallet backups for a pubkey.
     * When [knownDTags] is provided, filters to those exact d-tags.
     * Otherwise fetches all kind 30078 for the author (relay-side prefix
     * filtering isn't supported by NIP-01, so client-side filtering is needed).
     */
    fun backupFilter(pubkeyHex: String, knownDTags: List<String>? = null): Filter = Filter(
        kinds = listOf(KIND),
        authors = listOf(pubkeyHex),
        dTags = knownDTags
    )

    /** Build a filter targeting a specific wallet's d-tag for per-relay status checks. */
    fun backupFilterForDTag(pubkeyHex: String, mnemonic: String): Filter {
        val walletId = computeWalletId(mnemonic)
        val dTag = buildBackupDTag(walletId)
        return Filter(
            kinds = listOf(KIND),
            authors = listOf(pubkeyHex),
            dTags = listOf(dTag)
        )
    }

    /**
     * Create a tombstone event that marks a backup as deleted.
     * Publishes a kind 30078 with empty content and a "deleted" tag, same d-tag as the backup.
     */
    suspend fun createDeleteEvent(signer: NostrSigner, mnemonic: String): NostrEvent {
        val normalized = normalizeMnemonic(mnemonic)
        val walletId = computeWalletId(normalized)
        val dTag = buildBackupDTag(walletId)
        return createDeleteEventForDTag(signer, dTag)
    }

    /**
     * `created_at` for a new version of an addressable event. Relays keep the newest, so it has to
     * beat [newerThan] even when that was published this second or by a device with a fast clock.
     */
    internal fun nextCreatedAt(newerThan: Long?, now: Long = System.currentTimeMillis() / 1000): Long =
        if (newerThan == null) now else maxOf(now, newerThan + 1)

    /** Create a tombstone for a specific d-tag value, dated after the [newerThan] version of it. */
    suspend fun createDeleteEventForDTag(signer: NostrSigner, dTag: String, newerThan: Long? = null): NostrEvent {
        val tags = listOf(
            listOf("d", dTag),
            listOf("deleted", "true")
        )
        return signer.signEvent(kind = KIND, content = "", tags = tags, createdAt = nextCreatedAt(newerThan))
    }

    /** Extract the d-tag value from an event, or null. */
    fun extractDTag(event: NostrEvent): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)

    // ─── Scruple eCash wallet backup ──────────────────────────────────
    //
    // Same event shape as the Spark backup (24-word phrase, NIP-44 encrypted
    // to self, one addressable event per wallet) under its own `d` tag prefix
    // so neither wallet's search, restore, or delete can pick up the other's.

    private const val SCRUPLE_D_TAG_PREFIX = "scruple-wallet-backup"
    private val WALLET_ID_REGEX = Regex("[0-9a-f]{16}")

    fun buildScrupleBackupDTag(mnemonic: String): String =
        "$SCRUPLE_D_TAG_PREFIX:${computeWalletId(mnemonic)}"

    /** Wallet ID from a Scruple backup's `d` tag, or null if [event] isn't one. */
    fun extractScrupleWalletId(event: NostrEvent): String? =
        extractDTag(event)
            ?.takeIf { it.startsWith("$SCRUPLE_D_TAG_PREFIX:") }
            ?.removePrefix("$SCRUPLE_D_TAG_PREFIX:")
            ?.takeIf(WALLET_ID_REGEX::matches)

    /** Build + sign a kind-30078 event carrying the encrypted Scruple phrase, dated after [newerThan]. */
    suspend fun createScrupleBackupEvent(
        signer: NostrSigner,
        mnemonic: String,
        newerThan: Long? = null
    ): NostrEvent {
        val normalized = normalizeMnemonic(mnemonic)
        val encrypted = signer.nip44Encrypt(normalized, signer.pubkeyHex)
        val tags = listOf(
            listOf("d", buildScrupleBackupDTag(normalized)),
            listOf("client", "Scroop"),
            listOf("encryption", "nip44")
        )
        return signer.signEvent(kind = KIND, content = encrypted, tags = tags, createdAt = nextCreatedAt(newerThan))
    }

    /**
     * Decrypt a Scruple backup. Returns null unless it holds 24 words that
     * match the wallet ID the event was published under. Throws if the user turned the signer's
     * prompt down, so that they aren't asked again for every other backup.
     */
    suspend fun decryptScrupleBackup(signer: NostrSigner, event: NostrEvent): String? {
        val walletId = extractScrupleWalletId(event) ?: return null
        if (event.pubkey != signer.pubkeyHex || isDeletedBackup(event)) return null
        return try {
            val mnemonic = normalizeMnemonic(signer.nip44Decrypt(event.content, event.pubkey))
            mnemonic.takeIf { it.split(" ").size == 24 && computeWalletId(it) == walletId }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SignerCancelledException) {
            throw e
        } catch (e: SignerRejectedException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Newest live Scruple backup per wallet, most recent first. Tombstones are
     * dropped only after picking the newest event, so a relay that missed a
     * delete can't bring the old backup back.
     */
    fun latestScrupleBackups(events: List<NostrEvent>): List<NostrEvent> =
        events
            .filter { it.kind == KIND && extractScrupleWalletId(it) != null }
            .groupBy { extractScrupleWalletId(it) }
            .values
            .map { versions -> versions.maxWith(compareBy({ it.created_at }, { isDeletedBackup(it) })) }
            .filterNot { isDeletedBackup(it) }
            .sortedByDescending { it.created_at }

    // ─── NWC connection backup ────────────────────────────────────────
    //
    // Cross-platform NWC URI backup per `NWC_BACKUP_PARITY.md`. iOS
    // and Android both publish to / read from the same flat `d` tag
    // (`nwc-wallet-backup` — no `wisp-` prefix, intentional, for
    // cross-platform interop). Content is the raw NWC URI string,
    // NIP-44 v2 encrypted to self.

    const val NWC_BACKUP_D_TAG = "nwc-wallet-backup"

    /** Build + sign a kind-30078 event carrying the encrypted NWC URI. */
    suspend fun createNwcBackupEvent(signer: NostrSigner, uri: String): NostrEvent {
        val encrypted = signer.nip44Encrypt(uri.trim(), signer.pubkeyHex)
        val tags = listOf(
            listOf("d", NWC_BACKUP_D_TAG),
            listOf("client", "Scroop"),
            listOf("encryption", "nip44")
        )
        return signer.signEvent(kind = KIND, content = encrypted, tags = tags)
    }

    /**
     * Decrypt a kind-30078 NWC-backup event and return the raw URI.
     * Returns null when the content is empty, decrypt fails, or the
     * plaintext doesn't look like a `nostr+walletconnect://` URI.
     */
    suspend fun decryptNwcBackup(signer: NostrSigner, event: NostrEvent): String? {
        if (event.content.isBlank()) return null
        return try {
            val decrypted = signer.nip44Decrypt(event.content, event.pubkey).trim()
            if (decrypted.startsWith("nostr+walletconnect://", ignoreCase = true)) decrypted else null
        } catch (_: Exception) {
            null
        }
    }

    /** Filter to fetch the user's NWC backup (single addressable event). */
    fun nwcBackupFilter(pubkeyHex: String): Filter = Filter(
        kinds = listOf(KIND),
        authors = listOf(pubkeyHex),
        dTags = listOf(NWC_BACKUP_D_TAG),
        limit = 1
    )
}
