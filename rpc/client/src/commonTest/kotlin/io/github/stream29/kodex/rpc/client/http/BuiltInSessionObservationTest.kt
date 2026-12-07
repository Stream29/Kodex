package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BuiltInSessionObservationTest {
    @Test fun oneAttemptPreservesTransportRejectionProtocolAndCancellationBoundaries() = runTest {
        val requests = mutableListOf<BusinessHttpRequest>()
        var closed = 0
        val route = AgentBusinessRoutes.getStateFlow
        val frame = BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, AgentStateSnapshot.Empty)
        val client = businessHttpClient(object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                requests += request
                val number = requests.size
                val code = when (number) {
                    2 -> BusinessErrorCode.BUSY
                    3 -> BusinessErrorCode.FORBIDDEN
                    else -> null
                }
                val bytes = when {
                    code != null -> BusinessJson.encode(
                        BusinessError.serializer(), BusinessError(code, request.requestId),
                    )
                    number == 4 -> "event: unsupported\ndata: null\n\n"
                    else -> frame
                }.encodeToByteArray()
                return object : BusinessHttpReply {
                    override val status = code?.status ?: 200
                    override val contentType = if (code == null) BusinessSseContentType else BusinessJsonContentType
                    override val requestId = request.requestId
                    private var position = 0
                    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
                        if (position == bytes.size) {
                            if (number == 5) awaitCancellation()
                            return -1
                        }
                        val count = minOf(length, bytes.size - position)
                        bytes.copyInto(destination, offset, position, position + count)
                        position += count
                        return count
                    }
                    override fun close() { closed++ }
                }
            }
        })
        val runtime = builtInSessionObservations(httpAgentBusiness(client, httpAgentPreview(client)))
        val agentId = AgentId(37)
        val delivered = mutableListOf<AgentStateSnapshot>()
        assertEquals(BusinessCallFailure.Transient, assertFailsWith<BusinessCallException> {
            runtime.getStateFlow(agentId).toList(delivered)
        }.failure)
        assertEquals(listOf<AgentStateSnapshot>(AgentStateSnapshot.Empty), delivered)
        assertEquals(1, requests.size)
        for (expected in listOf(BusinessErrorCode.BUSY, BusinessErrorCode.FORBIDDEN)) {
            val error = assertIs<BusinessCallFailure.Reported>(assertFailsWith<BusinessCallException> {
                runtime.getStateFlow(agentId).toList()
            }.failure).error
            assertEquals(expected, error.code)
            assertEquals(requests.last().requestId, error.requestId)
        }
        val invalid = assertFailsWith<InvalidSessionHttpReply> { runtime.getStateFlow(agentId).toList() }
        assertEquals(route.id, invalid.routeId)
        assertEquals(requests.last().requestId, invalid.requestId)
        assertEquals(4, requests.size)

        // Downstream first() stops collection; it is not a transport failure or an opportunity to retry.
        assertEquals(AgentStateSnapshot.Empty, runtime.getStateFlow(agentId).first())
        assertEquals(5, requests.size)
        assertEquals(5, closed)
        assertTrue(requests.all { !it.nonReplayable })
    }
}
