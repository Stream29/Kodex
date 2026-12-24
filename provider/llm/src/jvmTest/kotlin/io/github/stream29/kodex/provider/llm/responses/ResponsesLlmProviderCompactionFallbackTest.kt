package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.provider.llm.*

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

val responsesLlmProviderCompactionFallbackTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("proactive pre-compaction failure bypasses to original request without writing checkpoints") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 20L), agentId = AgentId(501))
        storage.appendTestCommits(testUserMessage("a".repeat(300)))
        val client = FallbackResponsesClient(
            onCompaction = { throw IllegalStateException("native unavailable") },
            onSample = { _, _ -> emit(completedAnswer("answered")) },
        )
        assertEquals(RequestFinish.Finish, fallbackProvider(client, ResponsesCompactionMode.RemoteV2).requestLlm(fallbackHost(storage), ProviderTurn(), testPrefix()))
        assertEquals(1, client.compactionCalls)
        assertEquals(1, client.sampleInputs.size)
        assertTrue(storage.modelWindowAt(storage.currentHead().headIndex, storage.currentHead().revertClock).none { it.commit is CompactionPoint })
    }

    test("ContextLengthExceeded strictly shrinks protected Pruned windows twice and also recovers when Disabled") {
        suspend fun recover(mode: ResponsesCompactionMode, agent: AgentId, rejections: Int) {
            val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = agent)
            val history = testUserMessage("delivered history ".repeat(2000))
            val answer = "previous answer ".repeat(1000)
            val oldIndex = storage.appendTestCommits(history)
            // The success covers the old input, not the answer written in the receipt's own group.
            val seed = FallbackResponsesClient(
                onCompaction = { error("Unexpected seed compaction") },
                onSample = { _, _ -> emit(completedAnswer(answer)) },
            )
            assertEquals(RequestFinish.Finish, fallbackProvider(seed, mode).requestLlm(fallbackHost(storage), ProviderTurn(), testPrefix()))
            assertTrue(seed.sampleInputs.single().containsAll(history.toResponseHistoryItems()))
            val receipt = storage.getCommitsIn(1L..storage.currentHead().headIndex)
                .single { it.commit.responsesReceipt()?.responses?.outcome == "Success" }
            assertTrue(oldIndex < receipt.commitIndex)
            val previous = storage.groupAt(receipt.commitIndex).filterIsInstance<AssistantMessage>().single()
            assertEquals(answer, previous.text)

            val user = testUserMessage("oversized-user-" + "u".repeat(1200))
            val tool = testCompletedTool(testFunctionCall("scan", "call-1"), "t".repeat(400))
            assertTrue(storage.appendTestCommits(user, tool) > receipt.commitIndex)
            val frontier = storage.currentMainTrackFrontier()
            val note = "ordinary progress must not reappear"
            val noteIndex = storage.appendProgressNoteIfAt(
                frontier.revertClock, frontier.turnClock, note, "control:ordinary", Instant.parse("2026-12-20T01:00:00Z"),
            )
            assertEquals(note, storage.groupAt(noteIndex).filterIsInstance<IndexEvent.NoSteer.ProgressNote>().single().message)

            val client = FallbackResponsesClient(
                onCompaction = { error("native unavailable") },
                onSample = { attempt, _ ->
                    if (attempt <= rejections) emit(contextLengthExceededEvent()) else emit(completedAnswer("ok"))
                },
            )
            assertEquals(RequestFinish.Finish, fallbackProvider(client, mode).requestLlm(fallbackHost(storage), ProviderTurn(), testPrefix()))
            assertEquals(if (mode == ResponsesCompactionMode.Disabled) 0 else 1, client.compactionCalls)
            assertEquals(rejections + 1, client.sampleInputs.size)
            val points = storage.getCommitsIn(1L..storage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>()
            assertEquals(rejections, points.size)
            assertTrue(points.size <= 2)
            for ((index, point) in points.withIndex()) {
                val items = assertIs<CompactionPoint.Pruned>(point).items
                val pointer = assertIs<CompactionPoint.Handoff>(items.first())
                assertTrue(pointer.retainedItems.isEmpty())
                assertTrue(items.none { it is IndexEvent.NoSteer.ProgressNote })
                assertEquals(if (index == 0) listOf(previous, user, tool) else listOf(user, tool), items.drop(1))
                assertTrue(client.sampleCosts[index + 1] < client.sampleCosts[index])
            }
            for ((index, input) in client.sampleInputs.withIndex()) {
                assertEquals(index == 0, history.toResponseHistoryItems().single() in input)
                assertEquals(index < 2, previous.toResponseHistoryItems().single() in input)
                assertTrue(input.containsAll(user.toResponseHistoryItems()))
                assertTrue(input.containsAll(tool.toResponseHistoryItems()))
                assertTrue(input.filterIsInstance<ResponseItem.Message>().flatMap { it.content }.none {
                    it is ContentItem.InputText && note in it.text || it is ContentItem.OutputText && note in it.text
                })
            }
        }
        recover(ResponsesCompactionMode.RemoteV2, AgentId(503), rejections = 2)
        recover(ResponsesCompactionMode.Disabled, AgentId(504), rejections = 1)
    }

    test("manual compact never silently falls back and control-flow/ownership failures never swallow in pre- or forced compaction") {
        val manualStorage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(505))
        manualStorage.appendTestCommits(testUserMessage("manual"), testCompletedTool(testFunctionCall("read", "c1"), "data"))
        val manualClient = FallbackResponsesClient(onCompaction = { throw IllegalStateException("rejected") }, onSample = { _, _ -> error("unexpected") })
        assertFailsWith<IllegalStateException> {
            fallbackProvider(manualClient, ResponsesCompactionMode.RemoteV2)
                .compact(fallbackHost(manualStorage), testPrefix(), CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        }
        assertTrue(manualStorage.getCommitsIn(1L..manualStorage.currentHead().headIndex).none { it.commit is CompactionPoint })

        val controlFailures: List<() -> Exception> = listOf(
            { CancellationException("cancelled") },
            { TurnInvalidException("evicted") },
            { TurnCancellingException("cancelling") },
            { MainTrackFrontierMismatchException(TurnClock(1), 1L, MainTrackFrontier(RevertClock(0), TurnClock(2), 2L)) },
            { RevertClockMismatchException(RevertClock(0), RevertClock(1)) },
        )
        for (factory in controlFailures) {
            val expectedClass = factory()::class
            val preStorage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 20L), agentId = AgentId(506))
            preStorage.appendTestCommits(testUserMessage("p".repeat(300)))
            val preClient = FallbackResponsesClient(onCompaction = { throw factory() }, onSample = { _, _ -> error("must not bypass") })
            assertEquals(expectedClass, assertFailsWith<Exception> { fallbackProvider(preClient, ResponsesCompactionMode.RemoteV2).requestLlm(fallbackHost(preStorage), ProviderTurn(), testPrefix()) }::class)

            val forcedStorage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(507))
            forcedStorage.appendTestCommits(testUserMessage("forced"), testCompletedTool(testFunctionCall("scan", "c1"), "data"))
            val forcedClient = FallbackResponsesClient(
                onCompaction = { throw factory() },
                onSample = { attempt, _ -> if (attempt == 1) emit(contextLengthExceededEvent()) else error("must not fall back") },
            )
            assertEquals(expectedClass, assertFailsWith<Exception> { fallbackProvider(forcedClient, ResponsesCompactionMode.RemoteV2).requestLlm(fallbackHost(forcedStorage), ProviderTurn(), testPrefix()) }::class)
        }
    }

    test("primary compaction lost receipt after durable commit reuses committed CompactionPoint without duplicate fallback") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(508))
        storage.appendTestCommits(
            testUserMessage("oversized-user-" + "u".repeat(1200)),
            testCompletedTool(testFunctionCall("scan", "call-1"), "t".repeat(400)),
        )
        val delegate = TestTurnOwner(storage).also { it.acquire() }
        var lostCompactionAck = false
        val host = object : RequestControl by delegate, RequestWrites by delegate {
            override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = block(ProviderStreamSink { })

            override suspend fun commit(
                expected: MainTrackFrontier,
                commits: List<AgentCommit>,
                replayThrough: Long?,
                expectedPending: List<io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord>?,
            ): Long {
                val index = delegate.commit(expected, commits, replayThrough, expectedPending)
                if (!lostCompactionAck && commits.any { it is CompactionPoint.Native }) {
                    lostCompactionAck = true
                    error("lost ack after compaction commit")
                }
                return index
            }
        }
        val client = FallbackResponsesClient(
            onCompaction = { RemoteCompactionV2Response(ResponseItem.Compaction(id = null, encryptedContent = "native"), null) },
            onSample = { attempt, _ -> if (attempt == 1) emit(contextLengthExceededEvent()) else emit(completedAnswer("ok")) },
        )
        assertEquals(
            RequestFinish.Finish,
            fallbackProvider(client, ResponsesCompactionMode.RemoteV2).requestLlm(delegate.modelRequest(host, host), ProviderTurn(), testPrefix()),
        )
        assertTrue(lostCompactionAck)
        assertEquals(1, client.compactionCalls)
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>()
        assertEquals(1, checkpoints.size)
        assertEquals("native", assertIs<CompactionPoint.Native>(checkpoints.single()).encryptedContent)
    }
}

private fun fallbackProvider(client: OpenAiClient, mode: ResponsesCompactionMode): ResponsesLlmProvider = testResponsesProvider(
    client = client,
    providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi), mode) },
)

private fun contextLengthExceededEvent(): ResponsesStreamEvent =
    ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "context_length_exceeded", message = "overflow")))

private fun completedAnswer(text: String): ResponsesStreamEvent =
    ResponsesStreamEvent.Completed(Response("resp-ok", output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText(text)))), endTurn = true))

private suspend fun fallbackHost(storage: InMemoryKodexAgentStorage): ModelRequest {
    val delegate = TestTurnOwner(storage).also { it.acquire() }
    return delegate.modelRequest(control = object : RequestControl by delegate {
        override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = block(ProviderStreamSink { })
    })
}

private class FallbackResponsesClient(
    private val onCompaction: suspend () -> RemoteCompactionV2Response,
    private val onSample: suspend FlowCollector<ResponsesStreamEvent>.(Int, List<ResponseItem>) -> Unit,
) : OpenAiClient by OfflineModelClient {
    var compactionCalls = 0
    val sampleInputs = mutableListOf<List<ResponseItem>>()
    val sampleCosts = mutableListOf<Long>()

    override suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget,
        purpose: RemoteCompactionPurpose,
    ): RemoteCompactionV2Response {
        compactionCalls++
        return onCompaction()
    }

    override suspend fun createResponse(
        model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
        previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice, parallelToolCalls: Boolean,
        reasoning: Reasoning, include: Set<ResponseInclude>, serviceTier: ServiceTier, promptCacheKey: String?,
        text: TextControls, installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
        windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
    ): Flow<ResponsesStreamEvent> = flow {
        onResponseHeaders(OpenAiResponseHeaders(null, "req", httpStatus = 200))
        sampleInputs += input
        sampleCosts += ResponsesRequestInput(instructions, input.map { assertIs<ResponseItem.HistoryItem>(it) }, tools)
            .cost(OpenAiResponsesProtocol.CodexApi)
        onSample(sampleInputs.size, input)
    }.map { event ->
        ObservedResponseEvent(event, if (event is ResponsesStreamEvent.Completed) ObservedResponseCompletion(1.milliseconds, null, null) else null)
    }.asObservedWireFlow()
}
