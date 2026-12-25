package com.purebrowser.password

import android.webkit.WebView
import androidx.compose.runtime.*
import java.security.SecureRandom

internal class PasswordController(
    val store: PasswordStore,
    val isCurrent: (WebView) -> Boolean,
    private val isPrivate: () -> Boolean,
) {
    val enabled: Boolean get() = store.state.value.let { it.ready && it.enabled }

    data class Target(val runtime: PasswordRuntime, val view: WebView, val origin: String,
        val document: String, val field: String, val kind: String, val username: String,
        val suggest: Boolean, val allowAutomaticFill: Boolean)
    var target by mutableStateOf<Target?>(null)
        private set
    var candidate by mutableStateOf<SavedPassword?>(null)
        private set
    var privateCandidate by mutableStateOf(false)
        private set
    var choosing by mutableStateOf(false)

    fun focus(runtime: PasswordRuntime, view: WebView, origin: String, document: String, field: String, kind: String, username: String,
        suggest: Boolean, allowAutomaticFill: Boolean) {
        if (!isCurrent(view) || !enabled || field.length !in 1..64) return
        choosing = false
        target = Target(runtime, view, origin, document, field, kind, username.take(1024), suggest, allowAutomaticFill)
    }
    fun clearFocus(runtime: PasswordRuntime) { if (target?.runtime === runtime) { target = null; choosing = false } }
    fun clearPage() { target = null; choosing = false; candidate = null }
    fun offerSave(view: WebView, origin: String, username: String, password: String, explicit: Boolean = false) {
        if (!isCurrent(view) || (isPrivate() && !explicit) || password.length !in 1..4096 || username.length > 1024) return
        val data = store.state.value.data
        if (!explicit && data == null) return
        if (!enabled || (!explicit && origin in data?.excludedOrigins.orEmpty())) return
        if (data?.entries?.any { it.origin == origin && it.username == username && it.password == password } == true) return
        privateCandidate = isPrivate()
        candidate = SavedPassword(origin = origin, username = username, password = password)
    }
    fun requestSave() { target?.let { it.runtime.requestSave(it) } }
    fun dismissSave() { candidate = null }
    fun fill(entry: SavedPassword, automatic: Boolean = false): Boolean {
        val current = target ?: return false
        if (entry.origin != current.origin) return false
        return current.runtime.fill(current, entry.username, entry.password, false, automatic).also { choosing = false }
    }
    fun generate(): Boolean {
        val current = target ?: return false
        val random = SecureRandom()
        val groups = listOf("abcdefghijkmnopqrstuvwxyz", "ABCDEFGHJKLMNPQRSTUVWXYZ", "23456789", "!@#%+-_")
        val alphabet = groups.joinToString("")
        val chars = (groups.map { it[random.nextInt(it.length)] } + List(16) { alphabet[random.nextInt(alphabet.length)] }).toMutableList()
        java.util.Collections.shuffle(chars, random)
        val password = chars.joinToString("")
        return current.runtime.fill(current, "", password, true).also { choosing = false }
    }
}
