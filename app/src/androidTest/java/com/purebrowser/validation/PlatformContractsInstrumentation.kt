package com.purebrowser.validation

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebView
import androidx.compose.material3.SnackbarHostState
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.MainActivity
import com.purebrowser.backup.EncryptedBackup
import com.purebrowser.backup.SettingsBackupCodec
import com.purebrowser.core.ResourceType
import com.purebrowser.data.BookmarkManager
import com.purebrowser.data.commitConfirmed
import com.purebrowser.dlna.DeviceDescription
import com.purebrowser.dlna.SsdpDiscovery
import com.purebrowser.download.DownloadBackend
import com.purebrowser.download.DownloadMetadata
import com.purebrowser.download.DownloadMetadataStore
import com.purebrowser.download.DownloadStatus
import com.purebrowser.filter.NativeFilter
import com.purebrowser.tabs.BrowserSessionState
import com.purebrowser.tabs.TabManager
import com.purebrowser.ui.shell.FeedbackQueue
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Android SQLite/XML/JSON, shipped JNI and real WebView checks without another runner dependency. */
internal class PlatformContractsInstrumentation(private val runner: Instrumentation) {
    private val targetContext get() = runner.targetContext
    private fun runOnMainSync(action: () -> Unit) = runner.runOnMainSync { action() }

    // Robolectric uses the host JDK decoder. Exercise Android's own decoder too.
    private fun paddedBackup() {
        val password = "boundary-test".toCharArray()
        fun envelope(url: String): JSONObject {
            val json = """{"format":"pure-browser-settings","schemaVersion":1,"settings":{"home":{"fixedUrl":"$url"}}}"""
            return JSONObject(EncryptedBackup.encode(SettingsBackupCodec.decode { json.byteInputStream() }, password))
        }
        fun size(file: JSONObject) = java.util.Base64.getDecoder().decode(file.getString("data")).size
        val base = "https://example.test/"
        val url = base + "x".repeat(16385 - size(envelope(base)))
        val file = envelope(url)
        check(size(file) == 16385)
        val legacy = JSONObject().put("data", file.remove("data"))
        for (key in file.keys()) legacy.put(key, file.get(key))
        file.put("data", legacy.get("data"))
        for (input in listOf(file, legacy)) {
            check(EncryptedBackup.decode(input.toString(), password).settings.home?.fixedUrl == url)
        }
    }

    fun run() {
        val result = Bundle()
        val checks = JSONArray()
        val skipped = JSONArray()
        try {
            paddedBackup()
            checks.put("Platform Base64 decodes a split padded tail in both backup field orders")
            val bomJson = "\uFEFF" + """{"format":"pure-browser-settings","schemaVersion":1,"appVersion":"中文😀","settings":{}}"""
            val decoded = SettingsBackupCodec.decode { bomJson.byteInputStream() }
            check(decoded.appVersion == "中文😀")
            checks.put("Android JSON reader accepts a leading UTF-8 BOM on both backup passes")
            check(com.purebrowser.core.UrlUtils.registrableDomain("login.example.co.uk") == "example.co.uk")
            check(com.purebrowser.core.UrlUtils.registrableDomain("www.user.github.io") == "user.github.io")
            check(com.purebrowser.ui.shell.addressHost("https://login.example.co.uk/") == "login.example.co.uk")
            checks.put("Shipped JNI preserves ICANN/private registrable domains; address fallback retains the full host")
            manualRulesAtCapacity()
            checks.put("Manual cosmetic rules survive subscription capacity, refresh and recreation")
            bookmarks()
            checks.put("Android SQLite accepts bookmark pagination with offset")
            metadata()
            checks.put("Active download survives both persisted snapshot limits")
            val device = DeviceDescription.parse("""<root><URLBase>http://192.168.1.10:1400/</URLBase>
                <device><serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>control/av</controlURL></service><service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>control/rc</controlURL></service></serviceList></device></root>""",
                SsdpDiscovery.Reply("http://192.168.1.10:1400/xml/device.xml", "uuid:test", null, "ssdp:all"))
            check(device?.controlUrl == "http://192.168.1.10:1400/control/av")
            check(device.renderingControlUrl == "http://192.168.1.10:1400/control/rc")
            checks.put("Android XML parser resolves AVTransport and volume URLs against URLBase")
            val exception = "@@||page.test^\$document"
            val rules = "||ads.test^\n$exception"
            checkNotNull(NativeFilter.createOrNull()).use {
                it.addList(rules)
                check(!it.shouldBlock("https://ads.test/ad.js", "https://page.test/", ResourceType.SCRIPT))
            }
            check(NativeFilter.explainList(rules, "https://ads.test/ad.js", "https://page.test/", ResourceType.SCRIPT).second == exception)
            checks.put("Shipped JNI reports the document exception that permits a request")
            checkNotNull(NativeFilter.createOrNull()).use {
                it.addList("||sax*.sina.\n||adx-*.dbankcloud.\n||107.167.16.*.gif")
                for (url in listOf("https://sax.sina.com.cn/a.js", "https://adx-cn.dbankcloud.com/a.js", "https://107.167.16.10/ad.gif")) {
                    check(it.shouldBlock(url, "https://news.test/", ResourceType.IMAGE)) { "Missed wildcard rule: $url" }
                }
            }
            checks.put("Shipped JNI matches domain wildcards across host suffixes and paths")
            check(NativeFilter.listStats("Service Unavailable\n||ads.test^\n##.ad") == (1L shl 32) + 1)
            val imported = com.purebrowser.data.BookmarkHtml.parse("<DL><DT><A HREF=\"https://example.com/\">书签</A></DL>")
            check(imported.entries.single().title == "书签")
            val source = com.purebrowser.ui.devtools.SourceHighlighter.parse("<p title=\"例子\">text</p>")
            check(source.blocks.any { it.spans.isNotEmpty() })
            checks.put("Packaged native libraries provide rule statistics, Unicode bookmark parsing and source highlighting")
            userscriptHelpers()
            checks.put("Real WebView helper replacements and inherited descriptor hooks cannot observe GM values or credentials")
            readerAndViewport()
            checks.put("Real WebView extracts without changing source styles/title, renders independent reader and skips XML/SVG viewport injection")
            if (com.purebrowser.privacy.IncognitoProfile.isSupported) {
                uncreatedPrivateProfileCleanup()
                profileAttachmentFailure()
                checks.put("Supported private profile attach failure stays isolated and preserves normal cookies")
            } else {
                skipped.put("Profile attachment failure: installed WebView does not support multiple profiles")
            }
            sharedStorageCertificateCleanup()
            checks.put("Private site cleanup on shared WebView storage revokes private decisions and preserves normal decisions")
            certificateStateFollowsResidentPages()
            checks.put("New tabs clear the previous certificate flag synchronously; resident tabs restore their own flag")
            checks.put("Reloading a resident page never inherits an unfinished new tab's history reset")
            checks.put("A renderer lost during tab selection restores the selected tab instead of adopting the departed page")
            checks.put("Losing a parked renderer preserves the foreground document, caret and keyboard input without posting a recovery notice")
            retainedSessionState()
            checks.put("Site panel origin survives recreation without entering the Activity Bundle")
            checks.put("Recreating an old browser leaves imported tabs for the fresh task")
            result.putString("checks", checks.toString())
            result.putString("skipped", skipped.toString())
            runner.finish(-1, result)
        } catch (error: Throwable) {
            result.putString("checks", checks.toString())
            result.putString("skipped", skipped.toString())
            result.putString("failure", error.stackTraceToString())
            runner.finish(0, result)
        }
    }

    private fun manualRulesAtCapacity() = kotlinx.coroutines.runBlocking {
        val directory = java.io.File(targetContext.cacheDir, "manual-rule-capacity").apply { mkdirs() }
        val context = object : android.content.ContextWrapper(targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                targetContext.getSharedPreferences("manual_capacity_$name", mode)
        }
        val sources = (1..2).map {
            com.purebrowser.filter.FilterSubscriptions.Source("capacity$it", "Capacity $it",
                "https://example.test/$it.txt", "https://example.test/$it-mirror.txt")
        }
        val payload = "##.subscription\n".repeat(100_001)
        fun controller() = com.purebrowser.filter.FilterController(context, rebuildDebounceMs = 0)
            .also { it.setEnabled(true) }
        fun store(filter: com.purebrowser.filter.FilterController) =
            com.purebrowser.filter.FilterSubscriptions(context, filter, builtIns = sources,
                fetch = { _, _, _ -> com.purebrowser.core.TextDownloader.Response(payload) })
        var filter = controller()
        try {
            val subscriptions = store(filter)
            subscriptions.initialize()
            check(subscriptions.update())
            check(filter.refusedCount.value == 2)
            check(subscriptions.addUserRule("example.test##.manual") ==
                com.purebrowser.filter.FilterSubscriptions.RuleChange.ADDED)
            fun assertApplied() {
                check(filter.cosmeticCss("https://example.test/").contains(".manual{")) {
                    "Saved manual rule was rejected behind full subscriptions"
                }
                check(!filter.cosmeticCss("https://other.test/").contains(".manual{"))
                check(filter.refusedCount.value == 3)
            }
            assertApplied()
            check(subscriptions.update())
            assertApplied()
            filter.close()
            filter = controller()
            store(filter).initialize()
            assertApplied()
        } finally {
            filter.close()
            directory.deleteRecursively()
            targetContext.deleteSharedPreferences("manual_capacity_filter_settings")
        }
    }

    private fun certificateStateFollowsResidentPages() {
        val screen = runner.startActivitySync(Intent(targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        runner.waitForIdleSync()
        val file = java.io.File.createTempFile("draft", ".html", com.purebrowser.core.WebCaptureCache.directory(targetContext))
        try {
            file.writeText("<meta name='viewport' content='width=device-width'><input id='draft' style='position:fixed;inset:0;width:100%;height:100%'>")
            val uri = androidx.core.content.FileProvider.getUriForFile(targetContext, targetContext.packageName + ".captures", file)
            val form = com.purebrowser.text.LocalHtmlDocument.open(targetContext, uri)
            lateinit var departing: WebView
            lateinit var editing: WebView
            runOnMainSync {
                if (screen.showWelcome) screen.dismissWelcome()
                val fields = MainActivity::class.java
                val pages = screen.pages
                val tabs = screen.tabManager
                val state = screen.state
                val warning = fields.getDeclaredField("currentCertificateError\$delegate")
                    .apply { isAccessible = true }.get(screen) as androidx.compose.runtime.MutableState<*>
                @Suppress("UNCHECKED_CAST") val certificate = warning as androidx.compose.runtime.MutableState<Boolean>
                val original = checkNotNull(pages.current)
                original.stopLoading()
                val originalIndex = tabs.currentIndex
                state.onPageFinished(tabs.currentTab!!.url, false, false)
                pages.readyTabId = pages.ownerTabId
                certificate.value = true
                screen.createNewTab()
                check(pages.current !== original) { "Expected a fresh, non-resident page" }
                check(!certificate.value) { "Fresh page inherited the previous page's certificate warning" }
                val clearHistory = fields.getDeclaredField("clearHistoryOnNextFinish").apply { isAccessible = true }
                check(clearHistory.getBoolean(screen)) { "Fresh tab must begin with its own history reset" }
                val originalTab = tabs.tabs[originalIndex]
                val originalId = originalTab.id
                val preview = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
                originalTab.thumbnail = preview
                screen.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                check(originalTab.thumbnail != null && pages.parked.peek(originalId)?.view === original)
                screen.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                check(originalTab.thumbnail === preview && pages.parked.peek(originalId)?.view === original) {
                    "Ordinary backgrounding must keep the existing preview and resident page"
                }
                val parked = checkNotNull(pages.parked.take(originalId))
                pages.parked.put(originalId, parked.copy(settings = parked.settings.copy(desktop = !parked.settings.desktop)))
                val stoppedId = checkNotNull(tabs.currentTab).id
                checkNotNull(pages.current).stopLoading()
                state.onLoadStopped()
                check(screen.switchToTab(originalIndex))
                check(pages.parked.peek(stoppedId) == null) { "A stopped tab without a ready document was parked" }
                check(pages.current === original) { "Original page was not restored from the resident store" }
                check(certificate.value) { "Resident page lost its own certificate warning" }
                check(!clearHistory.getBoolean(screen)) { "Resident page reload inherited the unfinished tab's history reset" }
                // Selection can precede attachment while privacy/DNS/scripts are preparing.
                // A renderer callback in that window still belongs to the departing view.
                val selected = tabs.createTab("https://selected.invalid/")
                screen.onRenderProcessGone(original, false)
                check(pages.ownerTabId == selected) { "Renderer recovery left the new tab attached to its predecessor" }
                check(state.currentUrl == "https://selected.invalid/") { "Renderer recovery loaded the departing URL into the selected tab" }
                departing = screen.webView
                val formTab = tabs.createTab(form.url, select = false)
                val index = tabs.tabs.indexOfFirst { it.id == formTab }
                tabs.tabs[index].localHtml = form
                check(screen.switchToTab(index))
                check(pages.parked.peek(selected)?.view === departing)
                editing = screen.webView
            }
            fun awaitForm(script: String, expected: String) {
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (true) {
                    val value = evaluate(editing, script)
                    if (value == expected) return
                    check(SystemClock.uptimeMillis() < deadline) { "$script returned $value, expected $expected" }
                    Thread.sleep(50)
                }
            }
            awaitForm("document.readyState === 'complete' && !!document.querySelector('#draft')", "true")
            runner.waitForIdleSync()
            val bounds = android.graphics.Rect()
            runOnMainSync { check(editing.getGlobalVisibleRect(bounds)) }
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                runner.sendPointerSync(event)
                event.recycle()
            }
            awaitForm("document.activeElement === draft", "true")
            lateinit var connection: android.view.inputmethod.InputConnection
            runOnMainSync {
                check(editing.hasFocus() && editing.hasWindowFocus()) { "The form must have Android input focus" }
                connection = checkNotNull(editing.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
            }
            // Keep using the same editor connection across the callback, as an active IME does.
            fun type(text: String) {
                val commit = java.util.concurrent.FutureTask { connection.commitText(text, 1) }
                (connection.handler ?: editing.handler).post(commit)
                check(commit.get(5, TimeUnit.SECONDS))
            }
            type("abcd")
            awaitForm("draft.value", "\"abcd\"")
            evaluate(editing, "window.editorBeforeLoss = draft; draft.setSelectionRange(2, 2)")
            runOnMainSync {
                val pages = screen.pages
                val selected = screen.tabManager.currentTab!!.id
                val epoch = screen.permissionEpoch
                val fields = MainActivity::class.java
                val notices = fields.getDeclaredField("snackbarHostState").apply { isAccessible = true }.get(screen) as SnackbarHostState
                val queue = fields.getDeclaredField("feedbackQueue").apply { isAccessible = true }.get(screen) as FeedbackQueue
                val visible = notices.currentSnackbarData
                val waiting = queue.size
                // Deliver a queued per-view notification twice without killing a shared renderer.
                repeat(2) { screen.onRenderProcessGone(departing, false) }
                check(pages.tabIdOf(departing) == null)
                check(pages.selectedView(selected) === editing && screen.tabManager.currentTab?.id == selected)
                check(screen.state.pageFailure == null && epoch == screen.permissionEpoch)
                check(notices.currentSnackbarData === visible && queue.size == waiting) {
                    "Parked renderer loss posted a recovery notice on the editing tab"
                }
            }
            runner.waitForIdleSync()
            check(evaluate(editing, "window.editorBeforeLoss === draft && document.activeElement === draft && " +
                "draft.value === 'abcd' && draft.selectionStart === 2 && draft.selectionEnd === 2") == "true")
            type("x")
            awaitForm("draft.value", "\"abxcd\"")
        } finally {
            runOnMainSync { screen.finish() }
            runner.waitForIdleSync()
            file.delete()
        }
    }

    private fun uncreatedPrivateProfileCleanup() {
        val mode = com.purebrowser.privacy.PrivacyMode(targetContext)
        runOnMainSync {
            android.webkit.CookieManager.getInstance().setCookie("https://uncreated-profile.test", "normal=kept")
            mode.enter()
            check(!com.purebrowser.privacy.IncognitoProfile.hasProfileForCleanup())
            mode.exit(wipeSharedStorage = false)
        }
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(15_000) { mode.awaitReady() } }
        runOnMainSync {
            check(!mode.isTransitioning && !mode.isIncognito && mode.lastCleanupSucceeded)
            check(android.webkit.CookieManager.getInstance().getCookie("https://uncreated-profile.test")?.contains("normal=kept") == true)
        }
    }

    private fun profileAttachmentFailure() {
        check(com.purebrowser.privacy.IncognitoProfile.isSupported) { "This check needs a multi-profile WebView" }
        val mode = com.purebrowser.privacy.PrivacyMode(targetContext)
        lateinit var view: WebView
        val loaded = CountDownLatch(1)
        runOnMainSync {
            android.webkit.CookieManager.getInstance().setCookie("https://profile-boundary.test", "normal=kept")
            view = WebView(targetContext)
            view.webViewClient = object : android.webkit.WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
            }
            view.loadDataWithBaseURL("https://profile-boundary.test", "<p>Normal page</p>", "text/html", "UTF-8", null)
        }
        check(loaded.await(15, TimeUnit.SECONDS))
        try {
            runOnMainSync {
                mode.enter()
                val error = runCatching { mode.applyTo(view) }.exceptionOrNull()
                check(error is com.purebrowser.privacy.IncognitoProfile.AttachmentException)
                check(mode.hasRealIsolation && mode.isIncognito && !mode.isTransitioning)
                check(android.webkit.CookieManager.getInstance().getCookie("https://profile-boundary.test")?.contains("normal=kept") == true)
            }
        } finally {
            runOnMainSync { view.destroy(); mode.exit(wipeSharedStorage = false) }
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(15_000) { mode.awaitReady() } }
        }
    }

    private fun sharedStorageCertificateCleanup() {
        val app = targetContext.applicationContext as com.purebrowser.App
        val origin = "https://certificate-cleanup.test"
        val other = "https://retained-certificate.test"
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                for (warnings in listOf(app.normalCertificateWarnings, app.privateCertificateWarnings)) {
                    warnings.remember(origin)
                    warnings.remember(other)
                }
                app.normalMediaAccessSession.rememberLogin(origin, "test", "normal", "secret")
                app.privateMediaAccessSession.rememberLogin(origin, "test", "private", "secret")
                try {
                    com.purebrowser.privacy.BrowsingDataCleaner(targetContext).clearSite(
                        com.purebrowser.privacy.DataProfile.NORMAL, origin, com.purebrowser.privacy.DataProfile.PRIVATE,
                    )
                    check(!app.privateCertificateWarnings.contains(origin))
                    check(app.privateMediaAccessSession.basic(origin, "test", false) == null)
                    check(app.normalCertificateWarnings.contains(origin))
                    check(app.normalMediaAccessSession.basic(origin, "test", false) != null)
                    check(app.privateCertificateWarnings.contains(other))
                    check(app.normalCertificateWarnings.contains(other))
                    com.purebrowser.privacy.BrowsingDataCleaner(targetContext).clearWebsiteData(
                        com.purebrowser.privacy.DataProfile.NORMAL, sessionProfile = com.purebrowser.privacy.DataProfile.PRIVATE,
                    )
                    check(!app.privateCertificateWarnings.contains(other))
                    check(app.normalCertificateWarnings.contains(origin))
                    check(app.normalCertificateWarnings.contains(other))
                    check(app.normalMediaAccessSession.basic(origin, "test", false) != null)
                } finally {
                    app.normalCertificateWarnings.clear(); app.privateCertificateWarnings.clear()
                    app.normalMediaAccessSession.clear(); app.privateMediaAccessSession.clear()
                }
            }
        }
    }

    private fun evaluate(view: WebView, script: String): String {
        val done = CountDownLatch(1)
        var result = ""
        runOnMainSync { view.evaluateJavascript(script) { result = it; done.countDown() } }
        check(done.await(10, TimeUnit.SECONDS))
        return result
    }

    private fun readerAndViewport() {
        lateinit var view: WebView
        runOnMainSync { view = WebView(targetContext); view.settings.javaScriptEnabled = true }
        fun evaluate(script: String) = evaluate(view, script)
        fun load(body: String, type: String = "text/html") {
            val done = CountDownLatch(1)
            runOnMainSync {
                view.webViewClient = object : android.webkit.WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) { done.countDown() }
                }
                if (type == "text/html") view.loadDataWithBaseURL("https://reader.test/", body, type, "utf-8", null)
                else view.loadData(android.util.Base64.encodeToString(body.toByteArray(), android.util.Base64.NO_WRAP), type, "base64")
            }
            check(done.await(15, TimeUnit.SECONDS))
        }
        try {
            load("<html><head><title></title></head><body><style id='site'>body{opacity:.2!important}</style><p>Original page</p></body></html>")
            check(evaluate("getComputedStyle(document.body).opacity") == "\"0.2\"")
            val readability = targetContext.assets.open("readability.js").bufferedReader().use { it.readText() }
            val text = targetContext.assets.open("reader-text.js").bufferedReader().use { it.readText() }
            val extraction = targetContext.assets.open("reader-extract.js").bufferedReader().use { it.readText() }
            evaluate("document.querySelector('p').textContent = 'Original article sentence. '.repeat(30)")
            check(evaluate("(function () { var module;\n" + readability + "\n" + text + "\n" + extraction +
                "\nreturn !!__pureReaderExtract().content; })()") == "true")
            check(evaluate("document.title") == "\"\"")
            check(evaluate("getComputedStyle(document.body).opacity") == "\"0.2\"")
            check(evaluate("document.getElementById('__pure_reader') == null") == "true")
            load("<html><head><style id='reader-style'></style></head><body><main id='__pure_reader'><h1>Article</h1><div class='reader-body'><p>Original article</p></div></main></body></html>")
            val script = targetContext.assets.open("reader.js").bufferedReader().use { it.readText() }
            check(evaluate(text + "\n" + script) == "true")
            check(evaluate("__pureReaderApply({paper:'dark',size:24,lineHeight:2})") == "true")
            check(evaluate("getComputedStyle(document.getElementById('__pure_reader')).fontSize") == "\"24px\"")
            for ((type, body) in listOf("image/svg+xml" to "<svg xmlns='http://www.w3.org/2000/svg'/>",
                "application/xml" to "<?xml-stylesheet type='text/css' href='data:text/css,document%7Bdisplay:block%7D'?><document><item>XML</item></document>")) {
                load(body, type)
                check(evaluate("document.head == null") == "true") { "$type has a head: " + evaluate("document.contentType") }
                evaluate("window.viewportCreated=0; const original=document.createElement.bind(document); document.createElement=(...args)=>{viewportCreated++;return original(...args)};")
                runOnMainSync { com.purebrowser.core.WebViewConfig.applyDesktopViewport(view) }
                check(evaluate("viewportCreated") == "0")
            }
        } finally { runOnMainSync { view.destroy() } }
    }

    private fun retainedSessionState() {
        val app = targetContext.applicationContext as com.purebrowser.App
        runOnMainSync { app.prepareWebEngine() }
        kotlinx.coroutines.runBlocking { app.secureDns.awaitApplied() }
        val tabPrefsName = "normal_tabs"
        val tabs = targetContext.getSharedPreferences(tabPrefsName, Context.MODE_PRIVATE)
        val migration = targetContext.getSharedPreferences("package_migration", Context.MODE_PRIVATE)
        val oldTabs = tabs.all
        val oldMarker = migration.all["restore_tabs"]
        val launch = Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val screen = runner.startActivitySync(launch) as MainActivity
        var active = screen
        val monitor = runner.addMonitor(MainActivity::class.java.name, null, false)
        try {
            val session = ViewModelProvider(screen)[BrowserSessionState::class.java]
            val snapshot = Bundle()
            var importedId = ""
            lateinit var importedTabs: Bundle
            runOnMainSync {
                session.siteSettingsOrigin = "https://private-panel.invalid"
                MainActivity::class.java.getDeclaredMethod("onSaveInstanceState", Bundle::class.java)
                    .apply { isAccessible = true }.invoke(screen, snapshot)
                val replacement = TabManager()
                importedId = checkNotNull(replacement.currentTab).id
                importedTabs = replacement.snapshotMetadata()
                replacement.cleanup()
            }
            check(!snapshot.containsKey("site_origin"))
            TabManager.replaceMetadata(targetContext, tabPrefsName, importedTabs)
            migration.commitConfirmed(mapOf("restore_tabs" to true))
            runOnMainSync { screen.recreate() }
            val recreated = checkNotNull(runner.waitForMonitorWithTimeout(monitor, 10_000)) as MainActivity
            active = recreated
            runOnMainSync {
                val retained = ViewModelProvider(recreated)[BrowserSessionState::class.java]
                check(retained === session && retained.siteSettingsOrigin == "https://private-panel.invalid")
                check(retained.normalTabs.currentTab?.id != importedId)
                retained.siteSettingsOrigin = null
            }
            check(migration.getBoolean("restore_tabs", false)) { "Recreation consumed the replacement marker" }
            active = runner.startActivitySync(Intent(launch).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            runOnMainSync {
                val fresh = ViewModelProvider(active)[BrowserSessionState::class.java]
                check(fresh !== session && fresh.normalTabs.currentTab?.id == importedId)
                check(!migration.getBoolean("restore_tabs", false))
            }
        } finally {
            runner.removeMonitor(monitor)
            runOnMainSync { active.finish() }
            runner.waitForIdleSync()
            tabs.commitConfirmed((tabs.all.keys + oldTabs.keys).associateWith { oldTabs[it] })
            migration.commitConfirmed(mapOf("restore_tabs" to oldMarker))
        }
    }

    private fun bookmarks() {
        val manager = BookmarkManager(targetContext)
        val ids = (0..2).map { manager.addBookmark("Platform QA $it", "https://platform-contract.invalid/$it") }.toSet()
        try {
            check(ids.size == 3 && ids.all { it > 0 })
            check(manager.getAllBookmarks(limit = 1, offset = 1).size == 1)
            check(manager.searchBookmarks("Platform QA", limit = 1, offset = 1).size == 1)
        } finally { manager.deleteBookmarks(ids); manager.close() }
    }

    private fun metadata() {
        val name = "platform-contract-downloads"
        val prefs = targetContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            val store = DownloadMetadataStore(prefs)
            val active = DownloadMetadata(-1, DownloadBackend.LOCAL, "https://example.test/1", "agent", null,
                null, "application/octet-stream", "1.bin", null, 1, DownloadStatus.DOWNLOADING, bytesDownloaded = 123)
            for (large in listOf(false, true)) {
                store.save((2L..300L).map { active.copy(id = -it, timestamp = it, status = DownloadStatus.COMPLETED,
                    url = "https://example.test/" + if (large) "x".repeat(8000) else it.toString()) } + active)
                val restored = store.load()
                check(-1L in restored.interruptedIds)
                check(restored.entries.single { it.id == -1L }.bytesDownloaded == 123L)
            }
        } finally { prefs.edit().clear().commit(); targetContext.deleteSharedPreferences(name) }
    }

    private fun userscriptHelpers() {
        val source = targetContext.assets.open("userscript-runtime.js").bufferedReader().use { it.readText() }
        val config = JSONObject().put("id", "platform-qa").put("name", "Platform QA").put("namespace", "qa")
            .put("version", "1").put("description", "").put("matches", JSONArray(listOf("http://127.0.0.1/*")))
            .put("includes", JSONArray()).put("excludes", JSONArray()).put("excludeMatches", JSONArray())
            .put("runAt", "document-start").put("noframes", false)
            .put("grants", JSONArray(listOf("GM_getValue", "GM_setValue", "GM_listValues")))
            .put("needsStorage", true).put("bridge", "testBridge").put("token", "private-token")
            .put("values", """{"secret":"private-value","config":{"items":[1,2]}}""").put("meta", "")
        val script = """
            window.testBridge={postMessage(){},addEventListener(){}};
            $source($config,function(api){window.testApi=api;});
            var seen=[];
            for(const [owner,name] of [[Object,'defineProperty'],[Object,'keys'],[Array,'isArray'],
                [Array.prototype,'push'],[Promise,'resolve']]) {
                const original=owner[name];
                owner[name]=function(...args){seen[seen.length]=args[0];return Reflect.apply(original,this,args);};
            }
            var descriptorHits=0;
            for (const field of ['get','set']) Object.defineProperty(Object.prototype,field,{
                __proto__:null, configurable:true, get(){descriptorHits++;return undefined;}
            });
            seen.length=0;
            var value=testApi.GM_getValue('config'),keys=testApi.GM_listValues();
            testApi.GM_setValue('visits',1);
            testApi.GM.getValue('secret').then(secret=>{
                window.contractResult=seen.length===0&&descriptorHits===0&&secret==='private-value'&&value.items[1]===2&&keys.length===2?'PASS':'FAIL';
            });
        """.trimIndent()
        lateinit var view: WebView
        runOnMainSync {
            view = WebView(targetContext)
            view.settings.javaScriptEnabled = true
            view.loadDataWithBaseURL("http://127.0.0.1/platform-contract", "<script>$script</script>", "text/html", "utf-8", null)
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var answer: String? = null
            while (answer != "\"PASS\"" && System.nanoTime() < deadline) {
                val done = CountDownLatch(1)
                runOnMainSync { view.evaluateJavascript("window.contractResult") { answer = it; done.countDown() } }
                check(done.await(5, TimeUnit.SECONDS))
                check(answer != "\"FAIL\"") { "Page helper observed private GM state" }
                if (answer != "\"PASS\"") Thread.sleep(100)
            }
            check(answer == "\"PASS\"") { "WebView probe did not finish: $answer" }
        } finally { runOnMainSync { view.destroy() } }
    }
}
