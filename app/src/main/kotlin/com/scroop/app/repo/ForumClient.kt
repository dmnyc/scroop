package com.scroop.app.repo

import android.util.Base64
import android.util.Log
import com.scroop.app.media.MediaCleaner
import com.scroop.app.nostr.Blossom
import com.scroop.app.nostr.ClientMessage
import com.scroop.app.nostr.Filter
import com.scroop.app.nostr.Nip7D
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.nostr.RelayMessage
import com.scroop.app.relay.HttpClientFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class ForumEcashMintInfo(
    val network: String,
    val url: String,
    val federationId: String?
)

data class ForumEcashConfig(
    val enabled: Boolean,
    val acceptedNetworks: List<String>,
    val mints: List<ForumEcashMintInfo>
)

data class ForumAppConfig(
    val relayUrl: String = "wss://talk.scruple.money",
    val requiredGrains: Long = 5_000L,
    val currencyName: String = "Scruple",
    val ticker: String = "XSL",
    val symbol: String = "℈",
    val network: String = "mainnet",
    val categories: List<Nip7D.ForumCategory> = Nip7D.DEFAULT_CATEGORIES,
    val blossomUrl: String = "https://talk.scruple.money/media",
    val blossomUploadMaxBytes: Long = 100L * 1024L * 1024L,
    val ecash: ForumEcashConfig = ForumEcashConfig(
        enabled = false,
        acceptedNetworks = emptyList(),
        mints = emptyList()
    )
) {
    val isMainnetEcashEnabled: Boolean
        get() = ecash.enabled &&
            ecash.acceptedNetworks.isNotEmpty() &&
            ecash.acceptedNetworks.all { it.equals("mainnet", ignoreCase = true) } &&
            ecash.mints.isNotEmpty() &&
            ecash.mints.all { it.network.equals("mainnet", ignoreCase = true) }
}

data class ForumInvoice(
    val id: String,
    val depositAddress: String,
    val network: String,
    val requiredGrains: Long,
    val receivedGrains: Long,
    val confirmedGrains: Long,
    val remainingGrains: Long,
    val confirmations: Int,
    val doubleSpendDetected: Boolean,
    val status: String,
    val txid: String?
)

data class ForumEcashReceipt(
    val id: String,
    val network: String,
    val federationId: String,
    val grossGrains: Long,
    val feeGrains: Long,
    val netGrains: Long,
    val receivedAt: Long
)

data class ForumAdmissionStatus(
    val pubkey: String,
    val npub: String,
    val whitelisted: Boolean,
    val whitelistedAt: Long?,
    val grantReason: String?,
    val invoice: ForumInvoice?,
    val ecashPayment: ForumEcashReceipt?
)

class ForumApiException(
    val statusCode: Int,
    val errorCode: String,
    override val message: String
) : Exception(message)

/**
 * HTTP client for Scruple Talk REST endpoints (`/api/config`, `/api/invoice`,
 * `/api/status/:pubkey`, `/api/pay/ecash`) and BUD-02/BUD-11 Blossom media uploads.
 */
class ForumApiClient {
    companion object {
        const val DEFAULT_BASE_URL = "https://talk.scruple.money"
        private const val TAG = "ForumApi"

        /**
         * Canonicalizes a mint URL (`scheme://host[:port][/path]` without trailing slash or
         * default ports 80/443) for exact mint matching without hostname substring heuristics.
         */
        fun normalizeMintUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
            if (host.isEmpty()) return null
            val portPart = when {
                uri.port == -1 -> ""
                scheme == "https" && uri.port == 443 -> ""
                scheme == "http" && uri.port == 80 -> ""
                else -> ":${uri.port}"
            }
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return "$scheme://$host$portPart$path"
        }

        /**
         * Validates a decoded SIP-0002 admission token strictly against the server's
         * configured mainnet mints/federations. Returns `null` when valid, or a user-facing
         * rejection reason otherwise.
         */
        fun validateMainnetAdmissionToken(
            config: ForumAppConfig,
            tokenFedId: String,
            tokenGatewayUrl: String,
            tokenAmountGrains: Long,
            hasP2pk: Boolean,
            hasHtlc: Boolean,
            walletFedIdByUrl: Map<String, String> = emptyMap()
        ): String? {
            if (!config.isMainnetEcashEnabled) {
                return "Mainnet eCash admission is not enabled on this forum server."
            }
            if (hasP2pk || hasHtlc) {
                return "Locked eCash tokens cannot be used for admission. Paste an unconditional mainnet bearer token."
            }
            if (tokenAmountGrains < config.requiredGrains) {
                return "eCash token carries ${com.scroop.app.repo.scruple.formatGrains(tokenAmountGrains)}, but admission requires at least ${com.scroop.app.repo.scruple.formatGrains(config.requiredGrains)}."
            }
            val mainnetMints = config.ecash.mints.filter { it.network.equals("mainnet", ignoreCase = true) }
            if (mainnetMints.isEmpty()) {
                return "No trusted mainnet eCash mints are configured on this forum server."
            }
            val normalizedTokenFed = tokenFedId.trim().lowercase()
            val normalizedTokenUrl = normalizeMintUrl(tokenGatewayUrl)
            val matchesConfiguredMainnetMint = mainnetMints.any { mint ->
                val mintUrl = normalizeMintUrl(mint.url)
                val effectiveFedId = mint.federationId?.trim()?.lowercase()
                    ?.takeIf { it.length == 64 }
                    ?: mintUrl?.let { walletFedIdByUrl[it]?.lowercase() }
                if (effectiveFedId != null) {
                    effectiveFedId == normalizedTokenFed
                } else {
                    mintUrl != null && mintUrl == normalizedTokenUrl
                }
            }
            if (!matchesConfiguredMainnetMint) {
                return "This eCash token is not from a mainnet federation accepted by this forum server."
            }
            return null
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun httpClient() = HttpClientFactory.createHttpClient(
        connectTimeoutSeconds = 15,
        readTimeoutSeconds = 60,
        writeTimeoutSeconds = 60
    )

    suspend fun fetchConfig(baseUrl: String): ForumAppConfig = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val obj = getJson("$cleanBase/api/config")
        parseAppConfig(obj, cleanBase)
    }

    suspend fun fetchStatus(baseUrl: String, pubkey: String): ForumAdmissionStatus = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val encoded = URLEncoder.encode(pubkey.trim(), "UTF-8")
        val obj = getJson("$cleanBase/api/status/$encoded")
        parseAdmissionStatus(obj)
    }

    suspend fun createOrGetInvoice(baseUrl: String, pubkey: String): ForumAdmissionStatus = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val body = buildJsonObject { put("pubkey", pubkey.trim()) }.toString()
        val obj = postJson("$cleanBase/api/invoice", body)
        parseAdmissionStatus(obj)
    }

    suspend fun payWithEcash(baseUrl: String, pubkey: String, token: String): ForumAdmissionStatus = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val body = buildJsonObject {
            put("pubkey", pubkey.trim())
            put("token", token.trim())
        }.toString()
        val obj = postJson("$cleanBase/api/pay/ecash", body)
        parseAdmissionStatus(obj)
    }

    /**
     * Fetch whitelisted forum member pubkeys via NIP-98 authenticated `GET /api/analytics/forum-summary`.
     * Returns an empty list gracefully if the server does not expose the endpoint or rejects auth.
     */
    suspend fun fetchForumMemberPubkeys(baseUrl: String, signer: NostrSigner): List<String> = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val url = "$cleanBase/api/analytics/forum-summary"
        val authEvent = signer.signEvent(
            kind = 27235,
            content = "",
            tags = listOf(listOf("u", url), listOf("method", "GET"))
        )
        val encodedAuth = Base64.encodeToString(
            authEvent.toJson().toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("Authorization", "Nostr $encodedAuth")
            .header("User-Agent", "Scroop/1.0 (Android; Nostr)")
            .build()
        val obj = executeJson(request)
        val out = LinkedHashSet<String>()
        runCatching { obj["memberPubkeys"]?.jsonArray }.getOrNull()?.forEach { el ->
            val pk = runCatching { el.jsonPrimitive.content.trim().lowercase() }.getOrNull()
            if (pk != null && pk.length == 64) out.add(pk)
        }
        runCatching { obj["postCountByAuthor"]?.jsonObject }.getOrNull()?.keys?.forEach { key ->
            val pk = key.trim().lowercase()
            if (pk.length == 64) out.add(pk)
        }
        out.toList()
    }

    /**
     * Upload media directly to the Scruple Talk Blossom server (`PUT <blossomUrl>/upload`)
     * using a BUD-11 `kind: 24242` Base64url authorization token scoped to the server host.
     */
    suspend fun uploadMedia(
        baseUrl: String,
        blossomUrl: String,
        sourceBytes: ByteArray,
        sourceMime: String,
        signer: NostrSigner
    ): String = withContext(Dispatchers.IO) {
        val resolvedBase = resolveBlossomBaseUrl(baseUrl, blossomUrl)
        if (resolvedBase.isEmpty()) {
            throw ForumApiException(0, "blossom_disabled", "Media uploads are disabled on this forum.")
        }
        // Throws, sending nothing, if the location can't be removed.
        val clean = MediaCleaner.forUpload(sourceBytes, sourceMime)
        val bytes = clean.bytes
        val mimeType = clean.mimeType
        val sha256 = Blossom.sha256Hex(bytes)
        val hostname = runCatching { URI(resolvedBase).host?.lowercase() }.getOrNull()
        val createdAt = System.currentTimeMillis() / 1000
        val tags = mutableListOf(
            listOf("t", "upload"),
            listOf("x", sha256),
            listOf("expiration", (createdAt + 3600).toString())
        )
        if (!hostname.isNullOrBlank()) {
            tags.add(listOf("server", hostname))
        }
        val authEvent = signer.signEvent(
            kind = Blossom.KIND_AUTH,
            content = "Upload media to Scruple Talk",
            tags = tags
        )
        val authB64Url = Base64.encodeToString(
            authEvent.toJson().toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        val request = Request.Builder()
            .url("$resolvedBase/upload")
            .put(bytes.toRequestBody(mimeType.toMediaType()))
            .header("Authorization", "Nostr $authB64Url")
            .header("Content-Type", mimeType)
            .header("X-SHA-256", sha256)
            .header("User-Agent", "Scroop/1.0 (Android; Nostr)")
            .build()

        httpClient().newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val reason = response.header("X-Reason")
                    ?.takeIf { it.isNotBlank() }
                    ?: raw.take(240).ifBlank { "Upload failed (HTTP ${response.code})" }
                throw ForumApiException(response.code, "blossom_upload_failed", reason)
            }
            val parsed = json.parseToJsonElement(raw).jsonObject
            parsed["url"]?.jsonPrimitive?.content
                ?: throw ForumApiException(response.code, "invalid_descriptor", "Blossom response missing url.")
        }
    }

    private fun resolveBlossomBaseUrl(serverBaseUrl: String, blossomUrl: String): String {
        val trimmed = blossomUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        val cleanBase = serverBaseUrl.trim().trimEnd('/')
        val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return "$cleanBase$path"
    }

    private fun getJson(url: String): JsonObject {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("User-Agent", "Scroop/1.0 (Android; Nostr)")
            .build()
        return executeJson(request)
    }

    private fun postJson(url: String, jsonBody: String): JsonObject {
        val request = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(jsonMediaType))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", "Scroop/1.0 (Android; Nostr)")
            .build()
        return executeJson(request)
    }

    private fun executeJson(request: Request): JsonObject {
        httpClient().newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val errCode = obj?.get("error")?.jsonPrimitive?.content ?: "http_${response.code}"
                val errMsg = obj?.get("message")?.jsonPrimitive?.content
                    ?: "Request failed (HTTP ${response.code})"
                Log.w(TAG, "${request.method} ${request.url} -> ${response.code} $errCode: $errMsg")
                throw ForumApiException(response.code, errCode, errMsg)
            }
            return obj ?: throw ForumApiException(response.code, "invalid_json", "Invalid JSON response from server.")
        }
    }

    internal fun parseAppConfig(obj: JsonObject, baseUrl: String): ForumAppConfig {
        val rawRelay = obj["relayUrl"]?.jsonPrimitive?.content?.trim().orEmpty()
        val relayUrl = if (rawRelay.isNotEmpty()) {
            rawRelay
        } else {
            val wsScheme = if (baseUrl.startsWith("https://", ignoreCase = true)) "wss://" else "ws://"
            wsScheme + baseUrl.removePrefix("https://").removePrefix("http://")
        }
        val categories = obj["categories"]?.jsonArray?.mapNotNull { el ->
            val c = el.jsonObject
            val slug = c["slug"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val name = c["name"]?.jsonPrimitive?.content ?: slug
            val desc = c["description"]?.jsonPrimitive?.content ?: ""
            val order = c["order"]?.jsonPrimitive?.intOrNull ?: 99
            Nip7D.ForumCategory(slug = slug, name = name, description = desc, order = order)
        }?.sortedBy { it.order }?.takeIf { it.isNotEmpty() } ?: Nip7D.DEFAULT_CATEGORIES

        val ecashObj = runCatching { obj["ecash"]?.jsonObject }.getOrNull()
        val ecash = if (ecashObj != null) {
            val rawEnabled = ecashObj["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
            val rawNetworks = ecashObj["acceptedNetworks"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.content.trim().lowercase().takeIf(String::isNotBlank) }
                ?.distinct()
                ?: emptyList()
            val mainnetNetworks = rawNetworks.filter { it == "mainnet" }
            val mints = ecashObj["mints"]?.jsonArray?.mapNotNull { el ->
                val m = el.jsonObject
                val net = m["network"]?.jsonPrimitive?.content?.trim()?.lowercase() ?: return@mapNotNull null
                if (net != "mainnet") return@mapNotNull null
                val url = m["url"]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val fedId = runCatching { m["federationId"]?.jsonPrimitive?.content }
                    .getOrNull()?.trim()?.lowercase()
                    ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                ForumEcashMintInfo(network = "mainnet", url = url, federationId = fedId)
            } ?: emptyList()
            // Strictly allowlist mainnet. Legacy servers with omitted/empty acceptedNetworks
            // still work if they advertise trusted mainnet mints; servers advertising only
            // non-mainnet networks (e.g. testnet/testnet4/signet) remain disabled.
            val effectiveNetworks = when {
                mainnetNetworks.isNotEmpty() -> mainnetNetworks
                rawNetworks.isEmpty() && mints.isNotEmpty() -> listOf("mainnet")
                else -> emptyList()
            }
            val enabled = rawEnabled && effectiveNetworks.isNotEmpty() && mints.isNotEmpty()
            ForumEcashConfig(enabled = enabled, acceptedNetworks = effectiveNetworks, mints = mints)
        } else {
            // Backwards-compatible default when talking to a relay that hasn't exposed `ecash` yet
            ForumEcashConfig(enabled = false, acceptedNetworks = emptyList(), mints = emptyList())
        }

        return ForumAppConfig(
            relayUrl = relayUrl,
            requiredGrains = obj["requiredGrains"]?.jsonPrimitive?.longOrNull ?: 5_000L,
            currencyName = obj["currencyName"]?.jsonPrimitive?.content ?: "Scruple",
            ticker = obj["ticker"]?.jsonPrimitive?.content ?: "XSL",
            symbol = obj["symbol"]?.jsonPrimitive?.content ?: "℈",
            network = obj["network"]?.jsonPrimitive?.content ?: "mainnet",
            categories = categories,
            blossomUrl = obj["blossomUrl"]?.jsonPrimitive?.content ?: "",
            blossomUploadMaxBytes = obj["blossomUploadMaxBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
            ecash = ecash
        )
    }

    internal fun parseAdmissionStatus(obj: JsonObject): ForumAdmissionStatus {
        val invObj = runCatching { obj["invoice"]?.jsonObject }.getOrNull()
        val invoice = invObj?.let {
            ForumInvoice(
                id = it["id"]?.jsonPrimitive?.content ?: "",
                depositAddress = it["depositAddress"]?.jsonPrimitive?.content ?: "",
                network = it["network"]?.jsonPrimitive?.content ?: "mainnet",
                requiredGrains = it["requiredGrains"]?.jsonPrimitive?.longOrNull ?: 5_000L,
                receivedGrains = it["receivedGrains"]?.jsonPrimitive?.longOrNull ?: 0L,
                confirmedGrains = it["confirmedGrains"]?.jsonPrimitive?.longOrNull ?: 0L,
                remainingGrains = it["remainingGrains"]?.jsonPrimitive?.longOrNull ?: 0L,
                confirmations = it["confirmations"]?.jsonPrimitive?.intOrNull ?: 0,
                doubleSpendDetected = it["doubleSpendDetected"]?.jsonPrimitive?.booleanOrNull ?: false,
                status = it["status"]?.jsonPrimitive?.content ?: "pending",
                txid = runCatching { it["txid"]?.jsonPrimitive?.content }
                    .getOrNull()?.takeIf { s -> s.isNotBlank() && s != "null" }
            )
        }

        val ecashObj = runCatching { obj["ecashPayment"]?.jsonObject }.getOrNull()
        val ecashPayment = ecashObj?.let {
            ForumEcashReceipt(
                id = it["id"]?.jsonPrimitive?.content ?: "",
                network = it["network"]?.jsonPrimitive?.content ?: "mainnet",
                federationId = it["federationId"]?.jsonPrimitive?.content ?: "",
                grossGrains = it["grossGrains"]?.jsonPrimitive?.longOrNull ?: 0L,
                feeGrains = it["feeGrains"]?.jsonPrimitive?.longOrNull ?: 0L,
                netGrains = it["netGrains"]?.jsonPrimitive?.longOrNull ?: 0L,
                receivedAt = it["receivedAt"]?.jsonPrimitive?.longOrNull ?: 0L
            )
        }

        return ForumAdmissionStatus(
            pubkey = obj["pubkey"]?.jsonPrimitive?.content ?: "",
            npub = obj["npub"]?.jsonPrimitive?.content ?: "",
            whitelisted = obj["whitelisted"]?.jsonPrimitive?.booleanOrNull ?: false,
            whitelistedAt = obj["whitelistedAt"]?.jsonPrimitive?.longOrNull,
            grantReason = runCatching { obj["grantReason"]?.jsonPrimitive?.content }
                .getOrNull()?.takeIf { it.isNotBlank() && it != "null" },
            invoice = invoice,
            ecashPayment = ecashPayment
        )
    }
}

sealed interface ForumConnectionState {
    data object Disconnected : ForumConnectionState
    data object Connecting : ForumConnectionState
    data object Authenticating : ForumConnectionState
    data object Connected : ForumConnectionState
    data class Restricted(val reason: String) : ForumConnectionState
    data class Error(val message: String) : ForumConnectionState
}

/**
 * Dedicated exclusive NIP-42 + NIP-70 WebSocket client for `talk.scruple.money`.
 * Automatically uses [HttpClientFactory.getRelayClient] so Scroop's Tor toggle is respected.
 */
class ForumRelayClient(
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "ForumRelay"
        private const val PROBE_SUB_ID = "__forum_probe__"
    }

    data class ActiveSubscription(
        val subId: String,
        val filters: List<Filter>,
        val onEvent: (NostrEvent) -> Unit,
        val onEose: (() -> Unit)? = null,
        val onClosed: ((String) -> Unit)? = null,
        @Volatile var sent: Boolean = false
    )

    private val _state = MutableStateFlow<ForumConnectionState>(ForumConnectionState.Disconnected)
    val state: StateFlow<ForumConnectionState> = _state.asStateFlow()

    @Volatile private var relayUrl: String = "wss://talk.scruple.money"
    @Volatile private var signer: NostrSigner? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var lastChallenge: String? = null
    @Volatile private var manuallyClosed = true
    private val authInFlight = AtomicBoolean(false)
    private val sendLock = Any()
    private val connectLock = Any()

    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0

    private val subscriptions = ConcurrentHashMap<String, ActiveSubscription>()
    private val pendingOks = ConcurrentHashMap<String, CompletableDeferred<Pair<Boolean, String>>>()

    fun configureAndConnect(url: String, activeSigner: NostrSigner?) {
        val normalized = Nip7D.normalizeRelayUrl(url)
        val sameUrl = normalized == relayUrl
        val sameSigner = signer?.pubkeyHex == activeSigner?.pubkeyHex && (signer != null) == (activeSigner != null)
        if (sameUrl && sameSigner && ws != null && _state.value !is ForumConnectionState.Error) {
            return
        }
        relayUrl = normalized
        signer = activeSigner
        if (activeSigner == null) {
            disconnect()
            return
        }
        disconnectInternal(manual = false)
        connect()
    }

    fun connect() {
        if (signer == null) return
        synchronized(connectLock) {
            if (ws != null) return
            manuallyClosed = false
            reconnectJob?.cancel()
            reconnectJob = null
            _state.value = ForumConnectionState.Connecting

            val request = try {
                Request.Builder()
                    .url(relayUrl)
                    .header("User-Agent", "Scroop/1.0 (Android; Nostr)")
                    .build()
            } catch (e: Exception) {
                _state.value = ForumConnectionState.Error("Invalid relay URL: $relayUrl")
                return
            }

            val socket = HttpClientFactory.getRelayClient().newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (ws !== webSocket) return
                    reconnectAttempts = 0
                    _state.value = ForumConnectionState.Authenticating
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (ws !== webSocket) return
                    handleMessage(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val isCurrent = synchronized(connectLock) {
                        if (ws === webSocket) {
                            ws = null
                            true
                        } else false
                    }
                    if (!isCurrent) return
                    onSocketDropped(t.message ?: "Unable to connect to forum relay.")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val isCurrent = synchronized(connectLock) {
                        if (ws === webSocket) {
                            ws = null
                            true
                        } else false
                    }
                    if (!isCurrent) return
                    onSocketDropped(reason.ifBlank { "Relay connection closed." })
                }
            })
            ws = socket
        }
    }

    fun disconnect() {
        disconnectInternal(manual = true)
    }

    private fun disconnectInternal(manual: Boolean) {
        manuallyClosed = manual
        reconnectJob?.cancel()
        reconnectJob = null
        lastChallenge = null
        authInFlight.set(false)
        failAllPending("Disconnected from forum relay.")
        for (sub in subscriptions.values) sub.sent = false

        val old = synchronized(connectLock) {
            val s = ws
            ws = null
            s
        }
        if (old != null) {
            synchronized(sendLock) {
                runCatching { old.close(1000, "client disconnect") }
            }
        }
        if (manual) {
            _state.value = ForumConnectionState.Disconnected
        }
    }

    /**
     * Immediately re-sends all active subscriptions on the SAME authenticated WebSocket
     * (e.g. right after eCash or 0-conf L1 payment whitelists the pubkey!).
     */
    fun retrySubscriptions() {
        if (signer == null) return
        val socket = ws
        if (socket == null) {
            connect()
            return
        }
        val current = _state.value
        if (current is ForumConnectionState.Restricted || current is ForumConnectionState.Connected) {
            _state.value = ForumConnectionState.Connected
            if (subscriptions.isEmpty()) {
                probeWhitelist()
            } else {
                for (sub in subscriptions.values) {
                    sub.sent = false
                    sendReq(sub)
                }
            }
        }
    }

    fun subscribe(
        subId: String,
        filters: List<Filter>,
        onEvent: (NostrEvent) -> Unit,
        onEose: (() -> Unit)? = null,
        onClosed: ((String) -> Unit)? = null
    ): () -> Unit {
        subscriptions[subId]?.let { existing ->
            if (existing.sent) sendClose(subId)
        }
        val sub = ActiveSubscription(subId, filters, onEvent, onEose, onClosed, sent = false)
        subscriptions[subId] = sub
        if (ws != null && _state.value is ForumConnectionState.Connected) {
            sendReq(sub)
        }
        return {
            if (subscriptions.remove(subId, sub) && sub.sent) {
                sendClose(subId)
            }
        }
    }

    suspend fun publish(event: NostrEvent, timeoutMs: Long = 20_000L): Result<NostrEvent> {
        if (ws == null) return Result.failure(IllegalStateException("Forum relay is not connected."))
        val st = _state.value
        if (st is ForumConnectionState.Restricted) {
            return Result.failure(IllegalStateException(st.reason))
        }
        if (st !is ForumConnectionState.Connected) {
            return Result.failure(IllegalStateException("Waiting for NIP-42 authentication."))
        }
        val deferred = CompletableDeferred<Pair<Boolean, String>>()
        pendingOks[event.id] = deferred
        val sent = sendRaw(ClientMessage.event(event))
        if (!sent) {
            pendingOks.remove(event.id)
            return Result.failure(IllegalStateException("Failed to send event to forum relay."))
        }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pendingOks.remove(event.id)
        if (result == null) {
            return Result.failure(IllegalStateException("Timed out waiting for relay confirmation."))
        }
        val (ok, msg) = result
        if (!ok) {
            if (msg.startsWith("restricted:")) {
                _state.value = ForumConnectionState.Restricted(msg)
            }
            return Result.failure(IllegalStateException(msg.ifBlank { "Relay rejected event." }))
        }
        return Result.success(event)
    }

    private fun handleMessage(text: String) {
        val msg = RelayMessage.parse(text) ?: return
        when (msg) {
            is RelayMessage.Auth -> {
                lastChallenge = msg.challenge
                performNip42Auth(msg.challenge)
            }
            is RelayMessage.Ok -> {
                pendingOks.remove(msg.eventId)?.complete(msg.accepted to msg.message)
            }
            is RelayMessage.EventMsg -> {
                val sub = subscriptions[msg.subscriptionId] ?: return
                scope.launch(Dispatchers.Default) {
                    if (msg.event.verifySignature()) {
                        sub.onEvent(msg.event)
                    }
                }
            }
            is RelayMessage.Eose -> {
                if (msg.subscriptionId == PROBE_SUB_ID) {
                    sendClose(PROBE_SUB_ID)
                    if (_state.value !is ForumConnectionState.Connected) {
                        _state.value = ForumConnectionState.Connected
                    }
                    return
                }
                subscriptions[msg.subscriptionId]?.onEose?.invoke()
            }
            is RelayMessage.Closed -> {
                val reason = msg.message
                if (reason.startsWith("restricted:")) {
                    for (s in subscriptions.values) s.sent = false
                    _state.value = ForumConnectionState.Restricted(reason)
                } else if (reason.startsWith("auth-required:") && lastChallenge != null) {
                    performNip42Auth(lastChallenge!!)
                }
                subscriptions[msg.subscriptionId]?.let { sub ->
                    sub.sent = false
                    sub.onClosed?.invoke(reason)
                }
            }
            is RelayMessage.Notice -> {
                Log.d(TAG, "NOTICE from $relayUrl: ${msg.message}")
            }
        }
    }

    private fun performNip42Auth(challenge: String) {
        val activeSigner = signer ?: return
        if (!authInFlight.compareAndSet(false, true)) return
        _state.value = ForumConnectionState.Authenticating

        scope.launch(Dispatchers.IO) {
            try {
                val authEvent = activeSigner.signEvent(
                    kind = Nip7D.KIND_AUTH,
                    content = "",
                    tags = Nip7D.buildAuthTags(relayUrl, challenge)
                )
                if (ws == null) return@launch
                val deferred = CompletableDeferred<Pair<Boolean, String>>()
                pendingOks[authEvent.id] = deferred
                if (!sendRaw(ClientMessage.auth(authEvent))) {
                    pendingOks.remove(authEvent.id)
                    return@launch
                }
                val res = withTimeoutOrNull(20_000L) { deferred.await() }
                pendingOks.remove(authEvent.id)
                if (res == null || !res.first) {
                    _state.value = ForumConnectionState.Error(
                        "NIP-42 authentication failed: ${res?.second ?: "timeout"}"
                    )
                    return@launch
                }

                _state.value = ForumConnectionState.Connected
                if (subscriptions.isEmpty()) {
                    probeWhitelist()
                } else {
                    for (sub in subscriptions.values) {
                        sub.sent = false
                        sendReq(sub)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "NIP-42 auth error", e)
                _state.value = ForumConnectionState.Error(e.message ?: "NIP-42 authentication failed.")
            } finally {
                authInFlight.set(false)
            }
        }
    }

    private fun probeWhitelist() {
        sendRaw(ClientMessage.req(PROBE_SUB_ID, Filter(kinds = listOf(Nip7D.KIND_FORUM_TOPIC), limit = 1)))
    }

    private fun sendReq(sub: ActiveSubscription) {
        sub.sent = true
        sendRaw(ClientMessage.req(sub.subId, sub.filters))
    }

    private fun sendClose(subId: String) {
        sendRaw(ClientMessage.close(subId))
    }

    private fun sendRaw(frame: String): Boolean {
        val socket = ws ?: return false
        return synchronized(sendLock) {
            runCatching { socket.send(frame) }.getOrDefault(false)
        }
    }

    private fun onSocketDropped(message: String) {
        lastChallenge = null
        authInFlight.set(false)
        failAllPending(message)
        for (sub in subscriptions.values) sub.sent = false

        if (manuallyClosed || signer == null) {
            _state.value = ForumConnectionState.Disconnected
            return
        }
        _state.value = ForumConnectionState.Error(message)
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        if (manuallyClosed || signer == null) return
        val delayMs = minOf(15_000L, 1_500L * (1L shl reconnectAttempts.coerceAtMost(4)))
        reconnectAttempts++
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            if (!manuallyClosed && ws == null && signer != null) {
                connect()
            }
        }
    }

    private fun failAllPending(reason: String) {
        val keys = pendingOks.keys.toList()
        for (k in keys) {
            pendingOks.remove(k)?.complete(false to reason)
        }
    }
}
