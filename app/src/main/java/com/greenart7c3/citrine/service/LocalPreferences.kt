package com.greenart7c3.citrine.service

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.greenart7c3.citrine.server.BackupInterval
import com.greenart7c3.citrine.server.DEFAULT_AUTO_BACKUP_KEEP_COUNT
import com.greenart7c3.citrine.server.DEFAULT_MAX_EVENT_SIZE
import com.greenart7c3.citrine.server.OlderThan
import com.greenart7c3.citrine.server.RelayHostValidator
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.server.canonicalWebClientKey
import java.util.concurrent.ConcurrentHashMap

object PrefKeys {
    const val ALLOWED_KINDS = "allowed_kinds"

    /**
     * Written even when empty, so a user who clears the defaults keeps an empty set on reload
     * instead of having [Settings.DEFAULT_REJECTED_KINDS] restored.
     */
    const val REJECTED_KINDS = "rejected_kinds"
    const val ALLOWED_PUB_KEYS = "allowed_pub_keys"
    const val ALLOWED_TAGGED_PUB_KEYS = "allowed_tagged_pub_keys"
    const val DELETE_EVENTS_OLDER_THAN = "delete_events_older_than"
    const val USE_SSL = "use_ssl"
    const val HOST = "host"
    const val PORT = "port"
    const val NEVER_DELETE_FROM = "never_delete_from"
    const val PRESERVED_KINDS_FROM_DELETION = "preserved_kinds_from_deletion"
    const val RELAY_NAME = "relay_name"
    const val RELAY_OWNER_PUBKEY = "relay_owner_pubkey"
    const val RELAY_CONTACT = "relay_contact"
    const val RELAY_DESCRIPTION = "relay_description"
    const val RELAY_ICON = "relay_icon"
    const val MAX_EVENT_SIZE = "max_event_size"
    const val AUTO_BACKUP = "auto_backup"
    const val AUTO_BACKUP_FOLDER = "auto_backup_folder"
    const val AUTO_BACKUP_INTERVAL = "auto_backup_interval"
    const val AUTO_BACKUP_DELETE_OLD_FILES = "auto_backup_delete_old_files"
    const val AUTO_BACKUP_KEEP_COUNT = "auto_backup_keep_count"
    const val SEND_MUTE_RESPONSE = "send_mute_response"
    const val LISTEN_TO_POKEY_BROADCASTS = "listen_to_pokey_broadcasts"
    const val START_ON_BOOT = "start_on_boot"
    const val LAST_BACKUP = "last_backup"
    const val USE_PROXY = "use_proxy"

    /**
     * Unset on installs from before this key existed, which routed every URL through Tor when the
     * proxy was enabled; it then defaults to [USE_PROXY] to keep that behavior until the user
     * chooses otherwise.
     */
    const val PROXY_ALL_URLS = "proxy_all_urls"
    const val USE_TOR = "use_tor"
    const val ONION_HOSTNAME = "onion_hostname"

    const val WEB_CLIENTS = "web_clients"
    const val NSITES = "nsites"
    const val LAST_NSITE_CHECK = "last_nsite_check"
    const val NSITE_RELAYS = "nsite_relays"

    const val BANNED_PUBKEYS = "banned_pubkeys"
    const val BANNED_EVENT_IDS = "banned_event_ids"
    const val BLOCKED_IPS = "blocked_ips"

    const val RELAY_AGGREGATOR_ENABLED = "relay_aggregator_enabled"
    const val AGGREGATOR_PUBKEY = "aggregator_pubkey"
    const val RELAY_AGGREGATOR_KINDS = "relay_aggregator_kinds"
    const val RELAY_AGGREGATOR_REFRESH_MINUTES = "relay_aggregator_refresh_minutes"
    const val RELAY_AGGREGATOR_INCLUDE_TAGGED = "relay_aggregator_include_tagged"
    const val RELAY_AGGREGATOR_LAST_SYNC = "relay_aggregator_last_sync"
    const val RELAY_AGGREGATOR_EXTRA_RELAYS = "relay_aggregator_extra_relays"
    const val RELAY_AGGREGATOR_SOURCE_RELAYS = "relay_aggregator_source_relays"
    const val RELAY_AGGREGATOR_INDEXER_RELAYS = "relay_aggregator_indexer_relays"
    const val RELAY_AGGREGATOR_WIFI_ONLY = "relay_aggregator_wifi_only"
    const val RELAY_AGGREGATOR_PAUSE_ON_LIMITED_NETWORK = "relay_aggregator_pause_on_limited_network"

    /** One-shot flag: contact lists of authors the owner does not follow have been deleted. */
    const val STRANGER_CONTACT_LISTS_PRUNED = "stranger_contact_lists_pruned"

    /** One-shot flag: duplicate TagEntity rows from Citrine 3.0.0–3.2.1 have been cleaned. */
    const val DUPLICATE_TAGS_CLEANED = "duplicate_tags_cleaned"
    const val AGGREGATOR_SIGNER_PUBKEY = "aggregator_signer_pubkey"
    const val AGGREGATOR_SIGNER_PACKAGE_NAME = "aggregator_signer_package_name"
    const val SHOW_EVENT_GRAPH = "show_event_graph"

    /**
     * Amber (NIP-55) signer package holding the relay owner's key; set together with
     * [RELAY_OWNER_PUBKEY] by the Amber login in relay info settings.
     */
    const val RELAY_SIGNER_PACKAGE_NAME = "relay_signer_package_name"

    /**
     * Hex private key of the relay's generated fallback identity, used to sign NIP-29
     * group metadata when no owner is configured. Read/written only by [RelayIdentity].
     */
    const val RELAY_PRIVATE_KEY = "relay_private_key"
}

object LocalPreferences {
    private val settingsIoLock = Any()

    private fun encryptedPreferences(
        context: Context,
    ): SharedPreferences = EncryptedStorage.preferences(context)

    fun shouldShowAutoBackupDialog(context: Context): Boolean = !encryptedPreferences(context).contains(PrefKeys.AUTO_BACKUP)

    fun saveSettingsToEncryptedStorage(settings: Settings, context: Context) {
        synchronized(settingsIoLock) {
            encryptedPreferences(context).edit {
                apply {
                    putRelaySettings(settings)
                    putBackupSettings(settings)
                    putServiceSettings(settings)
                    putModerationLists(settings)
                    putAggregatorSettings(settings)
                }
            }
        }
    }

    private fun SharedPreferences.Editor.putRelaySettings(settings: Settings) {
        if (settings.allowedKinds.isEmpty()) {
            remove(PrefKeys.ALLOWED_KINDS)
        } else {
            putString(PrefKeys.ALLOWED_KINDS, settings.allowedKinds.joinToString(","))
        }
        putString(PrefKeys.REJECTED_KINDS, settings.rejectedKinds.joinToString(","))
        putStringSet(PrefKeys.ALLOWED_PUB_KEYS, settings.allowedPubKeys)
        putStringSet(PrefKeys.ALLOWED_TAGGED_PUB_KEYS, settings.allowedTaggedPubKeys)
        putString(PrefKeys.DELETE_EVENTS_OLDER_THAN, settings.deleteEventsOlderThan.toString())
        putBoolean(PrefKeys.USE_SSL, settings.useSSL)
        putString(PrefKeys.HOST, settings.host)
        putInt(PrefKeys.PORT, settings.port)
        putStringSet(PrefKeys.NEVER_DELETE_FROM, settings.neverDeleteFrom)
        putString(
            PrefKeys.PRESERVED_KINDS_FROM_DELETION,
            settings.preservedKindsFromDeletion.joinToString(","),
        )
        putString(PrefKeys.RELAY_NAME, settings.name)
        putString(PrefKeys.RELAY_OWNER_PUBKEY, settings.ownerPubkey)
        putString(PrefKeys.RELAY_CONTACT, settings.contact)
        putString(PrefKeys.RELAY_DESCRIPTION, settings.description)
        putString(PrefKeys.RELAY_ICON, settings.relayIcon)
        putInt(PrefKeys.MAX_EVENT_SIZE, settings.maxEventSize)
        putString(PrefKeys.RELAY_SIGNER_PACKAGE_NAME, settings.relaySignerPackageName)
    }

    internal fun SharedPreferences.Editor.putBackupSettings(settings: Settings) {
        putBoolean(PrefKeys.AUTO_BACKUP, settings.autoBackup)
        putString(PrefKeys.AUTO_BACKUP_FOLDER, settings.autoBackupFolder)
        putLong(PrefKeys.LAST_BACKUP, settings.lastBackup)
        putString(PrefKeys.AUTO_BACKUP_INTERVAL, settings.autoBackupInterval.name)
        putBoolean(PrefKeys.AUTO_BACKUP_DELETE_OLD_FILES, settings.autoBackupDeleteOldFiles)
        putInt(PrefKeys.AUTO_BACKUP_KEEP_COUNT, settings.autoBackupKeepCount)
    }

    private fun SharedPreferences.Editor.putServiceSettings(settings: Settings) {
        putBoolean(PrefKeys.SEND_MUTE_RESPONSE, settings.sendMuteResponse)
        putBoolean(PrefKeys.LISTEN_TO_POKEY_BROADCASTS, settings.listenToPokeyBroadcasts)
        putBoolean(PrefKeys.START_ON_BOOT, settings.startOnBoot)
        putBoolean(PrefKeys.USE_PROXY, settings.useProxy)
        putBoolean(PrefKeys.PROXY_ALL_URLS, settings.proxyAllUrls)
        putBoolean(PrefKeys.USE_TOR, settings.useTor)
        putString(PrefKeys.ONION_HOSTNAME, settings.onionHostname)
        if (settings.webClients.isNotEmpty()) {
            putString(PrefKeys.WEB_CLIENTS, settings.webClientsToJson())
        } else {
            remove(PrefKeys.WEB_CLIENTS)
        }
        if (settings.nsites.isNotEmpty()) {
            putString(PrefKeys.NSITES, Settings.nsitesToJson())
        } else {
            remove(PrefKeys.NSITES)
        }
        putLong(PrefKeys.LAST_NSITE_CHECK, settings.lastNsiteCheck)
        putStringSet(PrefKeys.NSITE_RELAYS, settings.nsiteRelays)
    }

    private fun SharedPreferences.Editor.putModerationLists(settings: Settings) {
        if (settings.bannedPubKeys.isNotEmpty()) {
            putString(PrefKeys.BANNED_PUBKEYS, Settings.bannedPubKeysToJson())
        } else {
            remove(PrefKeys.BANNED_PUBKEYS)
        }
        if (settings.bannedEventIds.isNotEmpty()) {
            putString(PrefKeys.BANNED_EVENT_IDS, Settings.bannedEventIdsToJson())
        } else {
            remove(PrefKeys.BANNED_EVENT_IDS)
        }
        if (settings.blockedIps.isNotEmpty()) {
            putString(PrefKeys.BLOCKED_IPS, Settings.blockedIpsToJson())
        } else {
            remove(PrefKeys.BLOCKED_IPS)
        }
    }

    private fun SharedPreferences.Editor.putAggregatorSettings(settings: Settings) {
        putBoolean(PrefKeys.RELAY_AGGREGATOR_ENABLED, settings.relayAggregatorEnabled)
        putString(PrefKeys.AGGREGATOR_PUBKEY, settings.aggregatorPubkey)
        if (settings.relayAggregatorKinds.isEmpty()) {
            remove(PrefKeys.RELAY_AGGREGATOR_KINDS)
        } else {
            putString(PrefKeys.RELAY_AGGREGATOR_KINDS, settings.relayAggregatorKinds.joinToString(","))
        }
        putInt(PrefKeys.RELAY_AGGREGATOR_REFRESH_MINUTES, settings.relayAggregatorRefreshMinutes)
        putBoolean(PrefKeys.RELAY_AGGREGATOR_INCLUDE_TAGGED, settings.relayAggregatorIncludeTagged)
        putLong(PrefKeys.RELAY_AGGREGATOR_LAST_SYNC, settings.relayAggregatorLastSync)
        putStringSet(PrefKeys.RELAY_AGGREGATOR_EXTRA_RELAYS, settings.relayAggregatorExtraRelays)
        putStringSet(PrefKeys.RELAY_AGGREGATOR_SOURCE_RELAYS, settings.relayAggregatorSourceRelays)
        putStringSet(PrefKeys.RELAY_AGGREGATOR_INDEXER_RELAYS, settings.relayAggregatorIndexerRelays)
        putBoolean(PrefKeys.RELAY_AGGREGATOR_WIFI_ONLY, settings.relayAggregatorWifiOnly)
        putBoolean(PrefKeys.RELAY_AGGREGATOR_PAUSE_ON_LIMITED_NETWORK, settings.relayAggregatorPauseOnLimitedNetwork)
        putBoolean(PrefKeys.STRANGER_CONTACT_LISTS_PRUNED, settings.strangerContactListsPruned)
        putBoolean(PrefKeys.DUPLICATE_TAGS_CLEANED, settings.duplicateTagsCleaned)
        putString(PrefKeys.AGGREGATOR_SIGNER_PUBKEY, settings.aggregatorSignerPubkey)
        putString(PrefKeys.AGGREGATOR_SIGNER_PACKAGE_NAME, settings.aggregatorSignerPackageName)
        putBoolean(PrefKeys.SHOW_EVENT_GRAPH, settings.showEventGraph)
    }

    fun loadSettingsFromEncryptedStorage(context: Context) {
        synchronized(settingsIoLock) {
            val prefs = encryptedPreferences(context)
            readRelaySettings(prefs)
            readRelayInfo(prefs)
            readBackupSettings(prefs)
            readServiceSettings(prefs)
            readModerationLists(prefs)
            readAggregatorSettings(prefs)
        }
    }

    private fun SharedPreferences.intSet(key: String): Set<Int>? = getString(key, null)
        ?.split(",")
        ?.mapNotNull { it.toIntOrNull() }
        ?.toSet()

    private fun readRelaySettings(prefs: SharedPreferences) {
        Settings.allowedKinds = prefs.intSet(PrefKeys.ALLOWED_KINDS) ?: emptySet()
        Settings.rejectedKinds = prefs.intSet(PrefKeys.REJECTED_KINDS)
            ?: Settings.DEFAULT_REJECTED_KINDS
        Settings.allowedPubKeys = prefs.getStringSet(PrefKeys.ALLOWED_PUB_KEYS, emptySet()) ?: emptySet()
        Settings.allowedTaggedPubKeys = prefs.getStringSet(PrefKeys.ALLOWED_TAGGED_PUB_KEYS, emptySet()) ?: emptySet()
        Settings.deleteEventsOlderThan = OlderThan.valueOf(prefs.getString(PrefKeys.DELETE_EVENTS_OLDER_THAN, OlderThan.NEVER.toString()) ?: OlderThan.NEVER.toString())
        Settings.useSSL = prefs.getBoolean(PrefKeys.USE_SSL, false)
        Settings.host = prefs.getString(PrefKeys.HOST, "127.0.0.1") ?: "127.0.0.1"
        Settings.port = prefs.getInt(PrefKeys.PORT, 4869)
        Settings.neverDeleteFrom = prefs.getStringSet(PrefKeys.NEVER_DELETE_FROM, emptySet()) ?: emptySet()
        Settings.preservedKindsFromDeletion = prefs.intSet(PrefKeys.PRESERVED_KINDS_FROM_DELETION)
            ?: setOf(0, 3, 10000, 10002)
    }

    private fun readRelayInfo(prefs: SharedPreferences) {
        Settings.name = prefs.getString(PrefKeys.RELAY_NAME, "Citrine") ?: "Citrine"
        Settings.ownerPubkey = prefs.getString(PrefKeys.RELAY_OWNER_PUBKEY, "") ?: ""
        Settings.contact = prefs.getString(PrefKeys.RELAY_CONTACT, "") ?: ""
        Settings.description = prefs.getString(PrefKeys.RELAY_DESCRIPTION, "A Nostr relay in your phone") ?: "A Nostr relay in your phone"
        Settings.relayIcon = prefs.getString(PrefKeys.RELAY_ICON, "https://github.com/greenart7c3/Citrine/blob/main/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png?raw=true") ?: "https://github.com/greenart7c3/Citrine/blob/main/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png?raw=true"
        Settings.maxEventSize = prefs.getInt(PrefKeys.MAX_EVENT_SIZE, DEFAULT_MAX_EVENT_SIZE)
        Settings.relaySignerPackageName = prefs.getString(PrefKeys.RELAY_SIGNER_PACKAGE_NAME, "") ?: ""
    }

    internal fun readBackupSettings(prefs: SharedPreferences) {
        Settings.autoBackup = prefs.getBoolean(PrefKeys.AUTO_BACKUP, false)
        Settings.autoBackupFolder = prefs.getString(PrefKeys.AUTO_BACKUP_FOLDER, "") ?: ""
        Settings.lastBackup = prefs.getLong(PrefKeys.LAST_BACKUP, 0L)
        val rawInterval = prefs.getString(PrefKeys.AUTO_BACKUP_INTERVAL, null)
        Settings.autoBackupInterval = BackupInterval.entries.firstOrNull { it.name == rawInterval }
            ?: BackupInterval.WEEKLY
        Settings.autoBackupDeleteOldFiles = prefs.getBoolean(PrefKeys.AUTO_BACKUP_DELETE_OLD_FILES, true)
        Settings.autoBackupKeepCount = prefs.getInt(
            PrefKeys.AUTO_BACKUP_KEEP_COUNT,
            DEFAULT_AUTO_BACKUP_KEEP_COUNT,
        ).coerceAtLeast(1)
    }

    private fun readServiceSettings(prefs: SharedPreferences) {
        Settings.sendMuteResponse = prefs.getBoolean(PrefKeys.SEND_MUTE_RESPONSE, false)
        Settings.listenToPokeyBroadcasts = prefs.getBoolean(PrefKeys.LISTEN_TO_POKEY_BROADCASTS, false)
        Settings.startOnBoot = prefs.getBoolean(PrefKeys.START_ON_BOOT, true)
        Settings.useProxy = prefs.getBoolean(PrefKeys.USE_PROXY, false)
        Settings.proxyAllUrls = prefs.getBoolean(PrefKeys.PROXY_ALL_URLS, Settings.useProxy)
        Settings.useTor = prefs.getBoolean(PrefKeys.USE_TOR, false)
        Settings.onionHostname = prefs.getString(PrefKeys.ONION_HOSTNAME, "") ?: ""
        val loadedWebClients = prefs.getString(PrefKeys.WEB_CLIENTS, null)
            ?.let { runCatching { Settings.webClientFromJson(it) }.getOrNull() }
            ?: ConcurrentHashMap()
        Settings.webClients = ConcurrentHashMap<String, String>().apply {
            loadedWebClients.forEach { (rawKey, uri) ->
                put(canonicalWebClientKey(rawKey) ?: rawKey, uri)
            }
        }
        prefs.getString(PrefKeys.NSITES, null)?.let {
            Settings.nsites = Settings.nsitesFromJson(it)
        }
        Settings.lastNsiteCheck = prefs.getLong(PrefKeys.LAST_NSITE_CHECK, 0L)
        Settings.nsiteRelays = prefs.getStringSet(PrefKeys.NSITE_RELAYS, null) ?: Settings.DEFAULT_NSITE_RELAYS
    }

    private fun readModerationLists(prefs: SharedPreferences) {
        Settings.bannedPubKeys = prefs.getString(PrefKeys.BANNED_PUBKEYS, null)
            ?.let { runCatching { Settings.bannedPubKeysFromJson(it) }.getOrNull() }
            ?: java.util.concurrent.ConcurrentHashMap()
        Settings.bannedEventIds = prefs.getString(PrefKeys.BANNED_EVENT_IDS, null)
            ?.let { runCatching { Settings.bannedEventIdsFromJson(it) }.getOrNull() }
            ?: java.util.concurrent.ConcurrentHashMap()
        val loadedBlockedIps = prefs.getString(PrefKeys.BLOCKED_IPS, null)
            ?.let { runCatching { Settings.blockedIpsFromJson(it) }.getOrNull() }
            ?: java.util.concurrent.ConcurrentHashMap()
        Settings.blockedIps = java.util.concurrent.ConcurrentHashMap<String, String>().apply {
            loadedBlockedIps.forEach { (ip, reason) ->
                put(RelayHostValidator.canonicalizeIp(ip) ?: ip, reason)
            }
        }
    }

    private fun readAggregatorSettings(prefs: SharedPreferences) {
        Settings.relayAggregatorEnabled = prefs.getBoolean(PrefKeys.RELAY_AGGREGATOR_ENABLED, false)
        Settings.aggregatorPubkey = prefs.getString(PrefKeys.AGGREGATOR_PUBKEY, "") ?: ""
        Settings.relayAggregatorKinds = prefs.intSet(PrefKeys.RELAY_AGGREGATOR_KINDS)
            ?: setOf(0, 1, 3, 5, 6, 7, 1111, 10002, 30023)
        Settings.relayAggregatorRefreshMinutes = prefs.getInt(PrefKeys.RELAY_AGGREGATOR_REFRESH_MINUTES, 60)
        Settings.relayAggregatorIncludeTagged = prefs.getBoolean(PrefKeys.RELAY_AGGREGATOR_INCLUDE_TAGGED, true)
        Settings.relayAggregatorLastSync = prefs.getLong(PrefKeys.RELAY_AGGREGATOR_LAST_SYNC, 0L)
        Settings.relayAggregatorExtraRelays = prefs.getStringSet(PrefKeys.RELAY_AGGREGATOR_EXTRA_RELAYS, emptySet()) ?: emptySet()
        Settings.relayAggregatorSourceRelays = prefs.getStringSet(PrefKeys.RELAY_AGGREGATOR_SOURCE_RELAYS, null)
            ?: Settings.DEFAULT_AGGREGATOR_SOURCE_RELAYS
        Settings.relayAggregatorIndexerRelays = prefs.getStringSet(PrefKeys.RELAY_AGGREGATOR_INDEXER_RELAYS, null)
            ?: Settings.DEFAULT_NIP65_INDEXER_RELAYS
        Settings.relayAggregatorWifiOnly = prefs.getBoolean(PrefKeys.RELAY_AGGREGATOR_WIFI_ONLY, true)
        Settings.relayAggregatorPauseOnLimitedNetwork = prefs.getBoolean(PrefKeys.RELAY_AGGREGATOR_PAUSE_ON_LIMITED_NETWORK, true)
        Settings.strangerContactListsPruned = prefs.getBoolean(PrefKeys.STRANGER_CONTACT_LISTS_PRUNED, false)
        Settings.duplicateTagsCleaned = prefs.getBoolean(PrefKeys.DUPLICATE_TAGS_CLEANED, false)
        Settings.aggregatorSignerPubkey = prefs.getString(PrefKeys.AGGREGATOR_SIGNER_PUBKEY, "") ?: ""
        Settings.aggregatorSignerPackageName = prefs.getString(PrefKeys.AGGREGATOR_SIGNER_PACKAGE_NAME, "") ?: ""
        Settings.showEventGraph = prefs.getBoolean(PrefKeys.SHOW_EVENT_GRAPH, true)
    }
}
