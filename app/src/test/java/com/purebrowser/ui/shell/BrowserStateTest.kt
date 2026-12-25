package com.purebrowser.ui.shell

import android.app.Application
import com.purebrowser.core.PageFailure
import com.purebrowser.core.PageFailureKind
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserStateTest {
    @Test fun reselectingAnUnfinishedDocumentKeepsItsNavigationBoundary() {
        val state = BrowserState()
        val old = "https://original.test/"
        val target = "https://pending.test/"
        state.onPageStarted(old)
        state.onNavigationRequested(target)
        val previous = state.pendingPreviousDocumentUrl
        state.onPageStarted("https://other-tab.test/")
        state.onPageStarted(target, previous)
        assertFalse(state.acceptsDocumentCallback(old))
        assertTrue(state.acceptsDocumentCallback(target))
        val redirect = "https://redirect.test/"
        assertTrue(state.acceptsDocumentCallback(redirect))
        state.onPageStarted(redirect)
        state.onPageFinished(redirect, false, false)
        assertTrue(state.acceptsDocumentCallback(old))
        state.onNavigationRequested(target)
        state.onLoadStopped()
        assertFalse(state.isLoading)
        assertNull(state.pendingPreviousDocumentUrl)
    }

    @Test fun revisitingABareHostAcceptsCanonicalCallbacksAndClearsRecovery() {
        val state = BrowserState()
        val canonical = "https://example.com/"
        state.onPageStarted(canonical)
        state.onPageFinished(canonical, false, false)
        state.pageFailure = PageFailure(canonical, PageFailureKind.NETWORK, "ERR")
        state.onNavigationRequested("https://example.com")
        assertTrue(state.acceptsDocumentCallback(canonical))
        state.onPageStarted(canonical)
        state.onPageCommitVisible(canonical)
        assertNull(state.pageFailure)
        state.onHistoryUpdated(canonical, false, false)
        state.onPageFinished(canonical, false, false)
        assertEquals(canonical, state.currentUrl)
        assertFalse(state.isLoading)

        state.onNavigationRequested("https://example.com/next")
        assertFalse(state.acceptsDocumentCallback("https://EXAMPLE.com:443"))
        assertTrue(state.acceptsDocumentCallback("https://example.com/next/"))
    }

    private fun loadedState() = BrowserState().apply {
        onPageStarted("https://example.com/start")
        onTitleChanged("Page title")
        onPageFinished(currentUrl, false, false)
    }

    @Test
    fun titleDisplayAndFullUrlEditingAreIndependent() {
        val state = loadedState()
        assertEquals("Page title", state.pageTitle)
        state.onOmnibarFocusChange(true)
        assertEquals("https://example.com/start", state.omnibarValue.text)
        assertEquals(TextRange(0, state.currentUrl.length), state.omnibarValue.selection)
        state.onOmnibarValueChange(TextFieldValue("unfinished query"))
        state.onOmnibarFocusChange(true)
        state.onHistoryUpdated("https://example.com/next", true, false)
        state.onTitleChanged("New title")
        state.onPageFinished(state.currentUrl, true, false)
        assertEquals("unfinished query", state.omnibarValue.text)
        state.onOmnibarFocusChange(false)
        assertEquals("New title", state.pageTitle)
        state.onOmnibarFocusChange(true)
        assertEquals("https://example.com/next", state.omnibarValue.text)
    }

    @Test
    fun navigationClearsTheOldTitleAndABlankOneIsNotATitle() {
        val state = loadedState()
        state.onPageStarted("https://other.example/page")
        assertNull(state.pageTitle)
        state.onTitleChanged("  ")
        assertNull(state.pageTitle)
    }

    @Test
    fun composingInputSurvivesFocusRefreshAndPageUpdatesUntilExplicitClear() {
        val state = loadedState()
        state.onOmnibarFocusChange(true)
        val composing = TextFieldValue("zhong", TextRange(5), TextRange(0, 5))
        state.onOmnibarValueChange(composing)
        state.onOmnibarFocusChange(true)
        state.onPageFinished("https://example.com/new", true, false)
        assertEquals(composing, state.omnibarValue)
        state.clearOmnibar()
        assertTrue(state.isOmnibarFocused)
        assertEquals("", state.omnibarValue.text)
        assertNull(state.omnibarValue.composition)
    }

    @Test
    fun navigationClearsFindResultsFromThePreviousDocument() {
        val state = loadedState()
        state.showFindBar()
        state.onFindQueryChange("old phrase")
        state.onFindResultUpdate(3, 10)
        state.onPageStarted("https://other.example/new")
        assertFalse(state.isFindBarVisible)
        assertEquals("", state.findQuery)
        assertEquals(0, state.findMatchCount)
        assertEquals(0, state.findCurrentMatch)
    }

    @Test
    fun scrollDirectionUsesDensityAndHysteresis() {
        val state = loadedState()
        state.onPageScroll(60, 0, 2f)
        assertFalse(state.isToolbarHidden)
        state.onPageScroll(110, 60, 2f)
        assertTrue(state.isToolbarHidden)
        state.onPageScroll(100, 110, 2f)
        assertTrue(state.isToolbarHidden)
        state.onPageScroll(55, 100, 2f)
        assertFalse(state.isToolbarHidden)
        state.onPageScroll(200, 55, 2f)
        assertTrue(state.isToolbarHidden)
        state.onPageScroll(0, 200, 2f)
        assertFalse(state.isToolbarHidden)
    }

    @Test
    fun thePagesShiftFromCollapsingCannotUndoTheCollapse() {
        // Measured on device: collapsing the chrome changes the WebView's height, and Chromium
        // compensates a moment later by shifting the page back about 34 dp — through the same
        // scroll listener the finger comes through. With a reveal threshold under that shift the
        // collapse undoes itself: hiding shifts the page back past the threshold, the chrome
        // returns, the shift reverses, the user's continuing drag hides it again, once a second
        // for as long as the finger keeps moving. This is that loop.
        val state = loadedState()
        state.onCollapsibleChromeHeightChanged(heightPx = 147, density = 2.625f) // a 56 dp bar
        var y = 400
        state.onPageScroll(y, 0, 2.625f) // drag down far enough to collapse it
        assertTrue(state.isToolbarHidden)
        repeat(4) { cycle ->
            // The page shifts back because the chrome collapsed under it.
            state.onPageScroll(y - 90, y, 2.625f)
            assertTrue(
                "cycle $cycle: a shift the collapse itself caused must not reveal the chrome",
                state.isToolbarHidden,
            )
            // The finger keeps moving down, which is what closes the loop on device.
            y += 120
            state.onPageScroll(y, y - 120 - 90, 2.625f)
            assertTrue("cycle $cycle: and the drag must not re-open it either", state.isToolbarHidden)
        }
        // A real upward scroll still brings it back, and does not need to be a large one.
        state.onPageScroll(y - 220, y, 2.625f)
        assertFalse("scrolling up for real still reveals the chrome", state.isToolbarHidden)
    }

    @Test
    fun editingFindingAndLoadingKeepToolbarVisible() {
        val state = loadedState()
        state.onPageScroll(200, 0, 1f)
        assertTrue(state.isToolbarHidden)
        state.onOmnibarFocusChange(true)
        state.onPageScroll(400, 200, 1f)
        assertFalse(state.isToolbarHidden)
        state.onOmnibarFocusChange(false)
        state.showFindBar()
        state.onPageScroll(600, 400, 1f)
        assertFalse(state.isToolbarHidden)
        state.hideFindBar()
        state.onPageStarted("https://example.com/new")
        state.onPageScroll(800, 600, 1f)
        assertFalse(state.isToolbarHidden)
    }

    @Test
    fun theFailureOverlayStaysUntilAnotherDocumentIsOnScreen() {
        val state = loadedState()
        state.onPageStarted("https://example.com/gone")
        state.pageFailure = PageFailure("https://example.com/gone", PageFailureKind.NETWORK, "ERR")
        // A retry starts on the same URL: the engine is still showing its own error page, so the
        // overlay must not uncover it while the retry runs.
        state.onPageStarted("https://example.com/gone")
        assertNotNull(state.pageFailure)
        state.onPageCommitVisible("https://example.com/gone")
        assertNull(state.pageFailure)
        // Another destination also keeps the engine's previous error document covered.
        state.pageFailure = PageFailure("https://example.com/gone", PageFailureKind.NETWORK, "ERR")
        state.onNavigationRequested("https://example.com/next")
        assertNotNull(state.pageFailure)
        state.onPageStarted("https://example.com/next")
        assertNotNull(state.pageFailure)
        state.onPageCommitVisible("https://example.com/next")
        assertNull(state.pageFailure)
    }

    @Test
    fun theProgressBarIsVisibleBeforeTheFirstPercentage() {
        val state = loadedState()
        state.onNavigationRequested("https://example.com/slow")
        assertTrue(state.isProgressVisible)
        assertEquals(0, state.progress)
        // Chromium can report 10% and wait for response headers before onPageStarted.
        state.onProgressChanged(10)
        assertTrue(state.isProgressVisible)
        state.onPageStarted("https://example.com/slow")
        state.onProgressChanged(40)
        assertTrue(state.isProgressVisible)
        state.onProgressChanged(100)
        assertFalse(state.isProgressVisible)
        assertTrue(state.hasOngoingNavigation)
        state.onPageFinished("https://example.com/slow", true, false)
        assertFalse(state.hasOngoingNavigation)
    }

    @Test
    fun awaitingDocumentFinishNotifiesComposeSnapshotsOnPageFinished() {
        val state = loadedState()
        val observed = mutableListOf<Boolean>()
        val observer = androidx.compose.runtime.snapshots.SnapshotStateObserver { it() }
        observer.start()
        try {
            fun readOngoing() {
                observer.observeReads(state, onValueChangedForScope = { observed += state.hasOngoingNavigation }) {
                    observed += state.hasOngoingNavigation
                }
            }
            state.onPageStarted("https://example.com/nav")
            state.onProgressChanged(100)
            assertFalse(state.isLoading)
            assertTrue(state.hasOngoingNavigation)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()

            observed.clear()
            readOngoing()
            assertEquals(listOf(true), observed)

            // Same URL and history, only awaitingDocumentFinish flips -> snapshot observer must fire.
            state.onPageFinished("https://example.com/nav", false, false)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            assertFalse(state.hasOngoingNavigation)
            assertEquals(listOf(true, false), observed)
        } finally {
            observer.stop()
        }
    }

    @Test
    fun resetForModeSwitchClearsUrlTitleFailureAndOngoingState() {
        val state = loadedState()
        state.pageFailure = PageFailure(state.currentUrl, PageFailureKind.NETWORK, "ERR")
        state.showFindBar()
        state.resetForModeSwitch()
        assertEquals("about:blank", state.currentUrl)
        assertNull(state.pageTitle)
        assertNull(state.pageFailure)
        assertFalse(state.isLoading)
        assertFalse(state.hasOngoingNavigation)
        assertFalse(state.canGoBack)
        assertFalse(state.canGoForward)
        assertFalse(state.isFindBarVisible)
    }

    @Test
    fun addressHostHidesDefaultPortsForUppercaseSchemes() {
        assertEquals("example.com", addressHost("HTTPS://example.com:443/path"))
        assertEquals("example.com", addressHost("HTTP://example.com:80/path"))
        assertEquals("example.com:8443", addressHost("HTTPS://example.com:8443/path"))
        assertEquals("example.com:8080", addressHost("HTTP://example.com:8080/path"))
    }

    @Test
    fun formatJsonRequiresCompleteInputAndRejectsTrailingContent() {
        assertNotNull(com.purebrowser.ui.devtools.formatJson("""{"a": 1}"""))
        assertNotNull(com.purebrowser.ui.devtools.formatJson("""  [1, 2, 3]  """))
        assertNull(com.purebrowser.ui.devtools.formatJson("""{"a": 1} trailing"""))
        assertNull(com.purebrowser.ui.devtools.formatJson("""{"a": 1} // comment"""))
        assertNull(com.purebrowser.ui.devtools.formatJson("""123"""))
    }

    @Test
    fun pendingNavigationRejectsTheDepartingDocumentButAcceptsARedirect() {
        val state = loadedState()
        val previous = state.currentUrl
        state.onNavigationRequested("https://example.com/slow")
        state.onNavigationRequested("https://example.com/replacement")
        assertFalse(state.acceptsDocumentCallback(previous))
        assertTrue(state.acceptsDocumentCallback(state.currentUrl))
        val redirected = "https://redirect.example/final"
        assertTrue(state.acceptsDocumentCallback(redirected))
        state.onPageStarted(redirected)
        state.onPageFinished(redirected, true, false)
        assertEquals(redirected, state.currentUrl)
        assertFalse(state.isLoading)
    }

    @Test
    fun reloadAndReturningToTheDepartingDocumentRemainValid() {
        val state = loadedState()
        val original = state.currentUrl
        state.onNavigationRequested(original)
        assertTrue(state.acceptsDocumentCallback(original))
        state.onPageStarted(original)
        state.onNavigationRequested("https://example.com/slow")
        state.onNavigationRequested(original)
        assertTrue(state.acceptsDocumentCallback(original))
        state.onPageStarted(original)
        state.onPageFinished(original, false, false)
        assertEquals(original, state.currentUrl)
        assertFalse(state.isLoading)
    }

    @Test
    fun sameDocumentCompletionAndTabSelectionReleaseThePendingBoundary() {
        val state = loadedState()
        val original = state.currentUrl
        val anchor = "$original#section"
        state.onNavigationRequested(anchor)
        assertTrue(state.acceptsDocumentCallback(anchor))
        state.onHistoryUpdated(anchor, true, false)
        state.onPageFinished(anchor, true, false)
        assertTrue(state.acceptsDocumentCallback(original))
        state.onHistoryUpdated(original, false, true)
        assertEquals(original, state.currentUrl)

        state.onNavigationRequested("https://example.com/slow")
        assertFalse(state.acceptsDocumentCallback(original))
        // Selecting a resident tab writes its document directly, outside the callback boundary.
        state.onPageStarted(original)
        assertTrue(state.acceptsDocumentCallback(original))
    }

    @Test
    fun stoppingAPendingNavigationLetsTheVisibleDocumentFinishAndSubmitAgain() {
        val state = loadedState()
        val original = state.currentUrl
        state.onNavigationRequested("https://example.com/slow")
        state.onLoadStopped()
        assertFalse(state.hasOngoingNavigation)
        assertTrue(state.acceptsDocumentCallback(original))
        state.onPageFinished(original, false, false)
        assertEquals(original, state.currentUrl)
        state.onProgressChanged(10)
        assertTrue(state.isLoading)
    }

    @Test
    fun anErrorDocumentCommitDoesNotDismissRecovery() {
        val state = loadedState()
        val url = "https://example.com/unreachable"
        repeat(2) {
            state.onNavigationRequested(url)
            state.onPageStarted(url)
            state.onPageError()
            assertFalse(state.hasOngoingNavigation)
            val failure = PageFailure(url, PageFailureKind.NETWORK, "ERR_CONNECTION_REFUSED")
            state.pageFailure = failure
            // This is the observed WebView order, including a commit after finish.
            state.onPageFinished(url, true, false)
            state.onProgressChanged(100)
            state.onPageCommitVisible(url)
            assertEquals(failure, state.pageFailure)
            assertFalse(state.isLoading)
        }
        state.onNavigationRequested(url)
        state.onPageCommitVisible(url) // A late commit from the previous attempt.
        assertNotNull(state.pageFailure)
        state.onPageStarted(url)
        state.onPageFinished(url, true, false)
        state.onPageCommitVisible(url)
        assertNull(state.pageFailure)
    }

    @Test
    fun pageInitiatedLoadingIgnoresLateProgressUntilTheStoppedLoadFinishes() {
        val state = loadedState()
        state.onProgressChanged(10)
        assertTrue(state.isLoading)
        state.onPageError()
        state.onProgressChanged(80)
        assertFalse(state.isLoading)
        state.onNavigationRequested("https://example.com/retry")
        assertTrue(state.isLoading)
        state.onLoadStopped()
        state.onProgressChanged(90)
        assertFalse(state.isLoading)
        state.onProgressChanged(100)
        state.onPageFinished(state.currentUrl, true, false)
        state.onProgressChanged(10) // A new POST form submission after Stop.
        assertTrue(state.isLoading)
        state.onNavigationRequested("about:blank")
        assertNull(state.pageFailure)
    }

    @Test
    fun historyNavigationUpdatesControlsWithoutStartingLoad() {
        val state = loadedState()
        state.onHistoryUpdated("https://example.com/route", true, true)
        assertTrue(state.canGoBack)
        assertTrue(state.canGoForward)
        assertFalse(state.isLoading)
        assertEquals("https://example.com/route", state.currentUrl)
    }
    @Test
    fun immersiveFullscreenRevealsChromeForEditingAndResetsWhenVideoTakesOver() {
        val state = loadedState()
        // Normal browsing: focus and find never touch the reveal flag.
        state.onOmnibarFocusChange(true)
        assertFalse(state.isChromeRevealed)
        state.onOmnibarFocusChange(false)
        state.showFindBar()
        assertFalse(state.isChromeRevealed)
        state.hideFindBar()

        state.onImmersiveFullscreenChanged(true)
        assertTrue(state.isImmersiveFullscreen)
        assertFalse(state.isChromeRevealed)

        // Focusing the omnibar or opening find reveals the chrome.
        state.onOmnibarFocusChange(true)
        assertTrue(state.isChromeRevealed)
        state.onOmnibarFocusChange(false)
        state.hideChrome()
        assertFalse(state.isChromeRevealed)
        state.revealChrome()
        assertTrue(state.isChromeRevealed)
        // A reveal also forces the scroll-collapse flag visible.
        assertFalse(state.isToolbarHidden)
        state.hideChrome()

        state.showFindBar()
        assertTrue(state.isChromeRevealed)

        // Video fullscreen takes the screen: immersive deactivates and the reveal resets.
        state.onImmersiveFullscreenChanged(false)
        assertFalse(state.isImmersiveFullscreen)
        assertFalse(state.isChromeRevealed)
        // Coming back from video keeps the chrome hidden until asked for again.
        state.onImmersiveFullscreenChanged(true)
        assertFalse(state.isChromeRevealed)
    }
}
