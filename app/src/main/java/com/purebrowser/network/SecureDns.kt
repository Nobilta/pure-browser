package com.purebrowser.network

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.net.IDN
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

enum class SecureDnsProvider(val title: String, val endpoint: String, private vararg val bootstrap: String) {
    DNSPOD("DNSPod", "https://doh.pub/dns-query", "1.12.12.12", "120.53.53.53"),
    ALIYUN("阿里云", "https://dns.alidns.com/dns-query", "223.5.5.5", "223.6.6.6", "2400:3200::1", "2400:3200:baba::1"),
    CLOUDFLARE("Cloudflare", "https://cloudflare-dns.com/dns-query", "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001"),
    GOOGLE("Google", "https://dns.google/dns-query", "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844"),
    CUSTOM("", "");

    internal fun resolver(client: OkHttpClient): Dns = DnsOverHttps.Builder()
        .client(client).url(endpoint.toHttpUrl())
        .bootstrapDnsHosts(bootstrap.map(InetAddress::getByName))
        .post(true).includeIPv6(true).resolvePrivateAddresses(true).build()
}

enum class SecureDnsScope { ALL, INCLUDE, EXCLUDE }

/** Stored as canonical ASCII domains, one per line; a rule includes its subdomains. */
internal fun secureDnsDomains(value: String): String? {
    if (value.isBlank()) return ""
    return value.trim().split(Regex("[,，\\s]+")).map { raw ->
        val name = try { IDN.toASCII(raw, IDN.USE_STD3_ASCII_RULES).lowercase(java.util.Locale.ROOT).removeSuffix(".") }
            catch (_: IllegalArgumentException) { return null }
        if (name.isEmpty() || name.length > 253 || name.all { it.isDigit() || it == '.' } ||
            name.split('.').any { it.isEmpty() || !it.matches(Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) }) return null
        name
    }.distinct().joinToString("\n")
}

data class SecureDnsSettings(
    val enabled: Boolean = false,
    val provider: SecureDnsProvider = SecureDnsProvider.DNSPOD,
    val customUrl: String = "",
    val customBootstrap: String = "",
    val scope: SecureDnsScope = SecureDnsScope.ALL,
    val domains: String = "",
) {
    private val scopeDomains = domains.lineSequence().filter(String::isNotEmpty).toSet()
    /** [name] is the normalized target hostname, not the top-level page's hostname. */
    internal fun usesDoh(name: String): Boolean {
        if (!enabled) return false
        if (scope == SecureDnsScope.ALL) return true
        val matches = name in scopeDomains || name.indices.any { name[it] == '.' && name.substring(it + 1) in scopeDomains }
        return if (scope == SecureDnsScope.INCLUDE) matches else !matches
    }

    internal fun resolver(client: OkHttpClient): Dns {
        if (provider != SecureDnsProvider.CUSTOM) return provider.resolver(client)
        val url = secureDnsUrl(customUrl) ?: throw UnknownHostException("Invalid DoH endpoint")
        val addresses = bootstrapAddresses(customBootstrap) ?: throw UnknownHostException("Invalid DoH bootstrap")
        val transport = if (addresses.isNotEmpty()) client else client.newBuilder().dns { host ->
            // Only the resolver's own hostname may use system DNS, never a website hostname.
            if (host == url.host) Dns.SYSTEM.lookup(host) else throw UnknownHostException(host)
        }.build()
        return DnsOverHttps.Builder().client(transport).url(url).post(true)
            .includeIPv6(true).resolvePrivateAddresses(true).apply {
                if (addresses.isNotEmpty()) bootstrapDnsHosts(addresses)
            }.build()
    }
}

internal fun secureDnsUrl(value: String): HttpUrl? = value.trim().toHttpUrlOrNull()?.takeIf {
    value.trim().startsWith("https://", true) && it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
        !value.contains('{') && !value.contains('}')
}

internal fun bootstrapAddresses(value: String): List<InetAddress>? {
    if (value.isBlank()) return emptyList()
    return value.trim().split(Regex("[,，\\s]+")).map { raw ->
        val ip = raw.removeSurrounding("[", "]")
        if (!android.net.InetAddresses.isNumericAddress(ip)) return null
        android.net.InetAddresses.parseNumericAddress(ip)
    }
}

/** A cold encrypted A/AAAA lookup, including connection/TLS time; no saved browsing host is used. */
internal suspend fun measureSecureDns(settings: SecureDnsSettings): Long = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val client = secureDnsClient()
    try {
        val started = System.nanoTime()
        kotlinx.coroutines.runInterruptible { settings.resolver(client).lookup("example.com") }
        (System.nanoTime() - started) / 1_000_000
    } finally {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

/** No system lookup, cookie jar or disk cache in the encrypted resolver's transport. */
internal fun secureDnsClient() = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .dns { throw UnknownHostException("DoH bootstrap address required") }
    .followRedirects(false).followSslRedirects(false)
    .callTimeout(10, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS)
    .build()
