package com.greenart7c3.citrine.server

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.utils.TimeUtils
import io.ktor.utils.io.ByteReadChannel
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class Nip86SecurityTest {
    private var savedHost = ""
    private var savedPort = 0

    @Before
    fun setUp() {
        savedHost = Settings.host
        savedPort = Settings.port
        Settings.host = "127.0.0.1"
        Settings.port = 4869
        Nip86Handler.clearReplayCacheForTests()
    }

    @After
    fun tearDown() {
        Settings.host = savedHost
        Settings.port = savedPort
        Nip86Handler.clearReplayCacheForTests()
    }

    @Test
    fun readBodyBoundedRejectsOversizedPayload() = runBlocking {
        val small = "hello".toByteArray()
        assertArrayEquals(small, Nip86Handler.readBodyBounded(ByteReadChannel(small), maxBytes = 16))
        assertNull(Nip86Handler.readBodyBounded(ByteReadChannel(ByteArray(32)), maxBytes = 16))
    }

    @Test
    fun verifyNip98RejectsReplayedEventId() {
        val body = """{"method":"supportedmethods","params":[]}""".toByteArray()
        val payloadHash = MessageDigest.getInstance("SHA-256").digest(body)
            .joinToString("") { "%02x".format(it) }
        val ownerPub = "a".repeat(64)
        val event = Event(
            id = "9".repeat(64),
            pubKey = ownerPub,
            createdAt = TimeUtils.now(),
            kind = 27235,
            tags = arrayOf(
                arrayOf("u", "http://127.0.0.1:4869/"),
                arrayOf("method", "POST"),
                arrayOf("payload", payloadHash),
            ),
            content = "",
            sig = "f".repeat(128),
        )
        val header = "Nostr " + Base64.getEncoder().encodeToString(event.toJson().toByteArray())

        assertEquals(ownerPub, Nip86Handler.verifyNip98(header, "POST", "http://127.0.0.1:4869/", body) { true })
        assertNull(Nip86Handler.verifyNip98(header, "POST", "http://127.0.0.1:4869/", body) { true })
    }

    @Test
    fun hostAuthorityValidationRejectsForeignHostHeader() {
        assertFalse(RelayHostValidator.matchesAuthority("foreign-relay.example", 9999))
        assertTrue(RelayHostValidator.matchesAuthority("127.0.0.1", 4869))
    }

    @Test
    fun ipBlockCanonicalizesIpv6AndIpv4MappedAddresses() {
        val blocked = mapOf(
            RelayHostValidator.canonicalizeIp("::1")!! to "test",
            RelayHostValidator.canonicalizeIp("::ffff:192.168.1.5")!! to "mapped",
            RelayHostValidator.canonicalizeIp("FE80::1%wlan0")!! to "link-local",
        )
        assertTrue(RelayHostValidator.isBlockedIp("0:0:0:0:0:0:0:1", blocked))
        assertTrue(RelayHostValidator.isBlockedIp("[::1]", blocked))
        assertTrue(RelayHostValidator.isBlockedIp("192.168.1.5", blocked))
        assertTrue(RelayHostValidator.isBlockedIp("fe80:0:0:0:0:0:0:1%eth0", blocked))
        assertFalse(RelayHostValidator.isBlockedIp("192.168.1.6", blocked))
        assertNull(RelayHostValidator.canonicalizeIp("attacker.example"))
        assertNull(RelayHostValidator.canonicalizeIp("256.0.0.1"))
    }
}
