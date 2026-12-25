package com.purebrowser.translate

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

data class TranslationPageItem(val id: Int, val text: String, val visible: Boolean = true, val version: Int = 0)
data class TranslationPage(
    val items: List<TranslationPageItem>,
    val totalCharacters: Int,
    val truncated: Boolean,
    val removedIds: Set<Int> = emptySet(),
) {
    fun updatePending(pending: MutableMap<Int, TranslationPageItem>) {
        removedIds.forEach { pending.remove(it) }
        items.forEach { item ->
            if (item.version >= (pending[item.id]?.version ?: -1)) pending[item.id] = item
        }
    }
}

data class TranslationComparisonSession(
    val totalCharacters: Int,
    val totalGroups: Int,
    val truncated: Boolean,
)

data class TranslationComparisonBatch(
    val items: List<TranslationPageItem>,
    val totalCharacters: Int,
    val doneCharacters: Int,
    val totalGroups: Int,
    val doneGroups: Int,
    val pending: Int,
    val complete: Boolean,
    val truncated: Boolean,
)

/** Reads and replaces text nodes without handing the page's HTML back to the renderer. */
class PageTranslator(context: Context) {
    private val script: String = com.purebrowser.core.BundledScripts.read(context, "translation.js")

    suspend fun collect(webView: WebView): TranslationPage = withContext(Dispatchers.Main.immediate) {
        evaluate(webView, script)
        decodePage(evaluate(webView, "window.__pureTranslateCollect ? window.__pureTranslateCollect() : null"))
    }

    suspend fun collectNewReplace(webView: WebView): TranslationPage =
        withContext(Dispatchers.Main.immediate) {
            decodePage(evaluate(
                webView,
                "window.__pureTranslateReplaceCollectNew ? window.__pureTranslateReplaceCollectNew() : null",
            ))
        }

    suspend fun startComparison(webView: WebView): TranslationComparisonSession =
        withContext(Dispatchers.Main.immediate) {
            evaluate(webView, script)
            val raw = evaluate(
                webView,
                "window.__pureTranslateCompareStart ? window.__pureTranslateCompareStart() : null",
            ) ?: throw TranslationException("Translation helper is unavailable")
            val json = decodeString(raw) ?: throw TranslationException("Translation helper returned no data")
            val root = runCatching { JSONObject(json) }.getOrElse {
                throw TranslationException("Translation helper returned malformed data", it)
            }
            TranslationComparisonSession(
                totalCharacters = root.optInt("totalCharacters"),
                totalGroups = root.optInt("totalGroups"),
                truncated = root.optBoolean("truncated"),
            )
        }

    suspend fun takeReady(webView: WebView, maxGroups: Int = 16): TranslationComparisonBatch =
        withContext(Dispatchers.Main.immediate) {
            val raw = evaluate(
                webView,
                "window.__pureTranslateTakeReady ? window.__pureTranslateTakeReady($maxGroups, 6000) : null",
            ) ?: throw TranslationException("Translation helper is unavailable")
            val json = decodeString(raw) ?: throw TranslationException("Translation helper returned no data")
            val root = runCatching { JSONObject(json) }.getOrElse {
                throw TranslationException("Translation helper returned malformed data", it)
            }
            val array = root.optJSONArray("items") ?: JSONArray()
            val items = buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val text = item.optString("text")
                    if (text.isNotBlank()) {
                        add(TranslationPageItem(item.optInt("id"), text, visible = true, version = item.optInt("version")))
                    }
                }
            }
            TranslationComparisonBatch(
                items = items,
                totalCharacters = root.optInt("totalCharacters"),
                doneCharacters = root.optInt("doneCharacters"),
                totalGroups = root.optInt("totalGroups"),
                doneGroups = root.optInt("doneGroups"),
                pending = root.optInt("pending"),
                complete = root.optBoolean("complete"),
                truncated = root.optBoolean("truncated"),
            )
        }

    suspend fun requeueComparison(webView: WebView, ids: List<Int>) =
        withContext(Dispatchers.Main.immediate) {
            if (ids.isEmpty()) return@withContext
            val array = JSONArray()
            ids.forEach { array.put(it) }
            webView.evaluateJavascript("window.__pureTranslateRequeue && window.__pureTranslateRequeue($array)", null)
        }

    /** Reclaim untranslated JS entries after losing a collection callback, with no native batch in flight. */
    suspend fun resumeUnacknowledged(webView: WebView) =
        withContext(Dispatchers.Main.immediate) {
            webView.evaluateJavascript("window.__pureTranslateResume && window.__pureTranslateResume([])", null)
        }

    suspend fun comparisonStatus(webView: WebView): TranslationComparisonBatch =
        withContext(Dispatchers.Main.immediate) {
            val raw = evaluate(
                webView,
                "window.__pureTranslateCompareStatus ? window.__pureTranslateCompareStatus() : null",
            ) ?: throw TranslationException("Translation helper is unavailable")
            val json = decodeString(raw) ?: throw TranslationException("Translation helper returned no data")
            val root = runCatching { JSONObject(json) }.getOrElse {
                throw TranslationException("Translation helper returned malformed data", it)
            }
            TranslationComparisonBatch(
                items = emptyList(),
                totalCharacters = root.optInt("totalCharacters"),
                doneCharacters = root.optInt("doneCharacters"),
                totalGroups = root.optInt("totalGroups"),
                doneGroups = root.optInt("doneGroups"),
                pending = root.optInt("pending"),
                complete = root.optBoolean("complete"),
                truncated = root.optBoolean("truncated"),
            )
        }

    suspend fun apply(webView: WebView, translated: List<Triple<Int, Int, String>>): Int =
        withContext(Dispatchers.Main.immediate) {
            val array = JSONArray()
            translated.forEach { (id, version, text) ->
                array.put(JSONObject().put("id", id).put("version", version).put("text", text))
            }
            evaluate(webView, "window.__pureTranslateApply && window.__pureTranslateApply($array)")
                ?.toIntOrNull() ?: 0
        }

    suspend fun requeueReplace(webView: WebView, items: List<TranslationPageItem>) =
        withContext(Dispatchers.Main.immediate) {
            val array = JSONArray()
            items.forEach { array.put(JSONObject().put("id", it.id).put("version", it.version)) }
            webView.evaluateJavascript("window.__pureTranslateReplaceRequeue && window.__pureTranslateReplaceRequeue($array)", null)
        }

    suspend fun applyComparison(webView: WebView, translated: List<Pair<Int, String>>, targetLanguage: String): Int =
        withContext(Dispatchers.Main.immediate) {
            val array = JSONArray()
            translated.forEach { (id, text) -> array.put(JSONObject().put("id", id).put("text", text)) }
            evaluate(
                webView,
                "window.__pureTranslateCompareApply && window.__pureTranslateCompareApply(" +
                    "$array, ${JSONObject.quote(targetLanguage)})",
            )?.toIntOrNull() ?: 0
        }

    suspend fun visibleIds(webView: WebView, mode: TranslationPageMode): Set<Int> =
        withContext(Dispatchers.Main.immediate) {
            val raw = evaluate(
                webView,
                "window.__pureTranslateVisibleIds ? window.__pureTranslateVisibleIds(" +
                    JSONObject.quote(if (mode == TranslationPageMode.COMPARE) "compare" else "replace") + ") : '[]'",
            ) ?: return@withContext emptySet()
            val decoded = decodeString(raw) ?: return@withContext emptySet()
            runCatching {
                val array = JSONArray(decoded)
                buildSet { for (index in 0 until array.length()) add(array.optInt(index)) }
            }.getOrDefault(emptySet())
        }

    suspend fun restore(webView: WebView) = withContext(Dispatchers.Main.immediate) {
        evaluate(webView, "window.__pureTranslateRestore && window.__pureTranslateRestore()")
    }

    suspend fun restoreComparison(webView: WebView) = withContext(Dispatchers.Main.immediate) {
        evaluate(webView, "window.__pureTranslateCompareRestore && window.__pureTranslateCompareRestore()")
    }

    suspend fun translatedMode(webView: WebView): TranslationPageMode? = withContext(Dispatchers.Main.immediate) {
        val raw = evaluate(
            webView,
            "window.__pureTranslateTranslatedMode ? window.__pureTranslateTranslatedMode() : 'none'",
        )
        when (decodeString(raw)) {
            "compare" -> TranslationPageMode.COMPARE
            "replace" -> TranslationPageMode.REPLACE
            else -> null
        }
    }

    suspend fun selection(webView: WebView): String = withContext(Dispatchers.Main.immediate) {
        val raw = evaluate(webView, "window.__pureTranslateSelection ? window.__pureTranslateSelection() : " +
            "(window.getSelection ? String(window.getSelection()) : '')")
        decodeString(raw).orEmpty().trim()
    }

    private fun decodePage(raw: String?): TranslationPage {
        val json = decodeString(raw) ?: throw TranslationException("Translation helper returned no data")
        val root = runCatching { JSONObject(json) }.getOrElse {
            throw TranslationException("Translation helper returned malformed data", it)
        }
        val array = root.optJSONArray("items") ?: JSONArray()
        val items = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val text = item.optString("text")
                if (text.isNotBlank()) {
                    add(TranslationPageItem(
                        item.optInt("id"),
                        text,
                        item.optBoolean("visible", true),
                        item.optInt("version"),
                    ))
                }
            }
        }
        val removed = root.optJSONArray("removedIds") ?: JSONArray()
        return TranslationPage(
            items, root.optInt("total"), root.optBoolean("truncated"),
            buildSet { for (index in 0 until removed.length()) add(removed.getInt(index)) },
        )
    }

    private class EvaluationResult(val value: String?)

    private suspend fun evaluate(webView: WebView, code: String): String? {
        val result = withTimeoutOrNull(EVALUATE_TIMEOUT_MS) {
            suspendCancellableCoroutine<EvaluationResult> { continuation ->
                runCatching {
                    webView.evaluateJavascript(code) { value ->
                        if (continuation.isActive) continuation.resume(EvaluationResult(value))
                    }
                }.onFailure {
                    if (continuation.isActive) continuation.resume(EvaluationResult(null))
                }
            }
        } ?: throw TranslationException("Page translation timed out")
        return result.value
    }

    private fun decodeString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    internal companion object {
        const val EVALUATE_TIMEOUT_MS = 12_000L
    }
}
