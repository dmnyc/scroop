package com.scroop.app.ui.screen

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.R
import com.scroop.app.nostr.Nip7D
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.ForumConnectionState
import com.scroop.app.viewmodel.ForumViewModel
import kotlinx.coroutines.launch

private enum class CategorySort { ACTIVITY, NEWEST, REPLIES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForumCategoryScreen(
    categorySlug: String,
    forumViewModel: ForumViewModel,
    eventRepo: EventRepository,
    userPubkey: String? = null,
    onBack: () -> Unit,
    onOpenTopic: (String) -> Unit
) {
    val config by forumViewModel.config.collectAsState()
    val serverUrl by forumViewModel.serverUrl.collectAsState()
    val allTopics by forumViewModel.allTopics.collectAsState()
    val indexLoading by forumViewModel.indexLoading.collectAsState()
    val connectionState by forumViewModel.connectionState.collectAsState()
    val scope = rememberCoroutineScope()

    val category = remember(config.categories, categorySlug) {
        config.categories.firstOrNull { it.slug == categorySlug }
    }

    var sort by rememberSaveable { mutableStateOf(CategorySort.ACTIVITY) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showNewTopicDialog by remember { mutableStateOf(false) }
    var pendingDeleteTopicId by remember { mutableStateOf<String?>(null) }

    val topics = remember(allTopics, categorySlug, sort, searchQuery) {
        val q = searchQuery.trim().lowercase()
        val filtered = allTopics.filter { item ->
            item.topic.categorySlug == categorySlug &&
                (q.isEmpty() ||
                    item.topic.title.lowercase().contains(q) ||
                    item.topic.content.lowercase().contains(q))
        }
        when (sort) {
            CategorySort.ACTIVITY -> filtered.sortedByDescending { it.lastActivityAt }
            CategorySort.NEWEST -> filtered.sortedByDescending { it.topic.createdAt }
            CategorySort.REPLIES -> filtered.sortedWith(
                compareByDescending<com.scroop.app.viewmodel.ForumTopicWithStats> { it.replyCount }
                    .thenByDescending { it.lastActivityAt }
            )
        }
    }

    val isConnected = connectionState is ForumConnectionState.Connected

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = category?.name ?: categorySlug,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (category != null) {
                            Text(
                                text = "${topics.size} ${if (topics.size == 1) "topic" else "topics"}",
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
                    IconButton(onClick = {
                        searchOpen = !searchOpen
                        if (!searchOpen) searchQuery = ""
                    }) {
                        Icon(
                            if (searchOpen) Icons.Outlined.Close else Icons.Outlined.Search,
                            contentDescription = "Filter topics"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        floatingActionButton = {
            if (isConnected) {
                FloatingActionButton(
                    onClick = { showNewTopicDialog = true },
                    containerColor = MaterialTheme.colorScheme.primary
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = "New topic")
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (category != null) {
                Text(
                    text = category.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            if (searchOpen) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Filter topics…") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                FilterChip(
                    selected = sort == CategorySort.ACTIVITY,
                    onClick = { sort = CategorySort.ACTIVITY },
                    label = { Text("Activity") }
                )
                FilterChip(
                    selected = sort == CategorySort.NEWEST,
                    onClick = { sort = CategorySort.NEWEST },
                    label = { Text("Newest") }
                )
                FilterChip(
                    selected = sort == CategorySort.REPLIES,
                    onClick = { sort = CategorySort.REPLIES },
                    label = { Text("Most Replied") }
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)

            if (indexLoading && topics.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (topics.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = if (searchQuery.isNotBlank()) {
                                "No topics match \"${searchQuery.trim()}\"."
                            } else {
                                "No topics filed in this board yet."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (searchQuery.isBlank() && isConnected) {
                            Spacer(Modifier.height(12.dp))
                            OutlinedButton(onClick = { showNewTopicDialog = true }) {
                                Text("Start First Topic")
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 88.dp)
                ) {
                    items(topics, key = { it.topic.id }) { item ->
                        ForumTopicListRow(
                            item = item,
                            categoryName = null,
                            eventRepo = eventRepo,
                            serverUrl = serverUrl,
                            relayUrl = config.relayUrl,
                            onDelete = if (userPubkey != null && userPubkey == item.topic.pubkey) {
                                { pendingDeleteTopicId = item.topic.id }
                            } else null,
                            onClick = { onOpenTopic(item.topic.id) }
                        )
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            thickness = 0.5.dp
                        )
                    }
                }
            }
        }
    }

    if (showNewTopicDialog) {
        ForumNewTopicDialog(
            categories = config.categories,
            initialCategorySlug = categorySlug,
            blossomEnabled = config.blossomUrl.isNotBlank(),
            forumViewModel = forumViewModel,
            eventRepo = eventRepo,
            onDismiss = { showNewTopicDialog = false },
            onUploadMedia = { bytes, mime -> forumViewModel.uploadMedia(bytes, mime) },
            onPublish = { title, slug, content -> forumViewModel.createTopic(title, slug, content) },
            onTopicCreated = { topicId -> onOpenTopic(topicId) }
        )
    }

    pendingDeleteTopicId?.let { delTopicId ->
        AlertDialog(
            onDismissRequest = { pendingDeleteTopicId = null },
            title = { Text("Delete topic?") },
            text = { Text("This publishes a NIP-09 deletion request for this topic on the relay.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeleteTopicId = null
                    scope.launch {
                        forumViewModel.deleteOwnEvent(delTopicId, Nip7D.KIND_FORUM_TOPIC)
                    }
                }) {
                    Text(stringResource(R.string.btn_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteTopicId = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            }
        )
    }
}
