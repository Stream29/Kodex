package io.github.stream29.kodex.rpc.inmemory

import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InMemoryBusinessHttpTransportTest {
    @Test
    fun unaryRequestReadsChunkedBodyToEof() = runTest {
        val transport = InMemoryBusinessHttpTransport { request ->
            assertEquals(BusinessHttpMethod.GET, request.method)
            assertEquals("/api/oauth/attempts/${ref.value}", request.target)
            assertEquals(BusinessJsonContentType, request.accept)
            jsonResponse(request)
        }

        assertEquals(OAuthAttemptState.Processing, businessHttpClient("9.8.7", transport).readAttempt())
    }

    @Test
    fun cancellingHeaderWaitStopsHandlerWithoutCancellingOwner() = runTest {
        val handling = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val client = InMemoryBusinessHttpTransport {
            try {
                handling.complete(Unit)
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }.clientWithOwner(this)

        val call = async { client.readAttempt() }
        handling.await()
        call.cancelAndJoin()
        stopped.await()
        assertTrue(coroutineContext.job.isActive)
    }

    @Test
    fun closingStreamStopsOnlyItsProducer() = runTest {
        val route = GlobalBusinessRoutes.unifiedSessionCatalogNonce
        val frame = BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, 42L)
        val stopped = CompletableDeferred<Unit>()
        val client = InMemoryBusinessHttpTransport { request ->
            if (request.accept == "text/event-stream") {
                InMemoryBusinessHttpTransport.Response(200, BusinessSseContentType, request.requestId, flow {
                    try {
                        emit(frame.encodeToByteArray())
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                })
            } else {
                jsonResponse(request)
            }
        }.clientWithOwner(this)

        assertEquals(42L, client.snapshots(route, Unit, Unit).first())
        stopped.await()
        assertEquals(OAuthAttemptState.Processing, client.readAttempt())
    }

    @Test
    fun cancellingOwnerUnblocksBodyReaderInAnotherScope() = runTest {
        val ownerJob = Job(coroutineContext.job)
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val bodyStarted = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val client = InMemoryBusinessHttpTransport { request ->
            InMemoryBusinessHttpTransport.Response(200, BusinessJsonContentType, request.requestId, flow {
                try {
                    bodyStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            })
        }.clientWithOwner(owner)

        try {
            val call = async { client.readAttempt() }
            bodyStarted.await()
            yield() // Let the caller enter its body read before cancelling the separate owner.
            ownerJob.cancelAndJoin()
            assertFailsWith<CancellationException> { call.await() }
            assertTrue(stopped.isCompleted)
        } finally {
            ownerJob.cancel()
        }
    }

    private val ref = AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")
    private val attempt = GlobalBusinessRoutes.getOAuthAttempt

    private suspend fun BusinessHttpClient.readAttempt(): OAuthAttemptState =
        unary(attempt, BusinessParameters.Attempt(ref), Unit)

    private fun jsonResponse(request: BusinessHttpRequest): InMemoryBusinessHttpTransport.Response =
        InMemoryBusinessHttpTransport.Response(200, BusinessJsonContentType, request.requestId, flow {
            for (byte in attempt.encodeValue(OAuthAttemptState.Processing).encodeToByteArray()) {
                emit(byteArrayOf(byte))
            }
        })

    // Separate the reply owner's lifetime from the coroutine waiting for headers or reading the body.
    private fun InMemoryBusinessHttpTransport.clientWithOwner(replyOwner: CoroutineScope): BusinessHttpClient =
        businessHttpClient("9.8.7", object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply =
                this@clientWithOwner.open(replyOwner, request)
        })
}
