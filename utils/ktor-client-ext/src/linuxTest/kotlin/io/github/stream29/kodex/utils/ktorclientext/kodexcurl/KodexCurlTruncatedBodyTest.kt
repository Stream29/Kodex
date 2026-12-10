package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** B2 regression gate: no completion/body algorithm change before native reproduction. */
val kodexCurlTruncatedBodyTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("postHeaderTruncationMustNotBecomeSuccessfulEof") {
        withNativeHttpFixture("data: partial\n\n".encodeToByteArray(), 100) { fixture ->
            withFixtureClient { client ->
                client.prepareGet(fixture.url).execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    val body = response.bodyAsChannel()
                    withTimeout(5.seconds) { fixture.sent.await(); body.awaitContent() }
                    // The client has really received headers and partial body
                    // before the fixture closes its own socket.
                    fixture.closePeerAfterHeaders()
                    assertFailsWith<IOException> {
                        withTimeout(5.seconds) { body.readBuffer() }
                    }
                }
            }
        }
    }

    test("postHeaderSocketIdleTimeoutRemainsSeparateFromTruncation") {
        withNativeHttpFixture("data: partial\n\n".encodeToByteArray(), 100) { fixture ->
            withFixtureClient(socketTimeoutMillis = 200) { client ->
                client.prepareGet(fixture.url).execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    withTimeout(5.seconds) { fixture.sent.await() }
                    val failure = assertFailsWith<IOException> {
                        withTimeout(5.seconds) { response.bodyAsChannel().readBuffer() }
                    }
                    assertTrue(generateSequence<Throwable>(failure) { it.cause }
                        .any { it is SocketTimeoutException }, "Socket timeout must remain the channel failure cause")
                }
            }
        }
    }

    test("slow steady body progress resets the idle timeout") {
        val chunks = List(10) { "data: chunk $it\n\n".encodeToByteArray() }
        withNativeHttpFixture(chunks, chunkIntervalMillis = 200) { fixture ->
            // The whole body takes 1.8 s, well above the 1 s idle timeout.
            withFixtureClient(socketTimeoutMillis = 1_000) { client ->
                assertEquals(chunks.reduce { a, b -> a + b }.decodeToString(), client.readFixture(fixture))
            }
        }
    }

    test("a pending response does not block a second request on the same engine") {
        withNativeHttpFixture("first".encodeToByteArray(), 100) { first ->
            withNativeHttpFixture("second".encodeToByteArray()) { second ->
                withFixtureClient { client ->
                    coroutineScope {
                        val reading = CompletableDeferred<Unit>()
                        val pending = async {
                            client.prepareGet(first.url).execute { response ->
                                val body = response.bodyAsChannel()
                                body.awaitContent()
                                reading.complete(Unit)
                                body.readBuffer()
                            }
                        }
                        try {
                            withTimeout(5.seconds) { reading.await() }
                            assertEquals("second", client.readFixture(second))
                            assertTrue(pending.isActive, "First response must still be pending")
                        } finally {
                            pending.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    test("cancelling a real response closes the socket before the fixture closes it") {
        withNativeHttpFixture(listOf("partial".encodeToByteArray()), advertisedLength = 100, observeClientClose = true) { fixture ->
            withFixtureClient { client ->
                coroutineScope {
                    val reading = CompletableDeferred<Unit>()
                    val request = async {
                        client.prepareGet(fixture.url).execute { response ->
                            val body = response.bodyAsChannel()
                            body.awaitContent()
                            reading.complete(Unit)
                            body.readBuffer()
                        }
                    }
                    try {
                        withTimeout(5.seconds) { reading.await() }
                        request.cancelAndJoin()
                        fixture.awaitClientClose()
                    } finally {
                        request.cancelAndJoin()
                    }
                }
            }
        }
    }
}

private suspend fun HttpClient.readFixture(fixture: NativeHttpFixture): String = withTimeout(5.seconds) {
    prepareGet(fixture.url).execute { it.bodyAsChannel().readBuffer().readByteArray().decodeToString() }
}

private suspend fun withFixtureClient(
    socketTimeoutMillis: Long? = null,
    block: suspend (HttpClient) -> Unit,
) {
    val client = HttpClient(KodexCurl) {
        install(HttpTimeout) {
            connectTimeoutMillis = 1_000
            this.socketTimeoutMillis = socketTimeoutMillis
        }
    }
    val owner = client.engine.coroutineContext[Job]!!
    try {
        block(client)
    } finally {
        client.close()
        withContext(NonCancellable) { withTimeout(5.seconds) { owner.join() } }
    }
}
