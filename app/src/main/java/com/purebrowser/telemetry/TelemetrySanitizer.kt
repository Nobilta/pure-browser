package com.purebrowser.telemetry

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Wire format shared with the Worker. Never inspect messages, causes' messages or source filenames. */
internal object TelemetrySanitizer {
    private const val MAX_FRAMES = 48
    private val OWNER = Regex("""(?:(?:com\.purebrowser|android|androidx|java|javax|kotlin|kotlinx|okhttp3|okio|org\.chromium)\.(?:[A-Za-z_$][A-Za-z0-9_$]*\.)*[A-Za-z_$][A-Za-z0-9_$]*|[A-Za-z][A-Za-z0-9]{0,3}(?:\$[A-Za-z0-9]{1,3})?(?:\.[A-Za-z][A-Za-z0-9]{0,3}(?:\$[A-Za-z0-9]{1,3})?)?)""")
    private val METHOD = Regex("""(?:[A-Za-z_$][A-Za-z0-9_$-]*|<init>|<clinit>)""")
    private val VERSION = Regex("""(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){1,2}""")
    private val WEBVIEW = Regex("""[0-9]{1,4}|unknown""")
    private val ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86", "unknown")
    private val JAVA_TYPES = setOf(
        "java.lang.IllegalArgumentException", "java.lang.IllegalStateException",
        "java.lang.NullPointerException", "java.lang.IndexOutOfBoundsException",
        "java.lang.ArrayIndexOutOfBoundsException", "java.lang.ClassCastException",
        "java.lang.RuntimeException", "java.lang.OutOfMemoryError", "java.lang.StackOverflowError",
        "java.lang.UnsupportedOperationException", "java.lang.SecurityException",
        "android.database.sqlite.SQLiteException", "android.view.WindowManager\$BadTokenException",
        "java.io.IOException", "java.util.ConcurrentModificationException", "other",
    )
    val ALLOWED_SCREENS = setOf(
        "browser", "home", "settings", "cloud_sync", "downloads", "bookmarks",
        "history", "tabs", "reader", "translation", "devtools", "passwords",
        "scripts", "filters", "unknown",
    )
    private val CRASH_FIELDS = setOf("kind", "v", "vc", "api", "wv", "abi", "screen", "exception", "frames")

    fun exceptionClassName(error: Throwable) = error.javaClass.name.takeIf { it in JAVA_TYPES } ?: "other"

    private fun validFrame(owner: String, method: String, line: Int): Boolean =
        owner.length in 1..160 && method.length in 1..100 && line in -2..10_000_000 &&
            OWNER.matches(owner) && METHOD.matches(method)

    fun frames(error: Throwable): JSONArray {
        val result = JSONArray()
        var current: Throwable? = error
        val visited = ArrayList<Throwable>(4)
        while (current != null && visited.size < 4 && visited.none { it === current }) {
            visited += current
            for (frame in current.stackTrace) {
                if (result.length() >= MAX_FRAMES) return result
                if (validFrame(frame.className, frame.methodName, frame.lineNumber)) {
                    result.put(JSONArray().put(frame.className).put(frame.methodName).put(frame.lineNumber))
                }
            }
            current = current.cause
        }
        return result
    }

    /** Also validate queued files. Never forward a legacy text payload, even after an upgrade. */
    fun validCrash(json: JSONObject): Boolean {
        if (json.keys().asSequence().toSet() != CRASH_FIELDS ||
            !VERSION.matches(json.opt("v") as? String ?: return false) ||
            (json.opt("vc") as? Int ?: return false) !in 1..1_000_000 ||
            (json.opt("api") as? Int ?: return false) !in 29..99 ||
            !WEBVIEW.matches(json.opt("wv") as? String ?: return false) ||
            (json.opt("abi") as? String ?: return false) !in ABIS ||
            (json.opt("screen") as? String ?: return false) !in ALLOWED_SCREENS
        ) return false
        val frames = json.optJSONArray("frames") ?: return false
        if (frames.length() > MAX_FRAMES) return false
        val exception = json.opt("exception") as? String ?: return false
        when (json.opt("kind")) {
            "java_crash" -> if (exception !in JAVA_TYPES) return false
            "native_crash" -> return exception == "NativeCrash" && frames.length() == 0
            "anr" -> return exception == "ANR" && frames.length() == 0
            "non_fatal" -> return exception == "WebViewRenderProcessGone" && frames.length() == 0
            else -> return false
        }
        for (i in 0 until frames.length()) {
            val frame = frames.optJSONArray(i) ?: return false
            if (frame.length() != 3 || !validFrame(
                    frame.opt(0) as? String ?: return false,
                    frame.opt(1) as? String ?: return false,
                    frame.opt(2) as? Int ?: return false,
                )
            ) return false
        }
        return true
    }

    fun webviewMajorVersion(rawVersion: String?): String =
        rawVersion?.substringBefore('.')?.takeIf { WEBVIEW.matches(it) } ?: "unknown"

    fun normalizeAbi(rawAbi: String?): String = rawAbi?.takeIf { it in ABIS } ?: "unknown"

    fun normalizeLanguage(locale: Locale): String = when (locale.language.lowercase(Locale.ROOT)) {
        "en" -> "en"
        "zh" -> if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-Hant" else "zh"
        else -> "other"
    }

    fun normalizeScreen(screen: String?): String = screen?.takeIf { it in ALLOWED_SCREENS } ?: "unknown"
}
