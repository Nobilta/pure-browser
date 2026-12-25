package com.purebrowser.ui.shell

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AddressHostTest {
    @Test fun identityCannotComeFromPathTitleOrUserInfo() {
        assertEquals("evil.com", addressHost("https://bank.com@evil.com/bank.com"))
        assertEquals("login-bank.evil.com", addressHost("https://login-bank.evil.com"))
        assertEquals("not-really-paypal.com", addressHost("https://not-really-paypal.com/"))
    }
    @Test fun unicodeAndPortsHaveUnambiguousPresentation() {
        assertEquals("xn--bcher-kva.de:8443", addressHost("https://bücher.de:8443/a"))
        assertEquals("example.com", addressHost("https://example.com:443/"))
        assertEquals("localhost:8875", addressHost("http://localhost:8875/"))
        assertEquals("[::1]:8875", addressHost("http://[::1]:8875/"))
    }
    @Test fun localDocumentNeverPretendsToBeAWebsite() {
        assertEquals("", addressHost("about:blank"))
        assertEquals("", addressHost("file:///example.com"))
    }
}
