package com.greenart7c3.citrine.service

import android.content.Context
import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.json.JacksonMapper
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.NsiteInfo
import com.greenart7c3.citrine.server.Settings
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private const val CACHED_MANIFEST_FRESH_MS = 5 * 60_000L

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

    private data class CachedManifest(
        val event: Event,
        val fetchedAtMs: Long,
    )

    internal data class AuthorProfile(
        val name: String,
        val picture: String,
    )

    private val installing = AtomicBoolean(false)
    private val nsitesLock = Any()
    private val storageMutex = Mutex()
    private val activeInstallJob = AtomicReference<Job?>(null)
    private val activeDiscoveryJob = AtomicReference<Job?>(null)
    private val activeProfileJob = AtomicReference<Job?>(null)
    private val discoveredManifests = ConcurrentHashMap<String, CachedManifest>()
    private val authorProfileCache = ConcurrentHashMap<String, AuthorProfile>()
    private val lastDiscoveredRelays = AtomicReference<List<NormalizedRelayUrl>>(emptyList())

    data class InstallProgress(
        val address: String,
        val downloaded: Int,
        val total: Int,
    )

    sealed interface InstallEvent {
        data class Succeeded(val displayName: String) : InstallEvent
        data class Failed(val displayName: String, val reason: String) : InstallEvent
        data class Cancelled(val displayName: String) : InstallEvent
    }

    sealed interface DiscoveryState {
        data object Idle : DiscoveryState
        data object Loading : DiscoveryState
        data class Loaded(
            val nsites: List<DiscoveredNsite>,
            val isRefreshing: Boolean = false,
        ) : DiscoveryState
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
        val fileCount: Int = 0,
    )

    data class NsiteUpdate(
        val nsite: NsiteInfo,
        val newManifest: Event,
        val newAggregateHash: String,
    )

    data class UpdateCheckResult(
        val updates: List<NsiteUpdate>,
        val checkedAddresses: Set<String>,
        val failedCount: Int,
    )

    private val _discoveryState = MutableStateFlow<DiscoveryState>(DiscoveryState.Idle)
    val discoveryState: StateFlow<DiscoveryState> = _discoveryState.asStateFlow()

    private val _installProgress = MutableStateFlow<InstallProgress?>(null)
    val installProgress: StateFlow<InstallProgress?> = _installProgress.asStateFlow()

    private val _installEvents = MutableSharedFlow<InstallEvent>(extraBufferCapacity = 4)
    val installEvents: SharedFlow<InstallEvent> = _installEvents.asSharedFlow()

    private val _installedNsites = MutableStateFlow<List<NsiteInfo>>(emptyList())
    val installedNsites: StateFlow<List<NsiteInfo>> = _installedNsites.asStateFlow()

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

    private fun aggregateHashOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 3 && it[0] == "x" && it[2] == "aggregate" }?.get(1) ?: ""

    private fun titleOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 2 && it[0] == "title" }?.get(1)?.takeIf { it.isNotBlank() } ?: ""

    private fun descriptionOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 2 && it[0] == "description" }?.get(1)?.takeIf { it.isNotBlank() }
        ?: ev.tags.firstOrNull { it.size >= 2 && it[0] == "summary" }?.get(1)?.takeIf { it.isNotBlank() } ?: ""

    private fun urlPathToSha256TagsOf(ev: Event): List<Pair<String, String>> = ev.tags.filter { it.size >= 3 && it[0] == "path" }.map { it[1] to it[2] }

    private fun serverHintsOf(ev: Event): List<String> = ev.tags.filter { it.size >= 2 && it[0] == "server" }.map { it[1] }

    private fun highestPriorityIconHashOf(paths: List<Pair<String, String>>): String? {
        for (name in ICON_NAMES) {
            val match = paths.firstOrNull { (urlPath, _) -> urlPath.substringAfterLast('/').lowercase() == name }
            if (match != null) return match.second
        }
        return null
    }

    private fun blossomIconUrlOf(paths: List<Pair<String, String>>, serverHints: List<String>): String? {
        val hash = highestPriorityIconHashOf(paths) ?: return null
        val server = serverHints.mapNotNull { normalizeServerUrl(it) }.firstOrNull()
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

    private fun hostnameSafeFolderNameFor(address: String): String = "nsite" + sha256Hex(address.toByteArray()).take(16)

    private fun shortPubkey(pubkey: String): String = if (pubkey.length > 12) "${pubkey.take(8)}…${pubkey.takeLast(4)}" else pubkey

    /** Syncs the observable installed list and discovered items' installed badges with [Settings.nsites]. */
    fun refreshInstalled() {
        val currentInstalled = synchronized(nsitesLock) { Settings.nsites.toList() }
        _installedNsites.value = currentInstalled
        val installedAddresses = currentInstalled.mapTo(HashSet()) { it.address }
        val state = _discoveryState.value
        if (state is DiscoveryState.Loaded) {
            val updated = state.nsites.map { nsite ->
                val isInstalled = installedAddresses.contains(nsite.address)
                if (nsite.alreadyInstalled == isInstalled) nsite else nsite.copy(alreadyInstalled = isInstalled)
            }
            _discoveryState.value = state.copy(nsites = updated)
        }
    }

    /** Starts discovery if needed (or when [forceRefresh] is true), streaming results as relays respond. */
    fun startDiscovery(forceRefresh: Boolean = false) {
        refreshInstalled()
        val relays = nsiteOnlyRelaysOrDefaults()
        val current = _discoveryState.value
        val sameRelays = lastDiscoveredRelays.get() == relays
        if (!forceRefresh && current is DiscoveryState.Loaded && sameRelays) {
            return
        }
        val running = activeDiscoveryJob.get()
        val isRunningSameRelays = running?.isActive == true && sameRelays
        if (!forceRefresh && isRunningSameRelays) {
            return
        }
        running?.cancel()
        activeProfileJob.getAndSet(null)?.cancel()
        val revalidateProfiles = forceRefresh || !sameRelays
        val job = appScope.launch(Dispatchers.IO) {
            runDiscovery(relays, revalidateProfiles)
        }
        activeDiscoveryJob.set(job)
    }

    private suspend fun runDiscovery(
        relays: List<NormalizedRelayUrl>,
        revalidateProfiles: Boolean,
    ) {
        val existing = (_discoveryState.value as? DiscoveryState.Loaded)?.nsites.orEmpty()
        _discoveryState.value = if (existing.isNotEmpty() && lastDiscoveredRelays.get() == relays) {
            DiscoveryState.Loaded(existing, isRefreshing = true)
        } else {
            DiscoveryState.Loading
        }
        try {
            if (relays.isEmpty()) {
                lastDiscoveredRelays.set(emptyList())
                _discoveryState.value = DiscoveryState.Loaded(emptyList(), isRefreshing = false)
                return
            }
            val byAddress = NsiteRelayFetcher.collectManifests(relayClient, relays) { partial ->
                cacheManifests(partial)
                _discoveryState.value = DiscoveryState.Loaded(
                    nsites = buildDiscoveredList(partial),
                    isRefreshing = true,
                )
            }
            cacheManifests(byAddress)
            lastDiscoveredRelays.set(relays)
            val result = buildDiscoveredList(byAddress)
            _discoveryState.value = DiscoveryState.Loaded(result, isRefreshing = false)
            scheduleProfileEnrichment(byAddress, relays, revalidateProfiles)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "nsite discovery failed", e)
            if (existing.isNotEmpty()) {
                _discoveryState.value = DiscoveryState.Loaded(existing, isRefreshing = false)
            } else {
                _discoveryState.value = DiscoveryState.Error(e.message ?: "Discovery failed")
            }
        }
    }

    private fun cacheManifests(byAddress: Map<String, Event>) {
        val nowMs = System.currentTimeMillis()
        for ((addr, ev) in byAddress) {
            val prev = discoveredManifests[addr]
            if (prev == null || prev.event.createdAt <= ev.createdAt) {
                discoveredManifests[addr] = CachedManifest(ev, nowMs)
            }
        }
    }

    private fun buildDiscoveredList(byAddress: Map<String, Event>): List<DiscoveredNsite> {
        val installedAddresses = synchronized(nsitesLock) { Settings.nsites.mapTo(HashSet()) { it.address } }
        return byAddress.values.map { ev ->
            val addr = nsiteAddressOf(ev)
            val dTag = if (ev.kind == KIND_NAMED_SITE) nsiteDTagOf(ev) else ""
            val profile = authorProfileCache[ev.pubKey]
            val authorName = profile?.name.orEmpty()
            val name = titleOf(ev).ifBlank { dTag.ifBlank { authorName.ifBlank { shortPubkey(ev.pubKey) } } }
            val paths = urlPathToSha256TagsOf(ev)
            val serverHints = serverHintsOf(ev)
            DiscoveredNsite(
                address = addr,
                pubkey = ev.pubKey,
                kind = ev.kind,
                dTag = dTag,
                displayName = name,
                description = descriptionOf(ev),
                authorName = authorName,
                authorPicture = profile?.picture.orEmpty(),
                aggregateHash = aggregateHashOf(ev),
                serverHints = serverHints,
                iconUrl = blossomIconUrlOf(paths, serverHints),
                lastUpdated = ev.createdAt,
                alreadyInstalled = installedAddresses.contains(addr),
                fileCount = paths.size,
            )
        }.sortedByDescending { it.lastUpdated }
    }

    private fun scheduleProfileEnrichment(
        byAddress: Map<String, Event>,
        relays: List<NormalizedRelayUrl>,
        revalidateAll: Boolean,
    ) {
        val targetPubkeys = byAddress.values
            .mapTo(HashSet()) { it.pubKey }
            .filterTo(HashSet()) { revalidateAll || !authorProfileCache.containsKey(it) }
        if (targetPubkeys.isEmpty()) return

        val job = appScope.launch(Dispatchers.IO) {
            val profileEvents = NsiteRelayFetcher.fetchProfiles(relayClient, targetPubkeys, relays)
            if (profileEvents.isEmpty()) return@launch
            var changed = false
            for ((pubkey, ev) in profileEvents) {
                val parsed = parseNsiteAuthorProfile(ev.content) { relayClient.isPrivateIp(it) }
                if (parsed.name.isNotBlank() || parsed.picture.isNotBlank()) {
                    if (authorProfileCache.put(pubkey, parsed) != parsed) changed = true
                }
            }
            val current = _discoveryState.value
            if (changed && current is DiscoveryState.Loaded && lastDiscoveredRelays.get() == relays) {
                _discoveryState.value = current.copy(nsites = buildDiscoveredList(byAddress))
            }
        }
        activeProfileJob.getAndSet(job)?.cancel()
    }

    private suspend fun resolveServers(pubkey: String, manifest: Event, relays: List<NormalizedRelayUrl>): List<String> {
        val fromManifest = serverHintsOf(manifest).mapNotNull { normalizeServerUrl(it) }
        if (fromManifest.isNotEmpty()) return fromManifest.distinct()

        val serverList = NsiteRelayFetcher.fetchManifest(relayClient, pubkey, KIND_SERVER_LIST, "", relays)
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
        _installProgress.value = InstallProgress(discovered.address, 0, discovered.fileCount)
        val released = AtomicBoolean(false)
        lateinit var job: Job
        job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            runInstallJob(discovered, released, job)
        }
        job.invokeOnCompletion { cause ->
            if (released.compareAndSet(false, true)) {
                releaseInstallSlot(job)
                if (cause is CancellationException) {
                    _installEvents.tryEmit(InstallEvent.Cancelled(discovered.displayName))
                }
            }
        }
        activeInstallJob.set(job)
        job.start()
    }

    private suspend fun runInstallJob(
        discovered: DiscoveredNsite,
        released: AtomicBoolean,
        job: Job,
    ) {
        var cancelled = false
        val result = try {
            performInstall(discovered) { downloaded, total ->
                _installProgress.value = InstallProgress(discovered.address, downloaded, total)
            }
        } catch (_: CancellationException) {
            cancelled = true
            Result.failure(CancellationException("Cancelled"))
        } finally {
            if (released.compareAndSet(false, true)) {
                releaseInstallSlot(job)
            }
        }
        when {
            cancelled -> _installEvents.tryEmit(InstallEvent.Cancelled(discovered.displayName))
            result.isSuccess -> _installEvents.tryEmit(InstallEvent.Succeeded(discovered.displayName))
            else -> {
                val error = result.exceptionOrNull()
                Log.e(TAG, "Failed to install ${discovered.displayName} (${discovered.address})", error)
                _installEvents.tryEmit(InstallEvent.Failed(discovered.displayName, error?.message.orEmpty()))
            }
        }
    }

    private fun releaseInstallSlot(job: Job) {
        activeInstallJob.compareAndSet(job, null)
        _installProgress.value = null
        installing.set(false)
    }

    /** Cancels the active nsite install, aborting in-flight blob downloads and cleaning up temp files. */
    fun cancelInstall() {
        activeInstallJob.get()?.cancel()
    }

    private suspend fun performInstall(
        discovered: DiscoveredNsite,
        onProgress: ((downloaded: Int, total: Int) -> Unit)? = null,
    ): Result<NsiteInfo> {
        val relays = nsiteOnlyRelaysOrDefaults()
        val cachedEntry = discoveredManifests[discovered.address]
        val isFreshCache = cachedEntry != null && (System.currentTimeMillis() - cachedEntry.fetchedAtMs) < CACHED_MANIFEST_FRESH_MS
        val fetched = if (isFreshCache) {
            null
        } else {
            NsiteRelayFetcher.fetchManifest(relayClient, discovered.pubkey, discovered.kind, discovered.dTag, relays)
        }
        val manifest = selectNewestValidManifest(fetched, cachedEntry?.event, discovered.pubkey, discovered.kind, discovered.dTag)
            ?: return Result.failure(IllegalStateException("Could not fetch manifest"))
        return downloadAndStore(discovered.address, discovered.pubkey, discovered.kind, discovered.dTag, discovered.displayName, manifest, relays, onProgress = onProgress)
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

    suspend fun applyUpdateByAddress(address: String): Result<NsiteInfo> = withContext(Dispatchers.IO) {
        val nsite = synchronized(nsitesLock) { Settings.nsites.firstOrNull { it.address == address } }
            ?: return@withContext Result.failure(IllegalStateException("nsite not installed"))
        val relays = nsiteOnlyRelaysOrDefaults()
        val manifest = NsiteRelayFetcher.fetchManifest(relayClient, nsite.pubkey, nsite.kind, nsite.dTag, relays)
            ?: return@withContext Result.failure(IllegalStateException("Could not fetch manifest"))
        applyUpdate(NsiteUpdate(nsite, manifest, aggregateHashOf(manifest)))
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
        if (!matchesExpectedNsiteManifest(manifest, pubkey, kind, dTag)) {
            return Result.failure(IllegalStateException("Manifest signature or identity verification failed"))
        }
        val paths = urlPathToSha256TagsOf(manifest)
        if (paths.isEmpty()) return Result.failure(IllegalStateException("Manifest has no files"))

        val servers = resolveServers(pubkey, manifest, relays)
        if (servers.isEmpty()) return Result.failure(IllegalStateException("No blossom servers found"))

        val folderName = hostnameSafeFolderNameFor(address)
        val tmpDir = File(context.filesDir, "nsites/$folderName.tmp")
        tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        NsiteBlobDownloader.downloadAll(tmpDir, paths, servers, relayClient, onProgress)?.let {
            return Result.failure(it)
        }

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
        return finalizeInstall(tmpDir, info)
    }

    private suspend fun finalizeInstall(tmpDir: File, info: NsiteInfo): Result<NsiteInfo> = storageMutex.withLock {
        val rootDir = File(context.filesDir, "nsites/${info.folderName}")
        rootDir.deleteRecursively()
        if (!tmpDir.renameTo(rootDir)) {
            tmpDir.deleteRecursively()
            return@withLock Result.failure(IllegalStateException("Failed to finalize nsite folder"))
        }
        synchronized(nsitesLock) {
            val updated = Settings.nsites.toMutableList()
            val idx = updated.indexOfFirst { it.address == info.address }
            if (idx >= 0) updated[idx] = info else updated.add(info)
            Settings.nsites = updated
        }
        LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
        CustomWebSocketService.server?.startNsiteServer(info)
        refreshInstalled()
        Result.success(info)
    }

    /** Re-fetches every installed manifest concurrently and reports updates alongside unreachable counts. */
    suspend fun checkForUpdates(): UpdateCheckResult = coroutineScope {
        val relays = nsiteOnlyRelaysOrDefaults()
        val current = synchronized(nsitesLock) { Settings.nsites.toList() }
        if (current.isEmpty()) return@coroutineScope UpdateCheckResult(emptyList(), emptySet(), 0)

        val fetched = current.map { nsite ->
            async(Dispatchers.IO) {
                nsite to NsiteRelayFetcher.fetchManifest(relayClient, nsite.pubkey, nsite.kind, nsite.dTag, relays)
            }
        }.awaitAll()

        val updates = mutableListOf<NsiteUpdate>()
        val checked = HashSet<String>()
        var failedCount = 0
        val now = TimeUtils.now()

        for ((nsite, manifest) in fetched) {
            if (manifest == null) {
                failedCount++
                continue
            }
            checked.add(nsite.address)
            val newHash = aggregateHashOf(manifest)
            if (newHash.isNotBlank() && newHash != nsite.aggregateHash) {
                updates.add(NsiteUpdate(nsite, manifest, newHash))
            }
        }

        if (checked.isNotEmpty()) {
            storageMutex.withLock {
                synchronized(nsitesLock) {
                    Settings.nsites = Settings.nsites.map { existing ->
                        if (existing.address in checked) existing.copy(lastChecked = now) else existing
                    }.toMutableList()
                }
                LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
                refreshInstalled()
            }
        }

        UpdateCheckResult(updates, checked, failedCount)
    }

    fun setAutoUpdate(address: String, enabled: Boolean) {
        appScope.launch(Dispatchers.IO) {
            storageMutex.withLock {
                val changed = synchronized(nsitesLock) {
                    val idx = Settings.nsites.indexOfFirst { it.address == address }
                    if (idx < 0) {
                        false
                    } else {
                        val updated = Settings.nsites.toMutableList()
                        updated[idx] = updated[idx].copy(autoUpdate = enabled)
                        Settings.nsites = updated
                        true
                    }
                }
                if (changed) {
                    LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
                    refreshInstalled()
                }
            }
        }
    }

    fun delete(address: String) {
        appScope.launch(Dispatchers.IO) {
            storageMutex.withLock {
                val nsite = synchronized(nsitesLock) {
                    val existing = Settings.nsites.firstOrNull { it.address == address } ?: return@synchronized null
                    Settings.nsites = Settings.nsites.filterNot { it.address == address }.toMutableList()
                    existing
                } ?: return@withLock
                LocalPreferences.saveSettingsToEncryptedStorage(Settings, context)
                File(context.filesDir, "nsites/${nsite.folderName}").deleteRecursively()
                CustomWebSocketService.server?.stopNsiteServer(nsite.folderName)
                refreshInstalled()
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

internal fun nsiteDTagOf(ev: Event): String = ev.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""

internal fun nsiteAddressOf(ev: Event): String = if (ev.kind == NsiteManager.KIND_ROOT_SITE) {
    "${NsiteManager.KIND_ROOT_SITE}:${ev.pubKey}"
} else {
    "${NsiteManager.KIND_NAMED_SITE}:${ev.pubKey}:${nsiteDTagOf(ev)}"
}

internal fun parseNsiteAuthorProfile(
    content: String,
    isPrivateIp: (String) -> Boolean,
): NsiteManager.AuthorProfile = try {
    val node = JacksonMapper.mapper.readTree(content)
    val name = node.get("display_name")?.asText()?.takeIf { it.isNotBlank() }
        ?: node.get("name")?.asText()?.takeIf { it.isNotBlank() }
        ?: ""
    val rawPicture = node.get("picture")?.asText().orEmpty().trim()
    val allowed = (rawPicture.startsWith("https://") || rawPicture.startsWith("http://")) && !isPrivateIp(rawPicture)
    NsiteManager.AuthorProfile(name = name, picture = if (allowed) rawPicture else "")
} catch (_: Exception) {
    NsiteManager.AuthorProfile(name = "", picture = "")
}

internal fun matchesExpectedNsiteManifest(
    event: Event,
    pubkey: String,
    kind: Int,
    dTag: String,
    verifySignature: (Event) -> Boolean = { it.verify() },
): Boolean {
    if (event.kind != kind || event.pubKey != pubkey) return false
    if (dTag.isNotEmpty() && nsiteDTagOf(event) != dTag) return false
    return verifySignature(event)
}

internal fun selectNewestValidManifest(
    fetched: Event?,
    cached: Event?,
    pubkey: String,
    kind: Int,
    dTag: String,
    verifySignature: (Event) -> Boolean = { it.verify() },
): Event? {
    val validFetched = fetched?.takeIf { matchesExpectedNsiteManifest(it, pubkey, kind, dTag, verifySignature) }
    val validCached = cached?.takeIf { matchesExpectedNsiteManifest(it, pubkey, kind, dTag, verifySignature) }
    return when {
        validFetched == null -> validCached
        validCached == null -> validFetched
        validFetched.createdAt >= validCached.createdAt -> validFetched
        else -> validCached
    }
}
