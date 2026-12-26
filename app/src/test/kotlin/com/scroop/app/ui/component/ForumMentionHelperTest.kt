package com.scroop.app.ui.component

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.hexToByteArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForumMentionHelperTest {
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)

    @Test
    fun detectInsertShiftAndMaterializeMentions_roundTripsCleanly() {
        assertEquals(ForumMentionTrigger(0, ""), ForumMentionHelper.detectTrigger("@", 1))
        assertEquals(ForumMentionTrigger(6, "al"), ForumMentionHelper.detectTrigger("Hello @al", 9))
        assertEquals(ForumMentionTrigger(1, "bo"), ForumMentionHelper.detectTrigger("(@bo", 4))
        assertNull(ForumMentionHelper.detectTrigger("user@example.com", 16))
        assertNull(ForumMentionHelper.detectTrigger("Hello @alice ", 13))

        val initial = TextFieldValue("Hey @al", TextRange(7))
        val (afterAlice, mentions1) = ForumMentionHelper.insertMention(
            value = initial,
            triggerStart = 4,
            displayName = "Alice Smith",
            pubkey = alice,
            mentions = emptyList()
        )
        assertEquals("Hey @Alice_Smith ", afterAlice.text)
        assertEquals(TextRange(afterAlice.text.length), afterAlice.selection)
        assertEquals(listOf(ForumTrackedMention(4, 16, alice)), mentions1)

        // Prepending text shifts tracked mention range
        val prepended = "Yo! ${afterAlice.text}"
        val shifted1 = ForumMentionHelper.shiftMentions(afterAlice.text, prepended, mentions1)
        assertEquals(listOf(ForumTrackedMention(8, 20, alice)), shifted1)

        // Appending text keeps tracked mention range intact
        val appended = "${prepended}and @bo"
        val shifted = ForumMentionHelper.shiftMentions(prepended, appended, shifted1)
        assertEquals(listOf(ForumTrackedMention(8, 20, alice)), shifted)

        // Insert a second mention
        val trigger2 = ForumMentionHelper.detectTrigger(appended, appended.length)!!
        val (afterBob, mentions2) = ForumMentionHelper.insertMention(
            value = TextFieldValue(appended, TextRange(appended.length)),
            triggerStart = trigger2.startIndex,
            displayName = "Bob",
            pubkey = bob,
            mentions = shifted
        )
        assertEquals("Yo! Hey @Alice_Smith and @Bob ", afterBob.text)
        assertEquals(2, mentions2.size)

        val materialized = ForumMentionHelper.materializeMentions(afterBob.text, mentions2)
        val aliceNpub = Nip19.npubEncode(alice.hexToByteArray())
        val bobNpub = Nip19.npubEncode(bob.hexToByteArray())
        assertEquals("Yo! Hey nostr:$aliceNpub and nostr:$bobNpub ", materialized)

        // Editing inside a mention drops only that mention
        val editedText = "Yo! Hey @Alice_Smi and @Bob "
        val afterBreak = ForumMentionHelper.shiftMentions(afterBob.text, editedText, mentions2)
        assertEquals(1, afterBreak.size)
        assertEquals(bob, afterBreak.first().pubkey)
    }
}
