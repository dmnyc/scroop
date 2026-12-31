@file:OptIn(ExperimentalMaterial3Api::class)

package com.scroop.app.ui.screen

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.scroop.app.R
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.scroop.app.repo.EventRepository
import com.scroop.app.repo.ScrupleBalanceUnit
import com.scroop.app.repo.scruple.HiddenEcash
import com.scroop.app.repo.scruple.MintClaimFailureKind
import com.scroop.app.repo.scruple.ScrupleRepository
import com.scroop.app.repo.scruple.ScrupleRestoreReport
import com.scroop.app.repo.scruple.ScrupleRestoreState
import com.scroop.app.repo.scruple.SentTokenState
import com.scroop.app.repo.scruple.TipRestoreProgress
import com.scroop.app.repo.scruple.formatTipRestoreProgress
import com.scroop.app.repo.scruple.ScrupleTx
import com.scroop.app.repo.scruple.ScrupleTxKind
import com.scroop.app.repo.scruple.formatGrains
import com.scroop.app.repo.scruple.formatMintErrorForUser
import com.scroop.app.repo.scruple.formatRestoreSummaryMessage
import com.scroop.app.repo.scruple.guardianHosts
import com.scroop.app.repo.scruple.isAlreadySpent
import com.scroop.app.repo.scruple.isPendingForUi
import com.scroop.app.repo.scruple.joinResultMessage
import com.scroop.app.repo.scruple.normalizeGuardianUrl
import com.scroop.app.repo.scruple.normalizeMnemonicWords
import com.scroop.app.ui.component.EmojiLibrarySheet
import com.scroop.app.ui.component.NsecPasteGuard
import com.scroop.app.ui.component.ScrupleGreen
import com.scroop.app.ui.component.ScrupleGreenBright
import com.scroop.app.ui.component.ScrupleSeedQrExport
import com.scroop.app.ui.component.ScrupleSeedQrScanDialog
import com.scroop.app.ui.component.SecureWindowEffect
import com.scroop.app.ui.component.SyncingBalance
import com.scroop.app.ui.component.rememberProfile
import com.scroop.app.ui.theme.WispThemeColors
import com.scroop.app.ui.theme.wispSwitchColors
import com.scroop.app.viewmodel.WalletState
import com.scroop.app.viewmodel.WalletViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import money.scruple.ecash.Grains
import money.scruple.ecash.MintProgress
import money.scruple.ecash.MintQuote
import money.scruple.ecash.MintQuoteState

/**
 * The Scruple eCash wallet screen — balance, bearer-token send/receive, L1 deposits
 * (mint) and withdrawals (melt), federations, and the 24-word backup. Rendered by
 * [WalletScreen] when the Scruple tab is selected; talks to the SDK through
 * [WalletViewModel.scrupleRepo] directly so Bitcoin (Spark/NWC) can remain connected
 * simultaneously without sharing page stack or state.
 */
@Composable
fun ScrupleWalletScreen(
    viewModel: WalletViewModel,
    onBack: () -> Unit,
    onProfileClick: (String) -> Unit = {},
    onPostToNostr: (String) -> Unit = {},
    switcherBar: @Composable () -> Unit = {}
) {
    val repo = viewModel.scrupleRepo ?: return
    val scrupleEnabled by viewModel.scrupleEnabled.collectAsState()
    val scrupleState by viewModel.scrupleWalletState.collectAsState()
    val snapshot by repo.snapshot.collectAsState()
    val isCheckingPending by repo.isCheckingPending.collectAsState()
    val blockedMintQuotes by repo.blockedMintQuotes.collectAsState()
    val walletExists by repo.walletExists.collectAsState()
    val history by repo.transactions.collectAsState()
    val backupMnemonic by viewModel.scrupleBackupMnemonic.collectAsState()
    val restoreState by viewModel.scrupleRestoreState.collectAsState()
    val restoreReport by viewModel.scrupleRestoreReport.collectAsState()
    val tipRestoreProgress by viewModel.scrupleTipRestoreProgress.collectAsState()
    var page by rememberSaveable { mutableStateOf("home") }
    var sentTokenId by rememberSaveable { mutableStateOf<String?>(null) }
    var sentTokenParent by rememberSaveable { mutableStateOf("home") }
    val onSentToken: (String) -> Unit = {
        sentTokenId = it
        sentTokenParent = page
        page = "token"
    }
    val parentOf: (String) -> String = { if (it == "token") sentTokenParent else scrupleParentPage(it) }
    // Learn of claims while the wallet is on screen.
    val awaitingClaim = snapshot != null && history.any { it.tokenState == SentTokenState.UNCLAIMED }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(awaitingClaim, lifecycleOwner) {
        if (awaitingClaim) lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                repo.refreshSentTokens()
                delay(30_000)
            }
        }
    }
    val context = LocalContext.current
    val pubkey = viewModel.keyRepo.getPubkeyHex()
    val prefs = remember { context.getSharedPreferences("wisp_settings", Context.MODE_PRIVATE) }
    var balanceUnit by remember(pubkey) { mutableStateOf(ScrupleBalanceUnit.read(prefs, pubkey)) }
    val toggleUnit = {
        balanceUnit = balanceUnit.next()
        ScrupleBalanceUnit.write(prefs, pubkey, balanceUnit)
    }

    // Return to the connected wallet home as soon as a 24-word restore finishes.
    LaunchedEffect(restoreState) {
        if (restoreState is ScrupleRestoreState.Success) {
            page = "home"
            viewModel.clearScrupleRestoreState()
        }
    }

    // A freshly created wallet must show its phrase once before anything else.
    val mnemonic = backupMnemonic
    if (mnemonic != null) {
        ScrupleBackupContent(
            mnemonic = mnemonic,
            onConfirm = { viewModel.acknowledgeScrupleBackup() }
        )
        return
    }

    if (page == "restore") {
        // A relay search can hold a decrypted phrase; drop it however this page is left.
        DisposableEffect(Unit) {
            onDispose { viewModel.resetScrupleRelayRestore() }
        }
        val isRestoring = restoreState is ScrupleRestoreState.Restoring
        // As it was on arrival: a restore creates the wallet partway through, and warning about
        // that one would look like something went wrong.
        val hasExistingWallet = rememberSaveable(pubkey) { walletExists }
        val restoreScroll = rememberScrollState()
        LaunchedEffect(isRestoring) { if (isRestoring) restoreScroll.animateScrollTo(0) }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Image(
                                painter = painterResource(R.drawable.ic_scruple_logo),
                                contentDescription = "Scruple",
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Restore eCash wallet", fontWeight = FontWeight.SemiBold)
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                if (!isRestoring) {
                                    viewModel.clearScrupleRestoreState()
                                    // Before setup there is no Settings page to return to.
                                    page = if (scrupleEnabled) parentOf(page) else "home"
                                }
                            },
                            enabled = !isRestoring
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp)
                    .verticalScroll(restoreScroll)
            ) {
                (restoreState as? ScrupleRestoreState.Restoring)?.let { ScrupleRestoreProgress(it.statusMessage) }
                ScrupleRelayRestoreSection(
                    status = viewModel.scrupleRelayRestoreStatus.collectAsState().value,
                    hasExistingWallet = hasExistingWallet,
                    currentBalanceGrains = snapshot?.totalUnspent?.value ?: 0L,
                    enabled = !isRestoring,
                    onSearch = { viewModel.searchScrupleRelayBackup() },
                    onSelect = { viewModel.selectScrupleRelayBackup(it) },
                    onRestore = { viewModel.restoreScrupleWallet(it) }
                )
                ScrupleRestoreContent(
                    hasExistingWallet = hasExistingWallet,
                    currentBalanceGrains = snapshot?.totalUnspent?.value ?: 0L,
                    restoreState = restoreState,
                    onClearError = { viewModel.clearScrupleRestoreState() },
                    onRestore = { phrase, customUrls ->
                        viewModel.restoreScrupleWallet(phrase, customUrls)
                    }
                )
                Spacer(Modifier.height(32.dp))
            }
        }
        return
    }

    LaunchedEffect(scrupleEnabled) {
        if (scrupleEnabled && !repo.isConnected.value) {
            viewModel.refreshScrupleState()
        }
    }

    // Opening can wait for an old wallet to close, and isn't enabled until then.
    val isOpening = scrupleState is WalletState.Connecting
    if ((!scrupleEnabled && !isOpening) || scrupleState is WalletState.NotConnected) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 16.dp)
        ) {
            switcherBar()
            ScrupleSetupContent(
                hasExistingWallet = walletExists,
                onCreateOrOpen = { viewModel.createScrupleWallet() },
                onRestore = {
                    viewModel.clearScrupleRestoreState()
                    page = "restore"
                }
            )
        }
        return
    }

    when (val state = scrupleState) {
        is WalletState.Error -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp)
            ) {
                switcherBar()
                ScrupleErrorBody(
                    message = state.message,
                    onRetry = { viewModel.refreshScrupleState() },
                    onDisconnect = { viewModel.disconnectScrupleWallet() }
                )
            }
            return
        }
        WalletState.Connecting -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp)
            ) {
                switcherBar()
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = WheatGold)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Opening Scruple wallet…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            return
        }
        else -> Unit
    }

    val pendingMints = snapshot?.pendingMints
        ?.filter { it.isPendingForUi() }
        ?.sortedByDescending { it.expiryUnix }
        ?: emptyList()

    if (page == "home") {
        val scope = rememberCoroutineScope()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 16.dp)
        ) {
            switcherBar()
            ScrupleHomeHeader(
                onRefresh = {
                    scope.launch { repo.refresh() }
                    scope.launch { repo.refreshSentTokens() }
                    repo.triggerPendingCheck(force = true)
                },
                onSettings = { page = "settings" }
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                ScrupleHomeContent(
                    repo = repo,
                    balanceUnit = balanceUnit,
                    onToggleUnit = toggleUnit,
                    balanceGrains = snapshot?.totalUnspent?.value,
                    pendingSendGrains = snapshot?.totalPendingSend?.value ?: 0L,
                    pendingMeltGrains = snapshot?.totalPendingMelt?.value ?: 0L,
                    pendingMints = pendingMints,
                    blockedMintQuotes = blockedMintQuotes,
                    federationCount = snapshot?.federations?.size ?: 0,
                    history = history,
                    eventRepo = viewModel.eventRepo,
                    onProfileClick = onProfileClick,
                    restoreReport = restoreReport,
                    tipRestoreProgress = tipRestoreProgress,
                    onDismissRestoreReport = { viewModel.dismissScrupleRestoreReport() },
                    onSend = { page = "send" },
                    onReceive = { page = "receive" },
                    onOnChain = { page = "onchain" },
                    onHistory = { page = "history" },
                    onSentToken = onSentToken
                )
                Spacer(Modifier.height(32.dp))
            }
        }
        return
    }

    val titles = mapOf(
        "send" to "Send eCash",
        "receive" to "Receive",
        "onchain" to "On-chain funds",
        "deposit" to "Deposit from L1",
        "withdraw" to "Withdraw to L1",
        "federations" to "Federations",
        "history" to "History",
        "token" to stringResource(R.string.scruple_sent_token),
        "showbackup" to "Recovery phrase",
        "relaybackup" to "Relay backup",
        "settings" to "Settings",
        "delete" to "Delete wallet"
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(R.drawable.ic_scruple_logo),
                            contentDescription = "Scruple",
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(titles[page] ?: "Scruple", fontWeight = FontWeight.SemiBold)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { page = parentOf(page) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        if (page == "delete") {
            var confirmText by remember { mutableStateOf("") }
            DeleteWalletConfirmContent(
                confirmText = confirmText,
                onConfirmTextChange = { confirmText = it },
                onDelete = {
                    page = "home"
                    viewModel.deleteScrupleWallet()
                    Toast.makeText(context, "Wallet removed", Toast.LENGTH_SHORT).show()
                },
                onCancel = { page = "settings" },
                note = listOfNotNull(
                    "Your Bitcoin wallet will not be affected.",
                    history.filter { it.kind == ScrupleTxKind.SENT && it.tokenState == SentTokenState.UNCLAIMED }
                        .sumOf { it.amountGrains }.takeIf { it > 0L }
                        ?.let { stringResource(R.string.scruple_token_delete_note, formatGrains(it)) }
                ).joinToString(" "),
                modifier = Modifier.padding(padding)
            )
            return@Scaffold
        }
        // Each page keeps its own scroll position.
        val scrollState = key(page) { rememberScrollState() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(scrollState)
        ) {
            when (page) {
                "settings" -> ScrupleSettingsContent(
                    onFederations = { page = "federations" },
                    onShowBackup = { page = "showbackup" },
                    onRelayBackup = { page = "relaybackup" },
                    onRestore = {
                        viewModel.clearScrupleRestoreState()
                        page = "restore"
                    },
                    onDisconnect = {
                        page = "home"
                        viewModel.disconnectScrupleWallet()
                    },
                    onDelete = { page = "delete" }
                )
                "send" -> ScrupleSendContent(repo, onPostToNostr)
                "receive" -> ScrupleReceiveContent(repo, onDone = { page = "home" })
                "onchain" -> ScrupleOnChainContent(
                    repo = repo,
                    balanceUnit = balanceUnit,
                    onToggleUnit = toggleUnit,
                    pendingMints = pendingMints,
                    blockedMintQuotes = blockedMintQuotes,
                    isCheckingPending = isCheckingPending,
                    onDeposit = { page = "deposit" },
                    onWithdraw = { page = "withdraw" }
                )
                "deposit" -> ScrupleDepositContent(repo)
                "withdraw" -> ScrupleWithdrawContent(repo)
                "federations" -> ScrupleFederationsContent(repo, onFederationJoined = { viewModel.republishScrupleProfile() })
                "history" -> ScrupleHistoryContent(history, viewModel.eventRepo, balanceUnit, onProfileClick, onSentToken)
                "token" -> SentTokenContent(
                    repo = repo,
                    tx = history.firstOrNull { it.id == sentTokenId },
                    onPostToNostr = onPostToNostr,
                    onDone = { page = sentTokenParent }
                )
                "showbackup" -> ScrupleShowBackupContent(repo)
                "relaybackup" -> ScrupleRelayBackupContent(viewModel)
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun ScrupleSetupContent(
    hasExistingWallet: Boolean,
    onCreateOrOpen: () -> Unit,
    onRestore: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Spacer(Modifier.weight(1f))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painter = painterResource(R.drawable.ic_scruple_logo),
                contentDescription = "Scruple",
                modifier = Modifier.size(56.dp)
            )
            Spacer(Modifier.height(16.dp))
            Text(
                if (hasExistingWallet) "Reconnect Scruple wallet" else "Set up Scruple eCash",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (hasExistingWallet) {
                    "Your Scruple wallet is saved on this device. Reopen it to send and receive Scruple tips alongside your Bitcoin wallet."
                } else {
                    "Zero-config Chaumian eCash for instant Nostr tips. Runs alongside your Bitcoin wallet."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp)
            )
        }
        Spacer(Modifier.weight(2f))
        Button(
            onClick = onCreateOrOpen,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = WheatGold,
                contentColor = Color.Black
            )
        ) {
            Text(
                if (hasExistingWallet) "Open Scruple wallet" else "Create Scruple wallet",
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyLarge
            )
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = onRestore,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(
                "Restore wallet",
                fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.bodyLarge
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ScrupleErrorBody(
    message: String,
    onRetry: () -> Unit,
    onDisconnect: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(R.drawable.ic_scruple_logo),
            contentDescription = "Scruple",
            modifier = Modifier.size(44.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onRetry,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = WheatGold,
                contentColor = Color.Black
            )
        ) { Text("Retry", fontWeight = FontWeight.SemiBold) }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onDisconnect) {
            Text("Disconnect Scruple")
        }
    }
}

private val WheatGold = ScrupleGreen
private val WheatGoldDark = ScrupleGreenBright

/**
 * Post-claim celebration: a wheat glyph pops in over a gold halo with a
 * springy overshoot, then calls [onDone] (back to the wallet home) after a
 * beat so the user registers the amount.
 */
@Composable
private fun ClaimSuccessView(amountGrains: Long, onDone: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val scale = remember { Animatable(0.2f) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        visible = true
        scale.animateTo(1f, spring(dampingRatio = 0.35f, stiffness = 500f))
        delay(1600L)
        onDone()
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 72.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(150.dp)
                    .graphicsLayer {
                        scaleX = scale.value * 1.1f
                        scaleY = scale.value * 1.1f
                        alpha = if (visible) 1f else 0f
                    }
                    .background(WheatGold.copy(alpha = 0.16f), CircleShape)
            )
            Image(
                painter = painterResource(R.drawable.ic_scruple_logo),
                contentDescription = "Scruple",
                modifier = Modifier
                    .size(92.dp)
                    .graphicsLayer {
                        scaleX = scale.value
                        scaleY = scale.value
                        alpha = if (visible) 1f else 0f
                    }
            )
        }
        Spacer(Modifier.height(28.dp))
        Text(
            "Claimed!",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(6.dp))
        Text(
            formatGrains(amountGrains),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = WheatGoldDark
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Adding to your balance",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------------------------------------------------------------------
// Home
// ---------------------------------------------------------------------------

/** Large balance with its unit below. Tapping switches between grains and scruples. */
@Composable
private fun ScrupleBalance(grains: Long, unit: ScrupleBalanceUnit, onToggle: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            // No ripple: it would draw a rectangle behind the number.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "Switch between grains and scruples",
                onClick = onToggle
            )
    ) {
        BalanceAmountText(unit.formatAmount(grains))
        Spacer(Modifier.height(4.dp))
        Text(
            unit.label(grains),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** Balance number at the Bitcoin wallet's size, shrunk only when it would not fit on one line. */
@Composable
private fun BalanceAmountText(amount: String) {
    val style = MaterialTheme.typography.displayLarge
    var scale by remember(amount) { mutableFloatStateOf(1f) }
    Text(
        amount,
        style = style,
        fontSize = style.fontSize * scale,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        softWrap = false,
        onTextLayout = { if (it.didOverflowWidth && scale > 0.3f) scale *= 0.9f }
    )
}

@Composable
private fun ScrupleHomeContent(
    repo: ScrupleRepository,
    balanceUnit: ScrupleBalanceUnit,
    onToggleUnit: () -> Unit,
    /** Null until the wallet has loaded. */
    balanceGrains: Long?,
    pendingSendGrains: Long,
    pendingMeltGrains: Long,
    pendingMints: List<MintQuote>,
    blockedMintQuotes: Map<String, MintClaimFailureKind>,
    federationCount: Int,
    history: List<ScrupleTx>,
    eventRepo: EventRepository?,
    onProfileClick: (String) -> Unit,
    restoreReport: ScrupleRestoreReport?,
    tipRestoreProgress: TipRestoreProgress?,
    onDismissRestoreReport: () -> Unit,
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onOnChain: () -> Unit,
    onHistory: () -> Unit,
    onSentToken: (String) -> Unit
) {
    LaunchedEffect(Unit) {
        repo.refresh()
        repo.triggerPendingCheck()
    }

    Spacer(Modifier.height(8.dp))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant,
                RoundedCornerShape(20.dp)
            )
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (balanceGrains == null) {
            SyncingBalance()
        } else {
            ScrupleBalance(balanceGrains, balanceUnit, onToggleUnit)
            val onChainGrains = onChainGrains(pendingMints)
            Spacer(Modifier.height(4.dp))
            Text(
                "${balanceUnit.formatAmount(onChainGrains)} ${balanceUnit.label(onChainGrains)} on-chain",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (pendingSendGrains > 0 || pendingMeltGrains > 0) {
                Spacer(Modifier.height(4.dp))
                val pendingGrains = pendingSendGrains + pendingMeltGrains
                Text(
                    "${balanceUnit.formatAmount(pendingGrains)} ${balanceUnit.label(pendingGrains)} pending",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (federationCount == 0) "No federation joined"
                else "$federationCount federation${if (federationCount == 1) "" else "s"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (tipRestoreProgress != null) {
        Spacer(Modifier.height(14.dp))
        RestoreProgressCard(
            title = "Restoring your tip history",
            status = formatTipRestoreProgress(tipRestoreProgress),
            note = "Your balance is ready to use. Keep Scroop open to finish the history."
        )
    }

    if (restoreReport != null) {
        Spacer(Modifier.height(14.dp))
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = WheatGold.copy(alpha = 0.14f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Wallet restored",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismissRestoreReport) {
                        Text("Dismiss", color = WheatGoldDark)
                    }
                }
                Text(
                    formatRestoreSummaryMessage(restoreReport),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (restoreReport.failedFederations.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Could not scan ${restoreReport.failedFederations.keys.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(20.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(40.dp, Alignment.CenterHorizontally)
    ) {
        WalletActionButton(
            icon = Icons.Default.ArrowUpward,
            label = stringResource(R.string.wallet_send),
            tint = WheatGold,
            onClick = onSend
        )
        WalletActionButton(
            icon = Icons.Default.ArrowDownward,
            label = stringResource(R.string.wallet_receive),
            tint = WheatGold,
            onClick = onReceive
        )
    }

    Spacer(Modifier.height(20.dp))
    ScrupleSettingsRow(
        "On-chain funds",
        onChainSummary(
            pending = pendingMints.size,
            blocked = pendingMints.count { it.quoteId in blockedMintQuotes }
        ),
        onClick = onOnChain
    )

    Spacer(Modifier.height(24.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onHistory)
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            stringResource(R.string.wallet_recent).uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.wallet_view_all),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Default.KeyboardArrowUp,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
    if (history.isEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text(
            "No transactions yet. Sent, claimed, tipped, deposited and withdrawn eCash will show up here.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        history.take(5).forEach { tx ->
            ScrupleTxRow(tx, eventRepo, balanceUnit, onProfileClick, onSentToken, horizontalPadding = 16.dp)
        }
    }
}

// ---------------------------------------------------------------------------
// On-chain funds
// ---------------------------------------------------------------------------

/**
 * Deposits seen on L1 but not yet credited as eCash. The wallet holds no other
 * on-chain funds, so this is 0 unless a deposit is on its way.
 */
internal fun onChainGrains(quotes: List<MintQuote>): Long =
    quotes.filter { isOnChain(it.state) }.sumOf { it.amount.value }

/** An unpaid quote has no coins behind it yet, and an issued one is already eCash. */
internal fun isOnChain(state: MintQuoteState): Boolean =
    state == MintQuoteState.SEEN_MEMPOOL || state == MintQuoteState.PAID

/** Home row subtitle: says so when a deposit is waiting or stuck, since the list is a page away. */
internal fun onChainSummary(pending: Int, blocked: Int): String = when {
    blocked == 1 -> "1 deposit needs attention"
    blocked > 1 -> "$blocked deposits need attention"
    pending == 1 -> "1 pending deposit"
    pending > 1 -> "$pending pending deposits"
    else -> "Deposit from or withdraw to L1"
}

@Composable
private fun ScrupleOnChainContent(
    repo: ScrupleRepository,
    balanceUnit: ScrupleBalanceUnit,
    onToggleUnit: () -> Unit,
    pendingMints: List<MintQuote>,
    blockedMintQuotes: Map<String, MintClaimFailureKind>,
    isCheckingPending: Boolean,
    onDeposit: () -> Unit,
    onWithdraw: () -> Unit
) {
    val scope = rememberCoroutineScope()

    val onChainGrains = onChainGrains(pendingMints)
    Spacer(Modifier.height(8.dp))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant,
                RoundedCornerShape(20.dp)
            )
            .padding(24.dp)
    ) {
        ScrupleBalance(onChainGrains, balanceUnit, onToggleUnit)
    }
    Spacer(Modifier.height(12.dp))
    ScrupleSettingsRow("Deposit", "Turn on-chain Scruple into eCash", onClick = onDeposit)
    ScrupleSettingsRow("Withdraw", "Send eCash to an on-chain Scruple address", onClick = onWithdraw)

    if (pendingMints.isNotEmpty()) {
        Spacer(Modifier.height(20.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Pending deposits",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            if (isCheckingPending) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = WheatGold)
            } else {
                TextButton(
                    onClick = { scope.launch { repo.checkPendingDepositsNow(pollQuoteStates = true) } }
                ) {
                    Text("Check now", color = WheatGoldDark)
                }
            }
        }
        pendingMints.forEach { quote ->
            val failure = blockedMintQuotes[quote.quoteId]
            Surface(
                onClick = onDeposit,
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                formatGrains(quote.amount.value),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                mintQuoteStatusLabel(quote, failure),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (failure != null) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            "View",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = WheatGoldDark
                        )
                    }
                    if (failure != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            failure.userMessage(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Settings
// ---------------------------------------------------------------------------

/** Where the back arrow goes: a page returns to the one that opened it, the rest go home. */
internal fun scrupleParentPage(page: String): String = when (page) {
    "federations", "showbackup", "relaybackup", "restore", "delete" -> "settings"
    "deposit", "withdraw" -> "onchain"
    else -> "home"
}

/** Same header as the Bitcoin wallet: brand on the left, refresh and settings on the right. */
@Composable
private fun ScrupleHomeHeader(onRefresh: () -> Unit, onSettings: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.ic_scruple_logo),
                contentDescription = null,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "Scruple eCash",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Row {
            IconButton(onClick = onRefresh) {
                Icon(
                    Icons.Default.Refresh,
                    contentDescription = stringResource(R.string.cd_refresh_balance),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onSettings) {
                Icon(
                    painterResource(R.drawable.ic_sliders),
                    contentDescription = "Settings",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ScrupleSettingsContent(
    onFederations: () -> Unit,
    onShowBackup: () -> Unit,
    onRelayBackup: () -> Unit,
    onRestore: () -> Unit,
    onDisconnect: () -> Unit,
    onDelete: () -> Unit
) {
    ScrupleSettingsHeading("Mints")
    ScrupleSettingsRow("Federations", "Join or inspect mints", onClick = onFederations)

    ScrupleSettingsHeading("Security")
    ScrupleSettingsRow("Recovery phrase", "Show your 24-word backup", onClick = onShowBackup)
    ScrupleSettingsRow(
        "Backup to Nostr relays",
        "Optional encrypted copy of your recovery phrase",
        onClick = onRelayBackup
    )
    ScrupleSettingsRow(
        "Restore wallet",
        "Recover balance and history from 24 words or a relay backup",
        onClick = onRestore
    )

    ScrupleSettingsHeading("Connection")
    ScrupleSettingsRow(
        "Disconnect Scruple",
        "Close wallet (keeps data on device)",
        onClick = onDisconnect
    )

    Spacer(Modifier.height(32.dp))
    Button(
        onClick = onDelete,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFFD32F2F),
            contentColor = Color.White
        )
    ) {
        Text("Delete Wallet")
    }
}

@Composable
private fun ScrupleSettingsHeading(text: String) {
    Spacer(Modifier.height(24.dp))
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(Modifier.height(8.dp))
}

// ---------------------------------------------------------------------------
// Transaction history
// ---------------------------------------------------------------------------

private fun ScrupleTxKind.label(): String = when (this) {
    ScrupleTxKind.SENT -> "Sent"
    ScrupleTxKind.RECEIVED -> "Received"
    ScrupleTxKind.DEPOSIT -> "L1 deposit"
    ScrupleTxKind.WITHDRAW -> "Withdrawal"
    ScrupleTxKind.TIP_SENT -> "Tip sent"
    ScrupleTxKind.TIP_RECEIVED -> "Tip received"
    ScrupleTxKind.RESTORED -> "Restored from mint"
}

private fun SentTokenState.label(): Int = when (this) {
    SentTokenState.UNCLAIMED -> R.string.scruple_token_unclaimed
    SentTokenState.CLAIMED -> R.string.scruple_token_claimed
    SentTokenState.TAKEN_BACK -> R.string.scruple_token_taken_back
}

private fun relativeTime(timestampSec: Long): String {
    if (timestampSec <= 0L) return "Recovered from mint"
    val delta = System.currentTimeMillis() / 1000 - timestampSec
    return when {
        delta < 60 -> "just now"
        delta < 3600 -> "${delta / 60}m ago"
        delta < 86400 -> "${delta / 3600}h ago"
        delta < 604800 -> "${delta / 86400}d ago"
        else -> java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault())
            .format(java.util.Date(timestampSec * 1000))
    }
}

/** Same layout as the Bitcoin wallet's transaction row. */
@Composable
internal fun ScrupleTxRow(
    tx: ScrupleTx,
    eventRepo: EventRepository?,
    unit: ScrupleBalanceUnit,
    onProfileClick: (String) -> Unit,
    onSentToken: (String) -> Unit = {},
    horizontalPadding: Dp = 0.dp
) {
    val incoming = tx.kind.incoming
    val unclaimed = tx.tokenState == SentTokenState.UNCLAIMED
    val amountColor = when {
        incoming -> Color(0xFF2E7D32)
        // Not gone yet, or not gone after all.
        unclaimed || tx.tokenState == SentTokenState.TAKEN_BACK -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    // Tips carry the other party's Nostr pubkey; resolve their profile (fetched
    // on demand, recomposed when it arrives) so history reads like a conversation.
    val profile = rememberProfile(eventRepo, tx.counterpartyPubkey)
    val profileTap = tx.counterpartyPubkey?.takeIf { it.isNotBlank() }
        ?.let { pubkey -> Modifier.clickable { onProfileClick(pubkey) } }
        ?: if (unclaimed && tx.kind == ScrupleTxKind.SENT) Modifier.clickable { onSentToken(tx.id) } else Modifier
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(profileTap)
            .padding(horizontal = horizontalPadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val picture = profile?.picture
        if (!picture.isNullOrBlank()) {
            AsyncImage(
                model = picture,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(40.dp).clip(CircleShape)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(amountColor.copy(alpha = 0.1f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    when {
                        incoming -> Icons.Default.ArrowDownward
                        unclaimed -> Icons.Default.Schedule
                        tx.tokenState == SentTokenState.TAKEN_BACK -> Icons.AutoMirrored.Filled.Undo
                        else -> Icons.Default.ArrowUpward
                    },
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = amountColor
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                profile?.displayString ?: tx.kind.label(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            val detail = listOfNotNull(
                tx.kind.label().takeIf { profile != null },
                tx.tokenState?.let { stringResource(it.label()) },
                relativeTime(tx.timestampSec),
                tx.memo.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            (if (incoming) "+" else "-") + unit.formatAmount(tx.amountGrains),
            style = MaterialTheme.typography.titleMedium,
            color = amountColor
        )
        Spacer(Modifier.width(4.dp))
        Text(
            unit.label(tx.amountGrains),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ScrupleHistoryContent(
    history: List<ScrupleTx>,
    eventRepo: EventRepository?,
    unit: ScrupleBalanceUnit,
    onProfileClick: (String) -> Unit,
    onSentToken: (String) -> Unit
) {
    Spacer(Modifier.height(8.dp))
    if (history.isEmpty()) {
        Text(
            "No transactions yet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        Text(
            "Wallet activity, newest first.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        history.forEach { tx ->
            ScrupleTxRow(tx, eventRepo, unit, onProfileClick, onSentToken)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun ScrupleSettingsRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Send — bearer token
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleSendContent(repo: ScrupleRepository, onPostToNostr: (String) -> Unit) {
    val scope = rememberCoroutineScope()

    var amountText by rememberSaveable { mutableStateOf("") }
    var memo by rememberSaveable { mutableStateOf("") }
    // Saved, so the token is still here after a trip to the post screen.
    var token by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val amountGrains = amountText.toLongOrNull()

    token?.let { created ->
        ScrupleTokenCreated(
            token = created,
            amountGrains = amountGrains ?: 0L,
            onPostToNostr = onPostToNostr
        ) {
            TextButton(onClick = {
                token = null
                amountText = ""
                memo = ""
            }) { Text("Create another") }
        }
        return
    }

    Spacer(Modifier.height(16.dp))
    Text(
        "Creates an `scashA…` ecash token worth the amount. Anyone holding the token can spend it — share it like cash.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = amountText,
        onValueChange = { amountText = it.filter { c -> c.isDigit() } },
        label = { Text("Amount (grains)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = memo,
        onValueChange = { memo = it },
        label = { Text("Memo (optional)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = {
            val amount = amountGrains ?: return@Button
            busy = true
            error = null
            scope.launch {
                try {
                    token = repo.send(Grains(amount), memo).token
                } catch (e: Exception) {
                    error = e.message ?: "Send failed"
                }
                busy = false
            }
        },
        enabled = !busy && (amountGrains ?: 0L) > 0L,
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = WheatGold,
            contentColor = Color.Black
        )
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.Black)
        else Text("Create token", fontWeight = FontWeight.SemiBold)
    }
}

/** A sent token that nobody has claimed yet, to share again or take back. */
@Composable
private fun SentTokenContent(
    repo: ScrupleRepository,
    tx: ScrupleTx?,
    onPostToNostr: (String) -> Unit,
    onDone: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var token by remember(tx?.id) { mutableStateOf<String?>(null) }
    var loaded by remember(tx?.id) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val takeBackFailed = stringResource(R.string.scruple_token_take_back_failed)
    LaunchedEffect(tx?.id) {
        token = tx?.let { repo.sentToken(it.id) }
        loaded = true
    }
    val saved = token
    val state = tx?.tokenState
    if (tx == null || (state != SentTokenState.UNCLAIMED && !busy) || (loaded && saved == null)) {
        Spacer(Modifier.height(16.dp))
        Text(
            when (state) {
                SentTokenState.CLAIMED -> stringResource(R.string.scruple_token_claimed_note)
                SentTokenState.TAKEN_BACK -> stringResource(R.string.scruple_token_taken_back_note)
                else -> stringResource(R.string.scruple_token_missing)
            },
            style = MaterialTheme.typography.bodyLarge
        )
        return
    }
    if (saved == null) return
    ScrupleTokenCreated(
        title = stringResource(R.string.scruple_token_unclaimed),
        token = saved,
        amountGrains = tx.amountGrains,
        onPostToNostr = onPostToNostr
    ) {
        SentTokenTakeBack(
            busy = busy,
            error = error,
            onTakeBack = {
                busy = true
                error = null
                scope.launch {
                    try {
                        repo.takeBackSentToken(tx.id)
                        repo.refresh()
                        onDone()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.message ?: takeBackFailed
                        // Someone claimed the token first, so show that instead.
                        if (isAlreadySpent(e)) repo.refreshSentTokens()
                    }
                    busy = false
                }
            }
        )
    }
}

@Composable
internal fun SentTokenTakeBack(busy: Boolean, error: String?, onTakeBack: () -> Unit) {
    OutlinedButton(
        onClick = onTakeBack,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth()
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        else Text(stringResource(R.string.scruple_token_take_back))
    }
    Spacer(Modifier.height(4.dp))
    Text(
        error ?: stringResource(R.string.scruple_token_take_back_note),
        style = MaterialTheme.typography.bodySmall,
        color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** A token to copy or share, either as text or hidden inside an emoji, with [actions] below. */
@Composable
internal fun ScrupleTokenCreated(
    token: String,
    amountGrains: Long,
    onPostToNostr: (String) -> Unit,
    title: String = "Token created",
    actions: @Composable () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var hideInEmoji by rememberSaveable(token) { mutableStateOf(false) }
    var emoji by rememberSaveable { mutableStateOf("\uD83C\uDF3E") }
    var choosingEmoji by remember { mutableStateOf(false) }
    var choosingShare by remember { mutableStateOf(false) }
    val shared = if (hideInEmoji) HiddenEcash.hide(token, emoji) else token
    val copy = { clipboard.setText(AnnotatedString(shared)) }

    Spacer(Modifier.height(16.dp))
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
    if (hideInEmoji) {
        Spacer(Modifier.height(12.dp))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(16.dp)
            ) {
                Text(emoji, fontSize = 64.sp, lineHeight = 76.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                Text(
                    formatGrains(amountGrains),
                    style = MaterialTheme.typography.headlineSmall,
                    color = WheatGoldDark,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = copy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WheatGold,
                        contentColor = Color.Black
                    )
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.scruple_token_copy_emoji))
                }
                TextButton(onClick = { choosingEmoji = true }) {
                    Text(stringResource(R.string.scruple_token_change_emoji))
                }
            }
        }
    } else {
        Spacer(Modifier.height(8.dp))
        Text(
            formatGrains(amountGrains),
            style = MaterialTheme.typography.headlineSmall,
            color = WheatGoldDark
        )
        Spacer(Modifier.height(12.dp))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                token,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(12.dp)
            )
        }
    }
    Spacer(Modifier.height(4.dp))
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = hideInEmoji, role = Role.Switch, onValueChange = { hideInEmoji = it })
            .padding(vertical = 8.dp)
    ) {
        Text(
            stringResource(R.string.scruple_token_hide_in_emoji),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Switch(checked = hideInEmoji, onCheckedChange = null, colors = wispSwitchColors())
    }
    if (hideInEmoji) {
        Text(
            stringResource(R.string.scruple_token_hide_in_emoji_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
    }
    Row(modifier = Modifier.fillMaxWidth()) {
        if (!hideInEmoji) {
            OutlinedButton(
                onClick = copy,
                modifier = Modifier.weight(1f)
            ) { Text("Copy") }
            Spacer(Modifier.width(12.dp))
        }
        Box(modifier = Modifier.weight(1f)) {
            Button(
                onClick = { choosingShare = true },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = WheatGold,
                    contentColor = Color.Black
                )
            ) { Text("Share") }
            DropdownMenu(
                expanded = choosingShare,
                onDismissRequest = { choosingShare = false },
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.scruple_token_share_nostr)) },
                    leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                    onClick = {
                        choosingShare = false
                        onPostToNostr(shared)
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.scruple_token_share_app)) },
                    leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) },
                    onClick = {
                        choosingShare = false
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, shared)
                        }
                        context.startActivity(Intent.createChooser(share, "Share token"))
                    }
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    actions()

    if (choosingEmoji) {
        EmojiLibrarySheet(
            currentEmojis = emptyList(),
            onAddEmojis = { picked -> picked.firstOrNull()?.takeIf { it.isNotBlank() }?.let { emoji = it } },
            onDismiss = { choosingEmoji = false }
        )
    }
}

// ---------------------------------------------------------------------------
// Receive — paste token / show scruple_pk
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleReceiveContent(repo: ScrupleRepository, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var tokenText by rememberSaveable { mutableStateOf("") }
    var claimedGrains by rememberSaveable { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }

    fun claim(raw: String) {
        busy = true
        error = null
        scope.launch {
            try {
                val token = repo.extractToken(raw)
                if (token == null) {
                    error = "No valid token found"
                } else {
                    val receipt = repo.receive(token)
                    claimedGrains = receipt.note.amount.value
                    tokenText = ""
                    repo.refresh()
                }
            } catch (e: Exception) {
                error = e.message ?: "Claim failed"
            }
            busy = false
        }
    }

    // Success takes over the page: animated wheat pop, then back to the
    // wallet home where the refreshed balance is already showing.
    claimedGrains?.let { grains ->
        ClaimSuccessView(amountGrains = grains, onDone = onDone)
        return
    }

    Spacer(Modifier.height(16.dp))
    Text(
        "Paste a `scashA…` token to claim it. Tokens sent to your Scruple key arrive automatically — you only need this for bearer tokens.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = tokenText,
        onValueChange = { tokenText = it },
        label = { Text("Token") },
        trailingIcon = {
            IconButton(onClick = { showScanner = true }, enabled = !busy) {
                Icon(
                    Icons.Default.QrCodeScanner,
                    contentDescription = "Scan QR code",
                    tint = WheatGoldDark
                )
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(120.dp)
    )
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = { claim(tokenText) },
        enabled = !busy && tokenText.isNotBlank(),
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = WheatGold,
            contentColor = Color.Black
        )
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.Black)
        else Text("Claim token", fontWeight = FontWeight.SemiBold)
    }

    if (showScanner) {
        // Same dialog pattern as the NWC connect scanner: a successful scan
        // claims the token immediately, no paste step needed.
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showScanner = false }
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "Scan token QR code",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(12.dp))
                    com.scroop.app.ui.component.QrScanner(
                        onResult = { value ->
                            showScanner = false
                            claim(value)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                        promptText = "Point the camera at a scash token QR code"
                    )
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { showScanner = false }) {
                        Text("Cancel")
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(28.dp))
    Text(
        "Your Scruple key",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(4.dp))
    Text(
        "People who know this key can tip you directly (published via your kind:10022 Scruple Tip configuration).",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(8.dp))
    val pk = repo.sqisignPubkeyHex ?: ""
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.weight(1f)
        ) {
            Text(
                pk,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(10.dp)
            )
        }
        Spacer(Modifier.width(8.dp))
        IconButton(onClick = { clipboard.setText(AnnotatedString(pk)) }) {
            Icon(Icons.Filled.ContentCopy, contentDescription = "Copy Scruple key")
        }
    }
}

// ---------------------------------------------------------------------------
// Deposit — mint quote from L1
// ---------------------------------------------------------------------------

private fun mintQuoteStatusLabel(
    quote: MintQuote,
    failure: MintClaimFailureKind? = null,
): String = when (failure) {
    MintClaimFailureKind.LEGACY_UNBOUND_QUOTE -> "Manual recovery required (pre-upgrade)"
    MintClaimFailureKind.MINT_AUTH_FAILED -> "Claim rejected — auth failed"
    null -> when (quote.state) {
        MintQuoteState.UNPAID -> "Waiting for L1 payment"
        MintQuoteState.SEEN_MEMPOOL -> if (quote.confirmations > 0) {
            "Confirming — ${quote.confirmations}/${quote.requiredConfirmations}"
        } else {
            "Seen in mempool on L1"
        }
        MintQuoteState.PAID -> "Confirmed — claiming…"
        MintQuoteState.ISSUED -> "Credited"
        MintQuoteState.EXPIRED -> "Expired"
        MintQuoteState.DOUBLE_SPEND_DETECTED -> "Rejected (double spend)"
    }
}

@Composable
private fun ScrupleDepositContent(repo: ScrupleRepository) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val snapshot by repo.snapshot.collectAsState()
    val isCheckingPending by repo.isCheckingPending.collectAsState()
    val blockedMintQuotes by repo.blockedMintQuotes.collectAsState()

    var amountText by rememberSaveable { mutableStateOf("") }
    var address by rememberSaveable { mutableStateOf<String?>(null) }
    var quoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var activeAmountGrains by rememberSaveable { mutableStateOf<Long?>(null) }
    var activeFederationId by rememberSaveable { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var checkError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val amountGrains = amountText.toLongOrNull()
    val pendingMints = snapshot?.pendingMints
        ?.filter { it.isPendingForUi() }
        ?.sortedByDescending { it.expiryUnix }
        ?: emptyList()

    // Check & claim any already-confirmed deposits as soon as the screen opens.
    LaunchedEffect(Unit) {
        val errors = repo.checkPendingDepositsNow(pollQuoteStates = true)
        if (errors.isNotEmpty()) {
            checkError = errors.first()
        }
    }

    // Stream mint progress while a specific quote is open.
    LaunchedEffect(quoteId) {
        val qid = quoteId ?: return@LaunchedEffect
        status = "Checking deposit…"
        done = false
        error = null
        try {
            repo.watchMintQuote(qid, activeFederationId).collect { progress ->
                when (progress) {
                    is MintProgress.WaitingForPayment -> status = "Waiting for L1 payment…"
                    is MintProgress.SeenInMempool -> status = "Seen in mempool on L1…"
                    is MintProgress.Confirming -> status =
                        "Confirming — ${progress.confirmations}/${progress.requiredConfirmations}"
                    is MintProgress.Paid -> status = "Paid — minting…"
                    is MintProgress.Minting -> status = "Minting notes…"
                    is MintProgress.Minted -> {
                        status = "Credited ${formatGrains(progress.receipt.note.amount.value)}"
                        done = true
                        repo.refresh()
                    }
                    is MintProgress.AlreadyIssued -> {
                        status = "Deposit credited"
                        done = true
                        repo.refresh()
                    }
                    is MintProgress.Expired -> {
                        status = "Quote expired"
                        error = "Quote expired — if you already sent funds, they will still be claimed automatically on confirmation"
                        done = true
                    }
                    is MintProgress.DoubleSpendDetected -> {
                        status = "Double spend detected"
                        error = "The mint rejected this payment"
                        done = true
                    }
                }
            }
        } catch (e: Exception) {
            error = formatMintErrorForUser(e, "Mint watch failed")
            done = true
        }
    }

    Spacer(Modifier.height(16.dp))
    if (address == null) {
        Text(
            "Send Scruple from L1 to the generated address. You can safely close the app — your wallet checks automatically and credits your balance once confirmed.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = amountText,
            onValueChange = { amountText = it.filter { c -> c.isDigit() } },
            label = { Text("Amount (grains)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (error != null) {
            Spacer(Modifier.height(8.dp))
            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = {
                val amount = amountGrains ?: return@Button
                busy = true
                error = null
                scope.launch {
                    try {
                        val quote = repo.requestMintQuote(Grains(amount))
                        address = quote.address
                        quoteId = quote.quoteId
                        activeAmountGrains = quote.amount.value
                        activeFederationId = quote.federationId
                    } catch (e: Exception) {
                        error = formatMintErrorForUser(e, "Could not create deposit")
                    }
                    busy = false
                }
            },
            enabled = !busy && (amountGrains ?: 0L) > 0L,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = WheatGold,
                contentColor = Color.Black
            )
        ) {
            if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.Black)
            else Text("Get deposit address", fontWeight = FontWeight.SemiBold)
        }

        if (pendingMints.isNotEmpty()) {
            Spacer(Modifier.height(28.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Pending deposits",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (isCheckingPending) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = WheatGold)
                } else {
                    TextButton(
                        onClick = {
                            checkError = null
                            scope.launch {
                                val errors = repo.checkPendingDepositsNow(pollQuoteStates = true)
                                if (errors.isNotEmpty()) checkError = errors.first()
                            }
                        }
                    ) {
                        Text("Check now", color = WheatGoldDark)
                    }
                }
            }
            if (checkError != null) {
                Text(
                    checkError.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(6.dp))
            }
            pendingMints.forEach { quote ->
                val failure = blockedMintQuotes[quote.quoteId]
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                formatGrains(quote.amount.value),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                mintQuoteStatusLabel(quote, failure),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (failure != null) MaterialTheme.colorScheme.error else WheatGoldDark
                            )
                        }
                        if (failure != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                failure.userMessage(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            quote.address,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { clipboard.setText(AnnotatedString(quote.address)) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Copy address") }
                            Spacer(Modifier.width(10.dp))
                            Button(
                                onClick = {
                                    address = quote.address
                                    quoteId = quote.quoteId
                                    activeAmountGrains = quote.amount.value
                                    activeFederationId = quote.federationId
                                },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = WheatGold,
                                    contentColor = Color.Black
                                )
                            ) { Text("Watch", fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }
            }
        }
        return
    }

    Text(
        "Deposit ${formatGrains(activeAmountGrains ?: amountGrains ?: 0L)}",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(6.dp))
    Text(
        "You can leave this screen or close the app — your deposit will be credited automatically once it confirms.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(12.dp))
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            address.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(12.dp)
        )
    }
    Spacer(Modifier.height(12.dp))
    Row(modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { clipboard.setText(AnnotatedString(address.orEmpty())) },
            modifier = Modifier.weight(1f)
        ) { Text("Copy address") }
        if (!done) {
            Spacer(Modifier.width(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = WheatGold)
                Spacer(Modifier.width(8.dp))
                Text(
                    status.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
        }
    }
    if (done && error == null && !status.isNullOrBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(
            status.orEmpty(),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = WheatGoldDark
        )
    }
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(12.dp))
    TextButton(onClick = {
        address = null
        quoteId = null
        activeAmountGrains = null
        activeFederationId = null
        status = null
        done = false
        error = null
        amountText = ""
    }) { Text(if (done) "New deposit" else "All deposits") }
}

// ---------------------------------------------------------------------------
// Withdraw — melt to L1
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleWithdrawContent(repo: ScrupleRepository) {
    val scope = rememberCoroutineScope()

    var address by rememberSaveable { mutableStateOf("") }
    var amountText by rememberSaveable { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val amountGrains = amountText.toLongOrNull()
    val addressOk = address.isNotBlank() && repo.isValidL1Address(address)

    Spacer(Modifier.height(16.dp))
    Text(
        "Melts ecash to a Scruple L1 Bech32m address. Batched melts are cheapest; the change returns to your wallet.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = address,
        onValueChange = { address = it.trim() },
        label = { Text("L1 address") },
        singleLine = true,
        isError = address.isNotBlank() && !addressOk,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = amountText,
        onValueChange = { amountText = it.filter { c -> c.isDigit() } },
        label = { Text("Amount (grains)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = {
            val amount = amountGrains ?: return@Button
            busy = true
            error = null
            result = null
            scope.launch {
                try {
                    val submission = repo.melt(address, Grains(amount))
                    result = "Withdrawn ${formatGrains(submission.meltAmount.value)} " +
                        "(fee ${formatGrains(submission.feeReserve.value)})"
                    repo.refresh()
                } catch (e: Exception) {
                    error = e.message ?: "Withdraw failed"
                }
                busy = false
            }
        },
        enabled = !busy && (amountGrains ?: 0L) > 0L && addressOk,
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = WheatGold,
            contentColor = Color.Black
        )
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.Black)
        else Text("Withdraw", fontWeight = FontWeight.SemiBold)
    }
    if (result != null) {
        Spacer(Modifier.height(8.dp))
        Text(result.orEmpty(), color = WheatGoldDark, fontWeight = FontWeight.SemiBold)
    }
}

// ---------------------------------------------------------------------------
// Federations
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleFederationsContent(
    repo: ScrupleRepository,
    onFederationJoined: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val snapshot by repo.snapshot.collectAsState()

    var url by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var scanningFedId by remember { mutableStateOf<String?>(null) }
    var scanStatus by remember { mutableStateOf<String?>(null) }
    var joinStatus by remember { mutableStateOf<String?>(null) }

    Spacer(Modifier.height(16.dp))
    val balances = snapshot?.balances ?: emptyList()
    if (balances.isEmpty()) {
        Text(
            "No federations yet. Join one below — Scroop ships with the mainnet mint (scruple.grownostr.org).",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    if (scanStatus != null) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = WheatGold.copy(alpha = 0.14f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
        ) {
            Text(
                scanStatus.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
            )
        }
    }
    balances.forEach { fed ->
        val hosts = guardianHosts(fed.guardianUrls)
        val isScanning = scanningFedId == fed.federationId
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        fed.federationId.take(12) + "…",
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        formatGrains(fed.unspent.value),
                        fontWeight = FontWeight.SemiBold,
                        color = WheatGoldDark
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (hosts.size == 1) "1 guardian" else "${hosts.size} guardians",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = WheatGold
                        )
                    } else {
                        TextButton(
                            onClick = {
                                scanningFedId = fed.federationId
                                error = null
                                scanStatus = null
                                scope.launch {
                                    try {
                                        val summary = repo.restoreFederation(fed.federationId)
                                        scanStatus = if (summary.unspentNotesRestored > 0L) {
                                            "Restored ${formatGrains(summary.restoredBalance.value)} " +
                                                "(${summary.unspentNotesRestored} unspent notes, ${summary.totalHintsFound} found on mint)"
                                        } else if (summary.totalHintsFound > 0L) {
                                            "Scan complete · ${summary.totalHintsFound} spent notes found, no additional unspent balance"
                                        } else {
                                            "Scan complete · no additional notes found on mint"
                                        }
                                    } catch (e: Exception) {
                                        error = e.message ?: "Scan failed"
                                    }
                                    scanningFedId = null
                                }
                            },
                            enabled = scanningFedId == null && !busy
                        ) {
                            Text("Rescan", color = WheatGoldDark)
                        }
                    }
                }
                hosts.forEach { host ->
                    Text(
                        host,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = url,
        onValueChange = {
            url = it.trim()
            joinStatus = null
        },
        label = { Text("Guardian gateway URL") },
        placeholder = { Text(ScrupleRepository.DEFAULT_FEDERATION_URL) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    joinStatus?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = {
            busy = true
            error = null
            joinStatus = null
            scope.launch {
                try {
                    val target = normalizeGuardianUrl(url)
                    val joinedIds = balances.map { it.federationId.lowercase() }
                    val info = repo.joinFederation(target)
                    val alreadyJoined = info.federationId.lowercase() in joinedIds
                    joinStatus = joinResultMessage(target, info.guardians, alreadyJoined)
                    repo.refresh()
                    onFederationJoined()
                    url = ""
                } catch (e: Exception) {
                    error = e.message ?: "Join failed"
                }
                busy = false
            }
        },
        enabled = !busy && url.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = WheatGold,
            contentColor = Color.Black
        )
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Color.Black)
        else Text("Join federation")
    }
}

// ---------------------------------------------------------------------------
// Backup
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleBackupContent(
    mnemonic: String,
    onConfirm: () -> Unit
) {
    SecureWindowEffect()
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(48.dp))
        Image(
            painter = painterResource(R.drawable.ic_scruple_logo),
            contentDescription = "Scruple",
            modifier = Modifier.size(56.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(
            "Back up your recovery phrase",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "These 24 words restore your Scruple wallet and every ecash note in it. Write them down offline. Anyone with the phrase can spend your balance.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(20.dp))
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            SelectionContainer {
                Text(
                    mnemonic,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = { clipboard.setText(AnnotatedString(mnemonic)) }) {
            Text("Copy phrase")
        }
        ScrupleSeedQrExport(mnemonic)
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onConfirm,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = WheatGold,
                contentColor = Color.Black
            )
        ) { Text("I've written it down", fontWeight = FontWeight.SemiBold) }
        Spacer(Modifier.height(32.dp))
    }
}

/** On-demand reveal from settings — fetches the phrase from the open wallet. */
@Composable
private fun ScrupleShowBackupContent(repo: ScrupleRepository) {
    SecureWindowEffect()
    var mnemonic by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        try {
            mnemonic = repo.mnemonic()
        } catch (e: Exception) {
            error = e.message ?: "Could not read the recovery phrase"
        }
    }

    Spacer(Modifier.height(16.dp))
    if (error != null) {
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
        return
    }
    if (mnemonic == null) {
        CircularProgressIndicator(color = WheatGold)
        return
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        SelectionContainer {
            Text(
                mnemonic.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(16.dp)
            )
        }
    }
    Spacer(Modifier.height(12.dp))
    mnemonic?.takeIf { it.isNotBlank() }?.let { ScrupleSeedQrExport(it) }
    Spacer(Modifier.height(8.dp))
    Text(
        "Never share this phrase. It only leaves this device if you turn on the encrypted relay backup.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
}

// ---------------------------------------------------------------------------
// Restore from 24 words
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleRestoreProgress(status: String) {
    Spacer(Modifier.height(16.dp))
    RestoreProgressCard(
        title = "Restoring your wallet",
        status = status,
        note = "This can take a minute. Keep Scroop open. Your wallet opens when your balance is back, " +
            "then your tip history fills in."
    )
}

@Composable
private fun RestoreProgressCard(title: String, status: String, note: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = WheatGold.copy(alpha = 0.14f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(16.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = WheatGold
            )
            Spacer(Modifier.width(14.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(status, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ScrupleRestoreContent(
    hasExistingWallet: Boolean,
    currentBalanceGrains: Long,
    restoreState: ScrupleRestoreState,
    onClearError: () -> Unit,
    onRestore: (mnemonic: String, customFederationUrls: String) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    // Keep the 24-word secret strictly in process memory (never rememberSaveable).
    var phraseText by remember { mutableStateOf("") }
    var phraseVisible by remember { mutableStateOf(false) }
    var customUrlsText by rememberSaveable { mutableStateOf("") }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showReplaceConfirm by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    SecureWindowEffect(enabled = phraseVisible)

    LaunchedEffect(restoreState) {
        if (restoreState is ScrupleRestoreState.Success) {
            phraseText = ""
            phraseVisible = false
        }
    }

    val words = remember(phraseText) { normalizeMnemonicWords(phraseText) }
    val wordCount = words.size
    val isRestoring = restoreState is ScrupleRestoreState.Restoring
    val errorMessage = (restoreState as? ScrupleRestoreState.Error)?.message

    if (showScanner) {
        ScrupleSeedQrScanDialog(
            onPhrase = { phrase ->
                showScanner = false
                phraseText = phrase
                if (errorMessage != null) onClearError()
            },
            onDismiss = { showScanner = false }
        )
    }

    if (showReplaceConfirm) {
        AlertDialog(
            onDismissRequest = { showReplaceConfirm = false },
            title = { Text("Replace existing Scruple wallet?") },
            text = {
                val balanceNote = if (currentBalanceGrains > 0L) {
                    " Your current wallet holds ${formatGrains(currentBalanceGrains)}."
                } else {
                    ""
                }
                Text(
                    "Restoring a different 24-word phrase will replace the Scruple wallet stored on this device.$balanceNote Make sure you have backed up your current recovery phrase first. If restore fails, your existing wallet will be kept intact."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showReplaceConfirm = false
                        onRestore(phraseText, customUrlsText)
                    }
                ) { Text("Restore", color = WheatGoldDark, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { showReplaceConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Spacer(Modifier.height(16.dp))
    Text(
        "Enter or scan your 24-word BIP-39 recovery phrase to recover your Scruple eCash balance and transaction history from the mint.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    if (hasExistingWallet && !isRestoring) {
        Spacer(Modifier.height(12.dp))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            val holding = if (currentBalanceGrains > 0L) " holding ${formatGrains(currentBalanceGrains)}" else ""
            Text(
                "This device already has a Scruple wallet$holding. Restoring a different phrase replaces it. Restoring the same phrase checks the mint again.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp)
            )
        }
    }

    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = phraseText,
        onValueChange = { new ->
            if (!NsecPasteGuard.blockIfNsec(phraseText, new)) {
                phraseText = new
                if (errorMessage != null) onClearError()
            }
        },
        label = { Text("24-word recovery phrase") },
        placeholder = { Text("Enter all 24 words separated by spaces…") },
        visualTransformation = if (phraseVisible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false
        ),
        trailingIcon = {
            IconButton(
                onClick = { phraseVisible = !phraseVisible },
                enabled = !isRestoring
            ) {
                Icon(
                    imageVector = if (phraseVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    contentDescription = if (phraseVisible) "Hide recovery phrase" else "Show recovery phrase"
                )
            }
        },
        enabled = !isRestoring,
        singleLine = false,
        minLines = 4,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth()
    )

    Spacer(Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "$wordCount / 24 words",
            style = MaterialTheme.typography.bodySmall,
            color = if (wordCount == 24) WheatGoldDark else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (wordCount == 24) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = { showScanner = true }, enabled = !isRestoring) {
            Icon(
                Icons.Default.QrCodeScanner,
                contentDescription = null,
                tint = WheatGoldDark,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text("Scan QR", color = WheatGoldDark)
        }
        TextButton(
            onClick = {
                val clip = clipboard.getText()?.text ?: return@TextButton
                if (!NsecPasteGuard.blockIfNsec(phraseText, clip)) {
                    phraseText = clip
                    if (errorMessage != null) onClearError()
                }
            },
            enabled = !isRestoring
        ) {
            Text("Paste", color = WheatGoldDark)
        }
        if (phraseText.isNotEmpty()) {
            TextButton(
                onClick = {
                    phraseText = ""
                    if (errorMessage != null) onClearError()
                },
                enabled = !isRestoring
            ) {
                Text("Clear")
            }
        }
    }

    TextButton(
        onClick = { showAdvanced = !showAdvanced },
        enabled = !isRestoring
    ) {
        Text(
            if (showAdvanced) "Hide custom mint URLs" else "Add custom mint URLs (optional)",
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (showAdvanced) {
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = customUrlsText,
            onValueChange = { customUrlsText = it },
            label = { Text("Additional mint URLs") },
            placeholder = { Text(ScrupleRepository.DEFAULT_FEDERATION_URL) },
            supportingText = {
                Text("The default mainnet mint (${ScrupleRepository.DEFAULT_FEDERATION_URL}) and any mints in your Nostr config are always scanned automatically.")
            },
            enabled = !isRestoring,
            singleLine = false,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (errorMessage != null) {
        Spacer(Modifier.height(10.dp))
        Text(
            errorMessage,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall
        )
    }

    Spacer(Modifier.height(16.dp))
    Button(
        onClick = {
            if (hasExistingWallet) {
                showReplaceConfirm = true
            } else {
                onRestore(phraseText, customUrlsText)
            }
        },
        enabled = !isRestoring && wordCount == 24,
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = WheatGold,
            contentColor = Color.Black
        )
    ) {
        if (isRestoring) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = Color.Black
            )
            Spacer(Modifier.width(10.dp))
            Text("Restoring…", fontWeight = FontWeight.SemiBold)
        } else {
            Text("Restore wallet", fontWeight = FontWeight.SemiBold)
        }
    }
}
