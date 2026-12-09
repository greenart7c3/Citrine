package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.okhttp.HttpClientManager
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response

internal object NsiteBlobDownloader {
    private const val TAG = "NsiteManager"
    private const val MAX_BLOB_BYTES = 16L * 1024 * 1024
    private const val BLOB_CALL_TIMEOUT_SECONDS = 60L
    private const val STREAM_BUFFER_BYTES = 8 * 1024
    private const val MAX_CONCURRENT_BLOBS = 6
    private const val MAX_ATTEMPTS_PER_BLOB = 2
    private const val RETRY_DELAY_MS = 500L

    internal suspend fun downloadAll(
        tmpDir: File,
        paths: List<Pair<String, String>>,
        servers: List<String>,
        relayClient: RelayClient,
        onProgress: ((downloaded: Int, total: Int) -> Unit)? = null,
    ): Throwable? = downloadAllWithFetcher(
        tmpDir = tmpDir,
        paths = paths,
        servers = servers,
        onProgress = onProgress,
        retryDelayMs = RETRY_DELAY_MS,
    ) { server, sha256, outFile ->
        fetchVerifiedBlob(relayClient, server, sha256, outFile)
    }

    internal suspend fun downloadAllWithFetcher(
        tmpDir: File,
        paths: List<Pair<String, String>>,
        servers: List<String>,
        onProgress: ((downloaded: Int, total: Int) -> Unit)? = null,
        retryDelayMs: Long = RETRY_DELAY_MS,
        fetchBlob: suspend (server: String, sha256: String, outFile: File) -> Boolean,
    ): Throwable? {
        val uniquePaths = paths.distinctBy { it.first.trimStart('/') }
        val tmpCanonical = tmpDir.canonicalFile
        val resolvedTargets = resolveTargets(tmpCanonical, uniquePaths)
            .getOrElse { return it }

        val failureCounts = ConcurrentHashMap<String, AtomicInteger>()
        val completed = AtomicInteger(0)
        val semaphore = Semaphore(MAX_CONCURRENT_BLOBS)
        onProgress?.invoke(0, resolvedTargets.size)

        return try {
            coroutineScope {
                resolvedTargets.map { target ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            downloadOneTarget(target, servers, failureCounts, retryDelayMs, fetchBlob)
                            onProgress?.invoke(completed.incrementAndGet(), resolvedTargets.size)
                        }
                    }
                }.awaitAll()
            }
            null
        } catch (e: CancellationException) {
            tmpDir.deleteRecursively()
            throw e
        } catch (e: Throwable) {
            tmpDir.deleteRecursively()
            e
        }
    }

    private data class BlobTarget(
        val urlPath: String,
        val sha256: String,
        val outFile: File,
    )

    private fun resolveTargets(
        tmpCanonical: File,
        paths: List<Pair<String, String>>,
    ): Result<List<BlobTarget>> {
        val targets = ArrayList<BlobTarget>(paths.size)
        for ((urlPath, sha256) in paths) {
            val outFile = File(tmpCanonical, urlPath.trimStart('/')).canonicalFile
            if (!isInside(outFile, tmpCanonical)) {
                return Result.failure(IllegalStateException("Illegal path in manifest: $urlPath"))
            }
            targets.add(BlobTarget(urlPath, sha256, outFile))
        }
        return Result.success(targets)
    }

    private suspend fun downloadOneTarget(
        target: BlobTarget,
        servers: List<String>,
        failureCounts: ConcurrentHashMap<String, AtomicInteger>,
        retryDelayMs: Long,
        fetchBlob: suspend (server: String, sha256: String, outFile: File) -> Boolean,
    ) {
        target.outFile.parentFile?.mkdirs()
        for (attempt in 0 until MAX_ATTEMPTS_PER_BLOB) {
            currentCoroutineContext().ensureActive()
            if (attempt > 0 && retryDelayMs > 0L) {
                delay(retryDelayMs)
            }
            if (tryServersInPriorityOrder(target, servers, failureCounts, fetchBlob)) {
                return
            }
        }
        target.outFile.delete()
        throw IllegalStateException("Failed to download ${target.urlPath}")
    }

    private suspend fun tryServersInPriorityOrder(
        target: BlobTarget,
        servers: List<String>,
        failureCounts: ConcurrentHashMap<String, AtomicInteger>,
        fetchBlob: suspend (server: String, sha256: String, outFile: File) -> Boolean,
    ): Boolean {
        for (server in orderedServers(servers, failureCounts)) {
            currentCoroutineContext().ensureActive()
            if (fetchBlob(server, target.sha256, target.outFile)) {
                failureCounts[server]?.set(0)
                return true
            }
            failureCounts.computeIfAbsent(server) { AtomicInteger(0) }.incrementAndGet()
        }
        return false
    }

    internal fun orderedServers(
        servers: List<String>,
        failureCounts: Map<String, AtomicInteger>,
    ): List<String> = servers.sortedBy { failureCounts[it]?.get() ?: 0 }

    private fun isInside(file: File, dir: File): Boolean = file.path.startsWith(dir.path + File.separator)

    private suspend fun fetchVerifiedBlob(
        relayClient: RelayClient,
        server: String,
        sha256: String,
        outFile: File,
    ): Boolean {
        val client = HttpClientManager.getHttpClient(relayClient.shouldUseProxyFor(server))
            .newBuilder()
            .callTimeout(Duration.ofSeconds(BLOB_CALL_TIMEOUT_SECONDS))
            .build()
        val request = Request.Builder().url("$server/$sha256").get().build()
        val call = client.newCall(request)
        return executeCancellable(call) { response ->
            verifyAndWriteResponse(response, server, sha256, outFile)
        }.getOrElse { error ->
            outFile.delete()
            if (error is CancellationException) throw error
            Log.w(TAG, "blob download failed from $server: ${error.message}")
            false
        }
    }

    internal suspend fun <T> executeCancellable(
        call: Call,
        onResponse: (Response) -> T,
    ): Result<T> = coroutineScope {
        val finished = AtomicBoolean(false)
        val cancelWatcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) call.cancel()
            }
        }
        try {
            val value = call.execute().use { response -> onResponse(response) }
            Result.success(value)
        } catch (e: CancellationException) {
            Result.failure(e)
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                Result.failure(CancellationException("Blob download cancelled", e))
            } else {
                Result.failure(e)
            }
        } finally {
            finished.set(true)
            cancelWatcher.cancel()
        }
    }

    private fun verifyAndWriteResponse(
        response: okhttp3.Response,
        server: String,
        sha256: String,
        outFile: File,
    ): Boolean {
        if (!response.isSuccessful) {
            Log.w(TAG, "blob $sha256 from $server returned HTTP ${response.code}")
            return false
        }
        if (response.body.contentLength() > MAX_BLOB_BYTES) {
            Log.w(TAG, "blob $sha256 from $server exceeds $MAX_BLOB_BYTES bytes")
            return false
        }
        val actualHash = outFile.outputStream().use { out ->
            copyStreamWithLimitAndSha256(response.body.byteStream(), out, MAX_BLOB_BYTES)
        }
        if (actualHash != null && actualHash.equals(sha256, ignoreCase = true)) {
            return true
        }
        outFile.delete()
        Log.w(TAG, "sha256 or size check failed for $sha256 from $server")
        return false
    }

    internal fun copyStreamWithLimitAndSha256(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
    ): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            digest.update(buffer, 0, read)
            output.write(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
