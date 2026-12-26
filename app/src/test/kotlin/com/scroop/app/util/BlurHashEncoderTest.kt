package com.scroop.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** Expected values come from the original C encoder. The npm package picks a lower contrast. */
class BlurHashEncoderTest {
    private fun image(width: Int, height: Int, color: (x: Int, y: Int) -> Triple<Int, Int, Int>): IntArray =
        IntArray(width * height) { i ->
            val (r, g, b) = color(i % width, i / width)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

    @Test
    fun `landscape matches the reference encoder`() {
        val pixels = image(32, 24) { x, y -> Triple(x * 8, y * 10, x * y % 256) }
        assertEquals("LxH27h2lwtX3mAWUjwfAgFfmfTfi", BlurHashEncoder.encode(pixels, 32, 24))
    }

    @Test
    fun `portrait matches the reference encoder`() {
        val pixels = image(24, 32) { x, y -> Triple(x * 8, y * 7, x * y % 256) }
        assertEquals("TiCtOYBMsPl@aejwgEfmfTnhb0js", BlurHashEncoder.encode(pixels, 24, 32))
    }

    @Test
    fun `a single pixel encodes`() {
        assertEquals(4 + 2 * 12, BlurHashEncoder.encode(intArrayOf(-1), 1, 1).length)
    }
}
