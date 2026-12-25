package com.purebrowser.reader

import android.content.Context
import android.webkit.WebView
import com.purebrowser.core.UrlUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.WeakHashMap
import kotlin.coroutines.resume

/** A source navigation invalidates extraction even when it reloads the same URL. */
internal class ReaderDocumentGeneration {
    @Volatile private var value = 0L
    fun onPageStarted() { value++ }
    fun capture(): Long = value
    fun isCurrent(captured: Long): Boolean = captured == value
}

internal data class ReaderDocument(val title: String, val language: String, val content: String,
    val byline: String, val siteName: String, val paragraphs: List<String>) {
    fun speechArticle() = ReaderArticle(title, language, paragraphs)
}

/** Extracts original article markup without changing the source page. */
object ReaderMode {
    private const val JS_EVALUATE_TIMEOUT_MS = 12_000L
    @Volatile private var extractionPayload: String? = null
    private val documents = WeakHashMap<WebView, ReaderDocumentGeneration>()
    private fun generation(view: WebView) = synchronized(documents) {
        documents.getOrPut(view) { ReaderDocumentGeneration() }
    }
    fun onPageStarted(view: WebView) { generation(view).onPageStarted() }

    internal fun extract(view: WebView, scope: CoroutineScope, result: (ReaderDocument?) -> Unit) {
        extract(view, scope, isCurrent = { true }, result = result)
    }

    /**
     * Extracts for the current document generation and caller request. Hash-only URL changes stay on
     * the same document; non-hash pushState changes re-extract once on the new URL (then report null
     * if the URL keeps moving). A superseded request or a new document generation drops its result.
     */
    internal fun extract(
        view: WebView,
        scope: CoroutineScope,
        isCurrent: () -> Boolean,
        result: (ReaderDocument?) -> Unit,
    ) {
        val document = generation(view)
        val captured = document.capture()
        fun active() = document.isCurrent(captured) && isCurrent()
        scope.launch {
            val initialUrl = view.url
            if (initialUrl == null || !UrlUtils.isHttpUrl(initialUrl)) {
                if (active()) result(null)
                return@launch
            }
            var expectedUrl: String = initialUrl
            val script = try {
                withContext(Dispatchers.IO) { extractionScript(view.context.applicationContext) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (script == null) {
                if (active()) result(null)
                return@launch
            }
            var retried = false
            while (true) {
                if (!active()) return@launch
                val beforeJsUrl = view.url
                if (beforeJsUrl == null || !UrlUtils.isHttpUrl(beforeJsUrl)) {
                    result(null)
                    return@launch
                }
                if (!sameDocumentUrl(expectedUrl, beforeJsUrl)) {
                    if (retried) { result(null); return@launch }
                    retried = true
                    expectedUrl = beforeJsUrl
                }
                val raw = evaluateScript(view, script)
                if (!active()) return@launch
                val afterJsUrl = view.url
                if (afterJsUrl == null || !UrlUtils.isHttpUrl(afterJsUrl)) {
                    result(null)
                    return@launch
                }
                if (!sameDocumentUrl(expectedUrl, afterJsUrl)) {
                    if (retried) { result(null); return@launch }
                    retried = true
                    expectedUrl = afterJsUrl
                    continue
                }
                val extracted = withContext(Dispatchers.Default) { parseDocument(raw) }
                if (!active()) return@launch
                val afterParseUrl = view.url
                if (afterParseUrl == null || !UrlUtils.isHttpUrl(afterParseUrl)) {
                    result(null)
                    return@launch
                }
                if (!sameDocumentUrl(expectedUrl, afterParseUrl)) {
                    if (retried) { result(null); return@launch }
                    retried = true
                    expectedUrl = afterParseUrl
                    continue
                }
                result(extracted)
                return@launch
            }
        }
    }

    private fun sameDocumentUrl(first: String, second: String): Boolean =
        first == second || first.substringBefore('#') == second.substringBefore('#')

    private suspend fun evaluateScript(view: WebView, script: String): String? = withTimeoutOrNull(JS_EVALUATE_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            runCatching {
                view.evaluateJavascript(script) { value ->
                    if (continuation.isActive) continuation.resume(value)
                }
            }.onFailure {
                if (continuation.isActive) continuation.resume(null)
            }
        }
    }

    private fun parseDocument(raw: String?): ReaderDocument? = runCatching {
        if (raw == null || raw.length > 18_100_000) return@runCatching null
        val value = org.json.JSONObject(raw)
        val content = value.getString("content")
        if (content.length > 2_000_000) return@runCatching null
        val values = value.getJSONArray("paragraphs")
        val paragraphs = (0 until values.length()).map { values.getString(it) }
        if (paragraphs.isEmpty() || paragraphs.sumOf { it.length.toLong() } > 1_000_000L) return@runCatching null
        ReaderDocument(value.getString("title").take(512), value.getString("language").take(64), content,
            value.optString("byline"), value.optString("siteName"), paragraphs)
    }.getOrNull()

    fun applyStyle(view: WebView, style: ReaderStyle, darkTheme: Boolean) {
        view.evaluateJavascript("window.__pureReaderApply && window.__pureReaderApply(${styleJson(style, darkTheme)})", null)
    }

    internal fun styleJson(style: ReaderStyle, darkTheme: Boolean): String {
        val paper = when (style.paper) {
            ReaderStyle.Paper.SYSTEM -> if (darkTheme) "dark" else "light"
            ReaderStyle.Paper.WARM -> "warm"
            ReaderStyle.Paper.DARK -> "dark"
        }
        return "{\"size\":${style.size},\"lineHeight\":${style.lineHeight},\"paper\":\"$paper\"}"
    }

    private fun extractionScript(context: Context): String = extractionPayload ?: run {
        val readability = context.assets.open("readability.js").bufferedReader().use { it.readText() }
        val text = context.assets.open("reader-text.js").bufferedReader().use { it.readText() }
        val extraction = context.assets.open("reader-extract.js").bufferedReader().use { it.readText() }
        // The library and both helpers are local to this evaluation on the source page.
        ("(function () { var module;\n" + readability + "\n" + text + "\n" + extraction +
            "\ntry { return __pureReaderExtract(); } catch (_) { return null; } })()")
            .also { extractionPayload = it }
    }
}
