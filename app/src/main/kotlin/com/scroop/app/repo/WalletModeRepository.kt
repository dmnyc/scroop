package com.scroop.app.repo

import android.content.Context
import android.content.SharedPreferences

enum class WalletMode { NONE, NWC, SPARK, SCRUPLE }

/**
 * Which wallet view is currently selected in the Wallet screen.
 * Orthogonal to which wallets are connected: a user can have both a Scruple
 * wallet and a Bitcoin wallet (Spark or NWC) connected simultaneously and
 * toggle freely between the two tabs.
 */
enum class WalletTab { SCRUPLE, BITCOIN }

enum class BalanceUnit { BITCOIN, LIGHTNING, SATS }

internal interface WalletModeStorage {
    fun contains(key: String): Boolean
    fun getString(key: String): String?
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putString(key: String, value: String)
    fun putBoolean(key: String, value: Boolean)
}

private class SharedPrefsWalletModeStorage(
    private var prefs: SharedPreferences
) : WalletModeStorage {
    fun swap(newPrefs: SharedPreferences) {
        prefs = newPrefs
    }

    override fun contains(key: String): Boolean = prefs.contains(key)
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
}

/**
 * Core dual-wallet persistence logic, separated from Android [SharedPreferences]
 * so state transitions and legacy single-mode migrations can be unit-tested on the JVM.
 */
internal class WalletModeStore(private val storage: WalletModeStorage) {

    private fun getLegacyMode(): WalletMode {
        val name = storage.getString(KEY_LEGACY_MODE) ?: return WalletMode.NONE
        return try { WalletMode.valueOf(name) } catch (_: Exception) { WalletMode.NONE }
    }

    /**
     * One-time migration from the legacy single `wallet_mode` preference into
     * independent `bitcoin_wallet_mode`, `scruple_enabled`, and `active_wallet_tab`
     * keys. Restores any Spark or NWC credentials that were previously shadowed by
     * `wallet_mode = SCRUPLE` (for example after onboarding, which provisions both).
     */
    fun migrateIfNeeded(
        hasSparkMnemonic: Boolean,
        hasNwcConnection: Boolean,
        hasScrupleWallet: Boolean
    ) {
        val legacy = getLegacyMode()
        if (!storage.contains(KEY_BITCOIN_MODE)) {
            val btcMode = when {
                legacy == WalletMode.SPARK -> WalletMode.SPARK
                legacy == WalletMode.NWC -> WalletMode.NWC
                hasSparkMnemonic -> WalletMode.SPARK
                hasNwcConnection -> WalletMode.NWC
                else -> WalletMode.NONE
            }
            storage.putString(KEY_BITCOIN_MODE, btcMode.name)
        }
        if (!storage.contains(KEY_SCRUPLE_ENABLED)) {
            val scrupleOn = legacy == WalletMode.SCRUPLE || (legacy == WalletMode.NONE && hasScrupleWallet)
            storage.putBoolean(KEY_SCRUPLE_ENABLED, scrupleOn)
        }
        if (!storage.contains(KEY_ACTIVE_TAB)) {
            val tab = when (legacy) {
                WalletMode.SPARK, WalletMode.NWC -> WalletTab.BITCOIN
                else -> WalletTab.SCRUPLE
            }
            storage.putString(KEY_ACTIVE_TAB, tab.name)
        }
    }

    /** Configured Bitcoin/Lightning wallet: [WalletMode.SPARK], [WalletMode.NWC], or [WalletMode.NONE]. */
    fun getBitcoinMode(): WalletMode {
        val parsed = if (storage.contains(KEY_BITCOIN_MODE)) {
            val name = storage.getString(KEY_BITCOIN_MODE) ?: return WalletMode.NONE
            try { WalletMode.valueOf(name) } catch (_: Exception) { WalletMode.NONE }
        } else {
            getLegacyMode()
        }
        return when (parsed) {
            WalletMode.SPARK, WalletMode.NWC -> parsed
            else -> WalletMode.NONE
        }
    }

    fun setBitcoinMode(mode: WalletMode) {
        val normalized = when (mode) {
            WalletMode.SPARK, WalletMode.NWC -> mode
            else -> WalletMode.NONE
        }
        storage.putString(KEY_BITCOIN_MODE, normalized.name)
    }

    fun isScrupleEnabled(): Boolean {
        return if (storage.contains(KEY_SCRUPLE_ENABLED)) {
            storage.getBoolean(KEY_SCRUPLE_ENABLED, false)
        } else {
            getLegacyMode() == WalletMode.SCRUPLE
        }
    }

    fun setScrupleEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_SCRUPLE_ENABLED, enabled)
    }

    fun getActiveTab(): WalletTab {
        if (storage.contains(KEY_ACTIVE_TAB)) {
            val name = storage.getString(KEY_ACTIVE_TAB)
            if (name != null) {
                try { return WalletTab.valueOf(name) } catch (_: Exception) {}
            }
        }
        return if (getBitcoinMode() != WalletMode.NONE && !isScrupleEnabled()) {
            WalletTab.BITCOIN
        } else {
            WalletTab.SCRUPLE
        }
    }

    fun setActiveTab(tab: WalletTab) {
        storage.putString(KEY_ACTIVE_TAB, tab.name)
    }

    fun isAnyWalletConfigured(): Boolean = isScrupleEnabled() || getBitcoinMode() != WalletMode.NONE

    /**
     * Effective active mode for legacy callers. Prefers the currently selected tab's
     * wallet when configured, otherwise falls back to whichever wallet is connected.
     */
    fun getMode(): WalletMode {
        val btc = getBitcoinMode()
        val scruple = isScrupleEnabled()
        return when (getActiveTab()) {
            WalletTab.SCRUPLE -> when {
                scruple -> WalletMode.SCRUPLE
                btc != WalletMode.NONE -> btc
                else -> WalletMode.NONE
            }
            WalletTab.BITCOIN -> when {
                btc != WalletMode.NONE -> btc
                scruple -> WalletMode.SCRUPLE
                else -> WalletMode.NONE
            }
        }
    }

    /**
     * Backward-compatible setter used by onboarding and logout:
     * - [WalletMode.SCRUPLE] enables Scruple and selects the Scruple tab without clearing Bitcoin.
     * - [WalletMode.SPARK] / [WalletMode.NWC] sets the Bitcoin wallet and selects the Bitcoin tab without clearing Scruple.
     * - [WalletMode.NONE] clears both wallets (used on full account logout).
     */
    fun setMode(mode: WalletMode) {
        when (mode) {
            WalletMode.SCRUPLE -> {
                setScrupleEnabled(true)
                setActiveTab(WalletTab.SCRUPLE)
            }
            WalletMode.SPARK, WalletMode.NWC -> {
                setBitcoinMode(mode)
                setActiveTab(WalletTab.BITCOIN)
            }
            WalletMode.NONE -> {
                setBitcoinMode(WalletMode.NONE)
                setScrupleEnabled(false)
            }
        }
        storage.putString(KEY_LEGACY_MODE, mode.name)
    }

    fun getBalanceUnit(): BalanceUnit {
        val name = storage.getString(KEY_BALANCE_UNIT) ?: return BalanceUnit.SATS
        return try { BalanceUnit.valueOf(name) } catch (_: Exception) { BalanceUnit.SATS }
    }

    fun setBalanceUnit(unit: BalanceUnit) {
        storage.putString(KEY_BALANCE_UNIT, unit.name)
    }

    fun isAutoCreateSkipped(): Boolean = storage.getBoolean(KEY_AUTO_CREATE_SKIPPED, false)

    fun setAutoCreateSkipped(skipped: Boolean) {
        storage.putBoolean(KEY_AUTO_CREATE_SKIPPED, skipped)
    }

    companion object {
        private const val KEY_LEGACY_MODE = "wallet_mode"
        private const val KEY_BITCOIN_MODE = "bitcoin_wallet_mode"
        private const val KEY_SCRUPLE_ENABLED = "scruple_enabled"
        private const val KEY_ACTIVE_TAB = "active_wallet_tab"
        private const val KEY_BALANCE_UNIT = "balance_unit"
        private const val KEY_AUTO_CREATE_SKIPPED = "auto_create_skipped"
    }
}

class WalletModeRepository(private val context: Context, pubkeyHex: String? = null) {

    private val storage = SharedPrefsWalletModeStorage(
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    )
    private val store = WalletModeStore(storage)

    fun reload(pubkeyHex: String?) {
        storage.swap(context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE))
    }

    fun migrateIfNeeded(
        hasSparkMnemonic: Boolean,
        hasNwcConnection: Boolean,
        hasScrupleWallet: Boolean
    ) = store.migrateIfNeeded(hasSparkMnemonic, hasNwcConnection, hasScrupleWallet)

    fun getBitcoinMode(): WalletMode = store.getBitcoinMode()

    fun setBitcoinMode(mode: WalletMode) = store.setBitcoinMode(mode)

    fun isScrupleEnabled(): Boolean = store.isScrupleEnabled()

    fun setScrupleEnabled(enabled: Boolean) = store.setScrupleEnabled(enabled)

    fun getActiveTab(): WalletTab = store.getActiveTab()

    fun setActiveTab(tab: WalletTab) = store.setActiveTab(tab)

    fun isAnyWalletConfigured(): Boolean = store.isAnyWalletConfigured()

    fun getMode(): WalletMode = store.getMode()

    fun setMode(mode: WalletMode) = store.setMode(mode)

    fun getBalanceUnit(): BalanceUnit = store.getBalanceUnit()

    fun setBalanceUnit(unit: BalanceUnit) = store.setBalanceUnit(unit)

    /**
     * True once the user has explicitly disconnected a wallet on this account.
     * Disables the first-entry auto-creation of the default Spark wallet so the
     * user isn't surprised by it reappearing after they deliberately removed it.
     */
    fun isAutoCreateSkipped(): Boolean = store.isAutoCreateSkipped()

    fun setAutoCreateSkipped(skipped: Boolean) = store.setAutoCreateSkipped(skipped)

    companion object {
        private fun prefsName(pubkeyHex: String?) =
            if (pubkeyHex != null) "wisp_wallet_mode_$pubkeyHex" else "wisp_wallet_mode"
    }
}
