package com.scroop.app.ui.component

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import coil3.compose.AsyncImage
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val EMOJI_WIDTH_EM = 1.3f

/**
 * Lets a state-based `BasicTextField`, which can't hold inline content, show custom emoji images.
 * [MentionOutputTransformation] shows each `:shortcode:` as a gap of [blanks] blank characters, and
 * [InlineEmojiOverlay] draws the images over the gaps.
 */
@Stable
class InlineEmojiFieldState internal constructor(
    val blanks: Int,
    val scrollState: ScrollState
) {
    internal var layout by mutableStateOf<(() -> TextLayoutResult?)?>(null)
        private set

    val onTextLayout: Density.(getResult: () -> TextLayoutResult?) -> Unit = { getResult ->
        // The getter always reads the field's current layout, so the first one is enough.
        if (layout == null) layout = getResult
    }
}

@Composable
fun rememberInlineEmojiFieldState(textStyle: TextStyle): InlineEmojiFieldState {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val scrollState = rememberScrollState()
    val blanks = remember(measurer, density, textStyle.fontSize, textStyle.fontFamily) {
        val blankWidth = measurer.measure(EMOJI_BLANK, textStyle).size.width
        val target = with(density) { textStyle.fontSize.toPx() } * EMOJI_WIDTH_EM
        val count = if (blankWidth > 0) ceil(target / blankWidth).toInt() else 2
        count.coerceIn(1, 8)
    }
    return remember(blanks, scrollState) { InlineEmojiFieldState(blanks, scrollState) }
}

/** The longest part of [start, end) on a single line. A long run of emojis can wrap inside one. */
internal fun longestOnOneLine(start: Int, end: Int, lineOf: (Int) -> Int): IntRange =
    (start until end).groupBy(lineOf).values.maxBy { it.size }.let { it.first()..it.last() }

/** Place next to the inner text field, in a Box that shares its top-start corner. */
@Composable
fun BoxScope.InlineEmojiOverlay(
    state: InlineEmojiFieldState,
    textFieldState: TextFieldState,
    resolvedEmojis: Map<String, String>
) {
    if (resolvedEmojis.isEmpty()) return
    val emojis = displayReplacements(textFieldState.text.toString(), resolvedEmojis.keys, state.blanks)
        .filter { it.shortcode != null }
    if (emojis.isEmpty()) return
    val layout = state.layout?.invoke() ?: return
    val shown = layout.layoutInput.text.text
    val density = LocalDensity.current

    Box(Modifier.matchParentSize().clipToBounds()) {
        emojis.forEachIndexed { index, emoji ->
            // Skip a frame rather than misplace an image if the layout hasn't caught up.
            if (!shown.startsWith(emoji.display, emoji.start)) return@forEachIndexed
            val url = resolvedEmojis[emoji.shortcode] ?: return@forEachIndexed
            val gap = longestOnOneLine(emoji.start, emoji.start + emoji.visible.length, layout::getLineForOffset)
            val first = layout.getBoundingBox(gap.first)
            val last = layout.getBoundingBox(gap.last)
            val left = minOf(first.left, last.left)
            val right = maxOf(first.right, last.right)
            key(index, url) {
                var loaded by remember { mutableStateOf(false) }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                left.roundToInt(),
                                first.top.roundToInt() - state.scrollState.value
                            )
                        }
                        .size(
                            width = with(density) { (right - left).toDp() },
                            height = with(density) { first.height.toDp() }
                        )
                ) {
                    if (!loaded) {
                        Text("⬡", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    AsyncImage(
                        model = url,
                        contentDescription = emoji.shortcode,
                        contentScale = ContentScale.Fit,
                        onSuccess = { loaded = true },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

/**
 * Wrap the text field in this so that copying from it copies the raw text. Compose would copy what
 * the field displays, which for an emoji is a blank gap.
 */
@Composable
fun CopyRawText(textFieldState: TextFieldState, content: @Composable () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val rawClipboard = remember(clipboard, textFieldState) {
        object : ClipboardManager by clipboard {
            override fun setText(annotatedString: AnnotatedString) {
                val selection = textFieldState.selection
                clipboard.setText(
                    if (selection.collapsed) annotatedString
                    else AnnotatedString(textFieldState.text.substring(selection.min, selection.max))
                )
            }
        }
    }
    CompositionLocalProvider(LocalClipboardManager provides rawClipboard, content = content)
}
