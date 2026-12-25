package com.purebrowser.userscript

import android.util.Base64
import com.purebrowser.core.RedirectPolicy
import com.purebrowser.core.TextDownloader
import com.purebrowser.core.readCancellable
import com.purebrowser.network.BrowserNetwork
import okhttp3.Request
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import kotlin.coroutines.coroutineContext

/** Install-time, cookie-free resources; page code receives immutable bytes, never a fetch capability. */
data class ScriptResource(val mime: String, val base64: String) {
    fun bytes(): ByteArray = Base64.decode(base64, Base64.NO_WRAP)
    fun json(): JSONObject = JSONObject().put("mime", mime).put("base64", base64)
    fun runtimeJson(): JSONObject = JSONObject().put("text", bytes().toString(Charsets.UTF_8))
        .put("url", "data:$mime;base64,$base64")
    companion object {
        const val MAX_BYTES = 256 * 1024
        fun decode(value: JSONObject): ScriptResource {
            val mime = value.getString("mime")
            require(mime.length <= 96 && Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+").matches(mime))
            val encoded = value.getString("base64"); require(encoded.length <= (MAX_BYTES + 2) / 3 * 4)
            return ScriptResource(mime, encoded).also { require(it.bytes().size <= MAX_BYTES) }
        }
        suspend fun fetch(raw: String): ScriptResource {
            require(TextDownloader.isHttpUrl(raw))
            var url = URL(raw)
            repeat(6) { hop ->
                coroutineContext.ensureActive()
                val request = Request.Builder().url(url)
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", "PureBrowser").build()
                val resource = BrowserNetwork.newCall(request, 15, 20).readCancellable { response ->
                    when (val code = response.code) {
                        301, 302, 303, 307, 308 -> {
                            if (hop == RedirectPolicy.MAX_HOPS) throw IOException("Too many redirects")
                            val location = response.header("Location") ?: throw IOException("Missing redirect")
                            url = RedirectPolicy.next(url, location) { TextDownloader.isHttpUrl(it) }
                                ?: throw IOException("Unsafe redirect")
                            null
                        }
                        200 -> {
                            require(response.body.contentLength() <= MAX_BYTES)
                            val buffer = ByteArray(8192); val output = ByteArrayOutputStream()
                            response.body.byteStream().use { input ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val size = input.read(buffer); if (size < 0) break
                                    require(output.size() + size <= MAX_BYTES); output.write(buffer, 0, size)
                                }
                            }
                            val mime = response.header("Content-Type").orEmpty().substringBefore(';').trim()
                                .takeIf { Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+").matches(it) && it.length <= 96 }
                                ?: "application/octet-stream"
                            ScriptResource(mime, Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
                        }
                        else -> throw IOException("HTTP $code")
                    }
                }
                if (resource != null) return resource
            }
            // The loop above always returns or throws; Kotlin needs a terminal statement anyway.
            throw IOException("Too many redirects")
        }
        fun readMap(value: JSONObject): Map<String, ScriptResource> {
            require(value.length() <= UserScriptMetadata.MAX_RESOURCES)
            return value.keys().asSequence().associateWith { name ->
                require(Regex("[A-Za-z_][A-Za-z0-9_.-]{0,63}").matches(name)); decode(value.getJSONObject(name))
            }
        }
    }
}
