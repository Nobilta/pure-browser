package com.purebrowser.dlna

import android.net.InetAddresses
import com.purebrowser.network.BrowserNetwork
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Discovery replies are untrusted. Validate the addresses actually used by the socket. */
internal object RendererHttp {
    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .dns { host ->
            BrowserNetwork.lookup(host).filter(::allowsAddress).ifEmpty {
                throw UnknownHostException("Renderer endpoint is not a remote unicast address")
            }
        }
        .build()

    internal fun allowsAddress(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress &&
            !address.address.contentEquals(byteArrayOf(-1, -1, -1, -1))

    fun newCall(request: Request, connectSeconds: Long, readSeconds: Long): Call {
        val url = request.url
        require(url.username.isEmpty() && url.password.isEmpty()) { "Renderer URL contains credentials" }
        // OkHttp may bypass Dns for numeric hosts; names are checked in Dns, without a second lookup.
        if (InetAddresses.isNumericAddress(url.host)) {
            require(allowsAddress(InetAddresses.parseNumericAddress(url.host))) { "Invalid renderer address" }
        }
        return client.newBuilder()
            .connectTimeout(connectSeconds, TimeUnit.SECONDS)
            .readTimeout(readSeconds, TimeUnit.SECONDS)
            .build().newCall(request)
    }
}
