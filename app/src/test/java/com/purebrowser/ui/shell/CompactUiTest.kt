package com.purebrowser.ui.shell

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.core.VideoFit
import com.purebrowser.media.PlayerControls
import com.purebrowser.media.PlayerControlsState
import com.purebrowser.tabs.TabState
import com.purebrowser.ui.components.LibrarySheetLayout
import com.purebrowser.ui.components.ThumbZoneLibrarySheet
import com.purebrowser.ui.menu.TabsSheet
import com.purebrowser.ui.theme.PureBrowserTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class CompactUiTest {
    @Test fun groupedIncognitoTabsKeepTheCloseTargetAndNewTabActionOnShortScreens() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        for (height in listOf(240, 720)) {
            val host = SheetHost(SheetChromeState(), 0L)
            val tab = TabState("a", title = "A", group = "Work", url = "https://example.com")
            var closed = ""
            render(640, 2f, {
                CompositionLocalProvider(LocalSheetHost provides host) {
                    TabsSheet(listOf(tab), 0, true, {}, { closed = it }, {}, {}, {})
                }
            }, height = height) { nodes ->
                val close = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.contains(context.getString(R.string.cd_close_tab)) == true }
                val bounds = close.boundsInRoot
                assertTrue("Close target at $height: $bounds", bounds.height >= 48f && bounds.width >= 48f)
                assertTrue(close.config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(tab.id, closed)
                val create = nodes.single { it.config.getOrNull(SemanticsProperties.Text)
                    ?.any { text -> text.text == context.getString(R.string.tabs_new) } == true }
                val scroll = generateSequence(create) { it.parent }.mapNotNull {
                    it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                }.firstOrNull()
                if (height == 240) assertTrue(scroll != null && scroll.maxValue() > 0f)
                else {
                    assertEquals(null, scroll)
                    assertTrue(create.boundsInRoot.top > bounds.bottom)
                }
            }
        }
    }

    @Test fun fullscreenPasswordLayoutKeepsResultsAboveTheKeyboard() {
        val host = SheetHost(SheetChromeState(), 0L)
        var resultsHeight = 0
        render(320, 2f, {
            CompositionLocalProvider(LocalSheetHost provides host) {
                ThumbZoneLibrarySheet("Passwords", "site", "Search", "Add", {}, {}, {}, fullscreen = true) {
                    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize().onSizeChanged { resultsHeight = it.height }) {
                        item { androidx.compose.material3.Text("site") }
                    }
                }
            }
        }, height = 200) { nodes ->
            assertTrue("Password results height: $resultsHeight", resultsHeight >= 48)
            assertTrue(nodes.any { it.config.contains(SemanticsActions.SetText) })
        }
    }

    @Test fun libraryPathAndBatchSelectionLeaveRoomForAScrollableList() {
        var resultsHeight = 0
        render(320, 2f, {
            LibrarySheetLayout(Modifier.fillMaxSize(), controls = {
                BrowserSheetHeader("Bookmarks", onBack = {})
                androidx.compose.material3.Text("Folder", Modifier.height(48.dp))
                LibrarySearchField("", "Search", {})
                LibrarySelectAllRow(false, {})
            }) {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize().onSizeChanged { resultsHeight = it.height }) {
                    items(10) { androidx.compose.material3.Text("Entry $it", Modifier.height(64.dp)) }
                }
            }
        }, height = 192) { nodes ->
            assertEquals(96, resultsHeight)
            val scrollable = nodes.filter { (it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f }
            assertEquals(2, scrollable.size)
        }
    }

    @Test fun toolbarSwipeGivesFeedbackOnlyAfterASuccessfulSwitch() {
        for (width in listOf(320, 360, 600, null)) {
            lateinit var view: View
            val events = mutableListOf<String>()
            val feedback = object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    assertEquals(HapticFeedbackType.TextHandleMove, hapticFeedbackType)
                    events += "haptic"
                }
            }
            var current = 0
            val switch: (Int) -> Boolean = { step ->
                events += "switch $step"
                val next = current + step
                val changed = next in 0..1
                if (changed) current = next
                changed
            }
            render(width ?: 360, 1f, {
                view = LocalView.current
                CompositionLocalProvider(LocalHapticFeedback provides feedback) {
                    if (width == null) {
                        BrowserToolbar(true, true, {}, {}, {}, {}, {}, 2, {}, swipeTabs = true, onSwitchTab = switch)
                    } else {
                        CombinedBrowserToolbar(true, true, {}, {}, {}, {}, {}, 2, {},
                            swipeTabs = true, onSwitchTab = switch) {
                            androidx.compose.material3.Text("Address", Modifier.height(48.dp))
                        }
                    }
                }
            }) { nodes ->
                val counter = nodes.single {
                    it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "2"
                }
                val y = counter.boundsInRoot.center.y
                fun drag(delta: Float, end: Int = MotionEvent.ACTION_UP) {
                    val down = SystemClock.uptimeMillis()
                    fun send(action: Int, x: Float, ms: Long) {
                        val e = MotionEvent.obtain(down, down + ms, action, x, y, 0)
                        try { view.dispatchTouchEvent(e) } finally { e.recycle() }
                    }
                    send(MotionEvent.ACTION_DOWN, 160f, 0)
                    send(MotionEvent.ACTION_MOVE, 160f + delta / 2, 20)
                    send(MotionEvent.ACTION_MOVE, 160f + delta, 40)
                    send(end, 160f + delta, 60)
                }
                drag(-40f)
                drag(-120f, MotionEvent.ACTION_CANCEL)
                assertTrue(events.isEmpty())
                drag(120f)  // Already on the first tab.
                drag(-120f)
                drag(-120f) // Already on the last tab.
                drag(120f)
                assertEquals("dock width $width", listOf("switch -1", "switch 1", "haptic",
                    "switch 1", "switch -1", "haptic"), events)
            }
        }
    }

    @Test fun editingDockDisablesToolbarSwipe() {
        lateinit var view: View
        var switched = 0
        render(360, 1f, {
            view = LocalView.current
            CombinedBrowserToolbar(true, true, {}, {}, {}, {}, {}, 2, {},
                swipeTabs = true, isEditing = true, onSwitchTab = { switched++; true }) {
                androidx.compose.material3.Text("Address", Modifier.fillMaxWidth().height(48.dp))
            }
        }) { nodes ->
            val address = nodes.single {
                it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "Address"
            }
            val y = address.boundsInRoot.center.y
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, x: Float, ms: Long) {
                val e = MotionEvent.obtain(down, down + ms, action, x, y, 0)
                try { view.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 220f, 0)
            send(MotionEvent.ACTION_MOVE, 140f, 20)
            send(MotionEvent.ACTION_MOVE, 80f, 40)
            send(MotionEvent.ACTION_UP, 80f, 60)
            assertEquals(0, switched)
        }
    }

    @Test fun pendingFileCardShowsTheFileNameInTheHeaderAndPreview() {
        val host = SheetHost(SheetChromeState(), 0L)
        val tab = TabState("p", title = "index.html", pinned = true,
            localDocumentUri = android.net.Uri.parse("content://files.example/private-id"))
        render(360, 1f, {
            CompositionLocalProvider(LocalSheetHost provides host) {
                TabsSheet(listOf(tab), 0, false, {}, {}, {}, {}, {}, onTogglePin = {})
            }
        }) { nodes ->
            val texts = nodes.flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }
            assertEquals(2, texts.count { it == "index.html" })
            assertTrue(texts.none { it.contains("private-id") })
        }
    }

    @Test fun pinnedTabCardSwapsCloseForUnpinAndClearsFallbackMonogramSemantics() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val host = SheetHost(SheetChromeState(), 0L)
        val pinned = TabState("p", title = "Docs", url = "https://example.com", pinned = true)
        val regular = TabState("r", title = "News", url = "https://news.example", pinned = false)
        val toggled = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val haptics = mutableListOf<HapticFeedbackType>()
        val feedback = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        render(360, 1f, {
            CompositionLocalProvider(LocalSheetHost provides host, LocalHapticFeedback provides feedback) {
                TabsSheet(listOf(pinned, regular), 0, false, {}, { closed += it }, {}, {}, {},
                    onTogglePin = { toggled += it })
            }
        }) { nodes ->
            val unpin = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)
                ?.contains(context.getString(R.string.cd_unpin_tab)) == true }
            val close = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)
                ?.contains(context.getString(R.string.cd_close_tab)) == true }
            assertTrue(unpin.config[SemanticsActions.OnClick].action!!.invoke())
            assertTrue(close.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(listOf("p"), toggled)
            assertEquals(listOf("r"), closed)

            // stateDescription also carries tab index/host for 1.2 same-title distinction.
            val pinnedCard = nodes.single { it.config.getOrNull(SemanticsProperties.StateDescription)
                ?.contains(context.getString(R.string.tab_pinned_state)) == true }
            assertTrue(pinnedCard.config[SemanticsActions.OnLongClick].action!!.invoke())
            assertEquals(listOf("p", "p"), toggled)
            assertEquals(listOf(HapticFeedbackType.LongPress), haptics)

            // Fallback monogram letters ("E", "N") must not leak into semantics.
            assertTrue(nodes.none { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "E" || it.text == "N" } == true
            })
        }
    }

    @Test fun tabsSheetClearDisabledWhenAllPinnedAndShowsIncognitoFallbackNoticeOnlyWhenRequested() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val host = SheetHost(SheetChromeState(), 0L)
        val pinned = TabState("p", title = "Docs", url = "https://example.com", pinned = true)
        render(360, 1f, {
            CompositionLocalProvider(LocalSheetHost provides host) {
                TabsSheet(
                    tabs = listOf(pinned),
                    currentIndex = 0,
                    isIncognito = true,
                    incognitoFallback = true,
                    onSelectTab = {},
                    onCloseTab = {},
                    onNewTab = {},
                    onCloseAll = {},
                    onDismiss = {},
                )
            }
        }) { nodes ->
            val clearText = context.getString(R.string.ui_clear)
            val clearNode = nodes.single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == clearText } == true
            }
            val clearButton = requireNotNull(
                generateSequence(clearNode) { it.parent }
                    .firstOrNull { SemanticsProperties.Disabled in it.config || SemanticsActions.OnClick in it.config },
            ) { "Clear button node must exist" }
            assertTrue(
                "Clear button must be disabled when all visible tabs are pinned",
                SemanticsProperties.Disabled in clearButton.config,
            )
            assertTrue(nodes.any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any {
                    it.text == context.getString(R.string.incognito_fallback_notice)
                } == true
            })
        }
    }

    @Test fun translationSheetOffersContinueTranslatingWhenInterruptedAndShowsKeyStorageError() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val host = SheetHost(SheetChromeState(), 0L)
        var resumed = false
        render(360, 1f, {
            CompositionLocalProvider(LocalSheetHost provides host) {
                com.purebrowser.ui.translate.TranslationSheet(
                    mode = com.purebrowser.ui.translate.TranslationSheetMode.PAGE,
                    settings = com.purebrowser.translate.TranslationSettings(),
                    busy = false,
                    progress = 40,
                    pageTranslated = true,
                    pageActive = true,
                    error = "HTTP 503",
                    onSettingsChange = {},
                    onTranslatePage = { false },
                    onRestorePage = {},
                    onCancel = {},
                    onDismiss = {},
                    onTranslated = {},
                    canResume = true,
                    onResumeTranslation = { resumed = true; true },
                )
            }
        }) { nodes ->
            val resumeText = context.getString(R.string.translate_resume)
            val resumeTextNode = nodes.single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == resumeText } == true
            }
            val resumeButton = generateSequence(resumeTextNode) { it.parent }
                .first { SemanticsActions.OnClick in it.config }
            assertTrue(resumeButton.config[SemanticsActions.OnClick].action!!.invoke())
            assertTrue(resumed)
        }
    }

    @Test fun phoneDockHasThreeActionsAndKeepsTheAddressOnTheSameRow() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        for (width in listOf(360, 390, 412, 599)) for (scale in listOf(1f, 1.5f)) {
            val clicked = mutableListOf<String>()
            render(width, scale, {
                CombinedBrowserToolbar(true, true, { clicked += "back" }, {}, {}, {},
                    { clicked += "tabs" }, 1, { clicked += "menu" }) {
                    androidx.compose.material3.Text("Address", Modifier.fillMaxWidth().height(48.dp))
                }
            }) { nodes ->
                val labels = listOf(context.getString(R.string.cd_back), context.getString(R.string.tabs_count, 1),
                    context.getString(R.string.cd_menu))
                val actions = labels.map { label ->
                    val icon = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
                    generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                }
                actions.forEach { action ->
                    val bounds = action.touchBoundsInRoot
                    assertTrue("$width/$scale: $bounds", bounds.width >= 48f && bounds.height >= 48f)
                    assertTrue(bounds.left >= 0f && bounds.right <= width.toFloat())
                    assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
                }
                assertEquals(listOf("back", "tabs", "menu"), clicked)
                for (label in listOf(R.string.cd_forward, R.string.cd_home)) {
                    assertTrue(nodes.none { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(label)) == true })
                }
                val address = nodes.single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Address" } == true }.boundsInRoot
                val back = actions.first().boundsInRoot
                assertTrue(address.top < back.bottom && address.bottom > back.top)
                assertEquals(8f, back.left, .01f)
                assertEquals(8f, back.top, .01f)
                assertEquals(12f, address.left - back.right, .01f)
                assertEquals(12f, actions[1].boundsInRoot.left - address.right, .01f)
                assertEquals((width - 184).toFloat(), address.width, .01f)
                assertEquals(width - 8f, actions.last().boundsInRoot.right, .01f)
            }
        }
    }

    @Test fun wideAndTwoRowDocksKeepForwardHistoryDirectlyReachable() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val cases = listOf(320 to 1f, 320 to 2f, 359 to 1f, 360 to 1.51f, 360 to 2f,
            600 to 1f, 720 to 1f, 1024 to 1f, 600 to 2f, 720 to 2f, 1024 to 2f)
        for ((width, scale) in cases) {
            var forwarded = false
            render(width, scale, {
                CombinedBrowserToolbar(true, true, {}, {}, { forwarded = true }, {}, {}, 1, {}) {
                    androidx.compose.material3.Text("Address", Modifier.fillMaxWidth().height(48.dp))
                }
            }) { nodes ->
                val labels = listOf(context.getString(R.string.cd_back), context.getString(R.string.cd_forward),
                    context.getString(R.string.cd_home), context.getString(R.string.tabs_count, 1), context.getString(R.string.cd_menu))
                val actions = labels.map { label ->
                    val icon = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
                    generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                }
                actions.forEach { action ->
                    val bounds = action.touchBoundsInRoot
                    assertTrue(bounds.width >= 48f && bounds.height >= 48f)
                    assertTrue(bounds.left >= 0f && bounds.right <= width.toFloat())
                }
                assertTrue(actions[1].config[SemanticsActions.OnClick].action!!.invoke())
                assertTrue(forwarded)
                val address = nodes.single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Address" } == true }.boundsInRoot
                val back = actions.first().boundsInRoot
                if (width < 600 || scale > 1.5f) {
                    assertEquals(8f, address.left, .01f)
                    assertEquals(width - 8f, address.right, .01f)
                    assertEquals(8f, back.top - address.bottom, .01f)
                } else {
                    assertTrue(address.top < back.bottom && address.bottom > back.top)
                }
            }
        }
    }

    @Test fun addressShowsTitleAndEditsTheCompleteUrlWithoutAnOuterCancelButton() {
        val url = "https://example.com/account?query=complete#fragment"
        val title = "A long page title with more text than fits on a small phone"
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        for (width in listOf(320, 360)) for (editing in listOf(false, true)) render(width, 2f, {
            CombinedBrowserToolbar(true, false, {}, {}, {}, {}, {}, 3, {}, isEditing = editing) {
                Omnibar(androidx.compose.ui.text.input.TextFieldValue(url), {}, {}, {}, {}, {}, editing, false,
                    currentUrl = url, pageTitle = title)
            }
        }) { nodes ->
            if (editing) {
                val field = nodes.single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
                assertEquals(url, field.config[SemanticsProperties.EditableText].text)
                assertTrue(nodes.none { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.action_cancel)) == true })
                assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.cd_clear)) == true })
            } else {
                assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == title } == true })
            }
        }
    }

    @Test fun privateDockUsesOneInlineIconAndAReadableTabCount() {
        var background = androidx.compose.ui.graphics.Color.Unspecified
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        render(320, 2f, {
            PureBrowserTheme(themeMode = com.purebrowser.data.ThemeMode.DARK) {
                background = androidx.compose.material3.MaterialTheme.colorScheme.surface
                CombinedBrowserToolbar(true, false, {}, {}, {}, {}, {}, 3, {}) {
                    Omnibar(androidx.compose.ui.text.input.TextFieldValue("https://example.com"), {}, {}, {}, {}, {}, false, false,
                        currentUrl = "https://example.com", pageTitle = "Example", isIncognito = true)
                }
            }
        }) { nodes ->
            val privateLabel = context.getString(R.string.incognito_badge)
            assertEquals(1, nodes.count { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(privateLabel) == true })
            assertTrue(nodes.none { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == privateLabel } == true })
            val count = nodes.single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "3" } == true }
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            count.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val foreground = layouts.single().layoutInput.style.color.luminance()
            val surface = background.luminance()
            assertTrue((maxOf(foreground, surface) + .05f) / (minOf(foreground, surface) + .05f) >= 4.5f)
        }
    }

    @Test fun markdownListDoesNotInsertEmptyParagraphsBetweenItems() {
        render(320, 2f, {
            com.purebrowser.ui.settings.UpdateReleaseNotes("# Release\n\n- First\n- Second", "https://example.com/", {})
        }) { nodes ->
            val text = nodes.filter { it.config.getOrNull(SemanticsProperties.Text) != null }
            assertEquals(3, text.size)
            text.forEach { node ->
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                assertEquals(1, layouts.single().lineCount)
            }
            assertTrue(text[2].boundsInRoot.top - text[1].boundsInRoot.bottom <= 4f)
        }
    }

    @Test fun narrowFindBarPreservesTheFieldWhenTheStatusNeedsMoreSpace() {
        for ((width, scale) in listOf(280 to 1f, 320 to 2f, 360 to 1.5f)) {
            render(width, scale, { FindBar("test", {}, 0, 0, {}, {}, {}) }) { nodes ->
                val input = nodes.single { it.config.contains(SemanticsProperties.EditableText) }
                val status = nodes.single { it.config.contains(SemanticsProperties.LiveRegion) }
                assertTrue(input.boundsInRoot.width >= 72f)
                assertTrue(status.boundsInRoot.top >= input.boundsInRoot.bottom)
                assertTrue(status.boundsInRoot.height > 0f)
            }
        }
    }

    @Test fun findInputHasOneLabelAndKeepsTheEditableValueAccessible() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val label = context.getString(R.string.ui_find_in_page)
        for (query in listOf("", "visible query")) {
            render(360, 1f, { FindBar(query, {}, 1, 0, {}, {}, {}) }) { nodes ->
                val input = nodes.single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
                assertEquals(listOf(label), input.config[SemanticsProperties.ContentDescription])
                assertEquals(query, input.config[SemanticsProperties.EditableText].text)
                assertTrue(nodes.none { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                })
            }
        }
    }

    @Test fun actionRowsExposeButtonsWithoutReplacingSwitchOrSelectionRoles() {
        var clicked = 0
        render(360, 1f, {
            androidx.compose.foundation.layout.Column {
                com.purebrowser.ui.components.BrowserListItem("Action", { clicked++ })
                com.purebrowser.ui.components.BrowserListItem("Long action", { clicked++ }, onLongClick = {})
                com.purebrowser.ui.components.BrowserListItem("Disabled", {}, enabled = false)
                com.purebrowser.ui.components.BrowserListItem("Switch", {}, toggleState = true)
                com.purebrowser.ui.components.BrowserListItem("Radio", {}, selected = true)
                com.purebrowser.ui.components.BrowserListItem("Tab", {}, selected = true, role = androidx.compose.ui.semantics.Role.Tab)
                BrowserActionRow(R.drawable.ic_ui_copy, "Sheet action") { clicked++ }
            }
        }) { nodes ->
            fun action(label: String): SemanticsNode {
                val text = nodes.first { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true }
                return generateSequence(text) { it.parent }.first { it.config.getOrNull(SemanticsProperties.Role) != null }
            }
            listOf("Action", "Long action", "Sheet action").forEach { label ->
                val node = action(label)
                assertEquals(androidx.compose.ui.semantics.Role.Button, node.config[SemanticsProperties.Role])
                assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
            }
            assertEquals(3, clicked)
            assertTrue(action("Disabled").config.contains(SemanticsProperties.Disabled))
            assertEquals(androidx.compose.ui.semantics.Role.Switch, action("Switch").config[SemanticsProperties.Role])
            assertEquals(androidx.compose.ui.semantics.Role.RadioButton, action("Radio").config[SemanticsProperties.Role])
            assertEquals(androidx.compose.ui.semantics.Role.Tab, action("Tab").config[SemanticsProperties.Role])
        }
    }

    @Test fun devToolsStorageKeepsRefreshReachableWithLargeText() {
        render(320, 2f, { com.purebrowser.ui.devtools.StorageTab(null, null) }) { nodes ->
            val label = org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.dev_storage_refresh)
            val icon = nodes.first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
            val action = generateSequence(icon) { it.parent }
                .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            val bounds = action.touchBoundsInRoot
            assertTrue("Refresh bounds: $bounds", bounds.width >= 48f && bounds.height >= 48f)
            assertTrue("Refresh bounds: $bounds", bounds.left >= 0f && bounds.right <= 320f)
        }
    }

    @Test fun jsonDisclosureHasAnAccessible48dpActionSeparateFromSelectableText() {
        var toggled: String? = null
        render(320, 2f, {
            com.purebrowser.ui.devtools.JsonRowView(
                com.purebrowser.ui.devtools.JsonRow("root/key", 0, "payload", "", true, false, "{2}"),
            ) { toggled = it }
        }) { nodes ->
            val label = org.robolectric.RuntimeEnvironment.getApplication().getString(R.string.dev_dom_expand, "payload")
            val icon = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
            val action = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
            assertTrue(action.touchBoundsInRoot.width >= 48f && action.touchBoundsInRoot.height >= 48f)
            assertTrue(action.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals("root/key", toggled)
            val value = nodes.first { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "payload: {2}" } == true }
            assertTrue(!value.config.contains(SemanticsActions.OnClick))
        }
    }

    @Test fun emptyNetworkKeepsClearReachableWithoutRedundantCount() {
        render(320, 2f, {
            com.purebrowser.ui.devtools.NetworkLogTab(emptyList(), {}, {}, null)
        }) { nodes ->
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val countLabel = "Requests: 0 / 0"
            assertTrue(nodes.none { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == countLabel } == true
            })
            val clear = nodes.first { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == context.getString(R.string.ui_clear) } == true
            }
            val action = generateSequence(clear) { it.parent }.first { it.config.contains(SemanticsProperties.Disabled) }
            assertTrue(!action.config.contains(SemanticsActions.OnClick))
            val bounds = action.touchBoundsInRoot
            assertTrue("Clear bounds: $bounds", bounds.width >= 48f && bounds.height >= 48f)
            assertTrue("Clear bounds: $bounds", bounds.left >= 0f && bounds.right <= 320f)
        }
    }

    @Test fun seekOnlyGuideOmitsAnUnavailableSeekGesture() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val hint = context.getString(R.string.first_use_video_seek)
        for (seekable in listOf(false, true)) {
            render(360, 1f, {
                PlayerControls(
                    state = PlayerControlsState(true, false, "Video", true, true, seekable,
                        0f, "00:00", 1f, false, null, false, VideoFit.NATURAL, null,
                        false, null, "12:30", 85, false),
                    onPlayPause = {}, onSeek = {}, onSeekFinished = {}, onLock = {}, onExit = {},
                    onRotate = {}, onPictureInPicture = {}, onMenu = {}, onSpeedPreview = {},
                    onSpeed = {}, onMirror = {}, onFit = {}, backgroundPlayback = false,
                    onBackgroundPlaybackChange = {}, castContent = {}, gestureGuideVisible = true, onDismissGestureGuide = {},
                    gesturePreferences = com.purebrowser.data.VideoPreferences(verticalGestures = false, holdToBoost = false),
                )
            }) { nodes ->
                assertEquals(seekable, nodes.any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == hint } == true
                })
            }
        }
    }

    @Test fun playerStatusFitsPortraitButYieldsToLargeText() {
        listOf(Triple(360, 1f, true), Triple(412, 1f, true), Triple(488, 1f, true),
            Triple(720, 2f, true), Triple(320, 2f, false)).forEach { (width, scale, statusVisible) ->
            render(width, scale, {
                PlayerControls(
                    state = PlayerControlsState(true, false, "A very long video title that must never wrap or push the player actions away", true, true, false,
                        0f, "00:00", 1f, false, null, false, VideoFit.NATURAL, null,
                        false, null, "12:30", 85, false),
                    onPlayPause = {}, onSeek = {}, onSeekFinished = {}, onLock = {}, onExit = {},
                    onRotate = {}, onPictureInPicture = {}, onMenu = {}, onSpeedPreview = {},
                    onSpeed = {}, onMirror = {}, onFit = {}, backgroundPlayback = false,
                    onBackgroundPlaybackChange = {}, castContent = {},
                    gesturePreferences = com.purebrowser.data.VideoPreferences(), gestureGuideVisible = false, onDismissGestureGuide = {},
                )
            }) { nodes ->
                assertEquals(statusVisible, nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "player_status_strip" })
                val title = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "player_title" }
                assertTrue(title.boundsInRoot.width >= 100f)
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                title.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                assertEquals(1, layouts.single().lineCount)
                assertTrue(layouts.single().isLineEllipsized(0))
            }
        }
    }

    @Test fun videoOptionsLeaveTheControlBarVisibleInLandscapeAndLargeText() {
        for ((width, height, scale) in listOf(Triple(720, 360, 1f), Triple(320, 720, 2f))) {
            render(width, scale, {
                PlayerControls(
                    state = PlayerControlsState(true, false, "Video title", true, true, true,
                        0f, "01:23 / 45:67", 1f, true, com.purebrowser.media.PlayerMenu.VIDEO, false,
                        VideoFit.NATURAL, null, false, null, "12:30", 85, false),
                    onPlayPause = {}, onSeek = {}, onSeekFinished = {}, onLock = {}, onExit = {},
                    onRotate = {}, onPictureInPicture = null, onMenu = {}, onSpeedPreview = {},
                    onSpeed = {}, onMirror = {}, onFit = {}, backgroundPlayback = true,
                    onBackgroundPlaybackChange = {}, castContent = {},
                    gesturePreferences = com.purebrowser.data.VideoPreferences(), gestureGuideVisible = false, onDismissGestureGuide = {},
                )
            }, height = height) { nodes ->
                val bar = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "player_control_bar" }
                val panel = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "player_video_menu" }
                assertTrue(bar.boundsInRoot.height >= 96f)
                assertTrue(bar.boundsInRoot.bottom <= height)
                assertTrue(panel.boundsInRoot.height > 0f)
                assertTrue(panel.boundsInRoot.bottom <= bar.boundsInRoot.top)
                val position = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "player_position" }
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                position.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                assertTrue(!layouts.single().hasVisualOverflow)
            }
        }
    }

    @Test fun speedPanelScrollsInsteadOfCompressingLargeText() {
        render(720, 2f, {
            PlayerControls(
                state = PlayerControlsState(true, false, "Video title", true, true, true,
                    0f, "01:23 / 45:67", 1f, true, com.purebrowser.media.PlayerMenu.SPEED, false,
                    VideoFit.NATURAL, null, false, null, "12:30", 85, false),
                onPlayPause = {}, onSeek = {}, onSeekFinished = {}, onLock = {}, onExit = {},
                onRotate = {}, onPictureInPicture = null, onMenu = {}, onSpeedPreview = {},
                onSpeed = {}, onMirror = {}, onFit = {}, backgroundPlayback = true,
                onBackgroundPlaybackChange = {}, castContent = {},
                    gesturePreferences = com.purebrowser.data.VideoPreferences(), gestureGuideVisible = false, onDismissGestureGuide = {},
            )
        }, height = 360) { nodes ->
            val bar = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "player_control_bar" }
            val panel = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "player_speed_menu" }
            assertTrue(panel.boundsInRoot.bottom <= bar.boundsInRoot.top)
            assertTrue(nodes.any { it.config.getOrNull(SemanticsActions.ScrollBy) != null })
            nodes.filter { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text.contains("×") } == true }
                .forEach { node ->
                    val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                    assertTrue(!layouts.single().didOverflowHeight)
                }
        }
    }

    @Test fun readerControlsWrapAndKeepAccessibleTouchTargets() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        for (scale in listOf(1f, 2f)) render(320, scale, {
            ReaderStyleBar(com.purebrowser.reader.ReaderStyle(), {})
        }) { nodes ->
            for ((symbol, resource) in listOf("A−" to R.string.reader_font_smaller, "A+" to R.string.reader_font_larger)) {
                val label = "$symbol " + context.getString(resource)
                val node = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
                val action = generateSequence(node) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                val rect = action.touchBoundsInRoot
                assertTrue(rect.width >= 48f && rect.height >= 48f && rect.left >= 0f && rect.right <= 320f)
            }
            assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == context.getString(R.string.speech_title) } == true })
        }
    }

    @Test fun speechMiniControlsKeepSeparateAccessibleTargetsAtLargeText() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        for (scale in listOf(1f, 2f)) {
            val clicks = mutableListOf<String>()
            render(320, scale, {
                ReaderSpeechBar(com.purebrowser.reader.ReaderSpeechController.State(
                    documentId = "article", title = "A long article title with a current reading position", playing = true,
                    voice = com.purebrowser.reader.SpeechVoice("voice", java.util.Locale.US, false, 300)),
                    onOpen = { clicks += "open" }, onPlayingChange = { clicks += "pause:$it" }, onStop = { clicks += "stop" })
            }) { nodes ->
                for (resource in listOf(R.string.speech_pause, R.string.speech_stop)) {
                    val icon = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(resource)) == true }
                    val action = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                    val rect = action.touchBoundsInRoot
                    assertTrue(rect.width >= 48f && rect.height >= 48f && rect.left >= 0f && rect.right <= 320f)
                    action.config[SemanticsActions.OnClick].action!!.invoke()
                }
                val open = nodes.single { it.config.getOrNull(SemanticsActions.OnClick)?.label == context.getString(R.string.speech_open_controls) }
                assertTrue(open.touchBoundsInRoot.width >= 48f && open.touchBoundsInRoot.height >= 48f)
                open.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(listOf("pause:false", "stop", "open"), clicks)
            }
        }
    }

    @Test fun findBarReservesSpaceForItsDivider() {
        var height = 0
        render(360, 1f, {
            androidx.compose.foundation.layout.Column {
                androidx.compose.animation.AnimatedVisibility(true,
                    modifier = Modifier.onSizeChanged { height = it.height }) {
                    FindBar("", {}, 0, 0, {}, {}, {})
                }
            }
        }) { nodes ->
            val field = nodes.single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
            assertTrue(height >= field.boundsInRoot.height + 8f)
            assertTrue(field.boundsInRoot.bottom < height)
        }
    }

    @Test fun settingsSelectionOnlyExistsForTwoPaneNavigation() {
        render(360, 1f, {
            androidx.compose.foundation.layout.Column {
                com.purebrowser.ui.settings.SettingsItem("Navigation", "", {})
                com.purebrowser.ui.settings.SettingsItem("Current", "", {}, selected = true)
                com.purebrowser.ui.settings.SettingsItem("Other", "", {}, selected = false)
            }
        }) { nodes ->
            val selections = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.Selected) }
            assertEquals(listOf(true, false), selections)
            assertEquals(2, nodes.count { it.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.Tab })
        }
    }

    @Test fun disabledControlsRetainLabelsWithoutClickableOrFocusableTargets() {
        render(360, 1f, {
            androidx.compose.foundation.layout.Column {
                com.purebrowser.ui.components.BrowserPrimaryButton({}, enabled = false) { androidx.compose.material3.Text("Primary") }
                com.purebrowser.ui.components.BrowserSecondaryButton({}, enabled = false) { androidx.compose.material3.Text("Secondary") }
                com.purebrowser.ui.components.BrowserTextButton({}, enabled = false) { androidx.compose.material3.Text("Text action") }
                com.purebrowser.ui.components.BrowserActionPill("Pill", {}, enabled = false, selected = true)
                com.purebrowser.ui.components.BrowserTileCard(R.drawable.ic_ui_settings, "Tile", true, true, {}, enabled = false)
                BrowserIconAction(R.drawable.ic_ui_settings, "Icon action", enabled = false) {}
                com.purebrowser.ui.components.BrowserSwitch(true, {}, enabled = false)
                com.purebrowser.ui.components.BrowserDropdownMenuItem({ androidx.compose.material3.Text("Menu action") }, {}, enabled = false)
            }
        }) { nodes ->
            assertEquals(8, nodes.count { it.config.contains(SemanticsProperties.Disabled) })
            assertTrue(nodes.none { it.config.contains(SemanticsActions.OnClick) || it.config.contains(SemanticsActions.OnLongClick) || it.config.contains(SemanticsActions.RequestFocus) })
            val labels = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertTrue(labels.containsAll(listOf("Primary", "Secondary", "Text action", "Pill", "Tile", "Menu action")))
            assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Icon action") == true })
            assertEquals(2, nodes.count { it.config.getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.On })
        }
    }

    @Test fun embeddedRemoteControlsKeepFiveFullSizeActionsAtLargeText() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        render(296, 2f, {
            com.purebrowser.ui.player.RemotePlaybackControls(
                device = com.purebrowser.dlna.DlnaDevice("qa", "Living room", null, "http://example.com/control", null),
                playback = com.purebrowser.dlna.AvTransport.PlaybackStatus("TRANSITIONING", 5),
                unavailable = false, busy = false, onPause = {}, onResume = {}, onStop = {},
                onVolume = {}, onSeek = {}, onSkip = {}, onRefresh = {}, onDisconnect = {},
            )
        }) { nodes ->
            listOf(R.string.cast_skip_back, R.string.cast_remote_resume, R.string.cast_remote_pause,
                R.string.cast_skip_forward, R.string.cast_remote_stop).forEach { label ->
                val icon = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(label)) == true }
                val action = generateSequence(icon) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
                val bounds = action.touchBoundsInRoot
                assertTrue("Remote action bounds: $bounds", bounds.width >= 48f && bounds.height >= 48f && bounds.left >= 0f && bounds.right <= 296f)
            }
        }
    }

    private fun render(width: Int, scale: Float, content: @Composable () -> Unit, height: Int = 720, check: (List<SemanticsNode>) -> Unit) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(activity.get())
        try {
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    PureBrowserTheme { content() }
                }
            }
            activity.get().setContentView(view)
            shadowOf(Looper.getMainLooper()).idle()
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            val root = (view.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
            fun children(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::children)
            check(children(root))
        } finally {
            view.disposeComposition()
            activity.pause().stop().destroy()
        }
    }
}
