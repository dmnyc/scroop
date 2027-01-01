package com.scroop.app.ui.component

import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class LinkPreviewHtmlTest {
    private fun read(html: String) = readLinkPreview(Buffer().writeUtf8(html))

    /** Sends [html], then fails like a page that stops halfway, or goes on forever. */
    private class Endless(html: String, val filler: String?) : Source {
        private val start = Buffer().writeUtf8(html)
        var sent = 0L
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (start.exhausted()) start.writeUtf8(filler ?: throw SocketTimeoutException())
            return start.read(sink, byteCount).also { sent += it }
        }
        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }

    @Test
    fun readsTagsInAnyOrderAndQuoting() {
        val page = read(
            """<html><head><TITLE lang="en"> Page </TITLE><meta charset=utf-8>
            <meta property="og:title" content="It's > a &quot;title&quot;"/>
            <meta content='A "description"' data-x property='og:description'>
            <META
              Property = "og:image" Content = "https://x/a.png" >
            <meta property=og:site_name content=Site>
            <meta property="og:image" content="https://x/second.png">
            <meta property="og:url" content="">
            </head><body><meta property="og:type" content="late"></body>"""
        )
        assertEquals("Page", page.title)
        assertEquals(
            mapOf(
                "title" to "It's > a &quot;title&quot;",
                "description" to "A \"description\"",
                "image" to "https://x/a.png",
                "site_name" to "Site"
            ),
            page.properties
        )
        assertTrue(page.done)
    }

    @Test
    fun ignoresCommentsScriptsAndTheBody() {
        val page = read(
            """<head><!--><!-- <meta property="og:title" content="comment"> -->
            <script>var a = '</head><meta property="og:title" content="script"><title>script</title>'</script>
            <style>/* <body> */</style><header></header>
            <meta property="og:title" content="real"><body><svg><title>icon</title></svg>"""
        )
        assertEquals("real", page.properties["title"])
        assertNull(page.title)
    }

    @Test
    fun findsTagsAfterALotOfScript() {
        val page = read("<head><script>${"x < y;".repeat(100_000)}</script><meta property=\"og:title\" content=\"far\"></head>")
        assertEquals("far", page.properties["title"])
    }

    @Test
    fun aChunkCanEndAnywhere() {
        val html = """<!-- c --><script>s</script><title>Zoë 🦆</title><meta property="og:title" content="日本 🦆"></head><p>more text"""
        val bytes = html.toByteArray()
        for (size in 1..bytes.size) {
            val page = LinkPreviewHtml()
            bytes.toList().chunked(size).forEach { page.feed(it.toByteArray()) }
            assertEquals("Zoë 🦆", page.title)
            assertEquals("日本 🦆", page.properties["title"])
            assertTrue(page.done)
        }
    }

    @Test
    fun stopsDownloadingWhereTheHeadEnds() {
        val source = Endless("<head><title>a</title></head>", "<p>more</p>")
        assertEquals("a", readLinkPreview(source.buffer()).title)
        assertTrue("read ${source.sent}", source.sent < 64 * 1024)
    }

    @Test
    fun stopsAtTheLimitWhenTheHeadNeverEnds() {
        val source = Endless("<head><title>a</title>", "<link>")
        assertFalse(readLinkPreview(source.buffer()).done)
        assertTrue("read ${source.sent}", source.sent <= 1024 * 1024 + 16 * 1024)
    }

    @Test
    fun usesWhatArrivedBeforeATimeout() {
        val page = readLinkPreview(Endless("<head><meta property=\"og:title\" content=\"a\"><title>b</title>", null).buffer())
        assertEquals("a", page.properties["title"])
        assertEquals("b", page.title)
    }

    @Test(timeout = 10_000)
    fun unclosedTagsAreReadInOnePass() {
        val floods = listOf(
            "<meta ", "<title ", "<title>", "<meta a=\"", "<meta property=\"og:title\" ", "<", "<!--", "<!-->", "<script>",
            "<style", "<meta =", "<meta a =' ", "</title", "a=", " "
        )
        for (flood in floods) {
            val page = read(flood.repeat(1024 * 1024 / flood.length))
            assertNull(flood, page.properties["title"])
        }
    }

    @Test
    fun anOverlongTagDoesNotHideTheNextOnes() {
        val page = read("<meta property=\"og:title\" content=\"${"x".repeat(40_000)}\"><meta property=\"og:image\" content=\"https://x/a.png\"></head>")
        assertEquals(mapOf("image" to "https://x/a.png"), page.properties)
    }
}
