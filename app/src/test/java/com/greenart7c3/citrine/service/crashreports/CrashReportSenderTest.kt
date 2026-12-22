package com.greenart7c3.citrine.service.crashreports

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReportSenderTest {
    private val pubKey = "a".repeat(64)
    private val otherPubKey = "b".repeat(64)

    private fun relay(url: String): NormalizedRelayUrl = RelayUrlNormalizer.normalize(url)

    private fun makeEvent(
        idChar: Char,
        kind: Int,
        createdAt: Long,
        tags: Array<Array<String>>,
        author: String = pubKey,
    ): Event = Event(
        id = idChar.toString().repeat(64),
        pubKey = author,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = "",
        sig = "0".repeat(128),
    )

    private fun isPrivate(url: String): Boolean = url.contains("127.0.0.1") || url.contains("192.168.")

    private fun isOnion(url: String): Boolean = url.contains(".onion")

    private fun allowPublic(url: NormalizedRelayUrl): Boolean = CrashReportSender.isAllowedRelayUrl(
        url = url,
        isPrivate = ::isPrivate,
        isOnion = ::isOnion,
        allowOnion = false,
    )

    @Test
    fun `picks newest verified kind 10050 event over stale forged or wrong-author copies`() = runBlocking {
        val older = makeEvent(
            idChar = '1',
            kind = CrashReportSender.DM_RELAY_LIST_KIND,
            createdAt = 100,
            tags = arrayOf(arrayOf("relay", "wss://old.example.com")),
        )
        val newer = makeEvent(
            idChar = '2',
            kind = CrashReportSender.DM_RELAY_LIST_KIND,
            createdAt = 200,
            tags = arrayOf(
                arrayOf("relay", "wss://inbox1.example.com"),
                arrayOf("relay", "wss://inbox2.example.com"),
                arrayOf("relay", "wss://inbox1.example.com/"),
            ),
        )
        val forged = makeEvent(
            idChar = '3',
            kind = CrashReportSender.DM_RELAY_LIST_KIND,
            createdAt = 300,
            tags = arrayOf(arrayOf("relay", "wss://forged.example.com")),
        )
        val wrongAuthor = makeEvent(
            idChar = '4',
            kind = CrashReportSender.DM_RELAY_LIST_KIND,
            createdAt = 400,
            tags = arrayOf(arrayOf("relay", "wss://other.example.com")),
            author = otherPubKey,
        )

        val resolved = CrashReportSender.resolveDeveloperInboxRelays(
            pubKey = pubKey,
            discoveryRelays = setOf(relay("wss://indexer.example.com")),
            isAllowedUrl = ::allowPublic,
            fetch = { _, _ -> listOf(older, forged, wrongAuthor, newer) },
            verify = { it.id != forged.id },
        )

        assertEquals(
            setOf(relay("wss://inbox1.example.com"), relay("wss://inbox2.example.com")),
            resolved,
        )
    }

    @Test
    fun `queries unqueried NIP-65 write relays in phase 2 when phase 1 lacks kind 10050`() = runBlocking {
        val indexer = relay("wss://indexer.example.com")
        val writeRelay = relay("wss://write.example.com")
        val nip65 = makeEvent(
            idChar = '1',
            kind = CrashReportSender.NIP65_RELAY_LIST_KIND,
            createdAt = 150,
            tags = arrayOf(
                arrayOf("r", indexer.url, "write"),
                arrayOf("r", writeRelay.url, "write"),
                arrayOf("r", "wss://read.example.com", "read"),
            ),
        )
        val dmList = makeEvent(
            idChar = '2',
            kind = CrashReportSender.DM_RELAY_LIST_KIND,
            createdAt = 200,
            tags = arrayOf(arrayOf("relay", "wss://dm.example.com")),
        )
        val fetched = mutableListOf<Pair<Set<NormalizedRelayUrl>, Filter>>()

        val resolved = CrashReportSender.resolveDeveloperInboxRelays(
            pubKey = pubKey,
            discoveryRelays = setOf(indexer),
            isAllowedUrl = ::allowPublic,
            fetch = { relays, filter ->
                fetched += relays to filter
                if (relays == setOf(indexer)) listOf(nip65) else listOf(dmList)
            },
            verify = { true },
        )

        assertEquals(setOf(relay("wss://dm.example.com")), resolved)
        assertEquals(2, fetched.size)
        assertEquals(setOf(writeRelay), fetched[1].first)
        assertEquals(listOf(CrashReportSender.DM_RELAY_LIST_KIND), fetched[1].second.kinds)
    }

    @Test
    fun `falls back to NIP-65 read relays when no kind 10050 exists`() = runBlocking {
        val indexer = relay("wss://indexer.example.com")
        val nip65 = makeEvent(
            idChar = '1',
            kind = CrashReportSender.NIP65_RELAY_LIST_KIND,
            createdAt = 150,
            tags = arrayOf(
                arrayOf("r", "wss://read.example.com", "read"),
                arrayOf("r", "wss://both.example.com"),
                arrayOf("r", "wss://write.example.com", "write"),
            ),
        )

        val resolved = CrashReportSender.resolveDeveloperInboxRelays(
            pubKey = pubKey,
            discoveryRelays = setOf(indexer),
            isAllowedUrl = ::allowPublic,
            fetch = { relays, _ ->
                if (relays == setOf(indexer)) listOf(nip65) else emptyList()
            },
            verify = { true },
        )

        assertEquals(
            setOf(relay("wss://read.example.com"), relay("wss://both.example.com")),
            resolved,
        )
    }

    @Test
    fun `filters private and disallowed onion hosts and caps extracted relays`() = runBlocking {
        assertTrue(CrashReportSender.isAllowedRelayUrl(relay("wss://inbox.example.com"), ::isPrivate, ::isOnion, allowOnion = false))
        assertFalse(CrashReportSender.isAllowedRelayUrl(relay("ws://127.0.0.1:4869"), ::isPrivate, ::isOnion, allowOnion = true))
        assertFalse(CrashReportSender.isAllowedRelayUrl(relay("ws://192.168.1.2:4869"), ::isPrivate, ::isOnion, allowOnion = true))
        assertFalse(CrashReportSender.isAllowedRelayUrl(relay("ws://example.onion"), ::isPrivate, ::isOnion, allowOnion = false))
        assertTrue(CrashReportSender.isAllowedRelayUrl(relay("ws://example.onion"), ::isPrivate, ::isOnion, allowOnion = true))

        val tags = arrayOf(
            arrayOf("relay", "ws://127.0.0.1:4869"),
            arrayOf("relay", "ws://example.onion"),
        ) + (1..10).map { arrayOf("relay", "wss://r$it.example.com") }.toTypedArray()
        val dmList = makeEvent(idChar = '1', kind = CrashReportSender.DM_RELAY_LIST_KIND, createdAt = 100, tags = tags)

        val extracted = CrashReportSender.extractDmInboxRelays(dmList, ::allowPublic)
        assertEquals(CrashReportSender.MAX_DM_INBOX_RELAYS, extracted.size)
        assertEquals((1..CrashReportSender.MAX_DM_INBOX_RELAYS).map { relay("wss://r$it.example.com") }, extracted)
    }

    @Test
    fun `returns empty when discovery relays are empty or unreachable and respects verify`() = runBlocking {
        assertTrue(
            CrashReportSender.resolveDeveloperInboxRelays(
                pubKey = pubKey,
                discoveryRelays = emptySet(),
                isAllowedUrl = ::allowPublic,
                fetch = { _, _ -> error("must not fetch") },
                verify = { true },
            ).isEmpty(),
        )
        assertTrue(
            CrashReportSender.resolveDeveloperInboxRelays(
                pubKey = pubKey,
                discoveryRelays = setOf(relay("wss://indexer.example.com")),
                isAllowedUrl = ::allowPublic,
                fetch = { _, _ -> emptyList() },
                verify = { true },
            ).isEmpty(),
        )
        val event = makeEvent(idChar = '1', kind = CrashReportSender.DM_RELAY_LIST_KIND, createdAt = 10, tags = emptyArray())
        assertNotNull(CrashReportSender.newestVerifiedEventOfKind(listOf(event), pubKey, CrashReportSender.DM_RELAY_LIST_KIND) { true })
        assertNull(CrashReportSender.newestVerifiedEventOfKind(listOf(event), pubKey, CrashReportSender.DM_RELAY_LIST_KIND) { false })
    }
}
