/*
 * Derived from Ktor's Curl client engine.
 * Copyright 2014-2026 JetBrains s.r.o and contributors.
 * Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import io.ktor.websocket.*
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import libcurl.*
import kotlin.coroutines.CoroutineContext

@OptIn(InternalAPI::class, ExperimentalForeignApi::class)
internal class KodexCurlWebSocketSession(
    private val websocket: KodexCurlWebSocketResponseBody,
    callContext: CoroutineContext,
    outgoingFramesConfig: ChannelConfig,
    private val curlProcessor: KodexCurlProcessor,
) : WebSocketSession, Closeable {
    private val socketJob = Job(callContext[Job])

    override val coroutineContext: CoroutineContext = callContext + socketJob + CoroutineName("kodex-curl-ws")
    override var masking: Boolean
        get() = true
        set(_) {}

    override var maxFrameSize: Long
        get() = websocket.maxFrameSize
        set(value) {
            websocket.maxFrameSize = value
        }

    override val incoming: ReceiveChannel<Frame>
        get() = websocket.incoming

    override val outgoing: SendChannel<Frame> = curlWebSocketOutgoing(
        frames = Channel.from(outgoingFramesConfig),
        onCompletion = { cause ->
            websocket.close(cause)
            curlProcessor.cancelWebSocket(websocket)
            if (cause == null) socketJob.complete() else socketJob.completeExceptionally(cause)
        },
        write = ::sendNextFrame,
    )

    override val extensions: List<WebSocketExtension<*>>
        get() = emptyList()

    private suspend fun sendNextFrame(frame: Frame) {
        val flags = if (frame.fin) 0 else CURLWS_CONT
        when (frame.frameType) {
            FrameType.BINARY -> sendFrame(CURLWS_BINARY or flags, frame.data)
            FrameType.TEXT -> sendFrame(CURLWS_TEXT or flags, frame.data)
            FrameType.PING -> sendFrame(CURLWS_PING or flags, frame.data)
            FrameType.PONG -> sendFrame(CURLWS_PONG or flags, frame.data)
            FrameType.CLOSE -> sendFrame(CURLWS_CLOSE or flags, frame.data)
        }
    }

    private suspend fun sendFrame(flags: Int, data: ByteArray) {
        curlProcessor.sendWebSocketFrame(websocket, flags, data)
    }

    override suspend fun flush() = Unit

    @Deprecated(
        "Use cancel() instead.",
        ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
        level = DeprecationLevel.ERROR,
    )
    override fun terminate() {
        socketJob.cancel()
    }

    override fun close() {
        outgoing.close()
    }
}

internal fun CoroutineScope.curlWebSocketOutgoing(
    frames: Channel<Frame>,
    onCompletion: (Throwable?) -> Unit,
    write: suspend (Frame) -> Unit,
): SendChannel<Frame> {
    val writer = async(CoroutineName("kodex-curl-ws-outgoing")) {
        for (frame in frames) {
            write(frame)
            if (frame is Frame.Close) return@async frame
        }
        null
    }
    writer.invokeOnCompletion { cause ->
        frames.close(cause)
        frames.cancel()
        onCompletion(cause)
    }
    return object : SendChannel<Frame> by frames {
        override suspend fun send(element: Frame) {
            frames.send(element)
            // Ktor sends Close directly to raw.outgoing before cancelling the raw session.
            // Await only the FIFO writer, never the session job that owns it.
            if (element is Frame.Close) {
                check(writer.await() === element) { "WebSocket writer exited before sending this Close" }
            }
        }
    }
}
