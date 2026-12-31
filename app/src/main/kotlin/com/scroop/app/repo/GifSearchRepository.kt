package com.scroop.app.repo

import com.scroop.app.BuildConfig
import com.scroop.app.relay.HttpClientFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A request failed. [kind] picks the message the picker shows. */
class GifSearchException(val kind: GifErrorKind, cause: Throwable? = null) : Exception(kind.name, cause)

/**
 * Searches gifs.nostr.build with the key in `gifs.api.key`. Its guide lets native apps
 * send the key themselves.
 */
class GifSearchRepository(
    private val baseUrl: String = API_BASE,
    private val apiKey: String = BuildConfig.GIFS_NOSTR_BUILD_API_KEY,
    /** Asked for each time, since turning Tor on or off replaces it. */
    private val client: () -> OkHttpClient = { HttpClientFactory.getGeneralClient() }
) {

    companion object {
        const val API_BASE = "https://gifs.nostr.build/api/v1"

        /** Without a key there's nothing to search with, so the composer leaves the button out. */
        val isAvailable: Boolean get() = BuildConfig.GIFS_NOSTR_BUILD_API_KEY.isNotBlank()

        private val json = Json { ignoreUnknownKeys = true }
    }

    /** One page of results for [query] at [offset]; blank queries answer empty. */
    suspend fun search(query: String, offset: Int = 0): GifPage {
        if (clipQuery(query).isEmpty()) return GifPage(emptyList(), null)
        val body = request(gifSearchUrl(baseUrl, query, offset)) ?: return GifPage(emptyList(), null)
        return parseGifPage(body)
    }

    /** Search-term suggestions for [query]; blank queries answer empty. */
    suspend fun suggest(query: String): List<String> {
        if (clipQuery(query).isEmpty()) return emptyList()
        val body = request(gifSuggestUrl(baseUrl, query)) ?: return emptyList()
        return parseGifSuggestions(body)
    }

    /**
     * GETs [url] and parses the JSON. Every failure comes out as a [GifSearchException].
     * Canceling the coroutine stops the request.
     */
    private suspend fun request(url: String): JsonElement? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw GifSearchException(GifErrorKind.UNAVAILABLE)
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $apiKey")
            .build()
        val response = try {
            client().newCall(request).await()
        } catch (e: IOException) {
            throw GifSearchException(GifErrorKind.CONNECTION, e)
        }
        response.use {
            if (!it.isSuccessful) throw GifSearchException(gifErrorKind(it.code))
            // A body cut off midway, or one that isn't JSON, counts as a dropped connection.
            try {
                val text = it.body?.string() ?: return@withContext null
                json.parseToJsonElement(text)
            } catch (e: IOException) {
                throw GifSearchException(GifErrorKind.CONNECTION, e)
            } catch (e: SerializationException) {
                throw GifSearchException(GifErrorKind.CONNECTION, e)
            }
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        enqueue(object : okhttp3.Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isCancelled) return
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isCancelled) {
                    response.close()
                    return
                }
                cont.resume(response)
            }
        })
        cont.invokeOnCancellation { cancel() }
    }
}
