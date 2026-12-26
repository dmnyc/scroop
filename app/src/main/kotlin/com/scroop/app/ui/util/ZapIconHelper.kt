package com.scroop.app.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.scroop.app.repo.FiatPreferences

/**
 * True when the lightning-bolt drawable should be used in place of the Bitcoin
 * (₿) symbol. Fiat Mode uses the bolt so the ₿ symbol never appears while the
 * app is showing fiat amounts.
 */
@Composable
fun useBoltIcon(): Boolean = isFiatMode()

/**
 * True when fiat mode is active — callers can use this to show
 * a fiat-specific icon (e.g. coin stack) instead of the bolt.
 */
@Composable
fun isFiatMode(): Boolean {
    val context = LocalContext.current
    val fiatMode by FiatPreferences.get(context).fiatMode.collectAsState()
    return fiatMode
}
