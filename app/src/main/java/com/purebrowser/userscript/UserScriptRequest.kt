package com.purebrowser.userscript

import android.util.Base64
import com.purebrowser.core.readCancellable
import com.purebrowser.network.BrowserNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** Script HTTP requests share browser routing, but credentials belong to the originating profile. */
internal object UserScriptRequest {
    const val MAX_BODY = 8 * 1024 * 1024

    fun allows(connects: List<String>, page: String, target: String): Boolean {
        val host = target.toHttpUrl().host.trimEnd('.')
        val self = page.toHttpUrl().host.trimEnd('.')
        return host == self || connects.any { rule ->
            if (rule == "*") return@any true
            val domain = connectHost(rule)?.trimEnd('.') ?: return@any false
            domain != "self" && (host == domain || host.endsWith(".$domain"))
        }
    }

    // Use the request client's IDN mapping for domain declarations, without parsing a URL.
    private fun connectHost(rule: String): String? {
        if (rule.all { it.code < 128 }) return rule.lowercase()
        if ('%' in rule) return null
        return try {
            HttpUrl.Builder().scheme("https").host(rule).build().host
        } catch (_: IllegalArgumentException) { null }
    }

    suspend fun execute(
        details: JSONObject,
        authorize: suspend (String) -> Boolean,
        cookie: suspend (String) -> String?,
        saveCookies: suspend (String, List<String>) -> Unit,
        emit: suspend (JSONObject) -> Unit,
    ) = withContext(Dispatchers.IO) {
        var url = details.getString("url").toHttpUrl()
        require(url.username.isEmpty() && url.password.isEmpty()) { "Use user/password for HTTP authentication" }
        var method = details.optString("method", "GET").uppercase(java.util.Locale.ROOT)
        val headers = details.optJSONObject("headers") ?: JSONObject()
        var body = if (details.has("body")) Base64.decode(details.getString("body"), Base64.NO_WRAP) else null
        require(body == null || body.size <= MAX_BODY) { "Request exceeds 8 MiB" }
        val anonymous = details.optBoolean("anonymous")
        val redirect = if (details.isNull("redirect")) "follow" else details.getString("redirect")
        require(redirect in setOf("follow", "error", "manual")) { "Unsupported redirect mode" }
        val initial = url
        repeat(11) { hop ->
            coroutineContext.ensureActive()
            if (!authorize(url.toString())) throw IOException("Connection was not allowed")
            val request = Request.Builder().url(url)
            for (name in headers.keys()) {
                // The HTTP client owns framing; credentials supplied by the script never follow
                // a redirect to a different origin. Profile cookies are selected anew on each hop.
                if (name.equals("Host", true) || name.equals("Content-Length", true) || name.equals("Connection", true)) continue
                if ((name.equals("Authorization", true) || name.equals("Cookie", true)) && !sameOrigin(initial, url)) continue
                if (anonymous && name.equals("Cookie", true)) continue
                request.header(name, headers.getString(name))
            }
            if (request.build().header("User-Agent") == null) request.header("User-Agent", details.getString("userAgent"))
            if (!anonymous && request.build().header("Cookie") == null) {
                val cookies = cookie(url.toString())
                val extra = details.optString("cookie").takeIf { sameOrigin(initial, url) }
                mergeCookies(cookies, extra).takeIf { it.isNotEmpty() }?.let { request.header("Cookie", it) }
            }
            if (!details.isNull("user") && sameOrigin(initial, url)) {
                request.header("Authorization", okhttp3.Credentials.basic(details.getString("user"), if (details.isNull("password")) "" else details.getString("password")))
            }
            if (details.optBoolean("nocache")) request.header("Cache-Control", "no-cache")
            if (details.optBoolean("revalidate")) request.header("Cache-Control", "max-age=0")
            val content = if (method in setOf("GET", "HEAD")) null
                else body?.toRequestBody() ?: if (method in setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")) ByteArray(0).toRequestBody() else null
            request.method(method, content)
            val complete = BrowserNetwork.newCall(request.build(), 15, READ_TIMEOUT_SECONDS).readCancellable { response ->
                if (!anonymous) saveCookies(url.toString(), response.headers.values("Set-Cookie"))
                val location = response.header("Location")
                if (response.code in setOf(301, 302, 303, 307, 308) && location != null && redirect != "manual") {
                    if (redirect == "error") throw IOException("Redirect rejected")
                    if (hop == 10) throw IOException("Too many redirects")
                    val next = url.resolve(location) ?: throw IOException("Invalid redirect")
                    if (next.username.isNotEmpty() || next.password.isNotEmpty()) throw IOException("Redirect contains credentials")
                    if (response.code == 303 && method != "HEAD" || response.code in setOf(301, 302) && method == "POST") {
                        method = "GET"; body = null
                    }
                    url = next
                    false
                } else {
                    val length = response.body.contentLength()
                    if (length > MAX_BODY) throw IOException("Response exceeds 8 MiB")
                    val info = JSONObject().put("type", "headers").put("status", response.code)
                        .put("statusText", response.message).put("finalUrl", url.toString())
                        .put("responseHeaders", response.headers.toString()).put("total", length.coerceAtLeast(0))
                        .put("lengthComputable", length >= 0)
                        .put("mime", (if (details.isNull("overrideMimeType")) "" else details.getString("overrideMimeType"))
                            .ifEmpty { response.header("Content-Type").orEmpty() })
                    emit(info)
                    var loaded = 0
                    val buffer = ByteArray(32 * 1024)
                    response.body.byteStream().use { input ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            loaded += count
                            if (loaded > MAX_BODY) throw IOException("Response exceeds 8 MiB")
                            emit(JSONObject().put("type", "progress").put("loaded", loaded)
                                .put("chunk", Base64.encodeToString(buffer, 0, count, Base64.NO_WRAP)))
                        }
                    }
                    emit(JSONObject().put("type", "load").put("loaded", loaded))
                    true
                }
            }
            if (complete) return@withContext
        }
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl) = a.scheme == b.scheme && a.host == b.host && a.port == b.port

    /** Explicit cookie values replace the same names from this profile for this request only. */
    internal fun mergeCookies(profile: String?, extra: String?): String {
        if (extra.isNullOrBlank()) return profile.orEmpty()
        fun pairs(header: String?) = header.orEmpty().split(';').map(String::trim).filter { it.indexOf('=') > 0 }
        val overrides = pairs(extra).associateBy { it.substringBefore('=') }
        val pending = overrides.toMutableMap()
        val cookies = pairs(profile).mapNotNull { pair ->
            val name = pair.substringBefore('=')
            if (name in overrides) pending.remove(name) else pair
        }
        return (cookies + pending.values).joinToString("; ")
    }
}

private const val READ_TIMEOUT_SECONDS = 60L
