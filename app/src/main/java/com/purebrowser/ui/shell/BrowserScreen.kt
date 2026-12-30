package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.BrowserSecondaryButton
import com.purebrowser.ui.components.BrowserPrimaryButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import android.view.ViewGroup
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.purebrowser.R
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.HistoryManager
import com.purebrowser.home.HomeShortcut
import com.purebrowser.home.ShortcutIconChange
import com.purebrowser.home.ShortcutSaveResult
import com.purebrowser.search.SearchEngine
import com.purebrowser.search.SearchSuggestionProvider
import com.purebrowser.ui.home.HomeDashboard
import com.purebrowser.ui.translate.TranslationFloatingBar

import kotlinx.coroutines.delay

/** Home dashboard content and search-engine selection callbacks. */
data class HomeDashboardConfig(
    val show: Boolean = false,
    val shortcuts: List<HomeShortcut> = emptyList(),
    val onOpenShortcut: (HomeShortcut) -> Unit = {},
    val onSaveShortcut: suspend (String, String, String, ShortcutIconChange) -> ShortcutSaveResult = { _, _, _, _ -> ShortcutSaveResult.FAILED },
    val onRemoveShortcut: suspend (HomeShortcut) -> Boolean = { false },
    val onAddShortcut: () -> Unit = {},
    val searchEngine: SearchEngine = SearchEngine.BING,
    val availableSearchEngines: List<SearchEngine> = SearchEngine.BUILTIN_ENGINES,
    val onSearchEngineChange: (SearchEngine) -> Unit = {},
)

/** Omnibar autocomplete inputs shared by the address editor and home search. */
data class OmnibarSuggestionsConfig(
    val bookmarkManager: BookmarkManager? = null,
    val historyManager: HistoryManager? = null,
    val bookmarkSuggestionsEnabled: Boolean = true,
    val historySuggestionsEnabled: Boolean = true,
    val onlineSuggestionsEnabled: Boolean = false,
    val suggestionProvider: SearchSuggestionProvider? = null,
    val onOmnibarSearch: (String) -> Unit = {},
)

/** Navigation, toolbar, and omnibar action callbacks for [BrowserScreen]. */
data class BrowserNavigationActions(
    val onNavigate: (String) -> Unit = {},
    val onBack: () -> Unit = {},
    val onBackLongPress: () -> Unit = {},
    val onForward: () -> Unit = {},
    val onHome: () -> Unit = {},
    val onReloadOrStop: () -> Unit = {},
    val onRetryPage: () -> Unit = onReloadOrStop,
    val onMenu: () -> Unit = {},
    val onTabs: () -> Unit = {},
    val onNewTab: () -> Unit = onTabs,
    val onSwitchTab: (Int) -> Boolean = { false },
    val onSecurityClick: () -> Unit = {},
    val onOpenSiteSettings: (() -> Unit)? = null,
    val onScanQr: () -> Unit = {},
)

/** Chrome layout, fullscreen, tab count, and pull-to-refresh configuration. */
data class BrowserChromeConfig(
    val tabCount: Int = 1,
    val isCurrentTabPinned: Boolean = false,
    val isIncognito: Boolean = false,
    val bottomAddressBar: Boolean = false,
    val fixedTopBar: Boolean = false,
    val swipeTabs: Boolean = false,
    val certificateError: Boolean = false,
    val isVideoFullscreen: Boolean = false,
    /** The persistent immersive preference; video fullscreen overrides it on screen. */
    val isBrowserFullscreen: Boolean = false,
    val onContinueFullscreen: () -> Unit = {},
    val onExitBrowserFullscreen: () -> Unit = {},
    /** The preference is on and no sheet, reader or welcome cover the page. */
    val pullToRefresh: Boolean = false,
    val onPullRefreshStart: () -> Any? = { null },
    val onPullToRefresh: (Any?) -> Unit = {},
)

/** In-page find bar callbacks. */
data class BrowserFindActions(
    val onQueryChange: (String) -> Unit = {},
    val onNext: () -> Unit = {},
    val onPrevious: () -> Unit = {},
    val onClose: () -> Unit = {},
)

/** Floating page tools layered over the active WebView. */
data class BrowserPageToolsConfig(
    val translationVisible: Boolean = false,
    val translationTranslating: Boolean = false,
    val onStopTranslation: () -> Unit = {},
    val onRestoreTranslation: () -> Unit = {},
    val mediaCount: Int = 0,
    val onCast: () -> Unit = {},
    val localHtmlRestoring: Boolean = false,
    val localHtmlNeedsReselection: Boolean = false,
    val onReselectLocalHtml: () -> Unit = {},
    /** Non-null while an element pick is running over the page. */
    val elementPicker: ElementPickerState? = null,
    val inspectPicking: Boolean = false,
    val onPickerParent: () -> Unit = {},
    val onPickerChild: () -> Unit = {},
    val onPickerBlock: (Boolean) -> Unit = {},
    val onPickerCancel: () -> Unit = {},
    val speechControls: (@Composable () -> Unit)? = null,
)

/** How long a load must last before its progress bar is worth showing. */
private const val PROGRESS_REVEAL_DELAY_MS = 150L
private const val ABOUT_BLANK = "about:blank"

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun BrowserScreen(
    state: BrowserState,
    webView: WebView,
    navigation: BrowserNavigationActions = BrowserNavigationActions(),
    chrome: BrowserChromeConfig = BrowserChromeConfig(),
    find: BrowserFindActions = BrowserFindActions(),
    pageTools: BrowserPageToolsConfig = BrowserPageToolsConfig(),
    home: HomeDashboardConfig = HomeDashboardConfig(),
    suggestions: OmnibarSuggestionsConfig = OmnibarSuggestionsConfig(),
    snackbarHostState: SnackbarHostState? = null,
    /** The open sheet renders the snackbar itself; the page behind it must not draw a second one. */
    suppressSnackbar: Boolean = false,
    webViewAttachmentRevision: Int = 0,
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val imeVisible by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    fun finishEditing() {
        focusManager.clearFocus()
        state.onOmnibarFocusChange(false)
        keyboard?.hide()
    }

    // Immersive mode only owns the screen while no video is fullscreen; video keeps its
    // own controls and hides the floating entry.
    val immersiveActive = chrome.isBrowserFullscreen && !chrome.isVideoFullscreen
    // Revealed chrome is shown in full: the scroll-collapse flag must not eat it.
    val chromeShown = !chrome.isVideoFullscreen && (!chrome.isBrowserFullscreen || state.isChromeRevealed)
    val chromeForced = immersiveActive && state.isChromeRevealed
    val topAddressVisible = !chrome.bottomAddressBar && (!home.show || state.isOmnibarFocused) &&
        (chrome.fixedTopBar || !state.isToolbarHidden || chromeForced || state.isOmnibarFocused)
    var bottomChromeHeightPx by remember { mutableIntStateOf(0) }
    var translationBarHeightPx by remember { mutableIntStateOf(0) }
    var pickerBarHeightPx by remember { mutableIntStateOf(0) }
    var speechBarHeightPx by remember { mutableIntStateOf(0) }
    val translationBarVisible = pageTools.translationVisible && !home.show && !chrome.isVideoFullscreen &&
        !state.isOmnibarFocused && pageTools.elementPicker == null
    val pullEnabled = chrome.pullToRefresh && !home.show && state.currentUrl != ABOUT_BLANK &&
        state.pageFailure == null && !state.isOmnibarFocused && pageTools.elementPicker == null &&
        !chrome.isVideoFullscreen && !state.hasOngoingNavigation
    val pullIndicatorColor = MaterialTheme.colorScheme.primary.toArgb()
    val pullIndicatorBackground = MaterialTheme.colorScheme.surfaceContainer.toArgb()
    val pageToolLift = if (translationBarVisible) with(LocalDensity.current) { translationBarHeightPx.toDp() } + 16.dp else 0.dp
    LaunchedEffect(immersiveActive) { state.onImmersiveFullscreenChanged(immersiveActive) }

    // While immersive, back first leaves the revealed state (closing the find bar if it
    // is up) before the Activity's dispatcher gets to exit fullscreen. Registered before
    // the omnibar handler below, so omnibar editing still wins when both apply.
    BackHandler(enabled = immersiveActive && state.isChromeRevealed && !state.isOmnibarFocused) {
        if (state.isFindBarVisible) find.onClose() else state.hideChrome()
    }

    // Only the omnibar-focused case is handled here, because clearing focus needs a
    // FocusManager and that only exists inside the composition. Everything else the back
    // gesture has to do — leaving fullscreen video, walking WebView history, confirming
    // exit — stays on the Activity's dispatcher callback.
    //
    // Precedence works out without coordination: this callback registers later than the
    // Activity's, and OnBackPressedDispatcher runs callbacks in reverse registration
    // order, so an enabled BackHandler wins. Disabled, it is transparent.
    BackHandler(enabled = state.isOmnibarFocused) {
        finishEditing()
    }

    val address: @Composable () -> Unit = {
        Omnibar(
            value = state.omnibarValue, onValueChange = state::onOmnibarValueChange,
            onFocusChange = state::onOmnibarFocusChange, onNavigate = navigation.onNavigate,
            onClear = state::clearOmnibar, onRefresh = navigation.onReloadOrStop,
            isFocused = state.isOmnibarFocused, isLoading = state.isLoading,
            certificateError = chrome.certificateError, currentUrl = state.currentUrl,
            hasCertificate = { webView.certificate != null },
            onSecurityClick = navigation.onSecurityClick, onOpenSiteSettings = navigation.onOpenSiteSettings, isHomePage = home.show,
            pageTitle = state.pageTitle.orEmpty(),
            bottomAddressBar = chrome.bottomAddressBar,
            isIncognito = chrome.isIncognito,
            onScanQr = { finishEditing(); navigation.onScanQr() },
        )
    }
    val addressBar: @Composable () -> Unit = {
        val horizontalPadding by animateDpAsState(
            if (state.isOmnibarFocused) 18.dp else 8.dp,
            BrowserMotion.chromeSpatial(), label = "addressOuterPadding",
        )
        Box(Modifier.padding(horizontal = horizontalPadding, vertical = 8.dp)) {
            address()
        }
    }
    // A fast load must not flash a bar, and a stalled one must show something: wait a beat
    // before appearing, then stay indeterminate until Chromium reports its first percentage.
    var showProgress by remember { mutableStateOf(false) }
    LaunchedEffect(state.isLoading) {
        if (state.isLoading) {
            delay(PROGRESS_REVEAL_DELAY_MS)
            showProgress = true
        } else showProgress = false
    }

    val combinedBar: @Composable () -> Unit = {
        CombinedBrowserToolbar(
            canGoBack = state.canGoBack || (chrome.tabCount > 1 && !chrome.isCurrentTabPinned), canGoForward = state.canGoForward,
            onBack = { if (state.isOmnibarFocused) finishEditing() else navigation.onBack() },
            onBackLongPress = { finishEditing(); navigation.onBackLongPress() },
            onForward = { finishEditing(); navigation.onForward() }, onHome = { finishEditing(); navigation.onHome() },
            onTabs = { finishEditing(); navigation.onTabs() }, onNewTab = { finishEditing(); navigation.onNewTab() },
            onMenu = { finishEditing(); navigation.onMenu() }, tabCount = chrome.tabCount,
            swipeTabs = chrome.swipeTabs, onSwitchTab = { navigation.onSwitchTab(it).also { switched -> if (switched) finishEditing() } },
            isEditing = state.isOmnibarFocused,
            isIncognito = chrome.isIncognito,
            progress = {
                    AnimatedVisibility(
                        visible = showProgress && state.isProgressVisible,
                        enter = fadeIn(animationSpec = BrowserMotion.chromeFade()),
                        exit = fadeOut(animationSpec = BrowserMotion.chromeFade()),
                    ) {
                        if (state.progress <= 0) LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                        ) else LinearProgressIndicator(
                            progress = { state.progress / 100f },
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            gapSize = 0.dp,
                            drawStopIndicator = {},
                        )
                    }
            },
            address = address,
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(modifier = Modifier.fillMaxSize()) {

        // --- top bar ---
        // Keep the underlying WebView nonzero in a small PiP window. Reserving
        // address/toolbar height there makes Chromium exit HTML fullscreen.
        AnimatedVisibility(
            visible = chromeShown,
            enter = expandVertically(animationSpec = BrowserMotion.chromeSpatial(), expandFrom = Alignment.Top),
            exit = shrinkVertically(animationSpec = BrowserMotion.chromeSpatial(), shrinkTowards = Alignment.Top),
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                    ),
                ),
        ) {
            if (home.show && !chrome.bottomAddressBar) {
                // Give IME focus to the editor at its final size on the first frame.
                if (topAddressVisible) addressBar()
            } else AnimatedVisibility(
                visible = topAddressVisible,
                enter = expandVertically(animationSpec = BrowserMotion.chromeSpatial(), expandFrom = Alignment.Top),
                exit = shrinkVertically(animationSpec = BrowserMotion.chromeSpatial(), shrinkTowards = Alignment.Top),
            ) {
                Box(Modifier.reportsCollapsibleHeight(state)) {
                    addressBar()
                }
            }

            // Absent rather than empty outside 1..99: a zero-width or full bar sitting
            // under the omnibar reads as a stalled page.
            AnimatedVisibility(
                visible = !chrome.bottomAddressBar && showProgress && state.isProgressVisible,
                enter = fadeIn(animationSpec = BrowserMotion.chromeFade()),
                exit = fadeOut(animationSpec = BrowserMotion.chromeFade()),
            ) {
                if (state.progress <= 0) LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                ) else LinearProgressIndicator(
                    progress = { state.progress / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    // MD3 1.3+ draws a track gap and a stop dot by default. Both are for
                    // a determinate task indicator; on a page-load bar spanning the full
                    // window they read as artefacts, so both are off.
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }
            if (topAddressVisible && !state.isOmnibarFocused) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
        }
        }

        // --- page ---
        //
        // AndroidView owns only a stable empty holder; the WebView is attached into it by
        // the update block. Handing the WebView to `factory` directly would be the obvious
        // move and is a trap: on instance replacement (renderer death) Compose can create
        // the new node before disposing the old one, and the WebView would still have a
        // parent, which throws. A holder that never changes identity cannot hit that.
        //
        // This also leaves WebViewPool untouched — it still hands out detached instances
        // and takes them back, exactly as the View implementation used it.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            AndroidView(
                factory = { context ->
                    PullToRefreshLayout(context)
                },
                modifier = Modifier.fillMaxSize(),
                update = { refresh ->
                    val pageFailed = state.pageFailure != null
                    refresh.importantForAccessibility = if (pageFailed) {
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    } else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    webView.importantForAccessibility = if (pageFailed) {
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    } else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    refresh.setColorSchemeColors(pullIndicatorColor)
                    refresh.setProgressBackgroundColorSchemeColor(pullIndicatorBackground)
                    refresh.pageScrollsUp = { webView.canScrollVertically(-1) }
                    refresh.innerScrollsUp = { x, y, report ->
                        // One hit-test at press, in the page's own CSS viewport rather than dp:
                        // an inner overflow box that can still scroll up, or a region this
                        // coarse check cannot resolve (iframe, pinch zoom), keeps this drag.
                        val script = "(function(){" +
                            "var w=${webView.width},h=${webView.height};" +
                            "if(!(w>0)||!(h>0))return false;" +
                            "if(window.visualViewport&&Math.abs(window.visualViewport.scale-1)>0.01)return true;" +
                            "var e=document.elementFromPoint(${x}*window.innerWidth/w,${y}*window.innerHeight/h);" +
                            "while(e&&e!==document.documentElement){" +
                            "if(e.tagName==='IFRAME'||e.tagName==='FRAME')return true;" +
                            "var s=getComputedStyle(e);" +
                            "if((s.overflowY==='auto'||s.overflowY==='scroll')&&e.scrollHeight>e.clientHeight+1" +
                            "&&e.scrollTop>0)return true;e=e.parentElement;}return false;})()"
                        webView.evaluateJavascript(script) { value -> report(value == "true") }
                    }
                    refresh.arm = chrome.onPullRefreshStart
                    refresh.onRefresh = chrome.onPullToRefresh
                    if (refresh.isEnabled != pullEnabled) {
                        if (!pullEnabled) refresh.cancelPull()
                        refresh.isEnabled = pullEnabled
                    }
                    val holder = refresh.content
                    holder.tag = webViewAttachmentRevision
                    if (holder.getChildAt(0) !== webView) {
                        refresh.cancelPull()
                        holder.removeAllViews()
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        holder.addView(
                            webView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                },
            )

            PageOverlay(visible = home.show) {
                HomeDashboard(
                    shortcuts = home.shortcuts,
                    onOpen = home.onOpenShortcut,
                    onSave = home.onSaveShortcut,
                    onRemove = home.onRemoveShortcut,
                    isIncognito = chrome.isIncognito,
                    currentSearchEngine = home.searchEngine,
                    availableSearchEngines = home.availableSearchEngines,
                    onSearchEngineChange = home.onSearchEngineChange,
                    onSearchClick = { state.revealToolbar(); state.onOmnibarFocusChange(true) },
                    onScanQr = navigation.onScanQr,
                    onAddShortcut = home.onAddShortcut,
                    bottomAddressBar = chrome.bottomAddressBar,
                    modifier = Modifier.fillMaxSize().semantics {
                        if (state.isOmnibarFocused && !chrome.bottomAddressBar) hideFromAccessibility()
                    },
                )
            }
            PageOverlay(visible = pageTools.localHtmlRestoring || pageTools.localHtmlNeedsReselection) {
                LocalHtmlRestoreCard(pageTools.localHtmlRestoring, pageTools.onReselectLocalHtml)
            }
            // PageOverlay keeps these five inside the page box: a plain AnimatedVisibility here
            // resolves to the ColumnScope overload of the outer layout instead.
            // The cast FAB folds into the browser-actions entry while immersive, so the
            // corner never stacks two floating buttons.
            PageOverlay(
                visible = pageTools.elementPicker != null,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    // The toolbar below carries the bottom inset while it is on screen; with it
                    // hidden the picker bar is the last thing above the navigation bar and has to
                    // carry the inset itself.
                    .windowInsetsPadding(
                        if (chromeShown) WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                        else WindowInsets.safeDrawing
                    )
                    .padding(16.dp),
                enter = BrowserMotion.floatingBarEnter(),
                exit = BrowserMotion.floatingBarExit(),
            ) {
                // The state is remembered past the end of the pick so the bar fades out showing what
                // was chosen, rather than swapping to the empty prompt on its way off screen.
                val last = remember { mutableStateOf<ElementPickerState>(ElementPickerState.Picking) }
                SideEffect { pageTools.elementPicker?.let { last.value = it } }
                DisposableEffect(Unit) { onDispose { pickerBarHeightPx = 0 } }
                Box(Modifier.onSizeChanged { pickerBarHeightPx = it.height }) {
                    ElementPickerBar(
                        state = last.value,
                        onParent = pageTools.onPickerParent,
                        onChild = pageTools.onPickerChild,
                        onBlock = pageTools.onPickerBlock,
                        inspect = pageTools.inspectPicking,
                        onCancel = pageTools.onPickerCancel,
                    )
                }
            }

            PageOverlay(
                visible = translationBarVisible,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    // The page box extends under the system navigation bar when the browser
                    // chrome is hidden; with the toolbar on screen it already carries the inset.
                    .windowInsetsPadding(
                        if (chromeShown) WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                        else WindowInsets.safeDrawing
                    )
                    .padding(16.dp),
                enter = BrowserMotion.floatingBarEnter(),
                exit = BrowserMotion.floatingBarExit(),
            ) {
                DisposableEffect(Unit) { onDispose { translationBarHeightPx = 0 } }
                TranslationFloatingBar(
                    translating = pageTools.translationTranslating,
                    onStop = pageTools.onStopTranslation,
                    onRestore = pageTools.onRestoreTranslation,
                    modifier = Modifier.onSizeChanged { translationBarHeightPx = it.height },
                )
            }

            PageOverlay(
                // Not while a pick is running: this corner button is drawn over the picker's bar and
                // would cover the end of it.
                visible = pageTools.mediaCount > 0 && !home.show && !state.isOmnibarFocused && !immersiveActive
                    && pageTools.elementPicker == null,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp + pageToolLift),
                enter = fadeIn(animationSpec = BrowserMotion.chromeFade()) +
                    scaleIn(animationSpec = BrowserMotion.localArrive(), initialScale = BrowserMotion.LOCAL_SCALE),
                exit = fadeOut(animationSpec = BrowserMotion.localDepart()) +
                    scaleOut(animationSpec = BrowserMotion.localDepart(), targetScale = BrowserMotion.LOCAL_SCALE),
            ) {
                FloatingActionButton(
                    shape = MaterialTheme.shapes.medium,
                    onClick = pageTools.onCast,
                    modifier = Modifier.browserFocusRing(MaterialTheme.shapes.medium),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    elevation = FloatingActionButtonDefaults.elevation(
                        defaultElevation = 0.dp,
                        pressedElevation = 0.dp,
                        focusedElevation = 0.dp,
                        hoveredElevation = 0.dp,
                    ),
                ) {
                    BadgedBox(badge = { if (pageTools.mediaCount > 1) Badge(containerColor = MaterialTheme.colorScheme.surfaceContainer, contentColor = MaterialTheme.colorScheme.onSurface) { Text(pageTools.mediaCount.toString()) } }) {
                        Icon(
                            painterResource(R.drawable.ic_ui_cast),
                            contentDescription = stringResource(R.string.cast_detected_sources, pageTools.mediaCount),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }

            // Leave immersive mode directly and restore the browser chrome. The
            // 56dp FAB with a 24dp icon satisfies the
            // touch-target floor, and the insets padding keeps it clear of cutouts.
            PageOverlay(
                visible = immersiveActive && !state.isChromeRevealed,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal,
                        ),
                    )
                    .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 20.dp + pageToolLift),
                enter = fadeIn(animationSpec = BrowserMotion.chromeFade()) +
                    scaleIn(animationSpec = BrowserMotion.localArrive(), initialScale = BrowserMotion.LOCAL_SCALE),
                exit = fadeOut(animationSpec = BrowserMotion.localDepart()) +
                    scaleOut(animationSpec = BrowserMotion.localDepart(), targetScale = BrowserMotion.LOCAL_SCALE),
            ) {
                FloatingActionButton(
                    shape = MaterialTheme.shapes.medium,
                    onClick = chrome.onExitBrowserFullscreen,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    elevation = FloatingActionButtonDefaults.elevation(
                        defaultElevation = 0.dp,
                        pressedElevation = 0.dp,
                        focusedElevation = 0.dp,
                        hoveredElevation = 0.dp,
                    ),
                    modifier = Modifier.browserFocusRing(MaterialTheme.shapes.medium).testTag("browser_fullscreen_fab"),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_ui_fullscreen),
                        contentDescription = stringResource(R.string.browser_fullscreen_exit),
                        modifier = Modifier.size(24.dp),
                    )
                }
            }

            PageOverlay(
                visible = state.pageFailure != null,
                enter = EnterTransition.None,
                exit = ExitTransition.None,
            ) {
                state.pageFailure?.let { PageRecovery(it, navigation.onRetryPage, navigation.onHome, navigation.onOpenSiteSettings) }
            }

            PageOverlay(visible = state.isOmnibarFocused && !chrome.isVideoFullscreen) {
                // Share the editor's window: Popup outside-touch callbacks also
                // receive keyboard and clear-button taps, cancelling their input.
                val finishEditingLabel = stringResource(R.string.ui_finish_address_editing)
                BoxWithConstraints(Modifier.fillMaxSize()
                    .then(if (home.show && !chrome.bottomAddressBar) Modifier.background(MaterialTheme.colorScheme.surface) else Modifier)) {
                    Box(
                        Modifier.matchParentSize()
                            .semantics { contentDescription = finishEditingLabel }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = ::finishEditing,
                            ),
                    )
                    if (suggestions.bookmarkManager != null && state.omnibarValue.text.isNotBlank() && maxHeight >= 56.dp) {
                        SmartSuggestions(
                            query = state.omnibarValue.text,
                            bookmarkManager = suggestions.bookmarkManager,
                            historyManager = suggestions.historyManager,
                            searchEngine = home.searchEngine,
                            bookmarkSuggestionsEnabled = suggestions.bookmarkSuggestionsEnabled,
                            historySuggestionsEnabled = suggestions.historySuggestionsEnabled,
                            onlineSuggestionsEnabled = suggestions.onlineSuggestionsEnabled,
                            suggestionProvider = suggestions.suggestionProvider,
                            isIncognito = chrome.isIncognito,
                            hasComposingText = state.omnibarValue.composition != null,
                            onFillSuggestion = { text ->
                                state.onOmnibarValueChange(androidx.compose.ui.text.input.TextFieldValue(
                                    text, androidx.compose.ui.text.TextRange(text.length)))
                                keyboard?.show()
                            },
                            onSuggestionAction = { action ->
                                when (action) {
                                    is SuggestionAction.Visit -> navigation.onNavigate(action.url)
                                    is SuggestionAction.Search -> suggestions.onOmnibarSearch(action.query)
                                }
                                finishEditing()
                            },
                            maxHeight = (maxHeight - 8.dp).coerceAtMost(400.dp),
                            modifier = Modifier.align(if (chrome.bottomAddressBar) Alignment.BottomCenter else Alignment.TopCenter)
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                                .padding(vertical = 4.dp),
                        )
                    }
                }
            }
        }

        if (pageTools.speechControls != null && !chrome.isVideoFullscreen && !state.isOmnibarFocused && !imeVisible) {
            Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(
                if (chromeShown) WindowInsetsSides.Horizontal else WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .onSizeChanged { speechBarHeightPx = it.height }) { pageTools.speechControls.invoke() }
        } else SideEffect { speechBarHeightPx = 0 }

        // --- bottom bar ---
        //
        // The bottom inset still resizes the page while its keyboard covers the dock.
        val keyboardCoversDock = chrome.bottomAddressBar && !state.isOmnibarFocused && imeVisible
        AnimatedVisibility(
            visible = chromeShown,
            enter = expandVertically(animationSpec = BrowserMotion.chromeSpatial(), expandFrom = Alignment.Bottom),
            exit = shrinkVertically(animationSpec = BrowserMotion.chromeSpatial(), shrinkTowards = Alignment.Bottom),
        ) {
        Column(Modifier.background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .onSizeChanged { bottomChromeHeightPx = it.height }) {
            if (chrome.bottomAddressBar && !keyboardCoversDock) combinedBar()
            // Typing is the common case and findAllAsync walks the document. Debounce the
            // page call while keeping the field's own text immediate; clearing is not
            // debounced so closing the bar releases the find session at once.
            // Keep this effect keyed on isFindBarVisible + findQuery outside the omnibar
            // focus animation so focusing/unfocusing the address bar does not re-run search.
            LaunchedEffect(state.isFindBarVisible, state.findQuery) {
                if (!state.isFindBarVisible) return@LaunchedEffect
                if (state.findQuery.isEmpty()) {
                    find.onQueryChange("")
                } else {
                    delay(200)
                    find.onQueryChange(state.findQuery)
                }
            }
            // Find bar appears above the toolbar
            AnimatedVisibility(
                visible = state.isFindBarVisible && !state.isOmnibarFocused,
                // The bar grows the chrome above the toolbar, so a slide would ride on that growth.
                enter = fadeIn(BrowserMotion.localArrive()),
                exit = fadeOut(BrowserMotion.localDepart()),
            ) {
                FindBar(
                    query = state.findQuery,
                    onQueryChange = state::onFindQueryChange,
                    matchCount = state.findMatchCount,
                    currentMatch = state.findCurrentMatch,
                    onNext = find.onNext,
                    onPrevious = find.onPrevious,
                    onClose = find.onClose,
                )
            }

            // Revealed immersive chrome carries its own way back: collapse without
            // touching the preference, or turn it off for good. No auto-hide timer.
            // Placed above the toolbar, which owns the bottom safe-area padding.
            if (chromeForced && !keyboardCoversDock) androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BrowserSecondaryButton(
                    onClick = {
                        finishEditing()
                        // Same exit order as the back gesture: the find bar goes first.
                        if (state.isFindBarVisible) find.onClose() else state.hideChrome()
                        chrome.onContinueFullscreen()
                    },
                    modifier = Modifier.testTag("browser_fullscreen_continue"),
                ) {
                    Text(stringResource(R.string.browser_fullscreen_continue))
                }
                BrowserSecondaryButton(
                    onClick = { finishEditing(); chrome.onExitBrowserFullscreen() },
                    modifier = Modifier.testTag("browser_fullscreen_exit"),
                ) {
                    Text(stringResource(R.string.browser_fullscreen_exit))
                }
            }

            // A page field or the find bar owns the bottom while its keyboard is up, so the
            // independent navigation row gives that space back and returns with the keyboard.
            if (!chrome.bottomAddressBar && !state.isOmnibarFocused && !imeVisible) BrowserToolbar(
                canGoBack = state.canGoBack || (chrome.tabCount > 1 && !chrome.isCurrentTabPinned),
                canGoForward = state.canGoForward,
                onBack = navigation.onBack,
                onBackLongPress = { finishEditing(); navigation.onBackLongPress() },
                onForward = { finishEditing(); navigation.onForward() },
                onHome = { finishEditing(); navigation.onHome() },
                onTabs = { finishEditing(); navigation.onTabs() },
                onNewTab = { finishEditing(); navigation.onNewTab() },
                swipeTabs = chrome.swipeTabs,
                onSwitchTab = { navigation.onSwitchTab(it).also { switched -> if (switched) finishEditing() } },
                tabCount = chrome.tabCount,
                isIncognito = chrome.isIncognito,
                onMenu = { finishEditing(); navigation.onMenu() },
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surface)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Bottom,
                        ),
                    ),
            ) else Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)))
        }
        }
    }
    if (snackbarHostState != null && !suppressSnackbar) {
        val fabVisible = pageTools.mediaCount > 0 && !home.show && !state.isOmnibarFocused &&
            !immersiveActive && pageTools.elementPicker == null
        val pickerBarLift = if (pageTools.elementPicker != null && pickerBarHeightPx > 0) {
            with(density) { pickerBarHeightPx.toDp() } + 16.dp
        } else 0.dp
        val overlayLift = maxOf(pageToolLift, when {
            pageTools.elementPicker != null -> pickerBarLift
            fabVisible -> pageToolLift + 72.dp
            immersiveActive && !state.isChromeRevealed -> pageToolLift + 72.dp
            else -> 0.dp
        })
        // The dock tracks each IME frame. Read its height when measuring the snackbar so
        // keyboard motion doesn't recompose the whole browser screen.
        val snackbarPadding = remember(density, chromeShown, overlayLift) {
            object : PaddingValues by PaddingValues(0.dp) {
                override fun calculateBottomPadding() = with(density) {
                    val lift = if (chromeShown) bottomChromeHeightPx.toDp() + overlayLift else overlayLift
                    speechBarHeightPx.toDp() + lift
                }
            }
        }
        SwipeDismissSnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        if (chromeShown) WindowInsetsSides.Horizontal
                        else WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal,
                    ),
                )
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .padding(snackbarPadding),
        )
    }
    }
}

/**
 * Reports a collapsible bar's own height while it still has one.
 *
 * Collapsing the address bar changes the page's viewport, and Chromium answers by shifting the
 * page's scroll offset — through the same scroll callback a finger comes through. The state needs
 * that height to tell the page's compensating shift apart from the user scrolling back up, so both
 * placements of the bar report it in the same way. A collapsed bar reports zero and is ignored, so
 * the last height it had while it was on screen is the one that sticks.
 */
@Composable
private fun Modifier.reportsCollapsibleHeight(state: BrowserState): Modifier {
    val density = LocalDensity.current.density
    return onSizeChanged { size ->
        if (size.height > 0) state.onCollapsibleChromeHeightChanged(size.height, density)
    }
}

@Composable
private fun LocalHtmlRestoreCard(restoring: Boolean, onReselect: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(if (restoring) R.string.local_html_restore_waiting else R.string.local_html_restore_unavailable),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            if (!restoring) BrowserPrimaryButton(onClick = onReselect, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.local_html_reselect_action))
            }
        }
    }
}

/**
 * A surface the page area stacks over the WebView.
 *
 * Named so the call site keeps the box scope it needs for alignment: inside a `Box` nested in a
 * `Column`, a plain `AnimatedVisibility` resolves to the column's overload instead.
 */
@Composable
private fun PageOverlay(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enter: EnterTransition = fadeIn(animationSpec = BrowserMotion.chromeFade()),
    exit: ExitTransition = fadeOut(animationSpec = BrowserMotion.chromeFade()),
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(visible = visible, modifier = modifier, enter = enter, exit = exit) { content() }
}
