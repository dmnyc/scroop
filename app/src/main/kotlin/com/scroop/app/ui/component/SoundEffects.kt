package com.scroop.app.ui.component

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool

/**
 * Pure-JVM state machine backing [SharedSoundEffects] so sound deduplication and
 * load-completion playback can be unit-tested without Android's `SoundPool`.
 */
internal class SoundEffectCache(
    private val loadSound: (rawResName: String) -> Int,
    private val playSound: (soundId: Int, volume: Float) -> Unit
) {
    private class Entry(
        val soundId: Int,
        var loaded: Boolean = false,
        var pendingVolume: Float? = null
    )

    private val lock = Any()
    private val byName = HashMap<String, Entry>()
    private val byId = HashMap<Int, Entry>()
    private val missing = HashSet<String>()

    fun play(rawResName: String, volume: Float) {
        val playNowId: Int?
        synchronized(lock) {
            if (rawResName in missing) return
            val existing = byName[rawResName]
            if (existing != null) {
                if (existing.loaded) {
                    playNowId = existing.soundId
                } else {
                    existing.pendingVolume = volume
                    return
                }
            } else {
                val id = try {
                    loadSound(rawResName)
                } catch (_: Exception) {
                    return
                }
                if (id <= 0) {
                    missing.add(rawResName)
                    return
                }
                val entry = Entry(soundId = id, loaded = false, pendingVolume = volume)
                byName[rawResName] = entry
                byId[id] = entry
                return
            }
        }
        if (playNowId != null) {
            try {
                playSound(playNowId, volume)
            } catch (_: Exception) {
            }
        }
    }

    fun onLoadComplete(sampleId: Int, status: Int) {
        val pendingVol: Float? = synchronized(lock) {
            val entry = byId[sampleId] ?: return@synchronized null
            if (status == 0) {
                entry.loaded = true
                val vol = entry.pendingVolume
                entry.pendingVolume = null
                vol
            } else {
                entry.pendingVolume = null
                null
            }
        }
        if (pendingVol != null) {
            try {
                playSound(sampleId, pendingVol)
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Process-wide lazy [SoundPool] shared by zap, Scruple tip, notification, and reply burst effects.
 *
 * Creating a `SoundPool` per composable inside a scrolling feed (`ActionBar` -> `ZapBurstEffect` /
 * `ScrupleBurstEffect`) spawns two `c2.android.mp3.decoder` `MediaCodec` pipelines for every card
 * that enters composition, burning CPU/memory, leaking unclosed resources, and flooding logcat.
 * Sharing one pool on `applicationContext` and loading each sound lazily on first play eliminates
 * all per-card codec churn while preserving playback on the very first trigger.
 */
internal object SharedSoundEffects {
    private val lock = Any()
    private var pool: SoundPool? = null
    private var cache: SoundEffectCache? = null

    fun play(context: Context, rawResName: String, volume: Float) {
        val appContext = context.applicationContext ?: context
        val effectCache = synchronized(lock) {
            cache ?: createCacheLocked(appContext).also { cache = it }
        } ?: return
        effectCache.play(rawResName, volume)
    }

    private fun createCacheLocked(appContext: Context): SoundEffectCache? {
        val soundPool = pool ?: try {
            SoundPool.Builder()
                .setMaxStreams(4)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .build()
        } catch (_: Exception) {
            return null
        }.also { pool = it }

        val effectCache = SoundEffectCache(
            loadSound = { rawResName ->
                val resId = appContext.resources.getIdentifier(
                    rawResName,
                    "raw",
                    appContext.packageName
                )
                if (resId == 0) 0 else soundPool.load(appContext, resId, 1)
            },
            playSound = { soundId, volume ->
                soundPool.play(soundId, volume, volume, 1, 0, 1f)
            }
        )
        soundPool.setOnLoadCompleteListener { _, sampleId, status ->
            effectCache.onLoadComplete(sampleId, status)
        }
        return effectCache
    }
}
