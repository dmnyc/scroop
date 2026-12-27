package com.scroop.app.repo

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.scroop.app.nostr.hexToByteArray
import com.scroop.app.repo.scruple.SeedQr
import com.scroop.app.repo.scruple.SeedQrResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeedQrTest {

    // Test vector 1 from the SeedQR specification.
    private val phrase = "attack pizza motion avocado network gather crop fresh patrol unusual wild holiday " +
        "candy pony ranch winter theme error hybrid van cereal salon goddess expire"
    private val digits =
        "011513251154012711900771041507421289190620080870026613431420201617920614089619290300152408010643"
    private val entropy = "0e74b64107f94cc0ccfae6a13dcbec3662154fec67e0e00999c07892597d190a".hexToByteArray()

    private fun assertInvalid(text: String?, bytes: ByteArray? = text?.toByteArray(), contains: String) {
        val result = SeedQr.decode(text, bytes)
        assertTrue("$result", result is SeedQrResult.Invalid && contains in result.message)
    }

    @Test
    fun `encodes the specification vector`() {
        assertEquals(digits, SeedQr.encode(phrase))
        assertEquals(digits, SeedQr.encode("  ${phrase.uppercase().replace(" ", "\n")} "))
    }

    @Test
    fun `decodes every supported format to the same phrase`() {
        val expected = SeedQrResult.Valid(phrase)
        assertEquals(expected, SeedQr.decode(digits, digits.toByteArray()))
        assertEquals(expected, SeedQr.decode(phrase, phrase.toByteArray()))
        assertEquals(expected, SeedQr.decode(null, entropy))
        assertEquals(expected, SeedQr.decode(String(entropy), entropy))
    }

    @Test
    fun `keeps leading zeros and the all-zero phrase`() {
        val zeros = List(23) { "abandon" }.joinToString(" ") + " art"
        val encoded = SeedQr.encode(zeros)!!
        assertEquals(96, encoded.length)
        assertEquals(SeedQrResult.Valid(zeros), SeedQr.decode(encoded, null))
        assertEquals(SeedQrResult.Valid(zeros), SeedQr.decode(null, ByteArray(32)))
    }

    @Test
    fun `does not mistake 32-character text for a compact seed`() {
        for (text in listOf(
            "abcdefghijklmnopqrstuvwxyz123456",
            "https://example.com/abcdefghijk\n",
            "https://example.com/café/123456",
            "scruple\twallet\r\nnotes 🎲 12345",
            "日本語のテキスト二十"  + "ab"
        )) {
            assertEquals(text, 32, text.toByteArray().size)
            assertInvalid(text, contains = "isn't a recovery phrase")
        }
        val latin1 = "https://example.com/café/1234567"
        assertInvalid(latin1, latin1.toByteArray(Charsets.ISO_8859_1).also { assertEquals(32, it.size) }, "isn't a recovery phrase")
    }

    @Test
    fun `random entropy is never taken for text`() {
        val random = java.util.Random(1)
        repeat(20_000) {
            val bytes = ByteArray(32).also(random::nextBytes)
            assertTrue(SeedQr.decode(null, bytes) is SeedQrResult.Valid)
        }
    }

    @Test
    fun `says how many words a short compact seed has`() {
        assertInvalid(null, entropy.copyOf(16), contains = "has 12")
    }

    @Test
    fun `rejects bad checksums, lengths, and unrelated codes`() {
        val swapped = "pizza attack " + phrase.split(" ").drop(2).joinToString(" ")
        assertInvalid(swapped, contains = "checksum")
        assertNull(SeedQr.encode(swapped))
        assertInvalid(digits.dropLast(4) + "0000", contains = "checksum")
        assertInvalid(digits.take(48), contains = "has 12")
        assertInvalid("9999".repeat(24), contains = "isn't a recovery phrase")
        assertInvalid("12345", contains = "isn't a recovery phrase")
        assertInvalid("https://example.com", contains = "isn't a recovery phrase")
        assertInvalid(null, contains = "isn't a recovery phrase")
    }

    @Test
    fun `seed digits fit the standard 29x29 grid`() {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 0)
        val matrix = QRCodeWriter().encode(digits, BarcodeFormat.QR_CODE, 0, 0, hints)
        assertEquals(29, matrix.width)
    }
}
