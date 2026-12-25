package com.purebrowser.network

import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class BrowserNetworkRecoveryTest {
    @Test fun failedListenerIsReplacedAndWebViewIsNotifiedOfTheNewAddress() {
        val first = BrowserNetwork.proxy()
        val localField = BrowserNetwork::class.java.getDeclaredField("local").apply { isAccessible = true }
        val route = localField.get(BrowserNetwork) as LocalDnsProxy
        val listener = LocalDnsProxy::class.java.getDeclaredField("listener").apply { isAccessible = true }
            .get(route) as ServerSocketChannel
        val failed = CountDownLatch(1)
        var changes = 0
        BrowserNetwork.onProxyChanged = { changes++; failed.countDown() }
        try {
            listener.close()
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertFalse(route.isRunning)
            val next = BrowserNetwork.proxy()
            assertNotSame(first, next)
            val current = localField.get(BrowserNetwork) as LocalDnsProxy
            assertTrue(current.isRunning)
            assertEquals("http://127.0.0.1:${(next.address() as InetSocketAddress).port}", BrowserNetwork.proxyAddress())
            assertEquals(2, changes)
        } finally {
            BrowserNetwork.onProxyChanged = {}
            (localField.get(BrowserNetwork) as LocalDnsProxy).close()
        }
    }
}
