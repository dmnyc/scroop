package com.scroop.app.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.hexToByteArray
import com.scroop.app.viewmodel.ForumMentionCandidate

/** Tracks an inserted `@Name` range in a forum compose field mapped to its 64-hex pubkey. */
data class ForumTrackedMention(
    val start: Int,
    val end: Int,
    val pubkey: String
)

data class ForumMentionTrigger(
    val startIndex: Int,
    val query: String
)

/**
 * Pure mention-tracking helpers for Scruple Talk forum compose boxes (topics & replies),
 * matching Scroop's kind 1 compose behavior: keeps clean `@Name` text while editing and
 * materializes canonical NIP-27 `nostr:npub1...` URIs at publish time.
 */
object ForumMentionHelper {
    private fun isTriggerBoundary(ch: Char): Boolean =
        ch.isWhitespace() || ch == '(' || ch == '[' || ch == '{' || ch == '>'

    fun detectTrigger(text: String, cursor: Int): ForumMentionTrigger? {
        if (text.isEmpty() || cursor <= 0 || cursor > text.length) return null
        var atIndex = -1
        for (i in (cursor - 1) downTo 0) {
            val c = text[i]
            if (c == '@') {
                if (i == 0 || isTriggerBoundary(text[i - 1])) {
                    atIndex = i
                }
                break
            }
            if (c.isWhitespace()) break
        }
        if (atIndex == -1) return null
        return ForumMentionTrigger(
            startIndex = atIndex,
            query = text.substring(atIndex + 1, cursor)
        )
    }

    fun detectTrigger(value: TextFieldValue): ForumMentionTrigger? =
        detectTrigger(value.text, value.selection.start)

    fun shiftMentions(
        oldText: String,
        newText: String,
        mentions: List<ForumTrackedMention>
    ): List<ForumTrackedMention> {
        if (mentions.isEmpty() || oldText == newText) return mentions
        val (editStart, oldEnd, newEnd) = diffRange(oldText, newText)
        if (editStart < 0) return mentions
        val delta = newEnd - oldEnd
        return mentions.mapNotNull { m ->
            when {
                oldEnd <= m.start -> m.copy(start = m.start + delta, end = m.end + delta)
                editStart >= m.end -> m
                else -> null
            }
        }
    }

    fun sanitizeDisplayToken(displayName: String?, pubkey: String): String {
        val raw = displayName?.trim()?.removePrefix("@")?.replace(Regex("\\s+"), "_")
        if (!raw.isNullOrEmpty()) return raw
        return "${pubkey.take(8)}…${pubkey.takeLast(4)}"
    }

    fun insertMention(
        value: TextFieldValue,
        triggerStart: Int,
        displayName: String?,
        pubkey: String,
        mentions: List<ForumTrackedMention>
    ): Pair<TextFieldValue, List<ForumTrackedMention>> {
        val text = value.text
        val safeStart = triggerStart.coerceIn(0, text.length)
        val safeCursor = value.selection.start.coerceIn(safeStart, text.length)
        val token = "@${sanitizeDisplayToken(displayName, pubkey)}"
        val before = text.substring(0, safeStart)
        val after = text.substring(safeCursor)
        val needsSpace = after.isEmpty() || !after[0].isWhitespace()
        val inserted = if (needsSpace) "$token " else token
        val newText = before + inserted + after
        val newCursor = before.length + inserted.length

        val replacedLen = safeCursor - safeStart
        val delta = inserted.length - replacedLen
        val shifted = mentions.mapNotNull { m ->
            when {
                m.end <= safeStart -> m
                m.start >= safeCursor -> m.copy(start = m.start + delta, end = m.end + delta)
                else -> null
            }
        }
        val added = ForumTrackedMention(
            start = before.length,
            end = before.length + token.length,
            pubkey = pubkey.lowercase()
        )
        return TextFieldValue(newText, TextRange(newCursor)) to (shifted + added)
    }

    fun materializeMentions(text: String, mentions: List<ForumTrackedMention>): String {
        if (mentions.isEmpty()) return text
        val valid = mentions
            .filter { it.start in 0..text.length && it.end in it.start..text.length }
            .sortedByDescending { it.start }
        var out = text
        for (m in valid) {
            val uri = runCatching {
                "nostr:${Nip19.npubEncode(m.pubkey.hexToByteArray())}"
            }.getOrNull() ?: continue
            out = out.substring(0, m.start) + uri + out.substring(m.end)
        }
        return out
    }

    private fun diffRange(old: String, new: String): Triple<Int, Int, Int> {
        if (old == new) return Triple(-1, -1, -1)
        val maxPrefix = minOf(old.length, new.length)
        var prefix = 0
        while (prefix < maxPrefix && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        val maxSuffix = minOf(old.length - prefix, new.length - prefix)
        while (suffix < maxSuffix && old[old.length - 1 - suffix] == new[new.length - 1 - suffix]) {
            suffix++
        }
        return Triple(prefix, old.length - suffix, new.length - suffix)
    }
}

/**
 * Floating `@` member picker popout for Scruple Talk forum compose boxes.
 */
@Composable
fun ForumMentionDropdown(
    candidates: List<ForumMentionCandidate>,
    query: String,
    onSelect: (ForumMentionCandidate) -> Unit,
    modifier: Modifier = Modifier
) {
    if (candidates.isEmpty()) return
    Surface(
        shape = RoundedCornerShape(10.dp),
        tonalElevation = 4.dp,
        shadowElevation = 4.dp,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 220.dp)
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "Mention member",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (query.isNotEmpty()) {
                    Text(
                        text = "@$query",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                candidates.forEach { candidate ->
                    val displayName = candidate.profile?.displayString
                        ?: "${candidate.pubkey.take(8)}…"
                    val secondary = candidate.profile?.name
                        ?.takeIf { it.isNotBlank() && !it.equals(displayName, ignoreCase = true) }
                        ?.let { "@$it" }
                        ?: candidate.profile?.nip05?.takeIf { it.isNotBlank() }
                        ?: "${candidate.pubkey.take(10)}…"

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(candidate) }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        ProfilePicture(
                            url = candidate.profile?.picture,
                            size = 30
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = secondary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (candidate.isThreadParticipant) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                            ) {
                                Text(
                                    text = "In thread",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        } else if (candidate.postCount > 0) {
                            Text(
                                text = "${candidate.postCount} ${if (candidate.postCount == 1) "post" else "posts"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
