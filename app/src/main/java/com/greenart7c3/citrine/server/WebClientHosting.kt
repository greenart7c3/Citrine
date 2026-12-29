package com.greenart7c3.citrine.server

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.logs.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.contentType
import io.ktor.http.defaultForFilePath
import io.ktor.http.encodedPath
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.host
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.copyTo
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap

internal enum class WebClientKind {
    MANUAL,
    NSITE,
}

internal data class WebClientServer(
    val name: String,
    val rootUri: Uri,
    val port: Int,
    val server: EmbeddedServer<*, *>,
    val kind: WebClientKind,
)

internal data class ParsedWebClientPath(
    val segments: List<String>,
    val isSpaRoute: Boolean,
)

private val RFC1123_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
private val TRAILING_PORT_REGEX = Regex(":\\d+$")
private val UNSAFE_SEGMENT_NAMES = setOf("", ".", "..")
private val FORBIDDEN_SEGMENT_CHARS = charArrayOf('/', '\\', '\u0000')

internal fun normalizeWebClientName(raw: String): String? {
    var candidate = raw.trim().lowercase()
    val hasScheme = candidate.startsWith("http://") || candidate.startsWith("https://")
    if (hasScheme) {
        candidate = candidate.substringAfter("://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
    }
    candidate = candidate.trim('/')
    val authorityPart = candidate.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authorityPart.contains(".localhost")) {
        candidate = authorityPart
    }
    candidate = candidate.replace(TRAILING_PORT_REGEX, "").trimEnd('.')
    if (candidate.endsWith(".localhost")) {
        candidate = candidate.removeSuffix(".localhost")
    }
    candidate = candidate.trim('/')
    return candidate.takeIf { RFC1123_LABEL_REGEX.matches(it) }
}

internal fun canonicalWebClientKey(raw: String): String? = normalizeWebClientName(raw)?.let { "/$it" }

private fun parsePercentByte(segment: String, index: Int): Int? {
    if (index + 2 >= segment.length) return null
    val hi = segment[index + 1].digitToIntOrNull(16)
    val lo = segment[index + 2].digitToIntOrNull(16)
    return if (hi != null && lo != null) (hi shl 4) or lo else null
}

private fun decodePercentEncodedSegment(segment: String): String? {
    if ('%' !in segment) return segment
    val out = ByteArrayOutputStream(segment.length)
    var index = 0
    while (index < segment.length) {
        val percentIndex = segment.indexOf('%', index)
        if (percentIndex < 0) {
            out.write(segment.substring(index).toByteArray(Charsets.UTF_8))
            break
        }
        if (percentIndex > index) {
            out.write(segment.substring(index, percentIndex).toByteArray(Charsets.UTF_8))
        }
        val decodedByte = parsePercentByte(segment, percentIndex) ?: return null
        out.write(decodedByte)
        index = percentIndex + 3
    }
    return out.toString(Charsets.UTF_8.name())
}

private fun isSafePathSegment(decoded: String): Boolean {
    if (decoded in UNSAFE_SEGMENT_NAMES) return false
    return decoded.indexOfAny(FORBIDDEN_SEGMENT_CHARS) < 0
}

internal fun parseWebClientRequestPath(rawUri: String): ParsedWebClientPath? {
    val cleanPath = rawUri.substringBefore('#')
        .substringBefore('?')
        .trimStart('/')
    if (cleanPath.isEmpty()) {
        return ParsedWebClientPath(segments = emptyList(), isSpaRoute = true)
    }
    val rawSegments = cleanPath.split('/').filter { it.isNotEmpty() }
    val decoded = ArrayList<String>(rawSegments.size)
    for (segment in rawSegments) {
        val decodedSegment = decodePercentEncodedSegment(segment)
        if (decodedSegment == null || !isSafePathSegment(decodedSegment)) return null
        decoded.add(decodedSegment)
    }
    val isSpaRoute = decoded.isEmpty() || !decoded.last().contains('.')
    return ParsedWebClientPath(segments = decoded, isSpaRoute = isSpaRoute)
}

private fun DocumentFile?.findFileRecursive(segments: List<String>): DocumentFile? {
    var current = this ?: return null
    for (part in segments) {
        current = current.findFile(part) ?: return null
    }
    return current
}

private fun DocumentFile.findIndexHtml(): DocumentFile? = findFile("index.html")?.takeIf { it.exists() && it.isFile }

private fun resolveDocumentEntry(entry: DocumentFile?): DocumentFile? {
    if (entry == null || !entry.exists()) return null
    return when {
        entry.isFile -> entry
        entry.isDirectory -> entry.findIndexHtml()
        else -> null
    }
}

private fun resolveTargetDocument(root: DocumentFile, parsed: ParsedWebClientPath): DocumentFile? {
    val direct = if (parsed.segments.isEmpty()) {
        null
    } else {
        resolveDocumentEntry(root.findFileRecursive(parsed.segments))
    }
    if (direct != null) return direct
    return if (parsed.isSpaRoute) root.findIndexHtml() else null
}

private fun randomFreePort(): Int = ServerSocket(0).use { it.localPort }

internal fun extractClientName(host: String): String? {
    val cleanHost = host.trim()
        .substringBefore(':')
        .trimEnd('.')
        .lowercase()
    if (!cleanHost.endsWith(".localhost")) return null
    return cleanHost.removeSuffix(".localhost")
        .takeIf { it.isNotBlank() }
}

private fun HttpMethod.allowsRequestBody(): Boolean = this == HttpMethod.Post ||
    this == HttpMethod.Put ||
    this == HttpMethod.Patch ||
    this == HttpMethod.Delete

private val hopByHopHeaders = setOf(
    HttpHeaders.Connection.lowercase(),
    HttpHeaders.ProxyAuthenticate.lowercase(),
    HttpHeaders.ProxyAuthorization.lowercase(),
    HttpHeaders.Trailer.lowercase(),
    HttpHeaders.TransferEncoding.lowercase(),
    HttpHeaders.Upgrade.lowercase(),
)

private val excludedResponseHeaders = hopByHopHeaders + setOf(
    HttpHeaders.ContentLength.lowercase(),
    HttpHeaders.ContentType.lowercase(),
)

internal fun buildSafeLoopbackProxyUrl(port: Int, rawUri: String): String? {
    if (!rawUri.startsWith("/") || rawUri.startsWith("//")) return null
    if (rawUri.any { it.isISOControl() || it.isWhitespace() }) return null
    val withoutFragment = rawUri.substringBefore('#')
    val rawPath = withoutFragment.substringBefore('?')
    val rawQuery = withoutFragment.substringAfter('?', "")
    val built = URLBuilder(
        protocol = URLProtocol.HTTP,
        host = "127.0.0.1",
        port = port,
    ).apply {
        encodedPath = rawPath
    }.buildString()
    return if (rawQuery.isEmpty()) built else "$built?$rawQuery"
}

internal class WebClientHosting(
    private val context: Context,
    private val treeResolver: (Uri) -> DocumentFile? = { uri ->
        runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull()
    },
) {
    private val webClientServers = ConcurrentHashMap<String, WebClientServer>()
    private val registryLock = Any()

    private val resolver: ContentResolver = context.contentResolver

    private val proxyClient = HttpClient(io.ktor.client.engine.cio.CIO) {
        expectSuccess = false
        followRedirects = false
    }

    fun stopAll() {
        synchronized(registryLock) {
            val entries = webClientServers.entries.toList()
            webClientServers.clear()
            entries.forEach { (_, clientServer) ->
                runCatching { clientServer.server.stop() }
                    .onFailure { e -> Log.w(Citrine.TAG, "Failed to stop web client '${clientServer.name}'", e) }
            }
        }
    }

    suspend fun proxyOrNotFound(call: ApplicationCall) {
        val clientName = extractClientName(call.request.host())
            ?: return call.respond(HttpStatusCode.NotFound, null)

        if (!webClientServers.containsKey("/$clientName")) {
            call.respond(HttpStatusCode.NotFound, null)
            return
        }

        proxyHttp(call, clientName)
    }

    suspend fun proxiedClientSubdomain(call: ApplicationCall): Boolean {
        val clientName = extractClientName(call.request.host())

        if (clientName != null && webClientServers.containsKey("/$clientName")) {
            proxyHttp(call, clientName)
            return true
        }
        return false
    }

    private suspend fun serveIndex(
        call: ApplicationCall,
        rootUri: Uri,
    ) {
        val rawUri = call.request.uri
        val parsed = parseWebClientRequestPath(rawUri)
        if (parsed == null) {
            Log.d(Citrine.TAG, "Invalid web client path: $rawUri")
            return call.respond(HttpStatusCode.BadRequest, null)
        }

        val root = treeResolver(rootUri)
        if (root == null) {
            Log.d(Citrine.TAG, "$rawUri not found (unreadable tree)")
            return call.respond(HttpStatusCode.NotFound, null)
        }

        val targetFile = resolveTargetDocument(root, parsed)
        if (targetFile == null) {
            Log.d(Citrine.TAG, "$rawUri not found")
            return call.respond(HttpStatusCode.NotFound, null)
        }

        val inputStream = runCatching { resolver.openInputStream(targetFile.uri) }
            .onFailure { e -> Log.w(Citrine.TAG, "Failed to open web client file ${targetFile.name}", e) }
            .getOrNull()
        if (inputStream == null) {
            Log.d(Citrine.TAG, "${targetFile.name} not sent")
            return call.respond(HttpStatusCode.NotFound, null)
        }

        inputStream.use { input ->
            Log.d(Citrine.TAG, "${targetFile.name} sent")
            call.respondOutputStream(
                contentType = ContentType.defaultForFilePath(targetFile.name ?: "index.html"),
            ) {
                input.copyTo(this)
            }
        }
    }

    private fun createManualWebClientServer(
        clientName: String,
        rootUri: Uri,
    ): WebClientServer {
        val port = randomFreePort()

        val server = embeddedServer(
            CIO,
            host = "127.0.0.1",
            port = port,
        ) {
            routing {
                get("{...}") {
                    serveIndex(call, rootUri)
                }
            }
        }.start(wait = false)

        return WebClientServer(
            name = clientName,
            rootUri = rootUri,
            port = port,
            server = server,
            kind = WebClientKind.MANUAL,
        )
    }

    private fun replaceServer(
        key: String,
        kind: WebClientKind,
        label: String,
        create: () -> WebClientServer,
    ) {
        synchronized(registryLock) {
            val existing = webClientServers[key]
            if (existing != null && existing.kind != kind) return
            val clientServer = runCatching(create)
                .onFailure { e -> Log.w(Citrine.TAG, "Failed to start $label", e) }
                .getOrNull() ?: return
            val previous = webClientServers.put(key, clientServer)
            if (previous != null) {
                runCatching { previous.server.stop() }
            }
            Log.d(Citrine.TAG, "Started $label on port ${clientServer.port}")
        }
    }

    private fun stopServerIfKind(
        key: String,
        kind: WebClientKind,
        label: String,
    ) {
        synchronized(registryLock) {
            val existing = webClientServers[key] ?: return
            if (existing.kind != kind) return
            if (webClientServers.remove(key, existing)) {
                runCatching { existing.server.stop() }
                    .onFailure { e -> Log.w(Citrine.TAG, "Failed to stop $label", e) }
            }
        }
    }

    fun startWebClientServer(name: String, uriString: String) {
        val key = canonicalWebClientKey(name) ?: return
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return
        replaceServer(key, WebClientKind.MANUAL, "web client '$key'") {
            createManualWebClientServer(key, uri)
        }
    }

    fun stopWebClientServer(name: String) {
        val key = canonicalWebClientKey(name) ?: return
        stopServerIfKind(key, WebClientKind.MANUAL, "web client '$key'")
    }

    /**
     * Falls back to index.html for extension-less routes and to 404.html (with a 404 status)
     * when nothing matches, per NIP-5A (https://github.com/nostr-protocol/nips/blob/master/5A.md).
     */
    private suspend fun serveNsiteFileFromDir(
        call: ApplicationCall,
        rootDir: File,
    ) {
        val requestedPath = call.request.uri.substringBefore('?').trimStart('/')
        val rootCanonical = rootDir.canonicalFile

        fun resolveInsideRoot(path: String): File? {
            if (path.isEmpty()) return null
            val candidate = File(rootCanonical, path).canonicalFile
            return if (candidate.path == rootCanonical.path || candidate.path.startsWith(rootCanonical.path + File.separator)) {
                candidate
            } else {
                null
            }
        }

        var target = resolveInsideRoot(requestedPath)?.takeIf { it.isFile }
        if (target == null && (requestedPath.isEmpty() || !requestedPath.substringAfterLast('/').contains('.'))) {
            target = resolveInsideRoot("index.html")?.takeIf { it.isFile }
        }
        if (target == null) {
            target = resolveInsideRoot("404.html")?.takeIf { it.isFile }
        }

        if (target == null) {
            return call.respond(HttpStatusCode.NotFound, null)
        }

        val status = if (target.name == "404.html") HttpStatusCode.NotFound else HttpStatusCode.OK
        call.respondOutputStream(
            contentType = ContentType.defaultForFilePath(target.name),
            status = status,
        ) {
            target.inputStream().use { it.copyTo(this) }
        }
    }

    private fun startNsiteServerFor(
        clientName: String,
        rootDir: File,
    ): WebClientServer {
        val port = randomFreePort()

        val server = embeddedServer(
            CIO,
            host = "127.0.0.1",
            port = port,
        ) {
            routing {
                get("{...}") {
                    serveNsiteFileFromDir(call, rootDir)
                }
            }
        }.start(wait = false)

        return WebClientServer(
            name = clientName,
            rootUri = rootDir.toURI().toString().toUri(),
            port = port,
            server = server,
            kind = WebClientKind.NSITE,
        )
    }

    fun startNsiteServer(nsite: NsiteInfo) {
        val dir = File(context.filesDir, "nsites/${nsite.folderName}")
        if (!dir.isDirectory) return
        val key = "/${nsite.folderName.lowercase()}"
        replaceServer(key, WebClientKind.NSITE, "nsite '${nsite.folderName}'") {
            startNsiteServerFor(nsite.folderName, dir)
        }
    }

    fun stopNsiteServer(folderName: String) {
        val key = "/${folderName.lowercase()}"
        stopServerIfKind(key, WebClientKind.NSITE, "nsite '$folderName'")
    }

    @Suppress("NoComments")
    private suspend fun proxyHttp(
        call: ApplicationCall,
        clientName: String,
    ) {
        val clientServer = webClientServers["/$clientName"]
            ?: return call.respond(HttpStatusCode.NotFound, null)

        val targetUrl = buildSafeLoopbackProxyUrl(clientServer.port, call.request.uri)
            ?: return call.respond(HttpStatusCode.BadRequest, null)

        proxyClient.prepareRequest(targetUrl) {
            method = call.request.httpMethod

            headers {
                call.request.headers.forEach { key, values ->
                    val lowerKey = key.lowercase()
                    if (!hopByHopHeaders.contains(lowerKey)) {
                        values.forEach { append(key, it) }
                    }
                }
                set(HttpHeaders.Host, "127.0.0.1:${clientServer.port}")
            }

            if (call.request.httpMethod.allowsRequestBody()) {
                setBody(call.receiveChannel())
            }
        }.execute { response ->
            response.headers.forEach { key, values ->
                val lowerKey = key.lowercase()
                // IMPORTANT: Let Ktor manage Transfer-Encoding, Content-Length, and Content-Type
                if (!excludedResponseHeaders.contains(lowerKey)) {
                    values.forEach { call.response.headers.append(key, it) }
                }
            }

            call.respondBytesWriter(
                contentType = response.contentType(),
                status = response.status,
            ) {
                response.bodyAsChannel().copyTo(this)
            }
        }
    }

    fun startWebClients() {
        Settings.webClients.forEach { (name, uriString) ->
            startWebClientServer(name, uriString)
        }

        Settings.nsites.forEach { nsite ->
            startNsiteServer(nsite)
        }
    }
}
