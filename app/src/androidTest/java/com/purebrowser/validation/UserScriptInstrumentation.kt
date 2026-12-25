package com.purebrowser.validation

import android.app.Instrumentation
import android.content.ContextWrapper
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewFeature
import com.purebrowser.userscript.UserScriptRuntime
import com.purebrowser.userscript.UserScriptStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Exercises the actual document-start runtime and private reply transport on the installed WebView. */
internal class UserScriptInstrumentation(private val runner: Instrumentation) {
    private fun main(block: () -> Unit) = runner.runOnMainSync(block)
    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(40)
        }
        error("Timed out: $label")
    }
    private fun js(view: WebView, expression: String): String {
        val done = CountDownLatch(1); var value = ""
        main { view.evaluateJavascript(expression) { value = it; done.countDown() } }
        check(done.await(3, TimeUnit.SECONDS)) { "JavaScript callback missing" }
        return value
    }

    fun run() {
        val result = Bundle(); var code = -1
        val directory = File(runner.targetContext.cacheDir, "userscript-contracts").apply { deleteRecursively(); mkdirs() }
        val context = object : ContextWrapper(runner.targetContext) {
            override fun getFilesDir() = directory
            override fun getApplicationContext() = this
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val views = mutableListOf<WebView>(); val runtimes = mutableListOf<UserScriptRuntime>()
        val server = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val cookiePath = "/pure-userscript-${server.localPort}/"
        val workers = Executors.newCachedThreadPool(); val release = CountDownLatch(1)
        workers.submit {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.io.IOException) { break }
                workers.submit {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        val request = reader.readLine().orEmpty()
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine().orEmpty()
                            if (line.isEmpty()) break
                            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        val output = it.getOutputStream()
                        if (request.contains(cookiePath + "start")) {
                            output.write(("HTTP/1.1 302 Found\r\nSet-Cookie: pure_contract=arrived; Path=$cookiePath; SameSite=Lax\r\n" +
                                "Location: ${cookiePath}end\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                            output.flush()
                        } else if (request.contains("/stall")) {
                            output.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 50\r\n\r\na".toByteArray())
                            output.flush(); release.await(20, TimeUnit.SECONDS)
                        } else {
                            val cookieArrived = headers["cookie"].orEmpty().split(';').any { it.trim() == "pure_contract=arrived" }
                            val body = "{\"answer\":\"汉😀\",\"cookie\":$cookieArrived}".toByteArray()
                            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            output.write(body); output.flush()
                        }
                    }
                }
            }
        }
        try {
            val store = UserScriptStore(context)
            val source = """
                // ==UserScript==
                // @name Runtime contracts
                // @namespace pure-validation
                // @match https://userscript.test/*
                // @run-at document-end
                // @connect 127.0.0.1
                // @grant GM.xmlHttpRequest
                // @grant GM.getValue
                // @grant GM.setValues
                // @grant GM.addValueChangeListener
                // @grant GM.registerMenuCommand
                // ==/UserScript==
                (async function() {
                  const role = location.pathname;
                  window.contract = { ready: false, remote: false, network: '', denied: false, aborted: false };
                  await GM.addValueChangeListener('counter', function(key, old, next, remote) { contract.remote = remote && next === 7; });
                  await GM.registerMenuCommand('Run contract command', function() { contract.menu = true; });
                  contract.initial = await GM.getValue('counter', 0);
                  contract.ready = true;
                  if (role === '/writer') {
                    const response = await GM.xmlHttpRequest({ url: 'http://127.0.0.1:${server.localPort}/json', anonymous: true, responseType: 'json' });
                    contract.network = response.response.answer;
                    const redirect = await GM.xmlHttpRequest({ url: 'http://127.0.0.1:${server.localPort}${cookiePath}start', responseType: 'json' });
                    contract.redirectCookie = redirect.response.cookie;
                    await GM.setValues({ counter: 7, network: contract.network });
                    contract.saved = true;
                    try { await GM.xmlHttpRequest({ url: 'http://localhost:${server.localPort}/deny', anonymous: true }); }
                    catch (error) { contract.denied = /not allowed/.test(error.error); }
                    window.contractRequest = GM.xmlHttpRequest({ url: 'http://127.0.0.1:${server.localPort}/stall', anonymous: true });
                    try { await contractRequest; } catch (error) { contract.aborted = error.error === 'abort'; }
                  }
                  if (role === '/private') { await GM.setValues({ counter: 99 }); contract.saved = true; }
                })().catch(function(error) { contract.error = String(error && error.error || error); });
            """.trimIndent()
            val id = runBlocking { store.install(source, null).metadata.id }
            fun page(role: String, private: Boolean = false): Pair<WebView, UserScriptRuntime> {
                lateinit var view: WebView; lateinit var runtime: UserScriptRuntime
                main {
                    view = WebView(context).apply { settings.javaScriptEnabled = true }
                    runtime = UserScriptRuntime(view, store, scope) { private }; runtime.install()
                    view.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(webView: WebView, url: String) { runtime.onPageFinished(url) }
                    }
                    views += view; runtimes += runtime
                    runtime.onDocumentChanged("https://userscript.test/$role")
                    view.loadDataWithBaseURL("https://userscript.test/$role", """
                        <!doctype html><html><head><script>
                        window.publicMessages = 0; window.pageHooks = [];
                        window.addEventListener('message', function() { publicMessages++; });
                        Object.prototype.toJSON = function() { pageHooks.push(this); return this; };
                        </script></head><body>Userscript contracts</body></html>
                    """.trimIndent(), "text/html", "utf-8", null)
                }
                await("$role ready") { js(view, "!!window.contract && contract.ready") == "true" }
                return view to runtime
            }
            val (reader, readerRuntime) = page("reader")
            val (writer, writerRuntime) = page("writer")
            await("HTTP UTF-8 and acknowledged bulk storage") { js(writer, "contract.saved === true") == "true" }
            check(js(writer, "contract.network") == JSONObject.quote("汉😀"))
            check(js(writer, "contract.redirectCookie") == "true") { "Redirect did not receive the preceding Set-Cookie" }
            await("remote value event") { js(reader, "contract.remote") == "true" }
            await("host authorization") { store.interaction.connections.value.isNotEmpty() }
            main { store.interaction.connections.value.single().answer(false) }
            await("denied HTTP result") { js(writer, "contract.denied") == "true" }
            await("abort handle") { js(writer, "!!window.contractRequest") == "true" }
            js(writer, "contractRequest.abort();true")
            await("aborted HTTP result") { js(writer, "contract.aborted") == "true" }
            await("native menu registration") { readerRuntime.commands.value.isNotEmpty() }
            main { readerRuntime.runCommand(readerRuntime.commands.value.single()) }
            await("native menu callback") { js(reader, "contract.menu === true") == "true" }
            check(js(reader, "publicMessages") == "0") { "Private port was visible to page listeners" }
            check(js(writer, "pageHooks.length") == "0") { "Page toJSON hook observed script data" }
            store.beginPrivateSession()
            val (privateView, privateRuntime) = page("private", private = true)
            await("private write") { js(privateView, "contract.saved === true") == "true" }
            check(js(privateView, "contract.initial") == "0") { "Private document inherited normal values" }
            check(JSONObject(store.valuesFor(id, false)).getInt("counter") == 7)
            check(JSONObject(store.valuesFor(id, true)).getInt("counter") == 99)
            main { privateRuntime.close(); privateView.destroy(); runtimes.remove(privateRuntime); views.remove(privateView) }
            store.endPrivateSession(); store.beginPrivateSession()
            check(JSONObject(store.valuesFor(id, true)).length() == 0)
            main { writerRuntime.onDocumentChanged("https://different.test/") }
            check(writerRuntime.commands.value.isEmpty()) { "Document navigation retained script commands" }
            main {
                result.putString("webview", WebView.getCurrentWebViewPackage()?.versionName)
                result.putBoolean("frameReplies", WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD))
            }
            result.putString("result", "PASS: private reply channel, HTTP UTF-8/JSON and real redirect CookieManager write, denied host, abort, bulk storage, cross-document values, script menu, page prototype isolation, private values and navigation cleanup")
        } catch (error: Throwable) {
            result.putString("error", error.stackTraceToString()); code = 0
            views.forEachIndexed { index, view -> result.putString("page$index", runCatching { js(view, "JSON.stringify(window.contract)") }.getOrNull()) }
        } finally {
            val cookiesRemoved = CountDownLatch(1)
            main {
                runtimes.forEach { it.close() }; views.forEach { it.destroy() }; scope.cancel()
                android.webkit.CookieManager.getInstance().setCookie("http://127.0.0.1:${server.localPort}$cookiePath",
                    "pure_contract=; Path=$cookiePath; Max-Age=0") { cookiesRemoved.countDown() }
            }
            cookiesRemoved.await(3, TimeUnit.SECONDS)
            release.countDown(); server.close(); workers.shutdownNow(); directory.deleteRecursively()
        }
        runner.finish(code, result)
    }
}
