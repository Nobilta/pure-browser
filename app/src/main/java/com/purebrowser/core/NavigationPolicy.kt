package com.purebrowser.core

import com.purebrowser.search.SearchEngine
import com.purebrowser.search.UrlOrSearch

/**
 * The result of submitting text from the omnibar.
 *
 * Keeping this decision separate from [MainActivity] makes the security boundary explicit:
 * only HTTP(S), `about:` and app hand-offs (`scheme://…`, or a known opaque scheme with a
 * payload) can become a direct navigation. Everything else is converted to a search URL,
 * even if a native helper returns an opaque scheme unchanged after a library upgrade.
 *
 * FTP is the third outcome: nothing renders an FTP address, so the submission becomes a download
 * task instead of a page.
 */
sealed interface NavigationTarget {
    data class Load(val url: String) : NavigationTarget
    data class External(val url: String) : NavigationTarget
    data class Download(val url: String) : NavigationTarget
}

/** Pure URL/search routing shared by the visible action and the imperative WebView host. */
object NavigationPolicy {

    fun resolve(input: String, searchEngine: SearchEngine): NavigationTarget {
        val normalized = UrlOrSearch.resolve(input, searchEngine)
        val directInput = UrlUtils.isNavigableInput(input)
        val scheme = UrlUtils.schemeOf(normalized)

        return when {
            directInput && (scheme == "http" || scheme == "https" || scheme == "about") ->
                NavigationTarget.Load(normalized)

            directInput && UrlUtils.isTypedHandoff(normalized) ->
                NavigationTarget.External(normalized)

            directInput && scheme == "ftp" ->
                NavigationTarget.Download(normalized)

            // Do not trust a native normalizer with an unknown opaque scheme. This second
            // construction is deliberately the safe branch and cannot execute javascript:
            // or hand a page-controlled custom protocol to another application.
            else -> NavigationTarget.Load(searchEngine.buildSearchUrl(input.trim()))
        }
    }
}
