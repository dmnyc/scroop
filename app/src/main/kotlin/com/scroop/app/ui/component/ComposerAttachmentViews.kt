package com.scroop.app.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import com.scroop.app.R
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.ProfileData
import com.scroop.app.repo.EventRepository
import kotlin.math.roundToInt

private val ThumbSide = 88.dp
private val ThumbGap = 10.dp

/**
 * The draft's attachments in publish order. Long-press one and drag it to reorder; a plain swipe
 * scrolls. Screen readers get "move" actions instead of the drag.
 */
@Composable
fun AttachmentStrip(
    media: List<ComposerMedia>,
    enabled: Boolean,
    onEditAlt: (String) -> Unit,
    onRemove: (Int) -> Unit,
    onMove: (from: Int, to: Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var dragging by remember { mutableIntStateOf(-1) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val count by rememberUpdatedState(media.size)
    val move by rememberUpdatedState(onMove)
    val moveEarlier = stringResource(R.string.attachment_move_earlier)
    val moveLater = stringResource(R.string.attachment_move_later)

    Row(
        horizontalArrangement = Arrangement.spacedBy(ThumbGap),
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 6.dp)
    ) {
        media.forEachIndexed { index, item ->
            val lifted = dragging == index
            val description = item.alt ?: stringResource(
                if (item.isVideo) R.string.cd_attached_video else R.string.cd_attached_image, index + 1
            )
            Box(
                modifier = Modifier
                    .zIndex(if (lifted) 1f else 0f)
                    .graphicsLayer {
                        if (lifted) {
                            translationX = dragOffset
                            scaleX = 1.06f
                            scaleY = 1.06f
                        }
                    }
                    .size(ThumbSide)
                    .semantics {
                        contentDescription = description
                        if (enabled) customActions = buildList {
                            if (index > 0) add(CustomAccessibilityAction(moveEarlier) { move(index, index - 1); true })
                            if (index < count - 1) add(CustomAccessibilityAction(moveLater) { move(index, index + 1); true })
                        }
                    }
                    .pointerInput(enabled) {
                        if (!enabled) return@pointerInput
                        // Every cell is the same width, so the distance dragged gives the slot.
                        // This cell keeps the gesture as the items move through the slots.
                        val pitch = (ThumbSide + ThumbGap).toPx()
                        var travel = 0f
                        var holding = false
                        fun drop() {
                            if (!holding) return
                            holding = false
                            dragging = -1
                            dragOffset = 0f
                        }
                        // Posting or removing this cell mid-drag cancels the gesture without
                        // calling onDragCancel.
                        try {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    holding = true
                                    travel = 0f
                                    dragOffset = 0f
                                    dragging = index
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    if (count <= 0) return@detectDragGesturesAfterLongPress
                                    travel += amount.x
                                    val target = (index + (travel / pitch).roundToInt()).coerceIn(0, count - 1)
                                    if (target != dragging) {
                                        move(dragging, target)
                                        dragging = target
                                    }
                                    dragOffset = travel - (target - index) * pitch
                                },
                                onDragEnd = ::drop,
                                onDragCancel = ::drop
                            )
                        } finally {
                            drop()
                        }
                    }
            ) {
                AsyncImage(
                    model = item.url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                )
                if (item.isVideo) {
                    Icon(
                        Icons.Outlined.Videocam,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(3.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.6f))
                            .padding(horizontal = 5.dp, vertical = 3.dp)
                            .size(13.dp)
                    )
                } else {
                    AltChip(
                        saved = item.alt != null,
                        enabled = enabled,
                        onClick = { onEditAlt(item.url) },
                        modifier = Modifier.align(Alignment.TopStart)
                    )
                }
                if (enabled) {
                    RemoveButton(
                        label = stringResource(if (item.isVideo) R.string.cd_remove_video else R.string.cd_remove_image),
                        onClick = { onRemove(index) },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(3.dp)
                    )
                }
            }
        }
    }
}

/** Offers to turn a pasted image or video link into an attachment. */
@Composable
fun AttachLinkOffer(onAttach: () -> Unit, modifier: Modifier = Modifier) =
    ComposerOffer(Icons.Outlined.AttachFile, stringResource(R.string.compose_attach_link), onAttach, modifier)

/** Offers to take the tracking codes off [count] links in the post. */
@Composable
fun CleanLinksOffer(count: Int, onClean: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) =
    ComposerOffer(
        Icons.Outlined.CleaningServices,
        pluralStringResource(R.plurals.compose_clean_links, count, count),
        onClean,
        modifier,
        dismissLabel = stringResource(R.string.compose_clean_links_dismiss),
        onDismiss = onDismiss
    )

@Composable
private fun ComposerOffer(
    icon: ImageVector,
    text: String,
    onAccept: () -> Unit,
    modifier: Modifier = Modifier,
    dismissLabel: String? = null,
    onDismiss: (() -> Unit)? = null
) {
    Surface(
        onClick = onAccept,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            if (onDismiss != null) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = dismissLabel,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

/** The note a post quotes, cut short so a long one can't push the composer off the screen. */
@Composable
fun QuotedNoteCard(
    note: NostrEvent,
    profile: ProfileData?,
    eventRepo: EventRepository?,
    modifier: Modifier = Modifier,
    onRemove: (() -> Unit)? = null
) {
    val (image, text) = remember(note.id) { quotePreview(note) }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProfilePicture(url = profile?.picture, size = 20)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = profile?.displayString ?: "${note.pubkey.take(8)}...",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (onRemove != null) {
                    RemoveButton(stringResource(R.string.cd_remove_quote), onRemove)
                }
            }
            if (text.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .heightIn(max = 96.dp)
                        .clipToBounds()
                ) {
                    RichContent(
                        content = text,
                        style = MaterialTheme.typography.bodySmall,
                        emojiMap = remember(note.id) { com.scroop.app.nostr.Nip30.parseEmojiTags(note) },
                        eventRepo = eventRepo,
                        quoteDepth = 1
                    )
                }
            }
            if (image != null) {
                Spacer(Modifier.height(8.dp))
                AsyncImage(
                    model = image.url,
                    contentDescription = image.alt,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .clip(RoundedCornerShape(6.dp))
                )
            }
        }
    }
}

/** The composer's per-image alt chip, filled with the accent color once a description is saved. */
@Composable
fun AltChip(saved: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.cd_add_alt_text)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (saved) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.6f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp)
            .semantics { contentDescription = description }
    ) {
        Text(
            text = stringResource(if (saved) R.string.alt_chip_saved else R.string.alt_chip_add),
            style = MaterialTheme.typography.labelSmall,
            color = if (saved) MaterialTheme.colorScheme.onPrimary else Color.White
        )
    }
}

/** A plain Box, because IconButton applies its own 40dp size over any set here. */
@Composable
private fun RemoveButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(20.dp)
            .clip(CircleShape)
            .background(Color.White)
            .clickable(onClick = onClick)
    ) {
        Icon(Icons.Filled.Close, contentDescription = label, tint = Color.Black, modifier = Modifier.size(12.dp))
    }
}
