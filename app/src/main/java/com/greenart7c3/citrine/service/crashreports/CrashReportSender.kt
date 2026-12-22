/**
 * Copyright (c) 2025 Vitor Pamplona
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the
 * Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN
 * AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package com.greenart7c3.citrine.service.crashreports

import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.Settings
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.accessories.fetchAll
import com.vitorpamplona.quartz.nip01Core.relay.client.accessories.publishAndConfirm
import com.vitorpamplona.quartz.nip01Core.relay.client.single.newSubId
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip17Dm.NIP17Factory
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Delivers a crash report to the developer as a NIP-17 DM, the same way Amber does: one gift wrap
 * per recipient, published to the developer's resolved NIP-17 inbox relays, expiring after 30 days.
 *
 * Citrine holds no user key, so the caller picks the identity: the user's own key through an
 * external signer (the developer can reply) or a throwaway one for an anonymous report.
 */
object CrashReportSender {
    private lateinit var relayClient: RelayClient
    private lateinit var appScope: CoroutineScope

    /** Hands the sender the relay client whose factory it dials with and the app scope; called once from the Citrine constructor. */
    fun install(relayClient: RelayClient, appScope: CoroutineScope) {
        this.relayClient = relayClient
        this.appScope = appScope
    }

    /** The developer's key. Same account as Amber's report inbox. */
    const val DEVELOPER_HEX_KEY = "7579076d9aff0a4cfdefa7e2045f2486c7e5d8bc63bfc6b45397233e1bbfcb19"

    internal const val DM_RELAY_LIST_KIND = 10050
    internal const val NIP65_RELAY_LIST_KIND = 10002
    internal const val MAX_DM_INBOX_RELAYS = 8

    private const val THIRTY_DAYS_IN_SECONDS = 30L * 86_400
    private const val FETCH_TIMEOUT_MS = 10_000L
    private const val TOR_FETCH_TIMEOUT_MS = 30_000L

    internal enum class Nip65Direction {
        READ,
        WRITE,
    }

    /**
     * Encrypts, signs and publishes [report]. Returns true when at least one relay accepted a wrap.
     *
     * Uses its own [NostrClient] (with the app's Tor/proxy policy through the shared factory)
     * because the shared client may be disconnected by background work while this is in flight.
     * Runs in a child scope cancelled in `finally` because [NostrClient] starts an Eagerly-shared
     * relay-state flow sampled every 300 ms that `disconnect()` does not stop.
     */
    suspend fun send(report: String, signer: NostrSigner): Boolean {
        if (report.isBlank()) return false

        val clientScope = CoroutineScope(
            appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]),
        )
        val client = NostrClient(relayClient.factory, clientScope)

        return try {
            client.connect()

            val discoveryRelays = Settings.DEFAULT_NIP65_INDEXER_RELAYS
                .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }
                .filter(::isAllowedDeveloperRelay)
                .toSet()
            val timeoutMs = if (Settings.useProxy) TOR_FETCH_TIMEOUT_MS else FETCH_TIMEOUT_MS
            val targetRelays = resolveDeveloperInboxRelays(
                pubKey = DEVELOPER_HEX_KEY,
                discoveryRelays = discoveryRelays,
                isAllowedUrl = ::isAllowedDeveloperRelay,
                fetch = { relays, filter -> fetchFromRelays(client, relays, filter, timeoutMs) },
            )
            if (targetRelays.isEmpty()) {
                Log.w(Citrine.TAG, "Could not resolve developer DM inbox relays")
                return false
            }

            val template = ChatMessageEvent.build(
                msg = report,
                to = listOf(PTag(DEVELOPER_HEX_KEY)),
                createdAt = TimeUtils.now(),
            ) {
                expiration(TimeUtils.now() + THIRTY_DAYS_IN_SECONDS)
            }

            val wraps = NIP17Factory().createMessageNIP17(template, signer).wraps
            val developerWrapsWithoutSenderSelfCopy = wraps.filter { it.recipientPubKey() == DEVELOPER_HEX_KEY }
            val outbox = developerWrapsWithoutSenderSelfCopy.ifEmpty { wraps }

            coroutineScope {
                outbox
                    .map { wrap -> async { client.publishAndConfirm(wrap, relayList = targetRelays) } }
                    .awaitAll()
                    .any { it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(Citrine.TAG, "Could not send the crash report", e)
            false
        } finally {
            client.disconnect()
            clientScope.cancel()
        }
    }

    /** A throwaway identity for reports the user does not want tied to their npub. */
    fun anonymousSigner(): NostrSigner = NostrSignerInternal(KeyPair())

    internal fun isAllowedDeveloperRelay(url: NormalizedRelayUrl): Boolean = isAllowedRelayUrl(
        url = url,
        isPrivate = relayClient::isPrivateIp,
        isOnion = relayClient::isOnionUrl,
        allowOnion = Settings.useProxy,
    )

    internal fun isAllowedRelayUrl(
        url: NormalizedRelayUrl,
        isPrivate: (String) -> Boolean,
        isOnion: (String) -> Boolean,
        allowOnion: Boolean,
    ): Boolean {
        if (isPrivate(url.url)) return false
        if (!allowOnion && isOnion(url.url)) return false
        return true
    }

    internal fun newestVerifiedEventOfKind(
        events: List<Event>,
        pubKey: String,
        kind: Int,
        verify: (Event) -> Boolean = { it.verify() },
    ): Event? = events
        .asSequence()
        .filter { it.kind == kind && it.pubKey == pubKey && verify(it) }
        .maxByOrNull { it.createdAt }

    internal fun extractDmInboxRelays(
        event: Event,
        isAllowedUrl: (NormalizedRelayUrl) -> Boolean,
        maxRelays: Int = MAX_DM_INBOX_RELAYS,
    ): List<NormalizedRelayUrl> = event.tags
        .asSequence()
        .filter { it.size >= 2 && it[0] == "relay" }
        .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it[1].trim()) }
        .filter(isAllowedUrl)
        .distinct()
        .take(maxRelays)
        .toList()

    internal fun extractNip65Relays(
        event: Event,
        direction: Nip65Direction,
        isAllowedUrl: (NormalizedRelayUrl) -> Boolean,
        maxRelays: Int = MAX_DM_INBOX_RELAYS,
    ): List<NormalizedRelayUrl> = event.tags
        .asSequence()
        .filter { it.size >= 2 && it[0] == "r" }
        .filter { tag ->
            val marker = tag.getOrNull(2)?.trim()?.lowercase().orEmpty()
            when (direction) {
                Nip65Direction.READ -> marker.isEmpty() || marker == "read"
                Nip65Direction.WRITE -> marker.isEmpty() || marker == "write"
            }
        }
        .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it[1].trim()) }
        .filter(isAllowedUrl)
        .distinct()
        .take(maxRelays)
        .toList()

    internal suspend fun resolveDeveloperInboxRelays(
        pubKey: String,
        discoveryRelays: Set<NormalizedRelayUrl>,
        isAllowedUrl: (NormalizedRelayUrl) -> Boolean,
        fetch: suspend (Set<NormalizedRelayUrl>, Filter) -> List<Event>,
        verify: (Event) -> Boolean = { it.verify() },
    ): Set<NormalizedRelayUrl> {
        if (discoveryRelays.isEmpty()) return emptySet()

        val phase1Events = fetch(
            discoveryRelays,
            Filter(
                kinds = listOf(DM_RELAY_LIST_KIND, NIP65_RELAY_LIST_KIND),
                authors = listOf(pubKey),
                limit = 4,
            ),
        )
        val phase1DmRelays = dmInboxRelaysFrom(phase1Events, pubKey, isAllowedUrl, verify)
        if (phase1DmRelays.isNotEmpty()) return phase1DmRelays

        val nip65Event = newestVerifiedEventOfKind(phase1Events, pubKey, NIP65_RELAY_LIST_KIND, verify)
            ?: return emptySet()
        val phase2Relays = extractNip65Relays(nip65Event, Nip65Direction.WRITE, isAllowedUrl).toSet() - discoveryRelays
        val phase2DmRelays = if (phase2Relays.isNotEmpty()) {
            dmInboxRelaysFrom(
                fetch(
                    phase2Relays,
                    Filter(
                        kinds = listOf(DM_RELAY_LIST_KIND),
                        authors = listOf(pubKey),
                        limit = 2,
                    ),
                ),
                pubKey,
                isAllowedUrl,
                verify,
            )
        } else {
            emptySet()
        }
        return phase2DmRelays.ifEmpty {
            extractNip65Relays(nip65Event, Nip65Direction.READ, isAllowedUrl).toSet()
        }
    }

    private fun dmInboxRelaysFrom(
        events: List<Event>,
        pubKey: String,
        isAllowedUrl: (NormalizedRelayUrl) -> Boolean,
        verify: (Event) -> Boolean,
    ): Set<NormalizedRelayUrl> = newestVerifiedEventOfKind(events, pubKey, DM_RELAY_LIST_KIND, verify)
        ?.let { extractDmInboxRelays(it, isAllowedUrl) }
        .orEmpty()
        .toSet()

    private suspend fun fetchFromRelays(
        client: NostrClient,
        relays: Set<NormalizedRelayUrl>,
        filter: Filter,
        timeoutMs: Long,
    ): List<Event> = coroutineScope {
        relays.map { relay ->
            async {
                try {
                    withTimeoutOrNull(timeoutMs) {
                        client.fetchAll(newSubId(), mapOf(relay to listOf(filter)), timeoutMs)
                    }.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }
}
