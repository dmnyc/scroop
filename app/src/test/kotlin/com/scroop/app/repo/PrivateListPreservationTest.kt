package com.scroop.app.repo

import android.content.SharedPreferences
import com.scroop.app.nostr.MuteList
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import com.scroop.app.repo.MuteRepository.Unreadable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun bookmarks(at: Long, content: String, vararg ids: String) =
        event(Nip51.KIND_BOOKMARK_LIST, at, content, ids.map { listOf("e", it) })

    private fun muteRepo() = MuteRepository("me", ::prefs)

    private fun bookmarkRepo() = BookmarkRepository("me", ::prefs)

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
        assertEquals(Unreadable.FAILED, repo.unreadable.value)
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
        // Only the change made here is added: "aa" was unmuted in another app.
        assertEquals(setOf("mine", "theirs"), restarted.getBlockedPubkeys())
    }

    @Test
    fun contentThatIsNotAListCountsAsUnreadable() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, "garbage"), reads)
        assertEquals(Unreadable.FAILED, repo.unreadable.value)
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
        assertNull(repo.unreadable.value)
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
        assertNull(repo.unreadable.value)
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
        repo.onFetched()
        repo.blockUser("aa")
        assertTrue(repo.markPublished(mutes(10), repo.draft(repo.session)!!))
        assertNull("nothing left to publish", repo.draft(repo.session))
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

    @Test
    fun aListThatArrivesBeforeTheSignerKeepsMutesAndIsReadLater() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, """[["p","private"]]""", listOf(listOf("p", "pub1"))), reads)
        repo.loadFromEvent(mutes(20, """[["p","private2"]]""", listOf(listOf("p", "pub2"))), null)
        assertEquals(setOf("pub1", "private", "pub2"), repo.getBlockedPubkeys())
        assertFalse(repo.canPublish.value)

        var published = 0
        repo.onEditsReady = { published++ }
        repo.blockUser("mine")
        repo.retryUnread(reads)
        assertEquals(setOf("pub2", "private2", "mine"), repo.getBlockedPubkeys())
        assertTrue(repo.canPublish.value)
        assertEquals(1, published)
    }

    @Test
    fun removalsMadeWhileUnreadableAreKept() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, """[["p","aa"],["p","bb"],["word","spam"],["word","ads"]]"""), reads)
        repo.loadFromEvent(mutes(20, "secret"), fails)
        repo.unblockUser("aa")
        repo.removeMutedWord("Spam")
        // Changing one's mind counts too.
        repo.unblockUser("bb")
        repo.blockUser("bb")

        val restarted = muteRepo()
        var published = 0
        restarted.onEditsReady = { published++ }
        val list = mutes(20, """[["p","aa"],["p","bb"],["word","spam"],["word","ads"]]""", listOf(listOf("p", "pub")))
        restarted.loadFromEvent(list, reads)
        assertEquals(setOf("bb", "pub"), restarted.getBlockedPubkeys())
        assertEquals(setOf("ads"), restarted.getMutedWords())
        assertEquals(1, published)

        // Once published, muting them again in another app applies.
        assertTrue(restarted.markPublished(mutes(30), restarted.draft(restarted.session)!!))
        restarted.loadFromEvent(mutes(40, """[["p","aa"],["p","bb"]]"""), reads)
        assertEquals(setOf("aa", "bb"), restarted.getBlockedPubkeys())
    }

    @Test
    fun aDeclinedRequestCanBeRetried() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, """[["p","aa"]]"""), fails)
        repo.retryUnread(reads)
        assertEquals("not asked again by itself", 0, reads.asked)
        repo.retryUnread(reads, askAgain = true)
        assertNull(repo.unreadable.value)
        assertEquals(setOf("aa"), repo.getBlockedPubkeys())
    }

    @Test
    fun aListInTheOldEncryptionIsNotSentToTheSigner() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, "c2VjcmV0?iv=aXY="), reads)
        assertEquals(0, reads.asked)
        assertEquals(Unreadable.OLD_ENCRYPTION, repo.unreadable.value)
        assertFalse(repo.canPublish.value)
    }

    @Test
    fun aMuteMadeBeforeTheListArrivesWaitsForIt() = runBlocking {
        val repo = muteRepo()
        var published = 0
        repo.onEditsReady = { published++ }
        repo.blockUser("mine")
        assertFalse(repo.canPublish.value)
        repo.loadFromEvent(mutes(10, """[["p","aa"],["t","nsfw"]]"""), reads)
        assertEquals(1, published)
        assertEquals(MuteList(setOf("aa", "mine"), emptySet(), listOf(listOf("t", "nsfw"))), repo.getPrivateMutes())

        // Nor may the relays' answer unlock a list that is there but unread.
        val unread = MuteRepository("other", ::prefs)
        unread.loadFromEvent(mutes(20, "secret"), null)
        unread.onFetched()
        assertFalse(unread.canPublish.value)
    }

    @Test
    fun aBookmarkMadeBeforeTheListArrivesWaitsForIt() {
        // Upgraded from a version that didn't keep private bookmarks.
        files["wisp_bookmarks_me"] = mutableMapOf("bookmark_updated" to 10L, "bookmark_ids" to setOf("one", "two"))
        val repo = bookmarkRepo()
        repo.addBookmark("three")
        repo.removeBookmark("one")
        assertFalse(repo.canPublish)

        val restarted = bookmarkRepo()
        var published = 0
        restarted.onEditsReady = { published++ }
        restarted.loadFromEvent(bookmarks(10, "secret", "one", "two"))
        assertTrue(restarted.canPublish)
        assertEquals(1, published)
        assertEquals("secret", restarted.getPrivateContent())
        assertEquals(setOf("two", "three"), restarted.getBookmarkedIds())
    }

    @Test
    fun anAccountWithoutListsCanPublishOnceRelaysAnswer() {
        val repo = bookmarkRepo()
        var published = 0
        repo.onEditsReady = { published++ }
        repo.onFetched()
        assertEquals("nothing to send", 0, published)
        repo.reload("me")
        repo.addBookmark("one")
        assertFalse(repo.canPublish)
        repo.onFetched()
        assertEquals(1, published)
    }

    @Test
    fun editsMadeInAPrivateSessionStayOutOfTheAccount() = runBlocking {
        val bookmarks = bookmarkRepo()
        val mutes = muteRepo()
        bookmarks.clear()
        mutes.clear()
        bookmarks.addBookmark("anon")
        mutes.blockUser("anon")
        assertTrue(bookmarks.canPublish && mutes.canPublish.value)

        bookmarks.reload("me")
        mutes.reload("me")
        bookmarks.loadFromEvent(bookmarks(10, "", "one"))
        mutes.loadFromEvent(mutes(10, """[["p","aa"]]"""), reads)
        assertEquals(setOf("one"), bookmarks.getBookmarkedIds())
        assertEquals(setOf("aa"), mutes.getBlockedPubkeys())
    }

    /** Publishes the way the app does. [whileSigning] runs before the signer answers each time. */
    private suspend fun publish(repo: MuteRepository, sent: MutableList<MuteList>, whileSigning: suspend (Int) -> Unit) {
        val session = repo.session
        var signed = 0
        ListPublisher<MuteRepository.Draft>().run(
            draft = { repo.draft(session) },
            sign = { draft -> whileSigning(++signed); mutes(draft.createdAt) },
            publish = { draft, event -> repo.markPublished(event, draft).also { if (it) sent += draft.privateMutes } }
        )
    }

    @Test
    fun aListThatArrivesWhileSigningIsNotOverwritten() = runBlocking {
        val repo = muteRepo()
        repo.loadFromEvent(mutes(10, """[["p","aa"]]"""), reads)
        repo.blockUser("mine")
        val sent = mutableListOf<MuteList>()
        publish(repo, sent) { if (it == 1) repo.loadFromEvent(mutes(20, """[["p","aa"],["p","theirs"],["t","nsfw"]]"""), reads) }
        assertEquals(listOf(MuteList(setOf("aa", "theirs", "mine"), emptySet(), listOf(listOf("t", "nsfw")))), sent)
    }

    @Test
    fun aListThatCannotBeReadStopsPublishingEvenWhileSigning() = runBlocking {
        val repo = muteRepo()
        repo.onFetched()
        repo.blockUser("mine")
        val sent = mutableListOf<MuteList>()
        publish(repo, sent) { repo.loadFromEvent(mutes(20, "secret"), fails) }
        assertTrue(sent.isEmpty())
        // The edit is kept until the list can be read.
        repo.retryUnread(FakeSigner { """[["p","aa"]]""" }, askAgain = true)
        assertEquals(setOf("aa", "mine"), repo.getBlockedPubkeys())
    }

    @Test
    fun anEditMadeWhileSigningIsPublishedToo() = runBlocking {
        val repo = muteRepo()
        repo.onFetched()
        repo.blockUser("one")
        val sent = mutableListOf<MuteList>()
        publish(repo, sent) { if (it == 1) repo.blockUser("two") }
        assertEquals(listOf(setOf("one", "two")), sent.map { it.pubkeys })
    }

    @Test
    fun switchingAccountsWhileSigningStopsPublishing() = runBlocking {
        val repo = muteRepo()
        repo.onFetched()
        repo.blockUser("mine")
        val sent = mutableListOf<MuteList>()
        publish(repo, sent) { repo.reload("other"); repo.onFetched(); repo.blockUser("theirs") }
        assertTrue(sent.isEmpty())
    }

    @Test
    fun aDeclinedSignatureKeepsTheEdit() = runBlocking {
        val repo = muteRepo()
        repo.onFetched()
        repo.blockUser("mine")
        assertTrue(runCatching { publish(repo, mutableListOf()) { error("declined") } }.isFailure)
        val restarted = muteRepo()
        restarted.loadFromEvent(mutes(20, """[["p","aa"]]"""), reads)
        assertEquals(setOf("aa", "mine"), restarted.getBlockedPubkeys())
    }

    @Test
    fun aBookmarkListThatArrivesWhileSigningIsNotOverwritten() {
        val repo = bookmarkRepo()
        repo.loadFromEvent(bookmarks(10, "secret", "one"))
        repo.addBookmark("mine")
        val old = repo.draft(repo.session)!!
        repo.loadFromEvent(bookmarks(20, "secret2", "one", "theirs"))
        assertFalse(repo.markPublished(bookmarks(30, "secret"), old))
        val current = repo.draft(repo.session, now = 5)!!
        assertEquals(setOf("one", "theirs", "mine"), current.ids)
        assertEquals("secret2", current.privateContent)
        assertEquals("later than the list it replaces", 21L, current.createdAt)
        assertTrue(repo.markPublished(bookmarks(30, "secret2"), current))
        assertNull(repo.draft(repo.session))
    }
}
