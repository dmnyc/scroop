package com.scroop.app.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.nostr.Nip30
import com.scroop.app.nostr.Nip37
import com.scroop.app.nostr.ProfileData
import com.scroop.app.ui.component.ProfilePicture
import com.scroop.app.ui.component.RichContent
import com.scroop.app.ui.component.parseImetaTags
import com.scroop.app.R
import com.scroop.app.viewmodel.DraftsViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DraftsScreen(
    viewModel: DraftsViewModel,
    onBack: () -> Unit,
    onDraftClick: (Nip37.Draft) -> Unit,
    onDeleteDraft: (String) -> Unit,
    userProfile: ProfileData? = null,
    resolvedEmojis: Map<String, String> = emptyMap()
) {
    val drafts by viewModel.drafts.collectAsState()

    Scaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.drafts_tab)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            DraftsTab(
                drafts = drafts,
                userProfile = userProfile,
                resolvedEmojis = resolvedEmojis,
                onDraftClick = onDraftClick,
                onDeleteDraft = onDeleteDraft
            )
        }
    }
}

@Composable
private fun DraftsTab(
    drafts: List<Nip37.Draft>,
    userProfile: ProfileData?,
    resolvedEmojis: Map<String, String>,
    onDraftClick: (Nip37.Draft) -> Unit,
    onDeleteDraft: (String) -> Unit
) {
    if (drafts.isEmpty()) {
        EmptyState(
            icon = { Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)) },
            message = stringResource(R.string.no_drafts_saved)
        )
    } else {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(items = drafts, key = { it.dTag }) { draft ->
                DraftItem(
                    draft = draft,
                    userProfile = userProfile,
                    resolvedEmojis = resolvedEmojis,
                    onClick = { onDraftClick(draft) },
                    onDelete = { onDeleteDraft(draft.dTag) }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
            }
        }
    }
}

@Composable
private fun DraftItem(
    draft: Nip37.Draft,
    userProfile: ProfileData?,
    resolvedEmojis: Map<String, String>,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val isReply = draft.tags.any { it.size >= 2 && it[0] == "e" }
    val displayName = userProfile?.displayString ?: stringResource(R.string.draft_label)
    // Drafts saved without emoji tags fall back to the user's own collection.
    val emojiMap = remember(draft.tags, resolvedEmojis) { resolvedEmojis + Nip30.parseEmojiTags(draft.tags) }
    val imetaMap = remember(draft.dTag) { parseImetaTags(draft.tags) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        // Header row — mirrors PostCard
        Row(verticalAlignment = Alignment.CenterVertically) {
            ProfilePicture(url = userProfile?.picture)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!userProfile?.nip05.isNullOrBlank()) {
                    Text(
                        text = userProfile!!.nip05!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (isReply && draft.isEditable) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.reply_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = formatDraftTimestamp(draft.createdAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
            IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.delete_draft),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        if (draft.isArticle) {
            ArticleDraftContent(draft)
            return@Column
        }

        // Note content — full RichContent
        RichContent(
            content = draft.content.ifBlank { stringResource(R.string.empty_content) },
            style = MaterialTheme.typography.bodyLarge,
            color = if (draft.content.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
            emojiMap = emojiMap,
            imetaMap = imetaMap
        )

        Spacer(Modifier.height(4.dp))
    }
}

/** Label, title and a short excerpt, matching how articles look in the feed. */
@Composable
private fun ArticleDraftContent(draft: Nip37.Draft) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.padding(end = 8.dp)
        ) {
            Text(
                text = stringResource(R.string.draft_article_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Text(
            text = draft.tagValue("title") ?: stringResource(R.string.draft_article_untitled),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
    val excerpt = draft.tagValue("summary") ?: draft.content.trim()
    if (excerpt.isNotEmpty()) {
        Text(
            text = excerpt,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun EmptyState(
    icon: @Composable () -> Unit,
    message: String
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        icon()
        Spacer(Modifier.height(16.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private val draftTimestampFormat = SimpleDateFormat("MMM d, h:mm a", Locale.US)

private fun formatDraftTimestamp(epoch: Long): String {
    if (epoch == 0L) return ""
    return draftTimestampFormat.format(Date(epoch * 1000))
}
