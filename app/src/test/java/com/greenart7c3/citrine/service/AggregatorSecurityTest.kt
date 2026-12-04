package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.relays.AppRelayClient
import com.greenart7c3.citrine.server.Settings
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AggregatorSecurityTest {
    private val scope = CoroutineScope(Job())
    private var savedExtra: Set<String> = emptySet()
    private var savedSource: Set<String> = emptySet()
    private var savedIndexers: Set<String> = emptySet()

    @Before
    fun setUp() {
        savedExtra = Settings.relayAggregatorExtraRelays
        savedSource = Settings.relayAggregatorSourceRelays
        savedIndexers = Settings.relayAggregatorIndexerRelays
        Settings.relayAggregatorExtraRelays = setOf("wss://owner-extra.example/")
        Settings.relayAggregatorSourceRelays = setOf("wss://owner-source.example/")
        Settings.relayAggregatorIndexerRelays = setOf("wss://owner-indexer.example/")
    }

    @After
    fun tearDown() {
        Settings.relayAggregatorExtraRelays = savedExtra
        Settings.relayAggregatorSourceRelays = savedSource
        Settings.relayAggregatorIndexerRelays = savedIndexers
        scope.cancel()
    }

    @Test
    fun relayAuthTrustsOnlyOwnerConfiguredOrOwnerNip65Relays() {
        val auth = AggregatorRelayAuth()
        auth.updateTrustedRelays(listOf("wss://owner-nip65.example/"))

        assertTrue(auth.isTrustedAuthRelay("wss://owner-nip65.example"))
        assertTrue(auth.isTrustedAuthRelay("wss://owner-extra.example/"))
        assertTrue(auth.isTrustedAuthRelay("wss://owner-source.example/"))
        assertTrue(auth.isTrustedAuthRelay("wss://owner-indexer.example/"))
        assertFalse(auth.isTrustedAuthRelay("wss://stranger-followed.example/"))

        auth.destroy()
        assertFalse(auth.isTrustedAuthRelay("wss://owner-nip65.example/"))
    }

    @Test
    fun aggregatorFetcherRequiresMatchingKindPubkeyAndValidSignature() {
        val targetPub = "a".repeat(64)
        val otherPub = "b".repeat(64)
        val good = Event("1".repeat(64), targetPub, 100L, 10000, emptyArray(), "", "0".repeat(128))
        val wrongAuthor = Event("2".repeat(64), otherPub, 100L, 10000, emptyArray(), "", "0".repeat(128))
        val wrongKind = Event("3".repeat(64), targetPub, 100L, 1, emptyArray(), "", "0".repeat(128))

        val strictFetcher = AggregatorFetcher(AppRelayClient(scope)) { it.id == good.id }
        assertTrue(strictFetcher.isVerifiedMatch(good, 10000, targetPub))
        assertFalse(strictFetcher.isVerifiedMatch(wrongAuthor, 10000, targetPub))
        assertFalse(strictFetcher.isVerifiedMatch(wrongKind, 10000, targetPub))

        val rejectingFetcher = AggregatorFetcher(AppRelayClient(scope)) { false }
        assertFalse(rejectingFetcher.isVerifiedMatch(good, 10000, targetPub))
    }
}
