package com.greenart7c3.citrine.service

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NsiteBlobDownloaderTest {
    @Test
    fun downloadAllWritesFilesAndDeprioritizesFailingServer() {
        runBlocking {
            val tmpDir = Files.createTempDirectory("nsite-dl-test").toFile()
            try {
                val paths = (1..20).map { "/assets/file$it.js" to "hash$it" }
                val servers = listOf("https://dead.example", "https://good.example")
                val deadHits = AtomicInteger(0)
                val goodHits = AtomicInteger(0)
                val lastProgress = AtomicInteger(-1)

                val error = NsiteBlobDownloader.downloadAllWithFetcher(
                    tmpDir = tmpDir,
                    paths = paths,
                    servers = servers,
                    retryDelayMs = 0L,
                    onProgress = { dl, _ -> lastProgress.set(dl) },
                ) { server, sha256, outFile ->
                    if (server == "https://dead.example") {
                        deadHits.incrementAndGet()
                        false
                    } else {
                        goodHits.incrementAndGet()
                        outFile.writeText(sha256)
                        true
                    }
                }

                assertNull(error)
                assertEquals(20, goodHits.get())
                assertTrue("Expected dead server to be deprioritized, got ${deadHits.get()} hits", deadHits.get() < 20)
                assertEquals(20, lastProgress.get())
                assertEquals("hash1", File(tmpDir, "assets/file1.js").readText())
                assertEquals("hash20", File(tmpDir, "assets/file20.js").readText())
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }

    @Test
    fun downloadAllRetriesTransientFailure() {
        runBlocking {
            val tmpDir = Files.createTempDirectory("nsite-retry-test").toFile()
            try {
                val attempts = ConcurrentHashMap<String, AtomicInteger>()
                val error = NsiteBlobDownloader.downloadAllWithFetcher(
                    tmpDir = tmpDir,
                    paths = listOf("/index.html" to "abc"),
                    servers = listOf("https://flaky.example"),
                    retryDelayMs = 0L,
                ) { _, sha256, outFile ->
                    val count = attempts.computeIfAbsent(sha256) { AtomicInteger(0) }.incrementAndGet()
                    if (count == 1) {
                        false
                    } else {
                        outFile.writeText("ok")
                        true
                    }
                }

                assertNull(error)
                assertEquals(2, attempts["abc"]?.get())
                assertEquals("ok", File(tmpDir, "index.html").readText())
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }

    @Test
    fun downloadAllRejectsIllegalPathsAndCleansUpOnPermanentFailure() {
        runBlocking {
            val tmpDir = Files.createTempDirectory("nsite-illegal-test").toFile()
            try {
                val traversalError = NsiteBlobDownloader.downloadAllWithFetcher(
                    tmpDir = tmpDir,
                    paths = listOf("/../escape.txt" to "abc"),
                    servers = listOf("https://good.example"),
                    retryDelayMs = 0L,
                ) { _, _, _ -> true }
                assertNotNull(traversalError)

                val rootPathError = NsiteBlobDownloader.downloadAllWithFetcher(
                    tmpDir = tmpDir,
                    paths = listOf("/" to "abc"),
                    servers = listOf("https://good.example"),
                    retryDelayMs = 0L,
                ) { _, _, _ -> true }
                assertNotNull(rootPathError)

                val permError = NsiteBlobDownloader.downloadAllWithFetcher(
                    tmpDir = tmpDir,
                    paths = listOf("/index.html" to "abc"),
                    servers = listOf("https://dead.example"),
                    retryDelayMs = 0L,
                ) { _, _, _ -> false }
                assertNotNull(permError)
                assertFalse(tmpDir.exists())
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }

    @Test
    fun orderedServersPreservesOrderForTiesAndMovesFailuresLast() {
        val servers = listOf("https://a.example", "https://b.example", "https://c.example")
        val counts = mapOf(
            "https://a.example" to AtomicInteger(3),
            "https://b.example" to AtomicInteger(0),
            "https://c.example" to AtomicInteger(0),
        )
        assertEquals(
            listOf("https://b.example", "https://c.example", "https://a.example"),
            NsiteBlobDownloader.orderedServers(servers, counts),
        )
    }
}
