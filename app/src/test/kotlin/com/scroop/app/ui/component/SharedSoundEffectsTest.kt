package com.scroop.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Test

class SharedSoundEffectsTest {

    @Test
    fun `each sound resource is loaded at most once across repeated plays`() {
        var nextId = 1
        val loads = mutableListOf<String>()
        val plays = mutableListOf<Pair<Int, Float>>()

        val cache = SoundEffectCache(
            loadSound = { name ->
                loads.add(name)
                nextId++
            },
            playSound = { id, vol -> plays.add(id to vol) }
        )

        // First trigger loads asynchronously and queues playback.
        cache.play("notif_blip", 0.2f)
        assertEquals(listOf("notif_blip"), loads)
        assertEquals(emptyList<Pair<Int, Float>>(), plays)

        // Another play before load completes must NOT trigger a second load.
        cache.play("notif_blip", 0.25f)
        assertEquals(listOf("notif_blip"), loads)

        // Load completes -> plays queued sound at latest requested volume.
        cache.onLoadComplete(1, status = 0)
        assertEquals(listOf(1 to 0.25f), plays)

        // Subsequent plays reuse the cached soundId immediately.
        cache.play("notif_blip", 0.2f)
        cache.play("notif_blip", 0.2f)
        assertEquals(listOf("notif_blip"), loads)
        assertEquals(listOf(1 to 0.25f, 1 to 0.2f, 1 to 0.2f), plays)
    }

    @Test
    fun `missing resources are cached and failed loads do not play`() {
        val loads = mutableListOf<String>()
        val plays = mutableListOf<Pair<Int, Float>>()

        val cache = SoundEffectCache(
            loadSound = { name ->
                loads.add(name)
                if (name == "missing") 0 else 42
            },
            playSound = { id, vol -> plays.add(id to vol) }
        )

        cache.play("missing", 0.5f)
        cache.play("missing", 0.5f)
        assertEquals(listOf("missing"), loads)
        assertEquals(emptyList<Pair<Int, Float>>(), plays)

        cache.play("zap_thunder", 0.4f)
        cache.onLoadComplete(42, status = -1)
        assertEquals(emptyList<Pair<Int, Float>>(), plays)
    }
}
