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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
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
        assertEquals(spent, mint(spent, sizes).spent("https://mint.example.com/", notes))
        assertEquals(listOf(32, 32, 32), sizes)
    }

    @Test
    fun `a mint that can't say is not taken as unclaimed or claimed`() {
        val url = "https://mint.example.com"
        assertThrows(IOException::class.java) { mint(emptySet(), code = 429).spent(url, listOf(note(1))) }
        assertThrows(IOException::class.java) { mint(emptySet()) { "<html>" }.spent(url, listOf(note(1))) }
        assertThrows(IOException::class.java) {
            mint(emptySet()) { """{"tree_id":0,"states":["SPENT"]}""" }.spent(url, listOf(note(1)))
        }
    }
}
