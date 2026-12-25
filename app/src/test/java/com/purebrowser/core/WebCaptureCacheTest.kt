package com.purebrowser.core

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebCaptureCacheTest {
    @Test fun delayedRetirementCleanupPreservesCapturesCreatedByTheNewProcess() {
        val context = RuntimeEnvironment.getApplication()
        val previous = listOf(WebCaptureCache.directory(context), WebCaptureCache.privateDirectory(context),
            WebCaptureCache.shareDirectory(context)).map { File(it, "capture.bin").apply { writeText("old") } }
        val unrelated = File(context.cacheDir, "other-cache").apply { mkdirs() }
        val other = File(unrelated, "keep.bin").apply { writeText("unrelated") }
        try {
            WebCaptureCache.retirePrevious(context)
            assertTrue(previous.none(File::exists))
            val retired = context.cacheDir.listFiles()!!.single { it.name.startsWith("web-capture-retired-") }
            assertEquals(3, retired.walkTopDown().count { it.isFile })
            val current = listOf(WebCaptureCache.directory(context), WebCaptureCache.privateDirectory(context),
                WebCaptureCache.shareDirectory(context)).map { File(it, "capture.bin").apply { writeText("new") } }

            WebCaptureCache.clearRetired(context)
            assertFalse(retired.exists())
            current.forEach { assertEquals("new", it.readText()) }
            assertEquals("unrelated", other.readText())
            WebCaptureCache.clearRetired(context)
            current.forEach { assertEquals("new", it.readText()) }

            WebCaptureCache.clearPrivate(context)
            assertFalse(current[1].exists())
            assertEquals("new", current[0].readText())
            assertEquals("new", current[2].readText())
        } finally {
            WebCaptureCache.directory(context).deleteRecursively()
            WebCaptureCache.clearRetired(context)
            unrelated.deleteRecursively()
        }
    }
}
