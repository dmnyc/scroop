package com.scroop.app.ui.component

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

// Mentions are now stored in the compose text as plain `@Name`, tracked out-of-band by
// ComposeViewModel and spliced to nostr:nprofile URIs at publish time. The OutputTransformation
// only still abbreviates pasted note/nevent quote URIs, where identity cursor mapping isn't a
// concern (atomic paste, no interleaved typing).
private val NOSTR_URI_REGEX = Regex("nostr:(note1[a-z0-9]{58}|nevent1[a-z0-9]+)")
private val SHORTCODE_REGEX = Regex(":([a-zA-Z0-9_-]+):")

/** Blank but not whitespace, so a run of it neither collapses nor breaks across lines. */
internal const val EMOJI_BLANK = "\u2800"

/** Zero-width. A variation selector joins the character before it, so padding never wraps or shows. */
private const val PADDING = '\uFE00'

/** Only what is left of a custom emoji's display looks like this. Real text has at most one selector, after a character. */
private val EMOJI_DISPLAY_REGEX = Regex("(?:^|$EMOJI_BLANK+)$PADDING+|$PADDING{2,}")

/** Text a composer shows in place of the raw text in [start, end). */
internal data class DisplayReplacement(
    val start: Int,
    val end: Int,
    /** The part of [display] that takes up space. */
    val visible: String,
    val shortcode: String? = null
) {
    /**
     * Always as long as the raw text. Keyboards are given the displayed text, but Compose applies
     * their edits at the same offsets in the raw text, so the two have to line up.
     */
    val display: String = visible.padEnd(end - start, PADDING)
}

/**
 * The pasted quotes and custom emojis in [text], in order, with what a composer shows for each.
 * An emoji becomes a gap of about [emojiBlanks] blanks, for [InlineEmojiOverlay] to draw over.
 */
internal fun displayReplacements(
    text: String,
    emojiShortcodes: Set<String>,
    emojiBlanks: Int
): List<DisplayReplacement> {
    val replacements = mutableListOf<DisplayReplacement>()

    for (match in NOSTR_URI_REGEX.findAll(text)) {
        val bech32 = match.groupValues[1]
        val visible = "🔗${bech32.take(if (bech32.startsWith("note1")) 12 else 14)}..."
        val length = match.value.length
        if (visible.length > length) continue
        replacements.add(DisplayReplacement(match.range.first, match.range.last + 1, visible))
    }

    if (emojiShortcodes.isNotEmpty()) {
        for (match in SHORTCODE_REGEX.findAll(text)) {
            val shortcode = match.groupValues[1]
            if (shortcode !in emojiShortcodes) continue
            // Check this range doesn't overlap with a quote URI replacement
            val start = match.range.first
            val end = match.range.last + 1
            if (replacements.any { it.start < end && it.end > start }) continue
            // Padding of one would make a keyboard that filters padding out look the same as one
            // that rewrote the word without its last character, so use a blank there instead.
            val count = if (end - start == emojiBlanks + 1) emojiBlanks + 1 else emojiBlanks.coerceAtMost(end - start)
            replacements.add(DisplayReplacement(start, end, EMOJI_BLANK.repeat(count), shortcode))
        }
    }

    return replacements.sortedBy { it.start }
}

/** [raw] as the composer shows it. */
private fun displayText(raw: String, replacements: List<DisplayReplacement>): String =
    StringBuilder(raw).apply {
        for (r in replacements) replace(r.start, r.end, r.display)
    }.toString()

/** Where a keyboard handed back [replacement]'s display, as text[at, end). */
private class DisplayMatch(val replacement: DisplayReplacement, val at: Int, val end: Int) {
    /** False if part of it is gone. Losing just the padding means the keyboard filtered it out. */
    val intact = end - at == replacement.display.length || end - at == replacement.visible.length
}

/** The display of [replacement], or as much of its start as there is, at [at]. */
private fun matchDisplay(replacement: DisplayReplacement, text: String, at: Int, previousEnd: Int): DisplayMatch? {
    val display = replacement.display
    var length = 0
    while (length < display.length && at + length < text.length && text[at + length] == display[length]) length++
    if (length < if (replacement.shortcode == null) 2 else 1) return null // "🔗" is two chars
    // Emojis differ only in how much padding they have, so a match has to cover a whole run of it.
    if (text.getOrNull(at + length) == PADDING) return null
    if (replacement.shortcode != null && at > previousEnd && text[at - 1] == EMOJI_BLANK[0]) return null
    return DisplayMatch(replacement, at, at + length)
}

/**
 * Pairs [touched] with their displays in [text], both in order, leaving out those that are gone.
 * Whole displays count the most. Ones that look the same are told apart by the text around them.
 */
private fun matchDisplays(shown: String, touched: List<DisplayReplacement>, text: String): List<DisplayMatch> {
    class Best(val score: Int, val matches: List<DisplayMatch>)
    val known = HashMap<Pair<Int, Int>, Best>()

    fun score(match: DisplayMatch): Int {
        val r = match.replacement
        val length = match.end - match.at
        val whole = when {
            length == r.display.length -> 1_000
            match.intact -> 900
            else -> 10
        }
        val sameBefore = shown.getOrNull(r.start - 1) == text.getOrNull(match.at - 1)
        val sameAfter = shown.getOrNull(r.end) == text.getOrNull(match.end)
        return whole + (if (sameBefore) 1 else 0) + (if (sameAfter) 1 else 0)
    }

    // Best pairing of touched[index..] with text[from..].
    fun best(index: Int, from: Int): Best {
        if (index == touched.size) return Best(0, emptyList())
        return known.getOrPut(index to from) {
            var best: Best? = null
            for (at in from until text.length) {
                if (text[at] != touched[index].display[0]) continue
                val match = matchDisplay(touched[index], text, at, from) ?: continue
                val rest = best(index + 1, match.end)
                val total = score(match) + rest.score
                if (total > (best?.score ?: 0)) best = Best(total, listOf(match) + rest.matches)
            }
            val without = best(index + 1, from)
            best?.takeIf { it.score >= without.score } ?: without
        }
    }
    return best(0, 0).matches
}

/** Replace [start, end) of the edited text's original with [text]. */
internal data class RestoredEdit(val start: Int, val end: Int, val text: String)

/**
 * Corrects an edit that replaced [start, end) of the raw text with [inserted], when that range
 * touches any of [replacements]. Keyboards such as Samsung's rewrite whole words, handing back the
 * displayed text, which would overwrite the raw text for good. This puts the raw text back, and
 * drops an emoji or quote entirely if the edit removed part of it, since it looks like one unit.
 * Null if the edit needs no correction.
 */
internal fun restoreRawText(
    raw: String,
    replacements: List<DisplayReplacement>,
    start: Int,
    end: Int,
    inserted: String
): RestoredEdit? {
    val touched = replacements.filter { it.start < end && it.end > start }
    val shown = displayText(raw, replacements)
    if (touched.isEmpty()) {
        if (start != end || replacements.none { it.display in inserted }) return null
        // Correcting an edit ends the keyboard's composition, so its next one can arrive as an
        // insertion that repeats the word before the cursor rather than replacing it.
        val wordStart = (start - 1 downTo 0)
            .takeWhile { !shown[it].isWhitespace() }
            .firstOrNull { repeatsWord(shown.substring(it, start), inserted) }
        if (wordStart != null) return restoreRawText(raw, replacements, wordStart, end, inserted)
        return RestoredEdit(start, end, inserted.replace(EMOJI_DISPLAY_REGEX, ""))
    }

    val text = StringBuilder()
    var pos = 0
    fun appendTyped(until: Int) {
        // A display that belongs to none of them would leave invisible characters in the post.
        text.append(inserted.substring(pos, until).replace(EMOJI_DISPLAY_REGEX, ""))
    }
    for (match in matchDisplays(shown, touched, inserted)) {
        appendTyped(match.at)
        if (match.intact) text.append(raw, match.replacement.start, match.replacement.end)
        pos = match.end
    }
    appendTyped(inserted.length)
    return RestoredEdit(minOf(start, touched.first().start), maxOf(end, touched.last().end), text.toString())
}

/** Whether [inserted] is [word] again, with more typed after it or some of its end gone. */
private fun repeatsWord(word: String, inserted: String): Boolean = when {
    inserted.startsWith(word) -> inserted.getOrNull(word.length) != PADDING
    word.startsWith(inserted) -> word[inserted.length] != PADDING
    else -> false
}

/** Shows quotes and custom emojis as [displayReplacements] describes. Pair with [rawTextInputTransformation]. */
class MentionOutputTransformation(
    private val resolvedEmojis: Map<String, String>,
    private val emojiBlanks: Int
) : OutputTransformation {

    override fun TextFieldBuffer.transformOutput() {
        val replacements = displayReplacements(asCharSequence().toString(), resolvedEmojis.keys, emojiBlanks)
        // Apply in reverse order to preserve indices
        for (r in replacements.asReversed()) {
            replace(r.start, r.end, r.display)
        }
    }
}

/** Keeps keyboard edits from writing [MentionOutputTransformation]'s display text into the raw text. */
@OptIn(ExperimentalFoundationApi::class)
fun rawTextInputTransformation(resolvedEmojis: Map<String, String>, emojiBlanks: Int) = InputTransformation {
    if (changes.changeCount == 0) return@InputTransformation
    val raw = originalText.toString()
    val replacements = displayReplacements(raw, resolvedEmojis.keys, emojiBlanks)
    if (replacements.isEmpty()) return@InputTransformation

    // Several changes are corrected as one, since correcting each would move the others. Text they
    // left alone in between is taken as displayed, like the rest of what the keyboard wrote.
    val shown = displayText(raw, replacements)
    val last = changes.changeCount - 1
    val before = TextRange(changes.getOriginalRange(0).min, changes.getOriginalRange(last).max)
    val now = TextRange(changes.getRange(0).min, changes.getRange(last).max)
    val inserted = buildString {
        for (i in 0..last) {
            if (i > 0) append(shown, changes.getOriginalRange(i - 1).max, changes.getOriginalRange(i).min)
            append(asCharSequence(), changes.getRange(i).min, changes.getRange(i).max)
        }
    }
    val fix = restoreRawText(raw, replacements, before.min, before.max, inserted) ?: return@InputTransformation
    val from = now.min - (before.min - fix.start)
    val to = now.max + (fix.end - before.max)
    val cursorAtEnd = !hasSelection && selection.min in now.max..to
    replace(from, to, fix.text)
    if (cursorAtEnd) placeCursorBeforeCharAt(from + fix.text.length)
}

/**
 * VisualTransformation for OutlinedTextField that replaces `:shortcode:` with `⬡shortcode`.
 */
class EmojiVisualTransformation(
    private val resolvedEmojis: Map<String, String>
) : VisualTransformation {

    override fun filter(text: AnnotatedString): TransformedText {
        if (resolvedEmojis.isEmpty()) return TransformedText(text, OffsetMapping.Identity)

        val original = text.text
        val matches = SHORTCODE_REGEX.findAll(original)
            .filter { resolvedEmojis.containsKey(it.groupValues[1]) }
            .toList()
        if (matches.isEmpty()) return TransformedText(text, OffsetMapping.Identity)

        val sb = StringBuilder()
        // Maps: original index -> transformed index offset
        // Each replacement changes `:shortcode:` (len = shortcode.length + 2) to `⬡shortcode` (len = shortcode.length + 1)
        // So each replacement removes 1 character
        var lastEnd = 0
        data class Range(val origStart: Int, val origEnd: Int, val transStart: Int, val transEnd: Int)
        val ranges = mutableListOf<Range>()

        for (match in matches) {
            val shortcode = match.groupValues[1]
            sb.append(original, lastEnd, match.range.first)
            val transStart = sb.length
            val display = "⬡$shortcode"
            sb.append(display)
            ranges.add(Range(match.range.first, match.range.last + 1, transStart, sb.length))
            lastEnd = match.range.last + 1
        }
        sb.append(original, lastEnd, original.length)

        val offsetMapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                var delta = 0
                for (r in ranges) {
                    if (offset <= r.origStart) break
                    if (offset >= r.origEnd) {
                        delta += (r.transEnd - r.transStart) - (r.origEnd - r.origStart)
                    } else {
                        // Inside a replacement — clamp to start of replacement
                        return r.transStart + (offset - r.origStart).coerceAtMost(r.transEnd - r.transStart)
                    }
                }
                return offset + delta
            }

            override fun transformedToOriginal(offset: Int): Int {
                var delta = 0
                for (r in ranges) {
                    if (offset <= r.transStart) break
                    if (offset >= r.transEnd) {
                        delta += (r.origEnd - r.origStart) - (r.transEnd - r.transStart)
                    } else {
                        return r.origStart + (offset - r.transStart).coerceAtMost(r.origEnd - r.origStart)
                    }
                }
                return offset + delta
            }
        }

        return TransformedText(AnnotatedString(sb.toString()), offsetMapping)
    }
}
