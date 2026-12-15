package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.relays.AppRelayClient
import com.greenart7c3.citrine.server.Settings
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NsiteBlobDownloaderTest {
    private val scope = CoroutineScope(Job())
    private val relayClient = AppRelayClient(scope)
    private var savedUseProxy = false
    private var savedProxyAllUrls = false

    @Before
    fun saveSettings() {
        savedUseProxy = Settings.useProxy
        savedProxyAllUrls = Settings.proxyAllUrls
        Settings.useProxy = false
        Settings.proxyAllUrls = false
    }

    @After
    fun restoreSettings() {
        Settings.useProxy = savedUseProxy
        Settings.proxyAllUrls = savedProxyAllUrls
        scope.cancel()
    }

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

    @Test
    fun executeCancellableInterruptsBlockedCallImmediatelyOnCancel() {
        runBlocking {
            val enteredExecute = CountDownLatch(1)
            val cancelledLatch = CountDownLatch(1)
            val cancelled = AtomicBoolean(false)
            val delegate = OkHttpClient().newCall(Request.Builder().url("https://example.com/blob").build())
            val blockingCall = object : Call by delegate {
                override fun execute(): Response {
                    enteredExecute.countDown()
                    cancelledLatch.await(5, TimeUnit.SECONDS)
                    throw IOException("Canceled")
                }

                override fun cancel() {
                    cancelled.set(true)
                    cancelledLatch.countDown()
                }
            }

            var capturedError: Throwable? = null
            val job = launch(Dispatchers.IO) {
                capturedError = NsiteBlobDownloader.executeCancellable(blockingCall) { true }.exceptionOrNull()
            }
            assertTrue(enteredExecute.await(2, TimeUnit.SECONDS))
            val cancelStart = System.currentTimeMillis()
            job.cancel()
            job.join()
            val cancelElapsed = System.currentTimeMillis() - cancelStart

            assertTrue("Expected OkHttp call.cancel() to be invoked", cancelled.get())
            assertTrue("Expected fast cancellation, took ${cancelElapsed}ms", cancelElapsed < 1_000L)
            assertTrue(
                "Expected CancellationException or null if cancelled before assignment, got $capturedError",
                capturedError == null || capturedError is CancellationException,
            )
        }
    }

    @Test
    fun fetchBlobFollowingRedirectsDownloadsFromRedirectTargetAndVerifiesHash() {
        runBlocking {
            val payload = "console.log('nostrface');".toByteArray()
            val sha256 = sha256Hex(payload)
            val tmpFile = Files.createTempFile("nsite-redirect-ok", ".js").toFile()
            val requestedUrls = mutableListOf<HttpUrl>()
            try {
                val initialUrl = "https://blossom.primal.net/$sha256".toHttpUrl()
                val cdnUrl = "https://r2a.primal.net/uploads2/$sha256.bin"
                val ok = NsiteBlobDownloader.fetchBlobFollowingRedirects(
                    initialUrl = initialUrl,
                    sha256 = sha256,
                    outFile = tmpFile,
                    relayClient = relayClient,
                ) { url, _ ->
                    requestedUrls.add(url)
                    if (url == initialUrl) {
                        fakeCall(redirectResponse(url, 302, cdnUrl))
                    } else {
                        fakeCall(okResponse(url, payload))
                    }
                }

                assertTrue(ok)
                assertEquals(listOf(initialUrl, cdnUrl.toHttpUrl()), requestedUrls)
                assertEquals("console.log('nostrface');", tmpFile.readText())
            } finally {
                tmpFile.delete()
            }
        }
    }

    @Test
    fun fetchBlobFollowingRedirectsResolvesRelativeLocations() {
        runBlocking {
            val payload = "relative-redirect".toByteArray()
            val sha256 = sha256Hex(payload)
            val tmpFile = Files.createTempFile("nsite-redirect-rel", ".bin").toFile()
            val requestedUrls = mutableListOf<HttpUrl>()
            try {
                val initialUrl = "https://blossom.example/$sha256".toHttpUrl()
                val ok = NsiteBlobDownloader.fetchBlobFollowingRedirects(
                    initialUrl = initialUrl,
                    sha256 = sha256,
                    outFile = tmpFile,
                    relayClient = relayClient,
                ) { url, _ ->
                    requestedUrls.add(url)
                    if (url == initialUrl) {
                        fakeCall(redirectResponse(url, 307, "/cdn/$sha256"))
                    } else {
                        fakeCall(okResponse(url, payload))
                    }
                }

                assertTrue(ok)
                assertEquals(listOf(initialUrl, "https://blossom.example/cdn/$sha256".toHttpUrl()), requestedUrls)
                assertEquals("relative-redirect", tmpFile.readText())
            } finally {
                tmpFile.delete()
            }
        }
    }

    @Test
    fun fetchBlobFollowingRedirectsBlocksPrivateIpHttpDowngradeAndUnproxiedOnion() {
        val current = "https://blossom.example/abc".toHttpUrl()

        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://127.0.0.1/secret", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://127.0.0.1:4869/leak?a=|", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://127.0.0.1:4869/leak#a b", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://a_b.localhost:4869/x", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://localhost.:4869/x", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://169.254.169.254/latest", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://localhost:4869/x", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "http://r2a.primal.net/abc", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://hidden.onion/abc", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://hidden.onion./abc", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, "https://hidden.onion/abc?a=|", relayClient))
        assertNull(NsiteBlobDownloader.resolveValidatedRedirectUrl(current, null, relayClient))

        runBlocking {
            val tmpFile = Files.createTempFile("nsite-redirect-blocked", ".bin").toFile()
            val requestedUrls = mutableListOf<HttpUrl>()
            try {
                val ok = NsiteBlobDownloader.fetchBlobFollowingRedirects(
                    initialUrl = current,
                    sha256 = "abc",
                    outFile = tmpFile,
                    relayClient = relayClient,
                ) { url, _ ->
                    requestedUrls.add(url)
                    fakeCall(redirectResponse(url, 302, "https://127.0.0.1:4869/leak"))
                }

                assertFalse(ok)
                assertEquals(listOf(current), requestedUrls)
            } finally {
                tmpFile.delete()
            }
        }
    }

    @Test
    fun fetchBlobFollowingRedirectsPreservesAndUpgradesProxyRouting() {
        Settings.useProxy = true
        Settings.proxyAllUrls = false

        runBlocking {
            val payload = "proxied-blob".toByteArray()
            val sha256 = sha256Hex(payload)
            val tmpFile = Files.createTempFile("nsite-redirect-proxy", ".bin").toFile()
            try {
                val onionStart = "https://blossom.onion/$sha256".toHttpUrl()
                val clearnetCdn = "https://cdn.example/$sha256"
                val onionHopProxyFlags = mutableListOf<Boolean>()
                val onionOk = NsiteBlobDownloader.fetchBlobFollowingRedirects(
                    initialUrl = onionStart,
                    sha256 = sha256,
                    outFile = tmpFile,
                    relayClient = relayClient,
                ) { url, useProxy ->
                    onionHopProxyFlags.add(useProxy)
                    if (url == onionStart) {
                        fakeCall(redirectResponse(url, 302, clearnetCdn))
                    } else {
                        fakeCall(okResponse(url, payload))
                    }
                }
                assertTrue(onionOk)
                assertEquals(listOf(true, true), onionHopProxyFlags)

                val clearnetStart = "https://blossom.example/$sha256".toHttpUrl()
                val onionCdn = "https://cdn.onion/$sha256"
                val upgradeProxyFlags = mutableListOf<Boolean>()
                val upgradeOk = NsiteBlobDownloader.fetchBlobFollowingRedirects(
                    initialUrl = clearnetStart,
                    sha256 = sha256,
                    outFile = tmpFile,
                    relayClient = relayClient,
                ) { url, useProxy ->
                    upgradeProxyFlags.add(useProxy)
                    if (url == clearnetStart) {
                        fakeCall(redirectResponse(url, 302, onionCdn))
                    } else {
                        fakeCall(okResponse(url, payload))
                    }
                }
                assertTrue(upgradeOk)
                assertEquals(listOf(false, true), upgradeProxyFlags)
            } finally {
                tmpFile.delete()
            }
        }
    }

    @Test
    fun fetchBlobFollowingRedirectsStopsAfterMaxRedirects() {
        runBlocking {
            val tmpFile = Files.createTempFile("nsite-redirect-loop", ".bin").toFile()
            val attempts = AtomicInteger(0)
            try {
                val start = "https://blossom.example/loop".toHttpUrl()
                val ok = NsiteBlobDownloader.fetchBlobFollowingRedirects(
                    initialUrl = start,
                    sha256 = "deadbeef",
                    outFile = tmpFile,
                    relayClient = relayClient,
                ) { url, _ ->
                    val hop = attempts.incrementAndGet()
                    fakeCall(redirectResponse(url, 302, "https://blossom.example/loop$hop"))
                }

                assertFalse(ok)
                assertEquals(6, attempts.get())
            } finally {
                tmpFile.delete()
            }
        }
    }

    @Test
    fun fetchBlobFollowingRedirectsBlocksDisallowedInitialUrlsBeforeNetworkCall() {
        runBlocking {
            val tmpFile = Files.createTempFile("nsite-initial-blocked", ".bin").toFile()
            val calls = AtomicInteger(0)
            try {
                val blockedTargets = listOf(
                    "https://attacker.onion/abc".toHttpUrl(),
                    "https://127.0.0.1:4869/abc".toHttpUrl(),
                    "http://blossom.example/abc".toHttpUrl(),
                )
                for (target in blockedTargets) {
                    val ok = NsiteBlobDownloader.fetchBlobFollowingRedirects(
                        initialUrl = target,
                        sha256 = "abc",
                        outFile = tmpFile,
                        relayClient = relayClient,
                    ) { url, _ ->
                        calls.incrementAndGet()
                        fakeCall(okResponse(url, ByteArray(0)))
                    }
                    assertFalse(ok)
                }
                assertEquals(0, calls.get())
            } finally {
                tmpFile.delete()
            }
        }
    }

    @Test
    fun publicOnlyDnsRejectsPrivateAndMulticastAddressesAndAllowsPublic() {
        val publicAddr = InetAddress.getByAddress("public.example", byteArrayOf(1, 1, 1, 1))
        val loopbackAddr = InetAddress.getByAddress("rebind.example", byteArrayOf(127, 0, 0, 1))
        val metadataAddr = InetAddress.getByAddress("meta.example", byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()))
        val ipv6Loopback = InetAddress.getByName("::1")
        val multicastAddr = InetAddress.getByAddress("mcast.example", byteArrayOf(224.toByte(), 0, 0, 1))

        val allowedDns = NsiteBlobDownloader.publicOnlyDns(relayClient, Dns { listOf(publicAddr) })
        assertEquals(listOf(publicAddr), allowedDns.lookup("public.example"))

        for (blocked in listOf(loopbackAddr, metadataAddr, ipv6Loopback, multicastAddr)) {
            val blockedDns = NsiteBlobDownloader.publicOnlyDns(relayClient, Dns { listOf(publicAddr, blocked) })
            val threw = try {
                blockedDns.lookup("evil.example")
                false
            } catch (_: UnknownHostException) {
                true
            }
            assertTrue("Expected UnknownHostException for ${blocked.hostAddress}", threw)
        }
    }

    private fun fakeCall(response: Response): Call {
        val delegate = OkHttpClient().newCall(response.request)
        return object : Call by delegate {
            override fun execute(): Response = response
        }
    }

    private fun redirectResponse(url: HttpUrl, code: Int, location: String): Response = Response.Builder()
        .request(Request.Builder().url(url).get().build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Redirect")
        .header("Location", location)
        .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
        .build()

    private fun okResponse(url: HttpUrl, body: ByteArray): Response = Response.Builder()
        .request(Request.Builder().url(url).get().build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/octet-stream".toMediaType()))
        .build()

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
}
