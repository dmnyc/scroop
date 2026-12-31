package com.scroop.app.ui.component

import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.R
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.repo.scruple.formatGrains
import com.scroop.app.viewmodel.ScrupleTipReceiver.NoteTokenRedeemResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import money.scruple.ecash.ScrupleToken
import money.scruple.ecash.TokenInfo
import money.scruple.ecash.TokenLockInfo

private sealed interface TokenInspectEntry {
    data class Valid(val info: TokenInfo) : TokenInspectEntry
    data object Invalid : TokenInspectEntry
}

private val tokenInspectCache = LruCache<String, TokenInspectEntry>(256)

/**
 * Inline Scruple eCash card rendered whenever a `scashA…` token is pasted into a note.
 * Decodes the token offline (strict BLAKE3 checksum + amount/memo extraction) on a
 * background thread, caches the result for flicker-free scrolling, and lets the reader
 * redeem it into their Scruple wallet with a single tap.
 *
 * With [hiddenInEmoji] the token isn't part of the visible post, so nothing is drawn until it
 * proves to be valid.
 */
@Composable
fun ScrupleTokenCard(
    token: String,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = MaterialTheme.colorScheme.onSurface,
    hiddenInEmoji: Boolean = false
) {
    val cached = remember(token) { tokenInspectCache.get(token) }
    val inspectState by produceState<TokenInspectEntry?>(initialValue = cached, key1 = token) {
        if (value != null) return@produceState
        val entry = withContext(Dispatchers.Default) {
            val info = try {
                ScrupleToken.inspectOrNull(token)
            } catch (_: Throwable) {
                null
            }
            if (info != null) TokenInspectEntry.Valid(info) else TokenInspectEntry.Invalid
        }
        tokenInspectCache.put(token, entry)
        value = entry
    }

    if (hiddenInEmoji && inspectState !is TokenInspectEntry.Valid) return

    when (val entry = inspectState) {
        null -> {
            // Brief placeholder while offline BLAKE3 inspection runs on Dispatchers.Default.
            val accent = scrupleAccentColor()
            DisableSelection {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = accent.copy(alpha = 0.08f),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.25f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(36.dp)
                                .background(accent.copy(alpha = 0.16f), CircleShape)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_scruple_symbol),
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "Scruple eCash",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        TokenInspectEntry.Invalid -> {
            // Malformed or truncated `scashA…` text: fall back to normal selectable text.
            Text(text = token, style = style, color = color)
        }
        is TokenInspectEntry.Valid -> {
            ValidScrupleTokenCard(token = token, info = entry.info, hiddenInEmoji = hiddenInEmoji)
        }
    }
}

@Composable
private fun ValidScrupleTokenCard(
    token: String,
    info: TokenInfo,
    hiddenInEmoji: Boolean
) {
    val accent = scrupleAccentColor()
    val scrupleTipUi = LocalScrupleTipUi.current
    val scope = rememberCoroutineScope()

    val claimedKeys by (scrupleTipUi?.claimedNoteKeys?.collectAsState()
        ?: remember { mutableStateOf(emptySet()) })
    val spentKeys by (scrupleTipUi?.spentNoteKeys?.collectAsState()
        ?: remember { mutableStateOf(emptySet()) })

    val noteKeys = remember(info) {
        NipScrupleTips.claimKeys(info.federationId.lowercase(), info)
    }

    // Say it's gone before the reader tries to redeem it. Waits, to skip posts scrolled past.
    LaunchedEffect(token) {
        delay(500)
        scrupleTipUi?.onCheckNoteToken?.invoke(info)
    }

    var isRedeeming by remember(token) { mutableStateOf(false) }
    var localRedeemed by remember(token) { mutableStateOf(false) }
    var localSpent by remember(token) { mutableStateOf(false) }
    var localLockedToOther by remember(token) { mutableStateOf(false) }
    var errorMessage by remember(token) { mutableStateOf<String?>(null) }

    val isRedeemedByUs = localRedeemed || (noteKeys.isNotEmpty() && noteKeys.all { it in claimedKeys })
    val isSpentByOther = !isRedeemedByUs && (localSpent || (noteKeys.isNotEmpty() && noteKeys.all { it in spentKeys }))
    val myPk = scrupleTipUi?.myScruplePubkeyHex?.invoke()?.lowercase()
    val isLockedToOther = localLockedToOther || (
        info.hasP2pk && myPk != null && info.notes.any { note ->
            val lock = note.lock as? TokenLockInfo.P2pk
            lock != null && lock.receiverPubkeyHex.lowercase() != myPk
        }
    )

    val canRedeem = scrupleTipUi?.onRedeemNoteToken != null &&
        !isRedeeming &&
        !isRedeemedByUs &&
        !isSpentByOther &&
        !isLockedToOther &&
        !info.hasHtlc

    val triggerRedeem: () -> Unit = {
        val handler = scrupleTipUi?.onRedeemNoteToken
        if (handler != null && canRedeem) {
            scope.launch {
                isRedeeming = true
                errorMessage = null
                when (val result = handler(token)) {
                    is NoteTokenRedeemResult.Redeemed -> localRedeemed = true
                    NoteTokenRedeemResult.AlreadyRedeemed -> localRedeemed = true
                    NoteTokenRedeemResult.AlreadySpent -> localSpent = true
                    NoteTokenRedeemResult.LockedToOther -> localLockedToOther = true
                    NoteTokenRedeemResult.NoWallet -> { /* Navigation shows toast + opens wallet tab */ }
                    is NoteTokenRedeemResult.Failed -> errorMessage = result.message
                }
                isRedeeming = false
            }
        }
    }

    val muted = isSpentByOther || isLockedToOther || info.hasHtlc
    val amountColor = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else accent
    val borderColor = if (muted) {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    } else {
        accent.copy(alpha = 0.32f)
    }
    val containerColor = if (muted) {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    } else {
        accent.copy(alpha = 0.09f)
    }

    val subtitle = when {
        info.memo.isNotBlank() -> info.memo
        isLockedToOther -> "Locked to another wallet"
        info.hasHtlc -> "HTLC-locked eCash"
        info.hasP2pk -> "Locked Scruple eCash"
        hiddenInEmoji -> stringResource(R.string.scruple_token_hidden_in_emoji)
        else -> "Scruple eCash"
    }

    DisableSelection {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = containerColor,
            border = BorderStroke(1.dp, borderColor),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .then(
                    if (canRedeem) Modifier.clickable(onClick = triggerRedeem) else Modifier
                )
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .background(amountColor.copy(alpha = 0.16f), CircleShape)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_scruple_symbol),
                        contentDescription = "Scruple eCash",
                        tint = amountColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = formatGrains(info.totalAmount.value),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = amountColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (errorMessage != null) {
                        Text(
                            text = errorMessage!!,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                when {
                    isRedeeming -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = accent,
                            strokeWidth = 2.dp
                        )
                    }
                    isRedeemedByUs -> {
                        Text(
                            text = "✓ Redeemed",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = accent
                        )
                    }
                    isSpentByOther -> {
                        Text(
                            text = "Claimed",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    isLockedToOther || info.hasHtlc -> {
                        Text(
                            text = "Locked",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    scrupleTipUi?.onRedeemNoteToken != null -> {
                        Button(
                            onClick = triggerRedeem,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ScrupleGreen,
                                contentColor = Color.Black
                            )
                        ) {
                            Text(
                                text = "Redeem",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}
