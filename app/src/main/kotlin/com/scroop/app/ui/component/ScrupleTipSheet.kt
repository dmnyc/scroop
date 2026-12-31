package com.scroop.app.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.scroop.app.R
import com.scroop.app.repo.WalletTab
import com.scroop.app.repo.scruple.formatGrains
import com.scroop.app.viewmodel.ScrupleTipManager

/** Tip accent for Scruple surfaces — official Scruple sage green from scruple.money. */
internal val ScrupleWheat = ScrupleGreen

/**
 * Ambient handle for the Scruple tip flow, provided once at the Navigation root.
 *
 * [ZapDialog] consults it whenever the recipient advertises a valid Scruple Tip
 * configuration (`kind:10022`, with legacy `kind:0` fallback): if present, the sheet swaps
 * the Lightning zap composer for [ScrupleTipSheet] without any of the 13 zap call sites
 * needing to know tips exist.
 */
class ScrupleTipUi(
    val manager: ScrupleTipManager,
    val isWalletConnected: () -> Boolean,
    val refreshProfile: (suspend (String) -> com.scroop.app.nostr.ProfileData?)? = null,
    val onSelectWalletTab: ((WalletTab) -> Unit)? = null,
    val myScruplePubkeyHex: () -> String? = { null },
    val claimedNoteKeys: kotlinx.coroutines.flow.StateFlow<Set<String>>? = null,
    val spentNoteKeys: kotlinx.coroutines.flow.StateFlow<Set<String>>? = null,
    val onRedeemNoteToken: (suspend (String) -> com.scroop.app.viewmodel.ScrupleTipReceiver.NoteTokenRedeemResult)? = null,
    val onCheckNoteToken: (suspend (money.scruple.ecash.TokenInfo) -> Unit)? = null
)

val LocalScrupleTipUi = compositionLocalOf<ScrupleTipUi?> { null }

private val TipPresetsGrains = listOf(1_000L, 10_000L, 100_000L, 1_000_000L)

/**
 * Scruple tip composer — the eCash counterpart of the zap sheet. Amounts are
 * in whole grains (1 XSL = 100,000,000 grains); sending locks the chosen
 * amount to the recipient's `kind:10022` SQIsign `pubkey` and publishes a
 * `kind:9322` tip event via [ScrupleTipManager].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScrupleTipSheet(
    recipientLabel: String?,
    isWalletConnected: Boolean,
    onDismiss: () -> Unit,
    onGoToWallet: () -> Unit,
    onSend: (amountGrains: Long, message: String, isAnonymous: Boolean) -> Unit,
    canFallbackToBitcoin: Boolean = false,
    onFallbackToBitcoin: (() -> Unit)? = null
) {
    var selectedPreset by remember { mutableStateOf(TipPresetsGrains[2]) }
    var isCustom by remember { mutableStateOf(false) }
    var customAmount by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var isAnonymous by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }

    val amountGrains = if (isCustom) customAmount.toLongOrNull() ?: 0L else selectedPreset

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .imePadding()
                .navigationBarsPadding()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    painter = painterResource(R.drawable.ic_scruple_logo),
                    contentDescription = "Scruple",
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Tip with Scruple",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            if (recipientLabel != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    recipientLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(20.dp))
            // Hero amount — the live grain figure for the current selection.
            Text(
                formatGrains(amountGrains),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                color = ScrupleWheat,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TipPresetsGrains.forEach { preset ->
                    val selected = !isCustom && selectedPreset == preset
                    TipPill(
                        label = "%,d".format(preset),
                        selected = selected,
                        onClick = {
                            selectedPreset = preset
                            isCustom = false
                        }
                    )
                }
                TipPill(
                    label = "Custom",
                    selected = isCustom,
                    onClick = { isCustom = true }
                )
            }
            if (isCustom) {
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = customAmount,
                    onValueChange = { text ->
                        customAmount = text.filter { c -> c.isDigit() }
                    },
                    label = { Text("Amount (grains)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = message,
                onValueChange = { message = it },
                label = { Text("Message (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Anonymous", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Sign with a throwaway key — relays can't link it to you",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = isAnonymous,
                    onCheckedChange = { isAnonymous = it },
                    colors = SwitchDefaults.colors(checkedTrackColor = ScrupleWheat)
                )
            }

            Spacer(Modifier.height(16.dp))
            if (isWalletConnected) {
                Button(
                    onClick = {
                        if (!submitted && amountGrains > 0L) {
                            submitted = true
                            onSend(amountGrains, message, isAnonymous)
                            onDismiss()
                        }
                    },
                    enabled = !submitted && amountGrains > 0L,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ScrupleWheat,
                        contentColor = Color.Black
                    )
                ) {
                    Text("Send tip", fontWeight = FontWeight.SemiBold)
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(14.dp)
                        )
                        .padding(16.dp)
                ) {
                    Column {
                        Text(
                            "Set up your free Scruple wallet to tip.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = {
                                onDismiss()
                                onGoToWallet()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ScrupleWheat,
                                contentColor = Color.Black
                            )
                        ) { Text("Create wallet") }
                        if (canFallbackToBitcoin && onFallbackToBitcoin != null) {
                            Spacer(Modifier.height(4.dp))
                            TextButton(
                                onClick = onFallbackToBitcoin,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Zap with Bitcoin instead") }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Cancel") }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun TipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier = Modifier
            .background(
                if (selected) ScrupleWheat
                else MaterialTheme.colorScheme.surfaceVariant,
                shape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color.Black else MaterialTheme.colorScheme.onSurface
        )
    }
}
