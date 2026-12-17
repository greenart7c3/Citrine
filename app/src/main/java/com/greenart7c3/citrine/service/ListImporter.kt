package com.greenart7c3.citrine.service

import com.fasterxml.jackson.module.kotlin.readValue
import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.json.JacksonMapper
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.utils.toNostrKey
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.relay.client.accessories.fetchAll
import com.vitorpamplona.quartz.nip01Core.relay.client.single.newSubId
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip02FollowList.ContactListEvent
import com.vitorpamplona.quartz.nip55AndroidSigner.client.NostrSignerExternal
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fetches a user's Nostr lists (NIP-02 follow list, NIP-51 mute list, and NIP-51 parameterized
 * curation lists) plus the profile metadata for everyone in them, so the access-control screen
 * can offer a picker. The public portions are read from the events' `p` tags; the private
 * (encrypted) portions are decrypted through the Amber-backed [NostrSignerExternal].
 */
object ListImporter {
    private lateinit var relayClient: RelayClient

    /** Hands the importer the outbound relay client; called once from the Citrine constructor. */
    fun install(relayClient: RelayClient) {
        this.relayClient = relayClient
    }

    private const val TAG = "ListImporter"
    private const val TIMEOUT_MS = 15_000L
    private const val PROFILE_CHUNK = 150
    private const val KIND_MUTE_LIST = 10000
    private const val KIND_RELAY_LIST = 10002
    private const val KIND_FOLLOW_SET = 30000
    private const val MAX_USER_RELAYS = 10

    private val INDEXER_RELAYS = listOf(
        RelayUrlNormalizer.normalize("wss://purplepag.es/"),
        RelayUrlNormalizer.normalize("wss://user.kindpag.es/"),
        RelayUrlNormalizer.normalize("wss://profiles.nostr1.com/"),
        RelayUrlNormalizer.normalize("wss://directory.yabu.me/"),
    )

    data class UserListEntry(val id: String, val title: String, val pubkeys: List<String>)

    data class ProfileInfo(val name: String?, val picture: String?)

    data class Result(val lists: List<UserListEntry>, val profiles: Map<String, ProfileInfo>)

    suspend fun fetch(signer: NostrSignerExternal): Result {
        val client = relayClient.client
        if (!client.isActive()) client.connect()
        val pubKey = signer.pubKey
        val listRelays = discoverUserListRelays(pubKey)

        val listEvents = fetchAllEvents(
            kinds = listOf(ContactListEvent.KIND, KIND_MUTE_LIST, KIND_FOLLOW_SET),
            pubKey = pubKey,
            relays = listRelays,
        )

        val lists = mutableListOf<UserListEntry>()

        newestOfKind(listEvents, ContactListEvent.KIND)?.let { contactList ->
            lists.addAll(followListEntries(signer, contactList, pubKey))
        }

        newestOfKind(listEvents, KIND_MUTE_LIST)?.let { muteList ->
            lists.addAll(muteListEntries(signer, muteList, pubKey))
        }

        val curations = listEvents.filter { it.kind == KIND_FOLLOW_SET }
        for (ev in deduplicateByDTag(curations)) {
            curationEntry(signer, ev, pubKey)?.let { lists.add(it) }
        }

        val allPubs = lists.flatMap { it.pubkeys }.toSet()
        val profiles = fetchProfiles(allPubs)
        return Result(lists, profiles)
    }

    private suspend fun discoverUserListRelays(pubKey: String): List<NormalizedRelayUrl> {
        val relayListEvents = fetchAllEvents(listOf(KIND_RELAY_LIST), pubKey, INDEXER_RELAYS)
        val newestRelayList = newestOfKind(relayListEvents, KIND_RELAY_LIST)
        val userRelays = newestRelayList?.let(::extractNip65Relays).orEmpty()
        return (userRelays + INDEXER_RELAYS).distinct()
    }

    private suspend fun followListEntries(
        signer: NostrSignerExternal,
        contactList: Event,
        pubKey: String,
    ): List<UserListEntry> {
        val entries = mutableListOf<UserListEntry>()
        val publicPubs = (contactList as? ContactListEvent)
            ?.verifiedFollowKeySet()
            ?.mapNotNull { it.toNostrKey() }
            ?.distinct()
            ?: pubkeysFromTags(contactList)
        if (publicPubs.isNotEmpty()) {
            entries.add(UserListEntry("follow", "Follow list", publicPubs))
        }
        if (isEncryptedListContent(contactList.content)) {
            val priv = decryptPubkeys(signer, contactList.content, pubKey)
            if (priv.isNotEmpty()) {
                entries.add(UserListEntry("follow_private", "Follow list (private)", priv))
            }
        }
        return entries
    }

    private suspend fun muteListEntries(signer: NostrSignerExternal, muteList: Event, pubKey: String): List<UserListEntry> {
        val entries = mutableListOf<UserListEntry>()
        val publicPubs = pubkeysFromTags(muteList)
        if (publicPubs.isNotEmpty()) entries.add(UserListEntry("mute_public", "Mute list (public)", publicPubs))
        if (isEncryptedListContent(muteList.content)) {
            val priv = decryptPubkeys(signer, muteList.content, pubKey)
            if (priv.isNotEmpty()) entries.add(UserListEntry("mute_private", "Mute list (private)", priv))
        }
        return entries
    }

    private suspend fun curationEntry(signer: NostrSignerExternal, ev: Event, pubKey: String): UserListEntry? {
        val dTag = dTagOf(ev) ?: return null
        val publicPubs = pubkeysFromTags(ev)
        val privPubs = if (isEncryptedListContent(ev.content)) decryptPubkeys(signer, ev.content, pubKey) else emptyList()
        val all = (publicPubs + privPubs).distinct()
        if (all.isEmpty()) return null
        val name = ev.tags
            .firstOrNull { it.size > 1 && (it[0] == "title" || it[0] == "name") }
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?: dTag
        return UserListEntry("curation_$dTag", "Curation: $name", all)
    }

    private suspend fun fetchAllEvents(
        kinds: List<Int>,
        pubKey: String,
        relays: List<NormalizedRelayUrl>,
    ): List<Event> {
        val client = relayClient.client
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                client.fetchAll(
                    newSubId(),
                    relays.associateWith { listOf(Filter(kinds = kinds, authors = listOf(pubKey))) },
                    TIMEOUT_MS,
                )
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "fetchAll $kinds failed for $pubKey", e)
            emptyList()
        }
    }

    private fun pubkeysFromTags(ev: Event): List<String> = ev.tags.mapNotNull { tag ->
        tag.takeIf { it.size > 1 && it[0] == "p" }
            ?.get(1)
            ?.toNostrKey()
    }.distinct()

    private suspend fun decryptPubkeys(signer: NostrSignerExternal, content: String, author: String): List<String> {
        val plaintext = try {
            withTimeoutOrNull(TIMEOUT_MS) { signer.decrypt(content, author) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "decrypt failed: ${e.message}")
            return emptyList()
        } ?: return emptyList()
        return parsePubkeysFromPlaintext(plaintext)
    }

    internal fun newestOfKind(events: List<Event>, kind: Int): Event? = events
        .filter { it.kind == kind }
        .maxByOrNull { it.createdAt }

    internal fun isEncryptedListContent(content: String): Boolean {
        val trimmed = content.trim()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return false
        return !trimmed.startsWith("{") && !trimmed.startsWith("[")
    }

    internal fun extractNip65Relays(event: Event): List<NormalizedRelayUrl> {
        val writeOrUnmarked = mutableListOf<NormalizedRelayUrl>()
        val readOnly = mutableListOf<NormalizedRelayUrl>()
        for (tag in event.tags) {
            if (tag.size < 2 || tag[0] != "r") continue
            val url = tag[1].trim().takeIf { it.isNotEmpty() }?.let { RelayUrlNormalizer.normalizeOrNull(it) } ?: continue
            val marker = tag.getOrNull(2)?.trim().orEmpty()
            if (marker.isEmpty() || marker.equals("write", ignoreCase = true)) {
                writeOrUnmarked.add(url)
            } else if (marker.equals("read", ignoreCase = true)) {
                readOnly.add(url)
            }
        }
        return (writeOrUnmarked + readOnly).distinct().take(MAX_USER_RELAYS)
    }

    internal fun deduplicateByDTag(events: List<Event>): List<Event> {
        val newestByTag = linkedMapOf<String, Event>()
        for (ev in events) {
            val dTag = dTagOf(ev) ?: continue
            val existing = newestByTag[dTag]
            if (existing == null || ev.createdAt > existing.createdAt) {
                newestByTag[dTag] = ev
            }
        }
        return newestByTag.values.toList()
    }

    internal fun parsePubkeysFromPlaintext(plaintext: String): List<String> = try {
        val tags: List<List<String>> = JacksonMapper.mapper.readValue(plaintext)
        tags.mapNotNull { tag ->
            tag.takeIf { it.size > 1 && it[0] == "p" }
                ?.get(1)
                ?.toNostrKey()
        }.distinct()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.d(TAG, "parsePubkeysFromPlaintext failed: ${e.message}")
        emptyList()
    }

    private fun dTagOf(ev: Event): String? = ev.tags
        .firstOrNull { it.size > 1 && it[0] == "d" }
        ?.get(1)
        ?.takeIf { it.isNotBlank() }

    private suspend fun fetchProfiles(pubkeys: Set<String>): Map<String, ProfileInfo> {
        if (pubkeys.isEmpty()) return emptyMap()
        val client = relayClient.client
        val results = mutableMapOf<String, Pair<Long, ProfileInfo>>()
        coroutineScope {
            pubkeys.toList().chunked(PROFILE_CHUNK).map { chunk ->
                async(Dispatchers.IO) {
                    val events = runCatching {
                        client.fetchAll(
                            newSubId(),
                            INDEXER_RELAYS.associateWith { listOf(Filter(kinds = listOf(MetadataEvent.KIND), authors = chunk)) },
                            TIMEOUT_MS,
                        )
                    }.onFailure { Log.e(TAG, "fetchProfiles chunk failed", it) }.getOrDefault(emptyList())
                    events.forEach { ev ->
                        val meta = (ev as? MetadataEvent)?.contactMetaData() ?: return@forEach
                        val info = ProfileInfo(meta.bestName(), meta.profilePicture())
                        synchronized(results) {
                            val prev = results[ev.pubKey]
                            if (prev == null || prev.first < ev.createdAt) results[ev.pubKey] = ev.createdAt to info
                        }
                    }
                }
            }.awaitAll()
        }
        return results.mapValues { it.value.second }
    }
}
