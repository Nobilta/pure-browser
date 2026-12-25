package com.purebrowser.dlna

import com.purebrowser.core.readCancellable
import kotlinx.coroutines.CancellationException

import com.purebrowser.R
import android.content.res.Resources
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.net.URI
import java.net.URL

/** A renderer that is ready to be sent media. */
data class DlnaDevice(
    val usn: String,
    val friendlyName: String,
    val manufacturer: String?,
    val controlUrl: String,
    /** Absent on renderers that do not implement RenderingControl; volume then stays fixed. */
    val renderingControlUrl: String?,
    val avTransportServiceType: String = "urn:schemas-upnp-org:service:AVTransport:1",
    val renderingServiceType: String = "urn:schemas-upnp-org:service:RenderingControl:1",
) {
    fun displayName(resources: Resources): String = friendlyName.ifBlank {
        manufacturer?.takeIf { it.isNotBlank() } ?: resources.getString(R.string.ui_unnamed_device)
    }
}

/**
 * Fetches a device description document and extracts the AVTransport control URL.
 *
 * XmlPullParser rather than DOM: these documents come off the local network from
 * devices of wildly varying quality, and a pull parser cannot be talked into resolving
 * an external entity.
 */
object DeviceDescription {

    private const val TAG = "DeviceDescription"
    private const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
    private const val CONNECT_TIMEOUT_MILLIS = 4_000
    private const val READ_TIMEOUT_MILLIS = 4_000
    private const val MAX_DOCUMENT_BYTES = 256 * 1024

    suspend fun fetch(reply: SsdpDiscovery.Reply): DlnaDevice? = withContext(Dispatchers.IO) {
        val description = try {
            get(reply.location)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "description fetch failed for ${reply.location}: ${error.message}")
            return@withContext null
        }

        runCatching { parse(description.body, reply.copy(location = description.location)) }
            .onFailure { Log.w(TAG, "description parse failed: ${it.message}") }
            .getOrNull()
    }

    private data class Description(val body: String, val location: String)

    private suspend fun get(location: String): Description {
        var url = URL(location)
        repeat(com.purebrowser.core.RedirectPolicy.MAX_HOPS + 1) { hop ->
            require(url.toString().length <= MAX_URL_LENGTH)
            val request = okhttp3.Request.Builder().url(url).header("Accept", "text/xml, application/xml").build()
            val description = RendererHttp.newCall(request, CONNECT_TIMEOUT_MILLIS / 1000L, READ_TIMEOUT_MILLIS / 1000L)
                .readCancellable { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    check(hop < com.purebrowser.core.RedirectPolicy.MAX_HOPS) { "Too many renderer redirects" }
                    url = com.purebrowser.core.RedirectPolicy.next(url, response.header("Location")) {
                        it.startsWith("http://") || it.startsWith("https://")
                    } ?: error("Invalid renderer redirect")
                    return@readCancellable null
                }
                check(response.isSuccessful) { "HTTP ${response.code}" }
                val body = response.body.byteStream().use { stream ->
                    val buffer = ByteArray(16 * 1024)
                    val output = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        total += read
                        check(total <= MAX_DOCUMENT_BYTES) { "device description is too large" }
                        output.write(buffer, 0, read)
                    }
                    output.toString(Charsets.UTF_8.name())
                }
                Description(body, url.toString())
            }
            if (description != null) return description
        }
        error("Too many renderer redirects")
    }

    internal fun parse(xml: String, reply: SsdpDiscovery.Reply): DlnaDevice? {
        if ("<!DOCTYPE" in xml) return null
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(xml.reader())
        }

        var friendlyName = ""
        var urlBase: String? = null
        var manufacturer: String? = null
        var avTransportPath: String? = null
        var renderingControlPath: String? = null
        var avTransportType = AV_TRANSPORT
        var renderingType = RENDERING_CONTROL

        // Service blocks are flat siblings, so the parse tracks which service it is inside
        // rather than building a tree.
        var serviceType: String? = null
        var serviceControlUrl: String? = null
        var inService = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name.substringAfter(':').lowercase()) {
                    "urlbase" -> if (parser.depth == 2) {
                        urlBase = parser.nextText().trim().takeIf { it.isNotEmpty() }
                    }
                    "service" -> {
                        inService = true
                        serviceType = null
                        serviceControlUrl = null
                    }
                    "friendlyname" -> if (!inService && parser.depth == 3) {
                        friendlyName = parser.nextText().trim().take(MAX_TEXT_LENGTH)
                    }
                    "manufacturer" -> if (!inService && parser.depth == 3) {
                        manufacturer = parser.nextText().trim().take(MAX_TEXT_LENGTH)
                    }
                    "servicetype" -> if (inService) {
                        serviceType = parser.nextText().trim().take(MAX_TEXT_LENGTH)
                    }
                    "controlurl" -> if (inService) {
                        serviceControlUrl = parser.nextText().trim().take(MAX_URL_LENGTH)
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name.substringAfter(':').equals("service", true)) {
                    val url = serviceControlUrl
                    when {
                        url.isNullOrBlank() -> Unit
                        serviceType?.matches(Regex("urn:schemas-upnp-org:service:AVTransport:[1-9][0-9]*", RegexOption.IGNORE_CASE)) == true -> {
                            avTransportPath = url
                            avTransportType = serviceType!!
                        }
                        serviceType?.matches(Regex("urn:schemas-upnp-org:service:RenderingControl:[1-9][0-9]*", RegexOption.IGNORE_CASE)) == true -> {
                            renderingControlPath = url
                            renderingType = serviceType!!
                        }
                    }
                    inService = false
                }
            }
            event = parser.next()
        }

        val control = avTransportPath ?: return null
        val base = urlBase?.let { absolute(reply.location, it) } ?: reply.location
        return DlnaDevice(
            usn = reply.usn,
            friendlyName = friendlyName,
            manufacturer = manufacturer,
            controlUrl = absolute(base, control) ?: return null,
            renderingControlUrl = renderingControlPath?.let { absolute(base, it) },
            avTransportServiceType = avTransportType,
            renderingServiceType = renderingType,
        )
    }

    /** Control URLs are usually relative to the description's location, but not always. */
    internal fun absolute(location: String, path: String): String? = runCatching {
        val resolved = URI(location).resolve(path)
        val scheme = resolved.scheme?.lowercase()
        require((scheme == "http" || scheme == "https") && !resolved.host.isNullOrBlank())
        resolved.toString().takeIf { it.length <= MAX_URL_LENGTH }
    }.getOrNull()

    private const val MAX_URL_LENGTH = 8_192
    private const val MAX_TEXT_LENGTH = 512
}
