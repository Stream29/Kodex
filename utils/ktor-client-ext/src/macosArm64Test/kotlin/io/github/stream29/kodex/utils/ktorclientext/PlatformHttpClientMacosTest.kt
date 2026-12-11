@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.ktorclientext

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readLine
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.posix.AF_INET
import platform.posix.EAGAIN
import platform.posix.EWOULDBLOCK
import platform.posix.F_SETFL
import platform.posix.MSG_DONTWAIT
import platform.posix.O_NONBLOCK
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val platformHttpClientMacosTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("macosArm64 createPlatformHttpClient supports >6 concurrent HTTP/1.1 streaming connections without stalling") {
        val client = createPlatformHttpClient()
        try {
            assertEquals("DarwinClientEngine", client.engine::class.simpleName)
            assertTrue(HttpTimeoutCapability in client.engine.supportedCapabilities)
            assertTrue(SSECapability in client.engine.supportedCapabilities)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)

            withContext(Dispatchers.IO) {
                coroutineScope {
                    val listener = socket(AF_INET, SOCK_STREAM, 0)
                    check(listener >= 0) { "socket failed: $errno" }
                    val releaseStreams = CompletableDeferred<Unit>()
                    try {
                        check(fcntl(listener, F_SETFL, O_NONBLOCK) != -1)
                        val port = memScoped {
                            val address = alloc<sockaddr_in>().apply {
                                sin_len = sizeOf<sockaddr_in>().convert()
                                sin_family = AF_INET.convert()
                                sin_port = 0u
                                val addrBytes = sin_addr.ptr.reinterpret<UByteVar>()
                                addrBytes[0] = 127u
                                addrBytes[1] = 0u
                                addrBytes[2] = 0u
                                addrBytes[3] = 1u
                            }
                            check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0)
                            check(listen(listener, 32) == 0)
                            val len = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
                            check(getsockname(listener, address.ptr.reinterpret(), len.ptr) == 0)
                            val portBytes = address.ptr.reinterpret<UByteVar>()
                            // sin_len (1B), sin_family (1B), sin_port (2B big-endian at offset 2..3)
                            (portBytes[2].toInt() shl 8) or portBytes[3].toInt()
                        }

                        val acceptLoop = launch(Dispatchers.IO) {
                            repeat(10) { idx ->
                                var peer: Int
                                while (true) {
                                    peer = accept(listener, null, null)
                                    if (peer >= 0) break
                                    val error = errno
                                    check(error == EAGAIN || error == EWOULDBLOCK) { "accept failed: $error" }
                                    delay(5)
                                }
                                // The child takes ownership even if cancellation races with accept.
                                launch(start = CoroutineStart.UNDISPATCHED) peerHandler@{
                                    try {
                                        yield()
                                        memScoped {
                                            val enabled = alloc<IntVar>().apply { value = 1 }
                                            check(setsockopt(peer, SOL_SOCKET, SO_NOSIGPIPE, enabled.ptr, sizeOf<IntVar>().convert()) == 0)
                                        }
                                        val buf = ByteArray(1024)
                                        while (true) {
                                            val n = buf.usePinned { pinned ->
                                                recv(peer, pinned.addressOf(0), buf.size.convert(), MSG_DONTWAIT)
                                            }
                                            if (n > 0) break
                                            if (n == 0L) return@peerHandler
                                            val error = errno
                                            check(error == EAGAIN || error == EWOULDBLOCK) { "recv failed: $error" }
                                            delay(5)
                                        }
                                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: ok-$idx\n\n"
                                            .encodeToByteArray()
                                        resp.usePinned { pinned -> send(peer, pinned.addressOf(0), resp.size.convert(), 0) }
                                        releaseStreams.await()
                                    } finally {
                                        close(peer)
                                    }
                                }
                            }
                        }

                        val firstLines = (0 until 10).map { CompletableDeferred<String?>() }
                        val readers = (0 until 10).map { idx ->
                            launch {
                                client.prepareGet("http://127.0.0.1:$port/stream/$idx").execute { response ->
                                    firstLines[idx].complete(response.bodyAsChannel().readLine())
                                    releaseStreams.await()
                                }
                            }
                        }

                        try {
                            withTimeout(8.seconds) {
                                val lines = firstLines.awaitAll()
                                assertEquals(10, lines.size)
                                assertTrue(lines.all { it?.startsWith("data: ok-") == true })
                            }
                        } finally {
                            releaseStreams.complete(Unit)
                            readers.forEach { it.cancel() }
                            withContext(NonCancellable) { acceptLoop.cancelAndJoin() }
                        }
                    } finally {
                        close(listener)
                    }
                }
            }
        } finally {
            client.close()
        }
    }
}
