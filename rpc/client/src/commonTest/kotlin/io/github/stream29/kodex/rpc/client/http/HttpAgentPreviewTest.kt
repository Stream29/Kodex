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
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.OutputPart
import io.github.stream29.kodex.rpc.models.OutputPresentation
import io.github.stream29.kodex.rpc.models.OutputSlot
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HttpAgentPreviewTest {
    private val agentId = AgentId(19)
    private val nonce = 9_007_199_254_740_997L
    private val textKey = TextKey("AAAAAAAAAAAAAAAAAAAAAA")

    @Test
    fun stateAndUtf8FollowTextRecoverFromAppliedOffsetAndPropagateTerminalError() = runTest {
        val active = AgentStateSnapshot.ActiveOutput.Message(
            nonce = nonce,
            presentation = OutputPresentation.Message(null),
            parts = listOf(OutputPart.Text(OutputSlot.MessageContent(0), textKey)),
        )
        val stateFrame = BusinessSse.frame(
            BusinessSseEvent.Snapshot,
            AgentBusinessRoutes.getStateFlow.responseSerializer,
            active,
        )
        val firstChunk = BusinessSse.frame(
            BusinessSseEvent.Text,
            AgentBusinessRoutes.followText.responseSerializer,
            "a中🙂",
        )
        val secondChunk = BusinessSse.frame(
            BusinessSseEvent.Text,
            AgentBusinessRoutes.followText.responseSerializer,
            "\r\n终",
        )

        val requests = mutableListOf<BusinessHttpRequest>()
        var textAttempts = 0
        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                requests.add(request)
                return when {
                    request.target == "/api/agents/19/state" -> reply(
                        request,
                        AgentBusinessRoutes.getState.encodeValue(active),
                    )
                    request.target == "/api/agents/19/state/changes" -> reply(
                        request,
                        stateFrame,
                        contentType = BusinessSseContentType,
                    )
                    request.target.startsWith("/api/agents/19/outputs/$nonce/parts/${textKey.value}?offset=") -> {
                        val attempt = textAttempts++
                        when (attempt) {
                            0 -> {
                                assertEquals("0", request.target.substringAfterLast('='))
                                // Tear the second frame before its terminating newline.
                                reply(request, firstChunk + secondChunk.dropLast(2), contentType = BusinessSseContentType, split = 1)
                            }
                            1 -> {
                                assertEquals("8", request.target.substringAfterLast('='))
                                val terminal = BusinessSse.frame(
                                    BusinessSseEvent.Error,
                                    BusinessError.serializer(),
                                    BusinessError(BusinessErrorCode.OUTPUT_NOT_CURRENT, request.requestId),
                                )
                                reply(request, secondChunk + terminal, contentType = BusinessSseContentType)
                            }
                            else -> error("Unexpected followText attempt $attempt")
                        }
                    }
                    else -> error("Unexpected target ${request.target}")
                }
            }
        }

        val preview = httpAgentPreview(businessHttpClient(transport))
        assertEquals(active, preview.getState(agentId))
        assertEquals(active, preview.getStateFlow(agentId).first())

        val collected = mutableListOf<String>()
        val failure = assertFailsWith<BusinessCallException> {
            preview.followText(agentId, nonce, textKey, 0u).toList(collected)
        }
        assertEquals(listOf("a中🙂", "\r\n终"), collected)
        val reported = assertIs<BusinessCallFailure.Reported>(failure.failure)
        assertEquals(BusinessErrorCode.OUTPUT_NOT_CURRENT, reported.error.code)
        assertTrue(requests.any { it.target.endsWith("?offset=0") })
        assertTrue(requests.any { it.target.endsWith("?offset=8") })
    }

    @Test
    fun followTextStopsCleanlyOnTakeWithoutReconnecting() = runTest {
        val firstChunk = BusinessSse.frame(
            BusinessSseEvent.Text,
            AgentBusinessRoutes.followText.responseSerializer,
            "hello",
        )
        val secondChunk = BusinessSse.frame(
            BusinessSseEvent.Text,
            AgentBusinessRoutes.followText.responseSerializer,
            " world",
        )
        var opened = 0
        val transport = object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                opened++
                return reply(request, firstChunk + secondChunk, contentType = BusinessSseContentType)
            }
        }

        val preview = httpAgentPreview(businessHttpClient(transport))
        val chunks = preview.followText(agentId, nonce, textKey, 0u).take(2).toList()
        assertEquals(listOf("hello", " world"), chunks)
        assertEquals(1, opened)
    }

    private fun reply(
        req: BusinessHttpRequest,
        text: String,
        status: Int = 200,
        contentType: String = BusinessJsonContentType,
        split: Int = Int.MAX_VALUE,
    ): BusinessHttpReply {
        val bytes = text.encodeToByteArray()
        return object : BusinessHttpReply {
            override val status: Int = status
            override val contentType: String = contentType
            override val requestId: String = req.requestId
            private var pos = 0

            override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
                if (pos == bytes.size) return -1
                val count = minOf(split, length, bytes.size - pos)
                bytes.copyInto(destination, offset, pos, pos + count)
                pos += count
                return count
            }

            override fun close() = Unit
        }
    }
}
