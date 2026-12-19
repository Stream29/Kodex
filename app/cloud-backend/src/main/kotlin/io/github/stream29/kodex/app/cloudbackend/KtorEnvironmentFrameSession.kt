package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.environment.host.EnvironmentClose
import io.github.stream29.kodex.environment.host.EnvironmentFrame
import io.github.stream29.kodex.environment.host.EnvironmentFrameSession
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.converter
import io.ktor.server.websocket.sendSerialized
import io.ktor.util.reflect.typeInfo
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close

internal class KtorEnvironmentFrameSession(private val session: DefaultWebSocketServerSession) : EnvironmentFrameSession {
    override suspend fun receive(): EnvironmentFrame? {
        val received = session.incoming.receiveCatching()
        received.exceptionOrNull()?.let { throw it }
        return when (val frame = received.getOrNull() ?: return null) {
            is Frame.Text -> EnvironmentFrame.Text(frame.fin, frame.data)
            is Frame.Binary -> EnvironmentFrame.Binary(frame.fin, frame.data)
            is Frame.Ping -> EnvironmentFrame.Ping
            is Frame.Pong -> EnvironmentFrame.Pong
            is Frame.Close -> EnvironmentFrame.Close
        }
    }

    override suspend fun send(frame: EnvironmentFrame) {
        session.send(when (frame) {
            is EnvironmentFrame.Text -> Frame.Text(frame.fin, frame.data)
            is EnvironmentFrame.Binary -> Frame.Binary(frame.fin, frame.data)
            else -> error("Only text and binary data frames may be sent by the environment channel.")
        })
    }

    override suspend fun sendControl(frame: EnvironmentControlFrame) = session.sendOutboundControlFrame(frame)
    override suspend fun awaitClose() = session.closeReason.await()?.let { EnvironmentClose(it.code, it.message) }
    override suspend fun close(reason: EnvironmentClose) = session.close(CloseReason(reason.code, reason.message))
}

private val DefaultEnvironmentWsConverter: KotlinxWebsocketSerializationConverter =
    KotlinxWebsocketSerializationConverter(EnvironmentControlJson)

private suspend fun DefaultWebSocketServerSession.sendOutboundControlFrame(frame: EnvironmentControlFrame) {
    if (converter != null) {
        sendSerialized<EnvironmentControlFrame>(frame)
    } else {
        send(DefaultEnvironmentWsConverter.serialize(Charsets.UTF_8, typeInfo<EnvironmentControlFrame>(), frame))
    }
}
