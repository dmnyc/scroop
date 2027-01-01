package com.scroop.app.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.scroop.app.R
import com.scroop.app.repo.Gif
import com.scroop.app.repo.GifErrorKind
import com.scroop.app.repo.GifSearchException
import com.scroop.app.repo.GIF_COL_WIDTH_DP
import com.scroop.app.repo.GifSearchRepository
import com.scroop.app.repo.gifTopicsFor
import com.scroop.app.repo.pageAdvanced
import com.scroop.app.repo.shouldLoadMore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalTime
import kotlin.math.roundToInt

/** What the picker says below the grid. */
private sealed interface GifPickerStatus {
    /** Nothing is asked for yet. */
    data object Hint : GifPickerStatus

    /** A search answered with nothing to show. */
    data class NoResults(val query: String) : GifPickerStatus

    /** A request failed. The kind picks the message. */
    data class Failed(val kind: GifErrorKind) : GifPickerStatus

    /** Nothing to say. */
    data object Quiet : GifPickerStatus
}

/**
 * Searches gifs.nostr.build. Nothing loads until a topic is tapped or text is entered.
 * Suggestions replace the topics while typing, and more pages load near the bottom.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GifPickerSheet(
    onSelect: (Gif) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val repo = remember { GifSearchRepository() }

    var query by remember { mutableStateOf("") }
    var gifs by remember { mutableStateOf<List<Gif>>(emptyList()) }
    val seen = remember { mutableSetOf<String>() }
    var nextOffset by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<GifPickerStatus>(GifPickerStatus.Hint) }
    var chips by remember { mutableStateOf(gifTopicsFor(LocalTime.now().hour)) }

    // What the grid shows, which can differ from the text field until typing pauses.
    var activeQuery by remember { mutableStateOf("") }

    // Counts searches, so one cut short by a newer one writes nothing.
    var generation by remember { mutableIntStateOf(0) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var suggestJob by remember { mutableStateOf<Job?>(null) }
    var typingJob by remember { mutableStateOf<Job?>(null) }
    var pageJob by remember { mutableStateOf<Job?>(null) }

    val gridState = rememberLazyStaggeredGridState()

    suspend fun load(q: String, offset: Int, gen: Int) {
        loading = true
        try {
            var start: Int? = offset
            // With nothing in the grid there's no scrolling to load more, so a page whose GIFs
            // were all dropped is followed by the next. The API's last offset ends this.
            while (start != null) {
                val page = repo.search(q, start)
                if (gen != generation) return
                gifs = gifs + page.gifs.filter { seen.add(it.url) }
                // A cursor that doesn't move would ask for the same page forever.
                nextOffset = page.next?.takeIf { pageAdvanced(start!!, it) }
                start = nextOffset.takeIf { gifs.isEmpty() }
            }
            status = if (gifs.isEmpty()) {
                GifPickerStatus.NoResults(q)
            } else {
                GifPickerStatus.Quiet
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GifSearchException) {
            if (gen == generation) {
                status = GifPickerStatus.Failed(e.kind)
                // Stop paging: the bottom check would otherwise retry the
                // failed page in a loop. A new search starts over.
                nextOffset = null
            }
        } finally {
            if (gen == generation) loading = false
        }
    }

    // The one way a next page loads, so page requests never run in parallel. It runs in
    // the sheet's scope, not the effect's, so a recomposition can't cancel it.
    fun loadNextPage() {
        if (loading || pageJob?.isActive == true || searchJob?.isActive == true) return
        val offset = nextOffset ?: return
        val gen = generation
        val q = activeQuery
        pageJob = scope.launch { load(q, offset, gen) }
    }

    fun submitSearch(q: String) {
        generation++
        val gen = generation
        activeQuery = q
        searchJob?.cancel()
        pageJob?.cancel()
        pageJob = null
        seen.clear()
        gifs = emptyList()
        nextOffset = null
        scope.launch { gridState.scrollToItem(0) }
        if (q.isEmpty()) {
            status = GifPickerStatus.Hint
            searchJob = null
            // The canceled search belongs to an older generation and leaves this alone.
            loading = false
            return
        }
        status = GifPickerStatus.Quiet
        searchJob = scope.launch { load(q, 0, gen) }
    }

    fun requestSuggest(q: String) {
        suggestJob?.cancel()
        suggestJob = scope.launch {
            try {
                val terms = repo.suggest(q)
                // Stale answers (typing moved on) leave the chips alone.
                if (q == query.trim()) chips = terms
            } catch (_: GifSearchException) {
                // Suggestions are a nicety: a failure leaves the chips as they were.
            }
        }
    }

    fun onQueryChange(value: String) {
        query = value
        typingJob?.cancel()
        suggestJob?.cancel()
        val q = value.trim()
        if (q.isEmpty()) chips = gifTopicsFor(LocalTime.now().hour)
        // Searched once typing pauses, not per keystroke: each search is a
        // direct gifs.nostr.build request and each one replaces the grid.
        typingJob = scope.launch {
            delay(350)
            submitSearch(q)
            if (q.isNotEmpty()) requestSuggest(q)
        }
    }

    // Chip taps and the search key skip the debounce; Enter searches now.
    fun searchNow(q: String) {
        typingJob?.cancel()
        suggestJob?.cancel()
        if (q.isEmpty()) chips = gifTopicsFor(LocalTime.now().hour)
        submitSearch(q)
    }

    // Load the next page near the bottom of the grid. The bottom check doesn't
    // read `loading`, so starting a load never restarts this effect; `loading`
    // is in the flow only so the check runs again when a page lands: a page of
    // duplicates or rejected items doesn't grow the grid or fire a scroll event.
    val nearBottom by remember(gridState) {
        derivedStateOf {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            // Until the grid is laid out again, its count is the old one, and the end of the old
            // page would load a page too many.
            info.totalItemsCount == gifs.size &&
                shouldLoadMore(false, nextOffset, last, info.totalItemsCount)
        }
    }
    LaunchedEffect(gridState) {
        snapshotFlow { nearBottom to loading }
            .collect { (near, busy) -> if (near && !busy) loadNextPage() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp)
        ) {
            Text(
                stringResource(R.string.gif_picker_title),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(4.dp))
            // gifs.nostr.build asks for this credit.
            val creditCaption = stringResource(R.string.gif_credit)
            val creditLink = stringResource(R.string.gif_credit_link)
            Text(
                buildAnnotatedString {
                    append(creditCaption)
                    append(" ")
                    withLink(
                        LinkAnnotation.Url(
                            url = "https://nostr.build",
                            styles = TextLinkStyles(
                                style = SpanStyle(textDecoration = TextDecoration.Underline)
                            )
                        )
                    ) {
                        append(creditLink)
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = query,
                onValueChange = ::onQueryChange,
                placeholder = { Text(stringResource(R.string.gif_search_placeholder)) },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = if (query.isEmpty()) null else {
                    {
                        IconButton(onClick = { query = ""; searchNow("") }) {
                            Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.cd_clear))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(50),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { searchNow(query.trim()) }),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                chips.forEach { term ->
                    AssistChip(
                        onClick = {
                            query = term
                            chips = gifTopicsFor(LocalTime.now().hour)
                            searchNow(term)
                        },
                        label = { Text(term) }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    // Leaves room for the status below when the sheet is short.
                    .weight(1f, fill = false)
                    .heightIn(min = 240.dp)
            ) {
                if (loading && gifs.isEmpty()) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                } else if (gifs.isNotEmpty()) {
                    // Columns packed shortest-first, so GIFs of every shape fit
                    // without cropping.
                    val columns = (maxWidth / GIF_COL_WIDTH_DP.dp).roundToInt().coerceIn(2, 5)
                    LazyVerticalStaggeredGrid(
                        columns = StaggeredGridCells.Fixed(columns),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalItemSpacing = 6.dp,
                        state = gridState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 440.dp)
                    ) {
                        items(gifs, key = { it.url }) { gif ->
                            AsyncImage(
                                model = gif.preview,
                                // The real aspect ratio, set before load so the grid never jumps.
                                contentDescription = gif.title.ifBlank {
                                    stringResource(R.string.gif_fallback_label)
                                },
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio((gif.width / gif.height).toFloat().coerceIn(0.25f, 4f))
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { onSelect(gif) }
                            )
                        }
                    }
                }
            }
            if (loading && gifs.isNotEmpty()) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
            val statusText = when (val s = status) {
                GifPickerStatus.Hint -> stringResource(R.string.gif_hint)
                is GifPickerStatus.NoResults -> stringResource(R.string.gif_no_results_for, s.query)
                is GifPickerStatus.Failed -> when (s.kind) {
                    GifErrorKind.UNAVAILABLE -> stringResource(R.string.gif_error_unavailable)
                    GifErrorKind.RATE_LIMITED -> stringResource(R.string.gif_error_rate_limited)
                    GifErrorKind.CONNECTION -> stringResource(R.string.gif_error_connection)
                }
                GifPickerStatus.Quiet -> null
            }
            if (statusText != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status is GifPickerStatus.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
