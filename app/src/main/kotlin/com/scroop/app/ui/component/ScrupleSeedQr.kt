package com.scroop.app.ui.component

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.scroop.app.repo.scruple.SeedQr
import com.scroop.app.repo.scruple.SeedQrResult

/**
 * Recovery phrase export as a QR code, hidden behind an explicit tap. The screens showing it also
 * show the words, so they block screenshots themselves with [SecureWindowEffect].
 */
@Composable
fun ScrupleSeedQrExport(mnemonic: String, modifier: Modifier = Modifier) {
    var revealed by remember(mnemonic) { mutableStateOf(false) }
    var asSeedQr by remember(mnemonic) { mutableStateOf(true) }
    val seedQrDigits = remember(mnemonic) { SeedQr.encode(mnemonic) }

    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!revealed) {
            OutlinedButton(onClick = { revealed = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.QrCode, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Show as QR code")
            }
            return@Column
        }

        val showSeedQr = asSeedQr && seedQrDigits != null
        val content = if (showSeedQr) seedQrDigits.orEmpty() else mnemonic
        // SeedQR is meant to be copied by hand, so low error correction keeps the grid at 29x29.
        val bitmap = remember(content) {
            generateQrBitmap(content, errorCorrection = ErrorCorrectionLevel.L).asImageBitmap()
        }

        if (seedQrDigits != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = showSeedQr, onClick = { asSeedQr = true }, label = { Text("SeedQR") })
                FilterChip(selected = !showSeedQr, onClick = { asSeedQr = false }, label = { Text("Words") })
            }
            Spacer(Modifier.height(8.dp))
        }
        Image(
            bitmap = bitmap,
            contentDescription = "Recovery phrase QR code",
            filterQuality = FilterQuality.None,
            modifier = Modifier
                .size(280.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (showSeedQr) {
                "SeedQR encodes your 24 words as numbers. Scan it with Scroop or another SeedQR-compatible app."
            } else {
                "Contains your 24 words as plain text."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "Anyone who scans this code can spend your balance.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center
        )
        TextButton(onClick = { revealed = false }) { Text("Hide QR code") }
    }
}

/**
 * Camera import for a recovery phrase QR code. Codes that aren't a valid 24-word phrase show
 * why and leave the camera running.
 */
@Composable
fun ScrupleSeedQrScanDialog(onPhrase: (String) -> Unit, onDismiss: () -> Unit) {
    var error by remember { mutableStateOf<String?>(null) }

    // A dialog is its own window, so it has to block screenshots of the camera preview itself.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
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
                    "Scan recovery phrase",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(12.dp))
                QrScanner(
                    onScan = { text, bytes ->
                        when (val result = SeedQr.decode(text, bytes)) {
                            is SeedQrResult.Valid -> {
                                onPhrase(result.phrase)
                                true
                            }
                            is SeedQrResult.Invalid -> {
                                error = result.message
                                false
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(360.dp),
                    promptText = "Point the camera at a SeedQR, CompactSeedQR, or 24-word QR code"
                )
                error?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    }
}

/** Blocks screenshots, screen recording, and the recents preview while [enabled]. */
@Composable
internal fun SecureWindowEffect(enabled: Boolean = true) {
    val context = LocalContext.current
    DisposableEffect(context, enabled) {
        val window = if (enabled) context.findActivity()?.window else null
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val alreadySecure = window != null && window.attributes.flags and flag != 0
        if (!alreadySecure) window?.addFlags(flag)
        onDispose { if (!alreadySecure) window?.clearFlags(flag) }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
