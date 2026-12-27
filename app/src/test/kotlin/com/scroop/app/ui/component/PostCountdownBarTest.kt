package com.scroop.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Test

class PostCountdownBarTest {

    @Test
    fun `fills evenly over the undo window`() {
        assertEquals(0f, countdownProgress(startedAt = 5_000, totalSeconds = 10, now = 5_000))
        assertEquals(0.25f, countdownProgress(startedAt = 5_000, totalSeconds = 10, now = 7_500))
        assertEquals(1f, countdownProgress(startedAt = 5_000, totalSeconds = 10, now = 15_000))
    }

    @Test
    fun `stays within the bar`() {
        assertEquals(0f, countdownProgress(startedAt = 5_000, totalSeconds = 10, now = 4_000))
        assertEquals(1f, countdownProgress(startedAt = 5_000, totalSeconds = 10, now = 60_000))
        assertEquals(1f, countdownProgress(startedAt = 5_000, totalSeconds = 0, now = 5_000))
    }
}
