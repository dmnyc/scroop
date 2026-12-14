package com.scroop.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.scroop.app.nostr.NipScrupleTips
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.ProfileData
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ProfileRepository internal constructor(prefs: SharedPreferences, val avatarDir: File) : AutoCloseable {
    private companion object {
        /** Bump when ProfileData gains fields that need a cache re-parse. */
        const val SCHEMA_VERSION = 2

        /**
         * Cached ProfileData is parsed JSON, so profiles stored before a new
         * field existed (e.g. clinkOffer) deserialize without it — and the
         * timestamp guard in [PersistedMetadataCache.update] blocks re-parsing an
         * unchanged kind-0. On schema bump, drop the stored timestamps (keeping the
         * profiles) so the next received event re-parses with the new fields.
         * Runs before the cache is constructed so the migration is visible on load.
         */
        private fun migratedPrefs(context: Context): SharedPreferences {
            val prefs = context.getSharedPreferences("wisp_profiles", Context.MODE_PRIVATE)
            if (prefs.getInt("schema_version", 0) >= SCHEMA_VERSION) return prefs
            val editor = prefs.edit()
            prefs.all.keys.filter { it.startsWith("p_ts_") }.forEach { editor.remove(it) }
            editor.putInt("schema_version", SCHEMA_VERSION).apply()
            return prefs
        }
    }

    constructor(context: Context) : this(
        migratedPrefs(context),
        File(context.filesDir, "avatars").also { it.mkdirs() }
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = PersistedMetadataCache<ProfileData>(
        prefs, "p_",
        encode = { json.encodeToString(it) },
        decode = { json.decodeFromString<ProfileData>(it) },
        onFailure = { Log.w("ProfileRepository", "Metadata write failed", it) }
    )
    private val scrupleConfigCache = PersistedMetadataCache<NipScrupleTips.ScrupleTipConfig>(
        prefs, "sc_",
        encode = { json.encodeToString(it) },
        decode = { json.decodeFromString<NipScrupleTips.ScrupleTipConfig>(it) },
        onFailure = { Log.w("ProfileRepository", "Scruple tip config write failed", it) }
    )

    fun updateFromEvent(event: NostrEvent): ProfileData? {
        if (event.kind != 0) return null
        val profile = ProfileData.fromEvent(event) ?: return null
        if (!cache.update(event.pubkey, profile, event.created_at)) return null
        val scrupleConfig = scrupleConfigCache.get(event.pubkey)
        return if (scrupleConfig != null) profile.withScrupleTipConfig(scrupleConfig) else profile
    }

    /** Ingest a replaceable `kind:10022` Scruple Tip configuration event. */
    fun updateScrupleConfigFromEvent(event: NostrEvent): NipScrupleTips.ScrupleTipConfig? {
        if (event.kind != NipScrupleTips.KIND_CONFIG) return null
        val config = NipScrupleTips.parseConfig(event) ?: return null
        return if (scrupleConfigCache.update(event.pubkey, config, event.created_at)) config else null
    }

    fun getScrupleTipConfig(pubkey: String): NipScrupleTips.ScrupleTipConfig? =
        scrupleConfigCache.get(pubkey)

    fun get(pubkey: String): ProfileData? {
        val base = cache.get(pubkey)
        val scrupleConfig = scrupleConfigCache.get(pubkey)
        return when {
            base != null && scrupleConfig != null -> base.withScrupleTipConfig(scrupleConfig)
            base != null -> base
            else -> null
        }
    }

    fun has(pubkey: String): Boolean = cache.get(pubkey) != null

    fun search(query: String, limit: Int = 10): List<ProfileData> {
        if (query.isBlank()) return emptyList()
        val lowerQuery = query.lowercase()
        return cache.values().filter { profile ->
            profile.name?.lowercase()?.contains(lowerQuery) == true ||
            profile.displayName?.lowercase()?.contains(lowerQuery) == true ||
            profile.nip05?.lowercase()?.contains(lowerQuery) == true
        }.take(limit)
    }

    suspend fun flush() {
        cache.flush()
        scrupleConfigCache.flush()
    }

    override fun close() {
        cache.close()
        scrupleConfigCache.close()
    }

    suspend fun shutdown() {
        cache.shutdown()
        scrupleConfigCache.shutdown()
    }

    /**
     * Returns a local File for the user's cached avatar, or null if not cached.
     */
    fun getLocalAvatar(pubkey: String): File? {
        val file = File(avatarDir, pubkey)
        return if (file.exists() && file.length() > 0) file else null
    }

    /**
     * Downloads the avatar from [url] and saves it to local storage.
     * Call from a coroutine — runs on IO dispatcher.
     */
    suspend fun cacheAvatar(pubkey: String, url: String) {
        withContext(Dispatchers.IO) {
            try {
                val file = File(avatarDir, pubkey)
                val connection = java.net.URL(url).openConnection()
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.getInputStream().use { input ->
                    file.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                Log.d("ProfileRepository", "Cached avatar for ${pubkey.take(8)} (${file.length()} bytes)")
            } catch (e: Exception) {
                Log.e("ProfileRepository", "Failed to cache avatar for ${pubkey.take(8)}", e)
            }
        }
    }

}
