package com.scroop.app.repo

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.scroop.app.repo.scruple.ScrupleTxHistory
import com.scroop.app.repo.scruple.ScrupleTxKind
import com.scroop.app.repo.scruple.SentNote
import com.scroop.app.repo.scruple.SentTokenState
import com.scroop.app.repo.scruple.SentTokenStore
import com.scroop.app.repo.scruple.SpentNoteChecker
import com.scroop.app.repo.scruple.isAlreadySpent
import com.scroop.app.repo.scruple.recoverOwnPendingReceives
import com.scroop.app.repo.scruple.spentTokenState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import money.scruple.ecash.ScrupleError
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SentTokensTest {

    private val prefs = FakeSharedPreferences()
    private val context: Context = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private fun note(n: Int, tree: Int = 0) = SentNote(tree, "%064x".format(n))

    private fun ScrupleTxHistory.sent(id: String, vararg notes: SentNote) =
        record(ScrupleTxKind.SENT, 10L, id = id, sentNotes = notes.toList())

    private fun ScrupleTxHistory.states() = entries.value.associate { it.id to it.tokenState }

    @Test
    fun `a sent token is unclaimed until one of its notes is spent`() {
        val history = ScrupleTxHistory(context)
        history.sent("a", note(1), note(2))
        history.sent("b", note(3))
        assertEquals(listOf("a"), history.settleSentTokens(setOf(note(2), note(9)), SentTokenState.CLAIMED))
        val expected = mapOf("b" to SentTokenState.UNCLAIMED, "a" to SentTokenState.CLAIMED)
        assertEquals(expected, history.states())
        assertEquals(expected, ScrupleTxHistory(context).states())
    }

    @Test
    fun `a token taken back is not later called claimed`() {
        val history = ScrupleTxHistory(context)
        history.sent("a", note(1))
        history.settleSentTokens(setOf(note(1)), SentTokenState.TAKEN_BACK)
        assertEquals(emptyList<String>(), history.settleSentTokens(setOf(note(1)), SentTokenState.CLAIMED))
        assertEquals(SentTokenState.TAKEN_BACK, history.states()["a"])
    }

    @Test
    fun `payments saved before this was tracked have no state`() {
        prefs.edit().putString(
            "tx_history_v1", """[{"id":"old","kind":"SENT","amountGrains":1,"timestampSec":5}]"""
        ).apply()
        assertEquals(mapOf("old" to null), ScrupleTxHistory(context).states())
    }

    @Test
    fun `an unclaimed token stays when the history is full`() {
        val history = ScrupleTxHistory(context)
        history.sent("unclaimed", note(1))
        history.sent("claimed", note(2))
        history.settleSentTokens(setOf(note(2)), SentTokenState.CLAIMED)
        for (i in 1..ScrupleTxHistory.MAX_ENTRIES) history.record(ScrupleTxKind.RECEIVED, 1L, id = "r$i")
        assertTrue("unclaimed" in history.states())
        assertTrue("claimed" !in history.states())
    }

    @Test
    fun `only unclaimed tokens stay when the wallet is replaced, and none when it is deleted`() {
        val history = ScrupleTxHistory(context)
        history.record(ScrupleTxKind.RECEIVED, 1L, id = "received")
        history.sent("a", note(1))
        history.clear(keepUnclaimedTokens = true)
        assertEquals(setOf("a"), ScrupleTxHistory(context).states().keys)
        history.clear()
        assertEquals(emptySet<String>(), ScrupleTxHistory(context).states().keys)
    }

    @Test
    fun `each account has its own saved tokens`() {
        val files = HashMap<String?, FakeSharedPreferences>()
        val store = SentTokenStore { files.getOrPut(it) { FakeSharedPreferences() } }
        store.reload("alice")
        assertTrue(store.save("a", "token"))
        store.reload("bob")
        assertNull(store.get("a"))
        store.reload("alice")
        assertEquals("token", store.get("a"))
        store.remove(listOf("a"))
        assertNull(store.get("a"))
    }

    /** A mint where [spent] are spent. Records the size of each request. */
    private fun mint(
        spent: Set<SentNote>,
        sizes: MutableList<Int> = mutableListOf(),
        code: Int = 200,
        answer: ((List<String>) -> String)? = null,
    ) = SpentNoteChecker {
        OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("https://mint.example.com/v1/checkstate", chain.request().url.toString())
            val request = Json.parseToJsonElement(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()).jsonObject
            val tree = request["tree_id"]!!.jsonPrimitive.int
            val asked = request["nullifiers"]!!.jsonArray.map { it.jsonPrimitive.content }
            sizes += asked.size
            val states = asked.map { if (SentNote(tree, it) in spent) "SPENT" else "UNSPENT" }
            val body = answer?.invoke(states) ?: """{"tree_id":$tree,"states":${states.map { "\"$it\"" }}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody()).build()
        }.build()
    }

    @Test
    fun `finds the spent notes across trees and hides them among others`() {
        val sizes = mutableListOf<Int>()
        val notes = (1..40).map { note(it) } + note(1, tree = 1)
        val spent = setOf(note(3), note(39), note(1, tree = 1))
        assertEquals(spent, mint(spent, sizes).spent(listOf("https://mint.example.com/"), 1, notes))
        assertEquals(listOf(32, 32, 32), sizes)
    }

    @Test
    fun `a mint that can't say is not taken as unclaimed or claimed`() {
        val url = "https://mint.example.com"
        assertThrows(IOException::class.java) { mint(emptySet(), code = 429).spent(listOf(url), 1, listOf(note(1))) }
        assertThrows(IOException::class.java) { mint(emptySet()) { "<html>" }.spent(listOf(url), 1, listOf(note(1))) }
        assertThrows(IOException::class.java) {
            mint(emptySet()) { """{"tree_id":0,"states":["SPENT"]}""" }.spent(listOf(url), 1, listOf(note(1)))
        }
    }

    /** Guardians that each say these notes are spent, or null for one that is down. Records who was asked. */
    private fun guardians(answers: Map<String, Set<SentNote>?>, asked: MutableList<String> = mutableListOf()) =
        SpentNoteChecker {
            OkHttpClient.Builder().addInterceptor { chain ->
                val host = chain.request().url.host
                asked += host
                val spent = answers.getValue(host)
                val request = Json.parseToJsonElement(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()).jsonObject
                val states = request["nullifiers"]!!.jsonArray.map {
                    if (spent != null && SentNote(0, it.jsonPrimitive.content) in spent) "\"SPENT\"" else "\"UNSPENT\""
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (spent == null) 503 else 200).message("")
                    .body("""{"tree_id":0,"states":$states}""".toResponseBody()).build()
            }.build()
        }

    private fun SpentNoteChecker.ask(hosts: Set<String>, threshold: Int, vararg notes: SentNote) =
        spent(hosts.map { "https://$it" }, threshold, notes.toList())

    @Test
    fun `one guardian can't have a token called claimed`() {
        val lying = mapOf("a" to setOf(note(1)), "b" to emptySet(), "c" to emptySet(), "d" to emptySet(), "e" to emptySet())
        // They are asked in random order.
        repeat(20) { assertEquals(emptySet<SentNote>(), guardians(lying).ask(lying.keys, 4, note(1))) }
    }

    @Test
    fun `enough guardians agree even if one is wrong or down`() {
        val spent = setOf(note(1))
        for (odd in listOf(emptySet<SentNote>(), null)) {
            val answers = mapOf("a" to odd, "b" to spent, "c" to spent, "d" to spent, "e" to spent)
            repeat(20) { assertEquals(spent, guardians(answers).ask(answers.keys, 4, note(1), note(2))) }
        }
    }

    @Test
    fun `too few answers say nothing`() {
        val spent = setOf(note(1))
        val answers = mapOf("a" to null, "b" to null, "c" to spent, "d" to spent, "e" to spent)
        assertThrows(IOException::class.java) { guardians(answers).ask(answers.keys, 4, note(1)) }
        assertThrows(IOException::class.java) { guardians(answers).ask(setOf("c"), 4, note(1)) }
        assertThrows(IOException::class.java) { guardians(answers).ask(emptySet(), 0, note(1)) }
    }

    @Test
    fun `no more guardians are asked than needed`() {
        val asked = mutableListOf<String>()
        val answers = ('a'..'e').associate { "$it" to setOf(note(1)) }
        guardians(answers, asked).ask(answers.keys, 4, note(1))
        assertEquals(4, asked.size)
    }

    @Test
    fun `non-BFT threshold does not stop early before remaining guardians can reach quorum`() {
        val answers = mapOf(
            "a" to emptySet(),
            "b" to emptySet(),
            "c" to setOf(note(1)),
            "d" to setOf(note(1)),
        )
        repeat(20) {
            assertEquals(setOf(note(1)), guardians(answers).ask(answers.keys, 2, note(1)))
        }
    }

    @Test
    fun `duplicate guardian URLs differing only by whitespace or slash are counted once`() {
        val answers = mapOf("a" to setOf(note(1)))
        assertThrows(IOException::class.java) {
            guardians(answers).spent(listOf("https://a", " https://a/ "), 2, listOf(note(1)))
        }
    }

    @Test
    fun `a spent token is only deferred while the SDK still has a pending receive`() {
        assertEquals(SentTokenState.CLAIMED, spentTokenState(swapPending = false))
        assertNull(spentTokenState(swapPending = true))
        assertTrue(isAlreadySpent(ScrupleError.ApiError(409, 4002, "nullifier already spent")))
        assertFalse(isAlreadySpent(ScrupleError.TransportError("timeout")))
        assertFalse(isAlreadySpent(ScrupleError.ApiError(503, 5001, "unavailable")))
    }

    @Test
    fun `own pending receives are resolved individually without touching third-party receives`() = runBlocking {
        val history = ScrupleTxHistory(context)
        val notesA = setOf(note(1))
        val notesB = setOf(note(2))
        history.sent("a", note(1))
        history.sent("b", note(2))
        val tokenNotes = mapOf("tokA" to notesA, "tokB" to notesB)
        val attempted = mutableListOf<String>()
        val failed = mutableListOf<String>()

        val recovered = recoverOwnPendingReceives(
            pendingTokens = listOf("tokOther", " tokA ", "tokA", "tokB", "  "),
            isOwnUnclaimedToken = { token ->
                val notes = tokenNotes[token].orEmpty()
                notes.isNotEmpty() && history.unclaimedWith(notes).isNotEmpty()
            },
            receive = { token ->
                attempted += token
                when (token) {
                    // Token A was claimed by the recipient -> 409/4002 settles only A as CLAIMED.
                    "tokA" -> {
                        val err = ScrupleError.ApiError(409, 4002, "nullifier already spent")
                        if (isAlreadySpent(err)) history.settleSentTokens(notesA, SentTokenState.CLAIMED)
                        throw err
                    }
                    // Token B succeeded (even with a changed post-rotation fee amount) -> TAKEN_BACK.
                    "tokB" -> {
                        history.record(ScrupleTxKind.RECEIVED, 98L, memo = "Taken back", id = "rx-b")
                        history.settleSentTokens(notesB, SentTokenState.TAKEN_BACK)
                    }
                }
            },
            onFailure = { token, _ -> failed += token },
        )

        assertEquals(1, recovered)
        assertEquals(listOf("tokA", "tokB"), attempted)
        assertEquals(listOf("tokA"), failed)
        assertEquals(
            mapOf("a" to SentTokenState.CLAIMED, "b" to SentTokenState.TAKEN_BACK, "rx-b" to null),
            history.states(),
        )
    }

    @Test
    fun `transient failure on one own pending receive does not abort remaining own receives`() = runBlocking {
        val attempted = mutableListOf<String>()
        val failed = mutableListOf<String>()

        val recovered = recoverOwnPendingReceives(
            pendingTokens = listOf("tok1", "tok2"),
            isOwnUnclaimedToken = { true },
            receive = { token ->
                attempted += token
                if (token == "tok1") throw ScrupleError.TransportError("timeout")
            },
            onFailure = { token, _ -> failed += token },
        )

        assertEquals(1, recovered)
        assertEquals(listOf("tok1", "tok2"), attempted)
        assertEquals(listOf("tok1"), failed)
    }

    @Test
    fun `cancellation during own pending receive recovery is propagated`() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                recoverOwnPendingReceives(
                    pendingTokens = listOf("tok1", "tok2"),
                    isOwnUnclaimedToken = { true },
                    receive = { throw CancellationException("cancelled") },
                )
            }
        }
    }
}
