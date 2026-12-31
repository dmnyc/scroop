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
 * What to make of a sent token that has been spent, or null if that isn't known yet. While this
 * wallet is taking it back, the one who spent it may be us.
 */
internal fun spentTokenState(takingBack: Boolean, swapPending: Boolean): SentTokenState? = when {
    !takingBack -> SentTokenState.CLAIMED
    // The SDK forgets a swap once the money is in the wallet.
    !swapPending -> SentTokenState.TAKEN_BACK
    else -> null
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
        val needed = threshold.coerceAtLeast(1)
        val votes = HashMap<SentNote, Int>()
        var answers = 0
        var failure: IOException? = null
        for (url in guardianUrls.shuffled(random)) {
            try {
                spentAt(url, notes).forEach { votes[it] = (votes[it] ?: 0) + 1 }
                answers++
            } catch (e: IOException) {
                failure = e
            }
            // They agree, so the rest can't change anything.
            if (answers == needed && votes.values.all { it == needed }) break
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
        prefs().edit().apply { ids.forEach { remove(it); remove(takingBackKey(it)) } }.apply()
    }

    /**
     * Whether this wallet has started to take the token back. Saved before the mint is asked, so
     * that it is still known if the answer never arrives or the app is closed.
     */
    fun isTakingBack(id: String): Boolean = prefs().getBoolean(takingBackKey(id), false)

    fun setTakingBack(ids: Collection<String>, takingBack: Boolean) {
        if (ids.isEmpty()) return
        prefs().edit().apply {
            ids.forEach { if (takingBack) putBoolean(takingBackKey(it), true) else remove(takingBackKey(it)) }
        }.commit()
    }

    private fun takingBackKey(id: String) = "$id:taking-back"

    fun clear() = prefs().edit().clear().apply()
}
