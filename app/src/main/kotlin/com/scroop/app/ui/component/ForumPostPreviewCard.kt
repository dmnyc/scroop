package com.scroop.app.ui.component

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.R
import com.scroop.app.nostr.ForumLinks
import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.Nip7D
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.hexToByteArray
import com.scroop.app.nostr.toNpub
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.ForumConnectionState
import com.scroop.app.ui.screen.formatForumRelativeTime
import com.scroop.app.viewmodel.ForumViewModel

/**
 * Ambient handle for Scruple Talk forum navigation and preview hydration, provided
 * once at the Navigation root so `RichContent` anywhere in the app (forum posts,
 * DMs, chat rooms, regular kind 1 feeds) can render rich cards and navigate in-app
 * instead of launching an external browser.
 */
class ForumLinkUi(
    val forumViewModel: ForumViewModel,
    val onOpenForumTopic: (topicId: String, targetPostId: String?) -> Unit,
    val onOpenForumCategory: (slug: String) -> Unit,
    val onOpenForumHome: () -> Unit,
    val onOpenProfile: (pubkeyHex: String) -> Unit,
    val onOpenNote: (eventId: String) -> Unit
)

val LocalForumUi = compositionLocalOf<ForumLinkUi?> { null }

/**
 * Shared Nostr event copy/share helpers reused by both `PostCard` and `ForumEventMoreMenu`.
 */
internal object EventCopyActions {
    fun shareText(context: android.content.Context, text: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            context.startActivity(Intent.createChooser(intent, null))
        }
    }

    fun copyEventNevent(
        context: android.content.Context,
        clipboard: androidx.compose.ui.platform.ClipboardManager,
        event: NostrEvent,
        relays: List<String>,
        toastMessage: String? = null
    ) {
        runCatching {
            val nevent = Nip19.neventEncode(
                eventId = event.id.hexToByteArray(),
                relays = relays,
                author = event.pubkey.hexToByteArray()
            )
            clipboard.setText(AnnotatedString(nevent))
            if (toastMessage != null) {
                Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun copyEventJson(
        context: android.content.Context,
        clipboard: androidx.compose.ui.platform.ClipboardManager,
        event: NostrEvent,
        toastMessage: String? = null
    ) {
        clipboard.setText(AnnotatedString(event.toJson()))
        if (toastMessage != null) {
            Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * 3-dot overflow menu for forum threads (`kind:11`) and replies (`kind:1111`),
 * mirroring regular `PostCard` actions (Share, Copy Link, Copy Event ID, Copy Event JSON,
 * Copy Author npub, and optional Delete).
 */
@Composable
fun ForumEventMoreMenu(
    event: NostrEvent,
    topicId: String,
    serverUrl: String,
    relayUrl: String,
    isOp: Boolean,
    onDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    val shareUrl = remember(serverUrl, topicId, event.id, isOp) {
        ForumLinks.buildTopicPostUrl(
            serverBaseUrl = serverUrl,
            topicId = topicId,
            postId = if (isOp) null else event.id
        )
    }

    Box(modifier = modifier) {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.size(28.dp)
        ) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = stringResource(R.string.cd_more_options),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                modifier = Modifier.size(18.dp)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.btn_share)) },
                onClick = {
                    expanded = false
                    EventCopyActions.shareText(context, shareUrl)
                }
            )
            DropdownMenuItem(
                text = { Text("Copy Link") },
                onClick = {
                    expanded = false
                    clipboard.setText(AnnotatedString(shareUrl))
                    Toast.makeText(context, "Forum link copied", Toast.LENGTH_SHORT).show()
                }
            )
            DropdownMenuItem(
                text = { Text("Copy Event ID") },
                onClick = {
                    expanded = false
                    val normalizedRelay = Nip7D.normalizeRelayUrl(relayUrl)
                    EventCopyActions.copyEventNevent(
                        context = context,
                        clipboard = clipboard,
                        event = event,
                        relays = if (normalizedRelay.isNotBlank()) listOf(normalizedRelay) else emptyList(),
                        toastMessage = "Event ID copied"
                    )
                }
            )
            DropdownMenuItem(
                text = { Text("Copy Event JSON") },
                onClick = {
                    expanded = false
                    EventCopyActions.copyEventJson(
                        context = context,
                        clipboard = clipboard,
                        event = event,
                        toastMessage = "Event JSON copied"
                    )
                }
            )
            DropdownMenuItem(
                text = { Text("Copy Author npub") },
                onClick = {
                    expanded = false
                    runCatching {
                        clipboard.setText(AnnotatedString(event.pubkey.toNpub()))
                        Toast.makeText(context, "Author npub copied", Toast.LENGTH_SHORT).show()
                    }
                }
            )
            if (onDelete != null) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.btn_delete),
                            color = MaterialTheme.colorScheme.error
                        )
                    },
                    onClick = {
                        expanded = false
                        onDelete()
                    }
                )
            }
        }
    }
}

/**
 * Rich preview card for a linked Scruple Talk topic (`kind:11`) or reply (`kind:1111`),
 * matching the web forum's `ForumPostPreviewCard`. Clicking navigates in-app to the
 * thread (and jumps directly to the reply when applicable).
 */
@Composable
fun ForumPostPreviewCard(
    topicId: String,
    targetPostId: String? = null,
    forumViewModel: ForumViewModel,
    eventRepo: EventRepository?,
    onOpenTopic: (topicId: String, targetPostId: String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val topicsById by forumViewModel.topicsById.collectAsState()
    val repliesById by forumViewModel.repliesById.collectAsState()
    val settledIds by forumViewModel.settledPreviewIds.collectAsState()
    val config by forumViewModel.config.collectAsState()
    val connectionState by forumViewModel.connectionState.collectAsState()

    val normalizedTopicId = topicId.trim().lowercase()
    val normalizedTargetId = targetPostId?.trim()?.lowercase()?.takeIf { it != normalizedTopicId }

    val explicitReply = normalizedTargetId?.let { repliesById[it] }
    val bareReply = if (normalizedTargetId == null && !topicsById.containsKey(normalizedTopicId)) {
        repliesById[normalizedTopicId]
    } else null
    val reply = explicitReply ?: bareReply
    val topic = if (reply != null) topicsById[reply.topicId] else topicsById[normalizedTopicId]

    val isConnected = connectionState is ForumConnectionState.Connected

    // Request missing events on demand from the forum relay.
    LaunchedEffect(normalizedTopicId, normalizedTargetId, reply?.topicId, isConnected) {
        if (!isConnected) return@LaunchedEffect
        if (!topicsById.containsKey(normalizedTopicId) && !repliesById.containsKey(normalizedTopicId)) {
            forumViewModel.requestPreviewEvent(normalizedTopicId)
        }
        if (normalizedTargetId != null &&
            !repliesById.containsKey(normalizedTargetId) &&
            !topicsById.containsKey(normalizedTargetId)
        ) {
            forumViewModel.requestPreviewEvent(normalizedTargetId)
        }
        if (reply != null && !topicsById.containsKey(reply.topicId)) {
            forumViewModel.requestPreviewEvent(reply.topicId)
        }
    }

    val categoryNameBySlug = remember(config.categories) {
        config.categories.associate { it.slug to it.name }
    }
    val categorySlug = reply?.categorySlug ?: topic?.categorySlug
    val categoryLabel = categorySlug?.let { (categoryNameBySlug[it] ?: it).uppercase() }

    val authorPubkey = reply?.pubkey ?: topic?.pubkey
    val authorProfile = rememberProfile(eventRepo, authorPubkey)
    val authorName = remember(authorPubkey, authorProfile) {
        authorProfile?.displayString ?: authorPubkey?.let { "${it.take(8)}…" } ?: ""
    }

    val isReplyLink = normalizedTargetId != null || bareReply != null
    val resolvedTopicId = reply?.topicId ?: normalizedTopicId
    val resolvedPostId = reply?.id ?: normalizedTargetId
    val targetCheckId = normalizedTargetId ?: normalizedTopicId
    val isSettled = targetCheckId in settledIds && normalizedTopicId in settledIds

    val borderColor = if (reply != null || topic != null) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onOpenTopic(resolvedTopicId, resolvedPostId) }
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            when {
                // Case 1: Resolved reply
                reply != null -> {
                    val excerpt = remember(reply.content) { ForumLinks.summarizeExcerpt(reply.content, 180) }
                    ForumPreviewHeaderRow(
                        badgeText = "REPLY",
                        isAccentBadge = false,
                        categoryLabel = categoryLabel,
                        timestamp = formatForumRelativeTime(reply.createdAt)
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = topic?.title ?: "Forum Reply",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ProfilePicture(url = authorProfile?.picture, size = 20)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = authorName,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (excerpt.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = excerpt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "VIEW REPLY IN THREAD →",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                // Case 2: Resolved topic (OP)
                topic != null && normalizedTargetId == null -> {
                    val excerpt = remember(topic.content) { ForumLinks.summarizeExcerpt(topic.content, 180) }
                    ForumPreviewHeaderRow(
                        badgeText = "TOPIC",
                        isAccentBadge = true,
                        categoryLabel = categoryLabel,
                        timestamp = formatForumRelativeTime(topic.createdAt)
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = topic.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ProfilePicture(url = authorProfile?.picture, size = 20)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = authorName,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (excerpt.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = excerpt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "OPEN TOPIC →",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                // Case 3: Topic loaded, specific linked reply still loading or unavailable
                topic != null && normalizedTargetId != null -> {
                    val replySettled = normalizedTargetId in settledIds
                    ForumPreviewHeaderRow(
                        badgeText = "REPLY",
                        isAccentBadge = false,
                        categoryLabel = categoryLabel,
                        timestamp = null
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = topic.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (replySettled) {
                            "Linked reply may have been deleted or is unavailable."
                        } else {
                            "Loading linked reply…"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "OPEN THREAD →",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                // Case 4: Not yet loaded or not connected to forum relay
                else -> {
                    ForumPreviewHeaderRow(
                        badgeText = if (isReplyLink) "REPLY" else "FORUM POST",
                        isAccentBadge = !isReplyLink,
                        categoryLabel = "SCRUPLE TALK",
                        timestamp = null
                    )
                    Spacer(Modifier.height(6.dp))
                    if (isConnected && !isSettled) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Loading forum post preview…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Text(
                            text = when {
                                connectionState is ForumConnectionState.Restricted ->
                                    "Join Scruple Talk to view this forum post."
                                !isConnected ->
                                    "Connect to Scruple Talk to preview this forum post."
                                else ->
                                    "Linked forum post could not be found on this relay."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "OPEN IN FORUMS →",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun ForumPreviewHeaderRow(
    badgeText: String,
    isAccentBadge: Boolean,
    categoryLabel: String?,
    timestamp: String?
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Surface(
            shape = RoundedCornerShape(4.dp),
            color = if (isAccentBadge) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        ) {
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.SemiBold,
                color = if (isAccentBadge) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        if (!categoryLabel.isNullOrBlank()) {
            Spacer(Modifier.width(6.dp))
            Text(
                text = categoryLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
        }
        Spacer(Modifier.weight(1f))
        if (!timestamp.isNullOrBlank()) {
            Text(
                text = timestamp,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun ForumCategoryPreviewCard(
    slug: String,
    forumViewModel: ForumViewModel,
    onOpenCategory: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val summaries by forumViewModel.categorySummaries.collectAsState()
    val config by forumViewModel.config.collectAsState()
    val summary = remember(summaries, slug) { summaries.firstOrNull { it.category.slug == slug } }
    val category = summary?.category ?: remember(config.categories, slug) {
        config.categories.firstOrNull { it.slug == slug }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onOpenCategory(slug) }
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Forum,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "FORUM BOARD",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                if (summary != null) {
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "${summary.topicCount} topics",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = category?.name ?: slug,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (!category?.description.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = category!!.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "OPEN BOARD →",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
fun ForumHomePreviewCard(
    latest: Boolean,
    forumViewModel: ForumViewModel,
    onOpenHome: () -> Unit,
    modifier: Modifier = Modifier
) {
    val serverUrl by forumViewModel.serverUrl.collectAsState()
    val host = remember(serverUrl) { serverUrl.removePrefix("https://").removePrefix("http://") }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable(onClick = onOpenHome)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Forum,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "SCRUPLE TALK",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = host,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (latest) "Latest Forum Discussions" else "Scruple Talk Forums",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "OPEN FORUMS →",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}
