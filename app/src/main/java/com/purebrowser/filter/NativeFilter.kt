package com.purebrowser.filter

import android.util.Log
import com.purebrowser.core.ResourceType
import java.io.Closeable

/**
 * Kotlin side of the Rust filter engine.
 *
 * The native symbol names encode this exact package and class name, so moving or renaming
 * this file breaks JNI resolution at the first call. Keep them in sync with
 * `rust/adblock/src/lib.rs`.
 *
 * Not thread-safe for [addList]: load every list before the first [shouldBlock]. Reads are
 * safe to make from the many threads WebView uses for subresource loading, because the
 * engine is immutable once loaded.
 */
class NativeFilter private constructor(private var handle: Long) : Closeable {

    /** Number of network rules currently loaded. */
    val ruleCount: Int
        get() = if (handle == 0L) 0 else nativeRuleCount(handle)

    val unsupportedRuleCount: Int
        get() = if (handle == 0L) 0 else nativeUnsupportedCount(handle)

    /**
     * Rules dropped because a rule set was full.
     *
     * Reported apart from [unsupportedRuleCount]: this many rules were refused because the
     * subscriptions together are longer than the engine holds, which trimming them fixes, while
     * the unsupported count is syntax the engine does not implement.
     */
    val refusedRuleCount: Int
        get() = if (handle == 0L) 0 else nativeRefusedCount(handle)

    fun cosmeticCss(url: String, topUrl: String = ""): String = if (handle == 0L) "" else
        nativeCosmeticCss(handle, url, topUrl).orEmpty()

    fun cosmeticScriptlets(url: String, topUrl: String = ""): String = if (handle == 0L) "" else
        nativeCosmeticScriptlets(handle, url, topUrl).orEmpty()

    fun cosmeticProcedural(url: String, topUrl: String = ""): String = if (handle == 0L) "" else
        nativeCosmeticProcedural(handle, url, topUrl).orEmpty()

    /**
     * Parses [text] as an EasyList-syntax filter list and adds its network rules.
     *
     * Returns the total rule count after loading, or -1 if the engine has been closed or the
     * native side failed. Cosmetic rules and unsupported syntax are skipped, not an error.
     */
    fun addList(text: String): Int {
        if (handle == 0L) return -1
        return nativeAddList(handle, text)
    }

    /**
     * Whether [requestUrl] should be blocked for a page at [documentUrl].
     *
     * Returns false for a closed engine. Native aborts cannot be caught by Kotlin; bounded
     * inputs and native regression/sanitizer checks cover that boundary.
     */
    fun shouldBlock(requestUrl: String, documentUrl: String, type: ResourceType): Boolean {
        if (handle == 0L || requestUrl.length > 8192 || documentUrl.length > 8192) return false
        // The library is checked at creation and the handle is checked above. Native errors
        // must not be silently reported as an ordinary "allow" decision.
        return nativeShouldBlock(handle, requestUrl, documentUrl, type.ordinal)
    }

    /** Returns 0=allow, 1=block, or [FilterController.FilterAction.code] (2..=14) for built-in redirect stubs. */
    fun matchAction(requestUrl: String, documentUrl: String, type: ResourceType): Int {
        if (handle == 0L || requestUrl.length > 8192 || documentUrl.length > 8192) return 0
        return nativeMatchAction(handle, requestUrl, documentUrl, type.ordinal)
    }

    /** Strips tracking query parameters matched by `$removeparam`; null if unchanged. */
    fun cleanUrl(requestUrl: String, documentUrl: String, type: ResourceType): String? {
        if (handle == 0L || requestUrl.length > 8192 || documentUrl.length > 8192) return null
        return nativeCleanUrl(handle, requestUrl, documentUrl, type.ordinal)
    }

    /** Frees the native engine. Subsequent calls are no-ops that allow every request. */
    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeFree(h)
    }

    companion object {
        private const val TAG = "NativeFilter"

        /** False when the .so could not be loaded; every filter feature then no-ops. */
        val isAvailable: Boolean = try {
            System.loadLibrary("browser_native")
            true
        } catch (e: UnsatisfiedLinkError) {
            // Happens on an ABI the crate was not cross-compiled for. Not fatal: the browser
            // works without filtering.
            Log.w(TAG, "filter engine unavailable, ad blocking disabled", e)
            false
        }

        /** Creates an empty engine, or null if the native library is missing. */
        fun createOrNull(): NativeFilter? {
            if (!isAvailable) return null
            val handle = nativeNew()
            if (handle == 0L) {
                Log.w(TAG, "nativeNew returned a null handle")
                return null
            }
            return NativeFilter(handle)
        }

        /** Explanation parses its input directly; it does not use a live engine handle. */
        fun explainList(text: String, requestUrl: String, documentUrl: String, type: ResourceType): Pair<String?, String?> {
            check(isAvailable) { "Filter engine unavailable" }
            val lines = nativeExplainList(text, requestUrl, documentUrl, type.ordinal).orEmpty().split('\n', limit = 2)
            return lines.getOrNull(0)?.takeIf { it.isNotBlank() } to lines.getOrNull(1)?.takeIf { it.isNotBlank() }
        }

        /**
         * Counts network/cosmetic rules with the same parser the engine uses, packed as
         * `network << 32 | cosmetic`; -1 when the list has no rules or the library is absent.
         * FilterListFormat falls back to its Kotlin scanner only on JVM tests.
         */
        fun listStats(text: String): Long = if (isAvailable) nativeListStats(text) else -1L

        @JvmStatic private external fun nativeNew(): Long
        @JvmStatic private external fun nativeFree(handle: Long)
        @JvmStatic private external fun nativeAddList(handle: Long, text: String): Int
        @JvmStatic private external fun nativeListStats(text: String): Long
        @JvmStatic private external fun nativeShouldBlock(
            handle: Long,
            requestUrl: String,
            documentUrl: String,
            resourceType: Int,
        ): Boolean
        @JvmStatic private external fun nativeMatchAction(
            handle: Long,
            requestUrl: String,
            documentUrl: String,
            resourceType: Int,
        ): Int
        @JvmStatic private external fun nativeCleanUrl(
            handle: Long,
            requestUrl: String,
            documentUrl: String,
            resourceType: Int,
        ): String?
        @JvmStatic private external fun nativeRuleCount(handle: Long): Int
        @JvmStatic private external fun nativeUnsupportedCount(handle: Long): Int
        @JvmStatic private external fun nativeRefusedCount(handle: Long): Int
        @JvmStatic private external fun nativeExplainList(text: String, url: String, document: String, type: Int): String?
        @JvmStatic private external fun nativeCosmeticCss(handle: Long, url: String, topUrl: String): String?
        @JvmStatic private external fun nativeCosmeticScriptlets(handle: Long, url: String, topUrl: String): String?
        @JvmStatic private external fun nativeCosmeticProcedural(handle: Long, url: String, topUrl: String): String?
    }
}
