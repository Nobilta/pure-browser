package com.purebrowser.core

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

enum class CaptureKind { PHOTO, VIDEO }

internal fun acceptedMimeTypes(types: Array<out String>): List<String> =
    types.flatMap { it.split(',') }.mapNotNull { value ->
        val type = value.trim().lowercase()
        when {
            type.startsWith('.') -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.drop(1)) ?: return listOf("*/*")
            '/' in type -> type
            else -> null
        }
    }.distinct().take(16).ifEmpty { listOf("*/*") }

internal fun captureKind(capture: Boolean, multiple: Boolean, accepts: List<String>): CaptureKind? {
    if (!capture || multiple) return null
    val values = accepts.map { it.lowercase(java.util.Locale.ROOT) }
    return when {
        values.isNotEmpty() && values.all { it.startsWith("image/") } -> CaptureKind.PHOTO
        values.isNotEmpty() && values.all { it.startsWith("video/") } -> CaptureKind.VIDEO
        else -> null
    }
}

/** Owns exactly one platform chooser and the document to which its result belongs. */
class WebFileChooser(private val activity: ComponentActivity, private val document: () -> Any?,
    private val privateRequest: () -> Boolean, private val onFailure: () -> Unit) {
    private data class Request(val callback: ValueCallback<Array<Uri>?>, val document: Any?,
        val kind: CaptureKind?, var delivered: Boolean = false, var cancelled: Boolean = false,
        var file: File? = null, var uri: Uri? = null)
    private var pending: Request? = null
    private val granted = ArrayList<Pair<Uri, File>>()
    private val single = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        finish(uri?.let { arrayOf(it) })
    }
    private val multiple = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        finish(uris.take(64).toTypedArray().takeIf { it.isNotEmpty() })
    }
    private val capture = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = pending
        val success = result.resultCode == Activity.RESULT_OK && request?.file?.length()?.let { it > 0 } == true
        finish(if (success) request?.uri?.let { arrayOf(it) } else null)
    }
    private val cameraPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val request = pending ?: return@registerForActivityResult
        if (allowed && isCurrent(request)) launchCapture(request) else finish(null)
    }

    fun show(callback: ValueCallback<Array<Uri>?>, params: WebChromeClient.FileChooserParams): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        // A second launch while Android still owns a chooser would make the first
        // result indistinguishable from the second. Complete the new request as cancelled.
        if (pending != null) { callback.onReceiveValue(null); return true }
        if (granted.size >= 16) { callback.onReceiveValue(null); onFailure(); return true }
        val accepts = acceptedMimeTypes(params.acceptTypes)
        val many = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val request = Request(callback, document(), captureKind(params.isCaptureEnabled, many, accepts))
        pending = request
        try {
            if (request.kind != null) {
                if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                    launchCapture(request)
                else cameraPermission.launch(Manifest.permission.CAMERA)
            } else if (many) multiple.launch(accepts.toTypedArray()) else single.launch(accepts.toTypedArray())
        } catch (_: Exception) { finish(null); onFailure() }
        return true
    }

    private fun isCurrent(request: Request) = !request.delivered && request.document == document() &&
        !activity.isFinishing && !activity.isDestroyed

    private fun launchCapture(request: Request) {
        if (!isCurrent(request)) { finish(null); return }
        try {
            val photo = request.kind == CaptureKind.PHOTO
            // A private capture is owned by the session, so leaving the session can remove it;
            // an ordinary capture stays with the cache the chooser has always used.
            val directory = if (privateRequest()) WebCaptureCache.privateDirectory(activity)
            else WebCaptureCache.directory(activity)
            val file = File(directory, UUID.randomUUID().toString() + if (photo) ".jpg" else ".mp4")
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".captures", file)
            request.file = file; request.uri = uri
            val intent = Intent(if (photo) MediaStore.ACTION_IMAGE_CAPTURE else MediaStore.ACTION_VIDEO_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri("capture", uri)
            if (!photo) intent.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1)
            capture.launch(intent)
        } catch (_: Exception) { finish(null); onFailure() }
    }

    private fun finish(values: Array<Uri>?) {
        val request = pending ?: return
        pending = null
        val result = if (request.cancelled) null else
            values?.filter { it.scheme == "content" }?.toTypedArray()?.takeIf { it.isNotEmpty() && isCurrent(request) }
        if (!request.delivered) {
            request.delivered = true
            request.callback.onReceiveValue(result)
        }
        val file = request.file
        val uri = request.uri
        if (file != null && uri != null) {
            // Camera needs write access only until it returns. WebView reads via our own
            // provider after the callback, so keep the file until this document leaves.
            activity.revokeUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            if (result == null) {
                activity.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                file.delete()
            } else granted.add(uri to file)
        }
    }

    fun cancelDocument() {
        val request = pending
        // Keep the pending tombstone until the platform chooser returns. A new request while the
        // old ActivityResult is still in flight would receive that old result: the callback carries
        // no request identity, so the safest answer is to reject the new request and complete the
        // old one as cancelled. `finish` removes the tombstone and cleans its capture file.
        request?.let { cancelled ->
            cancelled.cancelled = true
            if (!cancelled.delivered) {
                cancelled.delivered = true
                cancelled.callback.onReceiveValue(null)
            }
        }
        granted.forEach { (uri, file) ->
            activity.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            file.delete()
        }
        granted.clear()
    }

    fun close() {
        cancelDocument()
        // The Activity is going away, so no platform result can be matched to this request any
        // more; release its capture file now rather than waiting for the next process start.
        pending?.let { request ->
            request.uri?.let {
                activity.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            request.file?.delete()
        }
        pending = null
    }
}
