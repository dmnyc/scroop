package com.scroop.app.ui.screen

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.outlined.AddReaction
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.R
import com.scroop.app.nostr.Nip7D
import com.scroop.app.repo.EventRepository
import com.scroop.app.ui.component.ProfilePicture
import com.scroop.app.ui.component.RichContent
import com.scroop.app.ui.component.ScrupleGreen
import com.scroop.app.viewmodel.ForumViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class ReplyTarget(
    val id: String,
    val pubkey: String,
    val kind: Int,
    val postIndex: Int
)

private data class FlattenedReply(
    val reply: Nip7D.ForumReply,
    val depth: Int
)

private data class PostLookupInfo(
    val id: String,
    val pubkey: String,
    val postIndex: Int,
    val excerpt: String
)

private val QUICK_EMOJIS = listOf("👍", "❤️", "🔥", "🚀", "👀", "😂", "🎉", "🙏")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForumTopicScreen(
    topicId: String,
    forumViewModel: ForumViewModel,
    eventRepo: EventRepository,
    userPubkey: String?,
    onBack: () -> Unit,
    onProfileClick: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val config by forumViewModel.config.collectAsState()
    val topicsById by forumViewModel.topicsById.collectAsState()
    val repliesByTopicId by forumViewModel.repliesByTopicId.collectAsState()
    val reactionsByTargetId by forumViewModel.reactionsByTargetId.collectAsState()
    val postCountByAuthor by forumViewModel.postCountByAuthor.collectAsState()

    DisposableEffect(topicId) {
        forumViewModel.subscribeToTopic(topicId)
        onDispose { forumViewModel.unsubscribeFromTopic() }
    }

    val topic = topicsById[topicId]
    val replies = repliesByTopicId[topicId].orEmpty()
    val category = remember(config.categories, topic?.categorySlug) {
        topic?.let { t -> config.categories.firstOrNull { it.slug == t.categorySlug } }
    }

    var threadedMode by rememberSaveable { mutableStateOf(false) }
    var highlightedId by remember { mutableStateOf<String?>(null) }
    var replyDraft by rememberSaveable { mutableStateOf("") }
    var replyTarget by remember { mutableStateOf<ReplyTarget?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var emojiPickerTarget by remember { mutableStateOf<Triple<String, String, Int>?>(null) }

    val postLookup = remember(topic, replies) {
        val map = LinkedHashMap<String, PostLookupInfo>()
        if (topic != null) {
            map[topic.id] = PostLookupInfo(
                id = topic.id,
                pubkey = topic.pubkey,
                postIndex = 1,
                excerpt = topic.content.replace(Regex("\\s+"), " ").trim().take(90)
            )
        }
        replies.forEachIndexed { idx, r ->
            map[r.id] = PostLookupInfo(
                id = r.id,
                pubkey = r.pubkey,
                postIndex = idx + 2,
                excerpt = r.content.replace(Regex("\\s+"), " ").trim().take(90)
            )
        }
        map
    }

    val displayReplies = remember(replies, threadedMode, postLookup, topicId) {
        if (!threadedMode) {
            replies.map { FlattenedReply(it, 0) }
        } else {
            val childrenByParent = HashMap<String, MutableList<Nip7D.ForumReply>>()
            for (r in replies) {
                val parentKey = if (postLookup.containsKey(r.parentId)) r.parentId else topicId
                childrenByParent.getOrPut(parentKey) { ArrayList() }.add(r)
            }
            val out = ArrayList<FlattenedReply>(replies.size)
            fun walk(parentId: String, depth: Int) {
                val kids = childrenByParent[parentId] ?: return
                for (child in kids) {
                    out.add(FlattenedReply(child, depth.coerceAtMost(3)))
                    walk(child.id, depth + 1)
                }
            }
            walk(topicId, 0)
            out
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            uploading = true
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Could not read file.")
                val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
                forumViewModel.uploadMedia(bytes, mime)
                    .onSuccess { url ->
                        replyDraft = if (replyDraft.isBlank()) url else "${replyDraft.trimEnd()}\n\n$url"
                    }
                    .onFailure { err ->
                        Toast.makeText(context, err.message ?: "Upload failed", Toast.LENGTH_LONG).show()
                    }
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: "Upload failed", Toast.LENGTH_LONG).show()
            } finally {
                uploading = false
            }
        }
    }

    fun jumpToPost(targetId: String) {
        val indexInList = if (topic != null && targetId == topic.id) {
            1 // item 0 is masthead, item 1 is OP
        } else {
            val replyIdx = displayReplies.indexOfFirst { it.reply.id == targetId }
            if (replyIdx >= 0) replyIdx + 3 else -1 // 0=masthead, 1=OP, 2=replies header
        }
        if (indexInList >= 0) {
            scope.launch {
                listState.animateScrollToItem(indexInList)
                highlightedId = targetId
                delay(2000L)
                if (highlightedId == targetId) highlightedId = null
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = category?.name ?: "Discussion",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (topic != null) {
                            Text(
                                text = "${replies.size} ${if (replies.size == 1) "reply" else "replies"} · NIP-70",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            if (topic != null) {
                Surface(
                    tonalElevation = 3.dp,
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        replyTarget?.let { target ->
                            val targetName = eventRepo.getProfileData(target.pubkey)?.displayString
                                ?: (target.pubkey.take(8) + "…")
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(horizontal = 14.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "Replying to @$targetName (#${target.postIndex})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { replyTarget = null },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(Icons.Outlined.Close, "Clear reply target", modifier = Modifier.size(16.dp))
                                }
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.Bottom,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            if (config.blossomUrl.isNotBlank()) {
                                IconButton(
                                    enabled = !submitting && !uploading,
                                    onClick = {
                                        mediaPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                        )
                                    }
                                ) {
                                    if (uploading) {
                                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Outlined.AttachFile, "Attach media")
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = replyDraft,
                                onValueChange = { replyDraft = it },
                                placeholder = { Text("Write a reply…") },
                                maxLines = 5,
                                enabled = !submitting,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(4.dp))
                            IconButton(
                                enabled = !submitting && !uploading && replyDraft.isNotBlank(),
                                onClick = {
                                    val t = topic
                                    scope.launch {
                                        submitting = true
                                        val res = forumViewModel.createReply(
                                            topic = t,
                                            parentId = replyTarget?.id ?: t.id,
                                            parentAuthorPubkey = replyTarget?.pubkey ?: t.pubkey,
                                            parentKind = replyTarget?.kind ?: Nip7D.KIND_FORUM_TOPIC,
                                            content = replyDraft
                                        )
                                        submitting = false
                                        if (res.isSuccess) {
                                            replyDraft = ""
                                            replyTarget = null
                                        }
                                    }
                                }
                            ) {
                                if (submitting) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "Publish reply",
                                        tint = if (replyDraft.isNotBlank()) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        if (topic == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                // 0: Masthead
                item(key = "masthead") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        Text(
                            text = topic.title,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(6.dp))
                        val opName = eventRepo.getProfileData(topic.pubkey)?.displayString
                            ?: (topic.pubkey.take(8) + "…")
                        Text(
                            text = "Started by $opName · ${formatForumRelativeTime(topic.createdAt)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // 1: Original Post (#1)
                item(key = topic.id) {
                    ForumPostCard(
                        id = topic.id,
                        pubkey = topic.pubkey,
                        createdAt = topic.createdAt,
                        content = topic.content,
                        postIndex = 1,
                        isOp = true,
                        depth = 0,
                        isHighlighted = highlightedId == topic.id,
                        currentUserPubkey = userPubkey,
                        authorPostCount = postCountByAuthor[topic.pubkey] ?: 1,
                        reactions = reactionsByTargetId[topic.id].orEmpty(),
                        parentRef = null,
                        eventRepo = eventRepo,
                        onProfileClick = onProfileClick,
                        onJumpToPost = ::jumpToPost,
                        onReply = {
                            replyTarget = ReplyTarget(topic.id, topic.pubkey, Nip7D.KIND_FORUM_TOPIC, 1)
                        },
                        onQuote = {
                            replyTarget = ReplyTarget(topic.id, topic.pubkey, Nip7D.KIND_FORUM_TOPIC, 1)
                            val quoted = topic.content.lines().take(4).joinToString("\n") { "> $it" }
                            replyDraft = if (replyDraft.isBlank()) "$quoted\n\n" else "$replyDraft\n\n$quoted\n\n"
                        },
                        onToggleReaction = { emoji, existingId ->
                            forumViewModel.toggleReaction(
                                targetId = topic.id,
                                targetAuthorPubkey = topic.pubkey,
                                targetKind = Nip7D.KIND_FORUM_TOPIC,
                                topicId = topic.id,
                                emoji = emoji,
                                existingReactionEventId = existingId
                            )
                        },
                        onOpenEmojiPicker = {
                            emojiPickerTarget = Triple(topic.id, topic.pubkey, Nip7D.KIND_FORUM_TOPIC)
                        },
                        onDelete = if (userPubkey == topic.pubkey) {
                            { pendingDelete = topic.id to Nip7D.KIND_FORUM_TOPIC }
                        } else null
                    )
                }

                // 2: Replies stream header
                item(key = "replies-header") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = "Replies (${replies.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = !threadedMode,
                            onClick = { threadedMode = false },
                            label = { Text("Flat") }
                        )
                        Spacer(Modifier.width(6.dp))
                        FilterChip(
                            selected = threadedMode,
                            onClick = { threadedMode = true },
                            label = { Text("Threaded") }
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                }

                if (displayReplies.isEmpty()) {
                    item(key = "empty-replies") {
                        Text(
                            text = "No replies yet. Add the first response below.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp)
                        )
                    }
                } else {
                    items(displayReplies, key = { it.reply.id }) { flat ->
                        val r = flat.reply
                        val info = postLookup[r.id]
                        val postIndex = info?.postIndex ?: 2
                        val parentInfo = if (r.parentId != topicId) postLookup[r.parentId] else null

                        ForumPostCard(
                            id = r.id,
                            pubkey = r.pubkey,
                            createdAt = r.createdAt,
                            content = r.content,
                            postIndex = postIndex,
                            isOp = false,
                            depth = flat.depth,
                            isHighlighted = highlightedId == r.id,
                            currentUserPubkey = userPubkey,
                            authorPostCount = postCountByAuthor[r.pubkey] ?: 1,
                            reactions = reactionsByTargetId[r.id].orEmpty(),
                            parentRef = parentInfo,
                            eventRepo = eventRepo,
                            onProfileClick = onProfileClick,
                            onJumpToPost = ::jumpToPost,
                            onReply = {
                                replyTarget = ReplyTarget(r.id, r.pubkey, Nip7D.KIND_FORUM_REPLY, postIndex)
                            },
                            onQuote = {
                                replyTarget = ReplyTarget(r.id, r.pubkey, Nip7D.KIND_FORUM_REPLY, postIndex)
                                val quoted = r.content.lines().take(4).joinToString("\n") { "> $it" }
                                replyDraft = if (replyDraft.isBlank()) "$quoted\n\n" else "$replyDraft\n\n$quoted\n\n"
                            },
                            onToggleReaction = { emoji, existingId ->
                                forumViewModel.toggleReaction(
                                    targetId = r.id,
                                    targetAuthorPubkey = r.pubkey,
                                    targetKind = Nip7D.KIND_FORUM_REPLY,
                                    topicId = topic.id,
                                    emoji = emoji,
                                    existingReactionEventId = existingId
                                )
                            },
                            onOpenEmojiPicker = {
                                emojiPickerTarget = Triple(r.id, r.pubkey, Nip7D.KIND_FORUM_REPLY)
                            },
                            onDelete = if (userPubkey == r.pubkey) {
                                { pendingDelete = r.id to Nip7D.KIND_FORUM_REPLY }
                            } else null
                        )
                    }
                }
            }
        }
    }

    // Quick Emoji Reaction Dialog
    emojiPickerTarget?.let { (targetId, targetAuthor, targetKind) ->
        val existingReactions = reactionsByTargetId[targetId].orEmpty()
        AlertDialog(
            onDismissRequest = { emojiPickerTarget = null },
            title = { Text("React") },
            text = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    QUICK_EMOJIS.forEach { emoji ->
                        val myExisting = existingReactions.firstOrNull {
                            it.pubkey == userPubkey && it.emoji == emoji
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (myExisting != null) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier.clickable {
                                emojiPickerTarget = null
                                forumViewModel.toggleReaction(
                                    targetId = targetId,
                                    targetAuthorPubkey = targetAuthor,
                                    targetKind = targetKind,
                                    topicId = topicId,
                                    emoji = emoji,
                                    existingReactionEventId = myExisting?.id
                                )
                            }
                        ) {
                            Text(
                                text = emoji,
                                style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { emojiPickerTarget = null }) {
                    Text("Close")
                }
            }
        )
    }

    // Delete Confirmation Dialog
    pendingDelete?.let { (delId, delKind) ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete post?") },
            text = {
                Text(
                    if (delKind == Nip7D.KIND_FORUM_TOPIC) {
                        "This publishes a NIP-09 deletion request for this topic on the relay."
                    } else {
                        "This publishes a NIP-09 deletion request for your reply on the relay."
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        val res = forumViewModel.deleteOwnEvent(delId, delKind)
                        if (res.isSuccess && delKind == Nip7D.KIND_FORUM_TOPIC) {
                            onBack()
                        }
                    }
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            }
        )
    }
}

@Composable
private fun ForumPostCard(
    id: String,
    pubkey: String,
    createdAt: Long,
    content: String,
    postIndex: Int,
    isOp: Boolean,
    depth: Int,
    isHighlighted: Boolean,
    currentUserPubkey: String?,
    authorPostCount: Int,
    reactions: List<Nip7D.ForumReaction>,
    parentRef: PostLookupInfo?,
    eventRepo: EventRepository,
    onProfileClick: (String) -> Unit,
    onJumpToPost: (String) -> Unit,
    onReply: () -> Unit,
    onQuote: () -> Unit,
    onToggleReaction: (emoji: String, existingId: String?) -> Unit,
    onOpenEmojiPicker: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val profile = remember(pubkey) { eventRepo.getProfileData(pubkey) }
    val displayName = profile?.displayString ?: (pubkey.take(8) + "…")
    val isOwn = currentUserPubkey != null && currentUserPubkey == pubkey

    val groupedReactions = remember(reactions) {
        reactions.groupBy { it.emoji }.entries.sortedByDescending { it.value.size }
    }

    val startPadding = (12 + depth * 14).dp
    val borderColor = when {
        isHighlighted -> MaterialTheme.colorScheme.primary
        isOp -> MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isHighlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
        } else if (isOp) {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(if (isHighlighted) 1.5.dp else 0.75.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = startPadding, end = 12.dp, top = 6.dp, bottom = 6.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            if (parentRef != null) {
                val parentName = remember(parentRef.pubkey) {
                    eventRepo.getProfileData(parentRef.pubkey)?.displayString
                        ?: (parentRef.pubkey.take(8) + "…")
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .clickable { onJumpToPost(parentRef.id) }
                ) {
                    Text(
                        text = "↵ @$parentName (#${parentRef.postIndex}): \"${parentRef.excerpt}\"",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }

            // Author row
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.clickable { onProfileClick(pubkey) }) {
                    ProfilePicture(url = profile?.picture, size = if (isOp) 36 else 30)
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .clickable { onProfileClick(pubkey) }
                        )
                        if (isOp) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                            ) {
                                Text(
                                    text = "OP",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (isOwn) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = ScrupleGreen.copy(alpha = 0.16f)
                            ) {
                                Text(
                                    text = "YOU",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ScrupleGreen,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = buildString {
                            if (!profile?.nip05.isNullOrBlank()) {
                                append("✓ ${profile?.nip05} · ")
                            }
                            append("$authorPostCount ${if (authorPostCount == 1) "post" else "posts"}")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "#$postIndex",
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = formatForumRelativeTime(createdAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // Post content (reuses Scroop's RichContent for images, videos, links, mentions!)
            RichContent(
                content = content,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                eventRepo = eventRepo,
                onProfileClick = onProfileClick,
                authorPubkey = pubkey
            )

            Spacer(Modifier.height(10.dp))

            // Reactions + Action bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState())
                ) {
                    groupedReactions.forEach { (emoji, list) ->
                        val myReaction = list.firstOrNull { it.pubkey == currentUserPubkey }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (myReaction != null) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            border = if (myReaction != null) {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                            } else null,
                            modifier = Modifier.clickable {
                                onToggleReaction(emoji, myReaction?.id)
                            }
                        ) {
                            Text(
                                text = "$emoji ${list.size}",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = onOpenEmojiPicker,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Outlined.AddReaction,
                            contentDescription = "Add reaction",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                IconButton(onClick = onReply, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.AutoMirrored.Outlined.Reply,
                        contentDescription = "Reply",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onQuote, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Outlined.FormatQuote,
                        contentDescription = "Quote",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                if (onDelete != null) {
                    IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}
