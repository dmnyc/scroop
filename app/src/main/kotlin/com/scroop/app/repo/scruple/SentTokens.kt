package com.scroop.app.repo.scruple

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.scroop.app.relay.HttpClientFactory
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.WalletNote
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** What became of a token or tip this wallet sent. */
enum class SentTokenState { UNCLAIMED, CLAIMED, TAKEN_BACK }

/**
 * Identifies one note of a sent token at its mint, to ask whether it has been spent. It can't be
 * used to spend the note.
 */
@Serializable
data class SentNote(val treeId: Int, val nullifier: String)

/** The notes in this token, or none if any of them can't be looked up. */
internal fun TokenInfo.sentNotes(): List<SentNote> =
    notes.map { SentNote(it.treeId, it.nullifierHex.trim().lowercase()) }
        .takeIf { all -> all.all { isNullifier(it.nullifier) } }
        .orEmpty()

private fun isNullifier(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

/**
 * What to make of a sent token that has been spent, or null if this wallet still has a pending
 * receive for it and has to ask the mint (or wait for recovery) to find out who spent it.
 *
 * Never infers [SentTokenState.TAKEN_BACK]: the SDK drops `pendingReceives` both when our swap
 * landed and when conflict reconciliation confirms someone else claimed the token.
 */
internal fun spentTokenState(swapPending: Boolean): SentTokenState? =
    if (swapPending) null else SentTokenState.CLAIMED

/** A pending receive of one of our own sent tokens that disappeared during `recoverPending()`. */
internal data class ResolvedOwnReceive(
    val federationId: String,
    val sentNotes: Set<SentNote>,
    val expectedOutAmountGrains: Long,
)

/** How a resolved pending receive of one of our own sent tokens should be settled. */
internal data class ReconciledOwnReceive(
    val sentNotes: Set<SentNote>,
    val state: SentTokenState,
    val receivedAmountGrains: Long = 0L,
    val federationId: String? = null,
)

/**
 * Reconcile resolved pending receives of our own sent tokens against the notes actually recovered
 * by `wallet.recoverPending()`. If a matching note was credited, settle as [SentTokenState.TAKEN_BACK];
 * otherwise someone else claimed the token, so settle as [SentTokenState.CLAIMED].
 */
internal fun reconcileRecoveredOwnReceives(
    resolvedOwnReceives: List<ResolvedOwnReceive>,
    recoveredNotes: List<WalletNote>,
): List<ReconciledOwnReceive> {
    val remainingNotes = recoveredNotes.toMutableList()
    return resolvedOwnReceives.map { pending ->
        val matchIndex = remainingNotes.indexOfFirst { note ->
            note.federationId.equals(pending.federationId, ignoreCase = true) &&
                (pending.expectedOutAmountGrains <= 0L || note.amount.value == pending.expectedOutAmountGrains)
        }
        if (matchIndex >= 0) {
            val note = remainingNotes.removeAt(matchIndex)
            ReconciledOwnReceive(
                sentNotes = pending.sentNotes,
                state = SentTokenState.TAKEN_BACK,
                receivedAmountGrains = note.amount.value,
                federationId = note.federationId,
            )
        } else {
            ReconciledOwnReceive(
                sentNotes = pending.sentNotes,
                state = SentTokenState.CLAIMED,
            )
        }
    }
}

/** Asks a mint's guardians which notes have been spent. */
internal class SpentNoteChecker(
    private val client: () -> OkHttpClient = {
        // A redirect could lead to an answer from someone else. A connection that is reused would
        // tie one check to the next.
        HttpClientFactory.getGeneralClient().newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    },
) {
    /**
     * The ones of [notes] that at least [threshold] guardians say are spent, since a single one can
     * be wrong. Asks no more guardians than it needs to. Blocks, and throws [IOException] if fewer
     * than [threshold] of them answer.
     */
    fun spent(guardianUrls: List<String>, threshold: Int, notes: Collection<SentNote>): Set<SentNote> {
        val uniqueUrls = guardianUrls.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()
        val needed = threshold.coerceAtLeast(1)
        val votes = HashMap<SentNote, Int>()
        var answers = 0
        var failure: IOException? = null
        for (url in uniqueUrls.shuffled(random)) {
            try {
                spentAt(url, notes).forEach { votes[it] = (votes[it] ?: 0) + 1 }
                answers++
            } catch (e: IOException) {
                failure = e
            }
            // They agree, and the remaining guardians aren't enough to reach the threshold for any other note.
            if (answers == needed && votes.values.all { it == needed } && uniqueUrls.size - answers < needed) break
        }
        if (answers < needed) throw IOException("Only $answers of the $needed guardians needed answered", failure)
        return votes.filterValues { it >= needed }.keys
    }

    private fun spentAt(mintUrl: String, notes: Collection<SentNote>): Set<SentNote> =
        notes.groupBy { it.treeId }.flatMapTo(HashSet()) { (treeId, inTree) ->
            inTree.distinct().chunked(BATCH_SIZE).flatMap { spentInTree(mintUrl, treeId, it) }
        }

    private fun spentInTree(mintUrl: String, treeId: Int, notes: List<SentNote>): List<SentNote> {
        // Made-up ones are mixed in, as the Scruple SDK does, so the mint can't tell which are ours.
        val asked = (notes.map { it.nullifier } + List(BATCH_SIZE - notes.size) { randomNullifier() }).shuffled(random)
        val body = json.encodeToString(CheckRequest(treeId, asked)).toRequestBody(JSON_TYPE)
        val request = Request.Builder().url("${mintUrl.trimEnd('/')}/v1/checkstate").post(body).build()
        val answer = client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Mint answered ${response.code}")
            try {
                json.decodeFromString<CheckResponse>(response.peekBody(MAX_ANSWER_BYTES).string())
            } catch (e: IllegalArgumentException) {
                throw IOException("Mint's answer can't be read", e)
            }
        }
        if (answer.treeId != treeId || answer.states.size != asked.size) throw IOException("Mint's answer doesn't match")
        val spent = asked.filterIndexedTo(HashSet()) { i, _ -> answer.states[i] == "SPENT" }
        return notes.filter { it.nullifier in spent }
    }

    private fun randomNullifier(): String =
        ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    @Serializable
    private data class CheckRequest(@SerialName("tree_id") val treeId: Int, val nullifiers: List<String>)

    @Serializable
    private data class CheckResponse(@SerialName("tree_id") val treeId: Int, val states: List<String>)

    private companion object {
        const val BATCH_SIZE = 32
        const val MAX_ANSWER_BYTES = 64L * 1024
        val JSON_TYPE = "application/json".toMediaType()
        val json = Json { ignoreUnknownKeys = true }
        val random = SecureRandom()
    }
}

/**
 * Sent tokens nobody has claimed yet, by [ScrupleTx.id], so they can be copied again or taken back.
 * Encrypted, because anyone who has a token can spend it.
 */
internal class SentTokenStore(private val open: (pubkeyHex: String?) -> SharedPreferences) {
    constructor(context: Context) : this({ pubkeyHex ->
        EncryptedSharedPreferences.create(
            context,
            "wisp_scruple_sent_tokens_${pubkeyHex.orEmpty()}",
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    })

    private var pubkeyHex: String? = null
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun reload(pubkeyHex: String?) {
        this.pubkeyHex = pubkeyHex
        prefs = null
    }

    @Synchronized
    private fun prefs() = prefs ?: open(pubkeyHex).also { prefs = it }

    /** Returns whether the token was saved. */
    fun save(id: String, token: String): Boolean = prefs().edit().putString(id, token).commit()

    fun get(id: String): String? = prefs().getString(id, null)

    fun remove(ids: Collection<String>) {
        if (ids.isEmpty()) return
        prefs().edit().apply { ids.forEach { remove(it) } }.apply()
    }

    fun clear() = prefs().edit().clear().apply()
}
