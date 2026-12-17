package com.greenart7c3.citrine.utils

import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub

private val HEX_PUBKEY_REGEX = Regex("^[0-9a-fA-F]{64}$")
private const val SURROUNDING_WRAPPERS = "\"'()[]<>"

fun String.toNostrKey(): String? {
    val cleaned = trim { it.isWhitespace() || it in SURROUNDING_WRAPPERS }
    if (cleaned.isEmpty()) return null
    if (HEX_PUBKEY_REGEX.matches(cleaned)) {
        return cleaned.lowercase()
    }

    val normalizedUri = if (cleaned.startsWith("nostr:", ignoreCase = true)) {
        "nostr:${cleaned.substring(6)}"
    } else {
        cleaned
    }
    val pubKeyParsed =
        when (val parsed = Nip19Parser.uriToRoute(normalizedUri)?.entity) {
            is NPub -> parsed.hex.hexToByteArray()
            is NProfile -> parsed.hex.hexToByteArray()
            else -> null
        }
    return pubKeyParsed?.toHexKey()
}
