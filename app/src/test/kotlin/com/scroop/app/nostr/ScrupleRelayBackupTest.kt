package com.scroop.app.nostr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrupleRelayBackupTest {

    private val me = "a".repeat(64)
    private val phrase = List(23) { "abandon" }.joinToString(" ") + " art"
    private val otherPhrase = List(23) { "zoo" }.joinToString(" ") + " vote"

    /** Reversible stand-in for NIP-44 so the event handling can be tested without native crypto. */
    private class FakeSigner(override val pubkeyHex: String) : NostrSigner {
        private var signed = 0
        var refusal: Exception? = null
        var prompts = 0
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long) =
            NostrEvent(
                id = (signed++).toString().padStart(64, '0'),
                pubkey = pubkeyHex,
                created_at = createdAt,
                kind = kind,
                tags = tags,
                content = content,
                sig = ""
            )
        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String) =
            "$peerPubkeyHex:${plaintext.reversed()}"
        override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
            prompts++
            refusal?.let { throw it }
            require(ciphertext.startsWith("$pubkeyHex:"))
            return ciphertext.substringAfter(':').reversed()
        }
    }

    private val signer = FakeSigner(me)

    @Test
    fun `backup round trips without exposing the phrase`() = runBlocking {
        val event = Nip78.createScrupleBackupEvent(signer, "  ${phrase.uppercase()} ")
        assertEquals(Nip78.KIND, event.kind)
        assertFalse(phrase in event.toString())
        assertEquals(phrase, Nip78.decryptScrupleBackup(signer, event))
    }

    @Test
    fun `scruple and spark backups never match each other`() = runBlocking {
        val scruple = Nip78.createScrupleBackupEvent(signer, phrase)
        val spark = Nip78.createBackupEvent(signer, phrase)
        assertNotEquals(Nip78.extractDTag(scruple), Nip78.extractDTag(spark))
        assertFalse(Nip78.extractDTag(scruple)!!.startsWith("spark-wallet-backup"))
        assertNull(Nip78.extractWalletId(scruple))
        assertNull(Nip78.decryptScrupleBackup(signer, spark))
        assertEquals(listOf(scruple), Nip78.latestScrupleBackups(listOf(spark, scruple)))
    }

    @Test
    fun `newest version of each wallet wins`() = runBlocking {
        val old = Nip78.createScrupleBackupEvent(signer, phrase)
        val other = Nip78.createScrupleBackupEvent(signer, otherPhrase)
        val new = Nip78.createScrupleBackupEvent(signer, phrase, newerThan = other.created_at)
        assertEquals(listOf(new, other), Nip78.latestScrupleBackups(listOf(old, new, other, old)))
    }

    @Test
    fun `stale relay copy does not resurrect a deleted backup`() = runBlocking {
        val backup = Nip78.createScrupleBackupEvent(signer, phrase)
        val tombstone = Nip78.createDeleteEventForDTag(signer, Nip78.buildScrupleBackupDTag(phrase), newerThan = backup.created_at)
        assertTrue(Nip78.latestScrupleBackups(listOf(tombstone, backup)).isEmpty())
        assertTrue(
            Nip78.latestScrupleBackups(listOf(backup.copy(created_at = tombstone.created_at), tombstone)).isEmpty()
        )
        val renewed = Nip78.createScrupleBackupEvent(signer, phrase, newerThan = tombstone.created_at)
        assertEquals(listOf(renewed), Nip78.latestScrupleBackups(listOf(tombstone, backup, renewed)))
    }

    @Test
    fun `rejects foreign, mismatched, and wrong-length backups`() = runBlocking {
        val event = Nip78.createScrupleBackupEvent(signer, phrase)
        assertNull(Nip78.decryptScrupleBackup(signer, event.copy(pubkey = "b".repeat(64))))
        assertNull(Nip78.decryptScrupleBackup(signer, event.copy(content = "garbage")))
        val swapped = event.copy(content = signer.nip44Encrypt(otherPhrase, me))
        assertNull(Nip78.decryptScrupleBackup(signer, swapped))
        val short = Nip78.createScrupleBackupEvent(signer, "abandon ".repeat(11) + "about")
        assertNull(Nip78.decryptScrupleBackup(signer, short))
    }

    @Test
    fun `status lists write relays plus other holders only`() {
        val info = com.scroop.app.viewmodel.relayBackupInfo(
            writeRelays = listOf("wss://write1", "wss://write2"),
            holding = setOf("wss://write2", "wss://old")
        )
        assertEquals(
            listOf("wss://write1" to false, "wss://write2" to true, "wss://old" to true),
            info.map { it.relayUrl to it.hasBackup }
        )
    }

    @Test
    fun `a new version always beats the one it replaces`() {
        assertEquals(500L, Nip78.nextCreatedAt(newerThan = null, now = 500L))
        assertEquals(500L, Nip78.nextCreatedAt(newerThan = 400L, now = 500L))
        assertEquals(501L, Nip78.nextCreatedAt(newerThan = 500L, now = 500L))
        assertEquals(901L, Nip78.nextCreatedAt(newerThan = 900L, now = 500L))
    }

    @Test
    fun `turning down the signer stops instead of looking like a bad backup`() = runBlocking {
        val event = Nip78.createScrupleBackupEvent(signer, phrase)
        for (refusal in listOf(SignerCancelledException("no"), SignerRejectedException("no"))) {
            val refusing = FakeSigner(me).also { it.refusal = refusal }
            val thrown = runCatching {
                listOf(event, event).mapNotNull { Nip78.decryptScrupleBackup(refusing, it) }
            }.exceptionOrNull()
            assertEquals(refusal, thrown)
            assertEquals(1, refusing.prompts)
        }
    }

    @Test
    fun `malformed wallet ids are not backups`() = runBlocking {
        val event = Nip78.createScrupleBackupEvent(signer, phrase)
        assertEquals(Nip78.computeWalletId(phrase), Nip78.extractScrupleWalletId(event))
        for (id in listOf("", " ", "xyz", "0123456789abcdeg", "0123456789abcdef0")) {
            val bad = event.copy(tags = listOf(listOf("d", "scruple-wallet-backup:$id")))
            assertNull(Nip78.extractScrupleWalletId(bad))
            assertTrue(Nip78.latestScrupleBackups(listOf(bad)).isEmpty())
        }
    }
}
