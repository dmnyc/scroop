package com.scroop.app.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyInputTest {
    private val npub = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"

    @Test
    fun `leaves a plain key alone`() {
        assertEquals(npub, normalizeKeyInput(npub))
    }

    @Test
    fun `strips whitespace and the nostr scheme`() {
        assertEquals(npub, normalizeKeyInput("  nostr:$npub\n"))
        assertEquals(npub, normalizeKeyInput("NOSTR:$npub"))
    }

    @Test
    fun `lowercases a QR code written in capitals`() {
        assertEquals(npub, normalizeKeyInput(npub.uppercase()))
        assertEquals(npub, normalizeKeyInput("NOSTR:${npub.uppercase()}"))
    }

    @Test
    fun `keeps mixed case, which bech32 does not allow, as entered`() {
        val mixed = "nsec1ABCdef"
        assertEquals(mixed, normalizeKeyInput(mixed))
    }

    @Test
    fun `handles blank input`() {
        assertEquals("", normalizeKeyInput("  "))
        assertEquals("", normalizeKeyInput("nostr:"))
    }
}
