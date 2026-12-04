package com.greenart7c3.citrine.server

import com.greenart7c3.citrine.service.TorManager
import java.net.NetworkInterface
import java.net.URI

internal object RelayHostValidator {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "0:0:0:0:0:0:0:1")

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
