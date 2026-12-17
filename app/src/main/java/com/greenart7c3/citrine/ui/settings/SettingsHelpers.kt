package com.greenart7c3.citrine.ui.settings

import android.net.InetAddresses.isNumericAddress
import android.os.Build
import android.util.Patterns

fun String.toShortenHex(): String {
    if (length <= 16) return this
    return "${take(8)}...${takeLast(8)}"
}

fun isIpValid(ip: String): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    isNumericAddress(ip)
} else {
    @Suppress("DEPRECATION")
    Patterns.IP_ADDRESS.matcher(ip).matches()
}

fun normalizeRelayInput(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty()) return null
    val withScheme = when {
        trimmed.startsWith("wss://") || trimmed.startsWith("ws://") -> trimmed
        "://" in trimmed -> return null
        else -> "wss://$trimmed"
    }
    val afterScheme = withScheme.substringAfter("://")
    if (afterScheme.isEmpty() || afterScheme.startsWith("/")) return null
    return withScheme
}
