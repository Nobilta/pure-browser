package com.purebrowser.userscript

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only pending user decisions live here; grants are owned by the requesting document. */
class UserScriptInteraction {
    class Connection(val script: String, val page: String, val host: String) {
        internal val decision = CompletableDeferred<Boolean>()
        fun answer(allow: Boolean) { decision.complete(allow) }
    }
    private val pending = MutableStateFlow<List<Connection>>(emptyList())
    val connections = pending.asStateFlow()

    suspend fun allow(script: String, page: String, host: String): Boolean {
        val request = Connection(script, page, host)
        pending.value += request
        return try { request.decision.await() }
        finally { pending.value -= request }
    }
}
