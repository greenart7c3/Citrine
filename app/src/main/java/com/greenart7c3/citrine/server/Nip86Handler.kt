package com.greenart7c3.citrine.server

import android.content.Context
import android.util.Log
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.HistoryDatabase
import com.greenart7c3.citrine.json.JacksonMapper
import com.greenart7c3.citrine.service.LocalPreferences
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.utils.TimeUtils
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentType
import io.ktor.server.request.host
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.first

object Nip86Handler {
    private const val AUTH_KIND = 27235
    private const val AUTH_TIME_WINDOW_SEC = 60L
    private const val MAX_BODY_BYTES = 64 * 1024
    private const val BODY_CHUNK_BYTES = 4096
    private const val MAX_REPLAY_CACHE_ENTRIES = 1024
    private val RPC_CONTENT_TYPE = ContentType.parse("application/nostr+json+rpc")
    private val consumedAuthEventIds = ConcurrentHashMap<String, Long>()

    private val SUPPORTED_METHODS = listOf(
        "supportedmethods",
        "banpubkey",
        "unbanpubkey",
        "listbannedpubkeys",
        "allowpubkey",
        "unallowpubkey",
        "listallowedpubkeys",
        "banevent",
        "listbannedevents",
        "allowevent",
        "listeventsneedingmoderation",
        "changerelayname",
        "changerelaydescription",
        "changerelayicon",
        "allowkind",
        "disallowkind",
        "listallowedkinds",
        "blockip",
        "unblockip",
        "listblockedips",
        "stats",
    )

    data class RpcRequest(
        val method: String = "",
        val params: List<JsonNode> = emptyList(),
    )

    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class RpcResponse(
        val result: Any? = null,
        val error: String? = null,
    )

    suspend fun handle(call: ApplicationCall, db: AppDatabase, context: Context) {
        val body = authenticateAndReadBody(call) ?: return

        val rpc = try {
            JacksonMapper.mapper.readValue(body, RpcRequest::class.java)
        } catch (e: Exception) {
            Log.d(Citrine.TAG, "NIP-86 invalid request body", e)
            respondJson(call, RpcResponse(error = "invalid request body"))
            return
        }

        val response = try {
            val result: Any? = dispatch(rpc, db, context)
            RpcResponse(result = result)
        } catch (e: UnknownMethodException) {
            RpcResponse(error = "unknown method: ${e.method}")
        } catch (e: Exception) {
            Log.d(Citrine.TAG, "NIP-86 method '${rpc.method}' failed", e)
            RpcResponse(error = e.message ?: "internal error")
        }
        respondJson(call, response)
    }

    private suspend fun authenticateAndReadBody(call: ApplicationCall): ByteArray? {
        if (Settings.ownerPubkey.isBlank()) {
            respondError(call, HttpStatusCode.NotFound, "relay management disabled")
            return null
        }

        if (!call.request.contentType().match(RPC_CONTENT_TYPE)) {
            respondError(call, HttpStatusCode.UnsupportedMediaType, "unsupported content type")
            return null
        }

        val authHeader = call.request.headers[HttpHeaders.Authorization]
        if (authHeader == null || !authHeader.startsWith("Nostr ")) {
            respondError(call, HttpStatusCode.Unauthorized, "unauthorized")
            return null
        }

        val fullUrl = buildFullUrl(call)
        if (fullUrl == null) {
            respondError(call, HttpStatusCode.BadRequest, "invalid host header")
            return null
        }

        val declaredLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declaredLength != null && declaredLength > MAX_BODY_BYTES) {
            respondError(call, HttpStatusCode.PayloadTooLarge, "body too large")
            return null
        }

        val body = readBodyBounded(call.receiveChannel(), MAX_BODY_BYTES)
        if (body == null) {
            respondError(call, HttpStatusCode.PayloadTooLarge, "body too large")
            return null
        }

        val authPubkey = verifyNip98(authHeader, call.request.httpMethod.value, fullUrl, body)
        if (authPubkey == null) {
            respondError(call, HttpStatusCode.Unauthorized, "unauthorized")
            return null
        }
        if (authPubkey != Settings.ownerPubkey) {
            respondError(call, HttpStatusCode.Forbidden, "forbidden")
            return null
        }
        return body
    }

    private class UnknownMethodException(val method: String) : RuntimeException()

    private suspend fun dispatch(rpc: RpcRequest, db: AppDatabase, ctx: Context): Any? = when (rpc.method) {
        "supportedmethods" -> SUPPORTED_METHODS
        "banpubkey" -> banPubkey(rpc.params, db, ctx)
        "unbanpubkey" -> unbanPubkey(rpc.params, ctx)
        "listbannedpubkeys" -> listBannedPubkeys()
        "allowpubkey" -> allowPubkey(rpc.params, ctx)
        "unallowpubkey" -> unallowPubkey(rpc.params, ctx)
        "listallowedpubkeys" -> listAllowedPubkeys()
        "banevent" -> banEvent(rpc.params, db, ctx)
        "listbannedevents" -> listBannedEvents()
        "allowevent" -> allowEvent(rpc.params, ctx)
        "listeventsneedingmoderation" -> emptyList<Any>()
        else -> dispatchRelayMethod(rpc, db, ctx)
    }

    private suspend fun dispatchRelayMethod(rpc: RpcRequest, db: AppDatabase, ctx: Context): Any? = when (rpc.method) {
        "changerelayname" -> changeRelayName(rpc.params, ctx)
        "changerelaydescription" -> changeRelayDescription(rpc.params, ctx)
        "changerelayicon" -> changeRelayIcon(rpc.params, ctx)
        "allowkind" -> allowKind(rpc.params, ctx)
        "disallowkind" -> disallowKind(rpc.params, ctx)
        "listallowedkinds" -> Settings.allowedKinds.sorted()
        "blockip" -> blockIp(rpc.params, ctx)
        "unblockip" -> unblockIp(rpc.params, ctx)
        "listblockedips" -> listBlockedIps()
        "stats" -> stats(db)
        else -> throw UnknownMethodException(rpc.method)
    }

    private suspend fun banPubkey(params: List<JsonNode>, db: AppDatabase, ctx: Context): Boolean {
        val pubkey = stringParam(params, 0, "pubkey")
        val reason = stringParamOrEmpty(params, 1)
        Settings.bannedPubKeys[pubkey] = reason
        Settings.allowedPubKeys = Settings.allowedPubKeys - pubkey
        persist(ctx)
        db.eventDao().deleteByPubkey(pubkey)
        HistoryDatabase.getDatabase(ctx).eventDao().deleteByPubkey(pubkey)
        return true
    }

    private fun listBannedPubkeys(): List<Map<String, String>> = Settings.bannedPubKeys.map { (pubkey, reason) -> mapOf("pubkey" to pubkey, "reason" to reason) }

    private fun allowPubkey(params: List<JsonNode>, ctx: Context): Boolean {
        val pubkey = stringParam(params, 0, "pubkey")
        Settings.allowedPubKeys = Settings.allowedPubKeys + pubkey
        persist(ctx)
        return true
    }

    private fun unbanPubkey(params: List<JsonNode>, ctx: Context): Boolean {
        val pubkey = stringParam(params, 0, "pubkey")
        Settings.bannedPubKeys.remove(pubkey)
        persist(ctx)
        return true
    }

    private fun unallowPubkey(params: List<JsonNode>, ctx: Context): Boolean {
        val pubkey = stringParam(params, 0, "pubkey")
        Settings.allowedPubKeys = Settings.allowedPubKeys - pubkey
        persist(ctx)
        return true
    }

    private fun listAllowedPubkeys(): List<Map<String, String>> = Settings.allowedPubKeys.map { mapOf("pubkey" to it) }

    private suspend fun banEvent(params: List<JsonNode>, db: AppDatabase, ctx: Context): Boolean {
        val id = stringParam(params, 0, "id")
        val reason = stringParamOrEmpty(params, 1)
        Settings.bannedEventIds[id] = reason
        persist(ctx)
        db.eventDao().delete(listOf(id))
        HistoryDatabase.getDatabase(ctx).eventDao().delete(listOf(id))
        return true
    }

    private fun listBannedEvents(): List<Map<String, String>> = Settings.bannedEventIds.map { (id, reason) -> mapOf("id" to id, "reason" to reason) }

    private fun allowEvent(params: List<JsonNode>, ctx: Context): Boolean {
        val id = stringParam(params, 0, "id")
        Settings.bannedEventIds.remove(id)
        persist(ctx)
        return true
    }

    private fun changeRelayName(params: List<JsonNode>, ctx: Context): Boolean {
        Settings.name = stringParam(params, 0, "name")
        persist(ctx)
        return true
    }

    private fun changeRelayDescription(params: List<JsonNode>, ctx: Context): Boolean {
        Settings.description = stringParam(params, 0, "description")
        persist(ctx)
        return true
    }

    private fun changeRelayIcon(params: List<JsonNode>, ctx: Context): Boolean {
        Settings.relayIcon = stringParam(params, 0, "icon")
        persist(ctx)
        return true
    }

    private fun allowKind(params: List<JsonNode>, ctx: Context): Boolean {
        val kind = intParam(params, 0, "kind")
        Settings.allowedKinds = Settings.allowedKinds + kind
        persist(ctx)
        return true
    }

    private fun disallowKind(params: List<JsonNode>, ctx: Context): Boolean {
        val kind = intParam(params, 0, "kind")
        Settings.allowedKinds = Settings.allowedKinds - kind
        persist(ctx)
        return true
    }

    private fun blockIp(params: List<JsonNode>, ctx: Context): Boolean {
        val rawIp = stringParam(params, 0, "ip")
        val ip = RelayHostValidator.canonicalizeIp(rawIp) ?: throw IllegalArgumentException("invalid ip: $rawIp")
        val reason = stringParamOrEmpty(params, 1)
        Settings.blockedIps[ip] = reason
        persist(ctx)
        return true
    }

    private fun unblockIp(params: List<JsonNode>, ctx: Context): Boolean {
        val rawIp = stringParam(params, 0, "ip")
        RelayHostValidator.canonicalizeIp(rawIp)?.let { Settings.blockedIps.remove(it) }
        Settings.blockedIps.remove(rawIp)
        persist(ctx)
        return true
    }

    private fun listBlockedIps(): List<Map<String, String>> = Settings.blockedIps.map { (ip, reason) -> mapOf("ip" to ip, "reason" to reason) }

    private suspend fun stats(db: AppDatabase): Map<String, Any> {
        val snapshot = db.eventDao().countByKind().first()
        val total = snapshot.sumOf { it.count.toLong() }
        return mapOf(
            "events" to total,
            "kinds" to snapshot.associate { it.kind.toString() to it.count },
        )
    }

    internal suspend fun readBodyBounded(channel: ByteReadChannel, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BODY_CHUNK_BYTES)
        var total = 0
        while (true) {
            val n = channel.readAvailable(buf, 0, buf.size)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun verifyNip98(
        authHeader: String?,
        method: String,
        fullUrl: String,
        body: ByteArray,
        verifySignature: (Event) -> Boolean = { it.verify() },
    ): String? {
        val event = decodeNip98Event(authHeader) ?: return null
        val refusal = nip98Refusal(event, method, fullUrl, body, verifySignature)
        if (refusal != null) {
            Log.d(Citrine.TAG, refusal)
            return null
        }
        if (!claimAuthEventId(event.id, TimeUtils.now())) {
            Log.d(Citrine.TAG, "NIP-98 replay rejected for ${event.id}")
            return null
        }
        return event.pubKey
    }

    internal fun clearReplayCacheForTests() {
        consumedAuthEventIds.clear()
    }

    private fun claimAuthEventId(eventId: String, now: Long): Boolean {
        val cutoff = now - AUTH_TIME_WINDOW_SEC * 2
        if (consumedAuthEventIds.size >= MAX_REPLAY_CACHE_ENTRIES) {
            consumedAuthEventIds.entries.removeIf { it.value < cutoff }
        }
        return consumedAuthEventIds.putIfAbsent(eventId, now) == null
    }

    private fun decodeNip98Event(authHeader: String?): Event? {
        if (authHeader == null || !authHeader.startsWith("Nostr ")) return null
        val b64 = authHeader.removePrefix("Nostr ").trim()
        val json = try {
            String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.d(Citrine.TAG, "NIP-98 invalid base64", e)
            return null
        }
        return try {
            Event.fromJson(json)
        } catch (e: Exception) {
            Log.d(Citrine.TAG, "NIP-98 invalid event json", e)
            null
        }
    }

    private fun nip98Refusal(
        event: Event,
        method: String,
        fullUrl: String,
        body: ByteArray,
        verifySignature: (Event) -> Boolean,
    ): String? {
        val now = TimeUtils.now()
        val uTag = event.tags.firstOrNull { it.size > 1 && it[0] == "u" }?.get(1)
        val mTag = event.tags.firstOrNull { it.size > 1 && it[0] == "method" }?.get(1)
        return when {
            event.kind != AUTH_KIND -> "NIP-98 wrong kind ${event.kind}"
            isOutsideAuthWindow(event.createdAt, now) -> "NIP-98 timestamp out of window: createdAt=${event.createdAt} now=$now"
            uTag == null || !withoutTrailingSlash(uTag).equals(withoutTrailingSlash(fullUrl), ignoreCase = true) -> "NIP-98 u tag mismatch expected=$fullUrl got=$uTag"
            mTag == null || !mTag.equals(method, ignoreCase = true) -> "NIP-98 method tag mismatch expected=$method got=$mTag"
            else -> payloadRefusal(event, body) ?: signatureRefusal(event, verifySignature)
        }
    }

    private fun isOutsideAuthWindow(createdAt: Long, now: Long): Boolean = createdAt > now + AUTH_TIME_WINDOW_SEC || createdAt < now - AUTH_TIME_WINDOW_SEC

    private fun payloadRefusal(event: Event, body: ByteArray): String? {
        if (body.isEmpty()) return null
        val payloadTag = event.tags.firstOrNull { it.size > 1 && it[0] == "payload" }?.get(1)
            ?: return "NIP-98 missing payload tag"
        val hex = MessageDigest.getInstance("SHA-256").digest(body)
            .joinToString("") { "%02x".format(it) }
        return if (payloadTag.equals(hex, ignoreCase = true)) null else "NIP-98 payload hash mismatch"
    }

    private fun signatureRefusal(event: Event, verifySignature: (Event) -> Boolean): String? = if (verifySignature(event)) null else "NIP-98 signature verify failed"

    private fun buildFullUrl(call: ApplicationCall): String? {
        val scheme = call.request.origin.scheme
        val rawHost = call.request.host()
        val hostNoPort = rawHost.substringBefore(":")
        val port = call.request.origin.serverPort
        if (!RelayHostValidator.matchesAuthority(hostNoPort, port)) return null
        val isDefaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
        val authority = if (isDefaultPort) hostNoPort else "$hostNoPort:$port"
        return "$scheme://$authority${call.request.uri}"
    }

    // Clients may omit the root slash in the NIP-98 `u` tag ("http://h" for "http://h/").
    @Suppress("NoComments")
    private fun withoutTrailingSlash(url: String): String {
        val q = url.indexOf('?')
        val path = if (q >= 0) url.substring(0, q) else url
        val rest = if (q >= 0) url.substring(q) else ""
        val trimmed = if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path
        return trimmed + rest
    }

    private fun stringParam(params: List<JsonNode>, index: Int, name: String): String {
        val node = params.getOrNull(index) ?: throw IllegalArgumentException("missing param: $name")
        if (!node.isTextual) throw IllegalArgumentException("param $name must be a string")
        return node.asText()
    }

    private fun stringParamOrEmpty(params: List<JsonNode>, index: Int): String = params.getOrNull(index)?.takeIf { it.isTextual }?.asText() ?: ""

    private fun intParam(params: List<JsonNode>, index: Int, name: String): Int {
        val node = params.getOrNull(index) ?: throw IllegalArgumentException("missing param: $name")
        if (!node.isInt && !node.canConvertToInt()) {
            throw IllegalArgumentException("param $name must be an integer")
        }
        return node.asInt()
    }

    private fun persist(ctx: Context) {
        LocalPreferences.saveSettingsToEncryptedStorage(Settings, ctx)
    }

    private suspend fun respondError(call: ApplicationCall, status: HttpStatusCode, message: String) {
        call.respondText(
            JacksonMapper.mapper.writeValueAsString(RpcResponse(error = message)),
            ContentType.Application.Json,
            status,
        )
    }

    private suspend fun respondJson(call: ApplicationCall, response: RpcResponse) {
        call.respondText(
            JacksonMapper.mapper.writeValueAsString(response),
            ContentType.Application.Json,
            HttpStatusCode.OK,
        )
    }
}
