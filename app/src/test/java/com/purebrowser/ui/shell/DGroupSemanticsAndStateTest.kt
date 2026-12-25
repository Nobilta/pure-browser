package com.purebrowser.ui.shell

import android.app.Application
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import com.purebrowser.R
import com.purebrowser.data.BookmarkManager
import com.purebrowser.home.HomeShortcut
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.ClearDataType
import com.purebrowser.search.SearchEngine
import com.purebrowser.ui.home.HomeDashboard
import com.purebrowser.ui.home.HomeShortcutIcon
import com.purebrowser.ui.library.BookmarkLibrary
import com.purebrowser.ui.library.BookmarksSheet
import com.purebrowser.ui.settings.SearchEngineSettings
import com.purebrowser.ui.theme.PureBrowserTheme
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Host Activity that rebuilds its ComposeView with a fresh Recomposer on real Activity recreation,
 * keeping `rememberSaveable` connected to ComponentActivity's SavedStateRegistry.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DGroupStateHostActivity : ComponentActivity() {
    companion object {
        var content: (@Composable () -> Unit)? by mutableStateOf(null)
    }

    private var scheduler: TestCoroutineScheduler? = null
    private var clock: BroadcastFrameClock? = null
    private var scope: CoroutineScope? = null
    private var recomposer: Recomposer? = null
    private val errors = mutableListOf<Throwable>()
    var view: ComposeView? = null
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    /** Mount Compose after Activity is RESUMED (both initially and after a real recreate()). */
    fun startCompose() {
        val s = TestCoroutineScheduler()
        val c = BroadcastFrameClock()
        val sc = CoroutineScope(SupervisorJob() + StandardTestDispatcher(s) + c +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e -> errors += e })
        scheduler = s
        clock = c
        scope = sc
        val r = Recomposer(sc.coroutineContext)
        recomposer = r
        sc.launch { r.runRecomposeAndApplyChanges() }
        val v = ComposeView(this)
        v.setParentCompositionContext(r)
        v.setContent {
            PureBrowserTheme {
                val chrome = remember { SheetChromeState() }
                val host = remember(chrome) { SheetHost(chrome, 1L) }
                val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
                CompositionLocalProvider(
                    LocalSnackbarHostState provides snackbar,
                    LocalSnackbarWindows provides SnackbarWindows(),
                    LocalSheetHost provides host,
                ) {
                    Box(Modifier.fillMaxSize()) { content?.invoke() }
                }
            }
        }
        setContentView(v)
        view = v
        pump()
    }

    fun pump() {
        val s = scheduler ?: return
        val c = clock ?: return
        val v = view ?: return
        s.advanceTimeBy(16)
        s.runCurrent()
        Snapshot.sendApplyNotifications()
        s.runCurrent()
        c.sendFrame(s.currentTime * 1_000_000L)
        s.runCurrent()
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idle()
        val w = View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY)
        val h = View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY)
        repeat(4) {
            v.forceLayout()
            v.measure(w, h)
            v.layout(0, 0, 360, 900)
            val acv = v.getChildAt(0)
            if (acv != null) {
                val cls = acv.javaClass
                val measureNow = cls.getMethod("measureAndLayout", Boolean::class.javaPrimitiveType)
                val pending = cls.getMethod("getHasPendingMeasureOrLayout")
                repeat(12) {
                    measureNow.invoke(acv, true)
                    Snapshot.sendApplyNotifications()
                    s.runCurrent()
                    if (pending.invoke(acv) != true) return@repeat
                }
            }
            Snapshot.sendApplyNotifications()
            s.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
        }
        if (errors.isNotEmpty()) throw AssertionError("Recomposer/scope errors", errors.first())
    }

    fun disposeForTest() {
        view?.disposeComposition()
        view = null
        recomposer?.cancel()
        scope?.cancel()
        scheduler?.runCurrent()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
class DGroupSemanticsAndStateTest {
    private val appContext get() = RuntimeEnvironment.getApplication()

    private fun str(id: Int): String = appContext.getString(id)

    private fun allWindowRoots(currentView: View): List<View> {
        val roots = mutableListOf<View>(currentView)
        WindowInspector.getGlobalWindowViews()
            .filter { it.isAttachedToWindow && it !== currentView.rootView }
            .forEach { roots += it }
        return roots.distinct()
    }

    private fun walkUnmerged(target: View): List<SemanticsNode> {
        val out = mutableListOf<SemanticsNode>()
        fun collect(node: SemanticsNode) { out += node; node.children.forEach(::collect) }
        fun walk(v: View) {
            if (v is ViewRootForTest) collect(v.semanticsOwner.unmergedRootSemanticsNode)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(target)
        return out
    }

    private fun walkMerged(target: View): List<SemanticsNode> {
        val out = mutableListOf<SemanticsNode>()
        fun collect(node: SemanticsNode) { out += node; node.children.forEach(::collect) }
        fun walk(v: View) {
            if (v is ViewRootForTest) collect(v.semanticsOwner.rootSemanticsNode)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(target)
        return out
    }

    private fun unmerged(activity: DGroupStateHostActivity): List<SemanticsNode> =
        allWindowRoots(activity.view!!).flatMap(::walkUnmerged)

    private fun dialogUnmerged(activity: DGroupStateHostActivity): List<SemanticsNode> {
        val roots = allWindowRoots(activity.view!!).filter { it !== activity.view!! }
        return roots.flatMap(::walkUnmerged)
    }

    private fun merged(activity: DGroupStateHostActivity): List<SemanticsNode> =
        allWindowRoots(activity.view!!).flatMap(::walkMerged)

    private fun nodesWithText(nodes: List<SemanticsNode>, text: String): List<SemanticsNode> =
        nodes.filter { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }

    private fun clickNode(node: SemanticsNode, activity: DGroupStateHostActivity) {
        val target = generateSequence(node) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            ?: throw AssertionError("Node has no OnClick action: ${node.config}")
        assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
        pumpAll(activity)
    }

    private fun hasClickAncestor(node: SemanticsNode): Boolean =
        generateSequence(node) { it.parent }.any { it.config.contains(SemanticsActions.OnClick) }

    private fun clickText(activity: DGroupStateHostActivity, text: String, index: Int = 0) {
        val matches = nodesWithText(unmerged(activity), text).filter(::hasClickAncestor)
        assertTrue("Expected clickable text '$text' to exist, visible=${unmerged(activity).mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString("|") { it.text } }.take(30)}", matches.size > index)
        clickNode(matches[index], activity)
    }

    private fun clickDialogText(activity: DGroupStateHostActivity, text: String) {
        val matches = nodesWithText(dialogUnmerged(activity), text).filter(::hasClickAncestor)
        assertTrue("Expected clickable dialog text '$text'", matches.isNotEmpty())
        clickNode(matches.first(), activity)
    }

    private fun fieldByLabel(activity: DGroupStateHostActivity, label: String, inDialog: Boolean = true): SemanticsNode {
        val pool = if (inDialog) dialogUnmerged(activity) else unmerged(activity)
        return pool.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                (node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true)
        } ?: throw AssertionError("Field '$label' not found; dialog fields=" +
            pool.filter { it.config.contains(SemanticsActions.SetText) }
                .map { it.config.getOrNull(SemanticsProperties.ContentDescription) })
    }

    private fun setFieldText(activity: DGroupStateHostActivity, label: String, value: String, inDialog: Boolean = true) {
        val field = fieldByLabel(activity, label, inDialog)
        assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
        pumpAll(activity)
    }

    private fun fieldText(activity: DGroupStateHostActivity, label: String, inDialog: Boolean = true): String =
        fieldByLabel(activity, label, inDialog).config.getOrNull(SemanticsProperties.EditableText)?.text ?: ""

    private fun hasTextInDialog(activity: DGroupStateHostActivity, text: String): Boolean =
        nodesWithText(dialogUnmerged(activity), text).isNotEmpty()

    private fun buildResumedHost(): ActivityController<DGroupStateHostActivity> {
        val controller = Robolectric.buildActivity(DGroupStateHostActivity::class.java).setup()
        controller.get().startCompose()
        return controller
    }

    private fun pumpAll(activity: DGroupStateHostActivity) {
        repeat(6) { activity.pump() }
    }

    private fun recreateAndPump(controller: ActivityController<DGroupStateHostActivity>): DGroupStateHostActivity {
        controller.recreate()
        val next = controller.get()
        next.startCompose()
        repeat(6) { pumpAll(next) }
        return next
    }

    private fun closeController(controller: ActivityController<DGroupStateHostActivity>) {
        runCatching { controller.get().disposeForTest() }
        runCatching { controller.pause().stop().destroy() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    // ---------------- D01 ----------------

    @Test fun clearDialogScopeResolutionMatchesProfileCapabilityRules() {
        assertEquals(ClearProfileCapability.NORMAL, resolveClearProfileCapability(false, false, false))
        assertEquals(ClearProfileCapability.NORMAL, resolveClearProfileCapability(false, false, true))
        assertEquals(ClearProfileCapability.ISOLATED_PRIVATE, resolveClearProfileCapability(false, true, true))
        assertEquals(ClearProfileCapability.SHARED_FALLBACK, resolveClearProfileCapability(false, true, false))
        assertEquals(ClearProfileCapability.SHARED_FALLBACK, resolveClearProfileCapability(true, true, false))
        assertEquals(ClearProfileCapability.SHARED_FALLBACK, resolveClearProfileCapability(true, true, true))
    }

    @Test fun clearDialogShowsEachCapabilityScopeAndKeepsClearRequestUnchanged() {
        val controller = buildResumedHost()
        val cleared = mutableListOf<ClearDataRequest>()
        var capability by mutableStateOf(ClearProfileCapability.NORMAL)
        var sharedStorage by mutableStateOf(false)
        val initialScope = ClearDataRequest(setOf(ClearDataType.WEBSITE_DATA, ClearDataType.HISTORY))
        try {
            DGroupStateHostActivity.content = {
                ClearBrowsingDataDialog(
                    sharedPrivateStorage = sharedStorage, modernDeletion = true, busy = false,
                    scope = initialScope, clearOnExit = false,
                    onSettingsChange = { _, _ -> }, onClear = { cleared += it }, onDismiss = {},
                    profileCapability = capability,
                )
            }
            fun assertCapability(expected: ClearProfileCapability) {
                capability = expected
                sharedStorage = expected == ClearProfileCapability.SHARED_FALLBACK
                pumpAll(controller.get())
                assertEquals(1, nodesWithText(unmerged(controller.get()), str(R.string.clear_normal_history)).size)
                assertEquals("Normal browsing history", str(R.string.clear_normal_history))
                assertEquals(1, nodesWithText(unmerged(controller.get()), str(R.string.clear_website_data)).size)
                val normalNote = str(R.string.clear_scope_normal_note)
                val isolatedNote = str(R.string.clear_scope_private_isolated_note)
                val sharedNote = str(R.string.clear_scope_private_shared_note)
                val presentNotes = listOf(normalNote, isolatedNote, sharedNote).filter { note ->
                    nodesWithText(unmerged(controller.get()), note).isNotEmpty()
                }
                val expectedNote = when (expected) {
                    ClearProfileCapability.NORMAL -> normalNote
                    ClearProfileCapability.ISOLATED_PRIVATE -> isolatedNote
                    ClearProfileCapability.SHARED_FALLBACK -> sharedNote
                }
                assertEquals(listOf(expectedNote), presentNotes)
                val sharedWarningShown = nodesWithText(unmerged(controller.get()), str(R.string.clear_shared_warning)).isNotEmpty()
                assertEquals(expected == ClearProfileCapability.SHARED_FALLBACK, sharedWarningShown)
            }

            assertCapability(ClearProfileCapability.NORMAL)
            assertCapability(ClearProfileCapability.ISOLATED_PRIVATE)
            assertCapability(ClearProfileCapability.SHARED_FALLBACK)

            // Existing MainActivity call passes only sharedPrivateStorage; shared fallback still resolves without MainActivity edits.
            capability = ClearProfileCapability.ISOLATED_PRIVATE
            controller.get().let { pumpAll(it) }
            // Test default resolution (profileCapability = null) using sharedPrivateStorage and fallback default.
            DGroupStateHostActivity.content = {
                ClearBrowsingDataDialog(
                    sharedPrivateStorage = true, modernDeletion = true, busy = false,
                    scope = initialScope, clearOnExit = false,
                    onSettingsChange = { _, _ -> }, onClear = { cleared += it }, onDismiss = {},
                )
            }
            pumpAll(controller.get())
            assertFalse(nodesWithText(unmerged(controller.get()), str(R.string.clear_scope_normal_note)).isNotEmpty())
            assertFalse(nodesWithText(unmerged(controller.get()), str(R.string.clear_scope_private_isolated_note)).isNotEmpty())
            assertEquals(1, nodesWithText(unmerged(controller.get()), str(R.string.clear_scope_private_shared_note)).size)

            clickDialogText(controller.get(), str(R.string.clear_now))
            assertEquals(listOf(initialScope), cleared)
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
        }
    }

    @Suppress("DEPRECATION")
    @Test fun clearScopeStringsAreConsistentInThreeLanguages() {
        fun localized(locale: Locale, id: Int): String {
            val base = appContext.resources
            val config = android.content.res.Configuration(base.configuration).apply { setLocale(locale) }
            return Resources(base.assets, base.displayMetrics, config).getString(id)
        }
        val locales = listOf(
            Triple(Locale.ENGLISH, "Normal browsing history", listOf("normal-mode", "Normal mode")),
            Triple(Locale.Builder().setLanguage("zh").setRegion("CN").build(), "普通浏览历史", listOf("普通模式")),
            Triple(Locale.Builder().setLanguage("zh").setRegion("TW").build(), "一般瀏覽歷史", listOf("一般模式")),
        )
        for ((locale, expectedHistory, markers) in locales) {
            assertEquals(expectedHistory, localized(locale, R.string.clear_normal_history))
            val notes = listOf(
                localized(locale, R.string.clear_scope_normal_note),
                localized(locale, R.string.clear_scope_private_isolated_note),
                localized(locale, R.string.clear_scope_private_shared_note),
            )
            assertEquals(3, notes.toSet().size)
            notes.forEach { note -> assertTrue(note, markers.any { note.contains(it, ignoreCase = true) }) }
            // Isolated note must distinguish private session data and point to per-site settings; shared note explains session history.
            assertTrue(notes[1], markers.any { notes[1].contains(it, ignoreCase = true) } && notes[1].length > notes[0].length)
            assertTrue(notes[2], markers.any { notes[2].contains(it, ignoreCase = true) } && (notes[2].contains(localized(locale, R.string.incognito_badge), ignoreCase = true) ||
                notes[2].contains("incognito", ignoreCase = true) || notes[2].contains("無痕") || notes[2].contains("无痕")))
        }
    }

    // ---------------- D02 ----------------

    @Test fun textInputDialogDraftSurvivesRealRecreateAndResetsPerTargetAndOnClose() {
        val controller = buildResumedHost()
        var show by mutableStateOf(true)
        var initial by mutableStateOf("https://initial.example")
        val confirmed = mutableListOf<String>()
        try {
            DGroupStateHostActivity.content = {
                if (show) TextInputDialog(
                    title = "Edit homepage", label = "Homepage URL", initialValue = initial,
                    onConfirm = { confirmed += it; show = false }, onDismiss = { show = false },
                )
            }
            var activity = controller.get()
            pumpAll(activity)
            setFieldText(activity, "Homepage URL", "https://typed-draft.example/page")
            assertEquals("https://typed-draft.example/page", fieldText(activity, "Homepage URL"))

            activity = recreateAndPump(controller)
            assertEquals("https://typed-draft.example/page", fieldText(activity, "Homepage URL"))

            // Switching edit target while composed resets the draft to the new target's initial value.
            initial = "https://second-target.example"
            pumpAll(activity)
            assertEquals("https://second-target.example", fieldText(activity, "Homepage URL"))

            // Cancel closes and clears; reopening shows fresh initial value, not the cancelled draft.
            clickDialogText(activity, str(R.string.action_cancel))
            assertFalse(hasTextInDialog(activity, "Edit homepage"))
            show = true
            pumpAll(activity)
            assertEquals("https://second-target.example", fieldText(activity, "Homepage URL"))

            setFieldText(activity, "Homepage URL", "https://saved.example")
            clickDialogText(activity, str(R.string.ui_ok))
            assertEquals(listOf("https://saved.example"), confirmed)
            assertFalse(hasTextInDialog(activity, "Edit homepage"))
            show = true
            pumpAll(activity)
            assertEquals("https://second-target.example", fieldText(activity, "Homepage URL"))
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
        }
    }

    @Test fun customSearchEngineDraftSurvivesRecreateResetsOnKindSwitchAndClearsAfterSaveOrCancel() {
        val controller = buildResumedHost()
        val webSaved = mutableListOf<List<String?>>()
        val imageSaved = mutableListOf<List<String?>>()
        try {
            DGroupStateHostActivity.content = {
                SearchEngineSettings(
                    current = SearchEngine.GOOGLE,
                    available = listOf(SearchEngine.GOOGLE, SearchEngine.BAIDU),
                    onChange = {}, onAddCustom = { name, template, suggest ->
                        webSaved += listOf(name, template, suggest); true
                    },
                    onRemoveCustom = {},
                    currentImage = SearchEngine.IMAGE_GOOGLE,
                    availableImages = SearchEngine.IMAGE_ENGINES,
                    onImageChange = {}, onAddCustomImage = { name, template ->
                        imageSaved += listOf(name, template); true
                    },
                    onRemoveCustomImage = {}, onBack = {},
                )
            }
            var activity = controller.get()
            pumpAll(activity)
            clickText(activity, str(R.string.search_engine_add_custom), index = 0)
            assertTrue(hasTextInDialog(activity, str(R.string.search_engine_add)))

            setFieldText(activity, str(R.string.search_engine_name), "Draft Search")
            setFieldText(activity, str(R.string.search_engine_url), "https://draft.example/?q={query}")
            setFieldText(activity, str(R.string.search_engine_suggest_url), "https://draft.example/suggest?q={query}")

            activity = recreateAndPump(controller)
            assertTrue("search dialog must still be open after recreate", hasTextInDialog(activity, str(R.string.search_engine_add)))
            assertEquals("Draft Search", fieldText(activity, str(R.string.search_engine_name)))
            assertEquals("https://draft.example/?q={query}", fieldText(activity, str(R.string.search_engine_url)))
            assertEquals("https://draft.example/suggest?q={query}", fieldText(activity, str(R.string.search_engine_suggest_url)))

            // Switch edit target (WEB -> IMAGE) while dialog stays mounted: keyed draft resets.
            clickText(activity, str(R.string.search_engine_add_custom), index = 1)
            assertTrue(hasTextInDialog(activity, str(R.string.image_search_engine_add)))
            assertEquals("", fieldText(activity, str(R.string.search_engine_name)))
            assertEquals("", fieldText(activity, str(R.string.search_engine_url)))

            setFieldText(activity, str(R.string.search_engine_name), "Image Draft")
            setFieldText(activity, str(R.string.search_engine_url), "https://img.example/?u={imageUrl}")
            activity = recreateAndPump(controller)
            assertEquals("Image Draft", fieldText(activity, str(R.string.search_engine_name)))
            assertEquals("https://img.example/?u={imageUrl}", fieldText(activity, str(R.string.search_engine_url)))

            clickDialogText(activity, str(R.string.action_cancel))
            assertFalse(hasTextInDialog(activity, str(R.string.image_search_engine_add)))
            clickText(activity, str(R.string.search_engine_add_custom), index = 1)
            assertEquals("", fieldText(activity, str(R.string.search_engine_name)))
            assertEquals("", fieldText(activity, str(R.string.search_engine_url)))

            // Successful save closes and next open is clean.
            setFieldText(activity, str(R.string.search_engine_name), "Saved Image")
            setFieldText(activity, str(R.string.search_engine_url), "https://saved-img.example/{imageUrl}")
            clickDialogText(activity, str(R.string.bookmark_save))
            assertEquals(listOf(listOf("Saved Image", "https://saved-img.example/{imageUrl}")), imageSaved)
            assertFalse(hasTextInDialog(activity, str(R.string.image_search_engine_add)))
            clickText(activity, str(R.string.search_engine_add_custom), index = 0)
            assertEquals("", fieldText(activity, str(R.string.search_engine_name)))
            assertEquals("", fieldText(activity, str(R.string.search_engine_url)))
            assertEquals("", fieldText(activity, str(R.string.search_engine_suggest_url)))
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
        }
    }

    @Test fun bookmarkFolderDraftSurvivesRecreateResetsPerFolderAndClearsOnCancelOrSave() {
        val libraryScheduler = TestCoroutineScheduler()
        val libraryScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(libraryScheduler))
        val repository = BookmarkManager(appContext)
        val controller = buildResumedHost()
        try {
            val folderOne = repository.addFolder("Folder One")
            val folderTwo = repository.addFolder("Folder Two")
            val library = BookmarkLibrary(libraryScope, repository, StandardTestDispatcher(libraryScheduler)) {}
            library.refresh()
            libraryScheduler.advanceUntilIdle()
            assertTrue(library.folders.size == 2)

            DGroupStateHostActivity.content = {
                BookmarksSheet(
                    bookmarks = emptyList(), query = "", loading = false, hasMore = false, error = false,
                    onQueryChange = {}, onLoadMore = {}, onSelectBookmark = {}, onOpenNewTab = {},
                    homepageUrls = emptySet(), onAddToHome = {}, onEditBookmark = {}, onCopy = {},
                    onDeleteBookmark = {}, onDeleteBookmarks = {}, onDismiss = {},
                    onImport = {}, onExport = {}, transferBusy = false, library = library,
                )
            }
            var activity = controller.get()
            pumpAll(activity)
            assertTrue(unmerged(activity).any { n -> n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Folder One" } == true })

            // Open folder One's overflow menu and choose rename.
            val itemActionsLabel = str(R.string.library_item_actions)
            fun folderMenuButton(folderTitle: String): SemanticsNode {
                val title = nodesWithText(unmerged(activity), folderTitle).first()
                val subtree: (SemanticsNode) -> List<SemanticsNode> = { root ->
                    val out = mutableListOf<SemanticsNode>()
                    fun rec(n: SemanticsNode) { out += n; n.children.forEach(::rec) }
                    rec(root); out
                }
                fun actionIcons(node: SemanticsNode) = subtree(node).filter {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(itemActionsLabel) == true
                }
                val row = generateSequence(title) { it.parent }.first { ancestor -> actionIcons(ancestor).size == 1 }
                return actionIcons(row).single()
            }
            clickNode(folderMenuButton("Folder One"), activity)
            clickText(activity, str(R.string.bookmarks_rename_folder))
            assertEquals("Folder One", fieldText(activity, str(R.string.bookmarks_folder_name)))

            setFieldText(activity, str(R.string.bookmarks_folder_name), "Draft rename")
            activity = recreateAndPump(controller)
            assertEquals("Draft rename", fieldText(activity, str(R.string.bookmarks_folder_name)))

            // Switch target directly from folder One to folder Two while editor stays open.
            clickNode(folderMenuButton("Folder Two"), activity)
            clickText(activity, str(R.string.bookmarks_rename_folder))
            assertEquals("Folder Two", fieldText(activity, str(R.string.bookmarks_folder_name)))

            // Cancel and reopen on folder One: cancelled draft is gone.
            clickDialogText(activity, str(R.string.action_cancel))
            assertFalse(hasTextInDialog(activity, str(R.string.bookmarks_rename_folder)))
            clickNode(folderMenuButton("Folder One"), activity)
            clickText(activity, str(R.string.bookmarks_rename_folder))
            assertEquals("Folder One", fieldText(activity, str(R.string.bookmarks_folder_name)))

            // Save persists through BookmarkManager and next open is fresh.
            setFieldText(activity, str(R.string.bookmarks_folder_name), "Folder One Renamed")
            clickDialogText(activity, str(R.string.bookmark_save))
            assertFalse(hasTextInDialog(activity, str(R.string.bookmarks_rename_folder)))
            libraryScheduler.advanceUntilIdle()
            library.refresh()
            libraryScheduler.advanceUntilIdle()
            pumpAll(activity)
            assertEquals("Folder One Renamed", repository.getFolders().first { it.id == folderOne }.title)
            assertEquals("Folder Two", repository.getFolders().first { it.id == folderTwo }.title)
            clickNode(folderMenuButton("Folder One Renamed"), activity)
            clickText(activity, str(R.string.bookmarks_rename_folder))
            assertEquals("Folder One Renamed", fieldText(activity, str(R.string.bookmarks_folder_name)))
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
            libraryScope.cancel()
            repository.close()
        }
    }

    // ---------------- D03 ----------------

    private fun invokeClickOnLabel(activity: DGroupStateHostActivity, labelPart: String, useContentDesc: Boolean = true): Boolean {
        val candidates = merged(activity).filter { node ->
            val labels = if (useContentDesc) node.config.getOrNull(SemanticsProperties.ContentDescription)
                else node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }
            labels?.any { it.contains(labelPart) } == true && node.config.contains(SemanticsActions.OnClick)
        }
        assertEquals("Expected exactly one merged clickable node for '$labelPart'", 1, candidates.size)
        return candidates.single().config[SemanticsActions.OnClick].action!!.invoke()
    }

    @Test fun omnibarMergedSemanticsMatchVisibleLabelAndEditActionAcrossStates() {
        val controller = buildResumedHost()
        var focused by mutableStateOf(false)
        var text by mutableStateOf(TextFieldValue("https://example.com/path"))
        var url: String? by mutableStateOf("https://example.com/path")
        var title by mutableStateOf("Example Article")
        var home by mutableStateOf(false)
        var incognito by mutableStateOf(false)
        var bottomBar by mutableStateOf(false)
        try {
            DGroupStateHostActivity.content = {
                Omnibar(
                    value = text, onValueChange = { text = it }, onFocusChange = { focused = it },
                    onNavigate = {}, onClear = { text = TextFieldValue("") }, onRefresh = {},
                    isFocused = focused, isLoading = false, currentUrl = url, pageTitle = title,
                    isHomePage = home, isIncognito = incognito, bottomAddressBar = bottomBar,
                )
            }
            val activity = controller.get()
            pumpAll(activity)
            val editActionLabel = str(R.string.ui_edit_address)
            val hint = str(R.string.omnibar_hint)

            // Normal webpage with visible page title: name contains visible title, action label is editLabel.
            focused = false; home = false; incognito = false; title = "Example Article"; url = "https://example.com/path"
            pumpAll(activity)
            var actionNodes = merged(activity).filter { it.config.contains(SemanticsActions.OnClick) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Example Article") == true }
            assertEquals(1, actionNodes.size)
            var actionNode = actionNodes.single()
            assertEquals(listOf("Example Article"), actionNode.config.getOrNull(SemanticsProperties.ContentDescription))
            assertEquals(listOf("Example Article"), actionNode.config.getOrNull(SemanticsProperties.Text)?.map { it.text })
            assertEquals(editActionLabel, actionNode.config[SemanticsActions.OnClick].label)
            assertEquals(Role.Button, actionNode.config.getOrNull(SemanticsProperties.Role))

            // Clicking enters edit mode using the real OnClick action; edit field keeps its own semantics.
            assertTrue(actionNode.config[SemanticsActions.OnClick].action!!.invoke())
            focused = true
            pumpAll(activity)
            val fieldNodes = merged(activity).filter { it.config.getOrNull(SemanticsProperties.EditableText) != null }
            assertEquals(1, fieldNodes.size)
            assertEquals("https://example.com/path", fieldNodes.single().config[SemanticsProperties.EditableText].text)
            assertTrue(fieldNodes.single().config.getOrNull(SemanticsProperties.ContentDescription)?.contains(str(R.string.ui_address_field)) == true)
            assertTrue(fieldNodes.single().config.contains(SemanticsActions.SetText))

            // Domain fallback when title is blank.
            focused = false; title = ""
            pumpAll(activity)
            assertTrue(merged(activity).any { it.config.contains(SemanticsActions.OnClick) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("example.com") == true &&
                it.config[SemanticsActions.OnClick].label == editActionLabel })

            // Home page browsing state.
            home = true
            pumpAll(activity)
            assertTrue(merged(activity).any { it.config.contains(SemanticsActions.OnClick) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(hint) == true })

            // Incognito browsing state (page and home).
            home = false; incognito = true; title = "Incognito Page Title"; url = "https://incognito.example/page"
            pumpAll(activity)
            assertTrue(merged(activity).any { it.config.contains(SemanticsActions.OnClick) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Incognito Page Title") == true &&
                it.config[SemanticsActions.OnClick].label == editActionLabel })
            home = true
            pumpAll(activity)
            assertTrue(merged(activity).any { it.config.contains(SemanticsActions.OnClick) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(hint) == true })

            // Bottom bar browsing with HTTP warning indicator: address label stays clean alongside security node.
            home = false; incognito = false; title = "HTTP Site"; url = "http://plain.example/"
            pumpAll(activity)
            assertEquals(1, merged(activity).count { it.config.contains(SemanticsActions.OnClick) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("HTTP Site") == true })
            bottomBar = true
            pumpAll(activity)
            assertTrue(merged(activity).any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(str(R.string.ui_insecure_connection)) == true })
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
        }
    }

    @Test fun securityIndicatorMergedSemanticsExposeStateOnceWithoutDuplicateIconNodes() {
        val controller = buildResumedHost()
        var url by mutableStateOf<String?>("https://example.com")
        var certError by mutableStateOf(false)
        var incognito by mutableStateOf(false)
        var interactive by mutableStateOf(false)
        var clicks = 0
        try {
            DGroupStateHostActivity.content = {
                SecurityIndicator(
                    url = url, onClick = { clicks++ }, certificateError = certError,
                    isIncognito = incognito, interactive = interactive,
                )
            }
            val activity = controller.get()
            fun checkSingleNode(expectedDesc: String, expectedState: String?, expectClick: Boolean) {
                pumpAll(activity)
                val withCd = merged(activity).filter { it.config.getOrNull(SemanticsProperties.ContentDescription)?.isNotEmpty() == true }
                assertEquals("only one semantics node with a description", 1, withCd.size)
                val node = withCd.single()
                assertEquals(listOf(expectedDesc), node.config.getOrNull(SemanticsProperties.ContentDescription))
                assertEquals(expectedState, node.config.getOrNull(SemanticsProperties.StateDescription))
                assertEquals(emptyList<String>(), node.children.flatMap { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                })
                if (expectClick) {
                    assertTrue(node.config.contains(SemanticsActions.OnClick))
                    assertEquals(Role.Button, node.config.getOrNull(SemanticsProperties.Role))
                } else {
                    assertFalse(node.config.contains(SemanticsActions.OnClick))
                }
            }

            // Secure HTTPS with certificate (interactive).
            interactive = true; incognito = false; url = "https://secure.example"; certError = false
            checkSingleNode(str(R.string.ui_secure_connection), null, expectClick = true)
            assertTrue(merged(activity).first { it.config.contains(SemanticsActions.OnClick) }.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(1, clicks)

            // Insecure HTTP (non-interactive warning).
            interactive = false; incognito = false; url = "http://insecure.example"
            checkSingleNode(str(R.string.ui_insecure_connection), null, expectClick = false)

            // Certificate warning / error (non-interactive dangerous).
            interactive = false; url = "https://badcert.example"; certError = true
            checkSingleNode(str(R.string.ui_dangerous_connection), null, expectClick = false)

            // Interactive warning and native homepage.
            interactive = true
            checkSingleNode(str(R.string.ui_dangerous_connection), null, expectClick = true)
            interactive = true; certError = false; url = "about:blank"
            checkSingleNode(str(R.string.ui_shortcuts_homepage), null, expectClick = false)

            // Local HTML resource indicator.
            url = "https://abc.local.pure-browser.invalid/page.html"
            checkSingleNode(str(R.string.local_html_file), null, expectClick = true)

            // Incognito: merged icon + incognito badge + security status state description, not swallowed even on HTTP warning.
            url = "https://incognito.example"; incognito = true; interactive = false
            checkSingleNode(str(R.string.incognito_badge), str(R.string.ui_secure_connection), expectClick = false)
            url = "http://incognito-http.example"; certError = false
            checkSingleNode(str(R.string.incognito_badge), str(R.string.ui_insecure_connection), expectClick = false)
            url = "https://incognito-bad.example"; certError = true
            checkSingleNode(str(R.string.incognito_badge), str(R.string.ui_dangerous_connection), expectClick = false)
            interactive = true
            checkSingleNode(str(R.string.incognito_badge), str(R.string.ui_dangerous_connection), expectClick = true)
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
        }
    }

    @Test fun homeShortcutIconIsDecorativeAndParentProvidesSingleTitleSemantics() {
        // Standalone icon and fallback letter contribute no semantics nodes of their own.
        val controller = buildResumedHost()
        try {
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            DGroupStateHostActivity.content = {
                HomeShortcutIcon(title = "Standalone", url = "https://standalone.example", icon = bitmap)
            }
            pumpAll(controller.get())
            assertTrue(merged(controller.get()).none {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.isNotEmpty() == true ||
                    it.config.getOrNull(SemanticsProperties.Text)?.isNotEmpty() == true
            })

            DGroupStateHostActivity.content = {
                HomeShortcutIcon(title = "Fallback Title", url = "https://fallback.example", icon = null)
            }
            pumpAll(controller.get())
            assertTrue(merged(controller.get()).none {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.isNotEmpty() == true ||
                    it.config.getOrNull(SemanticsProperties.Text)?.isNotEmpty() == true
            })

            // Real HomeDashboard ShortcutItem parent: one button node with title once for both icon and fallback.
            val shortcuts = listOf(
                HomeShortcut("s1", "Docs", "https://docs.example", bitmap, 1L),
                HomeShortcut("s2", "News", "https://news.example", null, 2L),
            )
            val opened = mutableListOf<String>()
            DGroupStateHostActivity.content = {
                HomeDashboard(
                    shortcuts = shortcuts,
                    onOpen = { opened += it.id },
                    onSave = { _, _, _, _ -> throw UnsupportedOperationException() },
                    onRemove = { true },
                    onScanQr = {},
                    bottomAddressBar = true,
                )
            }
            pumpAll(controller.get())
            for (shortcut in shortcuts) {
                val matches = merged(controller.get()).filter {
                    it.config.contains(SemanticsActions.OnClick) &&
                        it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(shortcut.title)
                }
                val dump = merged(controller.get()).map { n ->
                    "text=${n.config.getOrNull(SemanticsProperties.Text)?.map { it.text }} cd=${n.config.getOrNull(SemanticsProperties.ContentDescription)} click=${n.config.contains(SemanticsActions.OnClick)}"
                }
                assertEquals("Parent item must own title semantics once for ${shortcut.title}; nodes=$dump", 1, matches.size)
                val itemNode = matches.single()
                assertEquals(listOf(shortcut.title), itemNode.config.getOrNull(SemanticsProperties.Text)?.map { it.text })
                assertTrue("Icon or letter must not add merged children", itemNode.children.isEmpty())
            }
            // Icon-with-contentDescription variant "%s icon" must not appear anywhere in the merged tree.
            assertFalse(merged(controller.get()).any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { cd -> cd.contains("icon") && cd.contains("Docs") } == true
            })
            val newsNode = merged(controller.get()).single { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("News") && it.config.contains(SemanticsActions.OnClick) }
            assertTrue(newsNode.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(listOf("s2"), opened)
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
        }
    }

    @Test fun domNodeDetailsErrorUsesNonColorErrorComponentInMergedSemantics() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val mode = java.util.concurrent.atomic.AtomicReference("stale")
        val page = object : android.webkit.WebView(RuntimeEnvironment.getApplication()) {
            override fun evaluateJavascript(script: String, callback: android.webkit.ValueCallback<String>?) {
                val payload = org.json.JSONObject().put("error", if (mode.get() == "limit") "detail_limit" else "node_gone").toString()
                callback?.onReceiveValue(org.json.JSONObject.quote(payload))
            }
        }
        val session = com.purebrowser.devtools.DevToolsSession(page)
        val controller = buildResumedHost()
        try {
            mapOf("enabled" to true, "namespace" to "__fixture", "documentId" to 1L).forEach { (name, value) ->
                com.purebrowser.devtools.DevToolsSession::class.java.getDeclaredField(name)
                    .apply { isAccessible = true }.set(session, value)
            }
            DGroupStateHostActivity.content = {
                com.purebrowser.ui.devtools.DomNodeDetails(
                    session = session, nodeId = "missing-node", nodeName = "div",
                    onBack = {}, onCopy = {}, onChanged = {},
                )
            }
            fun awaitError(message: String) {
                val activity = controller.get()
                val deadline = System.nanoTime() + 4_000_000_000L
                var found = false
                while (System.nanoTime() < deadline && !found) {
                    activity.pump()
                    // BrowserErrorMessage merges its icon and text and marks a polite live region.
                    found = merged(activity).any { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == message } == true &&
                            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                            node.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
                    }
                    if (!found) Thread.sleep(20)
                }
                assertTrue("Expected non-color error message '$message' with live region semantics", found)
            }
            awaitError(str(R.string.dev_dom_stale))
            mode.set("limit")
            activity_refresh(controller.get())
            awaitError(str(R.string.dev_dom_detail_limit))
        } finally {
            DGroupStateHostActivity.content = null
            closeController(controller)
            session.close()
            page.destroy()
            Dispatchers.resetMain()
        }
    }

    private fun activity_refresh(activity: DGroupStateHostActivity) {
        // Trigger refresh via the header refresh icon action.
        val refreshLabel = activity.getString(R.string.dev_dom_refresh_node)
        val node = walkUnmerged(activity.view!!).first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(refreshLabel) == true }
        val target = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
        assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
        pumpAll(activity)
    }
}
