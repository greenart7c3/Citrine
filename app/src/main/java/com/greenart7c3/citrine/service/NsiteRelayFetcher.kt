package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.logs.Log
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.client.listeners.RelayConnectionListener
import com.vitorpamplona.quartz.nip01Core.relay.client.single.IRelayClient
import com.vitorpamplona.quartz.nip01Core.relay.client.single.newSubId
import com.vitorpamplona.quartz.nip01Core.relay.commands.toClient.ClosedMessage
import com.vitorpamplona.quartz.nip01Core.relay.commands.toClient.EoseMessage
import com.vitorpamplona.quartz.nip01Core.relay.commands.toClient.EventMessage
import com.vitorpamplona.quartz.nip01Core.relay.commands.toClient.Message
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal object NsiteRelayFetcher {
    private const val TAG = "NsiteManager"
    private const val MAX_AUTHORS_PER_FILTER = 100
    private const val DISCOVERY_LIMIT = 500
    private const val DISCOVERY_TIMEOUT_MS = 10_000L
    private const val DISCOVERY_GRACE_AFTER_FIRST_EOSE_MS = 2_000L
    private const val PROFILE_TIMEOUT_MS = 6_000L
    private const val PROFILE_GRACE_AFTER_FIRST_EOSE_MS = 1_500L
    private const val MANIFEST_TIMEOUT_MS = 8_000L
    private const val MANIFEST_GRACE_AFTER_FIRST_EOSE_MS = 1_500L

    private val NSITE_KINDS = listOf(NsiteManager.KIND_ROOT_SITE, NsiteManager.KIND_NAMED_SITE)

    internal suspend fun collectManifests(
        relayClient: RelayClient,
        relays: List<NormalizedRelayUrl>,
        onProgressSnapshot: (Map<String, Event>) -> Unit,
    ): Map<String, Event> {
        val byAddress = ConcurrentHashMap<String, Event>()
        val seenIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val filters = listOf(Filter(kinds = NSITE_KINDS, limit = DISCOVERY_LIMIT))
        runRelayQuery(
            relayClient = relayClient,
            relays = relays,
            filters = filters,
            timeoutMs = DISCOVERY_TIMEOUT_MS,
            graceAfterFirstEoseMs = DISCOVERY_GRACE_AFTER_FIRST_EOSE_MS,
            hasData = { byAddress.isNotEmpty() },
            onEose = {
                if (byAddress.isNotEmpty()) {
                    onProgressSnapshot(HashMap(byAddress))
                }
            },
            onEvent = { ev ->
                val isSiteKind = ev.kind == NsiteManager.KIND_ROOT_SITE || ev.kind == NsiteManager.KIND_NAMED_SITE
                if (!isSiteKind || !seenIds.add(ev.id)) return@runRelayQuery
                val addr = nsiteAddressOf(ev)
                val prev = byAddress[addr]
                if (prev != null && prev.createdAt >= ev.createdAt) return@runRelayQuery
                if (!ev.verify()) return@runRelayQuery
                byAddress.compute(addr) { _, existing ->
                    if (existing == null || existing.createdAt < ev.createdAt) ev else existing
                }
            },
        )
        return HashMap(byAddress)
    }

    internal suspend fun fetchProfiles(
        relayClient: RelayClient,
        pubkeys: Set<String>,
        relays: List<NormalizedRelayUrl>,
    ): Map<String, Event> {
        if (pubkeys.isEmpty() || relays.isEmpty()) return emptyMap()
        val results = ConcurrentHashMap<String, Event>()
        val seenIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val filters = pubkeys.toList().chunked(MAX_AUTHORS_PER_FILTER).map { chunk ->
            Filter(kinds = listOf(0), authors = chunk)
        }
        runRelayQuery(
            relayClient = relayClient,
            relays = relays,
            filters = filters,
            timeoutMs = PROFILE_TIMEOUT_MS,
            graceAfterFirstEoseMs = PROFILE_GRACE_AFTER_FIRST_EOSE_MS,
            hasData = { results.isNotEmpty() },
            onEvent = { ev ->
                if (ev.kind != 0 || ev.pubKey !in pubkeys || !seenIds.add(ev.id)) return@runRelayQuery
                val prev = results[ev.pubKey]
                if (prev != null && prev.createdAt >= ev.createdAt) return@runRelayQuery
                if (!ev.verify()) return@runRelayQuery
                results.compute(ev.pubKey) { _, existing ->
                    if (existing == null || existing.createdAt < ev.createdAt) ev else existing
                }
            },
        )
        return results
    }

    internal suspend fun fetchManifest(
        relayClient: RelayClient,
        pubkey: String,
        kind: Int,
        dTag: String,
        relays: List<NormalizedRelayUrl>,
    ): Event? {
        if (relays.isEmpty()) return null
        val best = AtomicReference<Event?>(null)
        val seenIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val filters = listOf(
            Filter(
                kinds = listOf(kind),
                authors = listOf(pubkey),
                tags = if (dTag.isNotEmpty()) mapOf("d" to listOf(dTag)) else null,
                limit = 1,
            ),
        )
        return try {
            runRelayQuery(
                relayClient = relayClient,
                relays = relays,
                filters = filters,
                timeoutMs = MANIFEST_TIMEOUT_MS,
                graceAfterFirstEoseMs = MANIFEST_GRACE_AFTER_FIRST_EOSE_MS,
                hasData = { best.get() != null },
                onEvent = { ev ->
                    if (!seenIds.add(ev.id)) return@runRelayQuery
                    val prev = best.get()
                    if (prev != null && prev.createdAt >= ev.createdAt) return@runRelayQuery
                    if (!matchesExpectedNsiteManifest(ev, pubkey, kind, dTag)) return@runRelayQuery
                    best.updateAndGet { existing ->
                        if (existing == null || ev.createdAt > existing.createdAt) ev else existing
                    }
                },
            )
            best.get()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "fetch manifest $kind:$pubkey failed", e)
            null
        }
    }

    private suspend fun runRelayQuery(
        relayClient: RelayClient,
        relays: List<NormalizedRelayUrl>,
        filters: List<Filter>,
        timeoutMs: Long,
        graceAfterFirstEoseMs: Long,
        hasData: () -> Boolean,
        onEose: () -> Unit = {},
        onEvent: (Event) -> Unit,
    ) {
        val client = relayClient.client
        if (!client.isActive()) client.connect()

        val subId = newSubId()
        val finishedRelays: MutableSet<NormalizedRelayUrl> = ConcurrentHashMap.newKeySet()
        val expected = relays.toSet()
        val firstEoseWithData = CompletableDeferred<Unit>()
        val allDone = CompletableDeferred<Unit>()

        val collector = object : RelayConnectionListener {
            override suspend fun onIncomingMessage(relay: IRelayClient, msgStr: String, msg: Message) {
                when (msg) {
                    is EventMessage -> if (msg.subId == subId) onEvent(msg.event)
                    is EoseMessage -> if (msg.subId == subId) {
                        onEose()
                        markDone(relay, hadEose = true)
                    }
                    is ClosedMessage -> if (msg.subId == subId) markDone(relay, hadEose = false)
                    else -> {}
                }
            }

            override fun onCannotConnect(relay: IRelayClient, errorMessage: String) = markDone(relay, hadEose = false)

            override fun onDisconnected(relay: IRelayClient) = markDone(relay, hadEose = false)

            private fun markDone(relay: IRelayClient, hadEose: Boolean) {
                if (!expected.contains(relay.url)) return
                finishedRelays.add(relay.url)
                if (hadEose && hasData()) {
                    firstEoseWithData.complete(Unit)
                }
                if (finishedRelays.size >= expected.size) {
                    firstEoseWithData.complete(Unit)
                    allDone.complete(Unit)
                }
            }
        }

        client.addConnectionListener(collector)
        try {
            runCatching { client.subscribe(subId, relays.associateWith { filters }) }
                .onFailure { Log.e(TAG, "nsite relay subscribe failed", it) }
            awaitWithGraceWindow(allDone, firstEoseWithData, timeoutMs, graceAfterFirstEoseMs)
        } finally {
            runCatching { client.unsubscribe(subId) }
            client.removeConnectionListener(collector)
        }
    }

    internal suspend fun awaitWithGraceWindow(
        allDone: CompletableDeferred<Unit>,
        firstEoseWithData: CompletableDeferred<Unit>,
        timeoutMs: Long,
        graceAfterFirstEoseMs: Long,
    ) {
        val startMs = System.currentTimeMillis()
        withTimeoutOrNull(timeoutMs) {
            firstEoseWithData.await()
            if (!allDone.isCompleted) {
                val elapsed = System.currentTimeMillis() - startMs
                val remaining = (timeoutMs - elapsed).coerceAtLeast(0L)
                val grace = minOf(graceAfterFirstEoseMs, remaining)
                if (grace > 0L) {
                    withTimeoutOrNull(grace) { allDone.await() }
                }
            }
        }
    }
}
