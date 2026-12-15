package com.greenart7c3.citrine.relays

import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.okhttp.HttpClientManager
import com.greenart7c3.citrine.okhttp.OkHttpWebSocket
import com.greenart7c3.citrine.server.RelayHostValidator
import com.greenart7c3.citrine.server.Settings
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class AppRelayClient(scope: CoroutineScope) : RelayClient {
    override val factory = OkHttpWebSocket.Builder { url ->
        HttpClientManager.getHttpClient(shouldUseProxyFor(url.url))
    }

    override val client: NostrClient = NostrClient(factory, scope)

    override fun shouldUseProxyFor(url: String): Boolean {
        if (!Settings.useProxy) return false
        if (isPrivateIp(url)) return false
        if (Settings.proxyAllUrls) return true
        return isOnionUrl(url)
    }

    override fun isOnionUrl(url: String): Boolean = extractHost(url)?.endsWith(".onion") == true

    override fun isPrivateIp(url: String): Boolean {
        val host = extractHost(url) ?: return false
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        val canonical = RelayHostValidator.canonicalizeIp(host) ?: return false
        return isPrivateCanonicalIp(canonical)
    }

    private fun extractHost(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val normalized = when {
            trimmed.startsWith("wss://", ignoreCase = true) -> "https://${trimmed.substring(6)}"
            trimmed.startsWith("ws://", ignoreCase = true) -> "http://${trimmed.substring(5)}"
            trimmed.contains("://") -> trimmed
            else -> "http://$trimmed"
        }
        val parsedHost = normalized.toHttpUrlOrNull()?.host ?: runCatching { URI(normalized).host }.getOrNull()
        return parsedHost
            ?.lowercase()
            ?.trim('[', ']')
            ?.substringBefore('%')
            ?.trimEnd('.')
            ?.takeIf { it.isNotBlank() }
    }

    private fun isPrivateCanonicalIp(canonical: String): Boolean {
        val address = runCatching { InetAddress.getByName(canonical) }.getOrNull() ?: return false
        val bytes = address.address
        return if (bytes.size == 4) {
            isPrivateIpv4(bytes)
        } else {
            isPrivateIpv6(address, bytes)
        }
    }

    private fun isPrivateIpv4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val isLocalOrRfc1918 = b0 == 0 || b0 == 10 || b0 == 127
        val isPrivateSubnet = (b0 == 169 && b1 == 254) || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
        val isCarrierGradeNat = b0 == 100 && b1 in 64..127
        return isLocalOrRfc1918 || isPrivateSubnet || isCarrierGradeNat
    }

    private fun isPrivateIpv6(address: InetAddress, bytes: ByteArray): Boolean {
        val isSpecial = address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress
        val isUniqueLocal = bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
        return isSpecial || address.isSiteLocalAddress || isUniqueLocal
    }
}
