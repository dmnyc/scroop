package com.scroop.app.ui.component

import com.scroop.app.nostr.Nip68
import com.scroop.app.nostr.Nip71
import com.scroop.app.repo.Gif
import kotlinx.serialization.Serializable

/**
 * An image or video attached to a draft. The composer keeps these in an ordered list instead of
 * putting their URLs in the text, and [composeNoteContent] adds the URLs when the note is built.
 *
 * This file stays free of Android classes so the JVM tests can cover it.
 */
@Serializable
data class ComposerMedia(
    val url: String,
    val mimeType: String? = null,
    /** "WxH", as NIP-92 `dim` spells it. */
    val dim: String? = null,
    val thumbhash: String? = null,
    val blurhash: String? = null,
    val alt: String? = null
) {
    /** Goes by the URL's extension until the type is known, since a pasted link is read later. */
    val isVideo: Boolean
        get() = mimeType?.startsWith("video/") ?: (urlExtension(url) in videoUrlExtensions)
}

private val imageUrlExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "heic", "heif")
private val videoUrlExtensions = setOf("mp4", "m4v", "mov", "webm", "mkv", "avi", "m3u8")

private fun urlExtension(url: String): String =
    url.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase()

/**
 * A [gif] from the picker. Its title is the description until the person writes their own.
 * The rest of what an `imeta` tag says is read from the file later.
 */
fun ComposerMedia(gif: Gif) = ComposerMedia(
    url = gif.url,
    mimeType = gif.mimeType,
    dim = "${gif.width.toInt()}x${gif.height.toInt()}",
    alt = sanitizeAltText(gif.title)
)

private val urlRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

private fun isMediaUrl(token: String): Boolean =
    urlRegex.matches(token) && urlExtension(token).let { it in imageUrlExtensions || it in videoUrlExtensions }

/** The note as published and previewed: the text, then each attachment's URL on its own line. */
fun composeNoteContent(text: String, media: List<ComposerMedia>): String =
    listOf(text.trim(), media.joinToString("\n") { it.url }).filter { it.isNotEmpty() }.joinToString("\n\n")

/**
 * One NIP-92 `imeta` tag per attached URL. NIP-92 wants at least one field besides the URL, so
 * attachments nothing is known about get no tag.
 */
fun imetaTags(media: List<ComposerMedia>): List<List<String>> =
    draftMediaTags(media).filter { it.size > 2 }.distinctBy { it[1] }

/** Every attachment in order, including repeats and unknown ones, so a draft restores them all. */
fun draftMediaTags(media: List<ComposerMedia>): List<List<String>> =
    Nip68.buildPictureTags(title = null, media = media.map { it.toImetaEntry() })

fun ComposerMedia.toImetaEntry() = Nip68.ImetaEntry(
    url = url, mimeType = mimeType, thumbhash = thumbhash, blurhash = blurhash, dim = dim, alt = alt
)

fun ComposerMedia.toVideoMeta() = Nip71.VideoMeta(
    url = url, mimeType = mimeType, thumbhash = thumbhash, blurhash = blurhash, dim = dim
)

/** The attachments saved in a draft by [draftMediaTags], in order. */
fun parseDraftMedia(tags: List<List<String>>): List<ComposerMedia> =
    tags.filter { it.firstOrNull() == "imeta" }.mapNotNull { tag ->
        parseImetaTags(listOf(tag)).values.firstOrNull()?.let {
            ComposerMedia(it.url, it.mime, it.dimension, it.thumbhash, it.blurhash, it.alt)
        }
    }

/**
 * A draft's [content] without the URLs of its [media], which [composeNoteContent] would otherwise
 * add again. Older drafts have the URLs among the text, so a line that is only an attachment's URL
 * goes too. A URL inside a sentence stays.
 */
fun draftText(content: String, media: List<ComposerMedia>): String {
    if (media.isEmpty()) return content
    val block = media.joinToString("\n") { it.url }
    if (content == block) return ""
    if (content.endsWith("\n\n$block")) return content.removeSuffix("\n\n$block")
    val urls = media.mapTo(mutableSetOf()) { it.url }
    return content.split('\n').filterNot { it.trim() in urls }.joinToString("\n").trim()
}

/** [items] with the one at [from] moved to [to], or unchanged if either is out of range. */
fun <T> moveItem(items: List<T>, from: Int, to: Int): List<T> {
    if (from !in items.indices || to !in items.indices || from == to) return items
    return items.toMutableList().apply { add(to, removeAt(from)) }
}

/**
 * Where the text has image or video URLs that can become attachments: any on a line of nothing but
 * URLs. One written into a sentence is left alone.
 */
fun attachableUrls(text: String): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    var lineStart = 0
    for (line in text.split('\n')) {
        val tokens = Regex("\\S+").findAll(line).toList()
        if (tokens.all { urlRegex.matches(it.value) }) {
            tokens.filter { isMediaUrl(it.value) }
                .mapTo(ranges) { (lineStart + it.range.first)..(lineStart + it.range.last) }
        }
        lineStart += line.length + 1
    }
    return ranges
}

private val noteReferenceRegex = Regex("(?:nostr:)?((?:note|nevent)1[023456789acdefghjklmnpqrstuvwxyz]{10,})")

/**
 * The bech32 id if the edit from [old] to [new] pasted a note link and nothing else. [cursor] is
 * where the edit left it, which is the end of what was pasted.
 */
fun pastedNoteReference(old: String, new: String, cursor: Int): String? {
    if (cursor !in 0..new.length) return null
    val link = noteReferenceRegex.findAll(new.substring(0, cursor).trimEnd()).lastOrNull() ?: return null
    if (new.substring(link.range.last + 1, cursor).isNotBlank()) return null
    val before = new.substring(0, link.range.first)
    val after = new.substring(cursor)
    if (before.isNotEmpty() && !before.last().isWhitespace()) return null
    if (old.length < before.length + after.length || !old.startsWith(before) || !old.endsWith(after)) return null
    // What the paste replaced. If that's the start of the link, the link is being typed. If it
    // starts with the link, something after the link was deleted.
    val replaced = old.substring(before.length, old.length - after.length)
    if (replaced.isNotEmpty() && (link.value.startsWith(replaced) || replaced.startsWith(link.value))) return null
    return link.groupValues[1]
}

/** Where [bech32] stands in [text], with its `nostr:` prefix if it has one. */
fun noteReferenceRange(text: String, bech32: String): IntRange? =
    noteReferenceRegex.findAll(text).lastOrNull { it.groupValues[1] == bech32 }?.range

/**
 * [token] widened to what should go with it: the whole line if nothing else is on it, otherwise
 * one neighboring space.
 */
fun removalRange(text: String, token: IntRange): IntRange {
    val lineStart = text.lastIndexOf('\n', token.first - 1) + 1
    val lineEnd = text.indexOf('\n', token.last).let { if (it < 0) text.length else it }
    val alone = text.substring(lineStart, token.first).isBlank() && text.substring(token.last + 1, lineEnd).isBlank()
    return when {
        alone && lineEnd < text.length -> lineStart..lineEnd
        alone -> maxOf(0, lineStart - 1) until lineEnd
        text.getOrNull(token.last + 1) == ' ' -> token.first..token.last + 1
        token.first > lineStart && text[token.first - 1] == ' ' -> token.first - 1..token.last
        else -> token
    }
}

/** A quoted note's first image, if it has one, and its text without any media links. */
fun quotePreview(note: com.scroop.app.nostr.NostrEvent): Pair<ComposerMedia?, String> {
    val described = parseDraftMedia(note.tags)
    val urls = urlRegex.findAll(note.content).map { it.value }
        .filter { url -> isMediaUrl(url) || described.any { it.url == url } }.toList()
    val image = (urls.map { url -> described.firstOrNull { it.url == url } ?: ComposerMedia(url) } + described)
        .firstOrNull { !it.isVideo }
    return image to urls.fold(note.content) { text, url -> text.replace(url, "") }.trim()
}
