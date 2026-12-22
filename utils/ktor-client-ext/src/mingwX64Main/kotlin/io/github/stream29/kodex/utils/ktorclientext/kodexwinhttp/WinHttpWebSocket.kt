/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.core.*
import io.ktor.websocket.*
import kotlinx.cinterop.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.windows.DWORD
import platform.windows.ERROR_IO_PENDING
import platform.windows.NO_ERROR
import platform.winhttp.*
import kotlin.coroutines.CoroutineContext

// The WebSocket protocol limit in bytes of UTF-8
private const val MAX_CLOSE_REASON_LENGTH = 123

private object WinHttpWebSocketBuffer {
    val BinaryMessage = WINHTTP_WEB_SOCKET_BINARY_MESSAGE_BUFFER_TYPE
    val BinaryFragment = WINHTTP_WEB_SOCKET_BINARY_FRAGMENT_BUFFER_TYPE
    val TextMessage = WINHTTP_WEB_SOCKET_UTF8_MESSAGE_BUFFER_TYPE
    val TextFragment = WINHTTP_WEB_SOCKET_UTF8_FRAGMENT_BUFFER_TYPE
    val Close = WINHTTP_WEB_SOCKET_CLOSE_BUFFER_TYPE
}

@OptIn(ExperimentalForeignApi::class, InternalAPI::class)
internal class WinHttpWebSocket(
    private val wsState: WinHttpHandleState,
    callContext: CoroutineContext,
    channelsConfig: WebSocketChannelsConfig
) : WebSocketSession, Closeable {

    private val socketJob = Job(callContext[Job])

    override val coroutineContext: CoroutineContext = callContext + socketJob

    private val _incoming = Channel.from<Frame>(channelsConfig.incoming)
    private val _outgoing = Channel.from<Frame>(channelsConfig.outgoing)
    override var masking: Boolean
        get() = true
        set(_) {}

    override var maxFrameSize: Long
        get() = Long.MAX_VALUE
        set(_) {}

    override val incoming: ReceiveChannel<Frame>
        get() = _incoming

    override val outgoing: SendChannel<Frame>

    override val extensions: List<WebSocketExtension<*>>
        get() = emptyList()

    init {
        socketJob.invokeOnCompletion {
            close(it)
        }

        // Start receiving frames
        launch {
            val readBuffer = ByteArray(4096)
            while (currentCoroutineContext().isActive) {
                val status = receiveNextFrame(readBuffer)
                onFrame(status, readBuffer)
                if (status.bufferType == WinHttpWebSocketBuffer.Close) break
            }
        }

        // Start sending frames
        val writer = async {
            for (frame in _outgoing) {
                sendFrame(frame)
                if (frame is Frame.Close) return@async frame
            }
            null
        }
        outgoing = object : SendChannel<Frame> by _outgoing {
            override suspend fun send(element: Frame) {
                _outgoing.send(element)
                // Ktor sends Close directly to raw.outgoing before cancelling the raw session.
                // Await only the FIFO writer, never the session job that owns it.
                if (element is Frame.Close) {
                    check(writer.await() === element) { "WebSocket writer exited before sending this Close" }
                }
            }
        }
    }

    private suspend fun receiveNextFrame(buffer: ByteArray): WinHttpWebSocketStatus {
        return wsState.awaitOperation(
            status = WinHttpCallbackStatus.ReadComplete,
            errorMessage = ERROR_FAILED_TO_RECEIVE_FRAME,
            buffer = buffer,
            length = buffer.size,
            result = { info, length ->
                check(info != null && length >= sizeOf<WINHTTP_WEB_SOCKET_STATUS>().convert<DWORD>()) {
                    "Invalid WinHTTP WebSocket status payload length: $length"
                }
                val status = info.reinterpret<WINHTTP_WEB_SOCKET_STATUS>().pointed
                WinHttpWebSocketStatus(status.eBufferType, status.dwBytesTransferred.toInt())
            }
        ) { hWebSocket, pinned ->
            val error = WinHttpWebSocketReceive(hWebSocket, pinned?.addressOf(0), buffer.size.convert(), null, null)
            if (error != 0u) throw getWinHttpException(ERROR_FAILED_TO_RECEIVE_FRAME, error)
        }
    }

    private suspend fun onFrame(status: WinHttpWebSocketStatus, readBuffer: ByteArray) {
        when (status.bufferType) {
            WinHttpWebSocketBuffer.BinaryMessage -> {
                val data = readBuffer.copyOf(status.size)
                _incoming.send(Frame.Binary(fin = true, data = data))
            }

            WinHttpWebSocketBuffer.BinaryFragment -> {
                val data = readBuffer.copyOf(status.size)
                _incoming.send(Frame.Binary(fin = false, data = data))
            }

            WinHttpWebSocketBuffer.TextMessage -> {
                val data = readBuffer.copyOf(status.size)
                _incoming.send(Frame.Text(fin = true, data = data))
            }

            WinHttpWebSocketBuffer.TextFragment -> {
                val data = readBuffer.copyOf(status.size)
                _incoming.send(Frame.Text(fin = false, data = data))
            }

            WinHttpWebSocketBuffer.Close -> {
                // A close message carries no payload in the receive buffer: the status and reason must be queried
                val closeReason = queryCloseReason()
                _incoming.send(closeReason?.let { Frame.Close(it) } ?: Frame.Close(readBuffer.copyOf(status.size)))
            }
        }
    }

    private suspend fun sendFrame(frame: Frame) {
        when (frame.frameType) {
            FrameType.TEXT -> {
                val type = if (frame.fin) {
                    WINHTTP_WEB_SOCKET_UTF8_MESSAGE_BUFFER_TYPE
                } else {
                    WINHTTP_WEB_SOCKET_UTF8_FRAGMENT_BUFFER_TYPE
                }
                sendFrame(type, frame.data)
            }

            FrameType.BINARY -> {
                val type = if (frame.fin) {
                    WINHTTP_WEB_SOCKET_BINARY_MESSAGE_BUFFER_TYPE
                } else {
                    WINHTTP_WEB_SOCKET_BINARY_FRAGMENT_BUFFER_TYPE
                }
                sendFrame(type, frame.data)
            }

            FrameType.PING,
            FrameType.PONG -> {
                throw UnsupportedOperationException(
                    "WinHTTP WebSocket does not support sending ${frame.frameType} frames."
                )
            }

            FrameType.CLOSE -> {
                val data = buildPacket { writeFully(frame.data) }
                val code = if (frame.data.isEmpty()) WINHTTP_WEB_SOCKET_SUCCESS_CLOSE_STATUS.toInt() else data.readShort().toInt()
                val reason = data.readText()
                sendClose(code, reason)
                if (socketJob.complete()) closeOutgoing(null)
            }
        }
    }

    private suspend fun sendFrame(
        type: WINHTTP_WEB_SOCKET_BUFFER_TYPE,
        buffer: ByteArray
    ) {
        wsState.awaitOperation(
            status = WinHttpCallbackStatus.WriteComplete,
            errorMessage = "Unable to send WebSocket frame",
            buffer = buffer,
            length = buffer.size,
            result = { _, _ -> }
        ) { hWebSocket, pinned ->
            val error = WinHttpWebSocketSend(hWebSocket, type, pinned?.addressOf(0), buffer.size.convert())
            if (error != 0u) throw getWinHttpException("Unable to send data to WebSocket", error)
        }
    }

    private suspend fun sendClose(code: Int, reason: String) {
        val reasonBytes = reason.ifEmpty { null }?.toByteArray()
        wsState.awaitOperation(
            status = WinHttpCallbackStatus.ShutdownComplete,
            errorMessage = "Unable to close WebSocket",
            buffer = reasonBytes,
            length = reasonBytes?.size ?: 0,
            result = { _, _ -> }
        ) { hWebSocket, pinned ->
            val error = WinHttpWebSocketShutdown(
                hWebSocket,
                code.convert(),
                pinned?.addressOf(0),
                reasonBytes?.size?.convert() ?: 0u
            )
            if (error != NO_ERROR.toUInt() && error != ERROR_IO_PENDING.toUInt()) {
                throw getWinHttpException("Unable to close WebSocket", error)
            }
        }
    }

    private fun queryCloseReason(): CloseReason? = wsState.withHandleOrNull { hWebSocket ->
        memScoped {
            val status = alloc<UShortVar>()
            val reason = allocArray<ByteVar>(MAX_CLOSE_REASON_LENGTH)
            val reasonLengthConsumed = alloc<UIntVar>()

            if (WinHttpWebSocketQueryCloseStatus(
                    hWebSocket,
                    status.ptr,
                    reason,
                    MAX_CLOSE_REASON_LENGTH.convert(),
                    reasonLengthConsumed.ptr
                ) != 0u
            ) {
                return@memScoped null
            }

            CloseReason(
                code = status.value.convert<Short>(),
                message = reason.readBytes(reasonLengthConsumed.value.toInt()).decodeToString()
            )
        }
    }

    override suspend fun flush() = Unit

    @Deprecated(
        "Use cancel() instead.",
        ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
        level = DeprecationLevel.ERROR
    )
    override fun terminate() = close()

    override fun close() {
        socketJob.cancel()
    }

    private fun closeOutgoing(cause: Throwable?) {
        _outgoing.close(cause)
        _outgoing.cancel()
    }

    private fun close(cause: Throwable?) {
        _incoming.close(cause)
        closeOutgoing(cause)
        wsState.closeHandle()
    }

    companion object {
        private const val ERROR_FAILED_TO_RECEIVE_FRAME = "Failed to receive frame"
    }

    private class WinHttpWebSocketStatus(val bufferType: UInt, val size: Int)
}
