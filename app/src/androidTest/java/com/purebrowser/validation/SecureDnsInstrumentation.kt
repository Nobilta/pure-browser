package com.purebrowser.validation

import android.app.Instrumentation
import android.content.ContextWrapper
import android.os.Bundle
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import com.purebrowser.network.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray

/** Real WebView proxy/TLS contracts plus an explicitly reported public-provider reachability probe. */
internal class SecureDnsInstrumentation(
    private val runner: Instrumentation,
    private val skipNetwork: Boolean = false,
) {
    private val checks = JSONArray()
    private fun main(action: () -> Unit) = runner.runOnMainSync { action() }
    private fun await(latch: CountDownLatch) = check(latch.await(20, TimeUnit.SECONDS)) { "Timed out waiting for WebView/proxy" }
    private fun override(address: String?) {
        val applied = CountDownLatch(1)
        main {
            val controller = ProxyController.getInstance()
            if (address == null) controller.clearProxyOverride(runner.targetContext.mainExecutor) { applied.countDown() }
            else controller.setProxyOverride(ProxyConfig.Builder().addProxyRule(address).removeImplicitRules().build(),
                runner.targetContext.mainExecutor) { applied.countDown() }
        }
        await(applied)
    }

    fun run() {
        val result = Bundle()
        try {
            val app = runner.targetContext.applicationContext as com.purebrowser.App
            main { app.prepareWebEngine() }
            runBlocking { app.secureDns.awaitApplied() }
            proxyContracts()
            proxyReplacementDuringOverride()
            localDomainRoutingContracts()
            result.putString("localChecks", checks.toString())
            // Keep both result keys for existing consumers, but record each probe separately.
            val networkChecks = JSONArray()
            val publicProviders = JSONArray()
            if (skipNetwork) {
                networkChecks.put("skipped: skip-network=true")
                publicProviders.put("skipped: skip-network=true")
            } else {
                networkDomainRoutingContracts(networkChecks)
                for (provider in SecureDnsProvider.entries.filter { it != SecureDnsProvider.CUSTOM }) {
                    val client = secureDnsClient()
                    try {
                        val answers = provider.resolver(client).lookup("example.com")
                        check(answers.isNotEmpty())
                        publicProviders.put("${provider.name}: ${answers.size} addresses")
                    } catch (error: java.io.IOException) {
                        publicProviders.put("${provider.name}: unavailable (${error.javaClass.simpleName})")
                    } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
                }
            }
            result.putString("publicProviders", publicProviders.toString())
            result.putString("networkChecks", networkChecks.toString())
            val prefs = runner.targetContext.getSharedPreferences("browser_preferences", 0)
            val previous = com.purebrowser.data.BrowserPreferencesRepository(runner.targetContext).load().secureDns
            try {
                for (enabled in listOf(true, false)) {
                    main { prefs.edit().putBoolean("doh_enabled", enabled).putString("doh_provider", SecureDnsProvider.CLOUDFLARE.name).commit() }
                    runBlocking { app.secureDns.awaitApplied() }
                    check(!app.secureDns.state.value.error)
                    check(BrowserNetwork.settings.enabled == enabled)
                    Fixture().use { server ->
                        val network = runner.targetContext.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork
                        for (route in listOf(null, network)) {
                            val connection = BrowserNetwork.openConnection(URL("http://127.0.0.1:${server.port}/native"), route)
                            connection.connectTimeout = 5_000; connection.readTimeout = 5_000
                            try { check(connection.inputStream.bufferedReader().readText() == "native-bytes") }
                            finally { connection.disconnect() }
                        }
                    }
                }
                checks.put("Saved toggle applies through production controller; native requests and explicitly bound network work on/off")
            } finally {
                main { prefs.edit().putBoolean("doh_enabled", previous.enabled).putString("doh_provider", previous.provider.name).commit() }
                runBlocking { app.secureDns.awaitApplied() }
            }
            result.putString("checks", checks.toString())
            runner.finish(-1, result)
        } catch (error: Throwable) {
            result.putString("checks", checks.toString()); result.putString("failure", error.stackTraceToString())
            runner.finish(0, result)
        }
    }

    private fun proxyReplacementDuringOverride() {
        // Hold the real platform acknowledgments so the new route notification is
        // delivered while the controller is still awaiting the old port.
        val callbacks = LinkedBlockingQueue<Runnable>()
        val context = object : ContextWrapper(runner.targetContext) {
            override fun getMainExecutor() = Executor { callbacks.add(it) }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val previous = BrowserNetwork.settings
        val previousListener = BrowserNetwork.onProxyChanged
        val local = BrowserNetwork::class.java.getDeclaredField("local").apply { isAccessible = true }
        fun route() = local.get(BrowserNetwork) as? LocalDnsProxy
        fun acknowledgment() = checkNotNull(callbacks.poll(20, TimeUnit.SECONDS)) { "Missing WebView proxy acknowledgment" }
        lateinit var controller: SecureDnsController
        var view: WebView? = null
        try {
            main {
                controller = SecureDnsController(context, scope)
                BrowserNetwork.configure(previous.copy(enabled = true))
                controller.prepare()
                view = WebView(runner.targetContext).also(controller::attach)
            }
            val first = acknowledgment()
            val old = checkNotNull(route())
            old.close()
            ServerSocket().use { retired ->
                retired.bind(old.address)
                check(BrowserNetwork.proxyAddress() != "http://127.0.0.1:${old.address.port}")
                main {
                    first.run()
                    check(view!!.settings.blockNetworkLoads)
                }
                val second = acknowledgment()
                main { second.run() }
                runBlocking { withTimeout(20_000) { controller.awaitApplied() } }
                main { check(!controller.state.value.error && !view!!.settings.blockNetworkLoads) }
            }
            checks.put("A proxy replaced during WebView acknowledgment applies the new address before unblocking")
        } finally {
            main { scope.cancel(); view?.destroy() }
            BrowserNetwork.onProxyChanged = previousListener
            BrowserNetwork.configure(previous)
            route()?.close()
            override(null)
        }
    }

    private fun localDomainRoutingContracts() {
        val previous = BrowserNetwork.settings
        val selected = SecureDnsSettings(enabled = true, provider = SecureDnsProvider.CUSTOM,
            customUrl = "https://127.0.0.1:1/dns-query", scope = SecureDnsScope.INCLUDE, domains = "example.com")
        fun failsThroughDoh(host: String) {
            try { BrowserNetwork.lookup(host); error("Unavailable DoH unexpectedly resolved $host") }
            catch (_: java.net.UnknownHostException) { }
        }
        try {
            BrowserNetwork.configure(selected)
            failsThroughDoh("EXAMPLE.COM.")
            failsThroughDoh("www.example.com")
            BrowserNetwork.configure(selected.copy(scope = SecureDnsScope.EXCLUDE))
            failsThroughDoh("unlisted.invalid")
            BrowserNetwork.configure(selected.copy(scope = SecureDnsScope.EXCLUDE, domains = ""))
            failsThroughDoh("example.com")
            checks.put("Local include/exclude rules route matching hosts through DoH and fail closed without fallback")
        } finally { BrowserNetwork.configure(previous) }
    }

    private fun networkDomainRoutingContracts(probes: JSONArray) {
        val previous = BrowserNetwork.settings
        val selected = SecureDnsSettings(enabled = true, provider = SecureDnsProvider.CUSTOM,
            customUrl = "https://127.0.0.1:1/dns-query", scope = SecureDnsScope.EXCLUDE, domains = "example.com")
        val network = runner.targetContext.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork
        try {
            BrowserNetwork.configure(selected)
            for (route in listOf(null, network)) {
                check(BrowserNetwork.lookup("example.com", route).isNotEmpty())
                val connection = BrowserNetwork.openConnection(URL("https://example.com/"), route)
                connection.connectTimeout = 10_000; connection.readTimeout = 10_000
                try { check(connection.inputStream.bufferedReader().readText().contains("Example Domain")) }
                finally { connection.disconnect() }
            }
            BrowserNetwork.configure(selected.copy(scope = SecureDnsScope.INCLUDE, domains = ""))
            check(BrowserNetwork.lookup("example.com").isNotEmpty())
            probes.put("systemRouteExclude: ok")
        } finally { BrowserNetwork.configure(previous) }
    }

    private fun proxyContracts() {
        Fixture().use { server ->
            val hosts = CopyOnWriteArrayList<String>()
            LocalDnsProxy { host ->
                hosts.add(host)
                if (host == "blocked.invalid") throw java.net.UnknownHostException(host)
                listOf(InetAddress.getByName("127.0.0.1"))
            }.use { proxy ->
                override("http://127.0.0.1:${proxy.address.port}")
                lateinit var view: WebView
                main { view = WebView(runner.targetContext) }
                try {
                    val complete = CountDownLatch(1)
                    main {
                        view.apply {
                            settings.javaScriptEnabled = true
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(v: WebView, url: String) {
                                    if (url.contains("/done")) complete.countDown()
                                }
                            }
                            loadUrl("http://page.invalid:${server.port}/redirect")
                        }
                    }
                    await(complete)
                    check(hosts.containsAll(listOf("page.invalid", "script.invalid", "frame.invalid", "socket.invalid", "fetch.invalid"))) { "Missing website lookups: $hosts" }
                    check(server.requests.any { it.startsWith("POST /post") })
                    checks.put("WebView document, cross-origin script/frame, redirect, fetch POST and WebSocket use proxy DNS")
                    val failed = CountDownLatch(1)
                    main {
                        view.webViewClient = object : WebViewClient() {
                            override fun onReceivedError(v: WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) {
                                if (request.isForMainFrame) failed.countDown()
                            }
                            override fun onReceivedHttpError(v: WebView, request: android.webkit.WebResourceRequest, response: android.webkit.WebResourceResponse) {
                                if (request.isForMainFrame && response.statusCode == 502) failed.countDown()
                            }
                        }
                        view.loadUrl("http://blocked.invalid:${server.port}/")
                    }
                    await(failed)
                    checks.put("Failed resolver blocks navigation without direct fallback")
                    tlsContract(view, proxy)
                } finally {
                    main { view.destroy() }
                    override(null)
                }
            }
        }
    }

    private fun tlsContract(view: WebView, proxy: LocalDnsProxy) {
        val alias = "doh-validation-${System.nanoTime()}"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            java.security.KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                initialize(android.security.keystore.KeyGenParameterSpec.Builder(alias,
                    android.security.keystore.KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                    .setDigests("NONE", "SHA-256", "SHA-512")
                    .setCertificateSubject(javax.security.auth.x500.X500Principal("CN=tls.invalid")).build())
            }.generateKeyPair()
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, null) }
            val ssl = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            (ssl.serverSocketFactory.createServerSocket(0) as javax.net.ssl.SSLServerSocket).use { server ->
                val worker = thread(isDaemon = true) {
                    repeat(2) { try { server.accept().use { (it as javax.net.ssl.SSLSocket).startHandshake() } } catch (_: java.io.IOException) {} }
                }
                val rejected = CountDownLatch(1)
                main {
                    view.webViewClient = object : WebViewClient() {
                        override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: SslError) {
                            handler.cancel(); rejected.countDown()
                        }
                    }
                    view.loadUrl("https://tls.invalid:${server.localPort}/")
                }
                await(rejected)
                val connection = URL("https://tls.invalid:${server.localPort}/").openConnection(proxy.proxy) as javax.net.ssl.HttpsURLConnection
                connection.connectTimeout = 5_000; connection.readTimeout = 5_000
                try {
                    try { connection.inputStream; error("Untrusted TLS certificate accepted") }
                    catch (_: javax.net.ssl.SSLHandshakeException) { }
                } finally { connection.disconnect() }
                checks.put("HTTPS CONNECT preserves WebView and native certificate rejection")
                worker.join(1_000)
            }
        } finally { store.deleteEntry(alias) }
    }

    private class Fixture : java.io.Closeable {
        private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val requests = CopyOnWriteArrayList<String>()
        private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
        private val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.io.IOException) { break }
                sockets.add(socket)
                thread(isDaemon = true) {
                    try { socket.use { serve(it) } } catch (_: java.io.IOException) {} finally { sockets.remove(socket) }
                }
            }
        }
        private fun serve(socket: Socket) {
            socket.soTimeout = 10_000
            val input = socket.getInputStream()
            val headers = StringBuilder()
            while (!headers.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) return; headers.append(b.toChar()) }
            val first = headers.toString().substringBefore("\r\n"); requests.add(first)
            val path = first.split(' ')[1]
            val out = socket.getOutputStream()
            if (path == "/ws") {
                val key = headers.lines().first { it.startsWith("sec-websocket-key:", true) }.substringAfter(':').trim()
                val accept = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()), android.util.Base64.NO_WRAP)
                out.write("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                out.write(byteArrayOf(0x81.toByte(), 2, 79, 75)); out.flush()
                input.read(); return
            }
            if (path == "/redirect") {
                out.write("HTTP/1.1 302 Found\r\nLocation: /page\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return
            }
            val body = when (path) {
                "/page" -> """<script src="http://script.invalid:$port/script"></script><iframe src="http://frame.invalid:$port/frame"></iframe>
                    <script>Promise.all([new Promise(r=>window.addEventListener('load',r)),fetch('http://fetch.invalid:$port/post',{method:'POST',body:'payload'}).then(r=>r.text()).then(t=>{if(t!=='payload')throw Error(t)}),new Promise(r=>{let s=new WebSocket('ws://socket.invalid:$port/ws');s.onmessage=e=>{if(e.data==='OK')r()}})]).then(()=>location='/done')</script>"""
                "/script" -> "window.fixtureLoaded = true;"
                "/post" -> {
                    val length = headers.lines().first { it.startsWith("content-length:", true) }.substringAfter(':').trim().toInt()
                    val bytes = ByteArray(length); var n = 0
                    while (n < length) { val count = input.read(bytes, n, length - n); if (count < 0) break; n += count }
                    String(bytes)
                }
                "/native" -> "native-bytes"
                else -> "<p>loaded</p>"
            }.toByteArray()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: ${if(path=="/script") "application/javascript" else "text/html"}\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(body)
        }
        override fun close() { server.close(); sockets.forEach { it.close() }; worker.join(1_000) }
    }
}
