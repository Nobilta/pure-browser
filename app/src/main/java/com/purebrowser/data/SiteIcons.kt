package com.purebrowser.data

import androidx.core.graphics.scale
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import java.io.File
import com.purebrowser.core.Hex

/** One local icon per saved URL, shared by bookmarks and automatic homepage tiles. No fetching. */
object SiteIcons {
    private fun directory(context: Context) = File(context.filesDir, "site-icons")
    private fun key(url: String) = Hex.sha256(url.toByteArray(Charsets.UTF_8)) + ".png"

    @Synchronized
    fun read(context: Context, url: String): Bitmap? = runCatching {
        val file = File(directory(context), key(url))
        val stream = try {
            AtomicFile(file).openRead()
        } catch (_: java.io.FileNotFoundException) {
            val legacy = File(context.cacheDir, "bookmark-icons/${file.name}")
            if (!legacy.isFile) return null
            legacy.inputStream()
        }
        val data = stream.use {
            if (it.channel.size() > 128 * 1024) return null
            it.readBytes()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth !in 1..96 || bounds.outHeight !in 1..96) return null
        BitmapFactory.decodeByteArray(data, 0, data.size)?.also {
            if (!file.exists()) write(context, url, it)
        }
    }.getOrNull()

    @Synchronized
    fun write(context: Context, url: String, icon: Bitmap): Boolean {
        if (icon.isRecycled) return false
        return runCatching {
            val dir = directory(context).apply { mkdirs() }
            val file = File(dir, key(url))
            val ratio = minOf(1f, 96f / maxOf(icon.width, icon.height))
            val scaled = icon.scale((icon.width * ratio).toInt().coerceAtLeast(1),
                (icon.height * ratio).toInt().coerceAtLeast(1), true)
            val atomic = AtomicFile(file)
            try {
                val output = atomic.startWrite()
                try {
                    check(scaled.compress(Bitmap.CompressFormat.PNG, 100, output))
                    atomic.finishWrite(output)
                } catch (error: Exception) { atomic.failWrite(output); throw error }
            }
            finally { if (scaled !== icon) scaled.recycle() }
            File(context.cacheDir, "bookmark-icons/${key(url)}").delete()
            // Automatic icons are bounded and can be refreshed on a later visit.
            dir.listFiles()?.takeIf { it.size > 512 }
                ?.sortedByDescending { it.lastModified() }?.drop(512)?.forEach { it.delete() }
            true
        }.getOrDefault(false)
    }
}
