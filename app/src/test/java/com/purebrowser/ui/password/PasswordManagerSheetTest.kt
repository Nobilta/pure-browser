package com.purebrowser.ui.password

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewOutcomeReceiver
import com.purebrowser.R
import com.purebrowser.password.PasswordAccess
import com.purebrowser.password.PasswordController
import com.purebrowser.password.PasswordRuntime
import com.purebrowser.password.PasswordStore
import com.purebrowser.password.SavedPassword
import com.purebrowser.ui.shell.LocalSheetHost
import com.purebrowser.ui.shell.SheetChromeState
import com.purebrowser.ui.shell.SheetHost
import com.purebrowser.ui.theme.PureBrowserTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class PasswordManagerSheetTest {
    private val alice = SavedPassword(id = "a", origin = "https://login.test", username = "alice", password = "pw-a")
    private val bob = SavedPassword(id = "b", origin = "https://login.test", username = "bob", password = "pw-b")

    @Test fun editingOntoAnotherSavedAccountShowsDuplicateKeepsInputAndLeavesTheVaultUnchanged() = ui { fixture ->
        fixture.seed(alice, bob)
        fixture.openEntry("alice")
        assertEquals("https://login.test", fixture.field(R.string.password_website))
        assertEquals("alice", fixture.field(R.string.password_username))

        fixture.setField(R.string.password_username, "bob")
        fixture.setField(R.string.password_label, "pw-changed")
        fixture.click(R.string.bookmark_save)
        fixture.await { fixture.hasText(R.string.password_duplicate) }
        assertFalse(fixture.hasText(R.string.password_operation_failed))
        assertEquals("https://login.test", fixture.field(R.string.password_website))
        assertEquals("bob", fixture.field(R.string.password_username))
        fixture.revealPassword()
        assertEquals("pw-changed", fixture.field(R.string.password_label))
        assertEquals(setOf(alice, bob), fixture.snapshot().entries.toSet())
        assertEquals(2, fixture.snapshot().entries.size)

        fixture.click(R.string.action_cancel)
        fixture.await { !fixture.inDialog() }
        assertTrue(fixture.hasText(R.string.password_duplicate).not())
        assertEquals(setOf(alice, bob), fixture.snapshot().entries.toSet())
    }

    @Test fun editingToAFreeWebsiteAndUsernameUpdatesTheSameEntryInPlace() = ui { fixture ->
        fixture.seed(alice, bob)
        fixture.openEntry("alice")
        fixture.setField(R.string.password_website, "https://other.test/login")
        fixture.setField(R.string.password_username, "alice-2")
        fixture.setField(R.string.password_label, "pw-changed")
        fixture.revealPassword()
        assertEquals("pw-changed", fixture.field(R.string.password_label))
        fixture.click(R.string.bookmark_save)
        fixture.await { !fixture.inDialog() }
        val entries = fixture.snapshot().entries
        assertEquals(2, entries.size)
        assertEquals(listOf("a", "b"), entries.map { it.id })
        assertEquals(SavedPassword("a", "https://other.test", "alice-2", "pw-changed"), entries.first { it.id == "a" })
        assertEquals(bob, entries.first { it.id == "b" })
        fixture.await { fixture.hasText("alice-2") }
        // A cold process read sees the persisted content.
        assertEquals(entries, fixture.coldSnapshot().entries)
    }

    @Test fun changingOnlyThePasswordOfAnEntryPersistsAndReopensWithTheNewValue() = ui { fixture ->
        fixture.seed(alice, bob)
        fixture.openEntry("alice")
        fixture.setField(R.string.password_label, "pw-changed")
        fixture.click(R.string.bookmark_save)
        fixture.await { !fixture.inDialog() }
        val expected = alice.copy(password = "pw-changed")
        assertEquals(setOf(expected, bob), fixture.snapshot().entries.toSet())
        assertEquals(setOf(expected, bob), fixture.coldSnapshot().entries.toSet())

        fixture.openEntry("alice")
        assertEquals("https://login.test", fixture.field(R.string.password_website))
        assertEquals("alice", fixture.field(R.string.password_username))
        fixture.revealPassword()
        assertEquals("pw-changed", fixture.field(R.string.password_label))
    }

    @Test fun addingADuplicateAccountIsBlockedAndAFreeOneIsAdded() = ui { fixture ->
        fixture.seed(alice, bob)
        fixture.click(R.string.password_add)
        fixture.setField(R.string.password_website, "https://login.test")
        fixture.setField(R.string.password_username, "bob")
        fixture.setField(R.string.password_label, "pw-new")
        fixture.click(R.string.bookmark_save)
        fixture.await { fixture.hasText(R.string.password_duplicate) }
        assertEquals("bob", fixture.field(R.string.password_username))
        fixture.revealPassword()
        assertEquals("pw-new", fixture.field(R.string.password_label))
        assertEquals(setOf(alice, bob), fixture.snapshot().entries.toSet())

        fixture.setField(R.string.password_username, "carol")
        assertFalse(fixture.hasText(R.string.password_duplicate))
        fixture.click(R.string.bookmark_save)
        fixture.await { !fixture.inDialog() }
        val entries = fixture.snapshot().entries
        assertEquals(3, entries.size)
        assertTrue(entries.any { it.origin == "https://login.test" && it.username == "carol" && it.password == "pw-new" && it.id != "a" && it.id != "b" })
        assertEquals(setOf(alice, bob), entries.filter { it.id == "a" || it.id == "b" }.toSet())
    }

    @Test fun aConfirmedWebPasswordUpdateStillReplacesTheMatchingWebsiteAndUsername() = ui { fixture ->
        fixture.seed(alice, bob)
        val controller = PasswordController(fixture.store, isCurrent = { true }, isPrivate = { false })
        controller.offerSave(android.webkit.WebView(fixture.activity), "https://login.test", "alice", "pw-from-web")
        fixture.render { PasswordPageDialogs(controller, fixture.access, allowSuggestions = false) }
        assertTrue(fixture.hasText(R.string.password_update_question))
        fixture.click(R.string.bookmark_save)
        fixture.await { controller.candidate == null }
        val entries = fixture.snapshot().entries
        assertEquals(2, entries.size)
        assertEquals(bob, entries.single { it.id == "b" })
        val updated = entries.single { it.id != "b" }
        assertEquals("https://login.test", updated.origin)
        assertEquals("alice", updated.username)
        assertEquals("pw-from-web", updated.password)
    }

    @Test fun revealingTheSameFocusedPageOffersItsSuggestionOnceWithoutAnotherFocusEvent() = ui { fixture ->
        fixture.seedEntries(alice, bob)
        val controller = PasswordController(fixture.store, isCurrent = { true }, isPrivate = { false })
        val view = WebView(fixture.activity)
        val runtime = PasswordRuntime(view, controller)
        val allowSuggestions = mutableStateOf(false)
        fixture.render { PasswordPageDialogs(controller, fixture.access, allowSuggestions.value) }

        // A trusted click on an empty login field asks for suggestions. An app sheet can then
        // cover the page without delivering another DOM focus event when it closes.
        controller.focus(runtime, view, alice.origin, "document", "password", "login", "",
            suggest = true, allowAutomaticFill = true)
        fixture.frame()
        assertFalse(controller.choosing)
        assertFalse(fixture.hasText(R.string.password_fill))

        allowSuggestions.value = true
        fixture.await { fixture.hasText(R.string.password_fill) }
        assertTrue(controller.choosing)

        fixture.click(R.string.action_cancel)
        assertFalse(controller.choosing)
        allowSuggestions.value = false
        fixture.frame()
        allowSuggestions.value = true
        fixture.frame()
        assertFalse("Dismissing the chooser must survive later sheet visibility changes", controller.choosing)
        assertFalse(fixture.hasText(R.string.password_fill))
    }

    @Test fun aSuggestionWaitingForUnlockStaysHiddenAndCanRunWhenTheSamePageBecomesVisible() = ui { fixture ->
        fixture.seedEntries(alice, bob)
        runBlocking { fixture.store.lock() }
        val controller = PasswordController(fixture.store, isCurrent = { true }, isPrivate = { false })
        val view = WebView(fixture.activity)
        val runtime = PasswordRuntime(view, controller)
        val allowSuggestions = mutableStateOf(true)
        fixture.render {
            PasswordPageDialogs(controller, fixture.access, allowSuggestions.value)
            fixture.access.Dialogs()
        }
        controller.focus(runtime, view, alice.origin, "document", "password", "login", "",
            suggest = true, allowAutomaticFill = true)
        fixture.await { fixture.hasText(R.string.password_unlock) }

        allowSuggestions.value = false
        fixture.frame()
        allowSuggestions.value = true
        fixture.frame()
        allowSuggestions.value = false
        fixture.frame()
        fixture.setField(R.string.password_label, "master")
        fixture.click(R.string.ui_ok)
        fixture.await { !fixture.inDialog() }
        assertFalse(controller.choosing)
        assertFalse(fixture.hasText(R.string.password_fill))

        allowSuggestions.value = true
        fixture.await { fixture.hasText(R.string.password_fill) }
        assertTrue(controller.choosing)
    }

    @Test fun savingACandidateReevaluatesTheSameSuggestionWithoutFocusingAgain() = ui { fixture ->
        fixture.seedEntries(alice, bob)
        val controller = PasswordController(fixture.store, isCurrent = { true }, isPrivate = { false })
        val view = WebView(fixture.activity)
        val runtime = PasswordRuntime(view, controller)
        controller.focus(runtime, view, alice.origin, "document", "password", "login", "",
            suggest = true, allowAutomaticFill = true)
        controller.offerSave(view, alice.origin, "carol", "pw-new")
        fixture.render { PasswordPageDialogs(controller, fixture.access, allowSuggestions = true) }
        assertTrue(fixture.hasText(R.string.password_save_question))
        assertFalse(fixture.hasText(R.string.password_fill))

        fixture.click(R.string.bookmark_save)
        fixture.await { controller.candidate == null }
        fixture.await { fixture.hasText(R.string.password_fill) }
        assertTrue(controller.choosing)
        assertEquals(3, fixture.snapshot().entries.size)
    }

    @Test fun cancellingOrNeverSavingACandidateDoesNotReviveOrFillThePreviousSuggestion() = ui { fixture ->
        fixture.seedEntries(alice)
        val controller = PasswordController(fixture.store, isCurrent = { true }, isPrivate = { false })
        val view = WebView(fixture.activity)
        val runtime = PasswordRuntime(view, controller)
        val proxy = RecordingProxy()
        val allowSuggestions = mutableStateOf(true)
        controller.focus(runtime, view, alice.origin, "document", "password", "login", alice.username,
            suggest = true, allowAutomaticFill = true)
        attachReply(runtime, "document", alice.origin, proxy)
        controller.offerSave(view, alice.origin, alice.username, "pw-new")
        fixture.render { PasswordPageDialogs(controller, fixture.access, allowSuggestions.value) }
        assertTrue(fixture.hasText(R.string.password_update_question))
        assertFalse(fixture.hasText(R.string.password_fill))

        fixture.click(R.string.action_cancel)
        fixture.await { controller.candidate == null }
        assertFalse("Cancelling save must not fill or reopen the previous suggestion", controller.choosing)
        assertFalse(fixture.hasText(R.string.password_fill))
        assertTrue("Cancelling save must not post an automatic fill", proxy.messages.isEmpty())
        assertEquals(alice, fixture.snapshot().entries.single())

        allowSuggestions.value = false
        fixture.frame()
        allowSuggestions.value = true
        fixture.frame()
        assertFalse("A later sheet cycle must not undo the cancellation", controller.choosing)
        assertTrue(proxy.messages.isEmpty())

        controller.focus(runtime, view, alice.origin, "document-2", "password-2", "login", alice.username,
            suggest = true, allowAutomaticFill = true)
        attachReply(runtime, "document-2", alice.origin, proxy)
        controller.offerSave(view, alice.origin, alice.username, "pw-new")
        fixture.frame()
        assertTrue(fixture.hasText(R.string.password_update_question))
        fixture.click(R.string.password_never)
        fixture.await { controller.candidate == null }
        assertFalse("Never must not fill or reopen the previous suggestion", controller.choosing)
        assertFalse(fixture.hasText(R.string.password_fill))
        assertTrue("Never must not post an automatic fill", proxy.messages.isEmpty())
        assertTrue(fixture.snapshot().excludedOrigins.contains(alice.origin))

        allowSuggestions.value = false
        fixture.frame()
        allowSuggestions.value = true
        fixture.frame()
        assertFalse("A later sheet cycle must not undo Never", controller.choosing)
        assertTrue(proxy.messages.isEmpty())
    }

    private class RecordingProxy : JavaScriptReplyProxy() {
        val messages = mutableListOf<JSONObject>()
        override fun postMessage(message: String) { messages += JSONObject(message) }
        override fun postMessage(message: ByteArray) = error("Unexpected binary reply")
        override fun executeJavaScript(script: String,
            receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) = error("Unexpected script")
    }

    private fun attachReply(runtime: PasswordRuntime, document: String, origin: String, proxy: JavaScriptReplyProxy) {
        listOf("document" to document, "origin" to origin, "proxy" to proxy).forEach { (name, value) ->
            PasswordRuntime::class.java.getDeclaredField(name).apply { isAccessible = true }.set(runtime, value)
        }
    }

    private fun ui(block: (Fixture) -> Unit) {
        val fixture = Fixture()
        try { block(fixture) } finally { fixture.close() }
    }

    private class Fixture {
        private val scheduler = TestCoroutineScheduler()
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        private val view = ComposeView(activity)
        val store = PasswordStore(activity)
        val access = PasswordAccess(activity, scope, store) {}

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            runBlocking {
                store.initialize()
                store.protect("master".toCharArray())
            }
        }

        fun seedEntries(vararg entries: SavedPassword) = runBlocking {
            store.update { it.copy(entries = entries.toList()) }
        }

        fun seed(vararg entries: SavedPassword) = runBlocking {
            store.update { it.copy(entries = entries.toList()) }
            // The first-use master prompt is not part of these scenarios.
            activity.getSharedPreferences("onboarding", 0).edit().putBoolean("password_manager_seen", true).commit()
            render { PasswordManagerSheet(access, "https://login.test/", onSaveForm = null, onDismiss = {}) }
            await { hasText("alice") || hasText("bob") }
        }

        fun render(content: @androidx.compose.runtime.Composable () -> Unit) {
            view.setContent {
                PureBrowserTheme {
                    val chrome = remember { SheetChromeState() }
                    val host = remember(chrome) { SheetHost(chrome, 0L) }
                    CompositionLocalProvider(LocalSheetHost provides host) { content() }
                }
            }
            activity.setContentView(view)
            frame()
        }

        fun snapshot(): com.purebrowser.password.PasswordData = runBlocking { store.snapshot() }

        fun coldSnapshot(): com.purebrowser.password.PasswordData = runBlocking {
            val cold = PasswordStore(activity)
            cold.initialize()
            cold.unlock("master".toCharArray())
            cold.snapshot()
        }

        fun openEntry(username: String) {
            val text = username
            val clickable = nodes().firstNotNullOfOrNull { node ->
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } != true) return@firstNotNullOfOrNull null
                generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            } ?: throw AssertionError("Password row missing: $username")
            assertTrue(clickable.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
            await { inDialog() && editable().isNotEmpty() }
        }

        fun inDialog(): Boolean = dialogRoot() != null

        fun field(fieldLabel: Int): String {
            val description = activity.getString(fieldLabel)
            val node = nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.EditableText) != null &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
            } ?: throw AssertionError("Field missing: $description")
            return node.config[SemanticsProperties.EditableText].text
        }

        fun revealPassword() {
            val show = activity.getString(R.string.password_show)
            val icon = nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(show) == true
            } ?: throw AssertionError("Show password action missing")
            val clickable = generateSequence(icon) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                ?: throw AssertionError("Show password action not clickable")
            assertTrue(clickable.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }

        fun setField(fieldLabel: Int, value: String) {
            val description = activity.getString(fieldLabel)
            val node = nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.EditableText) != null &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
            } ?: throw AssertionError("Field missing: $description")
            assertTrue(node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
            frame()
        }

        private fun editable(): List<SemanticsNode> = nodes().filter { it.config.getOrNull(SemanticsProperties.EditableText) != null }

        fun click(stringRes: Int) {
            val text = activity.getString(stringRes)
            val node = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }
                ?: throw AssertionError("Text missing: $text")
            val clickable = generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
                ?: throw AssertionError("Clickable missing: $text")
            assertTrue(clickable.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }

        fun hasText(stringRes: Int): Boolean = hasText(activity.getString(stringRes))

        fun hasText(text: String): Boolean = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        }

        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!condition() && System.nanoTime() < deadline) { Thread.sleep(5); frame() }
            assertTrue("Condition not reached", condition())
            frame()
        }

        fun frame() {
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            clock.sendFrame(scheduler.currentTime * 1_000_000)
            scheduler.runCurrent()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            view.forceLayout()
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 900)
        }


        private fun dialogRoot(): View? {
            return ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView
        }

        private fun nodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) {
                result += node
                node.children.forEach(::collect)
            }
            fun walk(view: View) {
                if (view is ViewRootForTest) collect(view.semanticsOwner.unmergedRootSemanticsNode)
                if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            val root = dialogRoot()
            if (root != null) walk(root) else walk(view)
            return result
        }

        fun close() {
            ShadowDialog.getLatestDialog()?.dismiss()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            controller.pause().stop().destroy()
        }
    }
}
