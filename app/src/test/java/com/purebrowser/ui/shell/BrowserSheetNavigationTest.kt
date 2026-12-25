package com.purebrowser.ui.shell

import com.purebrowser.ui.shell.BrowserSheetNavigation.Destination.*
import org.junit.Assert.*
import org.junit.Test

class BrowserSheetNavigationTest {
    @Test fun settingsManagementPagesRestoreAndReturnThroughTheSameStack() {
        for (child in listOf(PASSWORDS, USER_SCRIPTS, FILTER_SETTINGS)) {
            val navigation = BrowserSheetNavigation()
            navigation.open(MENU)
            navigation.push(navigation.current!!, SETTINGS)
            val settings = navigation.current!!.route
            assertTrue(navigation.push(navigation.current!!, child))
            val recreated = BrowserSheetNavigation()
            recreated.restore(navigation.routes)
            assertEquals(child, recreated.current!!.destination)
            recreated.back(recreated.current!!)
            assertEquals(settings, recreated.current!!.route)
            assertFalse(recreated.current!!.forward)
            recreated.back(recreated.current!!)
            assertEquals(MENU, recreated.current!!.destination)
        }
    }

    @Test fun eachPopTravelsBackEvenWhenItsParentIsStillAChild() {
        for ((parent, child) in listOf(MORE_TOOLS to DEVELOPER_TOOLS, SETTINGS to TRANSLATION)) {
            val navigation = BrowserSheetNavigation()
            navigation.open(MENU)
            navigation.push(navigation.current!!, parent)
            assertTrue(navigation.current!!.forward)
            navigation.push(navigation.current!!, child)
            assertTrue(navigation.current!!.forward)
            navigation.back(navigation.current!!)
            assertEquals(parent, navigation.current!!.destination)
            assertFalse("Level 3 to 2 is a return", navigation.current!!.forward)
            navigation.back(navigation.current!!)
            assertFalse(navigation.current!!.forward)
            navigation.push(navigation.current!!, parent)
            assertTrue("A later push must reset direction", navigation.current!!.forward)
        }
    }

    @Test fun openingANewRootFromAChildUsesTheForwardDirection() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        navigation.push(navigation.current!!, SETTINGS)
        navigation.open(DOWNLOADS)
        assertTrue(navigation.current!!.forward)
        assertEquals(listOf(DOWNLOADS), navigation.routes.map { it.destination })
    }

    @Test fun settingsReturnsToMenuBeforeClosingTheBrowserOverlay() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        val menu = navigation.current!!
        assertTrue(navigation.push(menu, SETTINGS))
        assertTrue(navigation.back(navigation.current!!))
        assertEquals(MENU, navigation.current!!.destination)
        assertEquals(menu.route.key, navigation.current!!.route.key)
        assertTrue(navigation.back(navigation.current!!))
        assertNull(navigation.current)
    }

    @Test fun cancelledMenuAnimationCannotDismissTheChildOrRemountedParent() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        val oldMenu = navigation.current!!
        navigation.push(oldMenu, SETTINGS)
        assertFalse(navigation.back(oldMenu))
        assertEquals(SETTINGS, navigation.current!!.destination)
        val settings = navigation.current!!
        navigation.back(settings)
        assertFalse(navigation.back(oldMenu))
        assertFalse(navigation.back(settings))
        assertEquals(MENU, navigation.current!!.destination)
    }

    @Test fun delayedCallbackCannotDismissANewMenuOrNavigateFromAnOldOne() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        val oldMenu = navigation.current!!
        navigation.back(oldMenu)
        navigation.open(MENU)
        assertFalse(navigation.back(oldMenu))
        assertFalse(navigation.push(oldMenu, SETTINGS))
        assertFalse(navigation.close(oldMenu))
        assertEquals(MENU, navigation.current!!.destination)
    }

    @Test fun repeatedClicksOpenOnlyOneChildAndRepeatedDismissPopsOnlyOnce() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        val menu = navigation.current!!
        assertTrue(navigation.push(menu, BOOKMARKS))
        assertFalse(navigation.push(menu, HISTORY))
        val bookmarks = navigation.current!!
        assertTrue(navigation.back(bookmarks))
        assertFalse(navigation.back(bookmarks))
        assertEquals(listOf(MENU), navigation.routes.map { it.destination })
    }

    @Test fun closingAnActionLeavesTheWholeHierarchyAndInvalidatesAllCallbacks() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        val menu = navigation.current!!
        navigation.push(menu, HISTORY)
        val history = navigation.current!!
        assertTrue(navigation.close(history))
        assertNull(navigation.current)
        assertFalse(navigation.back(history))
        assertFalse(navigation.push(menu, SETTINGS))
    }

    @Test fun directEntryClosesToBrowserAndToolsHaveOneMenuParent() {
        val navigation = BrowserSheetNavigation()
        navigation.open(CAST)
        navigation.back(navigation.current!!)
        assertNull(navigation.current)
        navigation.open(MENU)
        navigation.push(navigation.current!!, DEVELOPER_TOOLS)
        navigation.back(navigation.current!!)
        assertEquals(MENU, navigation.current!!.destination)
        navigation.back(navigation.current!!)
        assertNull(navigation.current)
    }

    @Test fun recreationRetainsRouteStateKeysButNotOldCallbackOwnership() {
        val navigation = BrowserSheetNavigation()
        repeat(5) { navigation.open(MENU); navigation.clear() }
        navigation.open(MENU)
        navigation.push(navigation.current!!, SETTINGS)
        val oldOwner = navigation.current!!
        val recreated = BrowserSheetNavigation()
        recreated.restore(navigation.routes)
        assertEquals(navigation.routes, recreated.routes)
        assertFalse(recreated.back(oldOwner))
        recreated.back(recreated.current!!)
        recreated.push(recreated.current!!, DEVELOPER_TOOLS)
        assertTrue(recreated.current!!.route.key > oldOwner.route.key)
        assertEquals(2, recreated.routes.map { it.key }.distinct().size)
    }

    @Test fun threeLevelTranslationStackSurvivesRecreation() {
        val routes = listOf(
            BrowserSheetNavigation.Route(10, MENU),
            BrowserSheetNavigation.Route(11, SETTINGS),
            BrowserSheetNavigation.Route(12, TRANSLATION),
        )
        val navigation = BrowserSheetNavigation()
        navigation.restore(routes)
        assertEquals(TRANSLATION, navigation.current!!.destination)
        assertEquals(3, navigation.routes.size)
        navigation.back(navigation.current!!)
        assertEquals(SETTINGS, navigation.current!!.destination)
        navigation.back(navigation.current!!)
        assertEquals(MENU, navigation.current!!.destination)
    }

    @Test fun invalidThreeLevelStacksAreRejected() {
        val navigation = BrowserSheetNavigation()
        navigation.restore(listOf(
            BrowserSheetNavigation.Route(1, MENU),
            BrowserSheetNavigation.Route(2, SETTINGS),
            BrowserSheetNavigation.Route(3, DEVELOPER_TOOLS),
        ))
        assertNull(navigation.current)
    }

    @Test fun invalidRestoredRoutesDoNotTrapTheUserInADuplicateStack() {
        val navigation = BrowserSheetNavigation()
        navigation.restore(listOf(BrowserSheetNavigation.Route(1, MENU), BrowserSheetNavigation.Route(1, SETTINGS)))
        assertNull(navigation.current)
        navigation.restore(listOf(BrowserSheetNavigation.Route(-1, MENU)))
        assertNull(navigation.current)
    }

    @Test fun settingsCanOpenTranslationAndReturnToSettings() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        navigation.push(navigation.current!!, SETTINGS)
        val settings = navigation.current!!
        assertTrue(navigation.push(settings, TRANSLATION))
        val translation = navigation.current!!
        assertTrue(navigation.back(translation))
        assertEquals(SETTINGS, navigation.current!!.destination)
        assertEquals(settings.route.key, navigation.current!!.route.key)
        navigation.back(navigation.current!!)
        assertEquals(MENU, navigation.current!!.destination)
    }

    @Test fun settingsCannotPushAnotherMenuOrDuplicateItsOwnParent() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        navigation.push(navigation.current!!, SETTINGS)
        val settings = navigation.current!!
        for (destination in listOf(MENU, SETTINGS, DEVELOPER_TOOLS)) {
            assertFalse(navigation.push(settings, destination))
        }
        assertEquals(listOf(MENU, SETTINGS), navigation.routes.map { it.destination })
        navigation.back(settings)
        navigation.back(navigation.current!!)
        assertNull(navigation.current)
    }

    @Test fun restoredReverseAncestryAndRemovedThirdLevelCannotReopenSettingsOnBack() {
        val navigation = BrowserSheetNavigation()
        for (destinations in listOf(listOf(SETTINGS, MENU), listOf(MENU, SETTINGS, DEVELOPER_TOOLS))) {
            navigation.restore(destinations.mapIndexed { index, destination ->
                BrowserSheetNavigation.Route(index.toLong(), destination)
            })
            assertNull(navigation.current)
        }
    }

    @Test fun rapidRoundTripsKeepOnlyTheCurrentMenuAndRejectAllRetiredCallbacks() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        repeat(100) {
            val menu = navigation.current!!
            navigation.push(menu, SETTINGS)
            val settings = navigation.current!!
            navigation.back(settings)
            assertFalse(navigation.back(menu))
            assertFalse(navigation.back(settings))
            assertEquals(1, navigation.routes.size)
        }
        navigation.back(navigation.current!!)
        assertNull(navigation.current)
    }

    @Test fun moreToolsOpensScannerAsAChildAndReturnsToMoreTools() {
        val navigation = BrowserSheetNavigation()
        navigation.open(MENU)
        assertTrue(navigation.push(navigation.current!!, MORE_TOOLS))
        val more = navigation.current!!
        assertTrue(navigation.push(more, QR_SCANNER))
        assertEquals(QR_SCANNER, navigation.current!!.destination)
        navigation.back(navigation.current!!)
        assertEquals(MORE_TOOLS, navigation.current!!.destination)
        navigation.back(navigation.current!!)
        assertEquals(MENU, navigation.current!!.destination)
    }

    @Test fun everyMoreToolsChildSurvivesRecreationAndReturnsToItsParent() {
        for (child in listOf(QR_SCANNER, DEVELOPER_TOOLS)) {
            val navigation = BrowserSheetNavigation()
            navigation.open(MENU)
            assertTrue(navigation.push(navigation.current!!, MORE_TOOLS))
            val tools = navigation.current!!
            assertTrue("Cannot open $child", navigation.push(tools, child))
            val recreated = BrowserSheetNavigation()
            recreated.restore(navigation.routes)
            assertEquals(child, recreated.current!!.destination)
            assertTrue(recreated.back(recreated.current!!))
            assertEquals(MORE_TOOLS, recreated.current!!.destination)
            assertEquals(tools.route.key, recreated.current!!.route.key)
            assertFalse(recreated.back(tools))
            assertTrue(recreated.back(recreated.current!!))
            assertEquals(MENU, recreated.current!!.destination)
        }
    }

    @Test fun openingOrClosingAMenuDisarmsAnEarlierExitAttempt() {
        val exit = BrowserExitConfirmation(2_000)
        assertFalse(exit.onBack(10_000))
        exit.reset()
        assertFalse(exit.onBack(10_300))
        assertTrue(exit.onBack(10_700))
        exit.reset()
        assertFalse(exit.onBack(20_000))
        assertFalse(exit.onBack(22_000))
        assertTrue(exit.onBack(22_001))
    }

}
