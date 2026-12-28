package com.scroop.app.repo

import android.content.SharedPreferences
import com.scroop.app.nostr.MuteList
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** Lists written by other apps must survive an edit made here. */
class PrivateListPreservationTest {
    private val files = mutableMapOf<String, MutableMap<String, Any?>>()

    private fun prefs(name: String): SharedPreferences {
        val values = files.getOrPut(name) { mutableMapOf() }
        lateinit var editor: SharedPreferences.Editor
        editor = proxy<SharedPreferences.Editor> { method, args ->
            when {
                method.startsWith("put") -> { values[args[0] as String] = args[1]; editor }
                method == "clear" -> { values.clear(); editor }
                else -> null
            }
        }
        return proxy { method, args ->
            when (method) {
                "edit" -> editor
                "contains" -> args[0] in values
                else -> values[args[0]] ?: args[1]
            }
        }
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as T

    private class FakeSigner(override val pubkeyHex: String = "me", val decrypt: suspend (String) -> String) : NostrSigner {
        var asked = 0
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long) = error("unused")
        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String) = error("unused")
        override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
            asked++
            return decrypt(ciphertext)
        }
    }

    private val reads = FakeSigner { it }
    private val fails = FakeSigner { error("declined") }

    private fun event(kind: Int, at: Long, content: String = "", tags: List<List<String>> = emptyList()) =
        NostrEvent(id = "id$at", pubkey = "me", created_at = at, kind = kind, tags = tags, content = content, sig = "")

    private fun mutes(at: Long, content: String = "", tags: List<List<String>> = emptyList()) =
        event(Nip51.KIND_MUTE_LIST, at, content, tags)

    private fun muteRepo() = MuteRepository("me", ::prefs)

    @Test
    fun otherAppsMuteTagsAreRepublished() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(
            mutes(10, """[["p","aa"],["e","thread","wss://r"],["t","nsfw"]]""", listOf(listOf("word", "spam"), listOf("t", "ads"))),
            reads
        )
        repo.blockUser("bb")

        // Also after a restart.
        for (r in listOf(repo, muteRepo())) {
            assertEquals(listOf(listOf("t", "ads")), r.getPublicTags())
            assertEquals(
                MuteList(setOf("aa", "bb"), setOf("spam"), listOf(listOf("e", "thread", "wss://r"), listOf("t", "nsfw"))),
                Nip51.parseMuteTags(Nip51.parsePrivateTagsOrNull(Nip51.buildMuteListContent(r.getPrivateMutes()))!!)
            )
        }
    }

    @Test
    fun aListThatCannotBeReadIsNotPublishedOver() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, """[["p","aa"]]"""), reads)
        repo.loadFromEvent(mutes(20, "secret", listOf(listOf("p", "public"))), fails)
        repo.loadFromEvent(mutes(20, "secret"), fails)

        assertEquals("asked once, not once per relay", 1, fails.asked)
        assertTrue(repo.unreadable.value)
        assertFalse(repo.canPublish.value)
        assertEquals(setOf("aa", "public"), repo.getBlockedPubkeys())
        // An older copy from a slow relay doesn't make it safe.
        repo.loadFromEvent(mutes(15, "[]"), reads)
        assertFalse(repo.canPublish.value)

        repo.blockUser("mine")
        val restarted = muteRepo()
        assertFalse(restarted.canPublish.value)
        restarted.loadFromEvent(mutes(20, """[["p","theirs"]]"""), reads)
        assertTrue(restarted.canPublish.value)
        assertEquals(setOf("aa", "public", "mine", "theirs"), restarted.getBlockedPubkeys())
    }

    @Test
    fun contentThatIsNotAListCountsAsUnreadable() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, "garbage"), reads)
        assertTrue(repo.unreadable.value)
        assertFalse(repo.canPublish.value)
    }

    @Test
    fun aSignerForAnotherAccountIsNotAsked() = runBlocking {
        val repo = muteRepo()
        val anon = FakeSigner("anon") { it }
        repo.loadFromEvent(mutes(10, """[["p","aa"]]"""), anon)
        repo.loadFromEvent(mutes(10, """[["p","aa"]]"""), null)
        assertEquals(0, anon.asked)
        assertFalse(repo.canPublish.value)
        assertFalse(repo.unreadable.value)
        repo.loadFromEvent(mutes(10, """[["p","aa"]]"""), reads)
        assertTrue(repo.canPublish.value)
        assertEquals(setOf("aa"), repo.getBlockedPubkeys())
    }

    @Test
    fun aMuteMadeWhileDecryptingIsKept() = runBlocking {
        val repo = muteRepo()
        val answer = CompletableDeferred<String>()
        val load = launch(start = CoroutineStart.UNDISPATCHED) { repo.loadFromEvent(mutes(10, "secret"), FakeSigner { answer.await() }) }
        assertFalse(repo.canPublish.value)
        assertFalse(repo.unreadable.value)
        repo.addMutedWord("spam")
        answer.complete("""[["word","ads"]]""")
        load.join()
        assertTrue(repo.canPublish.value)
        assertEquals(setOf("spam", "ads"), repo.getMutedWords())
    }

    @Test
    fun aListDecryptedAfterSwitchingAccountsIsDropped() = runBlocking {
        val repo = muteRepo()
        val answer = CompletableDeferred<String>()
        val load = launch(start = CoroutineStart.UNDISPATCHED) { repo.loadFromEvent(mutes(10, "secret"), FakeSigner { answer.await() }) }
        repo.reload("other")
        answer.complete("""[["p","aa"]]""")
        load.join()
        assertTrue(repo.getBlockedPubkeys().isEmpty())
        assertTrue(repo.canPublish.value)
    }

    @Test
    fun unmutingInAnotherAppStillApplies() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, """[["p","aa"],["p","bb"]]"""), reads)
        repo.loadFromEvent(mutes(20, """[["p","bb"]]"""), reads)
        assertEquals(setOf("bb"), repo.getBlockedPubkeys())
    }

    @Test
    fun ownPublishedListIsNotDecryptedAgain() = runBlocking {
        val repo = muteRepo()
        repo.blockUser("aa")
        repo.markPublished(mutes(10))
        repo.loadFromEvent(mutes(10, "secret"), fails)
        assertEquals(0, fails.asked)
        assertTrue(repo.canPublish.value)
    }

    @Test
    fun privateBookmarksSurviveAnEdit() {
        val repo = BookmarkRepository("me", ::prefs)
        repo.loadFromEvent(event(Nip51.KIND_BOOKMARK_LIST, 10, "secret", listOf(listOf("e", "one"))))
        repo.addBookmark("two")
        assertEquals("secret", repo.getPrivateContent())
        val restarted = BookmarkRepository("me", ::prefs)
        assertEquals("secret", restarted.getPrivateContent())
        restarted.reload("other")
        assertEquals("", restarted.getPrivateContent())
    }

    @Test
    fun listsSavedByAnOlderVersionAreReadAgain() = runBlocking {
        files["wisp_mutes_me"] = mutableMapOf("mute_updated" to 10L)
        files["wisp_bookmarks_me"] = mutableMapOf("bookmark_updated" to 10L)
        val mutes = muteRepo()
        mutes.loadFromEvent(mutes(10, """[["t","nsfw"]]"""), reads)
        assertEquals(listOf(listOf("t", "nsfw")), mutes.getPrivateMutes().otherTags)
        val bookmarks = BookmarkRepository("me", ::prefs)
        bookmarks.loadFromEvent(event(Nip51.KIND_BOOKMARK_LIST, 10, "secret"))
        assertEquals("secret", bookmarks.getPrivateContent())
    }
}
