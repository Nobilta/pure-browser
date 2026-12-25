package com.purebrowser.core

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PopupChromeClientTest {
    @Test fun aDetachedPagesFileRequestIsCancelledAsHandled() = cancelledChooser(current = false)

    @Test fun aFileRequestDeclinedByTheHostIsCancelledAsHandled() = cancelledChooser(current = true)

    private fun cancelledChooser(current: Boolean) {
        val view = WebView(RuntimeEnvironment.getApplication())
        var hostCalls = 0
        var replies = 0
        val listener = Proxy.newProxyInstance(
            BrowserChromeClient.Listener::class.java.classLoader,
            arrayOf(BrowserChromeClient.Listener::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isCurrentWebView" -> current
                "onShowFileChooser" -> { hostCalls++; false }
                else -> error("Unexpected callback: ${method.name}")
            }
        } as BrowserChromeClient.Listener
        try {
            val handled = BrowserChromeClient(listener, view).onShowFileChooser(view, {
                replies++
                assertNull(it)
            }, chooserParams)
            assertEquals(if (current) 1 else 0, hostCalls)
            assertEquals(1, replies)
            // Returning false lets the provider cancel again after our explicit reply.
            assertTrue("An explicitly cancelled chooser must be reported as handled", handled)
        } finally { view.destroy() }
    }

    @Test fun anAcceptedChooserRemainsPendingUntilTheHostReplies() {
        val view = WebView(RuntimeEnvironment.getApplication())
        var pending: ValueCallback<Array<Uri>?>? = null
        var replies = 0
        var result: Array<Uri>? = null
        val listener = Proxy.newProxyInstance(
            BrowserChromeClient.Listener::class.java.classLoader,
            arrayOf(BrowserChromeClient.Listener::class.java),
        ) { _, method, args ->
            when (method.name) {
                "isCurrentWebView" -> true
                "onShowFileChooser" -> {
                    @Suppress("UNCHECKED_CAST")
                    pending = args!![0] as ValueCallback<Array<Uri>?>
                    true
                }
                else -> error("Unexpected callback: ${method.name}")
            }
        } as BrowserChromeClient.Listener
        try {
            assertTrue(BrowserChromeClient(listener, view).onShowFileChooser(view, {
                replies++
                result = it
            }, chooserParams))
            assertEquals(0, replies)
            val file = Uri.parse("content://fixture.test/chosen.txt")
            assertNotNull(pending)
            pending!!.onReceiveValue(arrayOf(file))
            assertEquals(1, replies)
            assertArrayEquals(arrayOf(file), result)
        } finally { view.destroy() }
    }

    private val chooserParams = object : WebChromeClient.FileChooserParams() {
        override fun getMode() = MODE_OPEN
        override fun getAcceptTypes() = arrayOf("text/plain")
        override fun isCaptureEnabled() = false
        override fun getTitle(): CharSequence? = null
        override fun getFilenameHint(): String? = null
        override fun createIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT)
    }

    @Test fun hiddenWindowCloseAndTitleKeepTheirSourceInsteadOfTargetingTheThirdTab() {
        val context = RuntimeEnvironment.getApplication()
        val popup = WebView(context)
        val selected = WebView(context)
        val calls = mutableListOf<Pair<String, List<Any?>>>()
        val listener = Proxy.newProxyInstance(
            BrowserChromeClient.Listener::class.java.classLoader,
            arrayOf(BrowserChromeClient.Listener::class.java),
        ) { _, method, args ->
            if (method.name == "isCurrentWebView") args?.first() === selected
            else { calls += method.name to args.orEmpty().toList(); null }
        } as BrowserChromeClient.Listener
        try {
            val client = BrowserChromeClient(listener, popup)
            client.onReceivedTitle(popup, "Signed in")
            client.onProgressChanged(popup, 100)
            client.onCloseWindow(popup)
            assertEquals(listOf("onBackgroundTitleChanged", "onCloseWindow"), calls.map { it.first })
            assertSame(popup, calls[0].second[0])
            assertSame(popup, calls[1].second.single())
        } finally { popup.destroy(); selected.destroy() }
    }
}
