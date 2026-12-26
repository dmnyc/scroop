package com.scroop.app.ui.screen

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Comment
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Wallet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.scroop.app.R
import com.scroop.app.nostr.Nip7D
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.ForumAdmissionStatus
import com.scroop.app.repo.ForumApiClient
import com.scroop.app.repo.ForumAppConfig
import com.scroop.app.repo.ForumConnectionState
import com.scroop.app.repo.scruple.ScrupleRepository
import com.scroop.app.repo.scruple.formatGrains
import com.scroop.app.repo.scruple.formatGrainsShort
import com.scroop.app.ui.component.ForumEventMoreMenu
import com.scroop.app.ui.component.ForumMentionDropdown
import com.scroop.app.ui.component.ForumMentionHelper
import com.scroop.app.ui.component.ForumTrackedMention
import com.scroop.app.ui.component.ProfilePicture
import com.scroop.app.ui.component.ScrupleGreen
import com.scroop.app.ui.component.rememberProfile
import com.scroop.app.ui.component.scrupleAccentColor
import com.scroop.app.viewmodel.ForumCategorySummary
import com.scroop.app.viewmodel.ForumTopicWithStats
import com.scroop.app.viewmodel.ForumViewModel
import kotlinx.coroutines.launch

@Composable
fun ForumTabContent(
    forumViewModel: ForumViewModel,
    eventRepo: EventRepository,
    scrupleRepo: ScrupleRepository,
    userPubkey: String?,
    onOpenCategory: (String) -> Unit,
    onOpenTopic: (String) -> Unit,
    onOpenWallet: () -> Unit,
    onOpenNewTopic: (String?) -> Unit
) {
    val context = LocalContext.current
    val config by forumViewModel.config.collectAsState()
    val serverUrl by forumViewModel.serverUrl.collectAsState()
    val connectionState by forumViewModel.connectionState.collectAsState()
    val indexLoading by forumViewModel.indexLoading.collectAsState()
    val categorySummaries by forumViewModel.categorySummaries.collectAsState()
    val allTopics by forumViewModel.allTopics.collectAsState()
    val admissionStatus by forumViewModel.admissionStatus.collectAsState()
    val admissionBusy by forumViewModel.admissionBusy.collectAsState()
    val admissionError by forumViewModel.admissionError.collectAsState()
    val walletSnapshot by scrupleRepo.snapshot.collectAsState()

    var subTab by rememberSaveable { mutableIntStateOf(0) } // 0 = Boards, 1 = Latest
    var showServerDialog by remember { mutableStateOf(false) }
    var pendingDeleteTopicId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(forumViewModel) {
        forumViewModel.actionError.collect { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(forumViewModel) {
        forumViewModel.actionSuccess.collect { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Compact header strip: server host, connection status pill, server settings
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Icon(
                Icons.Outlined.Forum,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = serverUrl.removePrefix("https://").removePrefix("http://"),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            ForumStatusPill(connectionState = connectionState, indexLoading = indexLoading)
            if (connectionState is ForumConnectionState.Error || connectionState is ForumConnectionState.Disconnected) {
                IconButton(
                    onClick = { forumViewModel.reconnect() },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = "Reconnect",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            IconButton(
                onClick = { showServerDialog = true },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    Icons.Outlined.Settings,
                    contentDescription = "Forum server settings",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)

        when (val st = connectionState) {
            is ForumConnectionState.Restricted -> {
                ForumAdmissionGate(
                    config = config,
                    admissionStatus = admissionStatus,
                    busy = admissionBusy,
                    error = admissionError,
                    walletBalanceGrains = walletSnapshot?.totalUnspent?.value,
                    onPayWithWallet = { forumViewModel.payAdmissionWithScrupleWallet() },
                    onPayWithManualToken = { forumViewModel.payAdmissionWithManualToken(it) },
                    onRequestInvoice = { forumViewModel.requestOnChainInvoice() },
                    onCheckStatus = { forumViewModel.refreshAdmissionStatus(createInvoiceIfMissing = false) },
                    onOpenWallet = onOpenWallet
                )
            }
            is ForumConnectionState.Connecting, is ForumConnectionState.Authenticating -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = if (st is ForumConnectionState.Authenticating) {
                                "Authenticating via NIP-42…"
                            } else {
                                "Connecting to ${serverUrl.removePrefix("https://").removePrefix("http://")}…"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            is ForumConnectionState.Disconnected -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = if (userPubkey == null) {
                                "Sign in with a Nostr key to access Scruple Talk."
                            } else {
                                "Not connected to Scruple Talk."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (userPubkey != null) {
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { forumViewModel.reconnect() }) {
                                Text("Connect")
                            }
                        }
                    }
                }
            }
            is ForumConnectionState.Error -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "Unable to connect to forum relay",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = st.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(14.dp))
                        Button(onClick = { forumViewModel.reconnect() }) {
                            Text("Retry Connection")
                        }
                    }
                }
            }
            is ForumConnectionState.Connected -> {
                // Sub-tabs: Boards | Latest
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    FilterChip(
                        selected = subTab == 0,
                        onClick = { subTab = 0 },
                        label = { Text("Boards (${categorySummaries.size})") }
                    )
                    FilterChip(
                        selected = subTab == 1,
                        onClick = { subTab = 1 },
                        label = { Text("Latest (${allTopics.size})") }
                    )
                }

                if (subTab == 0) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 88.dp)
                    ) {
                        items(categorySummaries, key = { it.category.slug }) { summary ->
                            ForumBoardRow(
                                summary = summary,
                                eventRepo = eventRepo,
                                onClick = { onOpenCategory(summary.category.slug) },
                                onLatestTopicClick = { topicId -> onOpenTopic(topicId) }
                            )
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                thickness = 0.5.dp
                            )
                        }
                    }
                } else {
                    if (indexLoading && allTopics.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else if (allTopics.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "No forum topics yet",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(onClick = { onOpenNewTopic(null) }) {
                                    Text("Start First Topic")
                                }
                            }
                        }
                    } else {
                        val categoryNames = remember(config.categories) {
                            config.categories.associate { it.slug to it.name }
                        }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 88.dp)
                        ) {
                            items(allTopics, key = { it.topic.id }) { item ->
                                ForumTopicListRow(
                                    item = item,
                                    categoryName = categoryNames[item.topic.categorySlug],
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
        }
    }

    if (showServerDialog) {
        ForumServerSettingsDialog(
            currentUrl = serverUrl,
            onDismiss = { showServerDialog = false },
            onSave = { newUrl ->
                showServerDialog = false
                forumViewModel.setServerUrl(newUrl)
            }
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

@Composable
private fun ForumStatusPill(connectionState: ForumConnectionState, indexLoading: Boolean) {
    val (label, dotColor) = when (connectionState) {
        is ForumConnectionState.Connected ->
            (if (indexLoading) "Syncing" else "NIP-42") to ScrupleGreen
        is ForumConnectionState.Connecting, is ForumConnectionState.Authenticating ->
            "Connecting" to MaterialTheme.colorScheme.tertiary
        is ForumConnectionState.Restricted ->
            "Locked" to MaterialTheme.colorScheme.error
        is ForumConnectionState.Error ->
            "Offline" to MaterialTheme.colorScheme.error
        is ForumConnectionState.Disconnected ->
            "Idle" to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ForumBoardRow(
    summary: ForumCategorySummary,
    eventRepo: EventRepository,
    onClick: () -> Unit,
    onLatestTopicClick: (String) -> Unit
) {
    val idx = summary.category.order.toString().padStart(2, '0')
    val postCount = summary.topicCount + summary.replyCount

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = idx,
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = summary.category.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${summary.topicCount} topics · $postCount posts",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = summary.category.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        val latest = summary.latestTopic
        val latestAuthor = summary.latestAuthorPubkey
        val latestAt = summary.latestActivityAt
        if (latest != null && latestAuthor != null && latestAt != null) {
            val profile = rememberProfile(eventRepo, latestAuthor)
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onLatestTopicClick(latest.id) }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    ProfilePicture(url = profile?.picture, size = 20)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = latest.title,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = formatForumRelativeTime(latestAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun ForumTopicListRow(
    item: ForumTopicWithStats,
    categoryName: String?,
    eventRepo: EventRepository,
    serverUrl: String = ForumApiClient.DEFAULT_BASE_URL,
    relayUrl: String = "wss://talk.scruple.money",
    onDelete: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val authorProfile = rememberProfile(eventRepo, item.topic.pubkey)
    val authorName = authorProfile?.displayString ?: (item.topic.pubkey.take(8) + "…")
    val excerpt = remember(item.topic.content) {
        item.topic.content.replace(Regex("\\s+"), " ").trim().take(120)
    }
    val engagementVersion by remember(eventRepo, item.topic.id) {
        eventRepo.engagementVersion(item.topic.id)
    }.collectAsState(initial = 0)
    val scrupleTipGrains = remember(eventRepo, item.topic.id, engagementVersion) {
        eventRepo.getScrupleTipGrains(item.topic.id)
    }
    val scrupleAccent = scrupleAccentColor()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ProfilePicture(url = authorProfile?.picture, size = 26)
            Spacer(Modifier.width(8.dp))
            Text(
                text = authorName,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (categoryName != null) {
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = categoryName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = formatForumRelativeTime(item.lastActivityAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(2.dp))
            ForumEventMoreMenu(
                event = item.topic.event,
                topicId = item.topic.id,
                serverUrl = serverUrl,
                relayUrl = relayUrl,
                isOp = true,
                onDelete = onDelete
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = item.topic.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (excerpt.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = excerpt,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.AutoMirrored.Outlined.Comment,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "${item.replyCount} ${if (item.replyCount == 1) "reply" else "replies"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (item.reactionCount > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Outlined.FavoriteBorder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "${item.reactionCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            if (scrupleTipGrains > 0L) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(R.drawable.ic_scruple_symbol),
                        contentDescription = stringResource(R.string.cd_scruple_tip),
                        tint = scrupleAccent,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = formatGrainsShort(scrupleTipGrains),
                        style = MaterialTheme.typography.labelSmall,
                        color = scrupleAccent
                    )
                }
            }
        }
    }
}

@Composable
private fun ForumAdmissionGate(
    config: ForumAppConfig,
    admissionStatus: ForumAdmissionStatus?,
    busy: Boolean,
    error: String?,
    walletBalanceGrains: Long?,
    onPayWithWallet: () -> Unit,
    onPayWithManualToken: (String) -> Unit,
    onRequestInvoice: () -> Unit,
    onCheckStatus: () -> Unit,
    onOpenWallet: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var paymentTab by rememberSaveable { mutableIntStateOf(0) } // 0 = eCash, 1 = On-chain
    var manualToken by remember { mutableStateOf("") }
    var showManualPaste by remember { mutableStateOf(false) }

    val required = config.requiredGrains
    val hasEnoughWalletBalance = (walletBalanceGrains ?: 0L) >= required
    val mainnetEcashEnabled = config.isMainnetEcashEnabled

    LaunchedEffect(paymentTab) {
        if (paymentTab == 1 && admissionStatus?.invoice == null) {
            onRequestInvoice()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Join Scruple Talk",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "One-time admission of ${formatGrains(required)} unlocks read and write access to the exclusive NIP-42 / NIP-70 forum relay.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.height(14.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = paymentTab == 0,
                        onClick = { paymentTab = 0 },
                        leadingIcon = {
                            Icon(Icons.Outlined.Bolt, null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("eCash (Instant)") }
                    )
                    FilterChip(
                        selected = paymentTab == 1,
                        onClick = { paymentTab = 1 },
                        leadingIcon = {
                            Icon(Icons.Outlined.Wallet, null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("On-Chain (${config.network.replaceFirstChar { it.uppercase() }})") }
                    )
                }

                if (error != null) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                if (paymentTab == 0) {
                    // Instant Mainnet Scruple eCash Admission
                    Text(
                        text = "Accepted eCash network: Mainnet",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))

                    if (!mainnetEcashEnabled) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Text(
                                text = "Mainnet eCash admission is not yet enabled on this forum server (testnet eCash is no longer supported). Use On-Chain admission instead.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp)
                            )
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Scroop eCash Wallet (Mainnet)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = walletBalanceGrains?.let { formatGrains(it) } ?: "Not opened yet",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (hasEnoughWalletBalance) ScrupleGreen else MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                TextButton(onClick = onOpenWallet) {
                                    Text("Wallet")
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        Button(
                            onClick = onPayWithWallet,
                            enabled = !busy && hasEnoughWalletBalance,
                            colors = ButtonDefaults.buttonColors(containerColor = ScrupleGreen),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (busy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Redeeming eCash…")
                            } else {
                                Text("Pay ${formatGrains(required)} with Mainnet eCash")
                            }
                        }

                        if (!hasEnoughWalletBalance) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Fund your Scruple wallet with at least ${formatGrains(required)} or paste a mainnet scashA… bearer token below.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Spacer(Modifier.height(10.dp))
                        TextButton(
                            onClick = { showManualPaste = !showManualPaste },
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        ) {
                            Text(if (showManualPaste) "Hide manual token input" else "Paste mainnet scashA… token manually")
                        }

                        if (showManualPaste) {
                            OutlinedTextField(
                                value = manualToken,
                                onValueChange = { manualToken = it },
                                label = { Text("Mainnet scashA… eCash token") },
                                placeholder = { Text("scashA…") },
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = { onPayWithManualToken(manualToken) },
                                enabled = !busy && manualToken.isNotBlank(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Redeem Mainnet Token & Join")
                            }
                        }
                    }
                } else {
                    // On-Chain L1 Deposit Admission
                    val invoice = admissionStatus?.invoice
                    if (invoice == null) {
                        if (busy) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        } else {
                            Button(
                                onClick = onRequestInvoice,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Generate Deposit Address")
                            }
                        }
                    } else {
                        val qrBitmap = remember(invoice.depositAddress) {
                            generateQrBitmap(invoice.depositAddress, 480)
                        }
                        if (qrBitmap != null) {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = Color.White,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                ) {
                                    Image(
                                        bitmap = qrBitmap.asImageBitmap(),
                                        contentDescription = "Scruple deposit address QR code",
                                        modifier = Modifier
                                            .size(200.dp)
                                            .padding(10.dp)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Deposit Address (${invoice.network.uppercase()})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    clipboard.setText(AnnotatedString(invoice.depositAddress))
                                    Toast.makeText(context, "Deposit address copied", Toast.LENGTH_SHORT).show()
                                }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(10.dp)
                            ) {
                                Text(
                                    text = invoice.depositAddress,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    Icons.Outlined.ContentCopy,
                                    contentDescription = "Copy address",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Received: ${formatGrains(invoice.receivedGrains)} / ${formatGrains(invoice.requiredGrains)} · 0-conf mempool unlocks access immediately.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onCheckStatus,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Check Payment Status")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ForumNewTopicDialog(
    categories: List<Nip7D.ForumCategory>,
    initialCategorySlug: String?,
    blossomEnabled: Boolean,
    forumViewModel: ForumViewModel? = null,
    eventRepo: EventRepository? = null,
    onDismiss: () -> Unit,
    onUploadMedia: suspend (ByteArray, String) -> Result<String>,
    onPublish: suspend (title: String, categorySlug: String, content: String) -> Result<Nip7D.ForumTopic>,
    onTopicCreated: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedSlug by remember {
        mutableStateOf(
            initialCategorySlug?.takeIf { s -> categories.any { it.slug == s } }
                ?: categories.firstOrNull()?.slug
                ?: "general-discussion"
        )
    }
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf(TextFieldValue("")) }
    var bodyMentions by remember { mutableStateOf<List<ForumTrackedMention>>(emptyList()) }
    var submitting by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val forumMemberPubkeys = forumViewModel?.forumMemberPubkeys?.collectAsState()?.value ?: emptySet()
    val postCountByAuthor = forumViewModel?.postCountByAuthor?.collectAsState()?.value ?: emptyMap()
    val profileVersion = eventRepo?.profileVersion?.collectAsState()?.value ?: 0
    val mentionTrigger = remember(body) { ForumMentionHelper.detectTrigger(body) }
    val mentionCandidates = remember(mentionTrigger, forumMemberPubkeys, postCountByAuthor, profileVersion) {
        val trigger = mentionTrigger ?: return@remember emptyList()
        forumViewModel?.searchMentionCandidates(query = trigger.query).orEmpty()
    }

    val mediaPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            uploading = true
            error = null
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Could not read selected file.")
                val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
                onUploadMedia(bytes, mime)
                    .onSuccess { url ->
                        val cur = body.text
                        val nextText = if (cur.isBlank()) url else "${cur.trimEnd()}\n\n$url"
                        bodyMentions = ForumMentionHelper.shiftMentions(cur, nextText, bodyMentions)
                        body = TextFieldValue(nextText, TextRange(nextText.length))
                    }
                    .onFailure { err ->
                        error = err.message ?: "Media upload failed."
                    }
            } catch (e: Exception) {
                error = e.message ?: "Media upload failed."
            } finally {
                uploading = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text("New Forum Topic") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Board",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    categories.forEach { cat ->
                        FilterChip(
                            selected = selectedSlug == cat.slug,
                            onClick = { selectedSlug = cat.slug },
                            label = { Text(cat.name, maxLines = 1) }
                        )
                    }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; error = null },
                    label = { Text("Title") },
                    singleLine = true,
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth()
                )
                if (mentionTrigger != null && mentionCandidates.isNotEmpty()) {
                    ForumMentionDropdown(
                        candidates = mentionCandidates,
                        query = mentionTrigger.query,
                        onSelect = { candidate ->
                            val (nextValue, nextMentions) = ForumMentionHelper.insertMention(
                                value = body,
                                triggerStart = mentionTrigger.startIndex,
                                displayName = candidate.profile?.displayString,
                                pubkey = candidate.pubkey,
                                mentions = bodyMentions
                            )
                            body = nextValue
                            bodyMentions = nextMentions
                        }
                    )
                }
                OutlinedTextField(
                    value = body,
                    onValueChange = { next ->
                        bodyMentions = ForumMentionHelper.shiftMentions(body.text, next.text, bodyMentions)
                        body = next
                        error = null
                    },
                    label = { Text("Discussion body") },
                    placeholder = { Text("Type @ to mention a member…") },
                    minLines = 4,
                    maxLines = 8,
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth()
                )
                if (blossomEnabled) {
                    OutlinedButton(
                        onClick = {
                            mediaPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        },
                        enabled = !submitting && !uploading
                    ) {
                        if (uploading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Uploading…")
                        } else {
                            Icon(Icons.Outlined.AttachFile, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Attach Image / Video")
                        }
                    }
                }
                if (error != null) {
                    Text(
                        text = error!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !submitting && !uploading && title.isNotBlank() && body.text.isNotBlank(),
                onClick = {
                    val resolvedBody = ForumMentionHelper.materializeMentions(body.text, bodyMentions)
                    scope.launch {
                        submitting = true
                        error = null
                        onPublish(title, selectedSlug, resolvedBody)
                            .onSuccess { topic ->
                                submitting = false
                                onDismiss()
                                onTopicCreated(topic.id)
                            }
                            .onFailure { err ->
                                submitting = false
                                error = err.message ?: "Failed to publish topic."
                            }
                    }
                }
            ) {
                Text(if (submitting) "Publishing…" else "Publish")
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss) {
                Text(stringResource(R.string.btn_cancel))
            }
        }
    )
}

@Composable
private fun ForumServerSettingsDialog(
    currentUrl: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var url by remember { mutableStateOf(currentUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Forum Server") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Enter a Scruple Talk forum server URL.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Server URL") },
                    placeholder = { Text(ForumApiClient.DEFAULT_BASE_URL) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (url.trim() != ForumApiClient.DEFAULT_BASE_URL) {
                    TextButton(onClick = { url = ForumApiClient.DEFAULT_BASE_URL }) {
                        Text("Reset to talk.scruple.money")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(url) }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.btn_cancel))
            }
        }
    )
}

internal fun formatForumRelativeTime(epochSeconds: Long): String {
    if (epochSeconds <= 0L) return ""
    val now = System.currentTimeMillis() / 1000L
    val diff = (now - epochSeconds).coerceAtLeast(0L)
    return when {
        diff < 60 -> "now"
        diff < 3600 -> "${diff / 60}m"
        diff < 86400 -> "${diff / 3600}h"
        diff < 604800 -> "${diff / 86400}d"
        else -> {
            val fmt = java.text.SimpleDateFormat("MMM d", java.util.Locale.US)
            fmt.format(java.util.Date(epochSeconds * 1000L))
        }
    }
}

private fun generateQrBitmap(content: String, sizePx: Int): Bitmap? {
    return try {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE
            }
        }
        Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    } catch (_: Exception) {
        null
    }
}
