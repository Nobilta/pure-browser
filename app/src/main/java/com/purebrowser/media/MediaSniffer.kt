package com.purebrowser.media

import com.purebrowser.R
import android.content.res.Resources
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import androidx.core.net.toUri
import java.util.Locale

/**
 * Recognises playable media from the requests a page makes.
 *
 * A page's <video> tag rarely holds a usable URL: the stream is assembled by a player
 * script, so the only reliable signal is the network traffic itself. Every subresource
 * request passes through [inspect]; anything that looks like media becomes a cast
 * candidate.
 *
 * Classification is by URL shape and, when present, the Accept header. The response
 * Content-Type would be more authoritative but is not available at this point in the
 * WebView API — shouldInterceptRequest is called before the response exists.
 */
object MediaSniffer {
    private const val HLS_MIME = "application/vnd.apple.mpegurl"
    private const val DASH_MIME = "application/dash+xml"

    /** Ranked so a manifest always outranks the segments it points at. */
    enum class Kind(val rank: Int) {
        HLS(3),
        DASH(3),
        PROGRESSIVE(2),
        AUDIO(1),
    }

    data class Candidate(
        val url: String,
        val kind: Kind,
        val label: String,
        /** Page the request originated from, for the Referer a DLNA renderer may need. */
        val pageUrl: String?,
        /** null: DOM-only hint; empty: native request exposed no Referer. */
        val requestReferer: String? = null,
    ) {
        val downloadMimeType: String?
            get() = when (kind) {
                Kind.HLS -> HLS_MIME
                Kind.DASH -> DASH_MIME
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(url))
            }

        fun displayLabel(resources: Resources): String {
            val prefix = when (kind) {
                Kind.PROGRESSIVE -> "Video"
                Kind.AUDIO -> "Audio"
                else -> return label
            }
            if (!label.startsWith("$prefix · ")) return label
            val localized = resources.getString(if (kind == Kind.AUDIO) R.string.ui_audio else R.string.ui_video)
            return "$localized · ${label.substringAfter(" · ")}"
        }

    }

    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "m4v", "webm", "mkv", "mov", "avi", "flv", "3gp", "mpg", "mpeg", "wmv",
    )
    private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")

    /**
     * Segment files are individually useless — casting one plays a few seconds. They are
     * recognised only to be discarded, and to infer the manifest when it was missed.
     */
    private val SEGMENT_EXTENSIONS = setOf("ts", "m4s")

    private val BLOCKED_HOST_HINTS = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "adservice", "/ads/", "/ad/",
    )

    fun inspect(request: WebResourceRequest, pageUrl: String?): Candidate? {
        // Only GET can be replayed by a renderer; a POSTed media URL is not castable.
        if (!request.method.equals("GET", ignoreCase = true)) return null
        return inspect(request.url.toString(), pageUrl, request.requestHeaders)?.copy(
            requestReferer = request.requestHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty(),
        )
    }

    fun inspect(
        url: String,
        pageUrl: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Candidate? {
        val cleanUrl = url.trim()
        if (cleanUrl.length !in 1..MAX_URL_LENGTH ||
            cleanUrl.any { it.isWhitespace() || it.isISOControl() } ||
            (!cleanUrl.startsWith("http://", ignoreCase = true) &&
                !cleanUrl.startsWith("https://", ignoreCase = true))
        ) return null
        if (BLOCKED_HOST_HINTS.any { cleanUrl.contains(it, ignoreCase = true) }) return null

        // Reject non-media requests before allocating a Uri and walking its path. Most requests
        // on a page are scripts, styles and images; only a media-looking suffix or an Accept
        // header can produce a candidate.
        val path = cleanUrl.substringBefore('?').substringBefore('#')
            .substringAfter("://").substringAfter('/', "").lowercase(Locale.ROOT)
        val extension = path.substringAfterLast('.', "").takeIf { it.length in 1..5 }
        val kind = when {
            path.endsWith(".m3u8") -> Kind.HLS
            path.endsWith(".mpd") -> Kind.DASH
            extension in SEGMENT_EXTENSIONS && extension != null -> return null
            extension in VIDEO_EXTENSIONS -> Kind.PROGRESSIVE
            extension in AUDIO_EXTENSIONS -> Kind.AUDIO
            else -> fromHeaders(headers) ?: return null
        }

        val uri = cleanUrl.toUri()
        return Candidate(
            url = cleanUrl,
            kind = kind,
            label = labelFor(uri, kind),
            pageUrl = pageUrl?.trim()?.take(MAX_URL_LENGTH),
        )
    }

    /**
     * Extensionless media URLs are common on CDNs that route by query parameter. The
     * Accept header a media element sends is the remaining hint.
     */
    private fun fromHeaders(headers: Map<String, String>): Kind? {
        val accept = headers.entries
            .firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase(Locale.ROOT)
            ?: return null
        return when {
            accept.contains(HLS_MIME) -> Kind.HLS
            accept.contains(DASH_MIME) -> Kind.DASH
            accept.startsWith("video/") -> Kind.PROGRESSIVE
            accept.startsWith("audio/") -> Kind.AUDIO
            else -> null
        }
    }

    private fun labelFor(uri: Uri, kind: Kind): String {
        val name = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() && it != "/" }
            ?: uri.host
            ?: "media"
        val suffix = when (kind) {
            Kind.HLS -> "HLS"
            Kind.DASH -> "DASH"
            Kind.PROGRESSIVE -> "Video"
            Kind.AUDIO -> "Audio"
        }
        return "$suffix · ${name.take(MAX_LABEL_LENGTH)}"
    }

    private const val MAX_URL_LENGTH = 8_192
    private const val MAX_LABEL_LENGTH = 160
}
