package com.greenart7c3.citrine.server

import io.ktor.http.Headers
import io.ktor.http.RequestConnectionPoint
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.ApplicationRequest
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel

internal class RecordingWebSocketSession(
    val remoteHost: String = "127.0.0.1",
    val remoteAddress: String = remoteHost,
    val requestHost: String = "127.0.0.1",
    val requestPort: Int = 4869,
    val requestHeaders: Headers = Headers.Empty,
) {
    val sentFrames: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
    private val outgoingChannel = Channel<Frame>(Channel.UNLIMITED)

    val session: DefaultWebSocketServerSession = buildSessionProxy()

    fun closeOutgoing() {
        outgoingChannel.close()
    }

    private fun buildLocalPoint(): RequestConnectionPoint = Proxy.newProxyInstance(
        RequestConnectionPoint::class.java.classLoader,
        arrayOf(RequestConnectionPoint::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getRemoteHost" -> remoteHost
            "getRemoteAddress" -> remoteAddress
            "getServerHost" -> requestHost
            "getServerPort" -> requestPort
            "getScheme" -> "http"
            else -> defaultValue(method.returnType)
        }
    } as RequestConnectionPoint

    private fun buildCall(): ApplicationCall {
        val localPoint = buildLocalPoint()
        val request = Proxy.newProxyInstance(
            ApplicationRequest::class.java.classLoader,
            arrayOf(ApplicationRequest::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getLocal" -> localPoint
                "getHeaders" -> requestHeaders
                else -> defaultValue(method.returnType)
            }
        } as ApplicationRequest

        return Proxy.newProxyInstance(
            ApplicationCall::class.java.classLoader,
            arrayOf(ApplicationCall::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getRequest" -> request
                else -> defaultValue(method.returnType)
            }
        } as ApplicationCall
    }

    private fun buildSessionProxy(): DefaultWebSocketServerSession {
        val call = buildCall()
        return Proxy.newProxyInstance(
            DefaultWebSocketServerSession::class.java.classLoader,
            arrayOf(DefaultWebSocketServerSession::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getCall" -> call
                "getOutgoing" -> outgoingChannel as SendChannel<Frame>
                "send" -> {
                    val frame = args?.firstOrNull()
                    if (frame is Frame.Text) {
                        sentFrames.add(frame.readText())
                    }
                    Unit
                }
                else -> defaultValue(method.returnType)
            }
        } as DefaultWebSocketServerSession
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Double::class.javaPrimitiveType -> 0.0
        Float::class.javaPrimitiveType -> 0f
        else -> null
    }
}

internal fun recordingConnection(
    scope: CoroutineScope,
    users: MutableSet<String> = mutableSetOf(),
    remoteHost: String = "127.0.0.1",
    remoteAddress: String = remoteHost,
    requestHost: String = "127.0.0.1",
    requestPort: Int = 4869,
    requestHeaders: Headers = Headers.Empty,
): Pair<Connection, RecordingWebSocketSession> {
    val recording = RecordingWebSocketSession(
        remoteHost = remoteHost,
        remoteAddress = remoteAddress,
        requestHost = requestHost,
        requestPort = requestPort,
        requestHeaders = requestHeaders,
    )
    return Connection(recording.session, scope, users = users) to recording
}
