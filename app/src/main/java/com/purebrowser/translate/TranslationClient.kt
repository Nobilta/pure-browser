package com.purebrowser.translate

import android.text.Html
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal class TranslationException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Direct device-to-provider translation; no developer-run proxy or shared API key. */
class TranslationClient(private val settings: TranslationSettings) {

    suspend fun translate(text: String, target: String = settings.targetLanguage): String =
        translateAll(listOf(text), target).single()

    /**
     * Splits and batches text within each provider's per-request character and URL limits.
     */
    suspend fun translateAll(
        texts: List<String>,
        target: String = settings.targetLanguage,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<String> = withContext(Dispatchers.IO) {
        require(texts.isNotEmpty())
        when (settings.provider) {
            TranslationProvider.MYMEMORY -> translateBatched(
                texts = texts,
                target = target,
                maxTextChars = MYMEMORY_MAX_CHARS,
                maxChunkChars = MYMEMORY_CHUNK_CHARS,
                translateOne = { text, lang -> translateMyMemory(text, lang) },
                autoSourceOf = if (settings.sourceLanguage == "auto") ::detectSourceLanguage else null,
                onProgress = onProgress,
            )
            TranslationProvider.GOOGLE -> translateBatched(
                texts = texts,
                target = target,
                maxTextChars = GOOGLE_MAX_TEXT_CHARS,
                maxChunkChars = GOOGLE_CHUNK_CHARS,
                maxTextBytes = GOOGLE_MAX_URL_BYTES,
                translateOne = { text, lang -> translateGoogle(text, lang) },
                onProgress = onProgress,
            )
            TranslationProvider.AZURE -> {
                if (settings.azureKey.isBlank()) throw TranslationException("Azure API key is missing")
                translateParts(texts, 10_000, 40, onProgress) { translateAzure(it, target) }
            }
            TranslationProvider.DEEPL -> {
                if (settings.deeplKey.isBlank()) throw TranslationException("DeepL API key is missing")
                translateParts(texts, 20_000, 40, onProgress) { translateDeepL(it, target) }
            }
            TranslationProvider.LIBRETRANSLATE -> {
                val endpoint = settings.libreEndpoint.trim()
                if (!com.purebrowser.core.TextDownloader.isHttpUrl(endpoint)) {
                    throw TranslationException("LibreTranslate endpoint is missing")
                }
                translateParts(texts, 5_000, 1, onProgress) { listOf(translateLibre(it.single(), target, endpoint)) }
            }
        }
    }

    /**
     * Batches page text into provider-sized requests while preserving one output per input.
     * A marker between pieces survives both providers and is removed before the result is
     * returned; a provider that changes or drops a marker is rejected instead of silently
     * shifting translations between text nodes.
     */
    internal suspend fun translateBatched(
        texts: List<String>,
        target: String,
        maxTextChars: Int,
        maxChunkChars: Int,
        maxTextBytes: Int? = null,
        translateOne: suspend (String, String) -> String,
        autoSourceOf: ((String) -> String)? = null,
        onProgress: (Int, Int) -> Unit,
    ): List<String> {
        data class Piece(val item: Int, val part: Int, val text: String, val bytes: Int, val source: String?)

        val parts = List(texts.size) { ArrayList<String>() }
        val pieces = ArrayList<Piece>()
        texts.forEachIndexed { item, text ->
            if (text.isBlank()) return@forEachIndexed
            splitForUrl(text, maxTextChars, maxTextBytes).forEachIndexed { part, chunk ->
                parts[item] += ""
                pieces += Piece(item, part, chunk,
                    if (maxTextBytes == null) 0 else encode(chunk).length, autoSourceOf?.invoke(chunk))
            }
        }
        if (pieces.isEmpty()) return texts.map { "" }

        val chunks = ArrayList<List<Piece>>()
        var current = ArrayList<Piece>()
        var currentChars = 0
        var currentBytes = 0
        for (piece in pieces) {
            val extra = piece.text.length + MARKER_OVERHEAD
            val separatorBytes = if (current.isEmpty() || maxTextBytes == null) 0
                else encode(marker(current.lastIndex)).length
            val sourceChanged = current.isNotEmpty() && autoSourceOf != null &&
                current.first().source != piece.source
            if (current.isNotEmpty() && (currentChars + extra > maxChunkChars || sourceChanged ||
                    (maxTextBytes != null && currentBytes + separatorBytes + piece.bytes > maxTextBytes))) {
                chunks += current
                current = ArrayList()
                currentChars = 0
                currentBytes = 0
            }
            currentBytes += piece.bytes + if (current.isEmpty()) 0 else separatorBytes
            current += piece
            currentChars += extra
        }
        if (current.isNotEmpty()) chunks += current

        chunks.forEachIndexed { chunkIndex, chunk ->
            currentCoroutineContext().ensureActive()
            val translated: List<String> = if (chunk.size == 1) {
                listOf(translateOne(chunk.single().text, target))
            } else {
                val request = buildString {
                    chunk.forEachIndexed { index, piece ->
                        if (index > 0) append(marker(index - 1))
                        append(piece.text)
                    }
                }
                parseMarkedTranslation(translateOne(request, target), chunk.size)
            }
            chunk.forEachIndexed { index, piece ->
                parts[piece.item][piece.part] = translated[index]
            }
            onProgress(chunkIndex + 1, chunks.size)
            if (chunkIndex + 1 < chunks.size) delay(BATCH_DELAY_MS)
        }
        return parts.map { itemParts -> itemParts.filter { it.isNotBlank() }.joinToString(" ").trim() }
    }

    /** Splits at a nearby space/punctuation boundary, never inside a UTF-16 surrogate pair. */
    internal fun splitForProvider(text: String, maxChars: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val result = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + maxChars, text.length)
            if (end < text.length) {
                val window = text.substring(start, end)
                val cut = maxOf(window.lastIndexOf(' '), window.lastIndexOf('\n'), window.lastIndexOf(". "))
                if (cut >= maxChars / 2) end = start + cut + 1
                if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
                if (end <= start) end = minOf(start + maxChars, text.length)
            }
            val part = text.substring(start, end).trim()
            if (part.isNotEmpty()) result += part
            start = end
            while (start < text.length && text[start].isWhitespace()) start++
        }
        return result.ifEmpty { listOf(text.take(maxChars)) }
    }

    /**
     * Provider text limits are in characters, but a GET URL limit is in percent-encoded UTF-8
     * bytes. CJK text expands by roughly 9 bytes per character, so 1,800 characters can still
     * produce a 16 KB URI. Split on a character boundary first, then tighten only the pieces
     * whose encoded form would exceed the URL budget.
     */
    internal fun splitForUrl(text: String, maxChars: Int, maxBytes: Int?): List<String> {
        val parts = splitForProvider(text, maxChars)
        if (maxBytes == null) return parts
        val result = ArrayList<String>()
        for (part in parts) {
            if (URLEncoder.encode(part, "UTF-8").length <= maxBytes) {
                result += part
                continue
            }
            var start = 0
            while (start < part.length) {
                var end = start
                var bytes = 0
                // Walk whole code points. A binary search that adjusts out of the middle of a
                // surrogate pair can return to `start` without moving forward and spin forever
                // on a run of emoji.
                while (end < part.length) {
                    val codePoint = part.codePointAt(end)
                    val next = end + Character.charCount(codePoint)
                    val encoded = URLEncoder.encode(part.substring(end, next), "UTF-8").length
                    if (end > start && bytes + encoded > maxBytes) break
                    bytes += encoded
                    end = next
                }
                if (end <= start) {
                    end = start + Character.charCount(part.codePointAt(start))
                }
                val piece = part.substring(start, end).trim()
                if (piece.isNotEmpty()) result += piece
                start = end
                while (start < part.length && part[start].isWhitespace()) start++
            }
        }
        return result.ifEmpty { listOf(text.take(maxChars)) }
    }

    internal fun parseMarkedTranslation(raw: String, expected: Int): List<String> {
        if (expected <= 1) return listOf(raw.trim())
        val marker = Regex("""\[\[\[\s*(\d+)\s*\]\]\]""")
        val matches = marker.findAll(raw).toList()
        if (matches.size != expected - 1) {
            throw TranslationException("Translation service changed page markers")
        }
        val result = ArrayList<String>(expected)
        var cursor = 0
        var expectedIndex = 0
        for (match in matches) {
            if (match.groupValues[1].toIntOrNull() != expectedIndex) {
                throw TranslationException("Translation service returned page markers out of order")
            }
            result += raw.substring(cursor, match.range.first).trim()
            cursor = match.range.last + 1
            expectedIndex++
        }
        result += raw.substring(cursor).trim()
        if (result.size != expected || result.any { it.isEmpty() }) {
            throw TranslationException("Translation service returned a partial page translation")
        }
        return result
    }

    private suspend fun translateGoogle(text: String, target: String): String {
        val source = if (settings.sourceLanguage == "auto") "auto" else settings.sourceLanguage
        val url = URL(
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=" + encode(source) +
                "&tl=" + encode(target) + "&dt=t&q=" + encode(text),
        )
        val response = request(
            com.purebrowser.network.BrowserNetwork.openConnection(url),
            "GET",
            null,
            mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"),
        ) as? JSONArray
            ?: throw TranslationException("Google returned an unexpected response")
        val segments = response.optJSONArray(0)
            ?: throw TranslationException("Google returned no translation")
        val translated = buildString {
            for (index in 0 until segments.length()) {
                val segment = segments.optJSONArray(index) ?: continue
                append(segment.optString(0))
            }
        }.trim()
        if (translated.isEmpty()) throw TranslationException("Google returned no translation")
        return translated
    }

    private suspend fun translateMyMemory(text: String, target: String): String {
        val source = if (settings.sourceLanguage == "auto") detectSourceLanguage(text)
        else settings.sourceLanguage
        // A mixed-language page can contain nodes already in the target language. Returning
        // those unchanged is better than failing the whole page on one such node.
        if (source == target) return text
        val url = URL(
            "https://api.mymemory.translated.net/get?q=" + encode(text) +
                "&langpair=" + encode("$source|${myMemoryTarget(target)}"),
        )
        val json = request(com.purebrowser.network.BrowserNetwork.openConnection(url), "GET", null, emptyMap()) as? JSONObject
            ?: throw TranslationException("MyMemory returned an unexpected response")
        if (json.optBoolean("quotaFinished")) throw TranslationException("MyMemory quota exceeded")
        val status = json.optString("responseStatus")
        if (status.isNotEmpty() && status != "200") {
            throw TranslationException(json.optString("responseDetails").ifBlank { "MyMemory returned HTTP $status" })
        }
        val data = json.optJSONObject("responseData")
            ?: throw TranslationException("MyMemory returned no translation")
        val translated = data.optString("translatedText").trim()
        if (translated.isEmpty()) {
            throw TranslationException(json.optString("responseDetails").ifBlank { "MyMemory returned no translation" })
        }
        return decodeTranslationEntities(translated)
    }

    private suspend fun translateAzure(texts: List<String>, target: String): List<String> {
        val query = StringBuilder("api-version=3.0&to=").append(encode(azureTarget(target)))
        if (settings.sourceLanguage != "auto") query.append("&from=").append(encode(azureTarget(settings.sourceLanguage)))
        val body = JSONArray().apply {
            texts.forEach { put(JSONObject().put("Text", it)) }
        }.toString()
        val headers = buildMap {
            put("Ocp-Apim-Subscription-Key", settings.azureKey.trim())
            put("Content-Type", "application/json")
            if (settings.azureRegion.isNotBlank()) put("Ocp-Apim-Subscription-Region", settings.azureRegion.trim())
        }
        val url = URL("https://api.cognitive.microsofttranslator.com/translate?$query")
        val response = request(com.purebrowser.network.BrowserNetwork.openConnection(url), "POST", body, headers)
        return parseAzure(response, texts.size)
    }

    private fun parseAzure(response: Any, expected: Int): List<String> {
        val array = response as? JSONArray ?: throw TranslationException("Azure returned an unexpected response")
        if (array.length() != expected) throw TranslationException("Azure returned a partial translation")
        return (0 until expected).map { index ->
            array.getJSONObject(index).getJSONArray("translations").getJSONObject(0).getString("text")
        }
    }

    private suspend fun translateDeepL(texts: List<String>, target: String): List<String> {
        val endpoint = if (settings.deeplKey.trim().endsWith(":fx")) {
            "https://api-free.deepl.com/v2/translate"
        } else {
            "https://api.deepl.com/v2/translate"
        }
        val body = buildString {
            texts.forEach { append("text=").append(encode(it)).append('&') }
            append("target_lang=").append(encode(deepLTarget(target)))
            if (settings.sourceLanguage != "auto") append("&source_lang=").append(encode(settings.sourceLanguage.substringBefore('-').uppercase()))
        }
        val response = request(
            com.purebrowser.network.BrowserNetwork.openConnection(URL(endpoint)),
            "POST",
            body,
            mapOf(
                "Authorization" to "DeepL-Auth-Key " + settings.deeplKey.trim(),
                "Content-Type" to "application/x-www-form-urlencoded",
            ),
        )
        val translations = (response as? JSONObject)?.optJSONArray("translations")
            ?: throw TranslationException("DeepL returned no translation")
        if (translations.length() != texts.size) throw TranslationException("DeepL returned a partial translation")
        return (0 until translations.length()).map { translations.getJSONObject(it).getString("text") }
    }

    private suspend fun translateLibre(text: String, target: String, endpoint: String): String {
        val body = JSONObject().apply {
            put("q", text)
            put("source", libreLanguage(settings.sourceLanguage))
            put("target", libreLanguage(target))
            put("format", "text")
            if (settings.libreKey.isNotBlank()) put("api_key", settings.libreKey.trim())
        }.toString()
        val response = request(
            com.purebrowser.network.BrowserNetwork.openConnection(URL(endpoint.trimEnd('/') + "/translate")),
            "POST",
            body,
            mapOf("Content-Type" to "application/json"),
        )
        val translated = (response as? JSONObject)?.optString("translatedText").orEmpty()
        if (translated.isEmpty()) throw TranslationException("LibreTranslate returned no translation")
        return translated
    }

    private suspend fun request(
        connection: HttpURLConnection,
        method: String,
        body: String?,
        headers: Map<String, String>,
        redirects: Int = 0,
    ): Any {
        val job = currentCoroutineContext()[Job]
        // A blocking HttpURLConnection keeps its Job active until the request ends, so a
        // completion hook would run too late. A child started undispatched observes parent
        // cancellation immediately and closes the socket from the finally block.
        val disconnectOnCancel = job?.let { parent ->
            CoroutineScope(parent + Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { connection.disconnect() }
                }
            }
        }
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            val authenticated = headers.keys.any { it.equals("Authorization", true) || it.equals("Ocp-Apim-Subscription-Key", true) } ||
                settings.provider == TranslationProvider.LIBRETRANSLATE && settings.libreKey.isNotBlank()
            connection.instanceFollowRedirects = !authenticated
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            currentCoroutineContext().ensureActive()
            val code = connection.responseCode
            if (authenticated && code in setOf(301, 302, 303, 307, 308)) {
                val location = connection.getHeaderField("Location") ?: throw TranslationException("Redirect has no destination")
                val next = URL(connection.url, location)
                val current = connection.url
                if (redirects >= 5 || !next.protocol.equals(current.protocol, true) ||
                    !next.host.equals(current.host, true) || next.userInfo != null ||
                    (next.port.takeIf { it >= 0 } ?: next.defaultPort) != (current.port.takeIf { it >= 0 } ?: current.defaultPort)) {
                    throw TranslationException("Translation service redirected to a different origin")
                }
                connection.disconnect()
                val toGet = code == 303 || code in setOf(301, 302) && method == "POST"
                return request(com.purebrowser.network.BrowserNetwork.openConnection(next),
                    if (toGet) "GET" else method, if (toGet) null else body, headers, redirects + 1)
            }
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val buffer = CharArray(8 * 1024)
                val out = StringBuilder()
                while (out.length < MAX_RESPONSE_CHARS) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    out.append(buffer, 0, read)
                }
                out.toString()
            }.orEmpty()
            if (code !in 200..299) {
                val message = when (code) {
                    429 -> "Translation service is rate limiting requests (HTTP 429)"
                    413, 414 -> "Translation request is too long (HTTP $code)"
                    else -> errorMessage(text)
                }
                throw TranslationException(message.ifBlank { "HTTP $code" })
            }
            currentCoroutineContext().ensureActive()
            return runCatching { JSONTokener(text).nextValue() }
                .getOrElse { throw TranslationException("Invalid translation response", it) }
        } catch (error: TranslationException) {
            throw error
        } catch (error: Exception) {
            // A cancellation disconnects the socket, which surfaces here as an IOException.
            // Re-check the job so that cancellation wins over a translated network error.
            currentCoroutineContext().ensureActive()
            throw TranslationException(error.message ?: "Translation request failed", error)
        } finally {
            disconnectOnCancel?.cancel()
            connection.disconnect()
        }
    }

    internal fun errorMessage(raw: String): String = runCatching {
        val json = JSONObject(raw)
        json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: json.optString("message").takeIf { it.isNotBlank() }
            ?: json.optString("error").takeIf { it.isNotBlank() }
            ?: raw
    }.getOrDefault(raw).take(300)

    internal suspend fun translateParts(
        texts: List<String>, maxChars: Int, maxItems: Int, onProgress: (Int, Int) -> Unit,
        translate: suspend (List<String>) -> List<String>,
    ): List<String> {
        val parts = texts.map { if (it.isBlank()) emptyList() else splitForProvider(it, maxChars) }
        val batches = chunk(parts.flatten(), maxItems, maxChars)
        val translated = mutableListOf<String>()
        batches.forEachIndexed { index, batch ->
            currentCoroutineContext().ensureActive()
            val result = translate(batch)
            if (result.size != batch.size) throw TranslationException("Unexpected translation count")
            translated += result
            onProgress(index + 1, batches.size)
        }
        var offset = 0
        return parts.map { group ->
            val start = offset
            offset += group.size
            translated.subList(start, offset).joinToString(" ")
        }
    }

    private fun chunk(texts: List<String>, maxItems: Int, maxChars: Int): List<List<String>> {
        val result = ArrayList<List<String>>()
        var current = ArrayList<String>()
        var chars = 0
        for (text in texts) {
            if (current.isNotEmpty() && (current.size >= maxItems || chars + text.length > maxChars)) {
                result += current
                current = ArrayList()
                chars = 0
            }
            current += text
            chars += text.length
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun marker(index: Int): String = "\n[[[$index]]]\n"

    private fun myMemoryTarget(target: String): String = when (target) {
        "zh-CN", "zh-TW" -> target
        else -> target.substringBefore('-')
    }

    private fun azureTarget(target: String): String = when (target) {
        "zh-CN" -> "zh-Hans"
        "zh-TW" -> "zh-Hant"
        else -> target.substringBefore('-')
    }

    private fun deepLTarget(target: String): String = when (target) {
        "zh-CN" -> "ZH"
        "zh-TW" -> "ZH-HANT"
        else -> target.substringBefore('-').uppercase()
    }

    private fun libreLanguage(language: String): String = when (language) {
        "auto" -> "auto"
        "zh-CN", "zh-TW" -> "zh"
        else -> language.substringBefore('-')
    }

    private companion object {
        // MyMemory documents a 500-character request cap; Google's public web endpoint
        // accepts larger inputs but is deliberately chunked well below its practical limit.
        const val MYMEMORY_MAX_CHARS = 500
        const val MYMEMORY_CHUNK_CHARS = 460
        // Google is a web endpoint, not an API with a documented request limit. Keep the
        // encoded URL comfortably below proxy/server URI limits; long pages become several
        // requests instead of one 414.
        const val GOOGLE_MAX_TEXT_CHARS = 1_800
        const val GOOGLE_CHUNK_CHARS = 1_900
        // Leave room for the endpoint, parameters and marker overhead inside a typical 8 KB URI.
        const val GOOGLE_MAX_URL_BYTES = 6_000
        const val MARKER_OVERHEAD = 24
        const val BATCH_DELAY_MS = 150L
        const val MAX_RESPONSE_CHARS = 256 * 1024
    }
}

/** Local fallback language hint for MyMemory, which requires a concrete source pair. */
internal fun detectSourceLanguage(text: String): String {
    if (text.any { it.code in 0x3040..0x30FF }) return "ja"
    if (text.any { it.code in 0xAC00..0xD7AF }) return "ko"
    if (text.any { it.code in 0x4E00..0x9FFF }) return "zh-CN"
    if (text.any { it.code in 0x0400..0x04FF }) return "ru"
    if (text.any { it.code in 0x0600..0x06FF }) return "ar"
    if (text.any { it.code in 0x0590..0x05FF }) return "he"

    // MyMemory cannot auto-detect. A small stop-word profile keeps French, German, Spanish,
    // Portuguese and Italian pages from being sent as English; unknown Latin text still falls
    // back to English rather than guessing a language the user did not choose.
    val lower = text.lowercase()
    val words = lower.split(Regex("[^\\p{L}']+")).filter { it.isNotEmpty() }.toSet()
    // Use only words that are distinctive for one language. Shared articles ("la", "una",
    // "le") made short French/Spanish/Italian text collapse to whichever profile came first.
    val profiles = listOf(
        "fr" to setOf("les", "des", "une", "est", "pour", "avec", "dans", "qui", "pas", "aux", "cette", "été"),
        "de" to setOf("der", "die", "das", "und", "ist", "nicht", "mit", "für", "auf", "eine", "den", "dem", "sich"),
        "es" to setOf("los", "las", "es", "para", "por", "del", "como", "y", "el"),
        "pt" to setOf("os", "as", "uma", "não", "em", "do", "da", "com", "é"),
        "it" to setOf("il", "gli", "è", "per", "che", "non", "della", "si", "come"),
    )
    val scores = profiles.associate { (language, stopWords) -> language to words.count { it in stopWords } }
    val best = scores.values.maxOrNull() ?: 0
    if (best <= 0) {
        return when {
            'ß' in lower -> "de"
            'ñ' in lower || '¿' in lower || '¡' in lower -> "es"
            'ã' in lower || 'õ' in lower -> "pt"
            'œ' in lower || 'æ' in lower -> "fr"
            'ì' in lower || 'ò' in lower -> "it"
            else -> "en"
        }
    }
    return scores.maxByOrNull { it.value }!!.key
}

/** Decode entity tokens without treating the provider's plain text as HTML markup. */
private val translationEntity = Regex("&(?:#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[A-Za-z][A-Za-z0-9]{1,31});")
internal fun decodeTranslationEntities(text: String): String =
    translationEntity.replace(text) {
        val token = it.value
        if (token.startsWith("&#")) {
            val digits = token.substring(2, token.length - 1)
            val codePoint = if (digits.startsWith("x", ignoreCase = true)) digits.drop(1).toInt(16) else digits.toInt()
            if (Character.isValidCodePoint(codePoint) && codePoint !in 0xD800..0xDFFF && codePoint != 0)
                String(Character.toChars(codePoint)) else "\uFFFD"
        } else {
            // A leading sentinel keeps Html.fromHtml from discarding entity whitespace.
            Html.fromHtml("x$token", Html.FROM_HTML_MODE_LEGACY).toString().removePrefix("x")
        }
    }
