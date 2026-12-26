package com.scroop.app.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletModeStoreTest {

    private class FakeStorage : WalletModeStorage {
        val strings = mutableMapOf<String, String>()
        val booleans = mutableMapOf<String, Boolean>()

        override fun contains(key: String): Boolean =
            strings.containsKey(key) || booleans.containsKey(key)

        override fun getString(key: String): String? = strings[key]

        override fun getBoolean(key: String, default: Boolean): Boolean =
            booleans[key] ?: default

        override fun putString(key: String, value: String) {
            strings[key] = value
        }

        override fun putBoolean(key: String, value: Boolean) {
            booleans[key] = value
        }
    }

    @Test
    fun `bitcoin and scruple wallets can be enabled simultaneously`() {
        val store = WalletModeStore(FakeStorage())

        store.setScrupleEnabled(true)
        store.setBitcoinMode(WalletMode.SPARK)

        assertTrue(store.isScrupleEnabled())
        assertEquals(WalletMode.SPARK, store.getBitcoinMode())
        assertTrue(store.isAnyWalletConfigured())

        // Toggling UI tabs never disconnects either wallet
        store.setActiveTab(WalletTab.BITCOIN)
        assertEquals(WalletTab.BITCOIN, store.getActiveTab())
        assertTrue(store.isScrupleEnabled())
        assertEquals(WalletMode.SPARK, store.getBitcoinMode())

        store.setActiveTab(WalletTab.SCRUPLE)
        assertEquals(WalletTab.SCRUPLE, store.getActiveTab())
        assertTrue(store.isScrupleEnabled())
        assertEquals(WalletMode.SPARK, store.getBitcoinMode())
    }

    @Test
    fun `disconnecting bitcoin wallet keeps scruple enabled and vice versa`() {
        val store = WalletModeStore(FakeStorage())

        store.setScrupleEnabled(true)
        store.setBitcoinMode(WalletMode.NWC)

        store.setBitcoinMode(WalletMode.NONE)
        assertEquals(WalletMode.NONE, store.getBitcoinMode())
        assertTrue(store.isScrupleEnabled())
        assertTrue(store.isAnyWalletConfigured())

        store.setBitcoinMode(WalletMode.SPARK)
        store.setScrupleEnabled(false)
        assertEquals(WalletMode.SPARK, store.getBitcoinMode())
        assertFalse(store.isScrupleEnabled())
        assertTrue(store.isAnyWalletConfigured())
    }

    @Test
    fun `onboarding sequence enables both spark and scruple with scruple tab active`() {
        val store = WalletModeStore(FakeStorage())

        // Mirrors OnboardingViewModel.finishProfile: Spark first, then Scruple
        store.setMode(WalletMode.SPARK)
        store.setMode(WalletMode.SCRUPLE)

        assertEquals(WalletMode.SPARK, store.getBitcoinMode())
        assertTrue(store.isScrupleEnabled())
        assertEquals(WalletTab.SCRUPLE, store.getActiveTab())
        assertEquals(WalletMode.SCRUPLE, store.getMode())
    }

    @Test
    fun `logout via setMode NONE clears both wallets`() {
        val store = WalletModeStore(FakeStorage())
        store.setMode(WalletMode.NWC)
        store.setMode(WalletMode.SCRUPLE)

        store.setMode(WalletMode.NONE)

        assertEquals(WalletMode.NONE, store.getBitcoinMode())
        assertFalse(store.isScrupleEnabled())
        assertFalse(store.isAnyWalletConfigured())
    }

    @Test
    fun `migrates legacy onboarding account with shadowed spark mnemonic`() {
        val storage = FakeStorage()
        storage.putString("wallet_mode", WalletMode.SCRUPLE.name)
        val store = WalletModeStore(storage)

        store.migrateIfNeeded(
            hasSparkMnemonic = true,
            hasNwcConnection = false,
            hasScrupleWallet = true
        )

        assertEquals(WalletMode.SPARK, store.getBitcoinMode())
        assertTrue(store.isScrupleEnabled())
        assertEquals(WalletTab.SCRUPLE, store.getActiveTab())
    }

    @Test
    fun `migrates legacy nwc account without unexpectedly auto-enabling scruple`() {
        val storage = FakeStorage()
        storage.putString("wallet_mode", WalletMode.NWC.name)
        val store = WalletModeStore(storage)

        store.migrateIfNeeded(
            hasSparkMnemonic = false,
            hasNwcConnection = true,
            hasScrupleWallet = true
        )

        assertEquals(WalletMode.NWC, store.getBitcoinMode())
        assertFalse(store.isScrupleEnabled())
        assertEquals(WalletTab.BITCOIN, store.getActiveTab())
    }

    @Test
    fun `migration is idempotent and respects explicit user changes`() {
        val storage = FakeStorage()
        storage.putString("wallet_mode", WalletMode.SCRUPLE.name)
        val store = WalletModeStore(storage)

        store.migrateIfNeeded(
            hasSparkMnemonic = true,
            hasNwcConnection = false,
            hasScrupleWallet = true
        )
        // User explicitly disconnects Bitcoin later
        store.setBitcoinMode(WalletMode.NONE)

        // Subsequent migrations must not re-enable Bitcoin
        store.migrateIfNeeded(
            hasSparkMnemonic = true,
            hasNwcConnection = false,
            hasScrupleWallet = true
        )
        assertEquals(WalletMode.NONE, store.getBitcoinMode())
        assertTrue(store.isScrupleEnabled())
    }

    @Test
    fun `setBitcoinMode rejects SCRUPLE and normalizes to NONE`() {
        val store = WalletModeStore(FakeStorage())
        store.setBitcoinMode(WalletMode.SCRUPLE)
        assertEquals(WalletMode.NONE, store.getBitcoinMode())
    }

    @Test
    fun `a saved lightning balance unit falls back to sats`() {
        val storage = FakeStorage()
        storage.putString("balance_unit", "LIGHTNING")
        assertEquals(BalanceUnit.SATS, WalletModeStore(storage).getBalanceUnit())
    }
}
