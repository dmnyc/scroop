package com.scroop.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class MediaProbeTest {
    @Test
    fun `sideways EXIF orientations swap the sides`() {
        // 5 to 8 are the ones stored on their side, 0 is undefined.
        assertEquals(listOf(5, 6, 7, 8), (0..8).filter { exifTurn(it).swapsSides })
        assertEquals(listOf(2, 4, 5, 7), (0..8).filter { exifTurn(it).mirrored })
        assertEquals(ExifTurn(90), exifTurn(6))
        assertEquals(ExifTurn(), exifTurn(1))
    }

    @Test
    fun `a copy stops before going over the limit`() {
        val bytes = ByteArray(200_000) { it.toByte() }
        val whole = ByteArrayOutputStream()
        assertTrue(copyUpTo(ByteArrayInputStream(bytes), whole, bytes.size))
        assertTrue(bytes.contentEquals(whole.toByteArray()))

        val cut = ByteArrayOutputStream()
        assertFalse(copyUpTo(ByteArrayInputStream(bytes), cut, bytes.size - 1))
        assertTrue(cut.size() < bytes.size)
    }
}
