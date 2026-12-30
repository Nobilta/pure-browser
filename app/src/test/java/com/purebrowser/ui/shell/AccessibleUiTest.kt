package com.purebrowser.ui.shell

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import com.purebrowser.ui.menu.MenuSheet
import com.purebrowser.R
import com.purebrowser.download.DownloadItem
import com.purebrowser.download.DownloadStatus
import com.purebrowser.ui.download.DownloadsSheet
import com.purebrowser.ui.theme.PureBrowserTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h360dp-mdpi")
class AccessibleUiTest {
    @Test fun networkStatusSelectorRemainsReadableWithLargeText() = ui(width = 320, height = 720) {
        render {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                com.purebrowser.ui.devtools.NetworkLogTab(emptyList(), {}, {}, null)
            }
        }
        val field = nodes().single { it.config.contains(SemanticsActions.SetText) }
        assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString("missing")))
        frame()
        advance(200)
        val context = RuntimeEnvironment.getApplication()
        val countLabel = context.getString(com.purebrowser.core.NetworkOutcome.ALL.label)
        val count = nodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == countLabel } == true
        }
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(count.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
        val layout = layouts.single()
        assertTrue("Status must fit in at most two lines", layout.lineCount <= 2)
        assertEquals(countLabel.length, layout.getLineEnd(layout.lineCount - 1))
        repeat(layout.lineCount) { line ->
            assertTrue("Status line width: ${layout.getLineRight(line)} / ${layout.size.width}",
                layout.getLineRight(line) <= layout.size.width + 1f)
            assertFalse(layout.isLineEllipsized(line))
        }
        assertFalse(layout.didOverflowHeight)
        val clear = nodes().filter { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == context.getString(R.string.ui_clear) } == true
        }
        val action = clear.firstNotNullOf { icon ->
            generateSequence(icon) { it.parent }.firstOrNull { it.config.contains(SemanticsProperties.Disabled) }
        }
        assertTrue(count.boundsInRoot.top >= action.touchBoundsInRoot.bottom)
    }

    @Test fun pageTransitionKeepsBothContentsWhilePushingAndReturning() = ui {
        var detail by mutableStateOf<String?>(null)
        val mounted = mutableSetOf<String>()
        render {
            BrowserPageTransition(detail) { page ->
                val name = page ?: "list"
                DisposableEffect(name) {
                    mounted.add(name)
                    onDispose { mounted.remove(name) }
                }
                androidx.compose.material3.Text(name)
            }
        }
        assertEquals(setOf("list"), mounted)
        for (target in listOf("detail", null)) {
            detail = target
            // Check the frame that mounts the destination. The host may finish the
            // transition on the next tick, including for unwrapped AnimatedContent.
            advance(16)
            assertEquals("target=$target", setOf("list", "detail"), mounted)
            repeat(20) { advance(16) }
            assertEquals(setOf(target ?: "list"), mounted)
        }
    }

    @Test fun settingsSearchOpensEachDownloadSliderAndRestoresQueryOnBack() = ui(width = 400, height = 720) {
        val context = RuntimeEnvironment.getApplication()
        val settings = com.purebrowser.download.DownloadSettings(threadCount = 13, maxConcurrentDownloads = 4)
        val engine = com.purebrowser.search.SearchEngine.GOOGLE
        render {
            inSheet {
                com.purebrowser.ui.settings.SettingsSheet(
                    restoreLastSession = false, onRestoreLastSessionChange = {},
                    isDefaultBrowser = false, onSetDefaultBrowser = {},
                    currentSearchEngine = engine, availableSearchEngines = listOf(engine),
                    onSearchEngineChange = {}, onAddCustomSearchEngine = { _, _, _ -> false }, onRemoveCustomSearchEngine = {},
                    currentImageSearchEngine = engine, availableImageSearchEngines = listOf(engine),
                    onImageSearchEngineChange = {}, onAddCustomImageSearchEngine = { _, _ -> false }, onRemoveCustomImageSearchEngine = {},
                    currentHomepageMode = com.purebrowser.home.HomepageMode.NAVIGATION, currentHomepage = "",
                    onHomepageModeChange = {}, onHomepageChange = { false }, onManageCustomFilters = {},
                    onManageUserScripts = {}, onOpenProject = {}, onManageSites = {},
                    downloadSettings = settings, onUseSystemDownloadDirectory = {}, onChooseDownloadDirectory = {},
                    onDownloadThreadCountChange = {}, preferences = com.purebrowser.data.BrowserPreferences(),
                    onPreferencesChange = {}, onClearData = {}, onDismiss = { fail("Back must return to search") },
                )
            }
        }
        fun search() = nodes().single { it.config.contains(SemanticsActions.SetText) }
        fun click(node: SemanticsNode) {
            val action = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
            repeat(30) { advance(16) }
        }
        for (label in listOf(context.getString(R.string.download_concurrent, 4), context.getString(R.string.ui_connections_818c76, 13))) {
            val query = androidx.compose.ui.text.AnnotatedString(label)
            assertTrue(search().config[SemanticsActions.SetText].action!!.invoke(query))
            frame()
            click(nodes().first { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == label } == true })
            assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true })
            click(nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.cd_back)) == true })
            assertEquals(label, search().config[SemanticsProperties.EditableText].text)
        }
    }

    @Test fun domSearchFailureIsDistinctFromAnEmptyResult() = ui(width = 640, height = 720) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val page = object : android.webkit.WebView(RuntimeEnvironment.getApplication()) {
            override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) {
                val response = when {
                    script.contains("a.domRoot(") -> org.json.JSONObject().put("root", org.json.JSONObject()
                        .put("id", "root").put("kind", "element").put("name", "html").put("childCount", 0))
                    script.contains("a.domSearch(") && script.contains("a.domSearch(\"empty\"") ->
                        org.json.JSONObject().put("results", org.json.JSONArray())
                    script.contains("a.domSearch(") -> org.json.JSONObject().put("error", "query failed")
                    else -> org.json.JSONObject().put("nodes", org.json.JSONArray()).put("total", 0)
                }
                callback?.onReceiveValue(org.json.JSONObject.quote(response.toString()))
            }
        }
        val session = com.purebrowser.devtools.DevToolsSession(page)
        try {
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                com.purebrowser.devtools.DevToolsSession::class.java.getDeclaredField(name)
                    .apply { isAccessible = true }.set(session, value)
            }
            val domState = com.purebrowser.ui.devtools.DomTreeState(session)
            val sourceState = com.purebrowser.ui.devtools.SourceViewerState(session)
            render {
                inSheet {
                    CompositionLocalProvider(com.purebrowser.ui.devtools.LocalDevToolsFeedback provides {}) {
                        com.purebrowser.ui.devtools.ElementsTab(
                            session = session,
                            capture = com.purebrowser.devtools.EnhancedCaptureState(
                                supported = true, enabled = true, ready = true, documentId = 1L,
                            ),
                            domState = domState,
                            sourceState = sourceState,
                            onInspectNode = {},
                            header = {},
                        )
                    }
                }
            }
            fun hasText(text: String) = nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
            }
            fun awaitText(text: String) {
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!hasText(text) && System.nanoTime() < deadline) { advance(16) }
                assertTrue("Missing text: $text", hasText(text))
            }
            val empty = RuntimeEnvironment.getApplication().getString(R.string.dev_dom_search_empty)
            val failed = RuntimeEnvironment.getApplication().getString(R.string.dev_dom_failed)
            val field = nodes().single { it.config.contains(SemanticsActions.SetText) }
            assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(
                androidx.compose.ui.text.AnnotatedString("empty")))
            advance(250)
            awaitText(empty)
            assertFalse(hasText(failed))
            val nextField = nodes().single { it.config.contains(SemanticsActions.SetText) }
            assertTrue(nextField.config[SemanticsActions.SetText].action!!.invoke(
                androidx.compose.ui.text.AnnotatedString("broken")))
            advance(250)
            awaitText(failed)
            assertFalse(hasText(empty))
        } finally {
            session.close()
            page.destroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun storagePaginationFailureCannotReplaceAnotherStorageTab() = storagePaginationAfterSwitch(false)
    @Test fun storagePaginationRefreshCannotReplaceAnotherStorageTab() = storagePaginationAfterSwitch(true)

    @Test fun duplicateCookieRowsSelectIndependentlyAndBothBackActionsLeaveSelection() = ui(width = 640, height = 1200) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val page = object : android.webkit.WebView(RuntimeEnvironment.getApplication()) {
            override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) = Unit
        }
        val session = com.purebrowser.devtools.DevToolsSession(page)
        try {
            session.onDocumentStarted("https://example.test")
            val state = com.purebrowser.ui.devtools.StorageTabState()
            val attributes = mapOf("domain" to "example.test", "path" to "/")
            // The cookie store can report the same name/domain/path twice; this list is already
            // read for the current document, so the reader is not asked again.
            state.cookies = com.purebrowser.devtools.CookieResult(
                cookies = listOf(
                    com.purebrowser.devtools.CookieRow("sid", "first-value", attributes),
                    com.purebrowser.devtools.CookieRow("sid", "second-value", attributes),
                ),
                richAttributes = true, url = "https://example.test", documentId = session.documentId,
            )
            state.loadedRequest = listOf(0, 0, session.documentId, "https://example.test", "")
            var headerBack: (() -> Unit)? = null
            render {
                inSheet {
                    BrowserFullscreenSheet(onDismissRequest = { fail("Must leave selection first") }) {
                        com.purebrowser.ui.devtools.StorageTab(session, "https://example.test", state) { back ->
                            SideEffect { headerBack = back }
                        }
                    }
                }
            }
            fun subtree(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap { subtree(it) }
            fun row(value: String): SemanticsNode {
                val text = nodes().first { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == value } == true }
                return generateSequence(text) { it.parent }.first { it.config.contains(SemanticsActions.OnLongClick) }
            }
            fun selection(value: String) = subtree(row(value))
                .firstNotNullOf { it.config.getOrNull(SemanticsProperties.ToggleableState) }
            row("first-value").config[SemanticsActions.OnLongClick].action!!.invoke()
            frame()
            assertEquals(androidx.compose.ui.state.ToggleableState.On, selection("first-value"))
            assertEquals(androidx.compose.ui.state.ToggleableState.Off, selection("second-value"))
            headerBack!!.invoke()
            frame()
            assertEquals(Role.Button, row("first-value").config[SemanticsProperties.Role])
            row("second-value").config[SemanticsActions.OnLongClick].action!!.invoke()
            frame()
            assertEquals(androidx.compose.ui.state.ToggleableState.On, selection("second-value"))
            systemBack()
            frame()
            assertEquals(Role.Button, row("second-value").config[SemanticsProperties.Role])
        } finally {
            session.close()
            page.destroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun partialFailureCookieRefreshRetainsTheFailedRowAtItsNewIndex() = ui(width = 640, height = 1200) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val page = object : android.webkit.WebView(RuntimeEnvironment.getApplication()) {
            override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) = Unit
        }
        val session = com.purebrowser.devtools.DevToolsSession(page)
        try {
            session.onDocumentStarted("https://example.test")
            val attributes = mapOf("domain" to "example.test", "path" to "/")
            val gone = com.purebrowser.devtools.CookieRow("gone", "gone-value", attributes)
            val failed = com.purebrowser.devtools.CookieRow("failed", "failed-value", attributes)
            val replacement = com.purebrowser.devtools.CookieRow("replacement", "replacement-value", attributes)
            val state = com.purebrowser.ui.devtools.StorageTabState()
            fun show(cookies: List<com.purebrowser.devtools.CookieRow>) {
                state.cookies = com.purebrowser.devtools.CookieResult(
                    cookies, richAttributes = true, url = "https://example.test", documentId = session.documentId,
                )
            }
            show(listOf(gone, failed, replacement))
            state.loadedRequest = listOf(0, 0, session.documentId, "https://example.test", "")
            render {
                inSheet { com.purebrowser.ui.devtools.StorageTab(session, "https://example.test", state) }
            }
            fun subtree(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap { subtree(it) }
            fun row(value: String): SemanticsNode {
                val text = nodes().first { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == value } == true }
                return generateSequence(text) { it.parent }.first { it.config.contains(SemanticsActions.OnLongClick) }
            }
            fun selection(value: String) = subtree(row(value))
                .firstNotNullOf { it.config.getOrNull(SemanticsProperties.ToggleableState) }
            row("gone-value").config[SemanticsActions.OnLongClick].action!!.invoke()
            frame()
            row("failed-value").config[SemanticsActions.OnLongClick].action!!.invoke()
            frame()
            assertEquals(androidx.compose.ui.state.ToggleableState.On, selection("gone-value"))
            assertEquals(androidx.compose.ui.state.ToggleableState.On, selection("failed-value"))

            // The first selected removal succeeded and the second failed. The refreshed list
            // shifts the failed row from index 1 to 0 and puts an unselected row at index 1.
            show(listOf(failed, replacement))
            repeat(3) { frame() }
            assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "gone-value" } == true })
            assertEquals(androidx.compose.ui.state.ToggleableState.On, selection("failed-value"))
            assertEquals(androidx.compose.ui.state.ToggleableState.Off, selection("replacement-value"))
        } finally {
            session.close()
            page.destroy()
            Dispatchers.resetMain()
        }
    }

    @Test fun cookieDetailDistinguishesMissingAttributesFromWebViewCapability() {
        for (richAttributes in listOf(false, true)) ui(width = 640, height = 1200) {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val page = object : android.webkit.WebView(RuntimeEnvironment.getApplication()) {
                override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) = Unit
            }
            val session = com.purebrowser.devtools.DevToolsSession(page)
            try {
                session.onDocumentStarted("https://example.test")
                val cookie = com.purebrowser.devtools.CookieRow(
                    "sid", "value", mapOf("domain" to "example.test"),
                )
                val state = com.purebrowser.ui.devtools.StorageTabState().apply {
                    cookies = com.purebrowser.devtools.CookieResult(
                        listOf(cookie), richAttributes = richAttributes,
                        url = "https://example.test", documentId = session.documentId,
                    )
                    selectedCookie = cookie
                    loadedRequest = listOf(0, 0, session.documentId, "https://example.test", "")
                }
                render {
                    inSheet {
                        CompositionLocalProvider(com.purebrowser.ui.devtools.LocalDevToolsFeedback provides {}) {
                            com.purebrowser.ui.devtools.StorageTab(session, "https://example.test", state)
                        }
                    }
                }
                val specific = RuntimeEnvironment.getApplication().getString(R.string.dev_storage_cookie_not_removable)
                val capability = RuntimeEnvironment.getApplication().getString(R.string.dev_storage_cookie_fallback)
                fun hasText(text: String) = nodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
                }
                assertTrue("richAttributes=$richAttributes", hasText(if (richAttributes) specific else capability))
                assertFalse("richAttributes=$richAttributes", hasText(if (richAttributes) capability else specific))
            } finally {
                session.close()
                page.destroy()
                Dispatchers.resetMain()
            }
        }
    }

    private fun storagePaginationAfterSwitch(reloadAfterKeysChange: Boolean) {
        ui {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val callbacks = ArrayDeque<android.webkit.ValueCallback<String>>()
            val page = object : android.webkit.WebView(RuntimeEnvironment.getApplication()) {
                override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) {
                    if (callback != null) callbacks.add(callback)
                }
            }
            val session = com.purebrowser.devtools.DevToolsSession(page)
            val state = com.purebrowser.ui.devtools.StorageTabState()
            fun reply(name: String, token: String, next: Int? = null) {
                callbacks.removeFirst().onReceiveValue(org.json.JSONObject.quote(
                    """{"ok":true,"origin":"https://example.test","entries":[["$name","value",5]],"total":2,"nextOffset":$next,"keysToken":"$token"}"""))
            }
            fun click(text: Int) {
                val label = RuntimeEnvironment.getApplication().getString(text)
                val node = nodes().first { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true }
                generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                    .config[SemanticsActions.OnClick].action!!.invoke()
                frame()
            }
            fun awaitUi(condition: () -> Boolean) {
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!condition() && System.nanoTime() < deadline) { Thread.sleep(5); frame() }
                assertTrue("Expected storage request or result", condition())
                frame()
            }
            try {
                session.onDocumentStarted("https://example.test")
                render { com.purebrowser.ui.devtools.StorageTab(session, "https://example.test", state) }
                click(R.string.dev_storage_local)
                awaitUi { callbacks.isNotEmpty() }
                reply("local-first", "old", 1)
                awaitUi { state.snapshot?.entries?.firstOrNull()?.name == "local-first" }
                click(R.string.dev_storage_value_load_more)
                awaitUi { callbacks.isNotEmpty() }
                if (reloadAfterKeysChange) {
                    reply("local-next", "changed")
                    awaitUi { callbacks.isNotEmpty() }
                }
                val staleCallback = callbacks.removeFirst()
                click(R.string.dev_storage_session)
                awaitUi { callbacks.isNotEmpty() }
                reply("session-current", "session")
                awaitUi { state.snapshot?.entries?.firstOrNull()?.name == "session-current" }
                staleCallback.onReceiveValue(org.json.JSONObject.quote(if (reloadAfterKeysChange)
                    """{"ok":true,"origin":"https://example.test","entries":[["stale-local","value",5]],"total":1,"keysToken":"changed"}"""
                    else """{"ok":false,"error":"stale-error"}"""))
                // Parsing uses Dispatchers.Default; allow its result to reach the real Compose UI.
                repeat(30) { Thread.sleep(5); frame() }
                assertEquals("session-current", state.snapshot?.entries?.single()?.name)
                assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "session-current" } == true })
                assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "stale-error" } == true })
            } finally {
                session.close()
                page.destroy()
                Dispatchers.resetMain()
            }
        }
    }

    @Test fun feedbackUsesTheSystemReadingTimeForOrdinaryAndImportantResults() {
        for (important in listOf(false, true)) for (recommended in listOf(2_000L, 8_000L)) {
            val host = SnackbarHostState()
            var baseRequested = false
            val accessibility = object : AccessibilityManager {
                override fun calculateRecommendedTimeoutMillis(originalTimeoutMillis: Long,
                    containsIcons: Boolean, containsText: Boolean, containsControls: Boolean): Long {
                    if (originalTimeoutMillis == 2_000L) {
                        baseRequested = true
                        assertTrue(containsText)
                        assertFalse(containsControls)
                    }
                    return maxOf(originalTimeoutMillis, recommended)
                }
            }
            ui {
                render {
                    CompositionLocalProvider(LocalAccessibilityManager provides accessibility) {
                        SwipeDismissSnackbarHost(host)
                    }
                }
                scope.launch { host.showSnackbar(FeedbackMessage("Readable result", important = important)) }
                frame()
                assertNotNull(host.currentSnackbarData)
                advance(recommended - 100)
                assertNotNull("important=$important recommended=$recommended", host.currentSnackbarData)
                advance(200)
                assertNull(host.currentSnackbarData)
                assertTrue(baseRequested)
            }
        }
    }

    @Test fun ordinaryToastDismissesWhenOverlayOpensAndDoesNotReappearOnClose() = ui {
        val host = SnackbarHostState()
        val windows = SnackbarWindows(managedTimeout = true)
        var sheetMounted by mutableStateOf(false)
        render {
            CompositionLocalProvider(
                LocalSnackbarHostState provides host,
                LocalSnackbarWindows provides windows,
            ) {
                SnackbarAutoDismiss(host)
                SwipeDismissSnackbarHost(host)
                if (sheetMounted) {
                    val owner = rememberSnackbarWindow(visible = true, hostState = host)
                    CompositionLocalProvider(LocalSnackbarWindowOwner provides owner) {
                        SwipeDismissSnackbarHost(host)
                    }
                }
            }
        }
        scope.launch { host.showSnackbar(FeedbackMessage("Opened in background")) }
        frame()
        assertEquals("Opened in background", host.currentSnackbarData?.visuals?.message)
        // Opening a menu/sheet dismisses the lower window's transient toast.
        sheetMounted = true
        frame()
        assertNull(host.currentSnackbarData)
        // Closing the menu/sheet never replays the old toast on the Activity.
        sheetMounted = false
        frame()
        assertNull(host.currentSnackbarData)
    }

    @Test fun toastTriggeredWhileSheetExitsRendersOnceOnActivityWithoutBeingDismissed() = ui {
        val host = SnackbarHostState()
        val windows = SnackbarWindows(managedTimeout = true)
        var sheetMounted by mutableStateOf(true)
        var sheetExiting by mutableStateOf(false)
        render {
            CompositionLocalProvider(
                LocalSnackbarHostState provides host,
                LocalSnackbarWindows provides windows,
            ) {
                SnackbarAutoDismiss(host)
                SwipeDismissSnackbarHost(host)
                if (sheetMounted) {
                    val active = !sheetExiting
                    val owner = rememberSnackbarWindow(visible = active, hostState = host)
                    CompositionLocalProvider(
                        LocalSnackbarWindowOwner provides (if (active) owner else InactiveSnackbarOwner),
                    ) {
                        SwipeDismissSnackbarHost(host)
                    }
                }
            }
        }
        frame()
        // Menu action closes the sheet and emits a confirmation toast on the same turn.
        sheetExiting = true
        scope.launch { host.showSnackbar(FeedbackMessage("Incognito enabled")) }
        frame()
        assertEquals("Incognito enabled", host.currentSnackbarData?.visuals?.message)
        assertTrue(windows.shouldRender(null, host.currentSnackbarData))
        // Finishing the sheet hide animation keeps the Activity toast intact until its 2 s timeout.
        sheetMounted = false
        frame()
        assertEquals("Incognito enabled", host.currentSnackbarData?.visuals?.message)
        advance(1_900)
        assertNotNull(host.currentSnackbarData)
        advance(200)
        assertNull(host.currentSnackbarData)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun dismissThresholdPreviewDoesNotDetachSnackbarUntilSheetIsActuallyHidden() = ui {
        val host = SnackbarHostState()
        val windows = SnackbarWindows(managedTimeout = true)
        var currentValue by mutableStateOf(SheetValue.Expanded)
        var targetValue by mutableStateOf(SheetValue.Expanded)
        var ownerRef: Any? = null
        render {
            CompositionLocalProvider(LocalSnackbarHostState provides host, LocalSnackbarWindows provides windows) {
                SnackbarAutoDismiss(host)
                val active = sheetOwnsSnackbar(true, currentValue, targetValue)
                val owner = rememberSnackbarWindow(visible = active, hostState = host)
                ownerRef = owner
                CompositionLocalProvider(LocalSnackbarWindowOwner provides
                    (if (active) owner else InactiveSnackbarOwner)) {
                    SwipeDismissSnackbarHost(host)
                }
            }
        }
        scope.launch { host.showSnackbar(FeedbackMessage("Sheet result", important = true)) }
        frame()
        targetValue = SheetValue.Hidden
        frame()
        assertTrue(windows.shouldRender(ownerRef, host.currentSnackbarData))
        assertNotNull(host.currentSnackbarData)
        targetValue = SheetValue.Expanded
        frame()
        assertTrue(windows.shouldRender(ownerRef, host.currentSnackbarData))
        targetValue = SheetValue.Hidden
        currentValue = SheetValue.Hidden
        frame()
        assertTrue(windows.isTop(null))
        assertNotNull(host.currentSnackbarData)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun browserSheetWindowDragPastThresholdAndBackKeepsSnackbarOwnership() = ui(width = 360, height = 640) {
        val host = SnackbarHostState()
        val windows = SnackbarWindows(managedTimeout = true)
        var sheetStateRef: androidx.compose.material3.SheetState? = null
        var sheetOpen by mutableStateOf(true)
        render {
            CompositionLocalProvider(
                LocalSnackbarHostState provides host,
                LocalSnackbarWindows provides windows,
            ) {
                SnackbarAutoDismiss(host)
                SwipeDismissSnackbarHost(host)
                if (sheetOpen) {
                    val sheetState = androidx.compose.material3.rememberBottomSheetState(
                        initialValue = SheetValue.Expanded,
                        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                    )
                    sheetStateRef = sheetState
                    BrowserSheetWindow(
                        sheetState = sheetState,
                        chrome = SheetChrome(
                            maxWidth = 640.dp,
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            gestures = true,
                            dismissEnabled = true,
                        ),
                        onDismissRequest = { sheetOpen = false },
                    ) {
                        androidx.compose.foundation.layout.Box(
                            Modifier.fillMaxWidth().height(360.dp),
                        ) {
                            androidx.compose.material3.Text(
                                "Sheet content",
                                modifier = Modifier.testTag("sheet_drag_body"),
                            )
                            SheetSnackbar()
                        }
                    }
                }
            }
        }
        repeat(10) { advance(16) }
        val sheetState = requireNotNull(sheetStateRef)
        assertEquals(SheetValue.Expanded, sheetState.currentValue)

        scope.launch { host.showSnackbar(FeedbackMessage("Sheet ordinary", important = false)) }
        repeat(4) { advance(16) }
        assertEquals("Sheet ordinary", host.currentSnackbarData?.visuals?.message)

        val dialogView = android.view.inspector.WindowInspector.getGlobalWindowViews().first {
            it.isAttachedToWindow && it !== view.rootView
        }
        fun dialogNodes(): List<SemanticsNode> {
            val result = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) { result += node; node.children.forEach(::collect) }
            fun walk(target: View) {
                if (target is ViewRootForTest) collect(target.semanticsOwner.unmergedRootSemanticsNode)
                if (target is android.view.ViewGroup) for (i in 0 until target.childCount) walk(target.getChildAt(i))
            }
            walk(dialogView)
            return result
        }
        fun hasSnackbarText(list: List<SemanticsNode>) = list.any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Sheet ordinary" } == true
        }
        assertTrue("Snackbar must render inside the sheet window before drag", hasSnackbarText(dialogNodes()))

        val bodyNode = dialogNodes().first {
            it.config.getOrNull(SemanticsProperties.TestTag) == "sheet_drag_body"
        }
        val startX = bodyNode.boundsInWindow.center.x.coerceAtLeast(180f)
        val startY = bodyNode.boundsInWindow.top + 24f
        val downTime = android.os.SystemClock.uptimeMillis()
        var eventTime = downTime
        fun sendTouch(action: Int, y: Float) {
            eventTime += 16L
            val ev = android.view.MotionEvent.obtain(downTime, eventTime, action, startX, y, 0)
            try {
                dialogView.dispatchTouchEvent(ev)
            } finally {
                ev.recycle()
            }
            advance(16)
        }

        // Drag down past the dismiss threshold until targetValue flips to Hidden while currentValue is still Expanded.
        sendTouch(android.view.MotionEvent.ACTION_DOWN, startY)
        var y = startY
        var crossedThreshold = false
        for (step in 1..20) {
            y += 20f
            sendTouch(android.view.MotionEvent.ACTION_MOVE, y)
            if (sheetState.targetValue == SheetValue.Hidden && sheetState.currentValue == SheetValue.Expanded) {
                crossedThreshold = true
                break
            }
        }
        assertTrue(
            "Expected drag to cross dismiss threshold (current=${sheetState.currentValue}, target=${sheetState.targetValue})",
            crossedThreshold,
        )
        // Ordinary snackbar must NOT be dismissed or lose sheet ownership during preview.
        assertEquals("Sheet ordinary", host.currentSnackbarData?.visuals?.message)
        assertTrue("Snackbar must remain owned by the sheet window past threshold", hasSnackbarText(dialogNodes()))

        // Drag back above threshold without releasing.
        var returned = false
        while (y > startY) {
            y = (y - 20f).coerceAtLeast(startY)
            sendTouch(android.view.MotionEvent.ACTION_MOVE, y)
            if (sheetState.targetValue == SheetValue.Expanded) returned = true
        }
        assertTrue("Expected dragging back to return targetValue to Expanded", returned)
        sendTouch(android.view.MotionEvent.ACTION_UP, startY)
        repeat(20) { advance(16) }

        assertEquals(SheetValue.Expanded, sheetState.currentValue)
        assertEquals("Sheet ordinary", host.currentSnackbarData?.visuals?.message)
        assertTrue("Snackbar must remain visible inside the sheet window after spring-back", hasSnackbarText(dialogNodes()))
    }

    @Test fun ordinaryToastInsideSheetDismissesOnSheetCloseWhileUndoPreservesRemainingTime() = ui {
        val host = SnackbarHostState()
        val windows = SnackbarWindows(managedTimeout = true)
        var sheetMounted by mutableStateOf(true)
        var sheetExiting by mutableStateOf(false)
        var sheetOwnerRef: Any? = null
        render {
            CompositionLocalProvider(
                LocalSnackbarHostState provides host,
                LocalSnackbarWindows provides windows,
            ) {
                SnackbarAutoDismiss(host)
                SwipeDismissSnackbarHost(host)
                if (sheetMounted) {
                    val active = !sheetExiting
                    val owner = rememberSnackbarWindow(visible = active, hostState = host)
                    sheetOwnerRef = owner
                    CompositionLocalProvider(
                        LocalSnackbarWindowOwner provides (if (active) owner else InactiveSnackbarOwner),
                    ) {
                        SwipeDismissSnackbarHost(host)
                    }
                }
            }
        }
        frame()
        // 1. Ordinary toast shown inside the sheet is dismissed when the sheet closes.
        scope.launch { host.showSnackbar(FeedbackMessage("Tab pinned")) }
        frame()
        assertEquals("Tab pinned", host.currentSnackbarData?.visuals?.message)
        assertTrue(windows.shouldRender(sheetOwnerRef, host.currentSnackbarData))
        sheetExiting = true
        frame()
        assertNull(host.currentSnackbarData)
        sheetMounted = false
        frame()
        assertNull(host.currentSnackbarData)

        // 2. Action (Undo) toast shown inside a sheet hands off to Activity without resetting 10 s timer.
        sheetExiting = false
        sheetMounted = true
        frame()
        scope.launch { host.showSnackbar(FeedbackMessage("Bookmark removed", actionLabel = "Undo")) }
        frame()
        assertEquals("Bookmark removed", host.currentSnackbarData?.visuals?.message)
        advance(3_000)
        sheetExiting = true
        frame()
        sheetMounted = false
        frame()
        assertEquals("Bookmark removed", host.currentSnackbarData?.visuals?.message)
        assertTrue(windows.shouldRender(null, host.currentSnackbarData))
        advance(6_900)
        assertNotNull(host.currentSnackbarData)
        advance(200)
        assertNull(host.currentSnackbarData)
    }

    @Test fun actionSnackbarOnActivityHandsOffToOverlayAndBackWithoutResettingTimer() = ui {
        val host = SnackbarHostState()
        val windows = SnackbarWindows(managedTimeout = true)
        var sheetMounted by mutableStateOf(false)
        var sheetOwnerRef: Any? = null
        render {
            CompositionLocalProvider(
                LocalSnackbarHostState provides host,
                LocalSnackbarWindows provides windows,
            ) {
                SnackbarAutoDismiss(host)
                // Mirror MainActivity's `suppressSnackbar` when a sheet covers BrowserScreen.
                if (!sheetMounted) SwipeDismissSnackbarHost(host)
                if (sheetMounted) {
                    val owner = rememberSnackbarWindow(visible = true, hostState = host)
                    sheetOwnerRef = owner
                    CompositionLocalProvider(LocalSnackbarWindowOwner provides owner) {
                        SwipeDismissSnackbarHost(host)
                    }
                }
            }
        }
        scope.launch { host.showSnackbar(FeedbackMessage("Tab closed", actionLabel = "Undo")) }
        frame()
        assertTrue(windows.shouldRender(null, host.currentSnackbarData))
        advance(2_000)
        // Opening a sheet hands the Undo snackbar to the topmost sheet so it stays visible and
        // interactive above the sheet/scrim instead of disappearing behind suppressSnackbar.
        sheetMounted = true
        frame()
        assertEquals("Tab closed", host.currentSnackbarData?.visuals?.message)
        assertFalse(windows.shouldRender(null, host.currentSnackbarData))
        assertTrue(windows.shouldRender(sheetOwnerRef, host.currentSnackbarData))
        advance(3_000)
        sheetMounted = false
        frame()
        assertEquals("Tab closed", host.currentSnackbarData?.visuals?.message)
        assertTrue(windows.shouldRender(null, host.currentSnackbarData))
        // Total elapsed: 5,000 ms; must expire at 10,000 ms total, not reset.
        advance(4_900)
        assertNotNull(host.currentSnackbarData)
        advance(200)
        assertNull(host.currentSnackbarData)
    }

    @Test fun enabledTranslationChoicesShowKeyboardFocusRings() = ui(360, 900) {
        val keyboard = object : androidx.compose.ui.input.InputModeManager {
            override val inputMode = androidx.compose.ui.input.InputMode.Keyboard
            override fun requestInputMode(inputMode: androidx.compose.ui.input.InputMode) = true
        }
        val window = object : WindowInfo { override val isWindowFocused = true }
        var focusColor = 0
        render { CompositionLocalProvider(LocalInputModeManager provides keyboard, LocalWindowInfo provides window) {
            focusColor = MaterialTheme.colorScheme.primary.toArgb()
            inSheet {
                com.purebrowser.ui.translate.TranslationSheet(
                    mode = com.purebrowser.ui.translate.TranslationSheetMode.PAGE,
                    settings = com.purebrowser.translate.TranslationSettings(),
                    busy = false, progress = 0, pageTranslated = false, pageActive = false, error = null,
                    onSettingsChange = {}, onTranslatePage = { false }, onRestorePage = {},
                    onCancel = {}, onDismiss = {}, onTranslated = {},
                )
            }
        } }
        repeat(20) { advance(16) }
        val context = RuntimeEnvironment.getApplication()
        for (label in listOf(R.string.translate_provider, R.string.translate_source, R.string.translate_target)) {
            val text = context.getString(label)
            fun choice(): SemanticsNode {
                val node = nodes().first { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }
                return generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.RequestFocus) }
            }
            assertTrue(choice().config[SemanticsActions.RequestFocus].action!!.invoke())
            repeat(3) { advance(16) }
            val focused = choice()
            assertTrue(focused.config[SemanticsProperties.Focused])
            val bounds = focused.boundsInRoot
            assertEquals("Visible keyboard focus for $text", focusColor,
                pixel(bounds.left.toInt() - 3, bounds.center.y.toInt()))
        }
    }

    @Test fun activeTranslationChoicesHaveNoClickOrFocusActions() = ui(360, 900) {
        render { inSheet {
            com.purebrowser.ui.translate.TranslationSheet(
                mode = com.purebrowser.ui.translate.TranslationSheetMode.PAGE,
                settings = com.purebrowser.translate.TranslationSettings(),
                busy = false, progress = 100, pageTranslated = true, pageActive = true, error = null,
                onSettingsChange = {}, onTranslatePage = { false }, onRestorePage = {},
                onCancel = {}, onDismiss = {}, onTranslated = {},
            )
        } }
        val context = RuntimeEnvironment.getApplication()
        for (label in listOf(R.string.translate_provider, R.string.translate_source, R.string.translate_target)) {
            val text = context.getString(label)
            val node = nodes().first { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }
            val ancestors = generateSequence(node) { it.parent }.toList()
            assertTrue(ancestors.any { it.config.contains(SemanticsProperties.Disabled) })
            assertFalse(ancestors.any { it.config.contains(SemanticsActions.OnClick) || it.config.contains(SemanticsActions.RequestFocus) })
        }
    }

    @Test @Config(qualifiers = "en-w640dp-h360dp-mdpi")
    fun englishDownloadSelectionFitsPhonesAndShortLandscape() = checkDownloadSelection()

    @Test @Config(qualifiers = "zh-rCN-w640dp-h360dp-mdpi")
    fun chineseDownloadSelectionFitsPhonesAndShortLandscape() = checkDownloadSelection()

    private fun checkDownloadSelection() {
        val context = RuntimeEnvironment.getApplication()
        val rows = (1..10).map { id ->
            DownloadItem(id.toLong(), "$id.bin", "", if (id == 1) DownloadStatus.QUEUED else DownloadStatus.PAUSED,
                canPause = true)
        }
        for (scale in listOf(1.5f, 2f)) {
            for ((width, height) in listOf(320 to 720, 360 to 720, 411 to 720, 640 to 320)) ui(width, height) {
                var paused = emptyList<Long>()
                var retried = emptyList<Long>()
                render { inSheet {
                    CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                        DownloadsSheet(rows, {}, onPauseDownload = { paused = it }, onRetryDownload = { retried = it })
                    }
                } }
                fun scroll(index: Int) {
                    val list = nodes().single { it.config.contains(SemanticsActions.ScrollToIndex) }
                    assertTrue(list.boundsInRoot.height >= 48f)
                    assertTrue(list.config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
                    repeat(3) { advance(16) }
                }
                fun text(label: String): SemanticsNode = nodes().first { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                }
                fun row(id: Int): SemanticsNode {
                    val name = text("$id.bin")
                    assertTrue("Row $id hidden at $width × $height × $scale", name.boundsInRoot.height > 0f)
                    return generateSequence(name) { it.parent }.first { it.config.contains(SemanticsActions.OnLongClick) }
                }
                // Short windows have one extra list item containing the search and filter controls.
                val offset = if (height == 320) 1 else 0
                scroll(offset)
                assertTrue(row(1).config[SemanticsActions.OnLongClick].action!!.invoke())
                frame()
                scroll(offset + 1)
                assertTrue(row(2).config[SemanticsActions.OnClick].action!!.invoke())
                frame()
                scroll(0)
                val labels = listOf(R.string.ui_download_manager, R.string.download_pause, R.string.ui_retry, R.string.cd_delete)
                val occupied = mutableListOf<androidx.compose.ui.geometry.Rect>()
                for (id in labels) {
                    val label = context.getString(id)
                    val node = text(label)
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                    val layout = layouts.single()
                    val info = "$label at $width × $height × $scale, text=${layout.size} " +
                        "paragraph=${layout.multiParagraph.width} × ${layout.multiParagraph.height}, visible=${node.boundsInRoot}"
                    // The paragraph can use the full FlowRow width. Check actual glyphs against
                    // the measured label, including its last line and the viewport clip.
                    assertFalse(info, layout.didOverflowHeight)
                    assertEquals(label.length, layout.getLineEnd(layout.lineCount - 1))
                    repeat(layout.lineCount) { line ->
                        assertFalse(info, layout.isLineEllipsized(line))
                        assertTrue(info, layout.getLineLeft(line) >= -1f)
                        assertTrue(info, layout.getLineRight(line) <= layout.size.width + 1f)
                    }
                    assertTrue(info, node.boundsInRoot.width >= layout.size.width && layout.size.width > 0)
                    assertTrue(info, node.boundsInRoot.height >= layout.size.height)
                    if (id == R.string.ui_download_manager) {
                        occupied.add(node.boundsInRoot)
                        continue
                    }
                    val action = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                    val bounds = action.touchBoundsInRoot
                    assertTrue(info, bounds.width >= 48f && bounds.height >= 48f)
                    assertTrue(info, bounds.left >= 0f && bounds.right <= width && bounds.top >= 0f && bounds.bottom <= height)
                    assertFalse("$info, button=$bounds, prior=$occupied", occupied.any { it.overlaps(bounds) })
                    occupied.add(bounds)
                    if (id != R.string.cd_delete) assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
                }
                assertEquals(listOf(1L), paused)
                assertEquals(listOf(2L), retried)
            }
        }
    }

    @Test fun anUnresumablePausedRowDoesNotPromiseToResume() = ui {
        val row = DownloadItem(1L, "file.bin", "", DownloadStatus.PAUSED, progress = 42, canResume = false)
        render { inSheet { DownloadsSheet(listOf(row), {}) } }
        val context = RuntimeEnvironment.getApplication()
        val text = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        assertTrue(context.getString(R.string.download_paused_unavailable, 42) in text)
        assertFalse(context.getString(R.string.ui_download_interrupted_retry_available, 42) in text)
    }

    @Test fun notificationFocusStillReachesTheDownloadItPointsAt() = ui {
        var consumed = false
        val downloads = (1..12).map { DownloadItem(it.toLong(), "file-$it.bin", "https://example.test/$it", DownloadStatus.COMPLETED) }
        render { inSheet { DownloadsSheet(downloads, {}, focusedId = 10, onFocusConsumed = { consumed = true }) } }
        frame()
        assertTrue(consumed)
        val target = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "file-10.bin" } == true }
        assertTrue(target.boundsInRoot.height > 0f)
        assertTrue(nodes().none { node -> node.boundsInRoot.height > 0f && node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "file-9.bin" } == true })
    }

    @Test fun recoverySettingsActionUsesTheSettingsCallbackOnlyWhenAvailable() {
        val context = RuntimeEnvironment.getApplication()
        for (available in listOf(true, false)) ui(360, 900) {
            val web = android.webkit.WebView(context)
            val state = BrowserState().apply {
                onPageStarted("https://example.test/failed")
                onPageError()
                pageFailure = com.purebrowser.core.PageFailure(currentUrl, com.purebrowser.core.PageFailureKind.NETWORK, "Connection failed")
            }
            var settingsCalls = 0
            var securityCalls = 0
            try {
                render {
                    BrowserScreen(
                        state = state,
                        webView = web,
                        navigation = BrowserNavigationActions(
                            onSecurityClick = { securityCalls++ },
                            onOpenSiteSettings = if (available) ({ settingsCalls++ }) else null,
                        ),
                    )
                }
                val entries = nodes().filter { node -> node.config.getOrNull(SemanticsProperties.Text)?.any {
                    it.text == context.getString(R.string.site_settings)
                } == true }
                assertEquals(if (available) 1 else 0, entries.size)
                if (available) {
                    val action = generateSequence(entries.single()) { it.parent }
                        .first { it.config.contains(SemanticsActions.OnClick) }
                    assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
                }
                assertEquals(if (available) 1 else 0, settingsCalls)
                assertEquals(0, securityCalls)
            } finally { web.destroy() }
        }
    }

    @Test fun castAvoidsTheMeasuredTranslationBarAtLargeText() = ui(width = 320) {
        val context = RuntimeEnvironment.getApplication()
        val web = android.webkit.WebView(context)
        var stopped = false
        try {
            render {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                    BrowserScreen(
                        state = BrowserState(),
                        webView = web,
                        pageTools = BrowserPageToolsConfig(
                            translationVisible = true,
                            translationTranslating = true,
                            mediaCount = 1,
                            onStopTranslation = { stopped = true },
                        ),
                    )
                }
            }
            repeat(30) { advance(16) }
            val all = nodes()
            fun action(node: SemanticsNode) = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            val bar = action(all.single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == context.getString(R.string.translate_stop) } == true })
            val cast = action(all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.cast_detected_sources, 1)) == true })
            assertTrue("cast=${cast.touchBoundsInRoot}, translation=${bar.touchBoundsInRoot}",
                cast.touchBoundsInRoot.bottom <= bar.touchBoundsInRoot.top)
            assertTrue("translation=${bar.touchBoundsInRoot}",
                bar.touchBoundsInRoot.left >= 0 && bar.touchBoundsInRoot.right <= 320)
            assertTrue(bar.touchBoundsInRoot.height >= 48)
            bar.config[SemanticsActions.OnClick].action!!.invoke()
            assertTrue(stopped)
        } finally { web.destroy() }
    }

    @Test fun menuTitlesDoNotMoveActionsOrGrowTheSummaryAtLargeText() {
        val context = RuntimeEnvironment.getApplication()
        val longTitle = "A long webpage title that must be ellipsized without moving the menu actions ".repeat(4)
        for (host in listOf("example.com", "a-very-long-subdomain.with-a-long-website-name.example.com"))
        for (width in listOf(320, 360, 390, 412)) for (scale in listOf(1f, 1.1f, 2f)) ui(width, 900) {
            var title by mutableStateOf("Short title")
            render {
                inSheet { CompositionLocalProvider(LocalDensity provides Density(1f, scale)) { Menu(title, host = host) } }
            }
            repeat(20) { advance(16) }
            fun titleNode() = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == title } == true }
            fun actions() = listOf(R.string.menu_add_bookmark, R.string.menu_share_page, R.string.menu_page_qr).map { label ->
                val icon = nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(label)) == true }
                generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            }
            val shortTitle = titleNode().boundsInRoot
            val shortActions = actions().map { it.touchBoundsInRoot }
            title = longTitle
            repeat(20) { advance(16) }
            val longNode = titleNode()
            val layouts = mutableListOf<TextLayoutResult>()
            longNode.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            assertEquals(1, layouts.single().lineCount)
            assertTrue(layouts.single().isLineEllipsized(0))
            val hostNode = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == host } == true }
            val hostLayouts = mutableListOf<TextLayoutResult>()
            hostNode.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(hostLayouts)
            assertEquals("Host must remain one line at $width dp / $scale font", 1, hostLayouts.single().lineCount)
            assertEquals(shortTitle.height, longNode.boundsInRoot.height, .01f)
            assertEquals(shortActions, actions().map { it.touchBoundsInRoot })
            actions().forEach {
                val rect = it.touchBoundsInRoot
                assertTrue(rect.width >= 48 && rect.height >= 48 && rect.left >= 0 && rect.right <= width)
            }
            assertTrue("Menu actions moved below the identity at $width dp / $scale font / $host",
                shortActions.first().top < shortTitle.bottom && shortActions.first().bottom > shortTitle.top)
        }
    }

    @Test fun activeTranslationHighlightsWithoutBecomingAToggleOrHighlightingCast() = ui(360, 900) {
        val context = RuntimeEnvironment.getApplication()
        var active by mutableStateOf(false)
        var opened = 0
        var onColor = 0
        var offColor = 0
        render {
            onColor = MaterialTheme.colorScheme.primaryContainer.toArgb()
            offColor = MaterialTheme.colorScheme.surfaceContainerHigh.toArgb()
            inSheet { Menu("Page", active) { opened++ } }
        }
        fun tile(label: Int): SemanticsNode {
            val text = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == context.getString(label) } == true }
            return generateSequence(text) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
        }
        for (value in listOf(false, true, false)) {
            active = value
            repeat(20) { advance(16) }
            val translation = tile(R.string.menu_translate)
            assertEquals(Role.Button, translation.config[SemanticsProperties.Role])
            assertFalse(translation.config.contains(SemanticsProperties.ToggleableState))
            assertEquals(if (active) context.getString(R.string.menu_translation_active) else null,
                translation.config.getOrNull(SemanticsProperties.StateDescription))
            val bounds = translation.boundsInRoot
            assertEquals(if (active) onColor else offColor, pixel(bounds.left.toInt() + 5, bounds.center.y.toInt()))
            val cast = tile(R.string.menu_cast).boundsInRoot
            assertEquals(offColor, pixel(cast.left.toInt() + 5, cast.center.y.toInt()))
            val label = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == context.getString(R.string.menu_translate) } == true }
            val layouts = mutableListOf<TextLayoutResult>()
            label.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            assertEquals(if (active) FontWeight.SemiBold else FontWeight.Medium, layouts.single().layoutInput.style.fontWeight)
            assertTrue(translation.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(value, active)
        }
        assertEquals(3, opened)
    }

    @Test fun openTabsSheetRendersDelayedFaviconOnSelectedCardWithoutMonogramSemantics() = ui(360, 720) {
        val tab = com.purebrowser.tabs.TabState("a", title = "Docs", url = "https://example.com")
        var revision by mutableIntStateOf(0)
        val iconColor = 0xFF00C853.toInt()
        val favicon = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(iconColor)
        }
        try {
            render {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    inSheet {
                        com.purebrowser.ui.menu.TabsSheet(
                            listOf(tab), 0, false, {}, {}, {}, {}, {}, revision = revision,
                        )
                    }
                }
            }
            fun greenPixelsInHeader(card: androidx.compose.ui.geometry.Rect): Int {
                var count = 0
                val left = card.left.toInt().coerceIn(0, 359)
                val right = card.right.toInt().coerceIn(0, 360)
                val top = card.top.toInt().coerceIn(0, 719)
                val bottom = (card.top.toInt() + 56).coerceIn(0, 720)
                for (y in top until bottom) for (x in left until right) {
                    if (pixel(x, y) == iconColor) count++
                }
                return count
            }
            val before = nodes()
            val selectedCard = before.single { it.config.getOrNull(SemanticsProperties.Selected) == true }
            assertEquals(0, greenPixelsInHeader(selectedCard.boundsInRoot))
            assertTrue(before.none { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "E" } == true
            })

            tab.favicon = favicon
            revision++
            frame()
            val after = nodes()
            val updatedCard = after.single { it.config.getOrNull(SemanticsProperties.Selected) == true }
            assertTrue("Delayed favicon must draw inside selected card header",
                greenPixelsInHeader(updatedCard.boundsInRoot) >= 100)
        } finally {
            favicon.recycle()
        }
    }

    @Test fun largeTextTwoRowDockDisablesActionsDuringEditTransition() = ui(320, 320) {
        val context = RuntimeEnvironment.getApplication()
        var editing by mutableStateOf(false)
        var backClicks = 0
        render {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                CombinedBrowserToolbar(true, true, { backClicks++ }, {}, {}, {}, {}, 1, {}, isEditing = editing) {
                    androidx.compose.material3.Text("Address",
                        androidx.compose.ui.Modifier.fillMaxWidth().height(48.dp))
                }
            }
        }
        val actionLabels = listOf(
            context.getString(R.string.cd_back),
            context.getString(R.string.cd_forward),
            context.getString(R.string.cd_home),
            context.getString(R.string.tabs_count, 1),
            context.getString(R.string.cd_menu),
        )
        fun addressBounds(tree: List<SemanticsNode>) =
            tree.single { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "Address" }.boundsInRoot
        fun hasAnyAction(tree: List<SemanticsNode>) = actionLabels.any { label ->
            tree.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
        }

        val resting = mergedNodes()
        assertTrue(actionLabels.all { label ->
            resting.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
        })
        val backBounds = resting.single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.cd_back)) == true
        }.boundsInRoot
        assertEquals(8f, addressBounds(resting).left, 0.5f)
        assertEquals(312f, addressBounds(resting).right, 0.5f)

        editing = true
        repeat(3) { advance(16) }
        val collapsing = mergedNodes()
        assertFalse("Actions must clear merged semantics while folding", hasAnyAction(collapsing))
        assertTrue("Side padding transitions smoothly: ${addressBounds(collapsing).left}",
            addressBounds(collapsing).left in 8.5f..17.9f)
        tap(backBounds.center.x, backBounds.center.y)
        assertEquals("Transitioning buttons must not accept taps", 0, backClicks)

        repeat(20) { advance(16) }
        val folded = mergedNodes()
        assertFalse(hasAnyAction(folded))
        assertEquals(18f, addressBounds(folded).left, 0.5f)
        assertEquals(302f, addressBounds(folded).right, 0.5f)

        editing = false
        repeat(3) { advance(16) }
        val expanding = mergedNodes()
        assertFalse("Actions remain non-interactive until settled", hasAnyAction(expanding))
        tap(backBounds.center.x, backBounds.center.y)
        assertEquals(0, backClicks)

        repeat(20) { advance(16) }
        val restored = mergedNodes()
        assertTrue(actionLabels.all { label ->
            restored.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
        })
        assertEquals(8f, addressBounds(restored).left, 0.5f)
        assertEquals(312f, addressBounds(restored).right, 0.5f)
        tap(backBounds.center.x, backBounds.center.y)
        assertEquals(1, backClicks)
    }

    @Composable
    private fun Menu(title: String, translated: Boolean = false, host: String = "example.com", onTranslation: () -> Unit = {}) {
        MenuSheet(isIncognito = false, isFilterEnabled = true, globalFilterEnabled = true,
            blockedCount = 0, mediaCount = 1, hasCastSession = true, isDesktopMode = false,
            isBrowserFullscreen = false, isCurrentPageBookmarked = false, canUsePageActions = true,
            onShowSiteInfo = {}, onToggleIncognito = {}, onToggleFilter = {}, onToggleDesktopMode = {},
            onToggleBrowserFullscreen = {}, onOpenFind = {}, onOpenTranslation = onTranslation,
            onOpenMedia = {}, onOpenBookmarks = {}, onOpenHistory = {}, onOpenDownloads = {},
            onOpenSettings = {}, onToggleBookmark = {}, onExit = {}, onDismiss = {},
            siteTitle = title, siteUrl = "https://$host", siteHost = host, isTranslateActive = translated)
    }

    /** Supply the mounted sheet host; measurement and scroll actions still use production UI. */
    @Composable
    private fun inSheet(content: @Composable () -> Unit) {
        val chrome = remember { SheetChromeState() }
        val host = remember(chrome) { SheetHost(chrome, 0L) }
        CompositionLocalProvider(LocalSheetHost provides host, content = content)
    }

    private fun ui(width: Int = 640, height: Int = 360, check: Ui.() -> Unit) {
        val fixture = Ui(width, height)
        try { fixture.check() } finally { fixture.close() }
    }

    /** A controlled Compose clock lets tests exercise the actual host and scroll state. */
    private class Ui(private val width: Int, private val height: Int) {
        private val scheduler = TestCoroutineScheduler()
        private val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler) + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(activity.get())
        private val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
        }
        fun render(content: @Composable () -> Unit) {
            view.setContent { PureBrowserTheme { content() } }
            activity.get().setContentView(view)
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
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
        }
        fun systemBack() = activity.get().onBackPressedDispatcher.onBackPressed()
        fun advance(millis: Long) { scheduler.advanceTimeBy(millis); frame() }
        fun nodes(): List<SemanticsNode> {
            view.draw(android.graphics.Canvas(bitmap))
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            return all((view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
        }
        fun mergedNodes(): List<SemanticsNode> {
            view.draw(android.graphics.Canvas(bitmap))
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            return all((view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode)
        }
        fun tap(x: Float, y: Float) {
            val down = android.os.SystemClock.uptimeMillis()
            val downEvent = android.view.MotionEvent.obtain(down, down, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
            val upEvent = android.view.MotionEvent.obtain(down, down + 16, android.view.MotionEvent.ACTION_UP, x, y, 0)
            try {
                view.dispatchTouchEvent(downEvent)
                view.dispatchTouchEvent(upEvent)
            } finally {
                downEvent.recycle()
                upEvent.recycle()
            }
            frame()
        }
        fun pixel(x: Int, y: Int): Int = bitmap.getPixel(x, y)
        fun close() {
            view.disposeComposition()
            bitmap.recycle()
            recomposer.cancel()
            scope.cancel()
            scheduler.runCurrent()
            activity.pause().stop().destroy()
        }
    }
}
