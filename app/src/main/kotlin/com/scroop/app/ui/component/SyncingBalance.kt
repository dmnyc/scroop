package com.scroop.app.ui.component

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.scroop.app.R

/** Fades in and out while [active], for a balance that isn't up to date yet. */
@Composable
fun Modifier.syncPulse(active: Boolean): Modifier {
    if (!active) return this
    val alpha by rememberInfiniteTransition(label = "sync-pulse").animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "sync-pulse-alpha"
    )
    return graphicsLayer { this.alpha = alpha }
}

/** Stands in for a balance that isn't known yet, so it never reads as an empty wallet. */
@Composable
fun SyncingBalance() {
    Text(
        stringResource(R.string.wallet_syncing_balance),
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.syncPulse(true)
    )
}
