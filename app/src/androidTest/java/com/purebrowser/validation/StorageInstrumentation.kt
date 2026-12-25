package com.purebrowser.validation

import android.app.Instrumentation
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.purebrowser.devtools.DevToolsSession
import com.purebrowser.devtools.PageResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/** ProfileStore operations, so the cleanup selection can be checked without the platform. */
internal interface ProfileOps {
    fun names(): List<String>
    fun delete(name: String): Boolean
}

/** Retries one explicitly handed-over profile name and classifies what happened to it. */
internal class ProfileRetry(private val ops: ProfileOps) {
    fun run(name: String): JSONObject {
        val before = ops.names()
        val existed = name in before
        if (!existed) {
            // The list already proves the name is gone, so nothing is attempted.
            return JSONObject().put("name", name).put("existedBefore", false).put("attempted", false)
                .put("before", JSONArray(before)).put("after", JSONArray(ops.names()))
                .put("deleteResult", "not attempted").put("outcome", "absent-before")
                .put("unexpected", false).put("error", JSONObject.NULL)
        }
        var deleteResult = "ok"
        var error: String? = null
        var unexpected = false
        var refused = false
        try {
            if (!ops.delete(name)) deleteResult = "false"
        } catch (state: IllegalStateException) {
            // Only the platform's own refusal counts as occupancy; any other state error keeps its
            // details and fails the cleanup.
            val message = state.message.orEmpty()
            refused = message.contains("in-use", ignoreCase = true)
            unexpected = !refused
            deleteResult = message.ifEmpty { state.javaClass.simpleName }
            error = state.stackTraceToString()
        } catch (other: Throwable) {
            unexpected = true
            deleteResult = other.stackTraceToString()
            error = other.stackTraceToString()
        }
        val after = ops.names()
        val present = name in after
        val outcome = when {
            !present -> "deleted"
            refused -> "in-use"
            else -> "failed"
        }
        if (error == null && present) error = "deleteProfile returned $deleteResult and $name is still listed"
        return JSONObject().put("name", name).put("existedBefore", true).put("attempted", true)
            .put("before", JSONArray(before)).put("after", JSONArray(after))
            .put("deleteResult", deleteResult).put("outcome", outcome)
            .put("unexpected", unexpected).put("error", error ?: JSONObject.NULL)
    }
}

/** A retry record that has to surface as a cleanup failure. */
internal fun JSONObject.isCleanupFailure(): Boolean =
    getString("outcome") == "failed" || getBoolean("unexpected")

/** Scripted stand-in that checks the selection and the outcomes without the platform. */
private class ScriptedProfileOps(
    private var names: List<String>,
    private val inUse: Set<String>,
    private val unrelatedState: Set<String> = emptySet(),
    private val throwAfterRemoval: Set<String> = emptySet(),
    private val falseRetained: Set<String> = emptySet(),
    private val failing: Set<String> = emptySet(),
) : ProfileOps {
    val attempts = mutableListOf<String>()
    override fun names() = names
    override fun delete(name: String): Boolean {
        attempts += name
        if (name in failing) throw IllegalArgumentException("unexpected failure for $name")
        if (name in unrelatedState) throw IllegalStateException("unexpected state for $name")
        if (name in inUse) throw IllegalStateException("Cannot delete in-use profile $name")
        if (name in falseRetained) return false
        if (name in throwAfterRemoval) {
            names = names - name
            throw IllegalStateException("unexpected state after removing $name")
        }
        if (name !in names) return false
        names = names - name
        return true
    }
}

/** Real WebView cookie identity, callback and Profile boundaries, through the production reader. */
internal class StorageInstrumentation(
    private val runner: Instrumentation,
    private val simulateAbort: Boolean = false,
    private val retryProfiles: List<String> = emptyList(),
    private val retryOnly: Boolean = false,
    private val verifyCleanup: Boolean = false,
) {
    @android.annotation.SuppressLint("RequiresFeature")
    fun run() {
        val result = Bundle()
        val checks = JSONArray()
        val skipped = JSONArray()
        var status = -1
        val views = mutableListOf<WebView>()
        val sessions = mutableListOf<DevToolsSession>()
        val url = "https://sub.cookie-contract.test/app/page"
        val profileName = "$PROFILE_PREFIX${System.nanoTime()}"
        val cleanupErrors = JSONArray()
        val retries = JSONArray()
        var ownRecord: JSONObject? = null
        var profileAttached = false
        val managers = mutableListOf<CookieManager>()
        val headers = listOf(
            "sid=root; Path=/; Secure; HttpOnly; SameSite=Lax",
            "sid=app; Path=/app; Secure; HttpOnly; SameSite=Lax",
            "sid=domain; Domain=.cookie-contract.test; Path=/app; Secure",
            "__Host-token=host; Path=/; Secure; HttpOnly",
            "partition=plain; Path=/; Secure",
            "partition=isolated; Path=/; Secure; Partitioned",
        )
        val realOps = object : ProfileOps {
            override fun names() = ProfileStore.getInstance().allProfileNames
            override fun delete(name: String) = ProfileStore.getInstance().deleteProfile(name)
        }
        // Only the names the runner handed over from an earlier round are touched; nothing is
        // selected by prefix, so a profile of another round stays untouched.
        fun recordRetries() {
            retryProfiles.forEach { name ->
                val record = ProfileRetry(realOps).run(name)
                retries.put(record)
                if (record.isCleanupFailure()) cleanupErrors.put("retry $name: " + record.get("error"))
            }
        }
        fun report(): String = JSONObject().put("checks", checks).put("skipped", skipped)
            .put("cleanupErrors", cleanupErrors).put("retries", retries)
            .put("profile", ownRecord ?: JSONObject().put("name", profileName))
            .toString()
        suspend fun set(manager: CookieManager, header: String): Boolean = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                manager.setCookie(url, header) { if (continuation.isActive) continuation.resume(it) }
            }
        }
        if (verifyCleanup) {
            val control = "${PROFILE_PREFIX}control"
            val target = "${PROFILE_PREFIX}target"
            val absent = "${PROFILE_PREFIX}absent"
            val inUse = "${PROFILE_PREFIX}in-use"
            val unrelated = "${PROFILE_PREFIX}unrelated-state"
            val afterRemoval = "${PROFILE_PREFIX}threw-after-removal"
            val falseRetained = "${PROFILE_PREFIX}false-retained"
            val failing = "${PROFILE_PREFIX}failing"
            val ops = ScriptedProfileOps(
                listOf(target, control, inUse, unrelated, afterRemoval, falseRetained, failing),
                inUse = setOf(inUse), unrelatedState = setOf(unrelated),
                throwAfterRemoval = setOf(afterRemoval), falseRetained = setOf(falseRetained),
                failing = setOf(failing),
            )
            fun expect(name: String, outcome: String): JSONObject {
                val record = ProfileRetry(ops).run(name)
                check(record.getString("outcome") == outcome) { "$name expected $outcome but was ${record.getString("outcome")}" }
                return record
            }
            val deleted = expect(target, "deleted")
            check(!deleted.isCleanupFailure()) { "A plain deletion must not fail the cleanup" }
            check(control in ops.names()) { "The retry deleted a profile it was not given" }
            check(deleted.getJSONArray("before").toString().contains(control) &&
                deleted.getJSONArray("after").toString().contains(control)) { "The control profile is missing from the record" }
            val absentRecord = expect(absent, "absent-before")
            check(!absentRecord.getBoolean("attempted") && absent !in ops.attempts) {
                "An already absent name must not be deleted again"
            }
            val inUseRecord = expect(inUse, "in-use")
            check(!inUseRecord.isCleanupFailure()) { "A confirmed occupancy is not a cleanup failure" }
            check(inUse in ops.names()) { "An in-use profile must stay listed" }
            val unrelatedRecord = expect(unrelated, "failed")
            check(unrelatedRecord.isCleanupFailure() && unrelatedRecord.getString("error").contains("unexpected state")) {
                "An unrelated state error has to keep its details"
            }
            val afterRemovalRecord = expect(afterRemoval, "deleted")
            check(afterRemovalRecord.isCleanupFailure() &&
                afterRemovalRecord.getString("error").contains("unexpected state after removing")) {
                "An exception after a successful removal has to stay visible"
            }
            val falseRecord = expect(falseRetained, "failed")
            check(falseRecord.isCleanupFailure() && falseRecord.getString("error").contains("still listed")) {
                "A false return with a listed profile has to name the residue"
            }
            expect(failing, "failed")
            check(failing in ops.names()) { "A failed deletion must stay listed" }
            checks.put("Profile cleanup touches only the handed-over name and classifies absent, deleted, in-use and failed outcomes")
            checks.put("Absent names are not retried; only a confirmed occupancy is in-use; other errors keep their details and fail the cleanup")
            result.putString("storageChecks", report())
            runner.finish(-1, result)
            return
        }
        if (retryOnly) {
            runner.runOnMainSync {
                check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) { "Multi-profile unavailable" }
                recordRetries()
            }
            result.putString("storageChecks", report())
            runner.finish(if (cleanupErrors.length() > 0) 0 else -1, result)
            return
        }
        try {
            runBlocking { withTimeout(30_000) {
                check(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) { "Rich cookie attributes required for this suite" }
                suspend fun page(profile: String? = null): DevToolsSession = withContext(Dispatchers.Main) {
                    val view = WebView(runner.targetContext).also { views += it }
                    if (profile != null) {
                        WebViewCompat.setProfile(view, profile)
                        profileAttached = true
                    }
                    DevToolsSession(view).also { it.onDocumentStarted(url); sessions += it }
                }
                val normal = page()
                val normalManager = withContext(Dispatchers.Main) {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
                        WebViewCompat.getProfile(normal.view).cookieManager else CookieManager.getInstance()
                }.also { managers += it }
                headers.forEach { check(set(normalManager, it)) }
                var snapshot = (normal.storage.cookies(url) as PageResult.Ok).value
                check(snapshot.cookies.count { it.name == "sid" } == 3)
                val app = snapshot.cookies.single { it.name == "sid" && it.path == "/app" && it.domain == "sub.cookie-contract.test" }
                check(normal.storage.writeCookie(snapshot, app.name, "edited", app) is PageResult.Ok)
                snapshot = (normal.storage.cookies(url) as PageResult.Ok).value
                val edited = snapshot.cookies.single { it.name == "sid" && it.value == "edited" }
                check(edited.path == "/app" && edited.httpOnly != null && edited.secure != null && edited.sameSite.equals("Lax", true)) { edited.toString() }
                check(normal.storage.writeCookie(snapshot, edited.name, null, edited) is PageResult.Ok)
                snapshot = (normal.storage.cookies(url) as PageResult.Ok).value
                check(snapshot.cookies.filter { it.name == "sid" }.map { it.value }.toSet() == setOf("root", "domain"))
                checks.put("Editing/deleting a host-only HttpOnly cookie preserves other same-name paths/domains")
                for (name in listOf("__Host-token", "partition")) {
                    snapshot = (normal.storage.cookies(url) as PageResult.Ok).value
                    val row = snapshot.cookies.single { it.name == name && (name != "partition" || it.attribute("partitioned") != null) }
                    check(normal.storage.writeCookie(snapshot, name, null, row) is PageResult.Ok)
                }
                snapshot = (normal.storage.cookies(url) as PageResult.Ok).value
                check(snapshot.cookies.none { it.name == "__Host-token" })
                check(snapshot.cookies.single { it.name == "partition" }.value == "plain")
                checks.put("Host-prefixed and partitioned deletion preserve the unpartitioned cookie")
                check(normal.storage.writeCookie(snapshot, "created", "") is PageResult.Ok)
                check((normal.storage.cookies(url) as PageResult.Ok).value.cookies.any { it.name == "created" && it.value.isEmpty() })
                check(normal.storage.writeCookie(snapshot, "bad;name", "value") !is PageResult.Ok)
                val http = snapshot.copy(url = "http://sub.cookie-contract.test/app/page")
                check(normal.storage.writeCookie(http, "__Secure-rejected", "value") !is PageResult.Ok)
                withContext(Dispatchers.Main) { normal.onDocumentStarted("https://other.test/") }
                check(normal.storage.writeCookie(snapshot, "stale", "value") === PageResult.Unavailable)
                checks.put("Empty values work; malformed/rejected cookies and retired documents fail")
                val multiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
                if (multiProfile) withContext(Dispatchers.Main) { recordRetries() }
                if (multiProfile) {
                    val private = page(profileName)
                    val manager = withContext(Dispatchers.Main) { WebViewCompat.getProfile(private.view).cookieManager }.also { managers += it }
                    val privateSnapshot = (private.storage.cookies(url) as PageResult.Ok).value
                    check(privateSnapshot.cookies.isEmpty())
                    check(private.storage.writeCookie(privateSnapshot, "private", "isolated") is PageResult.Ok)
                    check(manager.getCookie(url).contains("private=isolated"))
                    if (simulateAbort) error("simulated assertion abort")
                    check(!normalManager.getCookie(url).contains("private=isolated"))
                    val after = (private.storage.cookies(url) as PageResult.Ok).value
                    check(private.storage.writeCookie(after, "private", null, after.cookies.single()) is PageResult.Ok)
                    check(normalManager.getCookie(url).contains("sid=root"))
                    checks.put("Private Profile additions and deletions leave normal cookies unchanged")
                } else skipped.put("Multi-profile unavailable")
            } }
        } catch (error: Throwable) {
            status = 0
            result.putString("error", error.stackTraceToString())
        } finally {
            // Each cleanup is attempted independently so a failure in one never skips the others.
            try {
                runBlocking { withTimeout(10_000) {
                    managers.forEach { manager ->
                        (headers + "created=; Path=/; Secure" + "private=; Path=/; Secure").forEach {
                            set(manager, it.substringBefore('=') + "=" + it.substringAfter(';', "").let { attrs -> "; $attrs; Max-Age=0" })
                        }
                    }
                } }
            } catch (error: Throwable) {
                cleanupErrors.put("cookies: " + error.stackTraceToString())
            }
            try {
                runner.runOnMainSync {
                    sessions.forEach { it.close() }
                    views.forEach { it.destroy() }
                }
            } catch (error: Throwable) {
                cleanupErrors.put("webviews: " + error.stackTraceToString())
            }
            // The named profile is only deleted after its WebView has been destroyed, and
            // ProfileStore is a UI-thread API.
            if (profileAttached) {
                try {
                    runner.runOnMainSync { ownRecord = ProfileRetry(realOps).run(profileName) }
                } catch (error: Throwable) {
                    cleanupErrors.put("profile $profileName: " + error.stackTraceToString())
                }
                ownRecord?.takeIf { it.isCleanupFailure() }?.let {
                    cleanupErrors.put("profile $profileName: " + it.get("error"))
                }
            }
        }
        result.putString("storageChecks", report())
        if (cleanupErrors.length() > 0 && !result.containsKey("error")) {
            status = 0
            result.putString("error", "Cleanup failed: " + cleanupErrors)
        }
        runner.finish(status, result)
    }

    private companion object {
        const val PROFILE_PREFIX = "cookie-validation-"
    }
}
