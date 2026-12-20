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
    test("proactive 90 percent pre-compaction failure is bypassed and original request succeeds") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 20L), agentId = AgentId(501))
        storage.appendTestCommits(testUserMessage("a".repeat(300)))
        val client = FallbackResponsesClient(
            onCompaction = { throw IllegalStateException("summary endpoint temporarily unavailable") },
            onSample = { _, _ -> emit(completedAnswer("answered without compaction")) },
        )
        val provider = fallbackProvider(client, ResponsesCompactionMode.LocalSummary())
        val host = fallbackHost(storage)

        val finish = provider.requestLlm(host, ProviderTurn(), testPrefix())
        assertEquals(RequestFinish.Finish, finish)
        assertEquals(1, client.compactionCalls)
        assertEquals(1, client.sampleInputs.size)
        val window = storage.modelWindowAt(storage.currentHead().headIndex, storage.currentHead().revertClock).map { it.commit }
        assertTrue(window.none { it is CompactionPoint })
        assertTrue(window.any { it is AssistantMessage && it.content == listOf(ContentItem.OutputText("answered without compaction")) })
    }

    test("ContextLengthExceeded after failed pre-compaction skips redundant primary retry and degrades to Pruned plus Handoff") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 20L), agentId = AgentId(502))
        val user = testUserMessage("keep this user request " + "k".repeat(120))
        val tool = testCompletedTool(testFunctionCall("big_media", "call-1"), "x".repeat(400))
        val progress = IndexEvent.NoSteer.ProgressNote("step 1 done", todo = listOf(PlanItemArg("step 2", StepStatus.InProgress)))
        storage.appendTestCommits(user, tool, progress)

        val client = FallbackResponsesClient(
            onCompaction = { throw IllegalStateException("primary summary broken") },
            onSample = { attempt, _ ->
                if (attempt == 1) emit(contextLengthExceededEvent())
                else emit(completedAnswer("recovered with pruned window"))
            },
        )
        val provider = fallbackProvider(client, ResponsesCompactionMode.LocalSummary())
        val host = fallbackHost(storage)

        val finish = provider.requestLlm(host, ProviderTurn(), testPrefix())
        assertEquals(RequestFinish.Finish, finish)
        assertEquals(1, client.compactionCalls)
        assertEquals(2, client.sampleInputs.size)

        val secondInput = client.sampleInputs[1].toString()
        assertTrue("keep this user request" in secondInput)
        assertTrue("step 1 done" in secondInput)
        assertTrue("--agent 502" in secondInput)
        assertFalse("big_media" in secondInput)

        val allCommits = storage.getCommitsIn(1L..storage.currentHead().headIndex).map { it.commit }
        val pruned = assertIs<CompactionPoint.Pruned>(allCommits.filterIsInstance<CompactionPoint>().single())
        assertTrue(pruned.items.none { it is AgentCommit.CompletedTool })
        assertIs<CompactionPoint.Handoff>(pruned.items.last())
        assertTrue(allCommits.any { it == Continuation.Invalid("compaction_fallback") })
    }

    test("ContextLengthExceeded degrades from Pruned plus Handoff to pure Handoff retaining Todo and ProgressNote") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(503))
        val bulkyUser = testUserMessage("oversized-user-body-" + "u".repeat(1200))
        val tool = testCompletedTool(testFunctionCall("scan", "call-1"), "t".repeat(400))
        storage.appendTestCommits(bulkyUser, tool)
        storage.appendMessageCommit(
            "kept progress note",
            Instant.parse("2026-12-20T01:00:00Z"),
            storage.currentHead().revertClock,
            listOf(PlanItemArg("finish verification", StepStatus.InProgress)),
        )

        val client = FallbackResponsesClient(
            onCompaction = { throw IllegalStateException("summary unavailable") },
            onSample = { attempt, _ ->
                when (attempt) {
                    1, 2 -> emit(contextLengthExceededEvent())
                    else -> emit(completedAnswer("recovered with pure handoff"))
                }
            },
        )
        val provider = fallbackProvider(client, ResponsesCompactionMode.LocalSummary())
        val host = fallbackHost(storage)

        val finish = provider.requestLlm(host, ProviderTurn(), testPrefix())
        assertEquals(RequestFinish.Finish, finish)
        assertEquals(1, client.compactionCalls)
        assertEquals(3, client.sampleInputs.size)

        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex)
            .map { it.commit }
            .filterIsInstance<CompactionPoint>()
        assertEquals(2, checkpoints.size)
        assertIs<CompactionPoint.Pruned>(checkpoints[0])
        val handoff = assertIs<CompactionPoint.Handoff>(checkpoints[1])
        assertTrue(handoff.retainedItems.none { it is StableUserMessage })
        assertTrue(handoff.retainedItems.any { it is IndexEvent.NoSteer.ProgressNote && it.message == "kept progress note" })

        val thirdInput = client.sampleInputs[2].toString()
        assertFalse("oversized-user-body-" in thirdInput)
        assertTrue("kept progress note" in thirdInput)
        assertTrue("finish verification" in thirdInput)
        assertTrue("--agent 503" in thirdInput)
    }

    test("Disabled compaction mode still performs local fallback on ContextLengthExceeded") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(504))
        storage.appendTestCommits(
            testUserMessage("request under disabled mode"),
            testCompletedTool(testFunctionCall("dump", "c1"), "x".repeat(300)),
        )
        val client = FallbackResponsesClient(
            onCompaction = { error("Primary compaction must not be called when Disabled") },
            onSample = { attempt, _ ->
                if (attempt == 1) emit(contextLengthExceededEvent())
                else emit(completedAnswer("ok after local fallback"))
            },
        )
        val provider = fallbackProvider(client, ResponsesCompactionMode.Disabled)
        val host = fallbackHost(storage)

        assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), testPrefix()))
        assertEquals(0, client.compactionCalls)
        assertEquals(2, client.sampleInputs.size)
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex)
            .map { it.commit }
            .filterIsInstance<CompactionPoint>()
        assertIs<CompactionPoint.Pruned>(checkpoints.single())
    }

    test("manual compaction failure is rethrown and never silently falls back") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(505))
        storage.appendTestCommits(
            testUserMessage("manual compact test"),
            testCompletedTool(testFunctionCall("read", "c1"), "data"),
        )
        val client = FallbackResponsesClient(
            onCompaction = { throw IllegalStateException("remote summary rejected") },
            onSample = { _, _ -> error("sampling should not run") },
        )
        val provider = fallbackProvider(client, ResponsesCompactionMode.LocalSummary())
        val host = fallbackHost(storage)

        val failure = assertFailsWith<IllegalStateException> {
            provider.compact(host, testPrefix(), CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        }
        assertTrue("remote summary rejected" in failure.message.orEmpty())
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex)
            .map { it.commit }
            .filterIsInstance<CompactionPoint>()
        assertTrue(checkpoints.isEmpty())
    }

    test("cancellation, turn ownership loss, and frontier conflicts are never swallowed during pre-compaction or forced compaction") {
        val controlFailures: List<Pair<String, () -> Exception>> = listOf(
            "CancellationException" to { CancellationException("cancelled") },
            "TurnInvalidException" to { TurnInvalidException("evicted") },
            "TurnCancellingException" to { TurnCancellingException("cancelling") },
            "MainTrackFrontierMismatchException" to {
                MainTrackFrontierMismatchException(
                    TurnClock(1), 1L, MainTrackFrontier(RevertClock(0), TurnClock(2), 2L),
                )
            },
            "RevertClockMismatchException" to { RevertClockMismatchException(RevertClock(0), RevertClock(1)) },
        )

        for ((label, failureFactory) in controlFailures) {
            // Case 1: thrown during proactive 90% pre-compaction.
            val preStorage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 20L), agentId = AgentId(506))
            preStorage.appendTestCommits(testUserMessage("p".repeat(300)))
            val preClient = FallbackResponsesClient(
                onCompaction = { throw failureFactory() },
                onSample = { _, _ -> error("must not bypass $label") },
            )
            val preProvider = fallbackProvider(preClient, ResponsesCompactionMode.LocalSummary())
            val preFailure = assertFailsWith<Exception>("Expected $label to propagate during pre-compaction") {
                preProvider.requestLlm(fallbackHost(preStorage), ProviderTurn(), testPrefix())
            }
            if (label == "CancellationException") assertIs<CancellationException>(preFailure)
            else assertEquals(failureFactory()::class, preFailure::class)
            assertTrue(preClient.sampleInputs.isEmpty())

            // Case 2: thrown during forced compaction after ContextLengthExceeded.
            val forcedStorage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = null), agentId = AgentId(507))
            forcedStorage.appendTestCommits(
                testUserMessage("forced test"),
                testCompletedTool(testFunctionCall("scan", "c1"), "data"),
            )
            val forcedClient = FallbackResponsesClient(
                onCompaction = { throw failureFactory() },
                onSample = { attempt, _ ->
                    if (attempt == 1) emit(contextLengthExceededEvent())
                    else error("must not fall back after $label")
                },
            )
            val forcedProvider = fallbackProvider(forcedClient, ResponsesCompactionMode.LocalSummary())
            val forcedFailure = assertFailsWith<Exception>("Expected $label to propagate during forced compaction") {
                forcedProvider.requestLlm(fallbackHost(forcedStorage), ProviderTurn(), testPrefix())
            }
            if (label == "CancellationException") assertIs<CancellationException>(forcedFailure)
            else assertEquals(failureFactory()::class, forcedFailure::class)
            assertEquals(1, forcedClient.sampleInputs.size)
        }
    }

    test("LocalSummary compaction succeeds end-to-end on 3744 active window for both OpenAI and DeepSeek protocols") {
        val deepSeekModel = OpenAiModelId("deepseek-v4-pro")
        for (protocol in listOf(OpenAiResponsesProtocol.CodexApi, OpenAiResponsesProtocol.DeepSeekResponses)) {
            val runner = AgentRunnerSettings.Responses(
                AgentProviderConfig.Responses(
                    providerId = "test-provider",
                    model = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) deepSeekModel else OpenAiModelId("test-model"),
                    reasoningEffort = ReasoningEffort.High,
                ),
            )
            val storage = InMemoryKodexAgentStorage(testResponsesSettings(runner = runner), agentId = AgentId(3744))
            val host = fallbackHost(storage)
            host.commit(
                host.currentFrontier(),
                listOf(CompactionPoint.Pruned(listOf(testUserMessage("old"), CompactionPoint.Handoff(883L, 1))), Resume()),
            )
            host.commit(
                host.currentFrontier(),
                listOf(CompactionPoint.Handoff(2000L, 0), Resume()),
            )
            host.commit(
                host.currentFrontier(),
                listOf(testUserMessage("current 3744 task"), IndexEvent.NoSteer.ProgressNote("ignored note")),
            )

            val capturedSummaryInputs = mutableListOf<List<ResponseItem>>()
            val client = FallbackResponsesClient(
                onCompaction = { input ->
                    capturedSummaryInputs += input
                    emit(completedAnswer("clean handoff summary"))
                },
                onSample = { _, _ -> error("sampling should not run") },
            )
            val provider = testResponsesProvider(
                client = client,
                providerResolver = { id ->
                    ProviderExecutionTarget(
                        id,
                        ProviderTarget("https://example.invalid", "token", protocol = protocol),
                        ResponsesCompactionMode.LocalSummary(if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) deepSeekModel else null),
                        baseModels = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) protocol.builtInCatalog else null,
                    )
                },
            )

            val compactedIndex = provider.compact(
                host,
                testPrefix(),
                CompactionTrigger.Auto,
                CompactionReason.ContextLimit,
                CompactionPhase.MidTurn,
            )
            val summary = assertIs<CompactionPoint.Summary>(
                storage.modelWindowAt(compactedIndex, storage.currentHead().revertClock).first().commit,
            )
            assertEquals("clean handoff summary", summary.summary)
            val sent = capturedSummaryInputs.single().toString()
            assertTrue("--agent 3744 --to 2000" in sent)
            assertTrue("current 3744 task" in sent)
            assertFalse("883" in sent)
            assertFalse("ignored note" in sent)
        }
    }
}

private fun testPrefix(): AgentContextPrefixSource = AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") }

private fun fallbackProvider(
    client: OpenAiClient,
    mode: ResponsesCompactionMode,
    protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.CodexApi,
): ResponsesLlmProvider = testResponsesProvider(
    client = client,
    providerResolver = { id ->
        ProviderExecutionTarget(
            id,
            ProviderTarget("https://example.invalid", "test-token", protocol = protocol),
            mode,
        )
    },
)

private fun contextLengthExceededEvent(): ResponsesStreamEvent =
    ResponsesStreamEvent.Failed(FailedResponse(ResponseError(code = "context_length_exceeded", message = "input exceeds context window")))

private fun completedAnswer(text: String): ResponsesStreamEvent =
    ResponsesStreamEvent.Completed(
        Response(
            id = "resp-ok",
            output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText(text)))),
            endTurn = true,
        ),
    )

private suspend fun fallbackHost(storage: InMemoryKodexAgentStorage): ProviderHost {
    val delegate = TestProviderHost(storage).also { it.acquire() }
    return object : ProviderHost by delegate {
        override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
            block(ProviderStreamSink { })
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
        val operation = currentCoroutineContext()[OpenAiOperationContext]?.operation
        if (operation == OpenAiOperation.Compaction) {
            compactionCalls++
            onCompaction(input)
        } else {
            sampleInputs += input
            onSample(sampleInputs.size, input)
        }
    }.map { event ->
        ObservedResponseEvent(
            event = event,
            completion = if (event is ResponsesStreamEvent.Completed) {
                ObservedResponseCompletion(1.milliseconds, null, null)
            } else null,
        )
    }.asObservedWireFlow()
}
