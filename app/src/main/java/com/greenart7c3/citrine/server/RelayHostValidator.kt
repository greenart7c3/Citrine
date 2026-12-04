package com.greenart7c3.citrine.server

import com.greenart7c3.citrine.service.TorManager
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI

internal object RelayHostValidator {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "0:0:0:0:0:0:0:1")

    fun canonicalizeIp(raw: String): String? {
        val stripped = raw.trim().trim('[', ']').substringBefore('%')
        if (stripped.isBlank()) return null
        return if (stripped.contains(':')) {
            canonicalizeIpv6(stripped)
        } else {
            canonicalizeIpv4(stripped)
        }
    }

    fun isBlockedIp(remoteAddress: String, blockedIps: Map<String, String> = Settings.blockedIps): Boolean {
        if (blockedIps.isEmpty()) return false
        val canonical = canonicalizeIp(remoteAddress)
        if (canonical != null && blockedIps.containsKey(canonical)) return true
        if (blockedIps.containsKey(remoteAddress)) return true
        return canonical != null && blockedIps.keys.any { canonicalizeIp(it) == canonical }
    }

    private fun canonicalizeIpv4(raw: String): String? {
        val parts = raw.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            val value = part.takeIf { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }
                ?.toIntOrNull()
                ?.takeIf { it in 0..255 }
                ?: return null
            bytes[i] = value.toByte()
        }
        return InetAddress.getByAddress(bytes).hostAddress
    }

    private const val IPV6_LITERAL_CHARS = "0123456789abcdefABCDEF:."

    private fun canonicalizeIpv6(raw: String): String? {
        if (!raw.all { it in IPV6_LITERAL_CHARS }) return null
        return runCatching {
            InetAddress.getByName(raw).hostAddress?.substringBefore('%')?.lowercase()
        }.getOrNull()
    }

    fun matchesLocalRelay(relayUrl: String, onionHostname: String? = activeOnionHostname()): Boolean {
        val uri = runCatching { URI(relayUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()?.trim('[', ']')?.takeIf { it.isNotBlank() } ?: return false
        return matchesAuthority(host, uri.port, onionHostname)
    }

    fun isAllowedWebSocketOrigin(origin: String?, onionHostname: String? = activeOnionHostname()): Boolean {
        if (origin.isNullOrBlank()) return true
        val uri = runCatching { URI(origin) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase()?.trim('[', ']')?.takeIf { it.isNotBlank() } ?: return false
        if (matchesAuthority(host, uri.port, onionHostname)) return true
        if (host.endsWith(".localhost")) {
            val clientName = host.removeSuffix(".localhost")
            val validPort = uri.port == -1 || uri.port == Settings.port
            val isInstalledWebClient = Settings.webClients.keys.any {
                it.trimStart('/').equals(clientName, ignoreCase = true)
            }
            return validPort && isInstalledWebClient
        }
        return false
    }

    fun matchesAuthority(host: String, port: Int, onionHostname: String? = activeOnionHostname()): Boolean {
        val normalizedHost = host.lowercase().trim('[', ']')
        val activeOnion = onionHostname?.lowercase()?.takeIf { it.isNotBlank() }
        if (activeOnion != null && normalizedHost == activeOnion) {
            return port == -1 || port == TorManager.ONION_VIRTUAL_PORT || port == Settings.port
        }

        if (normalizedHost !in buildAllowedHosts()) return false
        return port == -1 || port == Settings.port
    }

    private fun activeOnionHostname(): String? = (TorManager.state.value as? TorManager.State.Running)
        ?.hostname
        ?.takeIf { it.isNotBlank() }
        ?: Settings.onionHostname.takeIf { Settings.useTor && it.isNotBlank() }

    private fun buildAllowedHosts(): Set<String> {
        val hosts = mutableSetOf<String>()
        val configured = Settings.host.lowercase().trim('[', ']')
        when {
            configured in LOOPBACK_HOSTS -> hosts.addAll(LOOPBACK_HOSTS)
            configured == "0.0.0.0" || configured == "::" || configured == "0:0:0:0:0:0:0:0" -> {
                hosts.addAll(LOOPBACK_HOSTS)
                hosts.addAll(localInterfaceAddresses())
            }
            configured.isNotBlank() -> hosts.add(configured)
        }
        return hosts
    }

    private fun localInterfaceAddresses(): Set<String> = runCatching {
        buildSet {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@buildSet
            while (interfaces.hasMoreElements()) {
                val addresses = interfaces.nextElement().inetAddresses
                while (addresses.hasMoreElements()) {
                    val raw = addresses.nextElement().hostAddress ?: continue
                    add(raw.substringBefore('%').lowercase())
                }
            }
        }
    }.getOrDefault(emptySet())
}
