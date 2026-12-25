package com.purebrowser.core

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageContextTargetTest {
    @Test
    fun linkedImageKeepsTwoDistinctTargets() {
        val target = PageContextTarget.create("https://example.com/page", "https://cdn.example.com/image.png", "Picture")!!
        assertEquals("https://example.com/page", target.linkUrl)
        assertEquals("https://cdn.example.com/image.png", target.imageUrl)
        assertEquals("Picture", target.title)
    }

    @Test
    fun aLinkedImageBlocksTheImageNotThePageItSitsOn() {
        // The blocking rows act on one address. An image inside a link must offer the image's: on a
        // site's own gallery the href is the site being browsed, and "block everything from this
        // site" would then take the page with it.
        val linked = PageContextTarget.create("https://example.com/gallery", "https://cdn.example.com/image.png")!!
        assertEquals("https://cdn.example.com/image.png", linked.blockAddress)
        // With no image there is nothing else it could be.
        val link = PageContextTarget.create("https://example.com/gallery", null)!!
        assertEquals("https://example.com/gallery", link.blockAddress)
    }

    @Test
    fun rejectsScriptLocalAndMalformedTargets() {
        listOf("javascript:alert(1)", "file:///data/secret", "data:text/html,test", "https://", "https://ex\nample.com").forEach {
            assertNull(PageContextTarget.create(it, it))
        }
        val target = PageContextTarget.create("javascript:alert(1)", "https://example.com/image.png")!!
        assertNull(target.linkUrl)
        assertNotNull(target.imageUrl)
    }

    @Test
    fun boundsUntrustedPageMetadata() {
        assertNull(PageContextTarget.create("https://example.com/" + "x".repeat(8192), null))
        val target = PageContextTarget.create(" https://example.com/ ", null, "\n" + "x".repeat(1024))!!
        assertEquals("https://example.com/", target.linkUrl)
        assertEquals(512, target.title.length)
        assertFalse(target.title.contains('\n'))
    }
}
