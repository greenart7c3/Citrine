package com.greenart7c3.citrine.service

import com.vitorpamplona.quartz.nip01Core.core.Event
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NsiteManagerSecurityTest {
    private val authorPub = "a".repeat(64)
    private val attackerPub = "b".repeat(64)

    private fun manifest(pubkey: String, kind: Int, dTag: String? = null, createdAt: Long = 1_700_000_000L): Event = Event(
        id = "1".repeat(64),
        pubKey = pubkey,
        createdAt = createdAt,
        kind = kind,
        tags = if (dTag != null) arrayOf(arrayOf("d", dTag)) else emptyArray(),
        content = "",
        sig = "2".repeat(128),
    )

    @Test
    fun selectNewestValidManifestFallsBackToCachedAndPrefersNewer() {
        val older = manifest(authorPub, NsiteManager.KIND_NAMED_SITE, dTag = "grimoire", createdAt = 1_700_000_000L)
        val newer = manifest(authorPub, NsiteManager.KIND_NAMED_SITE, dTag = "grimoire", createdAt = 1_700_000_100L)
        val spoofed = manifest(attackerPub, NsiteManager.KIND_NAMED_SITE, dTag = "grimoire", createdAt = 1_700_000_200L)

        assertEquals(older, selectNewestValidManifest(null, older, authorPub, NsiteManager.KIND_NAMED_SITE, "grimoire") { true })
        assertEquals(newer, selectNewestValidManifest(newer, older, authorPub, NsiteManager.KIND_NAMED_SITE, "grimoire") { true })
        assertEquals(newer, selectNewestValidManifest(older, newer, authorPub, NsiteManager.KIND_NAMED_SITE, "grimoire") { true })
        assertEquals(older, selectNewestValidManifest(spoofed, older, authorPub, NsiteManager.KIND_NAMED_SITE, "grimoire") { true })
        assertNull(selectNewestValidManifest(spoofed, null, authorPub, NsiteManager.KIND_NAMED_SITE, "grimoire") { true })
    }

    @Test
    fun matchesExpectedManifestRejectsUnverifiedOrMismatchedEvents() {
        val validNamed = manifest(authorPub, NsiteManager.KIND_NAMED_SITE, dTag = "blog")

        assertTrue(NsiteManager.matchesExpectedManifest(validNamed, authorPub, NsiteManager.KIND_NAMED_SITE, "blog") { true })
        assertFalse(NsiteManager.matchesExpectedManifest(validNamed, authorPub, NsiteManager.KIND_NAMED_SITE, "blog") { false })
        assertFalse(NsiteManager.matchesExpectedManifest(manifest(attackerPub, NsiteManager.KIND_NAMED_SITE, "blog"), authorPub, NsiteManager.KIND_NAMED_SITE, "blog") { true })
        assertFalse(NsiteManager.matchesExpectedManifest(manifest(authorPub, NsiteManager.KIND_ROOT_SITE, "blog"), authorPub, NsiteManager.KIND_NAMED_SITE, "blog") { true })
        assertFalse(NsiteManager.matchesExpectedManifest(manifest(authorPub, NsiteManager.KIND_NAMED_SITE, "other"), authorPub, NsiteManager.KIND_NAMED_SITE, "blog") { true })
    }

    @Test
    fun copyStreamWithLimitAndSha256EnforcesByteBound() {
        val payload = "hello nsite".toByteArray()
        val out = ByteArrayOutputStream()
        val hash = NsiteBlobDownloader.copyStreamWithLimitAndSha256(ByteArrayInputStream(payload), out, maxBytes = 64L)
        assertEquals("a553f1f14e5f347e5525055f04248035828574b686741e581e1268b3826d2c1b".length, hash?.length)
        assertEquals("hello nsite", out.toString(Charsets.UTF_8.name()))

        val oversizedOut = ByteArrayOutputStream()
        val aborted = NsiteBlobDownloader.copyStreamWithLimitAndSha256(ByteArrayInputStream(ByteArray(128)), oversizedOut, maxBytes = 64L)
        assertNull(aborted)
        assertTrue(oversizedOut.size() <= 64)
    }
}
