package com.purebrowser.ui.shell

import android.app.Application
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FirstUsePreferencesTest {
    @Test fun externalLaunchDoesNotConsumeWelcomeAndExistingUsersStayDismissed() {
        val context = RuntimeEnvironment.getApplication()
        val help = FirstUsePreferences(context)
        assertFalse(help.shouldWelcome(Intent(Intent.ACTION_VIEW)))
        assertFalse(help.shouldWelcome(Intent(Intent.ACTION_SEND)))
        assertTrue(help.shouldWelcome(Intent(Intent.ACTION_MAIN)))
        help.markSeen("welcome_seen")
        assertFalse(FirstUsePreferences(context).shouldWelcome(Intent(Intent.ACTION_MAIN)))
        assertFalse(help.seen("translation_seen"))
        help.markSeen("translation_seen")
        assertTrue(FirstUsePreferences(context).seen("translation_seen"))
        assertFalse(help.seen("video_seen"))
    }
}
