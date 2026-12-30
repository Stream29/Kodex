package io.github.stream29.kodex.provider.llm

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.provider.llm.gemini.*
import io.github.stream29.kodex.provider.llm.responses.MAX_RETRIES
import io.github.stream29.kodex.provider.llm.responses.ResponsesAttemptFailure
import io.github.stream29.kodex.provider.llm.responses.nextRetry
import io.github.stream29.kodex.provider.llm.responses.pendingDispatch
import kotlin.test.*

val samplingRecoveryTest by testSuite {
    test("historical unknown outcome ends on real ACP progress, never on a bare cursor, note or attached resume") {
        val pending = listOf(
            IndexedAgentCommit(1, observation("prior", "OutcomeUnconfirmed")),
            IndexedAgentCommit(2, StableRetry(1, "retry")),
            IndexedAgentCommit(3, Continuation.Acp("client", AgentCwd("env", "/"), "session", 2, emptySet())),
            IndexedAgentCommit(4, IndexEvent.NoSteer.ProgressNote("progress")),
            IndexedAgentCommit(4, LlmRequestMeta.Usage(4L), partIndex = 1),
            IndexedAgentCommit(5, testResponsesSettings()),
            IndexedAgentCommit(5, Resume(ResumeReason.UserRequest), partIndex = 1),
        )
        val unresolved = ModelWindow(null, pending).samplingEvidence()
        assertEquals(setOf("prior"), unresolved.unconfirmed)
        assertTrue(unresolved.blocksCompaction)
        for (progress in listOf(
            LlmRequestMeta.Response(1L, 1L, 1L, timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn),
            testAssistantMessage("done"), Completed.Success, testUserMessage("next"),
        )) {
            val completed = pending + IndexedAgentCommit(6, progress)
            assertFalse(ModelWindow(null, completed).samplingEvidence().blocksCompaction)
            val current = ModelWindow(null, completed + IndexedAgentCommit(7, observation("new", "DispatchPending")))
            assertEquals(setOf("new"), current.samplingEvidence().unconfirmed)
        }
    }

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

    test("foreground Gemini dispatches share a bounded recovery budget regardless of storage") {
        val pure = ResponsesRequestDiagnostics("a", "provider", "2026-12-20T00:00:00Z", 1,
            "Gemini:DispatchPending", emptyList(), reason = GEMINI_PURE_DISPATCH)
        for (marker in listOf("Gemini:store=false", "Gemini:store=true")) {
            for (outcome in listOf("Gemini:DispatchPending", "Gemini:TransientFailure")) {
                val pending = mapOf("a" to pure.copy(reason = marker, outcome = outcome))
                for (k in 0 until SAMPLING_MAX_RECOVERY_RETRIES) {
                    assertEquals(k + 1, SamplingEvidence(k, pending).geminiRetries())
                }
                assertFailsWith<IllegalStateException> {
                    SamplingEvidence(SAMPLING_MAX_RECOVERY_RETRIES, pending).geminiRetries()
                }
            }
        }
        for (other in listOf(pure.copy(reason = null), pure.copy(reason = "Gemini:store=true,stream=false"),
            pure.copy(outcome = "DispatchPending"), pure.copy(reason = "Gemini:background=true"),
            pure.copy(outcome = "Gemini:OutcomeUnconfirmed"))) {
            assertFailsWith<IllegalStateException> {
                SamplingEvidence(0, mapOf("a" to pure, "b" to other.copy(logicalRequestId = "b"))).geminiRetries()
            }
        }
    }

    test("Gemini retry admission is the intersection of transient failure, unexposed output and remaining budget") {
        val transientStatuses = setOf(408, 429) + (500..599)
        val classifications = (300..599).map { status ->
            geminiRejected(null, status, hasPrevious = true) to (status in transientStatuses)
        } + listOf(GeminiTransient.TRANSPORT, GeminiTransient.SSE_IDLE, null).map { origin ->
            GeminiInteractionsException(GeminiInteractionsErrorKind.OUTCOME_UNKNOWN, "", transient = origin) to
                (origin != null)
        }
        for ((failure, transient) in classifications) {
            for (used in 0..SAMPLING_MAX_RECOVERY_RETRIES) {
                assertNull(failure.nextGeminiRetry(used, exposedText = true))
                val expected = (used + 1).takeIf { transient && it <= SAMPLING_MAX_RECOVERY_RETRIES }
                assertEquals(expected, failure.nextGeminiRetry(used, exposedText = false)?.attempt)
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

    test("sampling evidence is closed to the checkpoint suffix and respects same-group part order") {
        val point = IndexedAgentCommit(500, CompactionPoint.Pruned(listOf(CompactionPoint.Handoff(1L, 0))), partIndex = 2)
        val preCut = IndexedAgentCommit(500, observation("pre", "OutcomeUnconfirmed"), partIndex = 1)
        val postDispatch = IndexedAgentCommit(500, observation("post", "DispatchPending"), partIndex = 3)
        val postRetry = IndexedAgentCommit(500, StableRetry(1, "post-retry"), partIndex = 4)
        val expected = ModelWindow(point, listOf(postDispatch, postRetry)).samplingEvidence()
        assertEquals(setOf("post"), expected.unconfirmed)
        assertTrue(expected.blocksCompaction)
        assertEquals(SamplingRecoveryDecision.Proceed(2), expected.decide(RemoteEffectMutability.Pure, MAX_RETRIES))
        assertEquals(
            SamplingRecoveryDecision.FenceRemoteUnconfirmed(listOf("post")),
            expected.decide(RemoteEffectMutability.Stateful, MAX_RETRIES),
        )
        for (oldCount in listOf(0, 225)) {
            val prefix = List(oldCount) { index ->
                val commitIndex = index + 1L
                if (index % 2 == 0) IndexedAgentCommit(commitIndex, CompactionPoint.Summary("old"))
                else IndexedAgentCommit(commitIndex, observation("old-$index", "OutcomeUnconfirmed"))
            }
            val storage = InMemoryKodexAgentStorage.importCommits(
                null,
                prefix + listOf(
                    IndexedAgentCommit(500, StableRetry(6, "old-retry"), partIndex = 0),
                    preCut,
                    point,
                    postDispatch,
                    postRetry,
                ),
            )
            val actual = storage.samplingEvidenceAt(MainTrackFrontier(RevertClock(0), TurnClock(0), 500), 500)
            assertEquals(expected.unconfirmed, actual.unconfirmed)
            assertEquals(expected.blocksCompaction, actual.blocksCompaction)
            assertEquals(
                expected.decide(RemoteEffectMutability.Pure, MAX_RETRIES),
                actual.decide(RemoteEffectMutability.Pure, MAX_RETRIES),
            )
        }
        val empty = InMemoryKodexAgentStorage.importCommits(null, emptyList())
        assertFailsWith<RevertClockMismatchException> {
            empty.samplingEvidenceAt(MainTrackFrontier(RevertClock(1), TurnClock(0), 0), 0)
        }
        assertFailsWith<IllegalArgumentException> {
            ModelWindow(point, listOf(preCut)).samplingEvidence()
        }
        assertFailsWith<IllegalArgumentException> {
            ModelWindow(point, listOf(postRetry, postDispatch)).samplingEvidence()
        }
    }

    test("settings, invalidations, switch-attached resumes and ignored types preserve evidence while explicit resumes reset by part") {
        val requiredTypes = CommitType.StateHistoryCommitTypes +
            CommitType.LogProviderRequest +
            CommitType.LogOther +
            CommitType.SnapshotLlmSettings +
            CommitType.Continuation
        assertTrue(samplingEvidenceTypes.containsAll(requiredTypes))

        val settings = testCodexSettings(privateInvalidThrough = HistoryPosition(1, 0))
        val invalid = Continuation.Invalid(SwitchLlmInvalidationReason)
        val acpCursor = Continuation.Acp("client", AgentCwd("env", "/repo"), "session", 1)
        val settled = testCompletedTool(testFunctionCall("a", "c1"), "ok")
        val base = listOf(
            IndexedAgentCommit(1, observation("id", "DispatchPending"), partIndex = 0),
            IndexedAgentCommit(1, StableRetry(1, "retry"), partIndex = 1),
        )
        val nonResetting = listOf(
            listOf(IndexedAgentCommit(2, settings)),
            listOf(IndexedAgentCommit(2, invalid)),
            listOf(IndexedAgentCommit(2, acpCursor)),
            listOf(IndexedAgentCommit(2, IndexEvent.NoSteer.ProgressNote("note"))),
            listOf(IndexedAgentCommit(2, Snapshot.PendingTools(emptyList()))),
            listOf(
                IndexedAgentCommit(2, settings, partIndex = 0),
                IndexedAgentCommit(2, invalid, partIndex = 1),
                IndexedAgentCommit(2, Resume(), partIndex = 2),
            ),
            listOf(
                IndexedAgentCommit(2, settings, partIndex = 0),
                IndexedAgentCommit(2, Resume(), partIndex = 1),
            ),
            listOf(
                IndexedAgentCommit(2, Resume(), partIndex = 0),
                IndexedAgentCommit(2, settings, partIndex = 1),
            ),
            listOf(
                IndexedAgentCommit(2, Snapshot.PendingTools(emptyList()), partIndex = 0),
                IndexedAgentCommit(2, settled, partIndex = 1),
                IndexedAgentCommit(2, settings, partIndex = 2),
                IndexedAgentCommit(2, invalid, partIndex = 3),
                IndexedAgentCommit(2, Resume(), partIndex = 4),
            ),
        )
        for (tail in nonResetting) {
            val evidence = ModelWindow(null, base + tail).samplingEvidence()
            assertEquals(setOf("id"), evidence.unconfirmed)
            assertTrue(evidence.blocksCompaction)
            assertEquals(SamplingRecoveryDecision.Proceed(2), evidence.decide(RemoteEffectMutability.Pure, MAX_RETRIES))
        }

        val compactionCut = IndexedAgentCommit(10, CompactionPoint.Native(encryptedContent = "c1"), partIndex = 0)
        val compactionEvidence = ModelWindow(
            compactionCut,
            listOf(
                IndexedAgentCommit(10, StableRetry(1, "obs"), partIndex = 1),
                IndexedAgentCommit(10, Resume(), partIndex = 2),
            ),
        ).samplingEvidence()
        assertTrue(compactionEvidence.blocksCompaction)
        assertEquals(SamplingRecoveryDecision.Proceed(1), compactionEvidence.decide(RemoteEffectMutability.Pure, MAX_RETRIES))

        val partBoundary = ModelWindow(
            null,
            listOf(
                IndexedAgentCommit(3, observation("before", "DispatchPending"), partIndex = 0),
                IndexedAgentCommit(3, Resume(ResumeReason.UserRequest), partIndex = 1),
                IndexedAgentCommit(3, observation("after", "DispatchPending"), partIndex = 2),
            ),
        ).samplingEvidence()
        assertEquals(setOf("after"), partBoundary.unconfirmed)
        assertTrue(partBoundary.blocksCompaction)
        assertEquals(SamplingRecoveryDecision.Proceed(1), partBoundary.decide(RemoteEffectMutability.Pure, MAX_RETRIES))

        val storage = InMemoryKodexAgentStorage.importCommits(null, base)
        val beforeResume = storage.currentHead().headIndex
        val frontier = storage.currentMainTrackFrontier()
        storage.appendTestCommits(Resume())
        val afterResume = storage.samplingEvidenceAt(storage.currentMainTrackFrontier(), storage.currentHead().headIndex)
        assertFalse(afterResume.blocksCompaction)
        assertEquals(SamplingRecoveryDecision.Proceed(0), afterResume.decide(RemoteEffectMutability.Stateful, MAX_RETRIES))
        assertNull(storage.successAfter(frontier, beforeResume, "id", "Success"))
    }

    test("blocksCompaction matches non-empty pending or positive retries") {
        val pending = ResponsesRequestDiagnostics("a", "provider", "2026-12-20T00:00:00Z", 1, "DispatchPending", emptyList())
        assertFalse(SamplingEvidence(0, emptyMap()).blocksCompaction)
        assertTrue(SamplingEvidence(1, emptyMap()).blocksCompaction)
        assertTrue(SamplingEvidence(0, mapOf("a" to pending)).blocksCompaction)
        assertTrue(SamplingEvidence(1, mapOf("a" to pending)).blocksCompaction)

        val rejectedWithoutRetry = ModelWindow(
            null,
            listOf(
                IndexedAgentCommit(1, observation("a", "DispatchPending"), partIndex = 0),
                IndexedAgentCommit(1, observation("a", "Rejected"), partIndex = 1),
            ),
        ).samplingEvidence()
        assertFalse(rejectedWithoutRetry.blocksCompaction)

        val rejectedAfterRetry = ModelWindow(
            null,
            listOf(
                IndexedAgentCommit(1, observation("a", "DispatchPending"), partIndex = 0),
                IndexedAgentCommit(1, StableRetry(1, "retry"), partIndex = 1),
                IndexedAgentCommit(1, observation("a", "Rejected"), partIndex = 2),
            ),
        ).samplingEvidence()
        assertTrue(rejectedAfterRetry.blocksCompaction)

        val succeededWithoutRetry = ModelWindow(
            null,
            listOf(
                IndexedAgentCommit(1, observation("a", "DispatchPending"), partIndex = 0),
                IndexedAgentCommit(1, observation("a", "Success"), partIndex = 1),
            ),
        ).samplingEvidence()
        assertFalse(succeededWithoutRetry.blocksCompaction)

        val succeededAfterRetry = ModelWindow(
            null,
            listOf(
                IndexedAgentCommit(1, observation("a", "DispatchPending"), partIndex = 0),
                IndexedAgentCommit(1, StableRetry(1, "retry"), partIndex = 1),
                IndexedAgentCommit(1, observation("a", "Success"), partIndex = 2),
            ),
        ).samplingEvidence()
        assertTrue(succeededAfterRetry.unconfirmed.isEmpty())
        assertTrue(succeededAfterRetry.blocksCompaction)
    }
}

private fun testCodexSettings(privateInvalidThrough: HistoryPosition? = null): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("env", "/repo"),
        runner = AgentRunnerSettings.fresh(
            LlmConfig.Codex("test-provider", OpenAiModelId("test-model"), ReasoningEffort.Medium),
        ),
        privateInvalidThrough = privateInvalidThrough,
    )

private fun observation(id: String, outcome: String) = StableResponsesObservation(TokenCountDiagnostics(
    responses = ResponsesRequestDiagnostics(id, "provider", "2026-12-20T00:00:00Z", 1, outcome, emptyList()),
))

private suspend fun KodexAgentStorage.assess(stateful: Boolean = false) = assessSamplingRecovery(
    currentMainTrackFrontier(), if (stateful) RemoteEffectMutability.Stateful else RemoteEffectMutability.Pure,
    SAMPLING_MAX_RECOVERY_RETRIES,
)
