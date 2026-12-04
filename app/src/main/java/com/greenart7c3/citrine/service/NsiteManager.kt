package com.greenart7c3.citrine.service

import android.content.Context
import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.json.JacksonMapper
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.NsiteInfo
import com.greenart7c3.citrine.server.Settings
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.client.listeners.RelayConnectionListener
import com.vitorpamplona.quartz.nip01Core.relay.client.single.IRelayClient
import com.vitorpamplona.quartz.nip01Core.relay.client.single.newSubId
import com.vitorpamplona.quartz.nip01Core.relay.commands.toClient.EoseMessage
import com.vitorpamplona.quartz.nip01Core.relay.commands.toClient.EventMessage
import com.vitorpamplona.quartz.nip01Core.relay.commands.toClient.Message
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Discovers, downloads, and updates nsites (NIP-5A static websites).
 *
 * Manifests are kind 15128 (root site) or 35128 (named site, requires a `d` tag). Each
 * manifest has `["path", "/url/path", "<sha256>"]` tags mapping URLs to blob hashes and an
 * `["x", "<sha256>", "aggregate"]` tag used to detect content changes. Blobs are downloaded
 * from Blossom servers (manifest `server` hints, else the author's kind-10063 list) and
 * verified against their path hash before being written to filesDir/nsites/<folderName>.
 */
object NsiteManager {
    private lateinit var context: Context
    private lateinit var relayClient: RelayClient
    private lateinit var appScope: CoroutineScope

    /** Hands the nsite store the application context, outbound relay client, and app scope; called once from the Citrine constructor. */
    fun install(context: Context, relayClient: RelayClient, scope: CoroutineScope) {
        this.context = context
        this.relayClient = relayClient
        this.appScope = scope
    }
    private const val TAG = "NsiteManager"

    const val KIND_ROOT_SITE = 15128
    const val KIND_NAMED_SITE = 35128
    private const val KIND_SERVER_LIST = 10063
    private val NSITE_KINDS = listOf(KIND_ROOT_SITE, KIND_NAMED_SITE)

    private const val BATCH_FETCH_TIMEOUT_MS = 15_000L
    private const val DISCOVERY_TIMEOUT_MS = 20_000L
    private const val DISCOVERY_LIMIT = 500

    private val DEFAULT_BLOSSOM_SERVERS = listOf("https://blossom.primal.net")

    // Common raster icon filenames, in priority order. Coil can't decode .ico/.svg, so those
    // are intentionally excluded — a site with only those simply shows the placeholder.
    @Suppress("NoComments")
    private val ICON_NAMES = listOf(
        "favicon.png",
        "icon.png",
        "apple-touch-icon.png",
        "logo.png",
        "icon-192.png",
        "icon-512.png",
        "favicon-32x32.png",
    )

    private val installing = AtomicBoolean(false)
    private val discoveredManifests = ConcurrentHashMap<String, Event>()

    data class InstallProgress(
        val address: String,
        val downloaded: Int,
        val total: Int,
    )

    sealed interface InstallEvent {
        data class Succeeded(val displayName: String) : InstallEvent
        data class Failed(val displayName: String, val reason: String) : InstallEvent
    }

    sealed interface DiscoveryState {
        data object Idle : DiscoveryState
        data object Loading : DiscoveryState
        data class Loaded(val nsites: List<DiscoveredNsite>) : DiscoveryState
        data class Error(val message: String) : DiscoveryState
    }

    data class DiscoveredNsite(
        val address: String,
        val pubkey: String,
        val kind: Int,
        val dTag: String,
        val displayName: String,
        val description: String,
        val authorName: String,
        val authorPicture: String = "",
        val aggregateHash: String,
        val serverHints: List<String>,
        val iconUrl: String?,
        val lastUpdated: Long,
        val alreadyInstalled: Boolean,
    )

    data class NsiteUpdate(
        val nsite: NsiteInfo,
        val newManifest: Event,
        val newAggregateHash: String,
    )

    private val _discoveryState = MutableStateFlow<DiscoveryState>(DiscoveryState.Idle)
    val discoveryState: StateFlow<DiscoveryState> = _discoveryState.asStateFlow()

    private val _installProgress = MutableStateFlow<InstallProgress?>(null)
    val installProgress: StateFlow<InstallProgress?> = _installProgress.asStateFlow()

    private val _installEvents = MutableSharedFlow<InstallEvent>(extraBufferCapacity = 4)
    val installEvents: SharedFlow<InstallEvent> = _installEvents.asSharedFlow()

    private fun normalizeRemote(raw: String): NormalizedRelayUrl? {
        val n = RelayUrlNormalizer.normalizeOrNull(raw) ?: return null
        if (relayClient.isPrivateIp(n.url)) return null
        if (!Settings.useProxy && relayClient.isOnionUrl(n.url)) return null
        return NormalizedRelayUrl(url = n.url)
    }

    private fun nsiteOnlyRelaysOrDefaults(): List<NormalizedRelayUrl> {
        val raw = Settings.nsiteRelays.ifEmpty { Settings.DEFAULT_NSITE_RELAYS }
        return raw.mapNotNull { normalizeRemote(it) }.ifEmpty { Settings.DEFAULT_NSITE_RELAYS.mapNotNull { normalizeRemote(it) } }
    }

    private fun dTagOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""

    private fun addressOf(ev: Event): String = if (ev.kind == KIND_ROOT_SITE) {
        "$KIND_ROOT_SITE:${ev.pubKey}"
    } else {
        "$KIND_NAMED_SITE:${ev.pubKey}:${dTagOf(ev)}"
    }

    private fun aggregateHashOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 3 && it[0] == "x" && it[2] == "aggregate" }?.get(1) ?: ""

    private fun titleOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 2 && it[0] == "title" }?.get(1)?.takeIf { it.isNotBlank() } ?: ""

    private fun descriptionOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 2 && it[0] == "description" }?.get(1)?.takeIf { it.isNotBlank() }
        ?: ev.tags.firstOrNull { it.size >= 2 && it[0] == "summary" }?.get(1)?.takeIf { it.isNotBlank() } ?: ""

    private fun urlPathToSha256TagsOf(ev: Event): List<Pair<String, String>> = ev.tags.filter { it.size >= 3 && it[0] == "path" }.map { it[1] to it[2] }

    private fun serverHintsOf(ev: Event): List<String> = ev.tags.filter { it.size >= 2 && it[0] == "server" }.map { it[1] }

    private fun highestPriorityIconHashOf(ev: Event): String? {
        val paths = urlPathToSha256TagsOf(ev)
        for (name in ICON_NAMES) {
            val match = paths.firstOrNull { (urlPath, _) -> urlPath.substringAfterLast('/').lowercase() == name }
            if (match != null) return match.second
        }
        return null
    }

    private fun blossomIconUrlOf(ev: Event): String? {
        val hash = highestPriorityIconHashOf(ev) ?: return null
        val server = serverHintsOf(ev).mapNotNull { normalizeServerUrl(it) }.firstOrNull()
            ?: DEFAULT_BLOSSOM_SERVERS.first()
        return "$server/$hash"
    }

    /** The on-disk icon file for an installed nsite, scanning the known icon filenames. */
    fun localIconFile(folderName: String): File? {
        val dir = File(context.filesDir, "nsites/$folderName")
        for (name in ICON_NAMES) {
            val file = File(dir, name)
            if (file.isFile) return file
        }
        return null
    }

    private fun displayNameOf(metadata: Event?, fallback: String): String {
        if (metadata == null) return fallback
        return try {
            val node = JacksonMapper.mapper.readTree(metadata.content)
            val name = node.get("display_name")?.asText()?.takeIf { it.isNotBlank() }
                ?: node.get("name")?.asText()?.takeIf { it.isNotBlank() }
            name ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun pictureUrlOf(metadata: Event?): String {
        if (metadata == null) return ""
        return try {
            val raw = JacksonMapper.mapper.readTree(metadata.content).get("picture")?.asText().orEmpty().trim()
            if (isAllowedPictureUrl(raw)) raw else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun isAllowedPictureUrl(url: String): Boolean = (url.startsWith("https://") || url.startsWith("http://")) && !relayClient.isPrivateIp(url)

    private fun hostnameSafeFolderNameFor(address: String): String = "nsite" + sha256Hex(address.toByteArray()).take(16)

    private fun shortPubkey(pubkey: String): String = if (pubkey.length > 12) "${pubkey.take(8)}…${pubkey.takeLast(4)}" else pubkey

    private fun newestManifestPerAddress(manifests: List<Event>): HashMap<String, Event> {
        val byAddress = HashMap<String, Event>()
        for (ev in manifests) {
            val addr = addressOf(ev)
            val prev = byAddress[addr]
            if (prev == null || prev.createdAt < ev.createdAt) byAddress[addr] = ev
        }
        return byAddress
    }

    suspend fun discover(): List<DiscoveredNsite> {
        _discoveryState.value = DiscoveryState.Loading
        return try {
            val relays = nsiteOnlyRelaysOrDefaults()
            if (relays.isEmpty()) {
                _discoveryState.value = DiscoveryState.Loaded(emptyList())
                return emptyList()
            }
            val manifests = collectManifests(relays)
            val byAddress = newestManifestPerAddress(manifests)
            discoveredManifests.clear()
            discoveredManifests.putAll(byAddress)

            val names = fetchDisplayNames(byAddress.values.map { it.pubKey }.toSet(), relays)
            val installedAddresses = Settings.nsites.map { it.address }.toSet()

            val result = byAddress.values.map { ev ->
                val addr = addressOf(ev)
                val dTag = if (ev.kind == KIND_NAMED_SITE) dTagOf(ev) else ""
                val authorName = displayNameOf(names[ev.pubKey], "")
                val name = titleOf(ev).ifBlank { dTag.ifBlank { authorName.ifBlank { shortPubkey(ev.pubKey) } } }
                DiscoveredNsite(
                    address = addr,
                    pubkey = ev.pubKey,
                    kind = ev.kind,
                    dTag = dTag,
                    displayName = name,
                    description = descriptionOf(ev),
                    authorName = authorName,
                    authorPicture = pictureUrlOf(names[ev.pubKey]),
                    aggregateHash = aggregateHashOf(ev),
                    serverHints = serverHintsOf(ev),
                    iconUrl = blossomIconUrlOf(ev),
                    lastUpdated = ev.createdAt,
                    alreadyInstalled = installedAddresses.contains(addr),
                )
            }.sortedByDescending { it.lastUpdated }

            _discoveryState.value = DiscoveryState.Loaded(result)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "nsite discovery failed", e)
            _discoveryState.value = DiscoveryState.Error(e.message ?: "Discovery failed")
            emptyList()
        }
    }

    private suspend fun collectManifests(relays: List<NormalizedRelayUrl>): List<Event> {
        val client = relayClient.client
        if (!client.isActive()) client.connect()

        val results = ConcurrentHashMap<String, Event>()
        val subId = newSubId()
        val eoseSeen: MutableSet<NormalizedRelayUrl> = ConcurrentHashMap.newKeySet()
        val expected = relays.toSet()
        val done = CompletableDeferred<Unit>()

        val collector = object : RelayConnectionListener {
            override suspend fun onIncomingMessage(relay: IRelayClient, msgStr: String, msg: Message) {
                when (msg) {
                    is EventMessage -> {
                        if (msg.subId != subId) return
                        val ev = msg.event
                        val isSiteKind = ev.kind == KIND_ROOT_SITE || ev.kind == KIND_NAMED_SITE
                        if (isSiteKind && ev.verify()) {
                            results[ev.id] = ev
                        }
                    }
                    is EoseMessage -> {
                        if (msg.subId != subId) return
                        markDone(relay)
                    }
                    else -> {}
                }
            }

            override fun onCannotConnect(relay: IRelayClient, errorMessage: String) = markDone(relay)

            private fun markDone(relay: IRelayClient) {
                if (expected.contains(relay.url)) {
                    eoseSeen.add(relay.url)
                    if (eoseSeen.size >= expected.size) done.complete(Unit)
                }
            }
        }

        client.addConnectionListener(collector)
        try {
            val filters = listOf(Filter(kinds = NSITE_KINDS, limit = DISCOVERY_LIMIT))
            runCatching { client.subscribe(subId, relays.associateWith { filters }) }
                .onFailure { Log.e(TAG, "nsite discovery subscribe failed", it) }
            withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) { done.await() }
        } finally {
            runCatching { client.unsubscribe(subId) }
            client.removeConnectionListener(collector)
        }
        return results.values.toList()
    }

    private suspend fun fetchDisplayNames(
        pubkeys: Set<String>,
        relays: List<NormalizedRelayUrl>,
    ): Map<String, Event> {
        if (pubkeys.isEmpty()) return emptyMap()
        val client = relayClient.client
        if (!client.isActive()) client.connect()

        val results = ConcurrentHashMap<String, Event>()
        val subId = newSubId()
        val eoseSeen: MutableSet<NormalizedRelayUrl> = ConcurrentHashMap.newKeySet()
        val expected = relays.toSet()
        val done = CompletableDeferred<Unit>()

        val collector = object : RelayConnectionListener {
            override suspend fun onIncomingMessage(relay: IRelayClient, msgStr: String, msg: Message) {
                when (msg) {
                    is EventMessage -> {
                        if (msg.subId != subId) return
                        val ev = msg.event
                        if (ev.kind != 0 || ev.pubKey !in pubkeys || !ev.verify()) return
                        val prev = results[ev.pubKey]
                        if (prev == null || prev.createdAt < ev.createdAt) results[ev.pubKey] = ev
                    }
                    is EoseMessage -> {
                        if (msg.subId != subId) return
                        markDone(relay)
                    }
                    else -> {}
                }
            }

            override fun onCannotConnect(relay: IRelayClient, errorMessage: String) = markDone(relay)

            private fun markDone(relay: IRelayClient) {
                if (expected.contains(relay.url)) {
                    eoseSeen.add(relay.url)
                    if (eoseSeen.size >= expected.size) done.complete(Unit)
                }
            }
        }

        client.addConnectionListener(collector)
        try {
            val filters = listOf(Filter(kinds = listOf(0), authors = pubkeys.toList()))
            runCatching { client.subscribe(subId, relays.associateWith { filters }) }
            withTimeoutOrNull(BATCH_FETCH_TIMEOUT_MS) { done.await() }
        } finally {
            runCatching { client.unsubscribe(subId) }
            client.removeConnectionListener(collector)
        }
        return results
    }

    internal fun matchesExpectedManifest(
        event: Event,
        pubkey: String,
        kind: Int,
        dTag: String,
        verifySignature: (Event) -> Boolean = { it.verify() },
    ): Boolean {
        if (event.kind != kind || event.pubKey != pubkey) return false
        if (dTag.isNotEmpty() && dTagOf(event) != dTag) return false
        return verifySignature(event)
    }

    private suspend fun fetchManifest(
        pubkey: String,
        kind: Int,
        dTag: String,
        relays: List<NormalizedRelayUrl>,
    ): Event? {
        if (relays.isEmpty()) return null
        val client = relayClient.client
        if (!client.isActive()) client.connect()

        val best = AtomicReference<Event?>(null)
        val subId = newSubId()
        val eoseSeen: MutableSet<NormalizedRelayUrl> = ConcurrentHashMap.newKeySet()
        val expected = relays.toSet()
        val done = CompletableDeferred<Unit>()

        val collector = object : RelayConnectionListener {
            override suspend fun onIncomingMessage(relay: IRelayClient, msgStr: String, msg: Message) {
                when (msg) {
                    is EventMessage -> {
                        if (msg.subId != subId) return
                        val ev = msg.event
                        if (!matchesExpectedManifest(ev, pubkey, kind, dTag)) return
                        best.updateAndGet { prev ->
                            if (prev == null || ev.createdAt > prev.createdAt) ev else prev
                        }
                    }
                    is EoseMessage -> {
                        if (msg.subId != subId) return
                        markDone(relay)
                    }
                    else -> {}
                }
            }

            override fun onCannotConnect(relay: IRelayClient, errorMessage: String) = markDone(relay)

            private fun markDone(relay: IRelayClient) {
                if (expected.contains(relay.url)) {
                    eoseSeen.add(relay.url)
                    if (eoseSeen.size >= expected.size) done.complete(Unit)
                }
            }
        }

        val filters = listOf(
            Filter(
                kinds = listOf(kind),
                authors = listOf(pubkey),
                tags = if (dTag.isNotEmpty()) mapOf("d" to listOf(dTag)) else null,
                limit = 1,
            ),
        )
        client.addConnectionListener(collector)
        return try {
            runCatching { client.subscribe(subId, relays.associateWith { filters }) }
            withTimeoutOrNull(BATCH_FETCH_TIMEOUT_MS) { done.await() }
            best.get()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "fetch manifest $kind:$pubkey failed", e)
            null
        } finally {
            runCatching { client.unsubscribe(subId) }
            client.removeConnectionListener(collector)
        }
    }

    private suspend fun resolveServers(pubkey: String, manifest: Event, relays: List<NormalizedRelayUrl>): List<String> {
        val fromManifest = serverHintsOf(manifest).mapNotNull { normalizeServerUrl(it) }
        if (fromManifest.isNotEmpty()) return fromManifest.distinct()

        val serverList = fetchManifest(pubkey, KIND_SERVER_LIST, "", relays)
        val fromList = serverList?.let { serverHintsOf(it).mapNotNull { url -> normalizeServerUrl(url) } } ?: emptyList()
        return fromList.distinct().ifEmpty { DEFAULT_BLOSSOM_SERVERS }
    }

    private fun normalizeServerUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (!trimmed.startsWith("https://") || relayClient.isPrivateIp(trimmed)) return null
        return trimmed
    }

    /** Starts an app-scoped install for [discovered] so navigation does not interrupt downloads. */
    fun startInstall(discovered: DiscoveredNsite) {
        if (discovered.alreadyInstalled) return
        if (!installing.compareAndSet(false, true)) {
            Log.w(TAG, "Ignoring install of ${discovered.displayName} (${discovered.address}): another nsite operation is running")
            _installEvents.tryEmit(InstallEvent.Failed(discovered.displayName, "Another nsite operation is running"))
            return
        }
        _installProgress.value = InstallProgress(discovered.address, 0, 0)
        appScope.launch(Dispatchers.IO) {
            val result = try {
                performInstall(discovered) { downloaded, total ->
                    _installProgress.value = InstallProgress(discovered.address, downloaded, total)
                }
            } finally {
                _installProgress.value = null
                installing.set(false)
            }
            if (result.isSuccess) {
                markDiscoveredInstalled(discovered.address)
                _installEvents.tryEmit(InstallEvent.Succeeded(discovered.displayName))
            } else {
                val error = result.exceptionOrNull()
                Log.e(TAG, "Failed to install ${discovered.displayName} (${discovered.address})", error)
                _installEvents.tryEmit(InstallEvent.Failed(discovered.displayName, error?.message.orEmpty()))
            }
        }
    }

    private suspend fun performInstall(
        discovered: DiscoveredNsite,
        onProgress: ((downloaded: Int, total: Int) -> Unit)? = null,
    ): Result<NsiteInfo> {
        val relays = nsiteOnlyRelaysOrDefaults()
        val fetched = fetchManifest(discovered.pubkey, discovered.kind, discovered.dTag, relays)
        val cached = discoveredManifests[discovered.address]
        val manifest = selectNewestValidManifest(fetched, cached, discovered.pubkey, discovered.kind, discovered.dTag)
            ?: return Result.failure(IllegalStateException("Could not fetch manifest"))
        return downloadAndStore(discovered.address, discovered.pubkey, discovered.kind, discovered.dTag, discovered.displayName, manifest, relays, onProgress = onProgress)
    }

    private fun markDiscoveredInstalled(address: String) {
        val current = _discoveryState.value
        if (current is DiscoveryState.Loaded) {
            val updated = current.nsites.map { nsite ->
                if (nsite.address == address) nsite.copy(alreadyInstalled = true) else nsite
            }
            _discoveryState.value = DiscoveryState.Loaded(updated)
        }
    }

    /** Re-downloads an nsite whose manifest changed. */
    suspend fun applyUpdate(update: NsiteUpdate): Result<NsiteInfo> = withContext(Dispatchers.IO) {
        if (!installing.compareAndSet(false, true)) return@withContext Result.failure(IllegalStateException("Another nsite operation is running"))
        try {
            val nsite = update.nsite
            val relays = nsiteOnlyRelaysOrDefaults()
            downloadAndStore(nsite.address, nsite.pubkey, nsite.kind, nsite.dTag, nsite.displayName, update.newManifest, relays, nsite.autoUpdate)
                .onFailure { Log.e(TAG, "Failed to update ${nsite.displayName} (${nsite.address})", it) }
        } finally {
            installing.set(false)
        }
    }

    suspend fun applyUpdateByAddress(address: String): Result<NsiteInfo> {
        val nsite = Settings.nsites.firstOrNull { it.address == address }
            ?: return Result.failure(IllegalStateException("nsite not installed"))
        val relays = nsiteOnlyRelaysOrDefaults()
        val manifest = fetchManifest(nsite.pubkey, nsite.kind, nsite.dTag, relays)
            ?: return Result.failure(IllegalStateException("Could not fetch manifest"))
        return applyUpdate(NsiteUpdate(nsite, manifest, aggregateHashOf(manifest)))
    }

    private suspend fun downloadAndStore(
        address: String,
        pubkey: String,
        kind: Int,
        dTag: String,
        displayName: String,
        manifest: Event,
        relays: List<NormalizedRelayUrl>,
        autoUpdate: Boolean = false,
        onProgress: ((downloaded: Int, total: Int) -> Unit)? = null,
    ): Result<NsiteInfo> {
        if (!matchesExpectedManifest(manifest, pubkey, kind, dTag)) {
            return Result.failure(IllegalStateException("Manifest signature or identity verification failed"))
        }
        val paths = urlPathToSha256TagsOf(manifest)
        if (paths.isEmpty()) return Result.failure(IllegalStateException("Manifest has no files"))

        val servers = resolveServers(pubkey, manifest, relays)
        if (servers.isEmpty()) return Result.failure(IllegalStateException("No blossom servers found"))

        val folderName = hostnameSafeFolderNameFor(address)
        return installFolder(folderName, paths, servers, onProgress).map {
            val info = NsiteInfo(
                address = address,
                pubkey = pubkey,
                kind = kind,
                dTag = dTag,
                displayName = displayName,
                description = descriptionOf(manifest),
                folderName = folderName,
                aggregateHash = aggregateHashOf(manifest),
                autoUpdate = autoUpdate,
                lastChecked = TimeUtils.now(),
            )
            upsert(info)
            CustomWebSocketService.server?.startNsiteServer(info)
            info
        }
    }

    private suspend fun installFolder(
        folderName: String,
        paths: List<Pair<String, String>>,
        servers: List<String>,
        onProgress: ((downloaded: Int, total: Int) -> Unit)?,
    ): Result<Unit> {
        val rootDir = File(context.filesDir, "nsites/$folderName")
        val tmpDir = File(context.filesDir, "nsites/$folderName.tmp")
        tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        NsiteBlobDownloader.downloadAll(tmpDir, paths, servers, relayClient, onProgress)?.let {
            return Result.failure(it)
        }

        rootDir.deleteRecursively()
        if (!tmpDir.renameTo(rootDir)) {
            tmpDir.deleteRecursively()
            return Result.failure(IllegalStateException("Failed to finalize nsite folder"))
        }
        return Result.success(Unit)
    }

    /** Re-fetches every installed manifest and returns the ones whose aggregate hash changed. */
    suspend fun checkForUpdates(): List<NsiteUpdate> {
        val relays = nsiteOnlyRelaysOrDefaults()
        val updates = mutableListOf<NsiteUpdate>()
        val current = Settings.nsites.toList()
        for (nsite in current) {
            val manifest = fetchManifest(nsite.pubkey, nsite.kind, nsite.dTag, relays) ?: continue
            val newHash = aggregateHashOf(manifest)
            updateLastChecked(nsite.address, TimeUtils.now())
            if (newHash.isNotBlank() && newHash != nsite.aggregateHash) {
                updates.add(NsiteUpdate(nsite, manifest, newHash))
            }
        }
        return updates
    }

    fun setAutoUpdate(address: String, enabled: Boolean) {
        val idx = Settings.nsites.indexOfFirst { it.address == address }
        if (idx < 0) return
        Settings.nsites[idx] = Settings.nsites[idx].copy(autoUpdate = enabled)
        LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
    }

    fun delete(address: String) {
        val nsite = Settings.nsites.firstOrNull { it.address == address } ?: return
        Settings.nsites.removeAll { it.address == address }
        LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
        File(context.filesDir, "nsites/${nsite.folderName}").deleteRecursively()
        CustomWebSocketService.server?.stopNsiteServer(nsite.folderName)
    }

    private fun upsert(info: NsiteInfo) {
        val idx = Settings.nsites.indexOfFirst { it.address == info.address }
        if (idx >= 0) Settings.nsites[idx] = info else Settings.nsites.add(info)
        LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
    }

    private fun updateLastChecked(address: String, time: Long) {
        val idx = Settings.nsites.indexOfFirst { it.address == address }
        if (idx < 0) return
        Settings.nsites[idx] = Settings.nsites[idx].copy(lastChecked = time)
        LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

internal fun selectNewestValidManifest(
    fetched: Event?,
    cached: Event?,
    pubkey: String,
    kind: Int,
    dTag: String,
    verifySignature: (Event) -> Boolean = { it.verify() },
): Event? {
    val validFetched = fetched?.takeIf { NsiteManager.matchesExpectedManifest(it, pubkey, kind, dTag, verifySignature) }
    val validCached = cached?.takeIf { NsiteManager.matchesExpectedManifest(it, pubkey, kind, dTag, verifySignature) }
    return when {
        validFetched == null -> validCached
        validCached == null -> validFetched
        validFetched.createdAt >= validCached.createdAt -> validFetched
        else -> validCached
    }
}
