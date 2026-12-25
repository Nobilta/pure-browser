package com.purebrowser.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** Keep cancellation attached until the caller has consumed and closed the response. */
internal suspend fun <T> Call.readCancellable(read: suspend (Response) -> T): T = coroutineScope {
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { this@readCancellable.cancel() }
    }
    try {
        coroutineContext.ensureActive()
        execute().use { read(it) }
    } catch (error: IOException) {
        coroutineContext.ensureActive()
        throw error
    } finally { cancellation.cancel() }
}
