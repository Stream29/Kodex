package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.provider.llm.ContinuationObligation
import io.github.stream29.kodex.provider.llm.ProviderTurn
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionAcpState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionWindowState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ResponseItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure mathematical model checks for ACP prompt termination classification, cross-lease bounded
 * no-progress recovery budgets, watermark rollback algebra, and recovery prompt prefixing.
 */
class AcpRecoveryModelTest {
    @Test
    fun terminationClassificationTruthTable() {
        val stopReasons = listOf("end_turn", "cancelled", "refusal", "max_tokens", "max_turn_requests")
        val alerts = listOf(
            null to false,
            "⚠ NOT_FOUND (code 404): Requested entity was not found." to true,
            "⚠ Individual quota reached." to false,
        )
        val alertCases = alerts.flatMap { (message, transient) ->
            listOf(null, "duplicate label").map { reason -> Triple(message, transient, reason) }
        }
        for (stopReason in stopReasons) {
            for (cooperativeCancelled in listOf(false, true)) {
                for (allowAlertResume in listOf(false, true)) {
                    for (retiredPending in listOf(0, 1, 2)) {
                        for (hasFinalText in listOf(false, true)) {
                            for (awaitingNativeAsk in listOf(false, true)) {
                                for ((segmentAlert, isTransient, invalidReason) in alertCases) {
                                    val input = AcpPromptTerminationInput(
                                        stopReason = stopReason,
                                        cooperativeCancelled = cooperativeCancelled,
                                        allowAlertResume = allowAlertResume,
                                        retiredPendingToolCount = retiredPending,
                                        hasFinalText = hasFinalText,
                                        awaitingNativeAsk = awaitingNativeAsk,
                                        segmentAlert = segmentAlert,
                                        isTransientSegmentAlert = isTransient,
                                        invalidNativeAskReason = invalidReason,
                                    )
                                    val actual = classifyAcpPromptTermination(input)
                                    when {
                                        cooperativeCancelled && stopReason == "cancelled" ->
                                            assertEquals(AcpPromptTerminationDecision.Preempted, actual, "$input")
                                        segmentAlert != null && allowAlertResume && stopReason == "end_turn" && isTransient ->
                                            assertEquals(AcpPromptTerminationDecision.TransientAlertResume(segmentAlert), actual, "$input")
                                        segmentAlert != null ->
                                            assertEquals(AcpPromptTerminationDecision.TerminalFailure(segmentAlert), actual, "$input")
                                        stopReason != "end_turn" ->
                                            assertIs<AcpPromptTerminationDecision.TerminalFailure>(actual, "$input")
                                        awaitingNativeAsk ->
                                            assertEquals(AcpPromptTerminationDecision.AwaitingNativeAsk, actual, "$input")
                                        invalidReason != null ->
                                            assertIs<AcpPromptTerminationDecision.TerminalFailure>(actual, "$input")
                                        retiredPending > 0 || !hasFinalText ->
                                            assertIs<AcpPromptTerminationDecision.RecoverableInterruption>(actual, "$input")
                                        else ->
                                            assertEquals(AcpPromptTerminationDecision.CompleteFinal, actual, "$input")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Retired pending tools with non-blank final text NEVER complete as Final.
        val retiredWithText = classifyAcpPromptTermination(
            AcpPromptTerminationInput(
                stopReason = "end_turn",
                cooperativeCancelled = false,
                allowAlertResume = true,
                retiredPendingToolCount = 1,
                hasFinalText = true,
                awaitingNativeAsk = false,
                segmentAlert = null,
                isTransientSegmentAlert = false,
            ),
        )
        assertIs<AcpPromptTerminationDecision.RecoverableInterruption>(retiredWithText)

        // Answered/cleared native ask (awaitingNativeAsk=false) does NOT exempt empty end_turn.
        val answeredAskEmptyEnd = classifyAcpPromptTermination(
            AcpPromptTerminationInput(
                stopReason = "end_turn",
                cooperativeCancelled = false,
                allowAlertResume = true,
                retiredPendingToolCount = 0,
                hasFinalText = false,
                awaitingNativeAsk = false,
                segmentAlert = null,
                isTransientSegmentAlert = false,
            ),
        )
        assertIs<AcpPromptTerminationDecision.RecoverableInterruption>(answeredAskEmptyEnd)
    }

    @Test
    fun crossLeaseBoundedRecoveryBudgetAlgebra() {
        // 1. Boundary commit predicate: new inbound / compaction / non-Recovery Resume reset scope;
        //    Recovery, cursors, invalidation (hot->cold), settings, retired tools, notes, logs do NOT.
        val boundaryCommits: List<AgentCommit> = listOf(
            StableUserMessage(listOf(ContentItem.InputText("hi"))),
            StableScriptRunExitedEvent(1, "cmd", "echo 1", 0),
            Work.Event.AwaitTimedOut(eventIds = emptyList()),
            CompactionPoint.Summary("summary"),
            Resume(ResumeReason.UserRequest),
            Resume(ResumeReason.Handoff),
            Resume(null),
        )
        for (commit in boundaryCommits) {
            assertTrue(isAcpPromptRecoveryBoundaryCommit(commit), "Expected boundary commit: $commit")
        }
        val nonBoundaryCommits: List<AgentCommit> = listOf(
            Resume(ResumeReason.Recovery),
            Continuation.Acp("c", AgentCwd("e", "/w"), "ext", 5L),
            Continuation.Invalid("external_session_missing", 5L),
            KodexAgentSettings(cwd = AgentCwd("e", "/w"), runner = AgentRunnerSettings.Acp(Recorded.Current(LlmConfig.Acp("c", emptyMap())))),
            StableAcpToolCall("t1", "tool", status = "failed"),
            IndexEvent.NoSteer.ProgressNote("note"),
            AssistantMessage.Commentary(listOf(ContentItem.OutputText("partial"))),
            StableReasoning(ResponseItem.Reasoning()),
            LlmRequestMeta.Usage(10L),
            StableRetry(1, "r1", recoveryScope = "acp-prompt:5"),
        )
        for (commit in nonBoundaryCommits) {
            assertFalse(isAcpPromptRecoveryBoundaryCommit(commit), "Expected non-boundary commit: $commit")
        }

        // 2. Cap = 3 total attempts (initial + 2 extra recoveries), preserving last real reason & exhaustion fence.
        val scope = acpPromptRecoveryScope(10L)
        val retriesLog = mutableListOf<StableRetry>()
        // Unrelated scopes and unscoped retries are ignored.
        retriesLog += StableRetry(2, "other-scope", recoveryScope = acpPromptRecoveryScope(9L))
        retriesLog += StableRetry(2, "compact-scope", recoveryScope = acpCompactRecoveryScope("cmd-1", MainTrackFrontier(RevertClock(0), TurnClock(1), 10L)))
        retriesLog += StableRetry(6, "sampling-retry", recoveryScope = null)

        // Attempt 1 (counted: silent end_turn) -> Recover(1)
        val s0 = reduceAcpScopedRecoveryState(scope, retriesLog)
        assertEquals(AcpScopedRecoveryState(0, null), s0)
        assertFalse(shouldEmitAcpProgressReset(s0.attempt, progressResetPersisted = false))
        val d1 = assertIs<AcpBoundedRecoveryDecision.Recover>(
            decideAcpBoundedRecovery(s0, observedRealProgressInAttempt = false, reason = "silent end_turn #1"),
        )
        assertEquals(1, d1.nextAttempt)
        retriesLog += StableRetry(d1.nextAttempt, d1.reason, scope)

        // Interleaved uncounted EOF across lease replacement leaves state unchanged at attempt=1.
        val sAfterEof = reduceAcpScopedRecoveryState(scope, retriesLog)
        assertEquals(AcpScopedRecoveryState(1, "silent end_turn #1"), sAfterEof)

        // Attempt 2 (counted: hot-bridge session missing) -> Recover(2)
        val d2 = assertIs<AcpBoundedRecoveryDecision.Recover>(
            decideAcpBoundedRecovery(sAfterEof, observedRealProgressInAttempt = false, reason = "session not found #2"),
        )
        assertEquals(2, d2.nextAttempt)
        retriesLog += StableRetry(d2.nextAttempt, d2.reason, scope)

        // Attempt 3 (counted: retired pending tool) -> Exhausted(3, alreadyPersisted=false) with last real reason.
        val s2 = reduceAcpScopedRecoveryState(scope, retriesLog)
        assertEquals(AcpScopedRecoveryState(2, "session not found #2"), s2)
        val d3 = assertIs<AcpBoundedRecoveryDecision.Exhausted>(
            decideAcpBoundedRecovery(s2, observedRealProgressInAttempt = false, reason = "retired tool #3"),
        )
        assertEquals(3, d3.finalAttempt)
        assertEquals("retired tool #3", d3.reason)
        assertFalse(d3.alreadyPersisted)
        retriesLog += StableRetry(d3.finalAttempt, d3.reason, scope)

        // Entry exhaustion fence after lease crash before Completed.Failure: alreadyPersisted=true, keeps last reason.
        val sExhausted = reduceAcpScopedRecoveryState(scope, retriesLog)
        assertTrue(sExhausted.isExhausted)
        assertEquals("retired tool #3", sExhausted.lastReason)
        val d4 = assertIs<AcpBoundedRecoveryDecision.Exhausted>(
            decideAcpBoundedRecovery(sExhausted, observedRealProgressInAttempt = false, reason = "should-not-run"),
        )
        assertEquals(3, d4.finalAttempt)
        assertEquals("retired tool #3", d4.reason)
        assertTrue(d4.alreadyPersisted)

        // 3. Atomic real-progress reset survives subsequent uncounted EOF across lease replacement.
        val scope2 = acpPromptRecoveryScope(20L)
        val log2 = mutableListOf(StableRetry(2, "prior failure", scope2))
        val beforeProgress = reduceAcpScopedRecoveryState(scope2, log2)
        assertTrue(shouldEmitAcpProgressReset(beforeProgress.attempt, progressResetPersisted = false))
        assertFalse(shouldEmitAcpProgressReset(beforeProgress.attempt, progressResetPersisted = true))
        log2 += StableRetry(0, "progress", scope2)
        // Lease crashes with uncounted EOF; next lease reads attempt=0!
        val afterProgressAndEof = reduceAcpScopedRecoveryState(scope2, log2)
        assertEquals(AcpScopedRecoveryState(0, null), afterProgressAndEof)
        val nextAfterReset = assertIs<AcpBoundedRecoveryDecision.Recover>(
            decideAcpBoundedRecovery(afterProgressAndEof, observedRealProgressInAttempt = false, reason = "fresh failure"),
        )
        assertEquals(1, nextAfterReset.nextAttempt)

        // 4. Real progress followed by counted interruption in the SAME attempt resets base to 0 -> Recover(1).
        val sameAttemptReset = assertIs<AcpBoundedRecoveryDecision.Recover>(
            decideAcpBoundedRecovery(
                previousState = AcpScopedRecoveryState(2, "old"),
                observedRealProgressInAttempt = true,
                reason = "interrupted after progress",
            ),
        )
        assertEquals(1, sameAttemptReset.nextAttempt)
    }

    @Test
    fun watermarkRollbackAlgebra() {
        val cwd = AgentCwd("env-1", "/repo")
        val cursorAt10 = Continuation.Acp("client-1", cwd, "ext-1", lastDispatchedCommitIndex = 10L)
        val coord = AcpCommittedCursorCoordinate(commitIndex = 11L, partIndex = 0, cursor = cursorAt10)

        fun input(
            disposition: AcpPromptDispatchDisposition = AcpPromptDispatchDisposition.ExternalSessionMissing,
            hasExecutionUpdate: Boolean = false,
            cursorQuarantined: Boolean = false,
            committed: AcpCommittedCursorCoordinate? = coord,
            active: AcpCommittedCursorCoordinate? = coord,
            rollbackTarget: Long = 6L,
            ownershipLost: Boolean = false,
            drifted: Boolean = false,
        ) = AcpWatermarkRollbackInput(
            disposition = disposition,
            hasExecutionUpdate = hasExecutionUpdate,
            cursorQuarantined = cursorQuarantined,
            committedCursor = committed,
            currentActiveCursor = active,
            rollbackTargetWatermark = rollbackTarget,
            writeOwnershipLost = ownershipLost,
            frontierDriftedSameClock = drifted,
        )

        // Provably not accepted (NotAttempted / ExternalSessionMissing) with 0 updates rolls back to prevW or cold w0 (incl. 0L).
        assertEquals(AcpWatermarkRollbackDecision.Rollback(6L), decideAcpWatermarkRollback(input(AcpPromptDispatchDisposition.ExternalSessionMissing, rollbackTarget = 6L)))
        assertEquals(AcpWatermarkRollbackDecision.Rollback(6L), decideAcpWatermarkRollback(input(AcpPromptDispatchDisposition.NotAttempted, rollbackTarget = 6L)))
        assertEquals(AcpWatermarkRollbackDecision.Rollback(0L), decideAcpWatermarkRollback(input(AcpPromptDispatchDisposition.ExternalSessionMissing, rollbackTarget = 0L)))

        // Target equal to current watermark avoids redundant cursor writes.
        assertEquals(AcpWatermarkRollbackDecision.AlreadyAtTarget, decideAcpWatermarkRollback(input(rollbackTarget = 10L)))

        // Unknown outcome (EOF/timeout/cancel) or any execution update retains watermark.
        assertEquals(AcpWatermarkRollbackDecision.Retain, decideAcpWatermarkRollback(input(AcpPromptDispatchDisposition.UnknownOrAccepted)))
        assertEquals(AcpWatermarkRollbackDecision.Retain, decideAcpWatermarkRollback(input(hasExecutionUpdate = true)))
        assertEquals(AcpWatermarkRollbackDecision.Retain, decideAcpWatermarkRollback(input(cursorQuarantined = true)))

        // Active cursor coordinate mismatch retains watermark.
        assertEquals(
            AcpWatermarkRollbackDecision.Retain,
            decideAcpWatermarkRollback(input(active = coord.copy(commitIndex = 12L))),
        )
        assertEquals(
            AcpWatermarkRollbackDecision.Retain,
            decideAcpWatermarkRollback(input(active = coord.copy(partIndex = 1))),
        )
        assertEquals(
            AcpWatermarkRollbackDecision.Retain,
            decideAcpWatermarkRollback(input(active = coord.copy(cursor = cursorAt10.copy(externalSessionId = "ext-2")))),
        )
        assertEquals(AcpWatermarkRollbackDecision.Retain, decideAcpWatermarkRollback(input(active = null)))
        assertEquals(AcpWatermarkRollbackDecision.Retain, decideAcpWatermarkRollback(input(committed = null)))

        // Same-clock drift triggers re-read; write ownership loss aborts with highest priority.
        assertEquals(AcpWatermarkRollbackDecision.ReReadSameClockDrift, decideAcpWatermarkRollback(input(drifted = true)))
        assertEquals(
            AcpWatermarkRollbackDecision.AbortOwnershipLost,
            decideAcpWatermarkRollback(input(ownershipLost = true, drifted = true)),
        )
    }

    @Test
    fun buildBusinessPartsPrependsVerificationPromptWithoutDuplication() {
        val inbound = listOf(AcpPromptPart.Text("first"), AcpPromptPart.Text("second"))
        val recovery = ProviderTurn(resumeReason = ResumeReason.Recovery)
        val handoff = ProviderTurn(resumeReason = ResumeReason.Handoff)
        val recoveryPrompt = assertIs<AcpPromptPart.Text>(buildBusinessParts(emptyList(), recovery)?.single())
        val handoffPrompt = assertIs<AcpPromptPart.Text>(buildBusinessParts(emptyList(), handoff)?.single())
        assertFalse(recoveryPrompt == handoffPrompt)

        // Normal inbound stays untouched.
        assertEquals(inbound, buildBusinessParts(inbound, ProviderTurn()))
        assertEquals(inbound, buildBusinessParts(inbound, ProviderTurn(resumeReason = ResumeReason.UserRequest)))

        // Recovery or InterruptedWork prepends verification prompt ONCE even when inboundParts is non-empty.
        assertEquals(
            listOf(recoveryPrompt) + inbound,
            buildBusinessParts(inbound, recovery),
        )
        assertEquals(
            listOf(recoveryPrompt) + inbound,
            buildBusinessParts(inbound, ProviderTurn(continuationObligation = ContinuationObligation.InterruptedWork)),
        )
        assertEquals(
            listOf(recoveryPrompt) + inbound,
            buildBusinessParts(
                inbound,
                ProviderTurn(
                    resumeReason = ResumeReason.Recovery,
                    continuationObligation = ContinuationObligation.InterruptedWork,
                ),
            ),
        )

        // Handoff preserves its own prompt; combined with InterruptedWork prepends both once in stable order.
        assertEquals(
            listOf(handoffPrompt) + inbound,
            buildBusinessParts(inbound, handoff),
        )
        assertEquals(
            listOf(handoffPrompt, recoveryPrompt) + inbound,
            buildBusinessParts(
                inbound,
                ProviderTurn(
                    resumeReason = ResumeReason.Handoff,
                    continuationObligation = ContinuationObligation.InterruptedWork,
                ),
            ),
        )

        // Empty inbound with both Recovery and InterruptedWork never duplicates the verification prompt.
        assertEquals(
            listOf(recoveryPrompt),
            buildBusinessParts(
                emptyList(),
                ProviderTurn(
                    resumeReason = ResumeReason.Recovery,
                    continuationObligation = ContinuationObligation.InterruptedWork,
                ),
            ),
        )
        assertNull(buildBusinessParts(emptyList(), ProviderTurn()))
    }

    @Test
    fun continuationReducerIsAssociativeAcrossCompactionsAndLegacyCheckpointsStayConservative() {
        val cwd = AgentCwd("env-1", "/repo")
        val settings = KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.Acp(Recorded.Current(LlmConfig.Acp("c", emptyMap()))))
        val askSet = setOf(AskId(11L))
        val handover = Continuation.Acp("c", cwd, "ext-1", lastDispatchedCommitIndex = 5L, waitingForAskIds = askSet)
        val dispatch = Continuation.Acp("c", cwd, "ext-1", lastDispatchedCommitIndex = 5L, waitingForAskIds = emptySet())

        // 1. Handover -> compact #1 -> Recovery -> compact #2 matches uncompacted reduction.
        val uncompacted = reduceAcpContinuationState(
            ModelWindow(
                checkpoint = null,
                suffix = listOf(
                    IndexedAgentCommit(6L, handover),
                    IndexedAgentCommit(7L, Resume(ResumeReason.Recovery)),
                ),
            ),
            settings,
        )!!
        assertEquals(CompactionAcpState.Origin.Handover, uncompacted.origin)
        assertFalse(uncompacted.explicitResumeAfterOrigin)
        assertEquals(askSet, uncompacted.waitingForAskIds)
        assertEquals(Resume(ResumeReason.Recovery), uncompacted.unconsumedResume)

        val c1 = CompactionPoint.Summary(
            summary = "c1",
            windowState = CompactionWindowState(v = 1, acp = uncompacted.toCompactionAcpState()),
        )
        val afterC1 = reduceAcpContinuationState(
            ModelWindow(
                checkpoint = IndexedAgentCommit(8L, c1, partIndex = 0),
                suffix = listOf(
                    IndexedAgentCommit(8L, settings, partIndex = 1),
                    IndexedAgentCommit(8L, handover, partIndex = 2),
                ),
            ),
            settings,
        )!!
        assertEquals(uncompacted.toCompactionAcpState(), afterC1.toCompactionAcpState())

        val c2 = CompactionPoint.Summary(
            summary = "c2",
            windowState = CompactionWindowState(v = 1, acp = afterC1.toCompactionAcpState()),
        )
        val afterC2 = reduceAcpContinuationState(
            ModelWindow(
                checkpoint = IndexedAgentCommit(9L, c2, partIndex = 0),
                suffix = listOf(
                    IndexedAgentCommit(9L, handover, partIndex = 1),
                    IndexedAgentCommit(10L, Resume(ResumeReason.UserRequest), partIndex = 0),
                ),
            ),
            settings,
        )!!
        assertTrue(afterC2.explicitResumeAfterOrigin)
        assertEquals(Resume(ResumeReason.UserRequest), afterC2.unconsumedResume)

        // 2. Steer after handover flips inputAfterOrigin to true across compaction.
        val withSteer = reduceAcpContinuationState(
            ModelWindow(
                checkpoint = IndexedAgentCommit(9L, c2, partIndex = 0),
                suffix = listOf(
                    IndexedAgentCommit(9L, handover, partIndex = 1),
                    IndexedAgentCommit(10L, StableUserMessage(listOf(ContentItem.InputText("new"))), partIndex = 0),
                ),
            ),
            settings,
        )!!
        assertTrue(withSteer.inputAfterOrigin)

        // 3. Legacy checkpoint without window_state.acp never assumes an open copied dispatch terminated.
        val legacy = CompactionPoint.Summary(summary = "legacy")
        val legacyState = reduceAcpContinuationState(
            ModelWindow(
                checkpoint = IndexedAgentCommit(8L, legacy, partIndex = 0),
                suffix = listOf(IndexedAgentCommit(8L, dispatch, partIndex = 1)),
            ),
            settings,
        )!!
        assertEquals(CompactionAcpState.Origin.Unknown, legacyState.origin)
        assertFalse(legacyState.terminated)
    }
}
