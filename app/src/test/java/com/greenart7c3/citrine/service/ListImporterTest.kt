package com.greenart7c3.citrine.service

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import com.vitorpamplona.quartz.utils.Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListImporterTest {
    private val hexA = "a".repeat(64)
    private val hexB = "b".repeat(64)
    private val hexC = "c".repeat(64)

    private fun fakeEvent(
        id: String,
        kind: Int,
        createdAt: Long,
        tags: Array<Array<String>>,
        content: String = "",
    ) = Event(
        id = id,
        pubKey = hexA,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content,
        sig = "0".repeat(128),
    )

    @Test
    fun newestOfKindSelectsEventWithHighestCreatedAtMatchingKind() {
        val olderFollow = fakeEvent(id = "1".repeat(64), kind = 3, createdAt = 100L, tags = emptyArray())
        val newerFollow = fakeEvent(id = "2".repeat(64), kind = 3, createdAt = 250L, tags = emptyArray())
        val newerMute = fakeEvent(id = "3".repeat(64), kind = 10000, createdAt = 500L, tags = emptyArray())

        assertEquals(newerFollow.id, ListImporter.newestOfKind(listOf(olderFollow, newerMute, newerFollow), 3)?.id)
        assertEquals(newerMute.id, ListImporter.newestOfKind(listOf(olderFollow, newerMute, newerFollow), 10000)?.id)
        assertNull(ListImporter.newestOfKind(listOf(olderFollow, newerMute), 10002))
    }

    @Test
    fun deduplicateByDTagKeepsNewestEventPerIdentifier() {
        val older = fakeEvent(
            id = "1".repeat(64),
            kind = 30000,
            createdAt = 100L,
            tags = arrayOf(arrayOf("d", "friends"), arrayOf("p", hexB)),
        )
        val newer = fakeEvent(
            id = "2".repeat(64),
            kind = 30000,
            createdAt = 200L,
            tags = arrayOf(arrayOf("d", "friends"), arrayOf("p", hexC)),
        )
        val other = fakeEvent(
            id = "3".repeat(64),
            kind = 30000,
            createdAt = 150L,
            tags = arrayOf(arrayOf("d", "devs"), arrayOf("p", hexB)),
        )
        val missingD = fakeEvent(
            id = "4".repeat(64),
            kind = 30000,
            createdAt = 300L,
            tags = arrayOf(arrayOf("p", hexB)),
        )

        val deduped = ListImporter.deduplicateByDTag(listOf(older, other, newer, missingD))

        assertEquals(listOf(newer.id, other.id), deduped.map { it.id })
    }

    @Test
    fun extractNip65RelaysPrioritizesWriteAndUnmarkedRelaysOverReadOnlyRelays() {
        val readTags = (1..10).map { i -> arrayOf("r", "wss://read$i.example.com", "read") }
        val writeTags = listOf(
            arrayOf("r", "wss://write.example.com", "write"),
            arrayOf("r", "wss://both.example.com"),
            arrayOf("r", "wss://both.example.com/"),
            arrayOf("r", ""),
            arrayOf("p", hexB),
        )
        val relayList = fakeEvent(
            id = "5".repeat(64),
            kind = 10002,
            createdAt = 100L,
            tags = (readTags + writeTags).toTypedArray(),
        )

        val relays = ListImporter.extractNip65Relays(relayList)

        assertEquals(10, relays.size)
        assertEquals("wss://write.example.com/", relays[0].url)
        assertEquals("wss://both.example.com/", relays[1].url)
        assertEquals("wss://read1.example.com/", relays[2].url)
        assertEquals("wss://read8.example.com/", relays[9].url)
    }

    @Test
    fun parsePubkeysFromPlaintextExtractsValidKeysAndIgnoresMalformedEntries() {
        val npubC = Hex.decode(hexC).toNpub()
        val json = """[["p","$hexB"],["p","${hexB.uppercase()}"],["p","$npubC"],["p","not-a-key"],["e","$hexA"]]"""

        val parsed = ListImporter.parsePubkeysFromPlaintext(json)

        assertEquals(listOf(hexB, hexC), parsed)
        assertTrue(ListImporter.parsePubkeysFromPlaintext("not valid json").isEmpty())
    }

    @Test
    fun isEncryptedListContentSkipsBlankNullAndPlaintextJson() {
        assertFalse(ListImporter.isEncryptedListContent(""))
        assertFalse(ListImporter.isEncryptedListContent("   "))
        assertFalse(ListImporter.isEncryptedListContent("null"))
        assertFalse(ListImporter.isEncryptedListContent("  NULL  "))
        assertFalse(ListImporter.isEncryptedListContent("[]"))
        assertFalse(ListImporter.isEncryptedListContent("""[["p","$hexB"]]"""))
        assertFalse(ListImporter.isEncryptedListContent("""{"wss://relay.damus.io":{"read":true,"write":true}}"""))
        assertFalse(ListImporter.isEncryptedListContent("""  {"wss://nos.lol":{}}"""))
        assertTrue(ListImporter.isEncryptedListContent("A1b2c3encryptedNip44Payload=="))
        assertTrue(ListImporter.isEncryptedListContent("ciphertext?iv=abcdef"))
    }
}
