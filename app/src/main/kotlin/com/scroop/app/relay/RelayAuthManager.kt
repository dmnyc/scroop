package com.scroop.app.relay

import android.content.SharedPreferences
import androidx.core.content.edit
import com.scroop.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages NIP-42 relay AUTH decisions, persisted allow/deny lists, pending user
 * approval queue, and per-socket AUTH session state for [RelayPool].
 */
internal class RelayAuthManager(private var prefs: SharedPreferences? = null) {
    private val lock = Any()

    /** Signing lambda for NIP-42 AUTH, guarded by [lock]. */
    private var authSigner: (suspend (relayUrl: String, challenge: String) -> NostrEvent)? = null

    /** Normalized URLs tagged as recipient DM delivery relays (tier 2 for AUTH). */
    private val dmDeliveryTargets: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Normalized URLs of joined NIP-29 chat relays (tier 2 for AUTH). */
    private val groupRelayAuthTargets: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Normalized relay URLs the user has approved for AUTH — persisted across sessions. */
    private val userApprovedAuthRelays: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Normalized relay URLs the user has denied for AUTH — persisted across sessions. */
    private val userDeniedAuthRelays: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Active challenge session per normalized relay URL, guarded by [lock]. */
    private val authSessions = mutableMapOf<String, RelayPool.PendingAuthRequest>()

    /** Ordered queue of tier-2 relays awaiting user allow/deny, guarded by [lock]. */
    private val pendingAuthQueue = ArrayDeque<RelayPool.PendingAuthRequest>()

    /** Normalized relay URLs that have completed NIP-42 AUTH on their current socket. */
    private val authenticatedRelays: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val _pendingAuthRequest = MutableStateFlow<RelayPool.PendingAuthRequest?>(null)
    val pendingAuthRequest: StateFlow<RelayPool.PendingAuthRequest?> = _pendingAuthRequest

    init {
        loadFromPrefsLocked(prefs)
    }

    fun rekeyPrefs(newPrefs: SharedPreferences?, onAccountCleared: () -> Unit = {}) {
        synchronized(lock) {
            clearAccountStateLocked(onAccountCleared)
            prefs = newPrefs
            loadFromPrefsLocked(newPrefs)
        }
    }

    fun setAuthSigner(signer: (suspend (relayUrl: String, challenge: String) -> NostrEvent)?) {
        synchronized(lock) {
            clearSessionsLocked()
            authSigner = signer
        }
    }

    fun clearAccountState(onAccountCleared: () -> Unit = {}) {
        synchronized(lock) {
            clearAccountStateLocked(onAccountCleared)
        }
    }

    fun markDmDeliveryTarget(url: String) {
        val norm = normalizeUrl(url)
        synchronized(lock) {
            dmDeliveryTargets.add(norm)
        }
    }

    fun markGroupRelayAuthTarget(url: String) {
        val norm = normalizeUrl(url)
        synchronized(lock) {
            groupRelayAuthTargets.add(norm)
        }
    }

    fun autoApproveRelayAuth(url: String) {
        val norm = normalizeUrl(url)
        synchronized(lock) {
            dmDeliveryTargets.add(norm)
            userDeniedAuthRelays.remove(norm)
            userApprovedAuthRelays.add(norm)
        }
    }

    fun isAuthenticated(url: String): Boolean = normalizeUrl(url) in authenticatedRelays

    fun isApproved(url: String): Boolean = synchronized(lock) {
        normalizeUrl(url) in userApprovedAuthRelays
    }

    fun isDenied(url: String): Boolean = synchronized(lock) {
        normalizeUrl(url) in userDeniedAuthRelays
    }

    /**
     * Handle an incoming NIP-42 AUTH challenge for [url].
     * Returns a [RelayPool.PendingAuthRequest] when AUTH should be signed and sent immediately,
     * or null when ignored, denied, or queued for user approval.
     */
    fun onChallenge(
        url: String,
        challenge: String,
        isRelayActive: () -> Boolean = { true },
        isTrusted: () -> Boolean,
        trustedAuthEnabled: Boolean = true
    ): RelayPool.PendingAuthRequest? = synchronized(lock) {
        if (authSigner == null || !isRelayActive()) return null
        val norm = normalizeUrl(url)
        authSessions.remove(norm)
        authenticatedRelays.remove(norm)

        val trusted = isTrusted()
        val needsApproval = norm in dmDeliveryTargets || norm in groupRelayAuthTargets
        if (trusted && !trustedAuthEnabled) {
            removePendingLocked(norm)
            return null
        }
        if (!trusted && !needsApproval) {
            removePendingLocked(norm)
            return null
        }
        if (!trusted && norm in userDeniedAuthRelays) {
            removePendingLocked(norm)
            return null
        }

        val request = RelayPool.PendingAuthRequest(url, challenge)
        authSessions[norm] = request

        if (!trusted && norm !in userApprovedAuthRelays) {
            enqueuePendingLocked(request, norm)
            return null
        }

        removePendingLocked(norm)
        request
    }

    /**
     * Approve the currently presented AUTH request and persist the decision.
     * Returns the latest live [RelayPool.PendingAuthRequest] to sign & send, or null if
     * the request was stale/mismatched or the socket disconnected while awaiting approval.
     */
    fun approveAuth(request: RelayPool.PendingAuthRequest): RelayPool.PendingAuthRequest? = synchronized(lock) {
        val norm = normalizeUrl(request.relayUrl)
        val head = pendingAuthQueue.firstOrNull() ?: return null
        if (head !== request && normalizeUrl(head.relayUrl) != norm) return null

        userDeniedAuthRelays.remove(norm)
        userApprovedAuthRelays.add(norm)
        persistDecisionsLocked()
        removePendingLocked(norm)
        authSessions[norm]
    }

    /**
     * Deny the currently presented AUTH request and persist the denial so the relay
     * never prompts again. Returns true if the denial was applied.
     */
    fun denyAuth(request: RelayPool.PendingAuthRequest): Boolean = synchronized(lock) {
        val norm = normalizeUrl(request.relayUrl)
        val head = pendingAuthQueue.firstOrNull() ?: return false
        if (head !== request && normalizeUrl(head.relayUrl) != norm) return false

        userApprovedAuthRelays.remove(norm)
        userDeniedAuthRelays.add(norm)
        persistDecisionsLocked()
        authSessions.remove(norm)
        authenticatedRelays.remove(norm)
        removePendingLocked(norm)
        true
    }

    fun clearSessions() {
        synchronized(lock) {
            clearSessionsLocked()
        }
    }

    fun clearRelaySession(url: String, dismissPendingPrompt: Boolean = false) {
        val norm = normalizeUrl(url)
        synchronized(lock) {
            authSessions.remove(norm)
            authenticatedRelays.remove(norm)
            if (dismissPendingPrompt) {
                removePendingLocked(norm)
            }
        }
    }

    fun <T> prepareSend(
        request: RelayPool.PendingAuthRequest,
        resolveTarget: () -> T?
    ): Pair<suspend (String, String) -> NostrEvent, T>? = synchronized(lock) {
        val norm = normalizeUrl(request.relayUrl)
        if (authSessions[norm] !== request) return null
        val signer = authSigner ?: return null
        val target = resolveTarget() ?: return null
        signer to target
    }

    fun completeSend(
        request: RelayPool.PendingAuthRequest,
        signer: suspend (String, String) -> NostrEvent,
        sendIfStillValid: () -> Boolean
    ): Boolean = synchronized(lock) {
        val norm = normalizeUrl(request.relayUrl)
        if (authSigner !== signer || authSessions[norm] !== request) return false
        if (!sendIfStillValid()) return false
        authenticatedRelays.add(norm)
        true
    }

    private fun loadFromPrefsLocked(source: SharedPreferences?) {
        source?.getStringSet(PREF_APPROVED_AUTH_RELAYS, emptySet())
            ?.forEach { userApprovedAuthRelays.add(normalizeUrl(it)) }
        source?.getStringSet(PREF_DENIED_AUTH_RELAYS, emptySet())
            ?.forEach { userDeniedAuthRelays.add(normalizeUrl(it)) }
        // Denied wins if a relay was ever recorded in both sets.
        userApprovedAuthRelays.removeAll(userDeniedAuthRelays)
    }

    private fun persistDecisionsLocked() {
        prefs?.edit {
            putStringSet(PREF_APPROVED_AUTH_RELAYS, userApprovedAuthRelays.toSet())
            putStringSet(PREF_DENIED_AUTH_RELAYS, userDeniedAuthRelays.toSet())
        }
    }

    private fun clearAccountStateLocked(onAccountCleared: () -> Unit) {
        authSigner = null
        clearSessionsLocked()
        dmDeliveryTargets.clear()
        groupRelayAuthTargets.clear()
        userApprovedAuthRelays.clear()
        userDeniedAuthRelays.clear()
        onAccountCleared()
    }

    private fun clearSessionsLocked() {
        authSessions.clear()
        authenticatedRelays.clear()
        pendingAuthQueue.clear()
        _pendingAuthRequest.value = null
    }

    private fun enqueuePendingLocked(request: RelayPool.PendingAuthRequest, norm: String) {
        val idx = pendingAuthQueue.indexOfFirst { normalizeUrl(it.relayUrl) == norm }
        if (idx >= 0) {
            pendingAuthQueue[idx] = request
        } else {
            pendingAuthQueue.addLast(request)
        }
        _pendingAuthRequest.value = pendingAuthQueue.firstOrNull()
    }

    private fun removePendingLocked(norm: String) {
        if (pendingAuthQueue.removeAll { normalizeUrl(it.relayUrl) == norm }) {
            _pendingAuthRequest.value = pendingAuthQueue.firstOrNull()
        }
    }

    companion object {
        const val PREF_APPROVED_AUTH_RELAYS = "approved_auth_relays"
        const val PREF_DENIED_AUTH_RELAYS = "denied_auth_relays"

        internal fun normalizeUrl(url: String): String {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return trimmed
            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase() ?: return trimmed.trimEnd('/')
                if (scheme != "ws" && scheme != "wss") return trimmed.trimEnd('/')
                val host = uri.host?.lowercase() ?: return trimmed.trimEnd('/')
                val port = uri.port
                val effectivePort = when {
                    port < 0 -> ""
                    scheme == "ws" && port == 80 -> ""
                    scheme == "wss" && port == 443 -> ""
                    else -> ":$port"
                }
                val path = (uri.rawPath ?: "").trimEnd('/')
                val query = uri.rawQuery?.let { "?$it" } ?: ""
                "$scheme://$host$effectivePort$path$query"
            } catch (_: Exception) {
                trimmed.trimEnd('/')
            }
        }
    }
}
