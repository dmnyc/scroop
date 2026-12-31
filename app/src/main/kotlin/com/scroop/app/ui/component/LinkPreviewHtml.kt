package com.scroop.app.ui.component

import okio.BufferedSource
import java.io.IOException

/** Some pages, such as the Chrome Web Store's, have hundreds of KB of script before the tags. */
private const val MAX_PAGE_BYTES = 1024 * 1024
private const val CHUNK_BYTES = 16 * 1024L

/** A longer tag or title is skipped. */
private const val MAX_TAG_CHARS = 16 * 1024

/** Reads a page only as far as its head goes. If the connection fails, what arrived is used. */
internal fun readLinkPreview(source: BufferedSource): LinkPreviewHtml {
    val page = LinkPreviewHtml()
    var read = 0
    while (!page.done && read < MAX_PAGE_BYTES) {
        val more = try {
            source.request(CHUNK_BYTES)
        } catch (_: IOException) {
            false
        }
        val chunk = source.buffer.readByteArray(minOf(source.buffer.size, CHUNK_BYTES))
        read += chunk.size
        page.feed(chunk)
        if (!more) break
    }
    return page
}

/**
 * Finds the Open Graph tags and title in a page's head, as the page arrives. Every step moves
 * forward, so no page can make this slow. What has been read is dropped.
 */
internal class LinkPreviewHtml {
    /** `og:` properties by name, without the prefix. The first of each counts. */
    val properties = mutableMapOf<String, String>()
    var title: String? = null
        private set

    /** The head has ended. */
    var done = false
        private set

    /** One char per byte, since a chunk can end inside a UTF-8 character. [decode] undoes that. */
    private val text = StringBuilder()
    private var pos = 0

    /** Inside a comment or script, the text that ends it. */
    private var skipUntil: String? = null

    fun feed(chunk: ByteArray) {
        if (done) return
        text.append(String(chunk, Charsets.ISO_8859_1))
        while (!done && step()) Unit
        text.delete(0, pos)
        pos = 0
    }

    /** False when the rest has to arrive first. */
    private fun step(): Boolean {
        skipUntil?.let { end ->
            val at = text.indexOf(end, pos, ignoreCase = true)
            if (at < 0) {
                pos = maxOf(pos, text.length - end.length + 1)
                return false
            }
            pos = at + end.length
            skipUntil = null
            return true
        }
        val start = text.indexOf("<", pos)
        if (start < 0) {
            pos = text.length
            return false
        }
        pos = start
        if (text.length < start + LONGEST_NAME + 1) return false
        when {
            text.startsWith("<!--", start) -> {
                // Not past the dashes, because "<!-->" is a whole comment.
                pos = start + 2
                skipUntil = "-->"
            }
            isTag("<script", start) -> { pos = start + 1; skipUntil = "</script" }
            isTag("<style", start) -> { pos = start + 1; skipUntil = "</style" }
            isTag("</head", start) || isTag("<body", start) -> done = true
            isTag("<meta", start) -> {
                val end = tagEnd(start)
                if (end < 0) return giveUp(start)
                readMeta(text.substring(start + "<meta".length, end))
                pos = end
            }
            isTag("<title", start) -> {
                val open = tagEnd(start)
                if (open < 0) return giveUp(start)
                val close = text.indexOf("</title", open, ignoreCase = true)
                if (close < 0) return giveUp(start)
                if (title == null) title = decode(text.substring(open + 1, close)).trim().ifEmpty { null }
                pos = close
            }
            else -> pos = start + 1
        }
        return true
    }

    private fun isTag(name: String, at: Int): Boolean =
        text.startsWith(name, at, ignoreCase = true) && text[at + name.length].let { isSpace(it) || it == '>' || it == '/' }

    /** Skips a tag that is too long. One that isn't yet may still end in the next chunk. */
    private fun giveUp(start: Int): Boolean {
        if (text.length - start < MAX_TAG_CHARS) return false
        pos = start + MAX_TAG_CHARS
        return true
    }

    /** Where the tag ends, or -1. A ">" in a quoted value doesn't end it. */
    private fun tagEnd(start: Int): Int {
        var quote: Char? = null
        var last = ' '
        for (i in start until minOf(text.length, start + MAX_TAG_CHARS)) {
            val c = text[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else if (c == '>') {
                return i
            } else if ((c == '"' || c == '\'') && last == '=') {
                quote = c
            }
            if (!isSpace(c)) last = c
        }
        return -1
    }

    private fun readMeta(attributes: String) {
        var property: String? = null
        var content: String? = null
        var i = 0
        fun readWhile(test: (Char) -> Boolean): String {
            val from = i
            while (i < attributes.length && test(attributes[i])) i++
            return attributes.substring(from, i)
        }
        while (i < attributes.length) {
            readWhile { isSpace(it) || it == '/' || it == '=' }
            val name = readWhile { !isSpace(it) && it != '/' && it != '=' }
            readWhile(::isSpace)
            if (attributes.getOrNull(i) != '=') continue
            i++
            readWhile(::isSpace)
            val quote = attributes.getOrNull(i)?.takeIf { it == '"' || it == '\'' }
            val value = if (quote != null) {
                i++
                readWhile { it != quote }.also { i++ }
            } else {
                readWhile { !isSpace(it) }
            }
            when (name.lowercase()) {
                "property" -> property = property ?: value.trim().lowercase()
                "content" -> content = content ?: value
            }
        }
        if (property?.startsWith("og:") == true && !content.isNullOrEmpty()) {
            properties.putIfAbsent(property.removePrefix("og:"), decode(content))
        }
    }

    private fun decode(value: String) = String(value.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)

    private fun isSpace(c: Char) = c == ' ' || c in '\t'..'\r'

    private companion object {
        /** Of the tags looked for: "<script". */
        const val LONGEST_NAME = 7
    }
}
