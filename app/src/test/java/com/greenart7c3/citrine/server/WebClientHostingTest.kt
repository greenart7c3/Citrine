package com.greenart7c3.citrine.server

import android.app.Application
import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.io.File
import java.net.ServerSocket
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebClientHostingTest {
    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun startProxyHarness(hosting: WebClientHosting): Pair<Int, EmbeddedServer<*, *>> {
        val port = freePort()
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = port) {
            routing {
                get("{...}") {
                    hosting.proxyOrNotFound(call)
                }
                get("/") {
                    if (!hosting.proxiedClientSubdomain(call)) {
                        call.respondText(RELAY_FALLBACK_TEXT)
                    }
                }
            }
        }.start(wait = false)
        return port to server
    }

    private suspend fun HttpClient.fetch(port: Int, hostHeader: String, path: String): HttpResponse = get("http://127.0.0.1:$port$path") {
        header(HttpHeaders.Host, hostHeader)
    }

    @Test
    fun normalizesValidWebClientNames() {
        assertEquals("myapp", normalizeWebClientName("myapp"))
        assertEquals("myapp", normalizeWebClientName("MyApp"))
        assertEquals("myapp", normalizeWebClientName("  MyApp  "))
        assertEquals("myapp", normalizeWebClientName("/myapp/"))
        assertEquals("myapp", normalizeWebClientName("MyApp.localhost:4869"))
        assertEquals("myapp", normalizeWebClientName("http://myapp.localhost:4869/"))
        assertEquals("myapp", normalizeWebClientName("http://myapp.localhost#section"))
        assertEquals("myapp", normalizeWebClientName("myapp.localhost#section"))
        assertEquals("myapp", normalizeWebClientName("myapp.localhost:4869#section"))
        assertEquals("myapp", normalizeWebClientName("https://MyApp.LOCALHOST:4869/notes?x=1#top"))
        assertEquals("myapp", normalizeWebClientName("myapp.localhost."))
        assertEquals("my-app-1", normalizeWebClientName("my-app-1"))
        assertEquals("a", normalizeWebClientName("A"))
        val maxLen = "a".repeat(63)
        assertEquals(maxLen, normalizeWebClientName(maxLen))
        assertEquals("/myapp", canonicalWebClientKey("MyApp"))
    }

    @Test
    fun rejectsInvalidWebClientNames() {
        assertNull(normalizeWebClientName(""))
        assertNull(normalizeWebClientName("   "))
        assertNull(normalizeWebClientName("my app"))
        assertNull(normalizeWebClientName("my_app"))
        assertNull(normalizeWebClientName("a.b"))
        assertNull(normalizeWebClientName("-app"))
        assertNull(normalizeWebClientName("app-"))
        assertNull(normalizeWebClientName(".."))
        assertNull(normalizeWebClientName("a".repeat(64)))
        assertNull(normalizeWebClientName("café"))
        assertNull(normalizeWebClientName("http://evil.example/app"))
        assertNull(normalizeWebClientName("myapp:notaport"))
        assertNull(normalizeWebClientName("foo/bar.localhost"))
        assertNull(normalizeWebClientName("foo?bar.localhost"))
        assertNull(normalizeWebClientName("foo#bar.localhost"))
        assertNull(normalizeWebClientName("http://.localhost:4869"))
        assertNull(canonicalWebClientKey("bad_name"))
    }

    @Test
    fun extractsClientNameCaseInsensitivelyAndRejectsInvalidHosts() {
        assertEquals("myapp", extractClientName("myapp.localhost"))
        assertEquals("myapp", extractClientName("MyApp.LOCALHOST:4869"))
        assertEquals("myapp", extractClientName("  myapp.localhost.:4869  "))
        assertEquals("nsite_abc123", extractClientName("nsite_abc123.localhost:4869"))
        assertNull(extractClientName("localhost"))
        assertNull(extractClientName("127.0.0.1:4869"))
        assertNull(extractClientName("example.com"))
        assertNull(extractClientName(".localhost"))
        assertNull(extractClientName(""))
    }

    @Test
    fun parsesWebClientRequestPathsAndRejectsTraversal() {
        assertEquals(ParsedWebClientPath(emptyList(), isSpaRoute = true), parseWebClientRequestPath("/"))
        assertEquals(ParsedWebClientPath(emptyList(), isSpaRoute = true), parseWebClientRequestPath(""))
        assertEquals(
            ParsedWebClientPath(emptyList(), isSpaRoute = true),
            parseWebClientRequestPath("/?relay=ws://127.0.0.1:4869"),
        )
        assertEquals(
            ParsedWebClientPath(listOf("assets", "app.js"), isSpaRoute = false),
            parseWebClientRequestPath("/assets/app.js?v=1#top"),
        )
        assertEquals(
            ParsedWebClientPath(listOf("my file.js"), isSpaRoute = false),
            parseWebClientRequestPath("/my%20file.js"),
        )
        assertEquals(
            ParsedWebClientPath(listOf("c++", "app+1.js"), isSpaRoute = false),
            parseWebClientRequestPath("/c++/app+1.js"),
        )
        assertEquals(
            ParsedWebClientPath(listOf("v1.0", "profile"), isSpaRoute = true),
            parseWebClientRequestPath("/v1.0/profile"),
        )
        assertEquals(
            ParsedWebClientPath(listOf("assets", "missing.css"), isSpaRoute = false),
            parseWebClientRequestPath("/assets/missing.css"),
        )
        assertNull(parseWebClientRequestPath("/../secret"))
        assertNull(parseWebClientRequestPath("/a/%2e%2e/b"))
        assertNull(parseWebClientRequestPath("/a/%2f/b"))
        assertNull(parseWebClientRequestPath("/a/%5c/b"))
        assertNull(parseWebClientRequestPath("/a/./b"))
        assertNull(parseWebClientRequestPath("/a/%00/b"))
        assertNull(parseWebClientRequestPath("/bad%ZZ"))
        assertNull(parseWebClientRequestPath("/bad%2"))
    }

    @Test
    fun hotStartsRoutesServesAndHotStopsManualWebClient() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempDir = createTempDirectory("manual-webapp-test").toFile()
        File(tempDir, "index.html").writeText("<h1>Hello Manual WebApp</h1>")
        File(tempDir, "app.js").writeText("console.log('ok');")
        File(tempDir, "my file.txt").writeText("spaced")
        File(tempDir, "subdir").apply {
            mkdirs()
            File(this, "index.html").writeText("<h2>Subdir</h2>")
        }

        val hosting = WebClientHosting(
            context = context,
            treeResolver = { DocumentFile.fromFile(tempDir) },
        )
        val (port, outerServer) = startProxyHarness(hosting)
        val client = HttpClient(ClientCIO) { expectSuccess = false }
        try {
            val beforeStart = client.fetch(port, "myapp.localhost:$port", "/")
            assertEquals(RELAY_FALLBACK_TEXT, beforeStart.bodyAsText())

            hosting.startWebClientServer("MyApp", "content://mock/tree")

            val rootResp = client.fetch(port, "myapp.localhost:$port", "/")
            assertEquals(HttpStatusCode.OK, rootResp.status)
            assertEquals("<h1>Hello Manual WebApp</h1>", rootResp.bodyAsText())

            val upperHostResp = client.fetch(port, "MyApp.LOCALHOST:$port", "/?relay=ws://127.0.0.1:$port")
            assertEquals(HttpStatusCode.OK, upperHostResp.status)
            assertEquals("<h1>Hello Manual WebApp</h1>", upperHostResp.bodyAsText())

            val queryAssetResp = client.fetch(port, "myapp.localhost:$port", "/app.js?v=1")
            assertEquals(HttpStatusCode.OK, queryAssetResp.status)
            assertEquals("console.log('ok');", queryAssetResp.bodyAsText())

            val subdirResp = client.fetch(port, "myapp.localhost:$port", "/subdir/")
            assertEquals(HttpStatusCode.OK, subdirResp.status)
            assertEquals("<h2>Subdir</h2>", subdirResp.bodyAsText())

            val spaResp = client.fetch(port, "myapp.localhost:$port", "/v1.0/profile")
            assertEquals(HttpStatusCode.OK, spaResp.status)
            assertEquals("<h1>Hello Manual WebApp</h1>", spaResp.bodyAsText())

            val encodedResp = client.fetch(port, "myapp.localhost:$port", "/my%20file.txt")
            assertEquals(HttpStatusCode.OK, encodedResp.status)
            assertEquals("spaced", encodedResp.bodyAsText())

            val missingResp = client.fetch(port, "myapp.localhost:$port", "/missing.js")
            assertEquals(HttpStatusCode.NotFound, missingResp.status)
            val hasBothFramingHeaders = missingResp.headers.contains(HttpHeaders.ContentLength) &&
                missingResp.headers.contains(HttpHeaders.TransferEncoding)
            assertFalse(hasBothFramingHeaders)

            hosting.stopWebClientServer("MYAPP")
            val afterStop = client.fetch(port, "myapp.localhost:$port", "/")
            assertEquals(RELAY_FALLBACK_TEXT, afterStop.bodyAsText())
        } finally {
            client.close()
            hosting.stopAll()
            outerServer.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun isolatesManualWebClientsFromNsitesAndClearsOnStopAll() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manualDir = createTempDirectory("manual-kind-test").toFile()
        File(manualDir, "index.html").writeText("<h1>Manual</h1>")
        val nsiteDir = File(context.filesDir, "nsites/my-nsite").apply {
            mkdirs()
            File(this, "index.html").writeText("<h1>Nsite</h1>")
        }

        val hosting = WebClientHosting(
            context = context,
            treeResolver = { DocumentFile.fromFile(manualDir) },
        )
        val (port, outerServer) = startProxyHarness(hosting)
        val client = HttpClient(ClientCIO) { expectSuccess = false }
        try {
            hosting.startNsiteServer(NsiteInfo(folderName = "my-nsite"))
            hosting.startWebClientServer("my-app", "content://mock/tree")

            hosting.stopWebClientServer("my-nsite")
            hosting.stopNsiteServer("my-app")

            assertEquals("<h1>Nsite</h1>", client.fetch(port, "my-nsite.localhost:$port", "/").bodyAsText())
            assertEquals("<h1>Manual</h1>", client.fetch(port, "my-app.localhost:$port", "/").bodyAsText())

            hosting.stopAll()
            assertEquals(RELAY_FALLBACK_TEXT, client.fetch(port, "my-nsite.localhost:$port", "/").bodyAsText())
            assertEquals(RELAY_FALLBACK_TEXT, client.fetch(port, "my-app.localhost:$port", "/").bodyAsText())
        } finally {
            client.close()
            hosting.stopAll()
            outerServer.stop()
            manualDir.deleteRecursively()
            nsiteDir.deleteRecursively()
        }
    }

    private companion object {
        const val RELAY_FALLBACK_TEXT = "Use a Nostr client or Websocket client to connect"
    }
}
