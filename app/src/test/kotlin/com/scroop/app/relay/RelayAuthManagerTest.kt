package com.scroop.app.relay

import android.content.SharedPreferences
import com.scroop.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayAuthManagerTest {
    private class FakePrefs : SharedPreferences {
        val values = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = key in values
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var cleared = false

            override fun putString(key: String, value: String?) = also { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = also {
                pending[key] = values?.toSet()
            }
            override fun putInt(key: String, value: Int) = also { pending[key] = value }
            override fun putLong(key: String, value: Long) = also { pending[key] = value }
            override fun putFloat(key: String, value: Float) = also { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = also { pending[key] = value }
            override fun remove(key: String) = also { removed += key }
            override fun clear() = also { cleared = true }
            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (cleared) values.clear()
                removed.forEach { values.remove(it) }
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }

    private val dummySigner: suspend (String, String) -> NostrEvent = { _, _ ->
        NostrEvent("id", "pk", 22242, 0, emptyList(), "", "sig")
    }

    private fun newManager(prefs: SharedPreferences? = FakePrefs()): RelayAuthManager =
        RelayAuthManager(prefs).apply { setAuthSigner(dummySigner) }

    @Test
    fun deniedRelayNeverPromptsAgainOnSubsequentChallengesOrReconnects() {
        val prefs = FakePrefs()
        val manager = newManager(prefs)
        val url = "wss://private-dm.example.com"
        manager.markDmDeliveryTarget(url)

        assertNull(manager.onChallenge(url, "challenge-1", isTrusted = { false }))
        val pending = manager.pendingAuthRequest.value
        assertNotNull(pending)
        assertEquals(url, pending!!.relayUrl)

        assertTrue(manager.denyAuth(pending))
        assertNull(manager.pendingAuthRequest.value)
        assertTrue(manager.isDenied(url))
        assertFalse(manager.isApproved(url))

        // Subsequent challenge on same socket is silently ignored.
        assertNull(manager.onChallenge(url, "challenge-2", isTrusted = { false }))
        assertNull(manager.pendingAuthRequest.value)

        // Disconnect + reconnect with a fresh challenge is still silently ignored.
        manager.clearRelaySession(url)
        assertNull(manager.onChallenge(url, "challenge-3", isTrusted = { false }))
        assertNull(manager.pendingAuthRequest.value)

        // Full session reset (e.g. reconnectAll) still remembers denial.
        manager.clearSessions()
        assertNull(manager.onChallenge(url, "challenge-4", isTrusted = { false }))
        assertNull(manager.pendingAuthRequest.value)
    }

    @Test
    fun deniedRelayPersistsAcrossAppRestart() {
        val prefs = FakePrefs()
        val url = "wss://chat.example.com"

        val firstSession = newManager(prefs)
        firstSession.markGroupRelayAuthTarget(url)
        firstSession.onChallenge(url, "c1", isTrusted = { false })
        assertTrue(firstSession.denyAuth(firstSession.pendingAuthRequest.value!!))

        // Cold restart with the same SharedPreferences.
        val restarted = newManager(prefs)
        restarted.markGroupRelayAuthTarget(url)
        assertTrue(restarted.isDenied(url))
        assertNull(restarted.onChallenge(url, "c2", isTrusted = { false }))
        assertNull(restarted.pendingAuthRequest.value)
    }

    @Test
    fun urlNormalizationMatchesTrailingSlashCaseAndDefaultPort() {
        val prefs = FakePrefs()
        val manager = newManager(prefs)
        manager.markDmDeliveryTarget("WSS://Relay.Example.COM/")

        manager.onChallenge("WSS://Relay.Example.COM/", "c1", isTrusted = { false })
        assertTrue(manager.denyAuth(manager.pendingAuthRequest.value!!))

        assertTrue(manager.isDenied("wss://relay.example.com"))
        assertTrue(manager.isDenied("wss://relay.example.com/"))
        assertTrue(manager.isDenied("wss://relay.example.com:443"))
        assertNull(manager.onChallenge("wss://relay.example.com", "c2", isTrusted = { false }))
        assertNull(manager.onChallenge("wss://relay.example.com:443/", "c3", isTrusted = { false }))
        assertNull(manager.pendingAuthRequest.value)
    }

    @Test
    fun denyStillAppliesWhenChallengeRotatesOrSocketDropsBeforeTap() {
        val prefs = FakePrefs()
        val manager = newManager(prefs)
        val url = "wss://strict.example.com"
        manager.markDmDeliveryTarget(url)

        // Case 1: relay rotates challenge while user is tapping Deny on the previous request.
        manager.onChallenge(url, "c1", isTrusted = { false })
        val staleRequest = manager.pendingAuthRequest.value!!
        manager.onChallenge(url, "c2", isTrusted = { false })
        assertEquals("c2", manager.pendingAuthRequest.value?.challenge)

        assertTrue(manager.denyAuth(staleRequest))
        assertNull(manager.pendingAuthRequest.value)
        assertTrue(manager.isDenied(url))

        // Case 2: socket disconnects transiently while user is reading the dialog.
        val url2 = "wss://short-timeout.example.com"
        manager.markDmDeliveryTarget(url2)
        manager.onChallenge(url2, "c1", isTrusted = { false })
        val pending2 = manager.pendingAuthRequest.value!!
        manager.clearRelaySession(url2, dismissPendingPrompt = false)
        assertEquals(pending2, manager.pendingAuthRequest.value)

        assertTrue(manager.denyAuth(pending2))
        assertNull(manager.pendingAuthRequest.value)
        assertTrue(manager.isDenied(url2))
        assertNull(manager.onChallenge(url2, "c2", isTrusted = { false }))
        assertNull(manager.pendingAuthRequest.value)
    }

    @Test
    fun concurrentRelaysQueueStablyAndAdvanceOnDecision() {
        val manager = newManager()
        val relayA = "wss://a.example.com"
        val relayB = "wss://b.example.com"
        manager.markDmDeliveryTarget(relayA)
        manager.markDmDeliveryTarget(relayB)

        manager.onChallenge(relayA, "ca1", isTrusted = { false })
        manager.onChallenge(relayB, "cb1", isTrusted = { false })

        // Relay A stays at the head while B waits behind it.
        assertEquals(relayA, manager.pendingAuthRequest.value?.relayUrl)

        assertTrue(manager.denyAuth(manager.pendingAuthRequest.value!!))
        assertEquals(relayB, manager.pendingAuthRequest.value?.relayUrl)

        // Relay A challenging again must not interrupt Relay B's prompt.
        assertNull(manager.onChallenge(relayA, "ca2", isTrusted = { false }))
        assertEquals(relayB, manager.pendingAuthRequest.value?.relayUrl)

        // Approving Relay B returns its live request and clears the queue.
        val approved = manager.approveAuth(manager.pendingAuthRequest.value!!)
        assertNotNull(approved)
        assertEquals(relayB, approved!!.relayUrl)
        assertEquals("cb1", approved.challenge)
        assertNull(manager.pendingAuthRequest.value)
        assertTrue(manager.isApproved(relayB))
    }

    @Test
    fun approvePersistsAndUsesLatestChallengeOnRotationOrDisconnect() {
        val prefs = FakePrefs()
        val manager = newManager(prefs)
        val url = "wss://dm.example.com"
        manager.markDmDeliveryTarget(url)

        manager.onChallenge(url, "c1", isTrusted = { false })
        val stale = manager.pendingAuthRequest.value!!
        manager.onChallenge(url, "c2", isTrusted = { false })

        val toSend = manager.approveAuth(stale)
        assertNotNull(toSend)
        assertEquals("c2", toSend!!.challenge)
        assertTrue(manager.isApproved(url))

        // If socket dropped before tap, approval is still remembered for next reconnect.
        val url2 = "wss://dm2.example.com"
        manager.markDmDeliveryTarget(url2)
        manager.onChallenge(url2, "c1", isTrusted = { false })
        val pending2 = manager.pendingAuthRequest.value!!
        manager.clearRelaySession(url2, dismissPendingPrompt = false)
        assertNull(manager.approveAuth(pending2))
        assertTrue(manager.isApproved(url2))

        val autoAuth = manager.onChallenge(url2, "c2", isTrusted = { false })
        assertNotNull(autoAuth)
        assertEquals("c2", autoAuth!!.challenge)
    }

    @Test
    fun accountSwitchIsolatesDeniedRelaysAndRejectsStaleClicks() {
        val prefsA = FakePrefs()
        val prefsB = FakePrefs()
        val url = "wss://shared-dm.example.com"

        val manager = newManager(prefsA)
        manager.markDmDeliveryTarget(url)
        manager.onChallenge(url, "ca1", isTrusted = { false })
        val pendingFromA = manager.pendingAuthRequest.value!!
        assertTrue(manager.denyAuth(pendingFromA))
        assertTrue(manager.isDenied(url))

        // Switch to account B: account A's denial does not carry over.
        manager.rekeyPrefs(prefsB)
        manager.setAuthSigner(dummySigner)
        manager.markDmDeliveryTarget(url)
        assertFalse(manager.isDenied(url))

        // Stale click from account A before B has any prompt is ignored.
        assertFalse(manager.denyAuth(pendingFromA))
        assertFalse(manager.isDenied(url))

        // Account B gets prompted independently.
        manager.onChallenge(url, "cb1", isTrusted = { false })
        assertEquals(url, manager.pendingAuthRequest.value?.relayUrl)

        // Switching back to account A restores account A's persisted denial.
        manager.rekeyPrefs(prefsA)
        manager.setAuthSigner(dummySigner)
        manager.markDmDeliveryTarget(url)
        assertTrue(manager.isDenied(url))
        assertNull(manager.onChallenge(url, "ca2", isTrusted = { false }))
        assertNull(manager.pendingAuthRequest.value)
    }

    @Test
    fun deniedTakesPrecedenceOverApprovedInPrefsAndTrustedRelaysStillFollowConfig() {
        val prefs = FakePrefs()
        val url = "wss://conflict.example.com"
        prefs.edit()
            .putStringSet(RelayAuthManager.PREF_APPROVED_AUTH_RELAYS, mutableSetOf(url))
            .putStringSet(RelayAuthManager.PREF_DENIED_AUTH_RELAYS, mutableSetOf(url))
            .apply()

        val manager = newManager(prefs)
        manager.markDmDeliveryTarget(url)
        assertTrue(manager.isDenied(url))
        assertFalse(manager.isApproved(url))
        assertNull(manager.onChallenge(url, "c1", isTrusted = { false }))
        assertNull(manager.pendingAuthRequest.value)

        // If user explicitly adds the relay as a trusted pinned/DM relay with auth enabled,
        // trusted relay config takes effect without prompting.
        val trustedReq = manager.onChallenge(url, "c2", isTrusted = { true }, trustedAuthEnabled = true)
        assertNotNull(trustedReq)
        assertEquals("c2", trustedReq!!.challenge)
    }
}
