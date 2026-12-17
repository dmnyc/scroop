package com.scroop.app.nostr

import android.content.ContentResolver
import android.database.CharArrayBuffer
import android.database.ContentObserver
import android.database.Cursor
import android.database.DataSetObserver
import android.net.Uri
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class RemoteSignerCursorTest {

    private fun fakeCursor(row: Map<String, String?>?): Cursor {
        val cols = row?.keys?.toList() ?: emptyList()
        val vals = row?.values?.toList() ?: emptyList()
        return object : Cursor {
            private var pos = -1
            override fun getCount(): Int = if (row == null) 0 else 1
            override fun getPosition(): Int = pos
            override fun moveToFirst(): Boolean {
                if (row == null) return false
                pos = 0
                return true
            }
            override fun getColumnIndex(columnName: String): Int = cols.indexOf(columnName)
            override fun getColumnCount(): Int = cols.size
            override fun getString(columnIndex: Int): String? {
                if (columnIndex < 0 || columnIndex >= vals.size) {
                    throw IllegalStateException("Invalid column index $columnIndex")
                }
                return vals[columnIndex]
            }
            override fun close() {}
            override fun isClosed(): Boolean = false
            override fun move(offset: Int): Boolean = false
            override fun moveToPosition(position: Int): Boolean = false
            override fun moveToLast(): Boolean = false
            override fun moveToNext(): Boolean = false
            override fun moveToPrevious(): Boolean = false
            override fun isFirst(): Boolean = pos == 0
            override fun isLast(): Boolean = pos == 0
            override fun isBeforeFirst(): Boolean = pos < 0
            override fun isAfterLast(): Boolean = false
            override fun getColumnIndexOrThrow(columnName: String): Int = getColumnIndex(columnName)
            override fun getColumnName(columnIndex: Int): String = cols[columnIndex]
            override fun getColumnNames(): Array<String> = cols.toTypedArray()
            override fun getBlob(columnIndex: Int): ByteArray = ByteArray(0)
            override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer?) {}
            override fun getShort(columnIndex: Int): Short = 0
            override fun getInt(columnIndex: Int): Int = 0
            override fun getLong(columnIndex: Int): Long = 0
            override fun getFloat(columnIndex: Int): Float = 0f
            override fun getDouble(columnIndex: Int): Double = 0.0
            override fun getType(columnIndex: Int): Int = Cursor.FIELD_TYPE_STRING
            override fun isNull(columnIndex: Int): Boolean = getString(columnIndex) == null
            @Deprecated("Deprecated in Java") override fun deactivate() {}
            @Deprecated("Deprecated in Java") override fun requery(): Boolean = false
            override fun registerContentObserver(observer: ContentObserver?) {}
            override fun unregisterContentObserver(observer: ContentObserver?) {}
            override fun registerDataSetObserver(observer: DataSetObserver?) {}
            override fun unregisterDataSetObserver(observer: DataSetObserver?) {}
            override fun setNotificationUri(cr: ContentResolver?, uri: Uri?) {}
            override fun getNotificationUri(): Uri? = null
            override fun getWantsAllOnMoveCalls(): Boolean = false
            override fun setExtras(extras: Bundle?) {}
            override fun getExtras(): Bundle = Bundle.EMPTY
            override fun respond(extras: Bundle?): Bundle = Bundle.EMPTY
        }
    }

    private val sampleUnsigned = NostrEvent(
        id = "a".repeat(64),
        pubkey = "b".repeat(64),
        created_at = 1_700_000_000L,
        kind = NipScrupleTips.KIND,
        tags = emptyList(),
        content = "",
        sig = ""
    )

    @Test
    fun `falls back to result column without throwing when signature column is absent`() {
        val cursor = fakeCursor(mapOf("result" to "c".repeat(128)))
        val signed = parseSignEventCursor(cursor, sampleUnsigned)
        assertEquals("c".repeat(128), signed?.sig)
    }

    @Test
    fun `returns null safely when neither event, signature, nor result column exists`() {
        val cursor = fakeCursor(mapOf("other" to "ignored"))
        assertNull(parseSignEventCursor(cursor, sampleUnsigned))
    }

    @Test
    fun `throws SignerRejectedException when rejected column is present`() {
        val cursor = fakeCursor(mapOf("rejected" to "true"))
        try {
            parseSignEventCursor(cursor, sampleUnsigned)
            fail("Expected SignerRejectedException")
        } catch (_: SignerRejectedException) {
            // expected
        }
    }

    @Test
    fun `parseMethodCursor returns null safely for zero-column row`() {
        val cursor = fakeCursor(emptyMap())
        assertNull(parseMethodCursor(cursor, "NIP44_ENCRYPT"))
    }
}
