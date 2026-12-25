package com.scroop.app.ui.component

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.text.AnnotatedString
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
 * An emoji becomes a gap of up to [emojiBlanks] blanks, for [InlineEmojiOverlay] to draw over.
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
            val blanks = EMOJI_BLANK.repeat(emojiBlanks.coerceAtMost(end - start))
            replacements.add(DisplayReplacement(start, end, blanks, shortcode))
        }
    }

    return replacements.sortedBy { it.start }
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
    if (touched.isEmpty()) {
        if (start != end || replacements.none { it.display in inserted }) return null
        // Correcting an edit ends the keyboard's composition, so its next one can arrive as an
        // insertion that repeats the word before the cursor rather than replacing it.
        val shown = StringBuilder(raw).apply {
            for (r in replacements) replace(r.start, r.end, r.display)
        }
        val wordStart = (0 until start).firstOrNull {
            val word = shown.substring(it, start)
            inserted.startsWith(word) || word.startsWith(inserted)
        } ?: return null
        return restoreRawText(raw, replacements, wordStart, end, inserted)
    }

    val text = StringBuilder()
    var pos = 0
    for (r in touched) {
        // The most of this replacement's display that the keyboard handed back.
        var kept = r.display
        var at = inserted.indexOf(kept, pos)
        val shortest = if (r.shortcode == null) 2 else 1 // "🔗" is two chars
        while (at < 0 && kept.length > shortest) {
            kept = kept.dropLast(1)
            at = inserted.indexOf(kept, pos)
        }
        if (at < 0) continue
        text.append(inserted, pos, at)
        // Losing just the padding means the keyboard filtered it out, not that the user deleted it.
        val intact = kept == r.display || (kept == r.visible && r.display.length - kept.length > 1)
        if (intact) text.append(raw, r.start, r.end)
        pos = at + kept.length
    }
    text.append(inserted, pos, inserted.length)
    return RestoredEdit(minOf(start, touched.first().start), maxOf(end, touched.last().end), text.toString())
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

    val edits = (0 until changes.changeCount).map { changes.getRange(it) to changes.getOriginalRange(it) }
    for ((now, before) in edits.asReversed()) {
        val inserted = asCharSequence().substring(now.min, now.max)
        val fix = restoreRawText(raw, replacements, before.min, before.max, inserted) ?: continue
        val from = now.min - (before.min - fix.start)
        val to = now.max + (fix.end - before.max)
        val cursorAtEnd = !hasSelection && selection.min in now.max..to
        replace(from, to, fix.text)
        if (cursorAtEnd) placeCursorBeforeCharAt(from + fix.text.length)
    }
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
