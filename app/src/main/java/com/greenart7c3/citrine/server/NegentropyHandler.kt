package com.greenart7c3.citrine.server

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.toEvent
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.nip29.GroupManager
import com.vitorpamplona.negentropy.Negentropy
import com.vitorpamplona.negentropy.storage.StorageVector
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.withLock

@OptIn(ExperimentalStdlibApi::class)
object NegentropyHandler {
    private const val FRAME_SIZE_LIMIT = 50_000L
    private const val MAX_EVENTS = 250_000
    private const val MAX_SESSIONS_PER_CONNECTION = 4
    private const val MAX_MESSAGE_BYTES = 100_000
    private const val PROTOCOL_VERSION_1 = 0x61
    private const val FINGERPRINT_BYTES = 16
    private const val ID_BYTES = 32
    internal const val MAX_GLOBAL_SESSIONS = 16
    internal const val SESSION_TTL_MS = 5 * 60 * 1000L

    private data class ActiveSession(
        val connection: Connection,
        val subId: String,
        val negentropy: Negentropy,
        @Volatile var lastUsedMs: Long,
    )

    private val globalSessions = ConcurrentHashMap<String, ActiveSession>()

    private fun sessionKey(connection: Connection, subId: String): String = "${connection.name}:$subId"

    internal fun clearAllForTests() {
        globalSessions.values.forEach { it.connection.negentropySessions.remove(it.subId) }
        globalSessions.clear()
    }

    fun clearConnection(connection: Connection) {
        val prefix = "${connection.name}:"
        globalSessions.keys.filter { it.startsWith(prefix) }.forEach { globalSessions.remove(it) }
        connection.negentropySessions.clear()
    }

    internal fun pruneExpiredSessions(nowMs: Long = System.currentTimeMillis()) {
        val expired = globalSessions.entries.filter { (_, entry) ->
            entry.connection.closed.get() || nowMs - entry.lastUsedMs > SESSION_TTL_MS
        }
        expired.forEach { (key, entry) ->
            globalSessions.remove(key)
            entry.connection.negentropySessions.remove(entry.subId)
        }
    }

    suspend fun handleOpen(
        connection: Connection,
        subId: String,
        filterNode: JsonNode,
        initialMsgHex: String,
        appDatabase: AppDatabase,
        objectMapper: ObjectMapper,
    ) {
        pruneExpiredSessions()
        val filter = parseFilter(filterNode, objectMapper)

        val refusal = openRefusal(connection, subId, filter, appDatabase, objectMapper)
        if (refusal != null) {
            connection.trySend(refusal)
            return
        }

        val ne = connection.historyQueryLock.withLock {
            Negentropy(buildStorage(connection, filter, appDatabase), FRAME_SIZE_LIMIT)
        }
        val key = sessionKey(connection, subId)
        connection.negentropySessions[subId] = ne
        globalSessions[key] = ActiveSession(connection, subId, ne, System.currentTimeMillis())

        reconcileAndReply(connection, subId, ne, initialMsgHex, "NEG-OPEN", objectMapper)
    }

    private fun openRefusal(
        connection: Connection,
        subId: String,
        filter: EventFilter,
        appDatabase: AppDatabase,
        objectMapper: ObjectMapper,
    ): String? = when (AuthGate.check(filter, connection)) {
        AuthGate.Denial.AUTH_REQUIRED -> negError(objectMapper, subId, "auth-required: we only accept events from registered users")
        AuthGate.Denial.RESTRICTED -> negError(objectMapper, subId, "restricted: we only accept events from registered users")
        null -> capacityRefusal(connection, subId, filter, appDatabase, objectMapper)
    }

    private fun capacityRefusal(
        connection: Connection,
        subId: String,
        filter: EventFilter,
        appDatabase: AppDatabase,
        objectMapper: ObjectMapper,
    ): String? {
        val replacingExisting = connection.negentropySessions.containsKey(subId)
        return when {
            !replacingExisting && connection.negentropySessions.size >= MAX_SESSIONS_PER_CONNECTION ->
                negError(objectMapper, subId, "blocked: too many concurrent sessions")

            !replacingExisting && globalSessions.size >= MAX_GLOBAL_SESSIONS ->
                negError(objectMapper, subId, "blocked: relay negentropy capacity reached")

            EventRepository.countQuery(appDatabase, filter, excludePrivateKinds = connection.users.isEmpty()) > MAX_EVENTS ->
                objectMapper.writeValueAsString(listOf("NEG-ERR", subId, "blocked: query too big", MAX_EVENTS))

            else -> null
        }
    }

    private suspend fun buildStorage(connection: Connection, filter: EventFilter, appDatabase: AppDatabase): StorageVector {
        val unauthenticated = connection.users.isEmpty()
        val needsPerEventGate = GroupManager.hasPrivateGroups() ||
            (!unauthenticated && AuthGate.filterCouldMatchPrivateEvents(filter))
        return StorageVector().apply {
            if (needsPerEventGate) {
                EventRepository.batchedQuery(
                    appDatabase,
                    filter,
                    null,
                    excludePrivateKinds = unauthenticated,
                ) { batch ->
                    for (row in batch) {
                        val event = row.toEvent()
                        if (AuthGate.canRead(event, connection)) {
                            insert(event.createdAt, event.id)
                        }
                    }
                }
            } else {
                EventRepository.batchedIdsAndCreatedAt(
                    appDatabase,
                    filter,
                    excludePrivateKinds = unauthenticated,
                ) { batch ->
                    batch.forEach { insert(it.createdAt, it.id) }
                }
            }
            seal()
        }
    }

    fun handleMsg(
        connection: Connection,
        subId: String,
        msgHex: String,
        objectMapper: ObjectMapper,
    ) {
        pruneExpiredSessions()
        val key = sessionKey(connection, subId)
        val entry = globalSessions[key]
        val ne = entry?.negentropy ?: connection.negentropySessions[subId]
        if (ne == null) {
            connection.trySend(negError(objectMapper, subId, "closed: unknown subscription"))
            return
        }
        entry?.lastUsedMs = System.currentTimeMillis()

        reconcileAndReply(connection, subId, ne, msgHex, "NEG-MSG", objectMapper)
    }

    private fun reconcileAndReply(
        connection: Connection,
        subId: String,
        ne: Negentropy,
        msgHex: String,
        frameType: String,
        objectMapper: ObjectMapper,
    ) {
        val rawBytes = decodeValidatedMessage(msgHex)
        if (rawBytes == null) {
            removeSession(connection, subId)
            connection.trySend(negError(objectMapper, subId, "error: invalid negentropy message"))
            return
        }
        val response = try {
            ne.reconcile(rawBytes)
        } catch (e: Exception) {
            Log.d(Citrine.TAG, "negentropy reconcile failed on $frameType $subId", e)
            removeSession(connection, subId)
            connection.trySend(negError(objectMapper, subId, "error: ${e.message ?: "reconcile failed"}"))
            return
        }

        val msg = response.msg
        if (msg == null) {
            removeSession(connection, subId)
        }
        connection.trySend(
            objectMapper.writeValueAsString(
                listOf("NEG-MSG", subId, (msg ?: ByteArray(0)).toHexString()),
            ),
        )
    }

    internal fun decodeValidatedMessage(msgHex: String): ByteArray? {
        if (msgHex.length % 2 != 0 || msgHex.length / 2 > MAX_MESSAGE_BYTES) return null
        val bytes = runCatching { msgHex.hexToByteArray() }.getOrNull() ?: return null
        return bytes.takeIf { isWellFormedNegentropyV1(it) }
    }

    private fun isWellFormedNegentropyV1(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || (bytes[0].toInt() and 0xFF) != PROTOCOL_VERSION_1) return false
        val cursor = IntArray(1) { 1 }
        while (cursor[0] < bytes.size) {
            if (!consumeRange(bytes, cursor)) return false
        }
        return true
    }

    private fun consumeRange(bytes: ByteArray, cursor: IntArray): Boolean {
        if (readVarInt(bytes, cursor) < 0L) return false
        val idPrefixLen = readVarInt(bytes, cursor)
        if (idPrefixLen !in 0L..ID_BYTES.toLong() || cursor[0] + idPrefixLen > bytes.size) return false
        cursor[0] += idPrefixLen.toInt()
        return consumeRangePayload(bytes, cursor, readVarInt(bytes, cursor))
    }

    private fun consumeRangePayload(bytes: ByteArray, cursor: IntArray, mode: Long): Boolean = when (mode) {
        0L -> true
        1L -> advanceBytes(bytes.size, cursor, FINGERPRINT_BYTES.toLong())
        2L -> {
            val count = readVarInt(bytes, cursor)
            count >= 0L && count <= (bytes.size - cursor[0]) / ID_BYTES && advanceBytes(bytes.size, cursor, count * ID_BYTES)
        }
        else -> false
    }

    private fun advanceBytes(totalSize: Int, cursor: IntArray, count: Long): Boolean {
        if (count < 0L || cursor[0] + count > totalSize) return false
        cursor[0] += count.toInt()
        return true
    }

    private fun readVarInt(bytes: ByteArray, cursor: IntArray): Long {
        var result = 0L
        var bytesRead = 0
        while (cursor[0] < bytes.size && bytesRead < 9) {
            val byte = bytes[cursor[0]++].toInt() and 0xFF
            result = (result shl 7) or (byte and 0x7F).toLong()
            bytesRead++
            if ((byte and 0x80) == 0) return result
        }
        return -1L
    }

    fun handleClose(connection: Connection, subId: String) {
        removeSession(connection, subId)
    }

    private fun removeSession(connection: Connection, subId: String) {
        globalSessions.remove(sessionKey(connection, subId))
        connection.negentropySessions.remove(subId)
    }

    private fun parseFilter(node: JsonNode, objectMapper: ObjectMapper): EventFilter {
        val tags = node.properties().asSequence()
            .filter { it.key.startsWith("#") }
            .associate { entry -> entry.key.substringAfter("#") to entry.value.map { it.asText() }.toSet() }
        val base = objectMapper.treeToValue(node, EventFilter::class.java)
        return base.copy(tags = tags)
    }

    private fun negError(objectMapper: ObjectMapper, subId: String, reason: String): String = objectMapper.writeValueAsString(listOf("NEG-ERR", subId, reason))
}
