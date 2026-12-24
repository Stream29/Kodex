package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.provider.llm.gemini.*
import io.github.stream29.kodex.provider.llm.responses.MAX_RETRIES
import io.github.stream29.kodex.provider.llm.responses.ResponsesAttemptFailure
import io.github.stream29.kodex.provider.llm.responses.nextRetry
import io.github.stream29.kodex.provider.llm.responses.pendingDispatch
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

    test("Gemini replay requires explicit purity for every outstanding dispatch") {
        val pure = ResponsesRequestDiagnostics("a", "provider", "2026-12-20T00:00:00Z", 1,
            "Gemini:DispatchPending", emptyList(), reason = GEMINI_PURE_DISPATCH)
        assertEquals(1, SamplingEvidence(0, mapOf("a" to pure)).geminiRetries())
        for (other in listOf(pure.copy(reason = null), pure.copy(reason = GEMINI_STORED_DISPATCH),
            pure.copy(outcome = "Gemini:OutcomeUnconfirmed"))) {
            assertFailsWith<IllegalStateException> {
                SamplingEvidence(0, mapOf("a" to pure, "b" to other.copy(logicalRequestId = "b"))).geminiRetries()
            }
        }
    }

    test("unconfirmed dispatch and subsequent retries share one budget") {
        val memory = testStateStorage()
        val pending = pendingDispatch("a", "provider", "2026-12-20T00:00:00Z", 1)
        val head = memory.appendTestCommits(StableResponsesObservation(TokenCountDiagnostics(responses = pending)))
        val evidence = memory.samplingEvidenceAt(memory.currentMainTrackFrontier(), head)
        assertEquals("DispatchPending", evidence.pending.getValue("a").outcome)
        memory.appendTestCommits(Resume(ResumeReason.Recovery))
        var retries = memory.assess().requireRetries("Responses")
        assertEquals(1, retries)
        val failure = ResponsesAttemptFailure(null, allowUnmappedRetry = true, mayResample = true)
        for (attempt in 2..MAX_RETRIES) {
            val retry = assertNotNull(failure.nextRetry(retries))
            assertEquals(attempt, retry.attempt)
            memory.appendTestCommits(retry)
            retries = retry.attempt
        }
        assertNull(failure.nextRetry(retries))
        assertEquals(SamplingRecoveryDecision.Proceed(MAX_RETRIES), memory.assess())
        memory.appendTestCommits(observation("b", "OutcomeUnconfirmed"))
        assertEquals(SamplingRecoveryDecision.FenceBudgetExhausted(7, 6), memory.assess())
    }

    test("acknowledgement recovery requires exactly one matching success beyond the sampled head") {
        for (outcome in listOf("Success", "Gemini:Success")) {
            val memory = testStateStorage()
            val success = observation("a", outcome)
            val head = memory.appendTestCommits(success)
            val frontier = memory.currentMainTrackFrontier()
            suspend fun receipt() = memory.successAfter(frontier, head, "a", outcome)
            memory.appendTestCommits(observation("a", outcome.replace("Success", "DispatchPending")),
                observation("b", outcome))
            assertNull(receipt())
            val meta = if (outcome == "Success") {
                LlmRequestMeta.Response(1, 1, 1, diagnostics = success.diagnostics)
            } else {
                geminiRequestMeta(null, 1, null, null, 128, 0, success.diagnostics)
            }
            val records = samplingRecords(meta, success.diagnostics)
            if (outcome == "Gemini:Success") {
                assertEquals(listOf<AgentCommit>(LlmRequestMeta.Usage(contextWindowTokens = 128), success), records)
            }
            val index = memory.appendTestCommits(*records.toTypedArray())
            assertEquals(index, receipt())
            assertEquals(SamplingRecoveryDecision.Proceed(0), memory.assess(stateful = true))
            memory.appendTestCommits(success)
            assertNull(receipt())
        }
    }
}

private fun observation(id: String, outcome: String) = StableResponsesObservation(TokenCountDiagnostics(
    responses = ResponsesRequestDiagnostics(id, "provider", "2026-12-20T00:00:00Z", 1, outcome, emptyList()),
))

private suspend fun KodexAgentStorage.assess(stateful: Boolean = false) = assessSamplingRecovery(
    currentMainTrackFrontier(), if (stateful) RemoteEffectMutability.Stateful else RemoteEffectMutability.Pure,
    SAMPLING_MAX_RECOVERY_RETRIES,
)
