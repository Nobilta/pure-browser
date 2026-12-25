package com.purebrowser.tabs

import org.junit.Assert.*
import org.junit.Test

class TabPreviewTest {
    @Test fun onlyFourColumnSheetsUseTheWiderPreviewCap() {
        assertEquals(640, tabSheetMaxWidthDp(839, 1f))
        assertEquals(3, tabGridColumns(839, 608f, 1f))
        assertEquals(840, tabSheetMaxWidthDp(840, 1.5f))
        assertEquals(4, tabGridColumns(840, 808f, 1.5f))
        assertEquals(640, tabSheetMaxWidthDp(1024, 1.51f))
        assertEquals(2, tabGridColumns(1024, 608f, 2f))

        val tablet = tabPreviewCapture(2048, 1536, 2f, 1f, 1024)
        assertEquals(373, tablet.width)
        assertEquals(236, tablet.height)
        assertEquals(582, tabPreviewCapture(2048, 1536, 2f, 2f, 1024).width)
    }

    @Test fun tallPagesAreCroppedBeforeScalingAndKeepTheirAspectRatio() {
        val capture = tabPreviewCapture(1080, 2200, 3f, 1f, 360)
        assertTrue(capture.sourceHeight < 2200)
        assertTrue("Enough pixels for a dense phone card", capture.width > 360)
        assertEquals(capture.sourceWidth.toFloat() / capture.sourceHeight,
            capture.width.toFloat() / capture.height, .01f)
    }

    @Test fun landscapeTabletAndLargeTextCapturesNeverStretchOrUpscaleTheSource() {
        for ((width, height, density) in listOf(Triple(2400, 700, 3f), Triple(1600, 2300, 2f), Triple(1080, 1800, 3f))) {
            for (fontScale in listOf(1f, 1.8f)) {
                val capture = tabPreviewCapture(width, height, density, fontScale, (width / density).toInt())
                assertTrue(capture.sourceWidth <= width && capture.sourceHeight <= height)
                assertTrue(capture.width <= capture.sourceWidth && capture.height <= capture.sourceHeight)
                assertEquals(capture.sourceWidth.toFloat() / capture.sourceHeight,
                    capture.width.toFloat() / capture.height, .01f)
            }
        }
    }
}
