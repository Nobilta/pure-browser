package com.purebrowser.network

import android.net.Network
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL

/** Process-wide routing only; request headers, cookies, retries and ownership stay with callers. */
object BrowserNetwork {
    @Volatile var settings = SecureDnsSettings()
        private set
    private val client by lazy { secureDnsClient() }
    private val resolvers by lazy { SecureDnsProvider.entries.filter { it != SecureDnsProvider.CUSTOM }.associateWith { it.resolver(client) } }
    // Text and update requests need Call.cancel() to interrupt an in-flight body read.
    // Routing stays here; callers retain redirect validation, headers and response limits.
    private val cancellableClient by lazy {
        okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build()
    }

    /** Keep each service's timeouts and redirect policy while sharing the user's DNS route. */
    internal fun routed(client: okhttp3.OkHttpClient): okhttp3.OkHttpClient =
        if (settings.enabled) client.newBuilder().proxy(proxy()).build() else client

    internal fun newCall(request: okhttp3.Request, connectTimeoutSeconds: Long, readTimeoutSeconds: Long): okhttp3.Call =
        cancellableClient.newBuilder()
            .apply { if (settings.enabled) proxy(proxy()) }
            .connectTimeout(connectTimeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            .build().newCall(request)

    private var local: LocalDnsProxy? = null
    @Volatile internal var onProxyChanged: () -> Unit = {}
    @Synchronized private fun localRoute(): LocalDnsProxy {
        local?.takeIf { it.isRunning }?.let { return it }
        return LocalDnsProxy(onFailure = { onProxyChanged() }, resolve = { lookup(it) }).also {
            local = it
            onProxyChanged()
        }
    }
    @Synchronized internal fun runningProxyAddress(): String? = local?.takeIf { it.isRunning }?.overrideAddress
    private val networkRoutes = mutableMapOf<Network, LocalDnsProxy>()
    private var connectivity: android.net.ConnectivityManager? = null

    internal fun watchNetworks(context: android.content.Context) {
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
        connectivity = manager
        manager.registerNetworkCallback(android.net.NetworkRequest.Builder()
            .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
            object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    val route = synchronized(networkRoutes) { networkRoutes.remove(network) }
                    route?.shutdown(awaitTermination = false)
                }
            })
    }

    @Volatile private var customResolver: Pair<SecureDnsSettings, okhttp3.Dns>? = null

    fun configure(value: SecureDnsSettings) { settings = value }

    @Synchronized private fun customDns(value: SecureDnsSettings): okhttp3.Dns {
        return customResolver?.takeIf { it.first.customUrl == value.customUrl && it.first.customBootstrap == value.customBootstrap }?.second
            ?: value.resolver(client).also { customResolver = value to it }
    }

    internal fun proxy(): Proxy = localRoute().proxy
    private val LocalDnsProxy.overrideAddress get() = "http://127.0.0.1:${address.port}"
    internal fun proxyAddress(): String = localRoute().overrideAddress

    fun openConnection(url: URL, network: Network? = null): HttpURLConnection {
        if (!settings.enabled) return (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        // Bind the upstream, not the loopback hop, to the media request's chosen network.
        val route = if (network == null) proxy() else synchronized(networkRoutes) {
            // Serialize creation with onLost and reject late requests captured on a lost network.
            if (connectivity?.getNetworkCapabilities(network) == null) throw java.io.IOException("Network unavailable")
            (networkRoutes[network]?.takeIf { it.isRunning } ?: run {
                LocalDnsProxy(bind = { socket -> network.bindSocket(socket) }, resolve = { lookup(it, network) })
                    .also { networkRoutes[network] = it }
            }).proxy
        }
        return url.openConnection(route) as HttpURLConnection
    }

    fun lookup(host: String, network: Network? = null): List<InetAddress> {
        val raw = host.removeSurrounding("[", "]")
        // Numeric addresses and the reserved loopback name need no DNS service.
        if (android.net.InetAddresses.isNumericAddress(raw)) return listOf(android.net.InetAddresses.parseNumericAddress(raw))
        if (raw.contains(':') || raw.isNotEmpty() && raw.all { it in '0'..'9' || it == '.' }) throw java.net.UnknownHostException(host)
        val name = try { java.net.IDN.toASCII(raw).lowercase(java.util.Locale.ROOT).trimEnd('.') }
            catch (_: IllegalArgumentException) { throw java.net.UnknownHostException(host) }
        if (name.isEmpty() || name.all { it in '0'..'9' || it == '.' }) throw java.net.UnknownHostException(host)
        if (name == "localhost" || name.endsWith(".localhost")) return listOf(InetAddress.getByName("127.0.0.1"))
        val current = settings
        return if (current.usesDoh(name)) (if (current.provider == SecureDnsProvider.CUSTOM) customDns(current) else resolvers.getValue(current.provider)).lookup(name)
        else (network?.getAllByName(name) ?: InetAddress.getAllByName(name)).toList()
    }
}
