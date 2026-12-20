package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.render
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
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*
import kotlin.time.Instant

val geminiLlmProviderCompactionFallbackTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("Gemini proactive pre-compaction failure is bypassed and original request succeeds") {
        val storage = geminiStorage(agentId = AgentId(601), autoCompactionTokenLimit = 10L)
        storage.appendTestCommits(testUserMessage("a".repeat(200)))
        val provider = geminiProvider()
        var dispatches = 0
        val host = geminiStubHost(storage) {
            dispatches++
            geminiCompleted("answered after bypass")
        }

        val finish = provider.requestLlm(host, ProviderTurn(), geminiPrefix())
        assertEquals(RequestFinish.Finish, finish)
        assertEquals(1, dispatches)
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex)
            .map { it.commit }
            .filterIsInstance<CompactionPoint>()
        assertTrue(checkpoints.isEmpty())
    }

    test("Gemini CONTEXT_WINDOW_EXCEEDED falls back to Pruned plus Handoff and then pure Handoff retaining Todo and ProgressNote") {
        // Set budget just above prefix + short user/tool so proactive pre-compaction does not run,
        // while the retained ProgressNote todo exceeds the budget in recoveryCheckpoint so primary compaction fails.
        val prefixTokens = (AgentContextPrefix(".").render().length.toLong() + 2L) / 3L
        val storage = geminiStorage(agentId = AgentId(602), autoCompactionTokenLimit = prefixTokens + 200L)
        val user = testUserMessage("short")
        val tool = testCompletedTool(testFunctionCall("pic", "c1"), "a".repeat(20))
        storage.appendTestCommits(user, tool)
        storage.appendMessageCommit(
            "gemini progress note",
            Instant.parse("2026-12-20T02:00:00Z"),
            storage.currentHead().revertClock,
            listOf(PlanItemArg("step-" + "x".repeat(900), StepStatus.InProgress)),
        )

        val provider = geminiProvider()
        var dispatches = 0
        val host = geminiStubHost(storage) {
            dispatches++
            when (dispatches) {
                1, 2 -> throw GeminiInteractionsException(
                    GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED,
                    "Gemini rejected an input beyond the context window (HTTP 400).",
                    httpStatus = 400,
                )
                else -> geminiCompleted("recovered with pure handoff")
            }
        }

        val finish = provider.requestLlm(host, ProviderTurn(), geminiPrefix())
        assertEquals(RequestFinish.Finish, finish)
        assertEquals(3, dispatches)

        val allCommits = storage.getCommitsIn(1L..storage.currentHead().headIndex).map { it.commit }
        val checkpoints = allCommits.filterIsInstance<CompactionPoint>()
        assertEquals(2, checkpoints.size)
        val pruned = assertIs<CompactionPoint.Pruned>(checkpoints[0])
        assertTrue(pruned.items.none { it is AgentCommit.CompletedTool })
        assertIs<CompactionPoint.Handoff>(pruned.items.last())

        val handoff = assertIs<CompactionPoint.Handoff>(checkpoints[1])
        assertTrue(handoff.retainedItems.none { it is StableUserMessage })
        assertTrue(handoff.retainedItems.any { it is IndexEvent.NoSteer.ProgressNote && it.message == "gemini progress note" })
        assertEquals(2, allCommits.count { it == Continuation.Invalid("compaction_fallback") })
    }

    test("Gemini unprojectable full history still recovers via local Pruned plus Handoff instead of bypassing") {
        val storage = geminiStorage(agentId = AgentId(603), autoCompactionTokenLimit = 10L)
        storage.appendTestCommits(
            CompactionPoint.Native(encryptedContent = "opaque-openai", retainedItems = listOf(testUserMessage("kept text"))),
            testCompletedTool(testFunctionCall("read", "c1"), "img"),
        )
        val provider = geminiProvider()
        var dispatches = 0
        val host = geminiStubHost(storage) {
            dispatches++
            geminiCompleted("ok after local recovery")
        }

        val finish = provider.requestLlm(host, ProviderTurn(), geminiPrefix())
        assertEquals(RequestFinish.Finish, finish)
        assertEquals(1, dispatches)
        val latestCheckpoint = storage.modelWindowAt(storage.currentHead().headIndex, storage.currentHead().revertClock)
            .first().commit
        val pruned = assertIs<CompactionPoint.Pruned>(latestCheckpoint)
        assertTrue(pruned.items.any { it == testUserMessage("kept text") })
        assertIs<CompactionPoint.Handoff>(pruned.items.last())
    }

    test("Gemini manual compact failure still throws without silently falling back") {
        val storage = geminiStorage(agentId = AgentId(604), autoCompactionTokenLimit = 10L)
        storage.appendTestCommits(testUserMessage("a".repeat(200)))
        val provider = geminiProvider()
        val host = geminiStubHost(storage) { error("streaming must not run") }

        assertFailsWith<IllegalStateException> {
            provider.compact(host, geminiPrefix(), CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
        }
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex)
            .map { it.commit }
            .filterIsInstance<CompactionPoint>()
        assertTrue(checkpoints.isEmpty())
    }

    test("Gemini never swallows cancellation, turn ownership loss, or frontier conflict during pre-compaction or fallback") {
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
            // Case 1: thrown during proactive pre-compaction (inside compact's requireActiveTurn).
            val preStorage = geminiStorage(agentId = AgentId(605), autoCompactionTokenLimit = 10L)
            preStorage.appendTestCommits(testUserMessage("a".repeat(200)))
            val preDelegate = TestProviderHost(preStorage).also { it.acquire() }
            var requireCalls = 0
            val preHost = object : ProviderHost by preDelegate {
                override suspend fun requireActiveTurn() {
                    requireCalls++
                    if (requireCalls >= 2) throw failureFactory()
                    preDelegate.requireActiveTurn()
                }

                override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
                    error("must not bypass $label")
            }
            val preFailure = assertFailsWith<Exception>("Expected $label to propagate in Gemini pre-compaction") {
                geminiProvider().requestLlm(preHost, ProviderTurn(), geminiPrefix())
            }
            if (label == "CancellationException") assertIs<CancellationException>(preFailure)
            else assertEquals(failureFactory()::class, preFailure::class)

            // Case 2: thrown during forced CONTEXT_WINDOW_EXCEEDED compaction.
            val forcedStorage = geminiStorage(agentId = AgentId(606), autoCompactionTokenLimit = null)
            forcedStorage.appendTestCommits(
                testUserMessage("short"),
                testCompletedTool(testFunctionCall("pic", "c1"), "a".repeat(20)),
            )
            val forcedDelegate = TestProviderHost(forcedStorage).also { it.acquire() }
            var streamThrown = false
            val forcedHost = object : ProviderHost by forcedDelegate {
                override suspend fun requireActiveTurn() {
                    if (streamThrown) throw failureFactory()
                    forcedDelegate.requireActiveTurn()
                }

                override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
                    if (streamThrown) error("must not fall back after $label")
                    streamThrown = true
                    throw GeminiInteractionsException(
                        GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED,
                        "overflow",
                        httpStatus = 400,
                    )
                }
            }
            val forcedFailure = assertFailsWith<Exception>("Expected $label to propagate in Gemini forced compaction") {
                geminiProvider().requestLlm(forcedHost, ProviderTurn(), geminiPrefix())
            }
            if (label == "CancellationException") assertIs<CancellationException>(forcedFailure)
            else assertEquals(failureFactory()::class, forcedFailure::class)
        }
    }
}

private fun geminiStorage(
    agentId: AgentId,
    autoCompactionTokenLimit: Long?,
): InMemoryKodexAgentStorage {
    val config = AgentProviderConfig.Gemini("gemini", OpenAiModelId("gemini-2.5-flash"))
    return InMemoryKodexAgentStorage(
        KodexAgentSettings(
            cwd = testResponsesSettings().cwd,
            runner = AgentRunnerSettings.fresh(config),
            autoCompactionTokenLimit = autoCompactionTokenLimit,
        ),
        agentId = agentId,
    )
}

private fun geminiPrefix(): AgentContextPrefixSource = AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") }

private fun geminiProvider(): GeminiLlmProvider = GeminiLlmProvider(
    resolveTarget = { GeminiExecutionTarget("gemini", "test-key", store = false) },
    toolSpecs = emptyList(),
    prefixSource = geminiPrefix(),
    localTools = testResponsesProvider(OfflineModelClient),
)

private fun geminiCompleted(text: String): GeminiInteractionsResponse {
    val step = Json.parseToJsonElement(
        """{"type":"model_output","content":[{"type":"text","text":"$text"}]}""",
    ).jsonObject
    return GeminiInteractionsResponse("interaction-ok", GeminiInteractionsStatus.COMPLETED, listOf(step), null)
}

private suspend fun geminiStubHost(
    storage: InMemoryKodexAgentStorage,
    onStream: suspend () -> GeminiInteractionsResponse,
): ProviderHost {
    val delegate = TestProviderHost(storage).also { it.acquire() }
    return object : ProviderHost by delegate {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
            onStream() as T
    }
}
