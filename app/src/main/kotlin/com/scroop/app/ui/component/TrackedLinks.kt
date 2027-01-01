package com.scroop.app.ui.component

import java.net.URLDecoder

/**
 * Takes tracking codes off links: the parameters that say who shared a link or which ad led to it,
 * never which page it opens.
 *
 * This is a list of known codes on purpose. For many sites the query is the page, so anything
 * unclear stays, like `ref`. Amazon's `tag` stays too: it's an affiliate code, which can be why
 * the link was shared. Mostly the same list as in Zap Cooking.
 */
private val trackingParams = setOf(
    // ad clicks
    "fbclid", "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "msclkid", "yclid", "twclid", "ttclid",
    "igshid", "igsh", "li_fat_id", "epik", "rdt_cid", "sccid", "srsltid", "s_kwcid",
    // email and marketing
    "mc_cid", "mc_eid", "mkt_tok", "_hsenc", "_hsmi", "vero_conv", "vero_id", "oly_anon_id", "oly_enc_id", "__s",
    // analytics and where the visitor came from
    "_ga", "_openstat", "ref_src", "ref_url", "ncid", "spm", "scm", "at_medium", "at_campaign",
    "guccounter", "guce_referrer", "guce_referrer_sig",
    "pk_campaign", "pk_kwd", "pk_source", "pk_medium", "pk_content", "pk_cid",
    // Facebook shares
    "fb_action_ids", "fb_action_types", "fb_ref", "fb_source", "action_object_map", "action_type_map", "action_ref_map"
)

private val trackingPrefixes = listOf("utm_", "piwik_", "mtm_", "hsa_")

/** Codes that mean something else on other sites, so they only go on these. */
private val siteTrackingParams = listOf(
    listOf("youtube.com", "youtu.be", "youtube-nocookie.com") to setOf("si", "pp", "feature", "kw"),
    listOf("x.com", "twitter.com") to setOf("s", "t"),
    listOf("spotify.com") to setOf("si", "nd_lfid"),
    listOf("tiktok.com") to setOf("is_from_webapp", "sender_device", "_r", "_t"),
    listOf("reddit.com") to setOf("share_id", "rdt", "correlation_id", "ref_source", "ref_campaign"),
    listOf("linkedin.com") to setOf("trk", "trackingid")
)

private val hostRegex = Regex("""^https?://(?:[^/?#@]*@)?([^/?#:]+)""", RegexOption.IGNORE_CASE)

/**
 * [url] without its tracking codes. Whole parameters are cut out of the text and nothing else
 * changes, not even how the ones that stay are encoded, so the link still opens the same page.
 */
internal fun stripTrackingParams(url: String): String {
    val host = hostRegex.find(url)?.groupValues?.get(1)?.lowercase() ?: return url
    val fragmentStart = url.indexOf('#').let { if (it < 0) url.length else it }
    val queryStart = url.indexOf('?')
    if (queryStart < 0 || queryStart > fragmentStart) return url
    val siteParams = siteTrackingParams
        .firstOrNull { (sites, _) -> sites.any { host == it || host.endsWith(".$it") } }?.second.orEmpty()

    val params = url.substring(queryStart + 1, fragmentStart).split('&').filter { it.isNotEmpty() }
    val kept = params.filterNot { param ->
        val encoded = param.substringBefore('=')
        val name = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded).lowercase()
        name in trackingParams || name in siteParams || trackingPrefixes.any { name.startsWith(it) }
    }
    if (kept.size == params.size) return url
    val query = if (kept.isEmpty()) "" else kept.joinToString("&", prefix = "?")
    return url.substring(0, queryStart) + query + url.substring(fragmentStart)
}

/** A link in a draft that has tracking codes, and what it becomes without them. */
internal data class TrackedLink(val range: IntRange, val url: String, val clean: String)

/** Codes that change how the character before them looks. eCash is hidden in a row of them. */
private const val VARIATION_SELECTORS = """\x{FE00}-\x{FE0F}\x{E0100}-\x{E01EF}"""

/**
 * Stops at an emoji, which can sit right against a link and may have eCash hidden in it, and at
 * punctuation that is only used in sentences.
 */
private val draftLinkRegex = Regex(
    """https?://[^\s<>"'`$VARIATION_SELECTORS\p{So}\x{200D}\x{20E3}\x{1F000}-\x{1FAFF}“”„‘’«»—…。，、；：！？（）「」『』【】]+""",
    RegexOption.IGNORE_CASE
)

/** The link in [match] without a last character that is an emoji like `1️⃣`, made by the code after it. */
private fun withoutEmojiStart(text: String, match: MatchResult): String {
    val end = match.range.last + 1
    if (end >= text.length || !variationSelector.matches(String(Character.toChars(text.codePointAt(end))))) return match.value
    return match.value.dropLast(Character.charCount(text.codePointBefore(end)))
}

private val variationSelector = Regex("[$VARIATION_SELECTORS]")

/** Every link in [text] with tracking codes, in the order they appear. */
internal fun trackedLinks(text: String): List<TrackedLink> = draftLinkRegex.findAll(text).mapNotNull { match ->
    val url = withoutSentenceEnd(withoutEmojiStart(text, match))
    val clean = stripTrackingParams(url)
    if (clean == url) null else TrackedLink(match.range.first until match.range.first + url.length, url, clean)
}.toList()

/** Punctuation after a link belongs to the sentence, and so does a bracket the link didn't open. */
private fun withoutSentenceEnd(url: String): String {
    var end = url
    while (true) {
        val last = end.lastOrNull() ?: return end
        val opening = when (last) {
            ')' -> '('
            ']' -> '['
            '}' -> '{'
            else -> null
        }
        val extra = if (opening == null) last in ".,;:!?" else end.count { it == last } > end.count { it == opening }
        if (!extra) return end
        end = end.dropLast(1)
    }
}
