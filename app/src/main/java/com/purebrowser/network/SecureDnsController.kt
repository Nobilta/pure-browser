package com.purebrowser.network

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebView
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.purebrowser.data.BrowserPreferencesRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.util.WeakHashMap

/** Applies one app-level WebView override and gates first navigation until its callback arrives. */
class SecureDnsController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val platform: Platform = AndroidPlatform(context),
) {
    /**
     * The platform's proxy override operations. Tests implement this to deliver callbacks in an
     * arbitrary order without a real WebView or DNS proxy.
     */
    interface Platform {
        fun supported(): Boolean
        suspend fun address(): String?
        fun runningAddress(): String?
        fun setOverride(address: String, callback: () -> Unit)
        fun clearOverride(callback: () -> Unit)
    }

    private class AndroidPlatform(private val context: Context) : Platform {
        override fun supported(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        override suspend fun address(): String? = withContext(Dispatchers.IO) { BrowserNetwork.proxyAddress() }
        override fun runningAddress(): String? = BrowserNetwork.runningProxyAddress()
        @SuppressLint("RequiresFeature") // apply() only calls setOverride after platform.supported() checks PROXY_OVERRIDE.
        override fun setOverride(address: String, callback: () -> Unit) {
            ProxyController.getInstance().setProxyOverride(
                ProxyConfig.Builder().addProxyRule(address).removeImplicitRules().build(),
                context.mainExecutor,
            ) { callback() }
        }
        @SuppressLint("RequiresFeature") // apply() only calls clearOverride after platform.supported() checks PROXY_OVERRIDE.
        override fun clearOverride(callback: () -> Unit) {
            ProxyController.getInstance().clearProxyOverride(context.mainExecutor) { callback() }
        }
    }

    private class ProxyCallbackTimeout : Exception("WebView proxy override callback timed out")

    data class State(val applying: Boolean = false, val error: Boolean = false, val supported: Boolean = true)
    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState
    private val views = WeakHashMap<WebView, Unit>()
    private var applied: SecureDnsSettings? = null
    private var appliedAddress: String? = null
    // False after a callback timeout/provider exception: the WebView route is unknown until the
    // latest set/clear operation is acknowledged. Comparing addresses alone would let a later
    // identical change skip the required override and unblock the page prematurely.
    private var routeConfirmed = true
    private var prepared = false
    private var job: Job? = null
    private var completion = CompletableDeferred<Unit>().apply { complete(Unit) }
    // Retry route failures on the next navigation; unsupported providers stay fail-closed.
    val settled: Boolean get() = completion.isCompleted && (!mutableState.value.error || !mutableState.value.supported)
    private val prefs = context.getSharedPreferences("browser_preferences", Context.MODE_PRIVATE)
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf("doh_enabled", "doh_provider", "doh_custom_url", "doh_custom_bootstrap", "doh_scope", "doh_domains")) {
            scope.launch {
                BrowserNetwork.configure(BrowserPreferencesRepository(context).loadAfterChange().secureDns)
                if (prepared && (applied?.enabled != BrowserNetwork.settings.enabled || mutableState.value.error)) apply()
            }
        }
    }

    init {
        BrowserNetwork.configure(BrowserPreferencesRepository(context).load().secureDns)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        BrowserNetwork.watchNetworks(context)
        BrowserNetwork.onProxyChanged = {
            scope.launch {
                if (prepared && BrowserNetwork.settings.enabled) {
                    if (BrowserNetwork.runningProxyAddress() != null) apply()
                    else {
                        // Keep failure visible and fail closed. A new page or a settings
                        // change recreates the route; an accept error cannot start a retry loop.
                        routeConfirmed = false
                        mutableState.value = State(error = true, supported = mutableState.value.supported)
                        setBlockNetworkLoads(true)
                    }
                }
            }
        }
    }

    fun prepare() {
        if (prepared) return
        prepared = true
        apply()
    }

    fun attach(view: WebView) {
        views[view] = Unit
        try {
            view.settings.blockNetworkLoads = !settled || mutableState.value.error
        } catch (_: RuntimeException) {
            views.remove(view)
        }
        if (prepared && mutableState.value.error && mutableState.value.supported) apply()
    }

    fun detach(view: WebView) {
        views.remove(view)
    }

    private fun setBlockNetworkLoads(blocked: Boolean) {
        val iterator = views.keys.iterator()
        while (iterator.hasNext()) {
            val view = iterator.next()
            try {
                view.settings.blockNetworkLoads = blocked
            } catch (_: RuntimeException) {
                // A destroyed WebView can throw when its settings are touched; drop it
                // so live views still update and completion always fires.
                iterator.remove()
            }
        }
    }

    suspend fun awaitApplied() {
        if (mutableState.value.error && mutableState.value.supported) apply()
        completion.await()
    }

    private fun apply() {
        // A preference transaction can notify both keys; process its latest snapshot once.
        if (job?.isActive == true) return
        completion = CompletableDeferred()
        mutableState.value = State(applying = true, supported = mutableState.value.supported)
        setBlockNetworkLoads(true)
        job = scope.launch {
            try {
                while (true) {
                    val desired = BrowserNetwork.settings
                    val supported = platform.supported()
                    if (!supported && desired.enabled) {
                        mutableState.value = State(error = true, supported = false)
                        return@launch
                    }
                    val address = if (desired.enabled && supported) platform.address() else null
                    if (supported && (!routeConfirmed || address != appliedAddress)) {
                        val changed = CompletableDeferred<Unit>()
                        if (address != null) platform.setOverride(address) { changed.complete(Unit) }
                        else platform.clearOverride { changed.complete(Unit) }
                        // The callback is the only proof that the provider accepted the override.
                        // A lost callback must fail the route instead of holding navigation closed
                        // forever; a late callback only completes this per-attempt deferred.
                        if (withTimeoutOrNull(PROXY_CALLBACK_TIMEOUT_MS) { changed.await() } == null) {
                            throw ProxyCallbackTimeout()
                        }
                        appliedAddress = address
                        routeConfirmed = true
                    }
                    if (desired != BrowserNetwork.settings) continue
                    if (desired.enabled && routeConfirmed) {
                        // A native request can replace the proxy before WebView acknowledges
                        // its previous address. Apply the live address before unblocking views.
                        val running = platform.runningAddress() ?: throw java.io.IOException("DNS proxy stopped")
                        if (appliedAddress != running) continue
                    }
                    applied = desired
                    mutableState.value = State(supported = supported)
                    break
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                routeConfirmed = false
                mutableState.value = State(error = true)
                throw cancelled
            } catch (_: Exception) {
                // ProxyController/provider calls can fail with runtime exceptions as well as IO.
                // Any failure leaves the actual route unconfirmed; retry must ask the provider again.
                routeConfirmed = false
                mutableState.value = State(error = true)
            } finally {
                setBlockNetworkLoads(
                    mutableState.value.error ||
                        mutableState.value.applying ||
                        (mutableState.value.supported && !routeConfirmed),
                )
                completion.complete(Unit)
            }
        }
    }

    companion object {
        /**
         * WebView acknowledges an override on the main executor, usually within a frame. Ten
         * seconds still tolerates scheduling stalls, while keeping a lost callback from holding
         * navigation blocked for the whole session.
         */
        internal const val PROXY_CALLBACK_TIMEOUT_MS = 10_000L
    }
}
