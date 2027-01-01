package com.scroop.app.repo

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.scroop.app.repo.scruple.ScrupleTxHistory
import com.scroop.app.repo.scruple.ScrupleTxKind
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrupleTxHistoryOrderTest {

    private val prefs = FakeSharedPreferences()
    private val context: Context = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private fun ScrupleTxHistory.tip(id: String, sentAt: Long) =
        record(ScrupleTxKind.TIP_RECEIVED, 10L, id = id, timestampSec = sentAt)

    private fun ScrupleTxHistory.ids() = entries.value.map { it.id }

    @Test
    fun `tips claimed out of order are listed by when they were sent`() {
        val history = ScrupleTxHistory(context)
        history.tip("b", 200)
        history.tip("d", 400)
        history.tip("a", 100)
        history.tip("c", 300)
        assertEquals(listOf("d", "c", "b", "a"), history.ids())
        assertEquals(listOf("d", "c", "b", "a"), ScrupleTxHistory(context).ids())
    }

    @Test
    fun `an old tip claimed now goes below newer payments`() {
        val history = ScrupleTxHistory(context)
        history.record(ScrupleTxKind.SENT, 5L, id = "sent", timestampSec = 500)
        history.tip("old", 100)
        assertEquals(listOf("sent", "old"), history.ids())
    }

    @Test
    fun `entries with the same time keep the latest recorded first`() {
        val history = ScrupleTxHistory(context)
        history.tip("first", 100)
        history.tip("second", 100)
        assertEquals(listOf("second", "first"), history.ids())
    }

    @Test
    fun `notes without a date stay at the end`() {
        val history = ScrupleTxHistory(context)
        history.record(ScrupleTxKind.RESTORED, 5L, id = "note", timestampSec = 0)
        history.tip("tip", 100)
        assertEquals(listOf("tip", "note"), history.ids())
    }

    @Test
    fun `a history saved out of order is put right when it is opened`() {
        val saved = listOf("a" to 100L, "c" to 300L, "b" to 200L).joinToString(",", "[", "]") { (id, sec) ->
            """{"id":"$id","kind":"TIP_RECEIVED","amountGrains":1,"timestampSec":$sec}"""
        }
        prefs.edit().putString("tx_history_v1", saved).apply()
        assertEquals(listOf("c", "b", "a"), ScrupleTxHistory(context).ids())
    }

    @Test
    fun `a full history drops its oldest entry`() {
        val history = ScrupleTxHistory(context)
        for (i in 1..ScrupleTxHistory.MAX_ENTRIES) history.tip("t$i", 1_000L + i)
        history.tip("newer", 5_000)
        history.tip("oldest", 1)
        assertEquals(ScrupleTxHistory.MAX_ENTRIES, history.entries.value.size)
        assertEquals("newer", history.ids().first())
        assertEquals("t2", history.ids().last())
    }
}
