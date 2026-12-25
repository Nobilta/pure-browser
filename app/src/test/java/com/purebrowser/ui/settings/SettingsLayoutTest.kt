package com.purebrowser.ui.settings

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLayoutTest {
    @Test fun twoPanesRequireEnoughUsableSpaceAndModerateTextScale() {
        assertTrue(useTwoPaneSettings(840.dp, 480.dp, 1.5f))
        assertTrue(useTwoPaneSettings(1200.dp, 800.dp, 1f))
        assertFalse(useTwoPaneSettings(839.dp, 600.dp, 1f))
        assertFalse(useTwoPaneSettings(840.dp, 479.dp, 1f))
        assertFalse(useTwoPaneSettings(1200.dp, 800.dp, 1.51f))
    }
}
