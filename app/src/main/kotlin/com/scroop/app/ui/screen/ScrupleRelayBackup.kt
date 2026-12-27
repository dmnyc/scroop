package com.scroop.app.ui.screen

import android.widget.Toast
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
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.scroop.app.repo.scruple.formatGrains
import com.scroop.app.ui.component.ScrupleGreen
import com.scroop.app.ui.component.ScrupleGreenBright
import com.scroop.app.viewmodel.BackupEntry
import com.scroop.app.viewmodel.BackupStatus
import com.scroop.app.viewmodel.DeleteBackupStatus
import com.scroop.app.viewmodel.RestoreFromRelayStatus
import com.scroop.app.viewmodel.WalletViewModel
import java.text.DateFormat
import java.util.Date

/** Opt-in encrypted relay backup of the Scruple recovery phrase, with per-relay status and delete. */
@Composable
internal fun ScrupleRelayBackupContent(viewModel: WalletViewModel) {
    val status by viewModel.scrupleRelayBackupStatus.collectAsState()
    val deleteStatus by viewModel.scrupleRelayDeleteStatus.collectAsState()
    val relays by viewModel.scrupleRelayBackupInfo.collectAsState()
    val checking by viewModel.scrupleRelayCheckLoading.collectAsState()
    val context = LocalContext.current
    var showDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.checkScrupleRelayBackup() }
    DisposableEffect(Unit) {
        onDispose { viewModel.clearScrupleRelayBackupResult() }
    }
    LaunchedEffect(deleteStatus) {
        val message = when (val current = deleteStatus) {
            is DeleteBackupStatus.Success -> "Backup deleted from relays"
            is DeleteBackupStatus.Error -> current.message
            else -> return@LaunchedEffect
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        viewModel.resetScrupleRelayDeleteStatus()
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete backup from relays?") },
            text = {
                Text("Make sure you have your 24 words written down. Relays are asked to replace the backup, but some may keep old copies.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteScrupleRelayBackup()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }

    val busy = status is BackupStatus.InProgress || deleteStatus is DeleteBackupStatus.InProgress
    val holding = relays?.count { it.hasBackup } ?: 0

    Spacer(Modifier.height(16.dp))
    Text(
        "Save an encrypted copy of your 24-word recovery phrase to your Nostr relays, so you can restore this wallet by signing in with the same Nostr key.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(12.dp))
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            "The phrase is encrypted with NIP-44, so relays can't read it. Anyone who gets your Nostr private key can decrypt it and spend your balance. If you lose that key, this backup can't be opened, so keep your 24 words written down too.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.padding(12.dp)
        )
    }
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = { viewModel.backupScrupleToRelay() },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = ScrupleGreen, contentColor = Color.Black)
    ) {
        Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            when {
                status is BackupStatus.InProgress -> "Encrypting and publishing…"
                holding > 0 -> "Back up again"
                else -> "Back up to relays"
            },
            fontWeight = FontWeight.SemiBold
        )
    }

    when (val current = status) {
        is BackupStatus.Success -> StatusText("Backup saved to your relays.")
        is BackupStatus.Error -> StatusText(current.message, isError = true)
        else -> Unit
    }

    Spacer(Modifier.height(20.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Relay status", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        if (checking) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = ScrupleGreen)
        } else {
            TextButton(onClick = { viewModel.checkScrupleRelayBackup() }, enabled = !busy) { Text("Refresh") }
        }
    }
    relays?.forEach { relay ->
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text(
                relay.relayUrl.removePrefix("wss://").trimEnd('/'),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            Text(
                if (relay.hasBackup) "Backed up" else "Not found",
                style = MaterialTheme.typography.bodySmall,
                color = if (relay.hasBackup) ScrupleGreenBright else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    if (relays == null && !checking) StatusText("Couldn't check your relays.")

    if (holding > 0) {
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = { showDeleteConfirm = true },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (deleteStatus is DeleteBackupStatus.InProgress) "Deleting…" else "Delete backup from relays",
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

/** Relay search shown above manual phrase entry on the restore page. */
@Composable
internal fun ScrupleRelayRestoreSection(
    status: RestoreFromRelayStatus,
    hasExistingWallet: Boolean,
    currentBalanceGrains: Long,
    enabled: Boolean,
    onSearch: () -> Unit,
    onSelect: (BackupEntry) -> Unit,
    onRestore: (mnemonic: String) -> Unit
) {
    var showReplaceConfirm by remember { mutableStateOf(false) }
    val found = status as? RestoreFromRelayStatus.Found

    if (showReplaceConfirm && found != null) {
        AlertDialog(
            onDismissRequest = { showReplaceConfirm = false },
            title = { Text("Replace existing Scruple wallet?") },
            text = {
                val balance = if (currentBalanceGrains > 0L) {
                    " Your current wallet holds ${formatGrains(currentBalanceGrains)}."
                } else {
                    ""
                }
                Text("If this backup is for a different wallet, it will replace the one on this device.$balance Make sure you have backed up your current recovery phrase first.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showReplaceConfirm = false
                    onRestore(found.mnemonic)
                }) { Text("Restore", color = ScrupleGreenBright, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { showReplaceConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Spacer(Modifier.height(16.dp))
    when (status) {
        is RestoreFromRelayStatus.Found -> {
            BackupSummary(status.walletId, status.createdAt)
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { if (hasExistingWallet) showReplaceConfirm = true else onRestore(status.mnemonic) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = ScrupleGreen, contentColor = Color.Black)
            ) { Text("Restore this backup", fontWeight = FontWeight.SemiBold) }
        }
        is RestoreFromRelayStatus.MultipleFound -> {
            Text("Choose a backup to restore:", style = MaterialTheme.typography.bodyMedium)
            status.backups.forEach { entry ->
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { onSelect(entry) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) { BackupSummary(entry.walletId, entry.createdAt) }
            }
        }
        else -> {
            val searching = status is RestoreFromRelayStatus.Searching
            OutlinedButton(
                onClick = onSearch,
                enabled = enabled && !searching,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (searching) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = ScrupleGreen)
                } else {
                    Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(if (searching) "Searching your relays…" else "Search relays for a backup")
            }
            if (status is RestoreFromRelayStatus.NotFound) StatusText("No Scruple backup found on your relays.")
            if (status is RestoreFromRelayStatus.Error) StatusText(status.message, isError = true)
        }
    }
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
}

@Composable
private fun BackupSummary(walletId: String?, createdAt: Long) {
    Column(Modifier.fillMaxWidth()) {
        Text("Scruple wallet ${walletId.orEmpty()}", style = MaterialTheme.typography.bodyMedium)
        Text(
            "Saved ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(createdAt * 1000))}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun StatusText(message: String, isError: Boolean = false) {
    Spacer(Modifier.height(8.dp))
    Text(
        message,
        style = MaterialTheme.typography.bodySmall,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    )
}
