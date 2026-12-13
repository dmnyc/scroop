@file:OptIn(ExperimentalMaterial3Api::class)

package com.scroop.app.ui.screen

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.scroop.app.repo.scruple.GRAINS_PER_XSL
import com.scroop.app.repo.scruple.ScrupleRepository
import com.scroop.app.repo.scruple.formatGrainsXsl
import com.scroop.app.ui.component.WheatGlyph
import com.scroop.app.ui.theme.WispThemeColors
import com.scroop.app.viewmodel.WalletState
import com.scroop.app.viewmodel.WalletViewModel
import kotlinx.coroutines.launch
import money.scruple.ecash.Grains
import money.scruple.ecash.MintProgress

/**
 * The Scruple eCash wallet screen — balance, bearer-token send/receive, L1 deposits
 * (mint) and withdrawals (melt), federations, and the 24-word backup. Rendered by
 * [WalletScreen] whenever the active wallet mode is SCRUPLE; it talks to the SDK
 * through [WalletViewModel.scrupleRepo] directly, so the Lightning page stack and
 * [WalletState] transitions stay untouched.
 */
@Composable
fun ScrupleWalletScreen(
    viewModel: WalletViewModel,
    onBack: () -> Unit
) {
    val repo = viewModel.scrupleRepo ?: return
    val walletState by viewModel.walletState.collectAsState()
    val snapshot by repo.snapshot.collectAsState()
    val backupMnemonic by viewModel.scrupleBackupMnemonic.collectAsState()
    var page by rememberSaveable { mutableStateOf("home") }

    // A freshly created wallet must show its phrase once before anything else.
    val mnemonic = backupMnemonic
    if (mnemonic != null) {
        ScrupleBackupContent(
            mnemonic = mnemonic,
            onConfirm = { viewModel.acknowledgeScrupleBackup() }
        )
        return
    }

    when (val state = walletState) {
        is WalletState.Error -> {
            ScrupleMessageScreen(
                title = "Scruple wallet",
                message = state.message,
                primaryLabel = "Retry",
                onPrimary = { viewModel.refreshState() },
                onBack = onBack
            )
            return
        }
        WalletState.Connecting -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = WheatGold)
            }
            return
        }
        else -> Unit
    }

    LaunchedEffect(Unit) {
        if (!repo.isConnected.value) viewModel.refreshState()
    }

    val titles = mapOf(
        "home" to "Scruple",
        "send" to "Send eCash",
        "receive" to "Receive",
        "deposit" to "Deposit from L1",
        "withdraw" to "Withdraw to L1",
        "federations" to "Federations",
        "showbackup" to "Recovery phrase"
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        WheatGlyph(modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(titles[page] ?: "Scruple", fontWeight = FontWeight.SemiBold)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { if (page == "home") onBack() else page = "home" }) {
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
                .verticalScroll(rememberScrollState())
        ) {
            when (page) {
                "send" -> ScrupleSendContent(repo)
                "receive" -> ScrupleReceiveContent(repo)
                "deposit" -> ScrupleDepositContent(repo)
                "withdraw" -> ScrupleWithdrawContent(repo)
                "federations" -> ScrupleFederationsContent(repo)
                "showbackup" -> ScrupleShowBackupContent(repo)
                else -> ScrupleHomeContent(
                    viewModel = viewModel,
                    repo = repo,
                    balanceGrains = snapshot?.totalUnspent?.value ?: 0L,
                    pendingSendGrains = snapshot?.totalPendingSend?.value ?: 0L,
                    pendingMeltGrains = snapshot?.totalPendingMelt?.value ?: 0L,
                    federationCount = snapshot?.federations?.size ?: 0,
                    onSend = { page = "send" },
                    onReceive = { page = "receive" },
                    onDeposit = { page = "deposit" },
                    onWithdraw = { page = "withdraw" },
                    onFederations = { page = "federations" },
                    onShowBackup = { page = "showbackup" }
                )
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

private val WheatGold = Color(0xFFD9A441)
private val WheatGoldDark = Color(0xFF8A6A1F)

/** Simple title/message screen with retry + back, used for Scruple connection errors. */
@Composable
private fun ScrupleMessageScreen(
    title: String,
    message: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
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
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            WheatGlyph(modifier = Modifier.size(40.dp))
            Spacer(Modifier.height(16.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onPrimary,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = WheatGold,
                    contentColor = Color.Black
                )
            ) { Text(primaryLabel, fontWeight = FontWeight.SemiBold) }
        }
    }
}

// ---------------------------------------------------------------------------
// Home
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleHomeContent(
    viewModel: WalletViewModel,
    repo: ScrupleRepository,
    balanceGrains: Long,
    pendingSendGrains: Long,
    pendingMeltGrains: Long,
    federationCount: Int,
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onDeposit: () -> Unit,
    onWithdraw: () -> Unit,
    onFederations: () -> Unit,
    onShowBackup: () -> Unit
) {
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { repo.refresh() }

    Spacer(Modifier.height(16.dp))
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
        WheatGlyph(modifier = Modifier.size(36.dp))
        Spacer(Modifier.height(8.dp))
        Text(
            formatGrainsXsl(balanceGrains),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (pendingSendGrains > 0 || pendingMeltGrains > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                "${formatGrainsXsl(pendingSendGrains + pendingMeltGrains)} pending",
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

    Spacer(Modifier.height(20.dp))
    Row(modifier = Modifier.fillMaxWidth()) {
        Button(
            onClick = onReceive,
            modifier = Modifier
                .weight(1f)
                .height(52.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = WheatGold,
                contentColor = Color.Black
            )
        ) { Text("Receive", fontWeight = FontWeight.SemiBold) }
        Spacer(Modifier.width(12.dp))
        Button(
            onClick = onSend,
            modifier = Modifier
                .weight(1f)
                .height(52.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = WheatGold,
                contentColor = Color.Black
            )
        ) { Text("Send", fontWeight = FontWeight.SemiBold) }
    }

    Spacer(Modifier.height(12.dp))
    Row(modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = onDeposit,
            modifier = Modifier
                .weight(1f)
                .height(46.dp),
            shape = RoundedCornerShape(12.dp)
        ) { Text("Deposit") }
        Spacer(Modifier.width(12.dp))
        OutlinedButton(
            onClick = onWithdraw,
            modifier = Modifier
                .weight(1f)
                .height(46.dp),
            shape = RoundedCornerShape(12.dp)
        ) { Text("Withdraw") }
    }

    Spacer(Modifier.height(24.dp))
    ScrupleSettingsRow("Federations", "Join or inspect mints", onClick = onFederations)
    ScrupleSettingsRow("Recovery phrase", "Show your 24-word backup", onClick = onShowBackup)
    ScrupleSettingsRow(
        "Change wallet",
        "Disconnect Scruple and pick Spark or NWC",
        onClick = { viewModel.disconnectWallet() }
    )
    ScrupleSettingsRow(
        "Delete wallet",
        "Erase this wallet from the device",
        destructive = true,
        onClick = { viewModel.deleteWallet() }
    )
}

@Composable
private fun ScrupleSettingsRow(
    title: String,
    subtitle: String,
    destructive: Boolean = false,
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
                color = if (destructive) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface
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
private fun ScrupleSendContent(repo: ScrupleRepository) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    var amountText by rememberSaveable { mutableStateOf("") }
    var memo by rememberSaveable { mutableStateOf("") }
    var token by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val amountGrains = amountText.toLongOrNull()?.times(GRAINS_PER_XSL)

    if (token != null) {
        Spacer(Modifier.height(16.dp))
        Text(
            "Token created",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            formatGrainsXsl(amountGrains ?: 0L),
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
                token.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(12.dp)
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { clipboard.setText(AnnotatedString(token.orEmpty())) },
                modifier = Modifier.weight(1f)
            ) { Text("Copy") }
            Spacer(Modifier.width(12.dp))
            Button(
                onClick = {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, token)
                    }
                    context.startActivity(Intent.createChooser(share, "Share token"))
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = WheatGold,
                    contentColor = Color.Black
                )
            ) { Text("Share") }
        }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = {
            token = null
            amountText = ""
            memo = ""
        }) { Text("Create another") }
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
        label = { Text("Amount (XSL)") },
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

// ---------------------------------------------------------------------------
// Receive — paste token / show scruple_pk
// ---------------------------------------------------------------------------

@Composable
private fun ScrupleReceiveContent(repo: ScrupleRepository) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var tokenText by rememberSaveable { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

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
        onClick = {
            busy = true
            error = null
            result = null
            scope.launch {
                try {
                    val token = repo.extractToken(tokenText)
                    if (token == null) {
                        error = "No valid token found"
                    } else {
                        val receipt = repo.receive(token)
                        result = "Claimed ${formatGrainsXsl(receipt.note.amount.value)}"
                        tokenText = ""
                        repo.refresh()
                    }
                } catch (e: Exception) {
                    error = e.message ?: "Claim failed"
                }
                busy = false
            }
        },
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
    if (result != null) {
        Spacer(Modifier.height(8.dp))
        Text(result.orEmpty(), color = WheatGoldDark, fontWeight = FontWeight.SemiBold)
    }

    Spacer(Modifier.height(28.dp))
    Text(
        "Your Scruple key",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(4.dp))
    Text(
        "People who know this key can tip you directly (published on your profile as `scruple_pk`).",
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

@Composable
private fun ScrupleDepositContent(repo: ScrupleRepository) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var amountText by rememberSaveable { mutableStateOf("") }
    var address by remember { mutableStateOf<String?>(null) }
    var quoteId by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val amountGrains = amountText.toLongOrNull()?.times(GRAINS_PER_XSL)

    // Stream mint progress while a quote is open.
    LaunchedEffect(quoteId) {
        val qid = quoteId ?: return@LaunchedEffect
        try {
            repo.watchMintQuote(qid).collect { progress ->
                when (progress) {
                    is MintProgress.WaitingForPayment -> status = "Waiting for L1 payment…"
                    is MintProgress.SeenInMempool -> status = "Seen in mempool on L1…"
                    is MintProgress.Confirming -> status =
                        "Confirming — ${progress.confirmations}/${progress.requiredConfirmations}"
                    is MintProgress.Paid -> status = "Paid — minting…"
                    is MintProgress.Minting -> status = "Minting notes…"
                    is MintProgress.Minted -> {
                        status = "Credited ${formatGrainsXsl(progress.receipt.note.amount.value)}"
                        done = true
                        repo.refresh()
                    }
                    is MintProgress.AlreadyIssued -> {
                        status = "Already minted"
                        done = true
                    }
                    is MintProgress.Expired -> {
                        status = "Quote expired"
                        error = "Quote expired — request a new one"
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
            error = e.message ?: "Mint watch failed"
            done = true
        }
    }

    Spacer(Modifier.height(16.dp))
    if (address == null) {
        Text(
            "Send ecash from the Scruple L1 to the address below; the mint credits your wallet automatically once the payment confirms.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = amountText,
            onValueChange = { amountText = it.filter { c -> c.isDigit() } },
            label = { Text("Amount (XSL)") },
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
                    } catch (e: Exception) {
                        error = e.message ?: "Could not create deposit"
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
        return
    }

    Text(
        "Deposit ${formatGrainsXsl(amountGrains ?: 0L)}",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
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
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    if (done) {
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = {
            address = null
            quoteId = null
            status = null
            done = false
            amountText = ""
        }) { Text("New deposit") }
    }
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

    val amountGrains = amountText.toLongOrNull()?.times(GRAINS_PER_XSL)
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
        label = { Text("Amount (XSL)") },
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
                    result = "Withdrawn ${formatGrainsXsl(submission.meltAmount.value)} " +
                        "(fee ${formatGrainsXsl(submission.feeReserve.value)})"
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
private fun ScrupleFederationsContent(repo: ScrupleRepository) {
    val scope = rememberCoroutineScope()
    val snapshot by repo.snapshot.collectAsState()

    var url by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    Spacer(Modifier.height(16.dp))
    val balances = snapshot?.balances ?: emptyList()
    if (balances.isEmpty()) {
        Text(
            "No federations yet. Join one below — Scroop ships with the public testnet mint.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    balances.forEach { fed ->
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
                        formatGrainsXsl(fed.unspent.value),
                        fontWeight = FontWeight.SemiBold,
                        color = WheatGoldDark
                    )
                }
                Text(
                    fed.guardianUrls.firstOrNull().orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = url,
        onValueChange = { url = it.trim() },
        label = { Text("Guardian gateway URL") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    if (error != null) {
        Spacer(Modifier.height(8.dp))
        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = {
            busy = true
            error = null
            scope.launch {
                try {
                    repo.joinFederation(url)
                    repo.refresh()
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
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(48.dp))
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(56.dp)
                .background(WheatGold, CircleShape)
        ) {
            WheatGlyph(modifier = Modifier.size(32.dp), tint = Color.Black)
        }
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
    Spacer(Modifier.height(8.dp))
    Text(
        "Never share this phrase. Scroop never sends it anywhere.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
}
