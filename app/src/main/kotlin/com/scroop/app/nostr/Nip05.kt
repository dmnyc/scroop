package com.scroop.app.nostr

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

enum class Nip05Result {
    /** Pubkey matches the NIP-05 record. */
    VERIFIED,
    /** Server responded but pubkey does not match — possible impersonation. */
    MISMATCH,
    /** Could not reach server or parse response — temporary/unknown failure. */
    ERROR
}

object Nip05 {
    private val json = Json { ignoreUnknownKeys = true }
    private val PUBKEY_HEX = Regex("^[0-9a-f]{64}$")

    /**
     * Verify a NIP-05 identifier against a pubkey.
     * Parses "local@domain", fetches https://domain/.well-known/nostr.json?name=local,
     * and checks that names[local] matches the given pubkey hex.
     *
     * Returns [Nip05Result.VERIFIED] on match, [Nip05Result.MISMATCH] when the server
     * responds with a different pubkey, or [Nip05Result.ERROR] on network/parse failures.
     */
    suspend fun verify(identifier: String, pubkeyHex: String, httpClient: OkHttpClient): Nip05Result =
        withContext(Dispatchers.IO) {
            try {
                val parts = identifier.split("@", limit = 2)
                if (parts.size != 2) return@withContext Nip05Result.ERROR

                val local = parts[0].ifEmpty { return@withContext Nip05Result.ERROR }
                val domain = parts[1].ifEmpty { return@withContext Nip05Result.ERROR }

                val request = request(local, domain) ?: return@withContext Nip05Result.ERROR
                val response = httpClient.newCall(request).await()

                response.use {
                    if (!it.isSuccessful) return@withContext Nip05Result.ERROR

                    val body = it.text() ?: return@withContext Nip05Result.ERROR
                    val root = json.parseToJsonElement(body).jsonObject
                    val names = root["names"]?.jsonObject ?: return@withContext Nip05Result.MISMATCH
                    // Case-insensitive lookup per NIP-05 spec (servers may return capitalized keys)
                    val registeredPubkey = (names[local] ?: names.entries.firstOrNull { entry ->
                        entry.key.equals(local, ignoreCase = true)
                    }?.value)?.jsonPrimitive?.content
                        ?: return@withContext Nip05Result.MISMATCH

                    if (registeredPubkey.equals(pubkeyHex, ignoreCase = true))
                        Nip05Result.VERIFIED
                    else
                        Nip05Result.MISMATCH
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Nip05Result.ERROR
            }
        }

    data class Resolved(val pubkey: String, val relays: List<String>)

    /**
     * Look up the pubkey (and any relay hints) registered for a NIP-05 identifier.
     * An empty local part (`@domain`) resolves as the root `_@domain`.
     * Returns null when the name isn't registered or the server can't be reached.
     */
    suspend fun resolve(identifier: String, httpClient: OkHttpClient): Resolved? =
        withContext(Dispatchers.IO) {
            try {
                val parts = identifier.split("@", limit = 2)
                if (parts.size != 2) return@withContext null
                val local = parts[0].ifEmpty { "_" }
                val domain = parts[1].ifEmpty { return@withContext null }

                val request = request(local, domain) ?: return@withContext null
                httpClient.newCall(request).await().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val body = response.text() ?: return@withContext null
                    val root = json.parseToJsonElement(body).jsonObject
                    val names = root["names"]?.jsonObject ?: return@withContext null
                    val pubkey = (names[local] ?: names.entries.firstOrNull { entry ->
                        entry.key.equals(local, ignoreCase = true)
                    }?.value)?.jsonPrimitive?.content?.lowercase()
                        ?: return@withContext null
                    if (!PUBKEY_HEX.matches(pubkey)) return@withContext null
                    // Only trust wss:// hints; drop malformed entries instead of
                    // letting one bad element discard the whole hint list.
                    val relays = try {
                        root["relays"]?.jsonObject?.entries
                            ?.firstOrNull { it.key.equals(pubkey, ignoreCase = true) }?.value?.jsonArray
                            ?.mapNotNull { entry ->
                                runCatching { entry.jsonPrimitive.content.trim() }.getOrNull()
                            }
                            ?.filter { it.startsWith("wss://") }
                            ?.distinct()
                            ?: emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    Resolved(pubkey, relays)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    /** Null if [domain] is more than a host and port. */
    internal fun request(local: String, domain: String): Request? {
        val site = "https://$domain/".toHttpUrlOrNull() ?: return null
        if (domain.any { it in "/?#@\\" }) return null
        val url = site.newBuilder().addPathSegments(".well-known/nostr.json").addQueryParameter("name", local).build()
        return Request.Builder().url(url).build()
    }

    /** The answer, or null if it is larger than any real one. */
    private fun Response.text(): String? {
        val source = body?.source() ?: return null
        return if (source.request(MAX_BYTES + 1)) null else source.readUtf8()
    }

    /** Runs the call without holding a thread, and stops it when the caller is canceled. */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) =
                cont.resume(response) { _, late, _ -> late.close() }

            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        })
    }

    private const val MAX_BYTES = 1024L * 1024
}
