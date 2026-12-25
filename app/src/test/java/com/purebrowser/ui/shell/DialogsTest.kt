package com.purebrowser.ui.shell

import android.app.Application
import com.purebrowser.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DialogsTest {
    @Test fun documentPermissionBoundaryCancelsOnlyCredentials() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val dialogs = MainActivity::class.java.getDeclaredField("dialogs")
            .apply { isAccessible = true }.get(activity) as Dialogs
        val invalidate = MainActivity::class.java.getDeclaredMethod("cancelWebsitePermissions")
            .apply { isAccessible = true }
        val context = RuntimeEnvironment.getApplication()
        var cancellations = 0
        dialogs.credentials(context, "example.com", "Test", onResult = { _, _ -> fail("Stale login accepted") },
            onCancel = { cancellations++ })
        invalidate.invoke(activity)
        invalidate.invoke(activity)
        assertEquals(1, cancellations)

        val confirmations = mutableListOf<Boolean>()
        dialogs.confirm(context, "Clear history", "Confirm", onResult = confirmations::add)
        invalidate.invoke(activity)
        assertTrue(confirmations.isEmpty())
        dialogs.dismiss()
        assertEquals(listOf(false), confirmations)
    }

    @Test fun lifecycleDismissalAnswersExactlyOnce() {
        val dialogs = Dialogs()
        val replies = mutableListOf<Boolean>()
        dialogs.confirm(RuntimeEnvironment.getApplication(), "Title", "Body", onResult = replies::add)
        dialogs.dismiss()
        dialogs.dismiss()
        assertEquals(listOf(false), replies)
    }

    @Test fun overlappingRequestsCancelTheNewOneWithoutLeakingEitherCallback() {
        val dialogs = Dialogs()
        val context = RuntimeEnvironment.getApplication()
        val replies = mutableListOf<String>()
        dialogs.alert(context, "First", "Message") { replies += "first" }
        dialogs.prompt(context, "Second", "Message", "default") { replies += if (it == null) "cancelled" else it }
        assertEquals(listOf("cancelled"), replies)
        dialogs.dismiss()
        assertEquals(listOf("cancelled", "first"), replies)
    }
}
