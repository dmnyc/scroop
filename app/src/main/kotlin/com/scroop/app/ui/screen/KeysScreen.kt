package com.scroop.app.ui.screen

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.R
import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.hexToByteArray
import com.scroop.app.repo.KeyRepository
import com.scroop.app.repo.SigningMode
import com.scroop.app.ui.component.EncryptedKeyExportSection
import com.scroop.app.ui.component.KeyQrDialog
import com.scroop.app.ui.component.QrCodeDialog
import com.scroop.app.ui.component.SecureScreenEffect
import com.scroop.app.ui.component.authenticateForKeyAccess
import com.scroop.app.ui.component.copyKeyToClipboard

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeysScreen(
    keyRepository: KeyRepository,
    avatarUrl: String? = null,
    onBack: () -> Unit
) {
    val pubkeyHex = remember { keyRepository.getPubkeyHex() }
    val keypair = remember { keyRepository.getKeypair() }
    val npub = remember {
        pubkeyHex?.let { Nip19.npubEncode(it.hexToByteArray()) }
            ?: keypair?.let { Nip19.npubEncode(it.pubkey) }
    }
    var nsec by remember { mutableStateOf<String?>(null) }
    var showNsecQr by remember { mutableStateOf(false) }
    var showNpubQr by remember { mutableStateOf(false) }
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current

    val revealPrivateKeyTitle = stringResource(R.string.btn_reveal_private_key)
    val revealPrivateKeyDescription = stringResource(R.string.settings_authenticate_view_key)

    // Clear nsec from memory when the composable leaves composition
    DisposableEffect(Unit) {
        onDispose { nsec = null }
    }

    SecureScreenEffect(enabled = nsec != null)

    nsec?.takeIf { showNsecQr }?.let { key ->
        KeyQrDialog(
            key = key,
            title = stringResource(R.string.nsec_qr_title),
            warning = stringResource(R.string.nsec_qr_warning),
            contentDescription = stringResource(R.string.cd_nsec_qr_code),
            onDismiss = { showNsecQr = false }
        )
    }

    if (showNpubQr && pubkeyHex != null) {
        QrCodeDialog(pubkeyHex = pubkeyHex, avatarUrl = avatarUrl, onDismiss = { showNpubQr = false })
    }

    Scaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_keys)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.btn_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // Public key section
            Text(
                text = stringResource(R.string.settings_public_key),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.settings_public_key_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedCard(
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = npub ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(onClick = { showNpubQr = true }, enabled = pubkeyHex != null) {
                        Icon(
                            Icons.Outlined.QrCode,
                            contentDescription = stringResource(R.string.cd_show_qr_code),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    IconButton(onClick = {
                        npub?.let {
                            clipboardManager.setText(AnnotatedString(it))
                            Toast.makeText(context, context.getString(R.string.settings_public_key_copied), Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Icon(
                            Icons.Outlined.ContentCopy,
                            contentDescription = stringResource(R.string.cd_copy_npub),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            when (keyRepository.getSigningMode()) {
                SigningMode.REMOTE -> {
                    Text(
                        text = stringResource(R.string.settings_private_key),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Signing is handled by a connected signer app. No private key is stored on this device.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                SigningMode.READ_ONLY -> {
                    Text(
                        text = stringResource(R.string.settings_private_key),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "No private key is stored on this device.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                SigningMode.LOCAL -> {
                    Text(
                        text = stringResource(R.string.settings_private_key),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    if (nsec != null) {
                        OutlinedCard(
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = nsec ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                IconButton(onClick = { showNsecQr = true }) {
                                    Icon(
                                        Icons.Outlined.QrCode,
                                        contentDescription = stringResource(R.string.cd_show_qr_code),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                                IconButton(onClick = {
                                    nsec?.let {
                                        copyKeyToClipboard(context, it, context.getString(R.string.settings_private_key_copied_autoclear))
                                    }
                                }) {
                                    Icon(
                                        Icons.Outlined.ContentCopy,
                                        contentDescription = stringResource(R.string.btn_copy),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                                IconButton(onClick = { nsec = null }) {
                                    Icon(
                                        Icons.Outlined.VisibilityOff,
                                        contentDescription = stringResource(R.string.btn_hide_private_key),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    } else {
                        Button(
                            onClick = {
                                authenticateForKeyAccess(context, revealPrivateKeyTitle, revealPrivateKeyDescription) {
                                    keypair?.let { nsec = Nip19.nsecEncode(it.privkey) }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Outlined.Visibility, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.btn_reveal_private_key))
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    EncryptedKeyExportSection(keypair = keypair, npub = npub)

                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.private_key_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}
