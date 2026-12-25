package com.purebrowser.validation

import android.app.Instrumentation
import android.os.Bundle
import com.purebrowser.core.ResourceType
import com.purebrowser.filter.NativeFilter
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** No runner dependency enters the app; run with adb am instrument -w. */
class NativeFilterInstrumentation : Instrumentation() {
    private var platformContracts = false
    private var updatePanel = false
    private var motion = false
    private var motionScale = "1"
    private var secureDns = false
    private var skipNetwork = false
    private var passwords = false
    private var userScripts = false
    private var storage = false
    private var storageAbort = false
    private var storageRetry = ""
    private var storageRetryOnly = false
    private var storageVerify = false
    private var largeBackup = false
    private var historySearch = false
    private var suiteProvided = false
    private var requestedSuite: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        suiteProvided = arguments?.containsKey("suite") == true
        requestedSuite = arguments?.getString("suite")
        platformContracts = requestedSuite == "platform-contracts"
        motion = requestedSuite == "motion"
        motionScale = arguments?.getString("animation-scale") ?: "1"
        secureDns = requestedSuite == "secure-dns"
        skipNetwork = arguments?.getString("skip-network") == "true"
        passwords = requestedSuite == "passwords"
        userScripts = requestedSuite == "userscripts"
        storage = requestedSuite == "storage"
        storageAbort = arguments?.containsKey("simulate-abort") == true
        storageRetry = arguments?.getString("retry-profile").orEmpty()
        storageRetryOnly = arguments?.containsKey("retry-only") == true
        storageVerify = arguments?.containsKey("verify-cleanup") == true
        largeBackup = requestedSuite == "backup-large"
        historySearch = requestedSuite == "history-search"
        updatePanel = requestedSuite == "update-panel"
        start()
    }
    override fun onStart() {
        if (suiteProvided && requestedSuite !in availableSuites) {
            val result = Bundle()
            result.putString("failure", "Unknown suite '$requestedSuite'. Available suites: ${availableSuites.joinToString()}; omit suite for the native benchmark")
            finish(1, result)
            return
        }
        if (storage) {
            val retry = storageRetry.split(',').map(String::trim).filter(String::isNotEmpty)
            StorageInstrumentation(this, storageAbort, retry, storageRetryOnly, storageVerify).run()
            return
        }
        if (largeBackup) { LargeBackupInstrumentation(this).run(); return }
        if (historySearch) { HistorySearchInstrumentation(this).run(); return }
        if (userScripts) { UserScriptInstrumentation(this).run(); return }
        if (motion) { MotionInstrumentation(this, motionScale).run(); return }
        if (secureDns) { SecureDnsInstrumentation(this, skipNetwork).run(); return }
        if (passwords) { PasswordInstrumentation(this).run(); return }
        if (platformContracts) { PlatformContractsInstrumentation(this).run(); return }
        if (updatePanel) { UpdatePanelInstrumentation(this).run(); return }
        val result = Bundle()
        try {
            val rows = JSONArray()
            checkNotNull(NativeFilter.createOrNull()).use { engine ->
                val started = System.nanoTime()
                for (source in com.purebrowser.filter.FilterSubscriptions.BUILT_INS.filter { it.enabledByDefault }) {
                    check(engine.addList(context.assets.open("${source.id}.txt").bufferedReader().use { it.readText() }) >= 0)
                }
                val loadMs = (System.nanoTime() - started) / 1e6
                val cases = listOf(
                    Triple("https://www.example.org/", "https://www.example.org/", ResourceType.DOCUMENT),
                    Triple("https://cdn.example.org/assets/main.js", "https://www.example.org/", ResourceType.SCRIPT),
                    Triple("https://cdn.example.org/images/photo.webp", "https://www.example.org/", ResourceType.IMAGE),
                    Triple("https://fonts.gstatic.com/s/roboto/font.woff2", "https://www.example.org/", ResourceType.FONT),
                    Triple("https://m.youtube.com/youtubei/v1/player", "https://m.youtube.com/watch?v=aqz-KE-bpKQ", ResourceType.XML_HTTP_REQUEST),
                    Triple("https://rr1.googlevideo.com/videoplayback?id=123&mime=video/mp4", "https://m.youtube.com/", ResourceType.MEDIA),
                    Triple("https://media.example.org/live/vl.m3u8?token=ABC123", "https://m.jrs16.com/wlty.html", ResourceType.MEDIA),
                    Triple("https://media.example.org/live/segment-001.ts", "https://m.jrs16.com/wlty.html", ResourceType.MEDIA),
                    Triple("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "https://www.example.org/", ResourceType.SCRIPT),
                    Triple("https://www.google-analytics.com/analytics.js", "https://www.example.org/", ResourceType.SCRIPT),
                    Triple("https://cdn.example.org/ads/banner.js", "https://www.example.org/", ResourceType.SCRIPT),
                    Triple("https://cdn.example.org/movie/segment.m4s?token=" + "abcdef0123456789".repeat(128), "https://www.example.org/", ResourceType.MEDIA))
                // Frozen expectations, not values read back from the engine. Deriving them from an
                // uncached helper only proved the two paths agreed, so an engine that blocked
                // everything passed this check. The list was taken from a host release build and
                // the fixed subscription fixtures, and the three blocking entries are the ad endpoints the lists
                // target; the run then answers a question the host cannot: whether the shipped ABI
                // agrees with the host profile, which differs in panic strategy and optimisation
                // level.
                val expected = listOf(
                    false, // document
                    false, // script
                    false, // image
                    false, // web font
                    false, // YouTube player API
                    false, // googlevideo media
                    false, // HLS playlist from a page the lists do not target
                    false, // HLS segment from the same page
                    true, // googlesyndication ad script
                    true, // google-analytics script
                    true, // ad script on a neutral host
                    false, // long signed media URL
                )
                check(expected.size == cases.size) { "expectation table is out of step with cases" }
                /*
                 * Every pass measures the same warm path. There is no uncached entry point left —
                 * the document cache lives behind the single JNI call — and with only four distinct
                 * page URLs against a cache of 32, the first pass is already inside it. So the
                 * passes are labelled for what they are: `order` alternates the case order to keep
                 * one position from being credited, and the first run is discarded as warmup rather
                 * than reported as a cold measurement it never was.
                 */
                repeat(6) { run ->
                    for (order in if (run % 2 == 0) listOf(false, true) else listOf(true, false)) {
                        val samples = LongArray(100 * cases.size)
                        var i = 0
                        repeat(100) {
                            val ordered = if (order) cases.reversed() else cases
                            ordered.forEachIndexed { index, (url, page, type) ->
                                val expectedIndex = if (order) cases.size - 1 - index else index
                                val time = System.nanoTime()
                                val value = engine.shouldBlock(url, page, type)
                                samples[i++] = System.nanoTime() - time
                                check(value == expected[expectedIndex]) {
                                    "JNI decision mismatch for $url (warm): expected ${expected[expectedIndex]}, got $value"
                                }
                            }
                        }
                        samples.sort()
                        if (run > 0) rows.put(JSONObject().put("run", run).put("reversed", order)
                            .put("p50Us", samples[samples.size / 2] / 1000.0).put("p95Us", samples[samples.size * 95 / 100] / 1000.0))
                    }
                }
                val report = JSONObject().put("rules", engine.ruleCount).put("loadMs", loadMs)
                    .put("warmupRuns", 1).put("decisions", JSONArray(expected)).put("samples", rows).put("passed", true)
                File(targetContext.filesDir, "native-benchmark.json").writeText(report.toString(2))
                result.putString("report", report.toString())
            }
            finish(-1, result)
        } catch (error: Throwable) {
            result.putString("failure", error.stackTraceToString()); finish(0, result)
        }
    }

    private companion object {
        val availableSuites = listOf(
            "platform-contracts", "motion", "secure-dns", "passwords", "userscripts",
            "storage", "backup-large", "history-search", "update-panel",
        )
    }
}
