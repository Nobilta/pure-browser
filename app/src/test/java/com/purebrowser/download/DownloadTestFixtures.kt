package com.purebrowser.download

import android.os.Looper
import android.content.Context
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf

/** Finish IO cleanup before Robolectric resets its filesystem and ContentResolver. */
internal fun DownloadHandler.closeAndAwait() = runBlocking {
    val scope = DownloadHandler::class.java.getDeclaredField("transferScope").apply { isAccessible = true }
        .get(this@closeAndAwait) as CoroutineScope
    close()
    val job = scope.coroutineContext[Job]!!
    withTimeout(10_000) {
        while (!job.isCompleted) {
            // A cancelled deletion callback still needs the paused main looper to unwind.
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
    }
}

/** Transfers need an available network in Robolectric. */
internal fun connectedContext(): Context {
    val context = RuntimeEnvironment.getApplication()
    val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
    val shadow = org.robolectric.Shadows.shadowOf(connectivity)
    shadow.setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
        android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, true))
    shadow.setNetworkCapabilities(connectivity.activeNetwork,
        org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().also {
            org.robolectric.Shadows.shadowOf(it).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        })
    return context
}
