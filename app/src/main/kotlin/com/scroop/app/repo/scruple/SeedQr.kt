package com.scroop.app.repo.scruple

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

/** Outcome of interpreting a scanned QR code as a Scruple recovery phrase. */
internal sealed class SeedQrResult {
    /** Canonical 24-word phrase with a verified BIP-39 checksum. */
    data class Valid(val phrase: String) : SeedQrResult()
    data class Invalid(val message: String) : SeedQrResult()
}

/**
 * QR encodings for 24-word BIP-39 recovery phrases.
 *
 * - Plain text: the space-separated words.
 * - SeedQR: each word's zero-padded 4-digit wordlist index, concatenated (96 digits).
 * - CompactSeedQR (import only): the raw 32 bytes of entropy.
 *
 * SeedQR format: https://github.com/SeedSigner/seedsigner/blob/dev/docs/seed_qr/README.md
 */
internal object SeedQr {
    private const val WORD_COUNT = 24
    private const val DIGITS_PER_WORD = 4
    private const val BITS_PER_WORD = 11
    private const val ENTROPY_BYTES = 32

    /** A CompactSeedQR of 12 words. */
    private const val SHORT_ENTROPY_BYTES = 16

    private val words: List<String> by lazy {
        val stream = checkNotNull(SeedQr::class.java.getResourceAsStream("/bip39/english.txt")) {
            "BIP-39 wordlist missing"
        }
        stream.bufferedReader().useLines { lines -> lines.filter { it.isNotBlank() }.toList() }
            .also { check(it.size == 2048) { "BIP-39 wordlist is incomplete" } }
    }

    private val indexByWord: Map<String, Int> by lazy {
        words.withIndex().associate { (index, word) -> word to index }
    }

    /** Encode [mnemonic] as SeedQR digits, or null if it isn't a valid 24-word phrase. */
    fun encode(mnemonic: String): String? {
        val indices = wordIndices(normalizeMnemonicWords(mnemonic)) ?: return null
        if (indices.size != WORD_COUNT || !hasValidChecksum(indices)) return null
        return indices.joinToString("") { it.toString().padStart(DIGITS_PER_WORD, '0') }
    }

    /**
     * Interpret a scanned QR code. [text] is the decoded string and [bytes] the raw payload,
     * which is the only usable form for CompactSeedQR.
     */
    fun decode(text: String?, bytes: ByteArray?): SeedQrResult {
        // Any 32 bytes form a valid CompactSeedQR, so ordinary 32-byte text has to be
        // ruled out first or it would silently turn into somebody's empty wallet.
        if (bytes != null && !bytes.isText()) {
            when (bytes.size) {
                ENTROPY_BYTES -> return SeedQrResult.Valid(phraseOf(indicesFromEntropy(bytes)))
                SHORT_ENTROPY_BYTES -> return SeedQrResult.Invalid(wrongLength(12))
            }
        }

        val trimmed = text?.trim().orEmpty()
        val indices = when {
            trimmed.isEmpty() -> null
            trimmed.all { it in '0'..'9' } -> digitIndices(trimmed)
            else -> wordIndices(normalizeMnemonicWords(trimmed))
        } ?: return SeedQrResult.Invalid("This QR code isn't a recovery phrase or SeedQR.")

        if (indices.size != WORD_COUNT) {
            return SeedQrResult.Invalid(wrongLength(indices.size))
        }
        if (!hasValidChecksum(indices)) {
            return SeedQrResult.Invalid("This recovery phrase has an invalid checksum.")
        }
        return SeedQrResult.Valid(phraseOf(indices))
    }

    private fun digitIndices(digits: String): List<Int>? {
        if (digits.length % DIGITS_PER_WORD != 0) return null
        return digits.chunked(DIGITS_PER_WORD)
            .map { it.toInt() }
            .takeIf { indices -> indices.all { it < words.size } }
    }

    private fun wordIndices(phrase: List<String>): List<Int>? {
        if (phrase.isEmpty()) return null
        return phrase.map { indexByWord[it] ?: return null }
    }

    private fun phraseOf(indices: List<Int>): String = indices.joinToString(" ") { words[it] }

    private fun wrongLength(words: Int) = "Scruple wallets use 24 words. This QR code has $words."

    /**
     * Whether these bytes read as text rather than entropy. QR text is UTF-8, or Latin-1 in older
     * encoders. Nearly any bytes are Latin-1, so that also has to be mostly plain ASCII, which
     * random entropy has less than one chance in a million of being.
     */
    private fun ByteArray.isText(): Boolean {
        val utf8 = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(this)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
        if (utf8 != null) return utf8.isReadable()
        return count { it in 0x20..0x7e } * 4 >= size * 3 && String(this, Charsets.ISO_8859_1).isReadable()
    }

    private fun String.isReadable(): Boolean = all { !it.isISOControl() || it == '\t' || it == '\n' || it == '\r' }

    private fun checksum(entropy: ByteArray): Byte =
        MessageDigest.getInstance("SHA-256").digest(entropy)[0]

    /** 24 words carry 256 bits of entropy followed by an 8-bit checksum. */
    private fun hasValidChecksum(indices: List<Int>): Boolean {
        val packed = ByteArray(ENTROPY_BYTES + 1)
        for (bit in 0 until indices.size * BITS_PER_WORD) {
            val set = (indices[bit / BITS_PER_WORD] shr (BITS_PER_WORD - 1 - bit % BITS_PER_WORD)) and 1
            packed[bit / 8] = (packed[bit / 8].toInt() or (set shl (7 - bit % 8))).toByte()
        }
        val entropy = packed.copyOf(ENTROPY_BYTES)
        return try {
            packed[ENTROPY_BYTES] == checksum(entropy)
        } finally {
            entropy.fill(0)
            packed.fill(0)
        }
    }

    private fun indicesFromEntropy(entropy: ByteArray): List<Int> {
        val packed = entropy + checksum(entropy)
        return try {
            List(WORD_COUNT) { word ->
                (0 until BITS_PER_WORD).fold(0) { acc, i ->
                    val bit = word * BITS_PER_WORD + i
                    (acc shl 1) or ((packed[bit / 8].toInt() shr (7 - bit % 8)) and 1)
                }
            }
        } finally {
            packed.fill(0)
        }
    }
}
