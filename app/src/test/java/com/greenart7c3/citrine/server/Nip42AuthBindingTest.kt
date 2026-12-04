package com.greenart7c3.citrine.server

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class Nip42AuthBindingTest {
    private var savedHost = ""
    private var savedPort = 0

    @Before
    fun setUp() {
        savedHost = Settings.host
        savedPort = Settings.port
        Settings.host = "127.0.0.1"
        Settings.port = 4869
    }

    @After
    fun tearDown() {
        Settings.host = savedHost
        Settings.port = savedPort
    }

    @Test
    fun rejectsUnrelatedRelayUrlAndWrongPort() {
        assertFalse(RelayHostValidator.matchesLocalRelay("wss://unrelated.example/"))
        assertFalse(RelayHostValidator.matchesLocalRelay("ws://127.0.0.1:9999/"))
        assertFalse(RelayHostValidator.matchesLocalRelay("ws://otherhiddenservice.onion/", onionHostname = "mine.onion"))
    }

    @Test
    fun acceptsLoopbackAndActiveOnionRelayUrl() {
        assertTrue(RelayHostValidator.matchesLocalRelay("ws://127.0.0.1:4869/"))
        assertTrue(RelayHostValidator.matchesLocalRelay("ws://localhost:4869/"))
        assertTrue(RelayHostValidator.matchesLocalRelay("ws://mine.onion/", onionHostname = "mine.onion"))
        assertTrue(RelayHostValidator.matchesLocalRelay("ws://mine.onion:80/", onionHostname = "mine.onion"))
    }
}
