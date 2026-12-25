package com.purebrowser.site

import android.Manifest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Site consent and Android permission are separate gates. Every callback completes once. */
class WebsitePermissions(
    private val scope: CoroutineScope,
    private val isGranted: (String) -> Boolean,
    private val launchRuntime: (Array<String>) -> Unit,
    private val onSaveError: () -> Unit,
) {
    data class Prompt(val origin: String, val capabilities: List<SiteCapability>, val privateSession: Boolean)
    var prompt by mutableStateOf<Prompt?>(null)
        private set

    private class Pending(
        val key: Any, val prompt: Prompt, val repository: SiteSettingsRepository,
        val isCurrent: () -> Boolean, val reply: (Boolean) -> Unit,
    ) {
        @Volatile var done = false
        var remember = false
        fun finish(allowed: Boolean) {
            if (done) return
            done = true
            runCatching { reply(allowed && isCurrent()) }
        }
    }
    private var pending: Pending? = null
    private var runtimePending: Pending? = null
    // Keep the queued request's identity so MainActivity.onPermissionRequestCanceled can cancel
    // exactly that request while the previous choice is still being persisted.
    private class Queued(val key: Any, val reply: (Boolean) -> Unit) {
        @Volatile var done = false
        var start: () -> Unit = {}
        fun finish(allowed: Boolean) {
            if (done) return
            done = true
            runCatching { reply(allowed) }
        }
    }
    private var queued: Queued? = null

    /** Test seam for the asynchronous choice write; production uses the repository directly. */
    internal var persistChoice: suspend (SiteSettingsRepository, String, (SiteSettings) -> SiteSettings) -> Unit =
        { repository, origin, transform -> repository.update(origin, transform) }

    fun request(key: Any, url: String, capabilities: List<SiteCapability>, privateSession: Boolean,
        repository: SiteSettingsRepository, isCurrent: () -> Boolean, reply: (Boolean) -> Unit) {
        val origin = SiteOrigin.of(url)
        if (origin == null || !SiteOrigin.canRequestPermission(origin) || capabilities.isEmpty() ||
            !isCurrent() || runtimePending != null) { runCatching { reply(false) }; return }
        if (pending != null && prompt == null && runtimePending == null) {
            // The previous decision was accepted and its write is still in flight. Replaying this
            // request after that write keeps the callback and the remembered choice consistent.
            // Detach each replaced callback before replying so a throwing or re-entrant callback
            // cannot corrupt the queue.
            val item = Queued(key, reply)
            item.start = { request(key, url, capabilities, privateSession, repository, isCurrent, item::finish) }
            val previous = queued
            queued = item
            previous?.finish(false)
            return
        }
        cancel()
        // The dismissed request's callback may start a newer request synchronously; that request
        // owns the gate now, so this one completes without replacing it.
        if (pending != null) { runCatching { reply(false) }; return }
        val request = Pending(key, Prompt(origin, capabilities.distinct(), privateSession), repository, isCurrent, reply)
        val settings = repository.get(origin)
        if (capabilities.any { settings.permission(it) == SitePermission.BLOCK }) { request.finish(false); return }
        pending = request
        if (capabilities.all { settings.permission(it) == SitePermission.ALLOW }) grantRuntime(request)
        else prompt = request.prompt
    }

    fun respond(allow: Boolean, remember: Boolean) {
        val request = pending ?: return
        if (prompt == null || runtimePending != null) return
        prompt = null
        if (!request.isCurrent()) { cancel(); return }
        request.remember = remember
        if (allow) grantRuntime(request) else complete(request, false)
    }

    private fun grantRuntime(request: Pending) {
        val missing = runtimePermissions(request.prompt.capabilities).filterNot(isGranted)
        if (missing.isEmpty()) complete(request, true) else {
            runtimePending = request
            runCatching { launchRuntime(missing.toTypedArray()) }.onFailure {
                runtimePending = null
                complete(request, false, saveChoice = false)
            }
        }
    }

    fun onRuntimeResult() {
        val request = runtimePending ?: return
        runtimePending = null
        val granted = runtimePermissions(request.prompt.capabilities).all(isGranted)
        // A failed Android prompt must not create a remembered website denial.
        complete(request, granted, saveChoice = granted)
    }

    private fun complete(request: Pending, allowed: Boolean, saveChoice: Boolean = true) {
        scope.launch {
            // Disconnect this request's state before any external reply or persistence failure.
            if (request.done || pending !== request || !request.isCurrent()) {
                if (releasePending(request)) refuseQueued()
                request.finish(false)
                return@launch
            }
            if (request.remember && saveChoice) {
                try {
                    persistChoice(request.repository, request.prompt.origin) { current ->
                        if (request.done) current else request.prompt.capabilities.fold(current) { settings, capability ->
                            settings.withPermission(capability, if (allowed) SitePermission.ALLOW else SitePermission.BLOCK)
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    if (releasePending(request)) refuseQueued()
                    request.finish(false)
                    throw cancelled
                } catch (_: Exception) {
                    // Persistence failure does not reverse the user's decision for
                    // this request. Navigation/cancellation and OS grants still gate it.
                    runCatching { onSaveError() }
                }
            }
            val current = releasePending(request)
            request.finish(allowed && current && request.isCurrent())
            drainQueued()
        }
    }

    /** Clears pending/prompt only when they still belong to [request]; returns whether they did. */
    private fun releasePending(request: Pending): Boolean {
        if (pending !== request) return false
        pending = null
        prompt = null
        return true
    }

    private fun refuseQueued() {
        val next = queued
        queued = null
        next?.finish(false)
    }

    private fun drainQueued() {
        val next = queued ?: return
        queued = null
        runCatching { next.start() }.onFailure { next.finish(false) }
    }

    fun cancel(key: Any? = null) {
        if (key != null) {
            val queuedMatch = queued?.takeIf { it.key == key }
            if (queuedMatch != null) {
                queued = null
                queuedMatch.finish(false)
            }
            if (pending?.key != key) return
        }
        val request = pending
        // Disconnect pending and queued state before calling any external reply; global cancel
        // also clears the queue when there is no current request.
        pending = null
        prompt = null
        val queuedRequest = queued
        queued = null
        request?.finish(false)
        queuedRequest?.finish(false)
        // Keep the cancelled runtime token until Android returns; never apply that
        // result to a later site's request through the same ActivityResult launcher.
    }

    private fun runtimePermissions(capabilities: List<SiteCapability>): List<String> = capabilities.mapNotNull {
        when (it) {
            SiteCapability.CAMERA -> Manifest.permission.CAMERA
            SiteCapability.MICROPHONE -> Manifest.permission.RECORD_AUDIO
            SiteCapability.LOCATION -> if (isGranted(Manifest.permission.ACCESS_COARSE_LOCATION)) null
                else Manifest.permission.ACCESS_FINE_LOCATION
            SiteCapability.PROTECTED_MEDIA -> null
        }
    }.let { permissions ->
        if (Manifest.permission.ACCESS_FINE_LOCATION in permissions) permissions + Manifest.permission.ACCESS_COARSE_LOCATION
        else permissions
    }
}
