package com.purebrowser.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive

/**
 * Serializes deferred navigation at the privacy and document-start initialization boundaries.
 * Each boundary keeps the latest request. Selected-tab restoration runs before deferred navigation.
 * The owning Activity supplies lifecycleScope,
 * so destroying the window also cancels both waits.
 */
internal class NavigationReadiness(
    private val scope: CoroutineScope,
    private val privacyReady: () -> Boolean,
    private val preparePrivacy: suspend () -> Boolean,
    private val scriptsReady: () -> Boolean,
    private val prepareScripts: suspend () -> Unit,
    private val refreshScripts: () -> Unit,
) {
    private var privacyJob: Job? = null
    private var scriptJob: Job? = null
    private var initialRestore: (() -> Unit)? = null
    private var scriptRestore: (() -> Unit)? = null
    // Explicit replacement discards a retained request; host-scope cancellation deliberately does not.
    private var privacyDiscard: (() -> Unit)? = null
    private var scriptDiscard: (() -> Unit)? = null

    fun restoreInitialTab(action: () -> Unit) {
        if (!awaitTabPrivacy(action)) action()
    }

    /** Keep the latest incoming action queued behind the newly attached profile's tab. */
    fun restoreAfterProfileRetry(action: () -> Unit) {
        if (privacyJob?.isActive == true) initialRestore = action else action()
    }

    /** A manual switch must never replay the outgoing profile's queued action. */
    fun cancelPrivacy() {
        privacyJob?.cancel()
        privacyJob = null
        initialRestore = null
        discardPrivacyRequest()
    }

    /** Restoring the selected tab must precede a later URL/history request. */
    fun awaitTabPrivacy(action: () -> Unit): Boolean {
        if (privacyReady()) {
            cancelPrivacy()
            return false
        }
        initialRestore = action
        deferPrivacy(null)
        return true
    }

    fun awaitPrivacy(onDiscard: (() -> Unit)? = null, action: () -> Unit): Boolean {
        if (privacyReady()) {
            privacyJob?.cancel()
            privacyJob = null
            discardPrivacyRequest()
            val restore = initialRestore
            initialRestore = null
            restore?.invoke()
            return false
        }
        deferPrivacy(action, onDiscard)
        return true
    }

    private fun discardPrivacyRequest() {
        val discard = privacyDiscard
        privacyDiscard = null
        discard?.invoke()
    }

    private fun deferPrivacy(action: (() -> Unit)?, onDiscard: (() -> Unit)? = null) {
        privacyJob?.cancel()
        discardPrivacyRequest()
        privacyDiscard = onDiscard
        privacyJob = scope.launch {
            val prepared = preparePrivacy()
            ensureActive()
            privacyJob = null
            privacyDiscard = null
            if (prepared) {
                val restore = initialRestore
                initialRestore = null
                restore?.invoke()
                action?.invoke()
            } else onDiscard?.invoke()
        }
    }

    fun awaitTabScripts(action: () -> Unit): Boolean = awaitScripts(action, restoreTab = true)

    fun awaitScripts(onDiscard: (() -> Unit)? = null, action: () -> Unit): Boolean =
        awaitScripts(action, restoreTab = false, onDiscard = onDiscard)

    private fun awaitScripts(
        action: () -> Unit,
        restoreTab: Boolean,
        onDiscard: (() -> Unit)? = null,
    ): Boolean {
        if (scriptsReady()) {
            scriptJob?.cancel()
            scriptJob = null
            discardScriptRequest()
            val restore = scriptRestore
            scriptRestore = null
            refreshScripts()
            if (!restoreTab) restore?.invoke()
            return false
        }
        scriptJob?.cancel()
        discardScriptRequest()
        scriptDiscard = onDiscard
        if (restoreTab) scriptRestore = action
        scriptJob = scope.launch {
            prepareScripts()
            ensureActive()
            // A failed route drops this request; another user navigation may supply a new one.
            if (!scriptsReady()) {
                scriptJob = null
                discardScriptRequest()
                return@launch
            }
            refreshScripts()
            val restore = scriptRestore
            scriptRestore = null
            scriptJob = null
            scriptDiscard = null
            restore?.invoke()
            if (!restoreTab) action()
        }
        return true
    }

    private fun discardScriptRequest() {
        val discard = scriptDiscard
        scriptDiscard = null
        discard?.invoke()
    }

    /** A pending script load belongs to the profile being left. */
    fun cancelScripts() {
        scriptJob?.cancel()
        scriptJob = null
        scriptRestore = null
        discardScriptRequest()
    }
}
