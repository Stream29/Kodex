package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.gemini.GeminiInteractionsResponse
import io.github.stream29.kodex.provider.llm.gemini.GeminiInteractionsStatus
import io.github.stream29.kodex.provider.llm.responses.MAX_RETRIES


import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

val samplingRecoveryTest by testSuite {
    test("only the latest outcome per logical request counts, even across recovery pages") {
        val memory = testStateStorage()
        memory.appendTestCommits(observation("old", "DispatchPending"))
        memory.appendTestCommits(testUserMessage("steer"))
        memory.appendTestCommits(
            observation("a", "DispatchPending"), observation("a", "Success"),
            observation("b", "Gemini:DispatchPending"), observation("b", "Gemini:Rejected"),
            observation("c", "Rejected"), observation("c", "OutcomeUnconfirmed"),
            observation("d", "Gemini:Success"), StableRetry(6, "backoff"),
            StableRetry(1, "acp interrupted", recoveryScope = "acp-prompt:2"),
            StableRetry(2, "acp compact missing", recoveryScope = "acp-compact:cmd-1"),
        )
        repeat(17) { memory.appendTestCommits(Resume(ResumeReason.Recovery)) }
        assertEquals(SamplingRecoveryDecision.Proceed(2), memory.assess())
        assertEquals(SamplingRecoveryDecision.FenceRemoteUnconfirmed(listOf("c")), memory.assess(stateful = true))
    }

    test("seven consecutive crashes exhaust the budget and stateful uncertainty takes precedence") {
        val memory = testStateStorage()
        repeat(MAX_RETRIES + 1) { index ->
            assertEquals(SamplingRecoveryDecision.Proceed(index), memory.assess())
            memory.appendTestCommits(observation("id$index", "Gemini:DispatchPending"))
            memory.appendTestCommits(Resume(ResumeReason.Recovery))
        }
        assertEquals(SamplingRecoveryDecision.FenceBudgetExhausted(7, 6), memory.assess())
        assertEquals((0..6).map { "id$it" },
            assertIs<SamplingRecoveryDecision.FenceRemoteUnconfirmed>(memory.assess(stateful = true)).requestIds)
    }

    test("new input, explicit resumes and durable response groups start a new window") {
        val memory = testStateStorage()
        for (boundary in listOf(
            testUserMessage("steer"), Resume(ResumeReason.UserRequest),
            Resume(ResumeReason.Handoff), Resume(),
            LlmRequestMeta.Response(1, 1, 1),
        )) {
            memory.appendTestCommits(StableRetry(1, "retry"), observation("id", "DispatchPending"))
            memory.appendTestCommits(boundary)
            memory.appendTestCommits(Resume(ResumeReason.Recovery))
            assertEquals(SamplingRecoveryDecision.Proceed(0), memory.assess(stateful = true))
        }
    }

    test("revert drops abandoned evidence and rejects a stale frontier") {
        val memory = testStateStorage()
        val keep = memory.appendTestCommits(testUserMessage("keep"))
        memory.appendTestCommits(observation("lost", "DispatchPending"))
        val stale = memory.currentMainTrackFrontier()
        memory.revertTo(stale.revertClock, stale.turnClock, keep, resume = false)
        assertFailsWith<RevertClockMismatchException> {
            memory.assessSamplingRecovery(stale, RemoteEffectMutability.Pure, MAX_RETRIES)
        }
        assertEquals(SamplingRecoveryDecision.Proceed(0), memory.assess(stateful = true))
    }

    for (store in listOf(false, true)) {
        test("Gemini store=$store resolves a rolled back response after restart") {
            val memory = InMemoryKodexAgentStorage(testGeminiSettings())
            memory.appendTestCommits(testUserMessage("sample"))
            val prefix = testPrefix()
            val provider = testGeminiProvider(store = store)
            var dispatches = 0
            suspend fun sample(storage: InMemoryKodexAgentStorage, restart: Boolean): RequestFinish {
                val delegate = TestTurnOwner(storage)
                delegate.acquire()
                if (restart) storage.appendTestCommits(Resume(ResumeReason.Recovery))
                val host = object : RequestControl by delegate, RequestWrites by delegate {
                    // Replace only the network stream, after the provider persisted DispatchPending.
                    @Suppress("UNCHECKED_CAST")
                    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
                        dispatches++
                        val step = Json.parseToJsonElement(
                            """{"type":"model_output","content":[{"type":"text","text":"done"}]}""",
                        ).jsonObject
                        return GeminiInteractionsResponse(
                            id = "result",
                            status = GeminiInteractionsStatus.COMPLETED,
                            steps = listOf(step),
                            usage = null,
                            elapsedNanoseconds = 1_000L,
                        ) as T
                    }

                    override suspend fun commitModelResponse(
                        expected: MainTrackFrontier, commits: List<AgentCommit>,
                        pendingDrafts: List<PendingToolDraft>?, replayThrough: Long?,
                    ): Long {
                        if (!restart) error("transaction rolled back")
                        return delegate.commitModelResponse(expected, commits, pendingDrafts, replayThrough)
                    }
                }
                val turn = if (restart) ProviderTurn(ResumeReason.Recovery) else ProviderTurn()
                return provider.requestLlm(delegate.modelRequest(host, host), turn, prefix)
            }
            assertFailsWith<RecoverableTurnInterruptionException> { sample(memory, false) }
            val reopened = memory.reopen()
            if (store) {
                val failure = assertFailsWith<IllegalStateException> { sample(reopened, true) }
                assertContains(failure.message.orEmpty(), "was not resent")
                assertEquals(1, dispatches)
            } else {
                assertEquals(RequestFinish.Finish, sample(reopened, true))
                val meta = reopened.getCommitsIn(1L..Long.MAX_VALUE, setOf(CommitType.LogProviderRequest))
                assertEquals(1, assertIs<LlmRequestMeta.Response>(meta.single().commit).retries)
                assertEquals(2, dispatches)
            }
        }
    }

    test("Gemini without valid timing persists StableResponsesObservation(Gemini:Success) and confirms lost commit receipts") {
        val memory = InMemoryKodexAgentStorage(testGeminiSettings())
        memory.appendTestCommits(testUserMessage("sample"))
        val prefix = testPrefix()
        val provider = testGeminiProvider(store = true)
        val delegate = TestTurnOwner(memory).also { it.acquire() }
        val host = object : RequestControl by delegate, RequestWrites by delegate {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
                val step = Json.parseToJsonElement(
                    """{"type":"model_output","content":[{"type":"text","text":"done"}]}""",
                ).jsonObject
                return GeminiInteractionsResponse(
                    id = "result",
                    status = GeminiInteractionsStatus.COMPLETED,
                    steps = listOf(step),
                    usage = null,
                    elapsedNanoseconds = null,
                ) as T
            }

            override suspend fun commitModelResponse(
                expected: MainTrackFrontier, commits: List<AgentCommit>,
                pendingDrafts: List<PendingToolDraft>?, replayThrough: Long?,
            ): Long {
                // Commit durably, then simulate a lost acknowledgement to exercise LogOther receipt lookup.
                delegate.commitModelResponse(expected, commits, pendingDrafts, replayThrough)
                error("lost commit acknowledgement")
            }
        }

        assertEquals(RequestFinish.Finish, provider.requestLlm(delegate.modelRequest(host, host), ProviderTurn(), prefix))
        // No timing means no throughput sample, but the catalog still supplies the effective window.
        val meta = memory.getCommitsIn(1L..Long.MAX_VALUE, setOf(CommitType.LogProviderRequest))
        assertEquals(LlmRequestMeta.Usage(contextWindowTokens = 996_147L), meta.single().commit)
        val observations = memory.getCommitsIn(1L..Long.MAX_VALUE, setOf(CommitType.LogOther))
            .mapNotNull { (it.commit as? StableResponsesObservation)?.diagnostics?.responses }
        assertEquals(listOf("Gemini:DispatchPending", "Gemini:Success"), observations.map { it.outcome })
        assertEquals(observations[0].logicalRequestId, observations[1].logicalRequestId)
        assertEquals(SamplingRecoveryDecision.Proceed(0), memory.assess(stateful = true))
    }
}

private fun observation(id: String, outcome: String) = StableResponsesObservation(TokenCountDiagnostics(
    responses = ResponsesRequestDiagnostics(id, "provider", "2026-12-20T00:00:00Z", 1, outcome, emptyList()),
))

private suspend fun KodexAgentStorage.assess(stateful: Boolean = false) = assessSamplingRecovery(
    currentMainTrackFrontier(), if (stateful) RemoteEffectMutability.Stateful else RemoteEffectMutability.Pure,
    SAMPLING_MAX_RECOVERY_RETRIES,
)
