package com.scroop.app.ui.component

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.scroop.app.R

/** Shared by the Publish button so the bar doesn't jump when the countdown starts. */
val PostBarHeight = 44.dp

/** Fraction of the undo window that has passed, from 0 to 1. */
internal fun countdownProgress(startedAt: Long, totalSeconds: Int, now: Long): Float =
    if (totalSeconds <= 0) 1f
    else ((now - startedAt) / (totalSeconds * 1000f)).coerceIn(0f, 1f)

/**
 * Undo window for a pending post: a round cancel button beside a bar that fills
 * until the post goes out. Tapping the bar posts immediately.
 *
 * @param startedAt when the countdown began, in [SystemClock.elapsedRealtime] time.
 */
@Composable
fun PostCountdownBar(
    secondsLeft: Int,
    totalSeconds: Int,
    startedAt: Long,
    onCancel: () -> Unit,
    onPostNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    var progress by remember(startedAt) { mutableFloatStateOf(0f) }
    LaunchedEffect(startedAt, totalSeconds) {
        do {
            withFrameMillis { }
            progress = countdownProgress(startedAt, totalSeconds, SystemClock.elapsedRealtime())
        } while (progress < 1f)
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(PostBarHeight)
                .clip(CircleShape)
                .background(colors.surfaceVariant)
                .clickable(role = Role.Button, onClick = onCancel)
        ) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.btn_undo),
                tint = colors.onSurface,
                modifier = Modifier.size(20.dp)
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .height(PostBarHeight)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onPostNow)
        ) {
            BarLayer(secondsLeft, colors.primary.copy(alpha = 0.25f), colors.onSurface)
            // Same label in the filled colors, revealed as the bar fills. Progress is
            // only read while drawing, so the animation never recomposes.
            BarLayer(
                secondsLeft,
                colors.primary,
                colors.onPrimary,
                Modifier
                    .clearAndSetSemantics { }
                    .drawWithContent {
                        clipRect(right = size.width * progress) { this@drawWithContent.drawContent() }
                    }
            )
        }
    }
}

@Composable
private fun BarLayer(secondsLeft: Int, background: Color, content: Color, modifier: Modifier = Modifier) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.fillMaxSize().background(background)
    ) {
        Text(
            text = stringResource(R.string.compose_post_now, secondsLeft),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = content,
            maxLines = 1
        )
    }
}
