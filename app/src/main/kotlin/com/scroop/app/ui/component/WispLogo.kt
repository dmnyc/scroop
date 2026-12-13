package com.scroop.app.ui.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scroop.app.R

/**
 * The Scroop app logo — cute green grain-spirit wearing a golden straw farmer hat.
 *
 * @param size The overall size of the logo mark (icon only)
 * @param showText Whether to show the "Scroop" wordmark below the icon
 */
@Composable
fun WispLogo(
    modifier: Modifier = Modifier,
    size: Dp = 80.dp,
    showText: Boolean = true
) {
    val primary = MaterialTheme.colorScheme.primary

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_wisp_logo),
            contentDescription = stringResource(R.string.cd_wisp_logo),
            tint = Color.Unspecified,
            modifier = Modifier.size(size)
        )

        if (showText) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Scroop",
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp
                ),
                color = primary
            )
        }
    }
}
