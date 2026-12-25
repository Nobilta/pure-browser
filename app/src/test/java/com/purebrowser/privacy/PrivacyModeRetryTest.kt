package com.purebrowser.privacy

import android.content.Context
import android.os.Looper
import com.purebrowser.App
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking

/** The production retry path, not a synthetic copy of its state, must advance the attempt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class PrivacyModeRetryTest {
    private val app get() = RuntimeEnvironment.getApplication() as App

    @After fun close() {
        app.downloadHandler.close()
        app.filterController.close()
        app.bookmarks.close()
        app.history.close()
    }

    @Test fun productionRetryAfterUnreadableExitScopeReachesFailedAgainAndAdvancesAttempt() {
        runBlocking { app.passwords.initialize() }
        app.getSharedPreferences("exit_cleanup", Context.MODE_PRIVATE).edit()
            .putBoolean("pending", true).putString("scope", "{bad").putLong("requested_at", 1700000000000L).commit()
        val mode = PrivacyMode(app)
        mode.resumeNormalCleanup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PrivacyCleanupBarrier.State.FAILED, mode.cleanupState.value)
        assertEquals(PrivacyMode.Recovery.SCOPE, mode.recovery)
        assertEquals(1L, mode.cleanupAttempt)

        // This is the real retry path (same privacy queue); the bad scope fails again before a frame.
        mode.retryCleanup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PrivacyCleanupBarrier.State.FAILED, mode.cleanupState.value)
        assertEquals(PrivacyMode.Recovery.SCOPE, mode.recovery)
        assertEquals(2L, mode.cleanupAttempt)
        assertNotNull(mode.recovery)
    }
}
