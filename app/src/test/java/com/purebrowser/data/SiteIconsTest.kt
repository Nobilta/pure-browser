package com.purebrowser.data

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SiteIconsTest {
    @Test fun iconReadRecoversInterruptedAtomicWrite() {
        val context = RuntimeEnvironment.getApplication()
        val url = "https://restore.test/"
        val icon = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        assertTrue(SiteIcons.write(context, url, icon))
        icon.recycle()
        val file = java.io.File(context.filesDir, "site-icons").listFiles()!!.single()
        assertTrue(file.renameTo(java.io.File(file.path + ".bak")))
        // Simulate cold restart so read() recovers the .bak file from disk instead of RAM cache.
        SiteIcons.clearCache()
        assertEquals(32, SiteIcons.read(context, url)!!.width)
        assertTrue(file.exists())
    }

    @Test fun cacheRetainsItsCapacityAndEvictsOnlyTheOldestFile() {
        val context = RuntimeEnvironment.getApplication()
        val dir = java.io.File(context.filesDir, "site-icons").apply { mkdirs() }
        repeat(511) { index ->
            java.io.File(dir, "old-$index.png").apply { writeBytes(byteArrayOf(1)); setLastModified(1_000L + index) }
        }
        val icon = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            SiteIcons.write(context, "https://site.test/first", icon)
            assertEquals(512, dir.listFiles()!!.size)
            assertTrue(java.io.File(dir, "old-0.png").exists())
            SiteIcons.write(context, "https://site.test/second", icon)
            assertEquals(512, dir.listFiles()!!.size)
            assertFalse(java.io.File(dir, "old-0.png").exists())
            SiteIcons.write(context, "https://site.test/first", icon)
            assertEquals(512, dir.listFiles()!!.size)
            assertTrue(java.io.File(dir, "old-1.png").exists())
        } finally { icon.recycle() }
    }

    @Test fun cacheKeepsExactPageIdentityAndScalesIconsWithoutRecyclingTheSource() {
        val context = RuntimeEnvironment.getApplication()
        val icon = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        try {
            SiteIcons.write(context, "https://site.test/a", icon)
            assertFalse(icon.isRecycled)
            val stored = SiteIcons.read(context, "https://site.test/a")!!
            assertEquals(96, stored.width)
            assertEquals(96, stored.height)
            assertNull(SiteIcons.read(context, "https://site.test/b"))
            assertNull(SiteIcons.read(context, "http://site.test/a"))
        } finally { icon.recycle() }
    }
}
