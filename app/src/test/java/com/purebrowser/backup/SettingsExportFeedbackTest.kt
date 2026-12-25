package com.purebrowser.backup

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class ExportFeedbackActivity : ComponentActivity() {
    internal lateinit var feedback: SettingsExportFeedback
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        feedback = SettingsExportFeedback(this)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], application = Application::class)
class SettingsExportFeedbackTest {
    private val notice = ExportNotice(Uri.parse("content://backup.test/out.json"), listOf("passwords", "webSearch"))

    private fun roundTrip(shown: Boolean, dismissed: Boolean = false, item: ExportNotice = notice): ExportNotice? {
        val controller = Robolectric.buildActivity(ExportFeedbackActivity::class.java).setup()
        if (shown) controller.get().feedback.show(item)
        if (dismissed) controller.get().feedback.dismiss()
        val saved = Bundle()
        controller.pause().saveInstanceState(saved).stop().destroy()
        val parcel = Parcel.obtain()
        try {
            saved.writeToParcel(parcel, 0)
            assertTrue("Only the notice belongs in saved state", parcel.dataSize() < 16_384)
        } finally { parcel.recycle() }
        val recreated = Robolectric.buildActivity(ExportFeedbackActivity::class.java)
            .create(saved).start().resume().visible()
        return try { recreated.get().feedback.result } finally { recreated.pause().stop().destroy() }
    }

    @Test fun theExportNoticeSurvivesActivityRecreationWithoutSavingTheBackup() {
        val restored = roundTrip(shown = true)
        assertEquals(notice, restored)
    }

    @Test fun selectiveSuccessAndSelectivePartialFailurePreserveDistinctFailedGroups() {
        val selectiveSuccess = ExportNotice(
            Uri.parse("content://backup.test/selective.json"),
            missingGroups = SettingsBackup.ALL_GROUPS.filter { it !in setOf("browser", "home", "library") },
            failedGroups = emptyList(),
        )
        assertEquals(selectiveSuccess, roundTrip(shown = true, item = selectiveSuccess))
        assertFalse(roundTrip(shown = true, item = selectiveSuccess)!!.hasFailures)

        val selectivePartial = ExportNotice(
            Uri.parse("content://backup.test/selective-partial.json"),
            missingGroups = SettingsBackup.ALL_GROUPS.filter { it !in setOf("browser", "home") },
            failedGroups = listOf("webSearch"),
        )
        val restoredPartial = roundTrip(shown = true, item = selectivePartial)!!
        assertEquals(selectivePartial, restoredPartial)
        assertEquals(listOf("webSearch"), restoredPartial.failedGroups)
        assertEquals(listOf("browser", "home"), restoredPartial.writtenGroups)
    }

    @Test fun noResultOrDismissedResultDoesNotReappear() {
        assertNull(roundTrip(shown = false))
        assertNull(roundTrip(shown = true, dismissed = true))
    }
}
