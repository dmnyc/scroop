package com.scroop.app.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.scroop.app.nostr.EmojiSet
import com.scroop.app.nostr.Nip30
import com.scroop.app.repo.EventRepository
import com.scroop.app.ui.component.NsecPasteGuard
import com.scroop.app.viewmodel.EmojiPacksViewModel
import com.scroop.app.viewmodel.EmojiPacksViewModel.Lookup

private const val PREVIEW_COUNT = 8

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmojiPacksScreen(
    viewModel: EmojiPacksViewModel,
    eventRepo: EventRepository,
    onBack: () -> Unit
) {
    val linkedSets by viewModel.linkedSets.collectAsState()
    val packs by viewModel.packs.collectAsState()
    val loading by viewModel.loading.collectAsState()
    val lookup by viewModel.lookup.collectAsState()
    val saving by viewModel.saving.collectAsState()
    val error by viewModel.error.collectAsState()
    val profileVersion by eventRepo.profileVersion.collectAsState()

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    val exploreScroll = rememberLazyListState()
    val myPacksScroll = rememberLazyListState()
    var openPack by remember { mutableStateOf<EmojiSet?>(null) }

    val linkedRefs = remember(linkedSets) { linkedSets.map { it.first }.toSet() }
    val link = remember(query) { Nip30.parsePackLink(query) }
    val authorName = remember(profileVersion) {
        { pubkey: String -> eventRepo.getProfileData(pubkey)?.displayString ?: "${pubkey.take(8)}…" }
    }

    LaunchedEffect(Unit) {
        viewModel.loadMissingPacks()
        if (packs == null) viewModel.loadPacks()
    }
    LaunchedEffect(link) { viewModel.lookUp(link) }

    val packCard: @Composable (EmojiSet) -> Unit = { pack ->
        LaunchedEffect(pack.pubkey) { viewModel.requestProfile(pack.pubkey) }
        PackCard(
            pack = pack,
            author = authorName(pack.pubkey),
            added = pack.reference in linkedRefs,
            saving = pack.reference in saving,
            onOpen = { openPack = pack },
            onAdd = { viewModel.add(pack) },
            onRemove = { viewModel.remove(pack.reference) }
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("Emoji Packs") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (tab == 0) {
                        IconButton(onClick = viewModel::loadPacks, enabled = !loading) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Explore") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("My Packs (${linkedSets.size})") })
            }
            if (tab == 0) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { new -> if (!NsecPasteGuard.blockIfNsec(query, new)) query = new },
                    placeholder = { Text("Search, or paste a pack link") },
                    singleLine = true,
                    trailingIcon = if (query.isEmpty()) null else {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            val matches = remember(packs, query, authorName) {
                val q = query.trim()
                packs.orEmpty().filter { pack ->
                    q.isEmpty() || pack.title.contains(q, ignoreCase = true) ||
                        authorName(pack.pubkey).contains(q, ignoreCase = true) ||
                        pack.emojis.any { it.shortcode.contains(q, ignoreCase = true) }
                }
            }
            LazyColumn(
                state = if (tab == 0) exploreScroll else myPacksScroll,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 80.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when {
                    tab == 1 -> {
                        if (linkedSets.isEmpty()) message("You haven't added any packs yet.")
                        items(linkedSets, key = { it.first }) { (ref, set) ->
                            if (set != null) {
                                packCard(set)
                            } else {
                                MissingPackCard(ref, saving = ref in saving, onRemove = { viewModel.remove(ref) })
                            }
                        }
                    }
                    link != null -> when (val result = lookup) {
                        is Lookup.Found -> item { packCard(result.pack) }
                        Lookup.NotFound -> message("Couldn't find that pack on your relays.")
                        else -> spinner()
                    }
                    packs == null && loading -> spinner()
                    packs == null -> message("Couldn't load packs. Tap refresh to try again.")
                    else -> {
                        if (loading) spinner()
                        if (matches.isEmpty()) message("No packs found.")
                        items(matches, key = { it.reference }) { packCard(it) }
                    }
                }
            }
        }
    }

    openPack?.let { pack ->
        ModalBottomSheet(onDismissRequest = { openPack = null }) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                PackHeader(
                    pack = pack,
                    author = authorName(pack.pubkey),
                    added = pack.reference in linkedRefs,
                    saving = pack.reference in saving,
                    onAdd = { viewModel.add(pack) },
                    onRemove = { viewModel.remove(pack.reference) }
                )
                Spacer(Modifier.height(12.dp))
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(76.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 32.dp)
                ) {
                    items(pack.emojis) { emoji ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            AsyncImage(emoji.url, contentDescription = emoji.shortcode, modifier = Modifier.size(40.dp))
                            Text(
                                ":${emoji.shortcode}:",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }

    error?.let { text ->
        AlertDialog(
            onDismissRequest = viewModel::clearError,
            text = { Text(text) },
            confirmButton = { TextButton(onClick = viewModel::clearError) { Text("OK") } }
        )
    }
}

private fun LazyListScope.message(text: String) = item {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
}

private fun LazyListScope.spinner() = item {
    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun PackCard(
    pack: EmojiSet,
    author: String,
    added: Boolean,
    saving: Boolean,
    onOpen: () -> Unit,
    onAdd: () -> Unit,
    onRemove: () -> Unit
) {
    Card(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            PackHeader(pack, author, added, saving, onAdd, onRemove)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(PREVIEW_COUNT) { i ->
                    Box(Modifier.weight(1f).aspectRatio(1f)) {
                        pack.emojis.getOrNull(i)?.let {
                            AsyncImage(it.url, contentDescription = it.shortcode, modifier = Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PackHeader(
    pack: EmojiSet,
    author: String,
    added: Boolean,
    saving: Boolean,
    onAdd: () -> Unit,
    onRemove: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                pack.title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "${pack.emojis.size} ${if (pack.emojis.size == 1) "emoji" else "emojis"} · $author",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        if (added) RemoveButton(saving, onRemove)
        else Button(onClick = onAdd, enabled = !saving) { Text(if (saving) "Adding…" else "Add") }
    }
}

@Composable
private fun RemoveButton(saving: Boolean, onRemove: () -> Unit) {
    OutlinedButton(onClick = onRemove, enabled = !saving) { Text(if (saving) "Removing…" else "Remove") }
}

/** A pack on the user's list that hasn't loaded, or no longer exists. */
@Composable
private fun MissingPackCard(ref: String, saving: Boolean, onRemove: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    Nip30.parseSetReference(ref)?.third ?: ref,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "Not found on your relays yet",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(8.dp))
            RemoveButton(saving, onRemove)
        }
    }
}
