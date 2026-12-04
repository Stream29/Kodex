package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.HttpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.models.ActiveTextMaxChunkBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFieldBytes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OutputPart
import io.github.stream29.kodex.rpc.models.OutputPresentation
import io.github.stream29.kodex.rpc.models.OutputSlot
import io.github.stream29.kodex.rpc.models.OutputToolKind
import io.github.stream29.kodex.rpc.models.ShellSessionState
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HttpOutputTest {
    private val agentId = AgentId(55)
    private val keyA = TextKey("AAAAAAAAAAAAAAAAAAAAAA")
    private val keyB = TextKey("AAAAAAAAAAAAAAAAAAAAAQ")
    private val keyC = TextKey("AAAAAAAAAAAAAAAAAAAAAg")

    @Test
    fun multiFieldStreamingKeyReplacementAndNonceDetachWithoutWaitingForEof() = runTest {
        val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
        val streams = mutableMapOf<Pair<Long, TextKey>, MutableSharedFlow<String>>()
        val cancelledStreams = mutableListOf<Pair<Long, TextKey>>()
        val openCounts = mutableMapOf<Pair<Long, TextKey>, Int>()

        val preview = object : HttpAgentPreview {
            override suspend fun getState(agentId: AgentId): AgentStateSnapshot = state.value
            override fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot> = state
            override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> = flow {
                val id = nonce to textKey
                openCounts[id] = (openCounts[id] ?: 0) + 1
                val src = streams.getOrPut(id) { MutableSharedFlow(replay = 16) }
                try {
                    src.collect { emit(it) }
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    cancelledStreams.add(id)
                    throw cancelled
                }
            }
        }

        val business = httpAgentBusiness(DummyHttpClient(), preview)
        val output = backgroundScope.openHttpOutput(agentId, business)
        runCurrent()
        assertEquals(AgentStateSnapshot.Empty, output.snapshot.value)

        // Start ActiveOutput with two text fields and an image placeholder.
        val snap1 = AgentStateSnapshot.ActiveOutput.Message(
            nonce = 101L,
            presentation = OutputPresentation.Message(MessageRole.Assistant),
            parts = listOf(
                OutputPart.Text(OutputSlot.MessageContent(0), keyA),
                OutputPart.ImagePlaceholder(OutputSlot.MessageContent(1)),
                OutputPart.Text(OutputSlot.MessageContent(2), keyB),
            ),
        )
        state.value = snap1
        runCurrent()

        streams.getValue(101L to keyA).emit("Hello ")
        streams.getValue(101L to keyB).emit("Second")
        runCurrent()

        val preview1 = output.preview.value
        assertEquals(
            listOf(
                HttpOutputPartState.Text(OutputSlot.MessageContent(0), "Hello "),
                HttpOutputPartState.ImagePlaceholder(OutputSlot.MessageContent(1)),
                HttpOutputPartState.Text(OutputSlot.MessageContent(2), "Second"),
            ),
            preview1.parts,
        )
        val displayMsg = assertIs<KodexAgentStateValue.RequestResponse.Message>(output.displayState.value)
        assertTrue(displayMsg.events.replayCache.isNotEmpty())

        // Replace only keyA with keyC (prefix changed); keyB must stay open without reopening!
        state.value = snap1.copy(
            parts = listOf(
                OutputPart.Text(OutputSlot.MessageContent(0), keyC),
                OutputPart.ImagePlaceholder(OutputSlot.MessageContent(1)),
                OutputPart.Text(OutputSlot.MessageContent(2), keyB),
            ),
        )
        runCurrent()
        assertTrue((101L to keyA) in cancelledStreams)
        assertEquals(1, openCounts[101L to keyB])
        assertEquals(1, openCounts[101L to keyC])

        // Late chunk on old keyA cannot touch slot 0; new keyC starts from empty.
        streams.getValue(101L to keyA).emit("STALE")
        streams.getValue(101L to keyC).emit("Replaced")
        runCurrent()
        assertEquals(
            HttpOutputPartState.Text(OutputSlot.MessageContent(0), "Replaced"),
            output.preview.value.parts[0],
        )

        // Detach to AssistantMessage: must cancel remaining streams immediately without waiting for EOF.
        state.value = AgentStateSnapshot.AssistantMessage
        runCurrent()
        assertTrue((101L to keyB) in cancelledStreams)
        assertTrue((101L to keyC) in cancelledStreams)
        assertTrue(output.preview.value.parts.isEmpty())
        assertEquals(KodexAgentStateValue.AssistantMessage, output.displayState.value)

        output.close()
    }

    @Test
    fun unavailableFieldAndClientCapacityOverflowDegradeWithoutFailingOutput() = runTest {
        val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
        val streams = mutableMapOf<Pair<Long, TextKey>, MutableSharedFlow<String>>()
        val failSecond = MutableSharedFlow<String>(replay = 0)

        val preview = object : HttpAgentPreview {
            override suspend fun getState(agentId: AgentId): AgentStateSnapshot = state.value
            override fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot> = state
            override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> = flow {
                if (textKey == keyB) {
                    throw BusinessCallException(
                        BusinessCallFailure.Reported(BusinessError(BusinessErrorCode.OUTPUT_NOT_RETAINED, "req-1")),
                    )
                }
                streams.getOrPut(nonce to textKey) { MutableSharedFlow(replay = 16) }.collect { emit(it) }
                failSecond.collect { emit(it) }
            }
        }

        val business = httpAgentBusiness(DummyHttpClient(), preview)
        val output = backgroundScope.openHttpOutput(agentId, business)
        state.value = AgentStateSnapshot.ActiveOutput.Message(
            nonce = 202L,
            presentation = OutputPresentation.Message(MessageRole.Assistant),
            parts = listOf(
                OutputPart.Text(OutputSlot.MessageContent(0), keyA),
                OutputPart.Text(OutputSlot.MessageContent(1), keyB),
            ),
        )
        runCurrent()

        // Field B degraded immediately on OUTPUT_NOT_RETAINED while Field A stays healthy.
        assertEquals(
            HttpOutputPartState.Text(OutputSlot.MessageContent(1), "", unavailable = true),
            output.preview.value.parts[1],
        )

        // Exceed ActiveTextMaxFieldBytes on Field A in bounded chunks.
        val chunk = "x".repeat(ActiveTextMaxChunkBytes)
        val iterations = (ActiveTextMaxFieldBytes / ActiveTextMaxChunkBytes) + 1
        repeat(iterations) {
            streams.getValue(202L to keyA).emit(chunk)
            runCurrent()
        }
        assertEquals(
            HttpOutputPartState.Text(OutputSlot.MessageContent(0), "x".repeat(ActiveTextMaxFieldBytes), unavailable = true),
            output.preview.value.parts[0],
        )

        output.close()
    }

    @Test
    fun nonTextPlaceholdersToolProgressUnknownAndUnbindWithoutEof() = runTest {
        val state = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
        val toolStream = MutableSharedFlow<String>(replay = 4)
        var unmountedCleanly = false

        val preview = object : HttpAgentPreview {
            override suspend fun getState(agentId: AgentId): AgentStateSnapshot = state.value
            override fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot> = state
            override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> = flow {
                try {
                    toolStream.collect { emit(it) }
                } catch (cancelled: CancellationException) {
                    unmountedCleanly = true
                    throw cancelled
                }
            }
        }

        val http = DummyHttpClient(state)
        val binding = backgroundScope.bindHttpAgentRuntimeWithPreview(agentId, httpAgentBusiness(http, preview)) { throw it }
        try {
            val output = requireNotNull(binding.previewState)
            state.value = AgentStateSnapshot.ActiveOutput.AgentMessage(
                nonce = 303L,
                presentation = OutputPresentation.AgentMessage("parent", "child"),
                parts = listOf(OutputPart.EncryptedPlaceholder(OutputSlot.AgentMessageContent(0))),
            )
            runCurrent()
            assertEquals(
                listOf(HttpOutputPartState.EncryptedPlaceholder(OutputSlot.AgentMessageContent(0))),
                output.preview.value.parts,
            )
            assertIs<KodexAgentStateValue.RequestResponse.AgentMessage>(output.displayState.value)

            state.value = AgentStateSnapshot.ActiveOutput.ToolCall(
                nonce = 304L,
                presentation = OutputPresentation.Tool(OutputToolKind.WebSearch, "ws_1", "hosted_web_search", "Searching the web", "searching"),
                parts = listOf(OutputPart.Text(OutputSlot.ToolInput("ws_1"), keyA)),
            )
            runCurrent()
            toolStream.emit("""{"q":"kodex"}""")
            runCurrent()
            val toolDisplay = assertIs<KodexAgentStateValue.RequestResponse.ToolCall>(output.displayState.value)
            assertTrue(toolDisplay.events.replayCache.any { it is ResponsesStreamEvent.WebSearchCallSearching })

            state.value = AgentStateSnapshot.ActiveOutput.Unknown(
                nonce = 305L,
                presentation = OutputPresentation.Unknown(OutputPresentation.UnknownDiagnostic(JsonPrimitive("diag"))),
                parts = emptyList(),
            )
            runCurrent()
            val unknownDisplay = assertIs<KodexAgentStateValue.RequestResponse.Unknown>(output.displayState.value)
            assertTrue(unknownDisplay.events.replayCache.any { it is ResponsesStreamEvent.Other })

            // Re-enter active text and close binding without stream EOF.
            state.value = AgentStateSnapshot.ActiveOutput.ToolCall(
                nonce = 306L,
                presentation = OutputPresentation.Tool(OutputToolKind.Function, "call_1", "shell", "Run", "streaming"),
                parts = listOf(OutputPart.Text(OutputSlot.ToolInput("call_1"), keyA)),
            )
            runCurrent()
            assertNull(binding.storage.latestIndexFlow.value.takeIf { it > 1 })
        } finally {
            binding.close()
            runCurrent()
        }
        assertTrue(unmountedCleanly)
    }

    private class DummyHttpClient(
        private val stateFlow: MutableStateFlow<AgentStateSnapshot> = MutableStateFlow(AgentStateSnapshot.Empty),
    ) : BusinessHttpClient {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
        ): R = when (route) {
            A.keepAgentAlive -> Unit
            A.getCacheNonce -> 1L
            A.getLatestIndex -> 1
            A.getRunningTurn -> false
            A.getPendingSteer -> emptyList<Nothing>()
            A.getShellSessions -> emptyMap<Int, ShellSessionState>()
            A.getState -> stateFlow.value
            else -> error("Unexpected unary ${route.id}")
        } as R

        @Suppress("UNCHECKED_CAST")
        override fun <P, B, R> snapshots(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B,
        ): Flow<R> = flow {
            emit(when (route) {
                A.getCacheNonceFlow -> 1L
                A.getLatestIndexFlow -> 1
                A.getRunningTurnFlow -> false
                A.getPendingSteerFlow -> emptyList<Nothing>()
                A.getShellSessionsFlow -> emptyMap<Int, ShellSessionState>()
                else -> error("Unexpected snapshots ${route.id}")
            } as R)
            awaitCancellation()
        }

        override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = error("Unused")
        override suspend fun followText(
            start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit,
        ) = error("Unused")
    }
}
