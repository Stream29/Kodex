@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, io.ktor.utils.io.InternalAPI::class)

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.websocket.ChannelConfig
import io.ktor.websocket.Frame
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.io.IOException
import libcurl.curl_easy_cleanup
import libcurl.curl_easy_init
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

val kodexCurlWebSocketTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("raw Close waits for both preceding Text and its own write") {
        withTimeout(5.seconds) {
            val started = Channel<Frame>()
            val finish = Channel<Unit>()
            val outgoing = curlWebSocketOutgoing(Channel(Channel.UNLIMITED), {}) { frame ->
                started.send(frame)
                finish.receive()
            }
            val text = Frame.Text("last message")
            val close = Frame.Close()
            outgoing.send(text)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { outgoing.send(close) }
            assertSame(text, started.receive())
            assertFalse(closing.isCompleted)
            finish.send(Unit)
            assertSame(close, started.receive())
            assertFalse(closing.isCompleted)
            finish.send(Unit)
            closing.await()
        }
    }

    test("a failed preceding write fails the queued Close without writing it") {
        withTimeout(5.seconds) {
            supervisorScope {
                val fail = CompletableDeferred<Unit>()
                val error = IOException("Text write failed")
                val outgoing = curlWebSocketOutgoing(Channel(Channel.UNLIMITED), {}) { frame ->
                    assertIs<Frame.Text>(frame)
                    fail.await()
                    throw error
                }
                outgoing.send(Frame.Text("last message"))
                val closing = async(start = CoroutineStart.UNDISPATCHED) { outgoing.send(Frame.Close()) }
                fail.complete(Unit)
                assertSame(error, assertFailsWith<IOException> { closing.await() })
            }
        }
    }

    test("writer cancellation wakes an independent Close sender") {
        withTimeout(5.seconds) {
            val owner = Job(coroutineContext.job)
            val started = CompletableDeferred<Unit>()
            val outgoing = CoroutineScope(coroutineContext + owner).curlWebSocketOutgoing(
                Channel(Channel.UNLIMITED), {},
            ) {
                started.complete(Unit)
                awaitCancellation()
            }
            val closing = async(start = CoroutineStart.UNDISPATCHED) { outgoing.send(Frame.Close()) }
            started.await()
            owner.cancelAndJoin()
            assertFailsWith<CancellationException> { closing.await() }
        }
    }

    test("raw session receives processor failure for an inactive WebSocket handle") {
        withTimeout(5.seconds) {
            supervisorScope {
                val handle = checkNotNull(curl_easy_init())
                try {
                    val processor = KodexCurlProcessor(coroutineContext)
                    try {
                        val body = KodexCurlWebSocketResponseBody(handle, ChannelConfig.UNLIMITED, Long.MAX_VALUE)
                        val raw = KodexCurlWebSocketSession(body, coroutineContext, ChannelConfig.UNLIMITED, processor)
                        val failure = assertFailsWith<IOException> { raw.outgoing.send(Frame.Close()) }
                        raw.coroutineContext.job.join()
                        assertSame(failure, raw.incoming.receiveCatching().exceptionOrNull())
                    } finally {
                        processor.close()
                        withContext(NonCancellable) { processor.cleanupCompleted.await() }
                    }
                } finally {
                    curl_easy_cleanup(handle)
                }
            }
        }
    }
}
