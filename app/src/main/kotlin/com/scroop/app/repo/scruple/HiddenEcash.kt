package com.scroop.app.repo.scruple

/**
 * Hides Scruple eCash inside an emoji, and finds it again.
 *
 * Text can be hidden after any character as a run of variation selectors, which draw nothing. Each
 * one stands for a byte: U+FE00 to U+FE0F for 0 to 15, and U+E0100 to U+E01EF for 16 to 255.
 */
object HiddenEcash {

    /** [text] without the hidden tokens, and the [tokens] in the order they appear, without repeats. */
    data class Revealed(val text: String, val tokens: List<String>)

    /** A token is ASCII letters, digits, `-` and `_`, so its characters are all in the second range. */
    private const val HIGH_SURROGATE = '\uDB40'
    private const val EMOJI_STYLE = '\uFE0F'

    private val tokenRegex = Regex("""(?<![A-Za-z0-9_-])scashA[A-Za-z0-9_-]{20,}""")

    /** [emoji] with [token] hidden after it. It looks like the emoji alone. */
    fun hide(token: String, emoji: String): String = buildString {
        append(emoji)
        for (byte in token.toByteArray()) {
            val value = byte.toInt() and 0xFF
            appendCodePoint(if (value < 16) 0xFE00 + value else 0xE0100 + value - 16)
        }
    }

    /** Null when nothing is hidden in [text], which is nearly always. */
    fun reveal(text: String): Revealed? {
        if (text.indexOf(HIGH_SURROGATE) < 0) return null
        val visible = StringBuilder(text.length)
        val tokens = LinkedHashSet<String>()
        var i = 0
        while (i < text.length) {
            val start = i
            val hidden = StringBuilder()
            while (i < text.length) {
                val codePoint = text.codePointAt(i)
                val byte = byteOf(codePoint) ?: break
                hidden.append(byte.toChar())
                i += Character.charCount(codePoint)
            }
            if (i == start) {
                visible.append(text[i++])
                continue
            }
            val found = tokenRegex.findAll(hidden).map { it.value }.toList()
            if (found.isEmpty()) {
                visible.append(text, start, i)
            } else {
                tokens += found
                // Emoji such as a heart need this one to be drawn in color.
                if (text[start] == EMOJI_STYLE) visible.append(EMOJI_STYLE)
            }
        }
        return if (tokens.isEmpty()) null else Revealed(visible.toString(), tokens.toList())
    }

    private fun byteOf(codePoint: Int): Int? = when (codePoint) {
        in 0xFE00..0xFE0F -> codePoint - 0xFE00
        in 0xE0100..0xE01EF -> codePoint - 0xE0100 + 16
        else -> null
    }
}
