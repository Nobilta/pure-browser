package com.purebrowser.password

import org.junit.Assert.assertEquals
import org.junit.Test

class PasswordSuggestionTest {
    private val site = "https://login.test"
    private val passwordOnly = SavedPassword(origin = site, username = "", password = "test")
    private val alice = passwordOnly.copy(id = "alice", username = "alice")
    private val bob = passwordOnly.copy(id = "bob", username = "bob")

    @Test fun onlyTheMatchingOriginAndAccountCanFillDirectly() {
        val otherOrigin = passwordOnly.copy(id = "other", origin = "https://login.test:9443")
        val trusted = allowsAutomaticPasswordFill(site, mainFrame = true, isolatedWorld = true)
        assertEquals(LoginSuggestion.Fill(passwordOnly), loginSuggestion(listOf(otherOrigin, passwordOnly), site, "", trusted))
        assertEquals(LoginSuggestion.None, loginSuggestion(listOf(otherOrigin), site, "", trusted))
        assertEquals(LoginSuggestion.Ask, loginSuggestion(listOf(alice, bob), site, "", trusted))
        assertEquals(LoginSuggestion.Fill(bob), loginSuggestion(listOf(alice, bob), site, "bob", trusted))
        assertEquals(LoginSuggestion.None, loginSuggestion(listOf(alice, bob), site, "charlie", trusted))
    }

    @Test fun anAccountlessPasswordRequiresConfirmationOutsideTheIsolatedHttpsMainFrame() {
        fun suggestion(origin: String, mainFrame: Boolean, isolatedWorld: Boolean) =
            loginSuggestion(listOf(passwordOnly.copy(origin = origin)), origin, "",
                allowsAutomaticPasswordFill(origin, mainFrame, isolatedWorld))

        assertEquals(LoginSuggestion.Ask, suggestion("http://login.test", mainFrame = true, isolatedWorld = true))
        assertEquals(LoginSuggestion.Ask, suggestion(site, mainFrame = false, isolatedWorld = true))
        assertEquals(LoginSuggestion.Ask, suggestion(site, mainFrame = true, isolatedWorld = false))
    }
}
