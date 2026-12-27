package com.scroop.app.nostr

import com.scroop.app.viewmodel.rankPacks
import com.scroop.app.viewmodel.untrustedRelays
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EmojiPacksTest {
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)

    private fun emoji(code: String, url: String = "https://x/$code.png") = listOf("emoji", code, url)

    private fun event(author: String, dTag: String, createdAt: Long, vararg tags: List<String>) = NostrEvent(
        id = "$dTag$createdAt", pubkey = author, created_at = createdAt, kind = Nip30.KIND_EMOJI_SET,
        tags = listOf(listOf("d", dTag)) + tags, content = "", sig = ""
    )

    @Test
    fun `list edit keeps newer changes and unknown tags`() {
        val packA = "30030:$alice:a"
        val packB = "30030:$alice:b"
        val packC = "30030:$bob:c"
        val before = UserEmojiList(listOf(CustomEmoji("old", "https://x/old.png")), listOf(packA), 1)
        val after = UserEmojiList(emptyList(), listOf(packA, packB), 1)
        // Another app added packC with a relay hint, and tags we don't model.
        val newest = listOf(emoji("old") + "extra", listOf("a", packA, "wss://hint"), listOf("a", packC), listOf("client", "x"))
        assertEquals(
            listOf(listOf("a", packA, "wss://hint"), listOf("a", packC), listOf("client", "x"), listOf("a", packB)),
            Nip30.applyListEdit(newest, before, after)
        )
    }

    @Test
    fun `adding before the list has loaded keeps everything on relays`() {
        val newest = listOf(emoji("mine"), listOf("a", "30030:$alice:a"))
        val after = UserEmojiList(emptyList(), listOf("30030:$alice:a", "30030:$bob:b"), 0)
        assertEquals(newest + listOf(listOf("a", "30030:$bob:b")), Nip30.applyListEdit(newest, null, after))
    }

    @Test
    fun `removing an emoji only unlinks the pack it came from`() {
        fun set(author: String, d: String, vararg codes: String) =
            EmojiSet(author, d, d, codes.map { CustomEmoji(it, "https://x/$it.png") }, 1)
        val sets = listOf(set(alice, "a", "one", "two"), set(bob, "b", "three")).associateBy { it.reference }
        val unloaded = "30030:$bob:unloaded"
        val list = UserEmojiList(listOf(CustomEmoji("direct", "https://x/d.png")), sets.keys.toList() + unloaded, 1)
        val result = Nip30.removeFromList(list, sets, setOf("one"))
        assertEquals(listOf("direct", "two"), result.emojis.map { it.shortcode })
        assertEquals(listOf("30030:$bob:b", unloaded), result.setReferences)
    }

    @Test
    fun `packs are deduplicated, filtered and ranked`() {
        val packs = rankPacks(
            listOf(
                event(alice, "p", 10, listOf("name", "Old"), emoji("x")),
                event(alice, "p", 20, listOf("name", "New"), emoji("x"), emoji("bad code"), emoji("plain", "http://x/p.png")),
                event(bob, "q", 90, emoji("y")),
                event(bob, "empty", 99),
                event("c".repeat(64), "blocked", 99, emoji("z"))
            ),
            isFollowing = { it == alice },
            isBlocked = { it.startsWith("c") }
        )
        assertEquals(listOf("New", "q"), packs.map { it.title })
        assertEquals(listOf("x"), packs[0].emojis.map { it.shortcode })
    }

    @Test
    fun `pack links are found in pasted text`() {
        val naddr = "naddr1qvzqqqr4fcpzpckv7l8jqspl8u4y54dn9rcduwlrs4v2040nxce0m2h0cunvrj8tqy88wumn8ghj7mn0wvhxcmmv9uq3vamnwvaz7tmjv4kxz7fwv35hgar09ec82c30qqr9xcmjdahhqeufzct"
        for (text in listOf(naddr, "nostr:$naddr", " https://jumble.social/notes/$naddr?x=1 ")) {
            val ref = Nip30.parsePackLink(text)
            assertEquals("Scroop", ref?.dTag)
            assertEquals(Nip30.KIND_EMOJI_SET, ref?.kind)
        }
        assertNull(Nip30.parsePackLink("scroop"))
        assertNull(Nip30.parsePackLink(naddr.dropLast(4)))
    }

    @Test
    fun `a pack linked twice is listed once`() {
        val pack = "30030:$alice:a"
        val list = event(alice, "", 1).copy(
            kind = Nip30.KIND_USER_EMOJI_LIST,
            tags = listOf(listOf("a", pack), listOf("a", "30030:$bob:b"), listOf("a", pack, "wss://hint"))
        )
        assertEquals(listOf(pack, "30030:$bob:b"), Nip30.parseUserEmojiList(list).setReferences)
    }

    @Test
    fun `someone else's pack keeps only usable emojis`() {
        val bad = listOf("http://x/a.png", "file:///a", "content://a", "data:image/png;base64,AA", "javascript:a")
            .mapIndexed { i, url -> emoji("bad$i", url) }
        val pack = event(bob, "p", 1, emoji("good"), emoji("bad code"), *bad.toTypedArray())
        assertEquals(listOf("good"), Nip30.parseUntrustedPack(pack)?.emojis?.map { it.shortcode })

        val deleted = pack.copy(created_at = 2, tags = pack.tags + listOf(listOf("deleted")))
        assertEquals(emptyList<CustomEmoji>(), Nip30.parseUntrustedPack(deleted)?.emojis)
        assertNull(Nip30.parseBrowsablePack(deleted))
    }

    @Test
    fun `relays from a link can't be local or unencrypted`() {
        val urls = listOf(
            "ws://localhost", "ws://127.0.0.1:7777", "ws://192.168.1.2", "ws://evil.example:80", "wss://10.0.0.1",
            "wss://relay.example/", "wss://relay.example", "wss://other.example"
        )
        assertEquals(listOf("wss://relay.example", "wss://other.example"), untrustedRelays(urls, max = 5))
        assertEquals(listOf("wss://relay.example"), untrustedRelays(urls, max = 1))
    }

    @Test
    fun `set references may contain colons`() {
        assertEquals("a:b", Nip30.parseSetReference("30030:$alice:a:b")?.third)
    }
}
