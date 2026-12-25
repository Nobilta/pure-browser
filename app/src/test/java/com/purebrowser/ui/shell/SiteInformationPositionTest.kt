package com.purebrowser.ui.shell

import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test

class SiteInformationPositionTest {
    private val window = IntSize(360, 800)
    private val popup = IntSize(320, 180)
    @Test fun opensAwayFromTheToolbarAndKeepsSafeMargins() {
        val top = SiteInformationPosition(false, 20, 20, 24, 24, 8)
        assertEquals(IntOffset(20, 80), top.calculatePosition(IntRect(8, 24, 56, 72), window, LayoutDirection.Ltr, popup))
        val bottom = SiteInformationPosition(true, 20, 20, 24, 24, 8)
        assertEquals(IntOffset(20, 512), bottom.calculatePosition(IntRect(16, 700, 344, 756), window, LayoutDirection.Ltr, popup))
        assertEquals(IntOffset(20, 80), bottom.calculatePosition(IntRect(8, 24, 56, 72), window, LayoutDirection.Rtl, popup))
    }
    @Test fun tallContentIsClampedWhenNeitherSideFits() {
        val position = SiteInformationPosition(true, 20, 20, 24, 24, 8)
        assertEquals(IntOffset(20, 24), position.calculatePosition(IntRect(16, 300, 344, 360), window, LayoutDirection.Ltr, IntSize(320, 752)))
    }
}
