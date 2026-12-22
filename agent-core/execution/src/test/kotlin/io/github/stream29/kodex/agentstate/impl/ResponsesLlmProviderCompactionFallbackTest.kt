package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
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
import io.github.stream29.kodex.openai.client.OpenAiOperation
import io.github.stream29.kodex.openai.client.OpenAiOperationContext
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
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
            onCompaction = { throw IllegalStateException("summary unavailable") },
            onSample = { _, _ -> emit(completedAnswer("answered")) },
        )
        assertEquals(RequestFinish.Finish, fallbackProvider(client, ResponsesCompactionMode.LocalSummary()).requestLlm(fallbackHost(storage), ProviderTurn(), testPrefix()))
        assertEquals(1, client.compactionCalls)
        assertEquals(1, client.sampleInputs.size)
        assertTrue(storage.modelWindowAt(storage.currentHead().headIndex, storage.currentHead().revertClock).none { it.commit is CompactionPoint })
    }

    test("ContextLengthExceeded degrades Pruned+Handoff -> pure Handoff retaining ProgressNote and works under Disabled mode") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(503))
        storage.appendTestCommits(
            testUserMessage("oversized-user-" + "u".repeat(1200)),
            testCompletedTool(testFunctionCall("scan", "call-1"), "t".repeat(400)),
        )
        val frontier = storage.currentMainTrackFrontier()
        storage.appendProgressNoteIfAt(
            frontier.revertClock,
            frontier.turnClock,
            "kept progress note",
            "control:kept-note",
            Instant.parse("2026-12-20T01:00:00Z"),
        )
        val client = FallbackResponsesClient(
            onCompaction = { throw IllegalStateException("summary unavailable") },
            onSample = { attempt, _ -> if (attempt <= 2) emit(contextLengthExceededEvent()) else emit(completedAnswer("ok")) },
        )
        assertEquals(RequestFinish.Finish, fallbackProvider(client, ResponsesCompactionMode.LocalSummary()).requestLlm(fallbackHost(storage), ProviderTurn(), testPrefix()))
        assertEquals(1, client.compactionCalls)
        assertEquals(3, client.sampleInputs.size)
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>()
        assertEquals(2, checkpoints.size)
        assertIs<CompactionPoint.Pruned>(checkpoints[0])
        val handoff = assertIs<CompactionPoint.Handoff>(checkpoints[1])
        assertTrue(handoff.retainedItems.none { it is StableUserMessage })
        assertTrue(handoff.retainedItems.any { it is IndexEvent.NoSteer.ProgressNote && it.message == "kept progress note" })

        val disabledStorage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(504))
        disabledStorage.appendTestCommits(testUserMessage("req"), testCompletedTool(testFunctionCall("dump", "c1"), "x".repeat(300)))
        val disabledClient = FallbackResponsesClient(
            onCompaction = { error("Primary compaction must not run when Disabled") },
            onSample = { attempt, _ -> if (attempt == 1) emit(contextLengthExceededEvent()) else emit(completedAnswer("ok")) },
        )
        assertEquals(RequestFinish.Finish, fallbackProvider(disabledClient, ResponsesCompactionMode.Disabled).requestLlm(fallbackHost(disabledStorage), ProviderTurn(), testPrefix()))
        assertIs<CompactionPoint.Pruned>(disabledStorage.getCommitsIn(1L..disabledStorage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>().single())
    }

    test("manual compact never silently falls back and control-flow/ownership failures never swallow in pre- or forced compaction") {
        val manualStorage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(505))
        manualStorage.appendTestCommits(testUserMessage("manual"), testCompletedTool(testFunctionCall("read", "c1"), "data"))
        val manualClient = FallbackResponsesClient(onCompaction = { throw IllegalStateException("rejected") }, onSample = { _, _ -> error("unexpected") })
        assertFailsWith<IllegalStateException> {
            fallbackProvider(manualClient, ResponsesCompactionMode.LocalSummary())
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
            assertEquals(expectedClass, assertFailsWith<Exception> { fallbackProvider(preClient, ResponsesCompactionMode.LocalSummary()).requestLlm(fallbackHost(preStorage), ProviderTurn(), testPrefix()) }::class)

            val forcedStorage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(507))
            forcedStorage.appendTestCommits(testUserMessage("forced"), testCompletedTool(testFunctionCall("scan", "c1"), "data"))
            val forcedClient = FallbackResponsesClient(
                onCompaction = { throw factory() },
                onSample = { attempt, _ -> if (attempt == 1) emit(contextLengthExceededEvent()) else error("must not fall back") },
            )
            assertEquals(expectedClass, assertFailsWith<Exception> { fallbackProvider(forcedClient, ResponsesCompactionMode.LocalSummary()).requestLlm(fallbackHost(forcedStorage), ProviderTurn(), testPrefix()) }::class)
        }
    }

    test("primary compaction lost receipt after durable commit reuses committed CompactionPoint without duplicate fallback") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(508))
        storage.appendTestCommits(
            testUserMessage("oversized-user-" + "u".repeat(1200)),
            testCompletedTool(testFunctionCall("scan", "call-1"), "t".repeat(400)),
        )
        val delegate = TestProviderHost(storage).also { it.acquire() }
        var lostCompactionAck = false
        val host = object : ProviderHost by delegate {
            override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = block(ProviderStreamSink { })

            override suspend fun commit(
                expected: MainTrackFrontier,
                commits: List<AgentCommit>,
                replayThrough: Long?,
                expectedPending: List<io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord>?,
            ): Long {
                val index = delegate.commit(expected, commits, replayThrough, expectedPending)
                if (!lostCompactionAck && commits.any { it is CompactionPoint.Summary }) {
                    lostCompactionAck = true
                    error("lost ack after compaction commit")
                }
                return index
            }
        }
        val client = FallbackResponsesClient(
            onCompaction = { emit(completedAnswer("primary-summary")) },
            onSample = { attempt, _ -> if (attempt == 1) emit(contextLengthExceededEvent()) else emit(completedAnswer("ok")) },
        )
        assertEquals(
            RequestFinish.Finish,
            fallbackProvider(client, ResponsesCompactionMode.LocalSummary()).requestLlm(host, ProviderTurn(), testPrefix()),
        )
        assertTrue(lostCompactionAck)
        assertEquals(1, client.compactionCalls)
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>()
        assertEquals(1, checkpoints.size)
        assertEquals("primary-summary", assertIs<CompactionPoint.Summary>(checkpoints.single()).summary)
    }
}

private fun testPrefix(): AgentContextPrefixSource = AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") }

private fun fallbackProvider(client: OpenAiClient, mode: ResponsesCompactionMode): ResponsesLlmProvider = testResponsesProvider(
    client = client,
    providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.CodexApi), mode) },
)

private fun contextLengthExceededEvent(): ResponsesStreamEvent =
    ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "context_length_exceeded", message = "overflow")))

private fun completedAnswer(text: String): ResponsesStreamEvent =
    ResponsesStreamEvent.Completed(Response("resp-ok", output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText(text)))), endTurn = true))

private suspend fun fallbackHost(storage: InMemoryKodexAgentStorage): ProviderHost {
    val delegate = TestProviderHost(storage).also { it.acquire() }
    return object : ProviderHost by delegate {
        override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = block(ProviderStreamSink { })
    }
}

private class FallbackResponsesClient(
    private val onCompaction: suspend FlowCollector<ResponsesStreamEvent>.(List<ResponseItem>) -> Unit,
    private val onSample: suspend FlowCollector<ResponsesStreamEvent>.(Int, List<ResponseItem>) -> Unit,
) : OpenAiClient by OfflineModelClient {
    var compactionCalls = 0
    val sampleInputs = mutableListOf<List<ResponseItem>>()

    override suspend fun createResponse(
        model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
        previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice, parallelToolCalls: Boolean,
        reasoning: Reasoning, include: Set<ResponseInclude>, serviceTier: ServiceTier, promptCacheKey: String?,
        text: TextControls, installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
        windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
    ): Flow<ResponsesStreamEvent> = flow {
        onResponseHeaders(OpenAiResponseHeaders(null, "req", httpStatus = 200))
        if (currentCoroutineContext()[OpenAiOperationContext]?.operation == OpenAiOperation.Compaction) {
            compactionCalls++
            onCompaction(input)
        } else {
            sampleInputs += input
            onSample(sampleInputs.size, input)
        }
    }.map { event ->
        ObservedResponseEvent(event, if (event is ResponsesStreamEvent.Completed) ObservedResponseCompletion(1.milliseconds, null, null) else null)
    }.asObservedWireFlow()
}
