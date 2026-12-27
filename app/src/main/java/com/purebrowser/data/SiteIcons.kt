package com.purebrowser.data

import androidx.core.graphics.scale
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.LruCache
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import com.purebrowser.core.Hex
import com.purebrowser.core.writeChecked

/** One local icon per saved URL, shared by bookmarks and automatic homepage tiles. No fetching. */
object SiteIcons {
    private const val MAX_CACHE_BYTES = 2 * 1024 * 1024
    private val lock = ReentrantReadWriteLock()
    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    private fun directory(context: Context) = File(context.filesDir, "site-icons")
    private fun key(url: String) = Hex.sha256(url.toByteArray(Charsets.UTF_8)) + ".png"
    private fun cacheKey(context: Context, fileKey: String) = "${context.filesDir.path}/$fileKey"

    internal fun clearCache() {
        cache.evictAll()
    }

    fun read(context: Context, url: String): Bitmap? {
        val fileKey = key(url)
        val cKey = cacheKey(context, fileKey)
        cache.get(cKey)?.takeUnless { it.isRecycled }?.let { return it }

        var needsLegacyMigration = false
        val decoded = lock.read {
            cache.get(cKey)?.takeUnless { it.isRecycled }?.let { return it }
            runCatching {
                val file = File(directory(context), fileKey)
                val stream = try {
                    AtomicFile(file).openRead()
                } catch (_: java.io.FileNotFoundException) {
                    val legacy = File(context.cacheDir, "bookmark-icons/${file.name}")
                    if (!legacy.isFile) return@runCatching null
                    needsLegacyMigration = true
                    legacy.inputStream()
                }
                val data = stream.use {
                    if (it.channel.size() > 128 * 1024) return@runCatching null
                    it.readBytes()
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                if (bounds.outWidth !in 1..96 || bounds.outHeight !in 1..96) return@runCatching null
                BitmapFactory.decodeByteArray(data, 0, data.size)?.also { bmp ->
                    if (!needsLegacyMigration) cache.put(cKey, bmp)
                }
            }.getOrNull()
        } ?: return null

        if (needsLegacyMigration) {
            return migrateLegacy(context, fileKey, cKey, decoded)
        }
        return decoded
    }

    private fun migrateLegacy(context: Context, fileKey: String, cKey: String, legacyBitmap: Bitmap): Bitmap {
        lock.write {
            val dir = directory(context).apply { mkdirs() }
            val file = File(dir, fileKey)
            if (file.exists()) {
                // Another writer persisted a newer icon while we upgraded the lock.
                cache.get(cKey)?.takeUnless { it.isRecycled }?.let { return it }
                return legacyBitmap
            }
            runCatching {
                AtomicFile(file).writeChecked { output ->
                    check(legacyBitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                File(context.cacheDir, "bookmark-icons/${file.name}").delete()
                dir.listFiles()?.takeIf { it.size > 512 }
                    ?.sortedByDescending { it.lastModified() }?.drop(512)?.forEach { it.delete() }
            }
            cache.put(cKey, legacyBitmap)
            return legacyBitmap
        }
    }

    fun write(context: Context, url: String, icon: Bitmap): Boolean {
        if (icon.isRecycled) return false
        val fileKey = key(url)
        val cKey = cacheKey(context, fileKey)
        return runCatching {
            val ratio = minOf(1f, 96f / maxOf(icon.width, icon.height))
            val scaled = icon.scale(
                (icon.width * ratio).toInt().coerceAtLeast(1),
                (icon.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
            val cached = if (scaled !== icon) scaled else {
                scaled.copy(scaled.config ?: Bitmap.Config.ARGB_8888, false)
            }
            lock.write {
                val dir = directory(context).apply { mkdirs() }
                val file = File(dir, fileKey)
                AtomicFile(file).writeChecked { output ->
                    check(scaled.compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                File(context.cacheDir, "bookmark-icons/${file.name}").delete()
                // Automatic icons are bounded and can be refreshed on a later visit.
                dir.listFiles()?.takeIf { it.size > 512 }
                    ?.sortedByDescending { it.lastModified() }?.drop(512)?.forEach { it.delete() }
                if (cached != null && !cached.isRecycled) {
                    cache.put(cKey, cached)
                } else {
                    cache.remove(cKey)
                }
            }
            true
        }.getOrDefault(false)
    }
}
