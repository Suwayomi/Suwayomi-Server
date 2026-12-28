package suwayomi.tachidesk.server.util

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import okhttp3.HttpUrl
import suwayomi.tachidesk.server.ServerConfig
import suwayomi.tachidesk.server.serverConfig
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

private data class SocksProxyConfig(
    val version: Int,
    val host: String,
    val port: Int,
)

private fun currentServerConfig(): ServerConfig? = runCatching { serverConfig }.getOrNull()

private fun resolveSocksProxyConfig(): SocksProxyConfig? {
    val config = currentServerConfig() ?: return null
    if (!config.socksProxyEnabled.value) return null

    val version = config.socksProxyVersion.value
    if (version != 4 && version != 5) {
        error("Unsupported SOCKS proxy version: $version")
    }

    val host = config.socksProxyHost.value
    val port = config.socksProxyPort.value

    val portNumber =
        port
            .trim()
            .toIntOrNull()
            ?.takeIf { it in 1..65535 }
            ?: error("SOCKS proxy port is invalid")
    val canonicalHost =
        try {
            HttpUrl
                .Builder()
                .scheme("http")
                .host(host.trim())
                .build()
                .host
        } catch (_: Exception) {
            error("SOCKS proxy host is invalid")
        }

    return SocksProxyConfig(version = version, host = canonicalHost, port = portNumber)
}

private fun isLoopbackHost(host: String?): Boolean {
    val normalized =
        host
            ?.trim()
            ?.removePrefix("[")
            ?.removeSuffix("]")
            ?.lowercase()
            ?: return false

    return normalized == "localhost" ||
        normalized.endsWith(".localhost") ||
        normalized.startsWith("127.") ||
        normalized == "::1" ||
        normalized == "0:0:0:0:0:0:0:1" ||
        normalized == "0.0.0.0" ||
        normalized == "::" ||
        normalized == "::0"
}

internal object SocksProxySelector : ProxySelector() {
    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) {
            throw IllegalArgumentException("URI can't be null")
        }

        if (currentServerConfig()?.socksProxyEnabled?.value != true) {
            return ProxySelector.getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)
        }

        if (isLoopbackHost(uri.host)) {
            return listOf(Proxy.NO_PROXY)
        }

        val config = resolveSocksProxyConfig() ?: return listOf(Proxy.NO_PROXY)
        return listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(config.host, config.port)))
    }

    override fun connectFailed(
        uri: URI?,
        sa: SocketAddress?,
        ioe: IOException?,
    ) {
        if (currentServerConfig()?.socksProxyEnabled?.value != true) {
            ProxySelector.getDefault()?.connectFailed(uri, sa, ioe)
        }
    }
}

internal fun buildSocksProxyUrl(): String? {
    val config = resolveSocksProxyConfig() ?: return null
    val scheme = if (config.version == 4) "socks4" else "socks5"
    val formattedHost = if (':' in config.host) "[${config.host}]" else config.host

    return "$scheme://$formattedHost:${config.port}"
}
