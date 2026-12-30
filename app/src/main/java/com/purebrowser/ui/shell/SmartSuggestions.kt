package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.ui.semantics.Role

import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.purebrowser.core.UrlUtils
import com.purebrowser.core.WebLinkExtractor
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.HistoryManager
import com.purebrowser.search.SearchEngine
import com.purebrowser.search.SearchSuggestionProvider
import com.purebrowser.ui.theme.BrowserColors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import android.os.CancellationSignal
import com.purebrowser.data.cancellableQuery
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

/** What clicking a suggestion row does; "search this exact text" no longer re-guesses. */
sealed interface SuggestionAction {
    data class Visit(val url: String) : SuggestionAction
    data class Search(val query: String) : SuggestionAction
}

data class Suggestion(
    val title: String,
    val url: String,
    val type: SuggestionType,
    val action: SuggestionAction,
    val visitCount: Int = 0,
    val lastVisit: Long = 0,
    val faviconUrl: String? = null
) {
    /** Stable identity for dedup and LazyColumn keys. */
    val key: String
        get() = when (val a = action) {
            is SuggestionAction.Visit -> "v:${a.url}"
            is SuggestionAction.Search -> "s:${a.query}"
        }

    /** Text the fill button drops into the omnibar. */
    val fillText: String
        get() = when (val a = action) {
            is SuggestionAction.Visit -> a.url
            is SuggestionAction.Search -> a.query
        }
}

enum class SuggestionType {
    BOOKMARK,
    HISTORY,
    SEARCH,
    /** An HTTP(S) link extracted from pasted text. */
    LINK,
    /** A keyword suggestion returned by the current search engine. */
    SEARCH_SUGGESTION
}

@Composable
fun SmartSuggestions(
    query: String,
    bookmarkManager: BookmarkManager,
    historyManager: HistoryManager?,
    searchEngine: SearchEngine,
    onlineSuggestionsEnabled: Boolean,
    suggestionProvider: SearchSuggestionProvider?,
    onSuggestionAction: (SuggestionAction) -> Unit,
    onFillSuggestion: (String) -> Unit,
    modifier: Modifier = Modifier,
    bookmarkSuggestionsEnabled: Boolean = true,
    historySuggestionsEnabled: Boolean = true,
    isIncognito: Boolean = false,
    hasComposingText: Boolean = false,
    maxHeight: androidx.compose.ui.unit.Dp = 400.dp,
) {
    val textResources = localizedResources()
    // Each source updates independently so local rows never wait on the network.
    // A null scan for this exact input must never allow a network send.
    var extractedLinks by remember(query) { mutableStateOf<List<String>?>(null) }
    var localSuggestions by remember(
        bookmarkManager, historyManager, bookmarkSuggestionsEnabled, historySuggestionsEnabled, isIncognito,
    ) {
        mutableStateOf("" to emptyList<Suggestion>())
    }
    var onlineTerms by remember(searchEngine, suggestionProvider, onlineSuggestionsEnabled, isIncognito, hasComposingText) {
        mutableStateOf("" to emptyList<String>())
    }

    // Local pass: links, bookmarks and (outside incognito) history.
    LaunchedEffect(query, bookmarkManager, historyManager, bookmarkSuggestionsEnabled, historySuggestionsEnabled, isIncognito) {
        if (query.isBlank()) {
            localSuggestions = "" to emptyList()
            return@LaunchedEffect
        }

        delay(150) // Debounce
        val links = withContext(Dispatchers.IO) { WebLinkExtractor.extractWebLinks(query) }
        extractedLinks = links
        val local = if (!bookmarkSuggestionsEnabled && !historySuggestionsEnabled) {
            emptyList()
        } else withContext(Dispatchers.IO) {
            cancellableQuery { signal ->
                val found = mutableListOf<Suggestion>()
                if (bookmarkSuggestionsEnabled) {
                    runCatching { bookmarkManager.suggestions(query, signal) }
                        .getOrDefault(emptyList())
                        .forEach { bookmark ->
                            found += Suggestion(
                                title = bookmark.title,
                                url = bookmark.url,
                                type = SuggestionType.BOOKMARK,
                                action = SuggestionAction.Visit(bookmark.url),
                                faviconUrl = bookmark.faviconUrl,
                            )
                        }
                }
                signal.throwIfCanceled()
                if (historySuggestionsEnabled) {
                    found += historySuggestions(historyManager, query, isIncognito, signal)
                }
                rankSuggestions(query, found)
            }
        }
        localSuggestions = query to local
    }

    // Online pass: the current engine's keyword suggestions. Restarts (and cancels) on
    // every query, engine, switch or mode change, and keeps its rows empty while the IME
    // is still composing so half-typed pinyin never becomes a suggestion.
    LaunchedEffect(query, searchEngine, onlineSuggestionsEnabled, suggestionProvider, hasComposingText, isIncognito, extractedLinks) {
        if (query.isBlank()) onlineTerms = "" to emptyList()
        if (!onlineSuggestionsEnabled || suggestionProvider == null || hasComposingText) return@LaunchedEffect

        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.length > 100) return@LaunchedEffect
        // Wait for the scan of this exact query; an empty list from the previous query (or
        // before the scan starts) is not proof that the pasted text contains no link.
        val links = extractedLinks ?: return@LaunchedEffect
        // A URL-shaped input, or mixed text that already contains a link, must not be
        // shipped to the search engine as a keyword. The link extraction already ran on
        // Dispatchers.IO for the local rows; reuse its result instead of parsing the text
        // again on the main thread.
        if (UrlUtils.isNavigableInput(query)) return@LaunchedEffect
        if (links.isNotEmpty()) return@LaunchedEffect
        // Belt and braces for a scheme the extractor could not turn into a valid link: never
        // ship text that still visibly contains a URL scheme to the suggestion service.
        if (query.contains("http://", ignoreCase = true) || query.contains("https://", ignoreCase = true)) {
            return@LaunchedEffect
        }

        delay(250) // Debounce
        val engine = searchEngine
        val terms = suggestionProvider.fetch(engine, trimmed, isIncognito)
        // Cancellation disconnects the old request; also cover the window after resume.
        currentCoroutineContext().ensureActive()
        onlineTerms = query to terms
    }

    val suggestions = if (query.isBlank()) emptyList() else assembleSuggestions(
        searchTitle = textResources.getString(R.string.ui_search, query.trim()),
        query = query,
        links = extractedLinks.orEmpty(),
        onlineTerms = when {
            onlineTerms.first == query -> onlineTerms.second
            query.startsWith(onlineTerms.first, ignoreCase = true) && !UrlUtils.isNavigableInput(query) ->
                onlineTerms.second.filter { it.startsWith(query.trim(), ignoreCase = true) }
            else -> emptyList()
        },
        localRanked = if (localSuggestions.first == query) localSuggestions.second else
            localSuggestions.second.filter {
                it.title.contains(query.trim(), ignoreCase = true) || it.url.contains(query.trim(), ignoreCase = true)
            },
        linkTitle = { url -> textResources.getString(R.string.suggestion_visit_site, UrlUtils.hostOf(url) ?: url) },
    )

    if (suggestions.isNotEmpty()) {
        Card(
            modifier = modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    BrowserColors.cardBorder,
                    MaterialTheme.shapes.large,
                ),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
        ) {
            LazyColumn(
                modifier = Modifier.heightIn(max = maxHeight)
            ) {
                items(suggestions, key = { it.key }) { suggestion ->
                    SuggestionItem(
                        suggestion = suggestion,
                        onClick = { onSuggestionAction(suggestion.action) },
                        onFill = { onFillSuggestion(suggestion.fillText) }
                    )
                    if (suggestion != suggestions.last()) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionItem(
    suggestion: Suggestion,
    onClick: () -> Unit,
    onFill: () -> Unit,
) {
    val textResources = localizedResources()
    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.5f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .browserFocusRing(MaterialTheme.shapes.small, inset = true)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Icon
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(
                    MaterialTheme.colorScheme.surfaceContainerHigh
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(
                    when (suggestion.type) {
                        SuggestionType.BOOKMARK -> R.drawable.ic_ui_bookmark
                        SuggestionType.HISTORY -> R.drawable.ic_ui_history
                        SuggestionType.LINK -> R.drawable.ic_ui_open_in_new
                        else -> R.drawable.ic_ui_search
                    },
                ),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Title and URL
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = suggestion.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (largeText) Int.MAX_VALUE else 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            // LINK rows show the full target so the user sees where a click lands.
            if (suggestion.url.isNotEmpty() &&
                suggestion.type != SuggestionType.SEARCH && suggestion.type != SuggestionType.SEARCH_SUGGESTION
            ) {
                Text(
                    text = suggestion.url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (largeText) Int.MAX_VALUE else 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
        }

        BrowserIconButton(onClick = onFill) {
            Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_ui_fill_input),
                contentDescription = textResources.getString(R.string.suggestion_fill, suggestion.title))
        }

    }
}

/**
 * History rows for the local pass. An incognito window never reads normal-mode history, so a
 * private session cannot suggest the pages another session visited.
 */
internal fun historySuggestions(
    historyManager: HistoryManager?,
    query: String,
    isIncognito: Boolean,
    signal: CancellationSignal? = null,
): List<Suggestion> {
    if (isIncognito) return emptyList()
    return runCatching { historyManager?.suggestions(query, signal).orEmpty() }
        .getOrDefault(emptyList())
        .map { entry ->
            Suggestion(
                title = entry.title,
                url = entry.url,
                type = SuggestionType.HISTORY,
                action = SuggestionAction.Visit(entry.url),
                visitCount = entry.visitCount,
                lastVisit = entry.visitTime,
            )
        }
}

/**
 * Merges all sources into the final rows: links first, then a web address's search alternative,
 * then online suggestions (capped), then local matches — at most [maxRows] total.
 * Duplicate actions across sources collapse to their first occurrence.
 */
internal fun assembleSuggestions(
    searchTitle: String,
    query: String,
    links: List<String>,
    onlineTerms: List<String>,
    localRanked: List<Suggestion>,
    linkTitle: (String) -> String,
    maxRows: Int = 8,
    maxOnline: Int = 5,
): List<Suggestion> {
    val rows = mutableListOf<Suggestion>()
    val seen = HashSet<String>()
    fun add(suggestion: Suggestion): Boolean {
        if (!seen.add(suggestion.key)) return false
        rows += suggestion
        return true
    }

    links.take(WebLinkExtractor.MAX_LINKS).forEach { url ->
        add(Suggestion(title = linkTitle(url), url = url, type = SuggestionType.LINK, action = SuggestionAction.Visit(url)))
    }
    val trimmed = query.trim()
    // A direct web address needs a search alternative (for example "react.js").
    // Keywords already search on submission; app links and other schemes are not web pages.
    if (UrlUtils.isNavigableInput(trimmed) &&
        UrlUtils.isHttpUrl(UrlUtils.normalizeOrSearch(trimmed, ""))) {
        add(Suggestion(title = searchTitle, url = "", type = SuggestionType.SEARCH, action = SuggestionAction.Search(trimmed)))
    }

    var onlineCount = 0
    for (term in onlineTerms) {
        if (rows.size >= maxRows || onlineCount >= maxOnline) break
        val clean = term.trim()
        if (clean.isEmpty() || clean == trimmed) continue
        if (add(Suggestion(title = clean, url = "", type = SuggestionType.SEARCH_SUGGESTION, action = SuggestionAction.Search(clean)))) {
            onlineCount++
        }
    }
    for (local in localRanked) {
        if (rows.size >= maxRows) break
        add(local)
    }
    return rows.take(maxRows)
}

internal fun rankSuggestions(query: String, candidates: List<Suggestion>, now: Long = System.currentTimeMillis()): List<Suggestion> {
    val needle = query.trim().lowercase(java.util.Locale.ROOT).removePrefix("https://").removePrefix("http://").trimEnd('/')
    val merged = candidates.groupBy { it.url }.values.map { group ->
        val saved = group.firstOrNull { it.type == SuggestionType.BOOKMARK } ?: group.first()
        saved.copy(visitCount = group.maxOf { it.visitCount }, lastVisit = group.maxOf { it.lastVisit })
    }
    fun score(s: Suggestion): Long {
        val address = s.url.lowercase(java.util.Locale.ROOT).removePrefix("https://").removePrefix("http://")
        val host = address.substringBefore('/').removePrefix("www.")
        return (when {
            host == needle || address.trimEnd('/') == needle -> 10000L
            host.startsWith(needle) -> 6000L
            address.startsWith(needle) -> 4000L
            s.title.startsWith(query.trim(), true) -> 3000L
            else -> 1000L
        }) + (if (s.type == SuggestionType.BOOKMARK) 200L else 0L) +
            s.visitCount.coerceIn(0, 100) + (if (s.lastVisit > 0 && now - s.lastVisit < 86_400_000) 100L else 0L)
    }
    return merged.sortedWith(compareByDescending<Suggestion>(::score).thenByDescending { it.lastVisit }.thenBy { it.url })
}
