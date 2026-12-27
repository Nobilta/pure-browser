package com.purebrowser.userscript

import android.app.Application
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.util.concurrent.TimeUnit

/** Registration, fallback support and status must agree with what each document can execute. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UserScriptRuntimeTest {
    @Implements(WebViewFeature::class, isInAndroidSdk = false)
    class Features {
        companion object {
            @JvmStatic @Implementation fun isFeatureSupported(feature: String) =
                feature in setOf(WebViewFeature.DOCUMENT_START_SCRIPT, WebViewFeature.WEB_MESSAGE_LISTENER)
        }
    }

    @Implements(WebViewCompat::class, isInAndroidSdk = false)
    class Compat {
        companion object {
            val activePrograms = LinkedHashSet<String>()
            val removedPrograms = mutableListOf<String>()

            @JvmStatic @Implementation fun addWebMessageListener(view: WebView, name: String, origins: Set<String>,
                listener: WebViewCompat.WebMessageListener) { }

            @JvmStatic @Implementation fun removeWebMessageListener(view: WebView, name: String) { }

            @JvmStatic @Implementation fun addDocumentStartJavaScript(view: WebView, script: String,
                origins: Set<String>): ScriptHandler {
                activePrograms += script
                return ScriptHandler {
                    activePrograms.remove(script)
                    removedPrograms += script
                }
            }
        }
    }

    @Test fun generatedWrapperAllowsUserApiNamesAndSharesRequireScope() {
        val wrapper = userScriptFunction(listOf("const fromRequire = 41;"),
            "const GM = {}; const unsafeWindow = 'local'; const GM_info = 1; return fromRequire + GM_info;")
        runJavaScript("if (($wrapper)({}) !== 42) throw new Error('Require scope or local declarations lost');")
    }

    @Test fun invalidSourceDoesNotChangeBootstrapSyntax() {
        val wrapper = userScriptFunction(emptyList(), "}\ninvalid syntax {")
        runJavaScript("const run = ($wrapper); if (typeof run !== 'function') throw new Error('Invalid bootstrap');")
    }

    @Test fun generatedWrapperInheritsGrantedApisAndPageThis() {
        val wrapper = userScriptFunction(emptyList(), "return GM_getValue('test') + this.delta;")
        runJavaScript("if (($wrapper).call({delta: 2}, {GM_getValue: () => 40}) !== 42) throw new Error('API/this binding lost');")
    }

    private fun runJavaScript(source: String) {
        // Keep the generated wrapper intact across Windows and POSIX command-line parsing.
        val process = ProcessBuilder("node", "-").redirectErrorStream(true).start()
        process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(source) }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
    }

    @Test fun oldProvidersCanExecutePlainScriptsWithoutRegisteringThem() {
        assertFalse(UserScriptRuntime.runnableOn(false, false, false))
        assertTrue(UserScriptRuntime.executionSupported(false, false, false))
        assertFalse(UserScriptRuntime.executionSupported(true, false, false))
        assertFalse(UserScriptRuntime.executionSupported(true, true, false))
        assertTrue(UserScriptRuntime.executionSupported(true, true, true))
    }

    @Test fun aPlainScriptNeedsDocumentStartOnly() {
        assertTrue(UserScriptRuntime.runnableOn(needsStorage = false, documentStart = true, bridge = false))
        assertFalse(UserScriptRuntime.runnableOn(needsStorage = false, documentStart = false, bridge = true))
    }

    @Test fun aPrivilegedScriptNeedsTheMessageBridgeAsWell() {
        // The case the two copies of this rule disagreed about: document-start alone cannot serve a
        // script that needs GM storage, because the bridge it writes through is not there.
        assertFalse(UserScriptRuntime.runnableOn(needsStorage = true, documentStart = true, bridge = false))
        assertTrue(UserScriptRuntime.runnableOn(needsStorage = true, documentStart = true, bridge = true))
        assertFalse(UserScriptRuntime.runnableOn(needsStorage = true, documentStart = false, bridge = true))
    }

    @Test fun aRegistrationMadeDuringTheLoadIsNotCreditedToIt() {
        // The snapshot is taken when the document starts. A script enabled mid-load gets a
        // registration, but it is absent here because this document never received it.
        val atStart = listOf("installed" to true)
        assertEquals(setOf("installed"), UserScriptRuntime.registeredFor(atStart))
    }

    @Test fun aMatchingScriptEditedToNotMatchDuringLoadIsStillCredited() {
        // The current rules no longer match, but the document-start registration did match and its
        // code was already handed to this document. Page finish uses this captured result.
        val atStart = listOf("changed-to-nonmatch" to true)
        assertEquals(setOf("changed-to-nonmatch"), UserScriptRuntime.registeredFor(atStart))
    }

    @Test fun aNonMatchingScriptEditedToMatchDuringLoadIsNotCredited() {
        // The current rules now match, but they did not when this document started. Recomputing from
        // them at page finish would credit code that the document never received.
        val atStart = listOf("changed-to-match" to false)
        assertEquals(emptySet<String>(), UserScriptRuntime.registeredFor(atStart))
    }

    @Test
    @Config(shadows = [Features::class, Compat::class])
    fun ruleEditDuringLoadKeepsCurrentDocumentSnapshotAndRebindsNextDocuments() = withQueueRuntime { store, runtime ->
        val original = runBlocking { store.install(scriptSource("Alpha", "http://127.0.0.1/*", "alpha-v1"), null) }
        runtime.refresh()
        pump { Compat.activePrograms.size == 1 && Compat.activePrograms.single().contains("alpha-v1") }

        val url = "http://127.0.0.1:9/article"
        runtime.onDocumentChanged(url)
        assertTrue(runtime.status.value.runningIds.isEmpty())
        assertEquals(1, runtime.status.value.installedNotMatching)

        // While the document is loading, edit both its source and its match rules for this URL.
        val edited = runBlocking { store.install(scriptSource("Alpha", "https://example.com/*", "alpha-v2"), null) }
        assertEquals(original.metadata.id, edited.metadata.id)
        runtime.refresh()
        pump {
            Compat.activePrograms.size == 1 && Compat.activePrograms.single().contains("alpha-v2") &&
                Compat.removedPrograms.any { it.contains("alpha-v1") }
        }
        assertTrue("the current document must not be credited before it finishes", runtime.status.value.runningIds.isEmpty())

        // Page finish credits the document-start snapshot: this page already received alpha-v1.
        runtime.onPageFinished(url)
        assertEquals(setOf(original.metadata.id), runtime.status.value.runningIds)
        assertEquals(listOf("Alpha"), runtime.status.value.running)
        assertEquals(0, runtime.status.value.installedNotMatching)
        assertTrue(Compat.activePrograms.single().contains("alpha-v2"))

        // The next document to the old URL uses the edited rules (no match).
        runtime.onDocumentChanged(url)
        assertTrue(runtime.status.value.runningIds.isEmpty())
        runtime.onPageFinished(url)
        assertTrue(runtime.status.value.runningIds.isEmpty())
        assertEquals(1, runtime.status.value.installedNotMatching)

        // The next document to the newly matched URL gets the rebuilt registration.
        val newUrl = "https://example.com/page"
        runtime.onDocumentChanged(newUrl)
        runtime.onPageFinished(newUrl)
        assertEquals(setOf(original.metadata.id), runtime.status.value.runningIds)
        assertEquals(0, runtime.status.value.installedNotMatching)
        assertEquals(newUrl, runtime.status.value.url)
    }

    @Test
    @Config(shadows = [Features::class, Compat::class])
    fun registrationRefreshHookRunsAfterTheNewDocumentStartHandleIsInstalled() {
        val installedAtCallback = mutableListOf<Int>()
        withQueueRuntime(afterRegistrationChange = { installedAtCallback += Compat.activePrograms.size }) { store, _ ->
            runBlocking { store.install(scriptSource("Order", "https://example.com/*", "order-v1"), null) }
            pump { installedAtCallback.isNotEmpty() }
            assertEquals(1, installedAtCallback.first())
        }
    }

    @Test
    @Config(shadows = [Features::class, Compat::class])
    fun deleteAndInstallDuringLoadOnlyCreditFollowingDocumentRegistrations() = withQueueRuntime { store, runtime ->
        val keep = runBlocking { store.install(scriptSource("Keep", "http://127.0.0.1/*", "keep-marker"), null) }
        val gone = runBlocking { store.install(scriptSource("Gone", "http://127.0.0.1/*", "gone-marker"), null) }
        runtime.refresh()
        pump { Compat.activePrograms.size == 2 }

        val url = "http://127.0.0.1:9/first"
        runtime.onDocumentChanged(url)
        assertEquals(
            setOf(keep.metadata.id, gone.metadata.id),
            UserScriptRuntime.registeredFor(listOf(keep.metadata.id to true, gone.metadata.id to true, "other" to false)),
        )

        // Mid-load: delete a registered script and install a new matching script.
        runBlocking {
            store.remove(gone.metadata.id)
            store.install(scriptSource("Added", "http://127.0.0.1/*", "added-marker"), null)
        }
        val added = store.scripts.value.single { it.metadata.name == "Added" }
        runtime.refresh()
        pump {
            Compat.activePrograms.size == 2 &&
                Compat.activePrograms.none { it.contains("gone-marker") } &&
                Compat.activePrograms.any { it.contains("added-marker") }
        }

        // Current document: deleted script is no longer active; newly registered script was never
        // handed to this document even though it matches and is registered before page finish.
        runtime.onPageFinished(url)
        assertEquals(setOf(keep.metadata.id), runtime.status.value.runningIds)
        assertEquals(listOf("Keep"), runtime.status.value.running)
        assertEquals(1, runtime.status.value.installedNotMatching)

        // Next document receives both surviving and newly registered scripts.
        runtime.onDocumentChanged(url)
        assertTrue(runtime.status.value.runningIds.isEmpty())
        runtime.onPageFinished(url)
        assertEquals(setOf(keep.metadata.id, added.metadata.id), runtime.status.value.runningIds)
        assertEquals(0, runtime.status.value.installedNotMatching)
    }

    private fun scriptSource(name: String, match: String, marker: String) = """
        // ==UserScript==
        // @name $name
        // @namespace pure.tests.lifecycle
        // @match $match
        // @grant GM_getValue
        // ==/UserScript==
        console.log('$marker');
    """.trimIndent()

    private fun withQueueRuntime(
        afterRegistrationChange: () -> Unit = {},
        block: (UserScriptStore, UserScriptRuntime) -> Unit,
    ) {
        val context = RuntimeEnvironment.getApplication() as Application
        val scriptDir = File(context.filesDir, "userscripts")
        scriptDir.deleteRecursively()
        Compat.activePrograms.clear()
        Compat.removedPrograms.clear()
        val store = UserScriptStore(context)
        runBlocking { store.initialize() }
        val view = WebView(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val runtime = UserScriptRuntime(view, store, scope, { false }, afterRegistrationChange = afterRegistrationChange)
        try {
            runtime.install()
            block(store, runtime)
        } finally {
            runtime.close()
            scope.cancel()
            view.destroy()
            scriptDir.deleteRecursively()
            Compat.activePrograms.clear()
            Compat.removedPrograms.clear()
        }
    }

    private fun pump(until: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!until()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() >= deadline) throw AssertionError("Condition not reached")
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
