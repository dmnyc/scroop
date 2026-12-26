package com.scroop.app.ui.screen

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.AddReaction
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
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
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.R
import com.scroop.app.nostr.Nip7D
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.WalletTab
import com.scroop.app.repo.scruple.formatGrainsShort
import com.scroop.app.ui.component.ClientTagSection
import com.scroop.app.ui.component.ForumEventMoreMenu
import com.scroop.app.ui.component.ForumLinkUi
import com.scroop.app.ui.component.ForumMentionDropdown
import com.scroop.app.ui.component.ForumMentionHelper
import com.scroop.app.ui.component.ForumTrackedMention
import com.scroop.app.ui.component.LocalForumUi
import com.scroop.app.ui.component.LocalScrupleTipUi
import com.scroop.app.ui.component.ProfilePicture
import com.scroop.app.ui.component.ReactionDetailsSection
import com.scroop.app.ui.component.RichContent
import com.scroop.app.ui.component.ScrupleBurstEffect
import com.scroop.app.ui.component.ScrupleGreen
import com.scroop.app.ui.component.ScruplePulseAnimation
import com.scroop.app.ui.component.ScrupleTipSheet
import com.scroop.app.ui.component.rememberProfile
import com.scroop.app.ui.component.scrupleAccentColor
import com.scroop.app.viewmodel.ForumViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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

private data class ForumScrupleTipTarget(
    val postId: String,
    val authorPubkey: String,
    val postKind: Int,
    val topicId: String
)

private val QUICK_EMOJIS = listOf("👍", "❤️", "🔥", "🚀", "👀", "😂", "🎉", "🙏")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForumTopicScreen(
    topicId: String,
    targetPostId: String? = null,
    forumViewModel: ForumViewModel,
    eventRepo: EventRepository,
    userPubkey: String?,
    onBack: () -> Unit,
    onProfileClick: (String) -> Unit,
    onNoteClick: (String) -> Unit = {},
    onOpenForumTopic: (topicId: String, postId: String?) -> Unit = { _, _ -> },
    onGoToWallet: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val config by forumViewModel.config.collectAsState()
    val serverUrl by forumViewModel.serverUrl.collectAsState()
    val topicsById by forumViewModel.topicsById.collectAsState()
    val repliesById by forumViewModel.repliesById.collectAsState()
    val repliesByTopicId by forumViewModel.repliesByTopicId.collectAsState()
    val reactionsByTargetId by forumViewModel.reactionsByTargetId.collectAsState()
    val postCountByAuthor by forumViewModel.postCountByAuthor.collectAsState()
    val forumMemberPubkeys by forumViewModel.forumMemberPubkeys.collectAsState()
    val profileVersion = eventRepo?.profileVersion?.collectAsState()?.value ?: 0

    // Support bare `/t/<replyId>` or reply `nevent1` links by resolving to parent topic + target reply.
    val matchedReply = if (targetPostId == null && !topicsById.containsKey(topicId)) {
        repliesById[topicId]
    } else null
    val resolvedTopicId = matchedReply?.topicId ?: topicId
    val resolvedTargetPostId = targetPostId ?: matchedReply?.id

    DisposableEffect(resolvedTopicId) {
        val subToken = forumViewModel.subscribeToTopic(resolvedTopicId)
        onDispose { forumViewModel.unsubscribeFromTopic(subToken) }
    }

    val topic = topicsById[resolvedTopicId]
    val replies = repliesByTopicId[resolvedTopicId].orEmpty()
    val category = remember(config.categories, topic?.categorySlug) {
        topic?.let { t -> config.categories.firstOrNull { it.slug == t.categorySlug } }
    }

    var threadedMode by rememberSaveable { mutableStateOf(false) }
    var highlightedId by remember { mutableStateOf<String?>(null) }
    var scrolledTargetKey by remember { mutableStateOf<String?>(null) }
    var replyDraft by remember { mutableStateOf(TextFieldValue("")) }
    var replyMentions by remember { mutableStateOf<List<ForumTrackedMention>>(emptyList()) }
    var replyTarget by remember { mutableStateOf<ReplyTarget?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var emojiPickerTarget by remember { mutableStateOf<Triple<String, String, Int>?>(null) }
    var scrupleTipTarget by remember { mutableStateOf<ForumScrupleTipTarget?>(null) }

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

    val displayReplies = remember(replies, threadedMode, postLookup, resolvedTopicId) {
        if (!threadedMode) {
            replies.map { FlattenedReply(it, 0) }
        } else {
            val childrenByParent = HashMap<String, MutableList<Nip7D.ForumReply>>()
            for (r in replies) {
                val parentKey = if (postLookup.containsKey(r.parentId)) r.parentId else resolvedTopicId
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
            walk(resolvedTopicId, 0)
            out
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
                delay(2400L)
                if (highlightedId == targetId) highlightedId = null
            }
        }
    }

    // Auto-scroll and highlight deep-linked post once present in the loaded thread.
    LaunchedEffect(resolvedTopicId, resolvedTargetPostId, topic?.id, displayReplies.size) {
        val target = resolvedTargetPostId ?: return@LaunchedEffect
        val key = "$resolvedTopicId:$target"
        if (scrolledTargetKey == key) return@LaunchedEffect
        if (!postLookup.containsKey(target)) return@LaunchedEffect
        scrolledTargetKey = key
        jumpToPost(target)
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
                        val cur = replyDraft.text
                        val nextText = if (cur.isBlank()) url else "${cur.trimEnd()}\n\n$url"
                        replyMentions = ForumMentionHelper.shiftMentions(cur, nextText, replyMentions)
                        replyDraft = TextFieldValue(nextText, TextRange(nextText.length))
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

    // Override LocalForumUi inside this topic so links pointing to a post in the SAME
    // thread smoothly scroll & highlight instead of pushing a duplicate screen.
    val parentForumUi = LocalForumUi.current
    val localForumUi = remember(parentForumUi, resolvedTopicId, topic, postLookup, displayReplies, threadedMode) {
        parentForumUi?.let { base ->
            ForumLinkUi(
                forumViewModel = base.forumViewModel,
                onOpenForumTopic = { targetTid, targetPid ->
                    if (targetTid == resolvedTopicId) {
                        jumpToPost(targetPid ?: targetTid)
                    } else if (targetPid == null && postLookup.containsKey(targetTid)) {
                        jumpToPost(targetTid)
                    } else {
                        onOpenForumTopic(targetTid, targetPid)
                    }
                },
                onOpenForumCategory = base.onOpenForumCategory,
                onOpenForumHome = base.onOpenForumHome,
                onOpenProfile = base.onOpenProfile,
                onOpenNote = base.onOpenNote
            )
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
                actions = {
                    if (topic != null) {
                        ForumEventMoreMenu(
                            event = topic.event,
                            topicId = topic.id,
                            serverUrl = serverUrl,
                            relayUrl = config.relayUrl,
                            isOp = true,
                            onDelete = if (userPubkey != null && userPubkey == topic.pubkey) {
                                { pendingDelete = topic.id to Nip7D.KIND_FORUM_TOPIC }
                            } else null
                        )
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
                            val targetProfile = rememberProfile(eventRepo, target.pubkey)
                            val targetName = targetProfile?.displayString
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

                        val threadParticipantPubkeys = remember(topic, replies) {
                            buildSet {
                                add(topic.pubkey)
                                replies.forEach { add(it.pubkey) }
                            }
                        }
                        val mentionTrigger = remember(replyDraft) {
                            ForumMentionHelper.detectTrigger(replyDraft)
                        }
                        val mentionCandidates = remember(
                            mentionTrigger,
                            forumMemberPubkeys,
                            threadParticipantPubkeys,
                            postCountByAuthor,
                            profileVersion
                        ) {
                            val trigger = mentionTrigger ?: return@remember emptyList()
                            forumViewModel.searchMentionCandidates(
                                query = trigger.query,
                                priorityPubkeys = threadParticipantPubkeys
                            )
                        }

                        AnimatedVisibility(
                            visible = mentionTrigger != null && mentionCandidates.isNotEmpty(),
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            ForumMentionDropdown(
                                candidates = mentionCandidates,
                                query = mentionTrigger?.query.orEmpty(),
                                onSelect = { candidate ->
                                    val trigger = mentionTrigger ?: return@ForumMentionDropdown
                                    val (nextValue, nextMentions) = ForumMentionHelper.insertMention(
                                        value = replyDraft,
                                        triggerStart = trigger.startIndex,
                                        displayName = candidate.profile?.displayString,
                                        pubkey = candidate.pubkey,
                                        mentions = replyMentions
                                    )
                                    replyDraft = nextValue
                                    replyMentions = nextMentions
                                },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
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
                                onValueChange = { next ->
                                    replyMentions = ForumMentionHelper.shiftMentions(
                                        replyDraft.text,
                                        next.text,
                                        replyMentions
                                    )
                                    replyDraft = next
                                },
                                placeholder = { Text("Write a reply… Type @ to mention") },
                                maxLines = 5,
                                enabled = !submitting,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(4.dp))
                            IconButton(
                                enabled = !submitting && !uploading && replyDraft.text.isNotBlank(),
                                onClick = {
                                    val t = topic
                                    val resolvedBody = ForumMentionHelper.materializeMentions(
                                        replyDraft.text,
                                        replyMentions
                                    )
                                    scope.launch {
                                        submitting = true
                                        val res = forumViewModel.createReply(
                                            topic = t,
                                            parentId = replyTarget?.id ?: t.id,
                                            parentAuthorPubkey = replyTarget?.pubkey ?: t.pubkey,
                                            parentKind = replyTarget?.kind ?: Nip7D.KIND_FORUM_TOPIC,
                                            content = resolvedBody
                                        )
                                        submitting = false
                                        if (res.isSuccess) {
                                            replyDraft = TextFieldValue("")
                                            replyMentions = emptyList()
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
                                        tint = if (replyDraft.text.isNotBlank()) MaterialTheme.colorScheme.primary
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
            CompositionLocalProvider(
                LocalForumUi provides (localForumUi ?: parentForumUi)
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    // 0: Masthead
                    item(key = "masthead") {
                        val opProfile = rememberProfile(eventRepo, topic.pubkey)
                        val opName = opProfile?.displayString ?: (topic.pubkey.take(8) + "…")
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
                            event = topic.event,
                            topicId = topic.id,
                            serverUrl = serverUrl,
                            relayUrl = config.relayUrl,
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
                            onNoteClick = onNoteClick,
                            onJumpToPost = ::jumpToPost,
                            onReply = {
                                replyTarget = ReplyTarget(topic.id, topic.pubkey, Nip7D.KIND_FORUM_TOPIC, 1)
                            },
                            onQuote = {
                                replyTarget = ReplyTarget(topic.id, topic.pubkey, Nip7D.KIND_FORUM_TOPIC, 1)
                                val quoted = topic.content.lines().take(4).joinToString("\n") { "> $it" }
                                val cur = replyDraft.text
                                val nextText = if (cur.isBlank()) "$quoted\n\n" else "$cur\n\n$quoted\n\n"
                                replyMentions = ForumMentionHelper.shiftMentions(cur, nextText, replyMentions)
                                replyDraft = TextFieldValue(nextText, TextRange(nextText.length))
                            },
                            onScrupleZap = {
                                scrupleTipTarget = ForumScrupleTipTarget(
                                    postId = topic.id,
                                    authorPubkey = topic.pubkey,
                                    postKind = Nip7D.KIND_FORUM_TOPIC,
                                    topicId = topic.id
                                )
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
                            val parentInfo = if (r.parentId != resolvedTopicId) postLookup[r.parentId] else null

                            ForumPostCard(
                                event = r.event,
                                topicId = topic.id,
                                serverUrl = serverUrl,
                                relayUrl = config.relayUrl,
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
                                onNoteClick = onNoteClick,
                                onJumpToPost = ::jumpToPost,
                                onReply = {
                                    replyTarget = ReplyTarget(r.id, r.pubkey, Nip7D.KIND_FORUM_REPLY, postIndex)
                                },
                                onQuote = {
                                    replyTarget = ReplyTarget(r.id, r.pubkey, Nip7D.KIND_FORUM_REPLY, postIndex)
                                    val quoted = r.content.lines().take(4).joinToString("\n") { "> $it" }
                                    val cur = replyDraft.text
                                    val nextText = if (cur.isBlank()) "$quoted\n\n" else "$cur\n\n$quoted\n\n"
                                    replyMentions = ForumMentionHelper.shiftMentions(cur, nextText, replyMentions)
                                    replyDraft = TextFieldValue(nextText, TextRange(nextText.length))
                                },
                                onScrupleZap = {
                                    scrupleTipTarget = ForumScrupleTipTarget(
                                        postId = r.id,
                                        authorPubkey = r.pubkey,
                                        postKind = Nip7D.KIND_FORUM_REPLY,
                                        topicId = topic.id
                                    )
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
    }

    // Scruple Zap (Tip) Sheet flow for forum posts
    scrupleTipTarget?.let { target ->
        ForumScrupleTipHost(
            target = target,
            forumViewModel = forumViewModel,
            eventRepo = eventRepo,
            relayUrl = config.relayUrl,
            onGoToWallet = onGoToWallet,
            onDismiss = { scrupleTipTarget = null }
        )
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
                                    topicId = resolvedTopicId,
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
private fun ForumScrupleTipHost(
    target: ForumScrupleTipTarget,
    forumViewModel: ForumViewModel,
    eventRepo: EventRepository,
    relayUrl: String,
    onGoToWallet: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scrupleTipUi = LocalScrupleTipUi.current
    if (scrupleTipUi == null) {
        LaunchedEffect(target) {
            Toast.makeText(context, "Scruple tips are unavailable", Toast.LENGTH_SHORT).show()
            onDismiss()
        }
        return
    }

    val cachedProfile = rememberProfile(eventRepo, target.authorPubkey)
    var refreshedProfile by remember(target.authorPubkey) { mutableStateOf(cachedProfile) }
    var checkingConfig by remember(target.authorPubkey) {
        val hasConfig = cachedProfile?.supportsScrupleTips == true ||
            eventRepo.getScrupleTipConfig(target.authorPubkey)?.isValid == true
        mutableStateOf(!hasConfig)
    }

    LaunchedEffect(target.authorPubkey) {
        val refresher = scrupleTipUi.refreshProfile
        if (refresher != null) {
            val fresh = runCatching { refresher(target.authorPubkey) }.getOrNull()
            if (fresh != null) {
                refreshedProfile = fresh
            }
        }
        checkingConfig = false
    }

    val resolvedProfile = refreshedProfile ?: cachedProfile
    val supportsTips = resolvedProfile?.supportsScrupleTips == true ||
        eventRepo.getScrupleTipConfig(target.authorPubkey)?.isValid == true

    if (checkingConfig) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Tip with Scruple") },
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Checking recipient's Scruple tip setup…")
                }
            },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.btn_cancel))
                }
            }
        )
        return
    }

    if (!supportsTips) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Scruple tips unavailable") },
            text = {
                Text("This author hasn't published a Scruple tip configuration (kind 10022) yet.")
            },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.btn_ok))
                }
            }
        )
        return
    }

    ScrupleTipSheet(
        recipientLabel = resolvedProfile?.displayString ?: target.authorPubkey.take(12),
        isWalletConnected = scrupleTipUi.isWalletConnected(),
        onDismiss = onDismiss,
        onGoToWallet = {
            scrupleTipUi.onSelectWalletTab?.invoke(WalletTab.SCRUPLE)
            onGoToWallet()
        },
        onSend = { amountGrains, msg, anon ->
            scrupleTipUi.manager.sendTip(
                recipientPubkey = target.authorPubkey,
                amountGrains = amountGrains,
                message = msg,
                isAnonymous = anon,
                eventId = target.postId,
                eventKind = target.postKind,
                forumTopicId = target.topicId,
                forumRelayUrl = relayUrl,
                publishToForumRelay = { ev -> forumViewModel.publishForumScrupleTip(ev) }
            )
        }
    )
}

@Composable
private fun ForumPostCard(
    event: NostrEvent,
    topicId: String,
    serverUrl: String,
    relayUrl: String,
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
    onNoteClick: (String) -> Unit,
    onJumpToPost: (String) -> Unit,
    onReply: () -> Unit,
    onQuote: () -> Unit,
    onScrupleZap: () -> Unit,
    onToggleReaction: (emoji: String, existingId: String?) -> Unit,
    onOpenEmojiPicker: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val context = LocalContext.current
    val id = event.id
    val pubkey = event.pubkey
    val createdAt = event.created_at
    val content = event.content

    val profile = rememberProfile(eventRepo, pubkey)
    val displayName = profile?.displayString ?: (pubkey.take(8) + "…")
    val isOwn = currentUserPubkey != null && currentUserPubkey == pubkey

    val groupedReactions = remember(reactions) {
        reactions.groupBy { it.emoji }.entries.sortedByDescending { it.value.size }
    }
    val reactionDetailsMap = remember(groupedReactions) {
        groupedReactions.associate { (emoji, list) ->
            emoji to list.map { it.pubkey }.distinct()
        }
    }

    val scrupleEngagementVersion by remember(eventRepo, id) {
        eventRepo.engagementVersion(id)
    }.collectAsState(initial = 0)
    val scrupleTipGrains = remember(eventRepo, id, scrupleEngagementVersion) {
        eventRepo.getScrupleTipGrains(id)
    }
    val hasUserScrupleTipped = remember(eventRepo, id, scrupleEngagementVersion) {
        eventRepo.hasUserScrupleTipped(id)
    }
    val scrupleTipDetails = remember(eventRepo, id, scrupleEngagementVersion) {
        eventRepo.getScrupleTipDetails(id)
    }

    val scrupleTipUi = LocalScrupleTipUi.current
    val isScrupleTipInProgress by remember(scrupleTipUi, id) {
        scrupleTipUi?.manager?.tipInProgress?.map { id in it }?.distinctUntilChanged()
    }?.collectAsState(initial = false) ?: remember { mutableStateOf(false) }
    val isScrupleTipAnimating by remember(scrupleTipUi, id) {
        scrupleTipUi?.manager?.tipAnimating?.map { id in it }?.distinctUntilChanged()
    }?.collectAsState(initial = false) ?: remember { mutableStateOf(false) }
    val scrupleAccent = scrupleAccentColor()

    val clientName = remember(event.id) {
        event.tags.firstOrNull { it.size >= 2 && it[0] == "client" }?.get(1)
    }

    var expandedDetails by remember(id) { mutableStateOf(false) }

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
                val parentProfile = rememberProfile(eventRepo, parentRef.pubkey)
                val parentName = parentProfile?.displayString ?: (parentRef.pubkey.take(8) + "…")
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

            // Author row + #index + 3-dot more menu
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
                Spacer(Modifier.width(2.dp))
                ForumEventMoreMenu(
                    event = event,
                    topicId = topicId,
                    serverUrl = serverUrl,
                    relayUrl = relayUrl,
                    isOp = isOp,
                    onDelete = onDelete
                )
            }

            Spacer(Modifier.height(10.dp))

            // Post content (supports forum event cards, in-app forum links, images, videos, mentions)
            RichContent(
                content = content,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                eventRepo = eventRepo,
                onProfileClick = onProfileClick,
                onNoteClick = onNoteClick,
                authorPubkey = pubkey,
                preferForumLookup = true
            )

            Spacer(Modifier.height(10.dp))

            // Reactions + Scruple Zap + Reply/Quote + Collapsible details chevron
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

                // Scruple Zap button + grain count
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clickable(enabled = !isScrupleTipInProgress) {
                            if (isOwn) {
                                Toast.makeText(context, "You can't tip your own post", Toast.LENGTH_SHORT).show()
                            } else {
                                onScrupleZap()
                            }
                        }
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        val tint = when {
                            isOwn -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                            hasUserScrupleTipped || isScrupleTipAnimating -> scrupleAccent
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        if (isScrupleTipInProgress) {
                            ScruplePulseAnimation(modifier = Modifier.size(width = 16.dp, height = 20.dp))
                        } else {
                            Icon(
                                painter = painterResource(R.drawable.ic_scruple_symbol),
                                contentDescription = stringResource(R.string.cd_scruple_tip),
                                tint = tint,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .wrapContentSize(unbounded = true, align = Alignment.Center)
                        ) {
                            ScrupleBurstEffect(
                                isActive = isScrupleTipAnimating,
                                modifier = Modifier.size(140.dp)
                            )
                        }
                    }
                    if (!isScrupleTipInProgress && scrupleTipGrains > 0L) {
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = formatGrainsShort(scrupleTipGrains),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hasUserScrupleTipped || isScrupleTipAnimating) {
                                scrupleAccent
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1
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
                IconButton(
                    onClick = { expandedDetails = !expandedDetails },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = if (expandedDetails) Icons.Filled.KeyboardArrowUp
                        else Icons.Filled.KeyboardArrowDown,
                        contentDescription = if (expandedDetails) {
                            stringResource(R.string.cd_collapse)
                        } else {
                            stringResource(R.string.cd_expand)
                        },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Collapsible "more details" section: who reacted + Scruple zaps + client tag
            AnimatedVisibility(
                visible = expandedDetails,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                val hasEngagement = reactionDetailsMap.isNotEmpty() || scrupleTipDetails.isNotEmpty()
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        thickness = 0.5.dp,
                        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp)
                    )
                    if (hasEngagement) {
                        ReactionDetailsSection(
                            reactionDetails = reactionDetailsMap,
                            zapDetails = emptyList(),
                            repostDetails = emptyList(),
                            resolveProfile = { pk -> eventRepo.getProfileData(pk) },
                            onProfileClick = onProfileClick,
                            eventRepo = eventRepo,
                            scrupleTipDetails = scrupleTipDetails
                        )
                    } else {
                        Text(
                            text = "No reactions or Scruple tips yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                    if (clientName != null) {
                        ClientTagSection(clientName = clientName)
                    }
                }
            }
        }
    }
}
