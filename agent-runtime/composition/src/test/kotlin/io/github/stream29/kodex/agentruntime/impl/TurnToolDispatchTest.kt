package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.plan.updatePlanTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val turnToolDispatchTest by testSuite {
    test("a plan tool uses the ordinary completion path exactly once before follow-up sampling") {
        coroutineScope {
            val plan = pendingPlan("plan")
            var samples = 0
            mockOpenAiClient {}.use { client ->
                val provider = object : ScriptedProvider({ turn ->
                    if (++samples == 1) {
                        commit(currentFrontier(), listOf(UnstableSnapshot(listOf(plan))))
                        RequestFinish.Continue
                    } else {
                        assertEquals(emptyList(), storage.getUnstableAtOrNull(storage.latestIndex()))
                        assertEquals(ContinuationObligation.SettledWork, turn.continuationObligation)
                        RequestFinish.Finish
                    }
                }) {
                    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
                        ResponsesLlmProvider(client).completeToolCall(host, completed)
                }
                updatePlanTool().use { tool ->
                    fixture(provider, tools = listOf(tool)) { f ->
                        f.store.enqueueControl(testAgent, steer("set a plan"))
                        f.runtime.drainControls()
                        assertEquals(2, samples)
                        val events = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate))
                        assertEquals(plan.arguments, (events.single().commit as StablePlanUpdate).arguments)
                    }
                }
            }
        }
    }

    test("tool failures preserve their cause and cannot complete a different call") {
        for (mismatch in listOf(false, true)) {
            val plan = pendingPlan("plan")
            var samples = 0
            mockOpenAiClient {}.use { client ->
                val provider = completingProvider(ResponsesLlmProvider(client)) {
                    if (++samples == 1) {
                        commit(currentFrontier(), listOf(UnstableSnapshot(listOf(plan))))
                        RequestFinish.Continue
                    } else RequestFinish.Finish
                }
                updatePlanTool().use { delegate ->
                    val tool = object : Tool by delegate {
                        override suspend fun handle(
                            pending: io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall,
                        ): AgentCommit.CompletedTool {
                            if (mismatch) return StablePlanUpdate("other", arguments = plan.arguments)
                            throw IllegalStateException("plan write failed", java.io.IOException("disk unavailable"))
                        }
                    }
                    fixture(provider, tools = listOf(tool)) { f ->
                        f.store.enqueueControl(testAgent, steer("set a plan"))
                        f.runtime.drainControls()
                        assertEquals(2, samples)
                        val event = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate)).single()
                        val completed = assertIs<StablePlanUpdate>(event.commit)
                        assertEquals(plan.callId, completed.callId)
                        val message = assertIs<StablePlanUpdateResult.Failure>(completed.result).message
                        val details = if (mismatch) listOf("IllegalArgumentException", "expected plan, got other")
                            else listOf("IllegalStateException", "plan write failed", "IOException", "disk unavailable")
                        details.forEach { assertContains(message, it) }
                    }
                }
            }
        }
    }

    test("a timeout arriving during a slow ordinary tool settles only after the tool completes") {
        coroutineScope {
            val plan = pendingPlan("slow")
            val await = pendingAwait("deadline")
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var now = testNow
            var samples = 0
            mockOpenAiClient {}.use { client ->
                val provider = completingProvider(ResponsesLlmProvider(client)) {
                    if (++samples == 1) {
                        commit(currentFrontier(), listOf(UnstableSnapshot(listOf(plan, await))))
                        RequestFinish.Continue
                    } else RequestFinish.Finish
                }
                updatePlanTool().use { delegate ->
                    val tool = object : Tool by delegate {
                        override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
                            entered.complete(Unit)
                            finish.await()
                            return delegate.handle(pending)
                        }
                    }
                    fixture(provider, tools = listOf(tool), clock = testClock { now }) { f ->
                        f.store.enqueueControl(testAgent, steer("start"))
                        val worker = async { f.runtime.drainControls() }
                        withTimeout(5_000) { entered.await() }
                        assertEquals(TurnPhase.ExecuteTool, assertIs<TurnState.Active>(f.store.getTurnState(testAgent)).phase)
                        now += 2.seconds
                        f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("timeout", f.storage.currentHead().revertClock, await.callId))
                        assertEquals(listOf(plan, await), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                        finish.complete(Unit)
                        withTimeout(5_000) { worker.await() }
                        val history = f.storage.getCommitsIn(
                            0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate, AgentCommitType.ToolAwaitEvent),
                        ).map { it.commit }
                        assertEquals(2, history.size)
                        assertEquals(plan.callId, assertIs<StablePlanUpdate>(history.first()).callId)
                        assertTrue(assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(history.last()).result).value.timedOut)
                        assertEquals(2, samples)
                        assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                        assertTrue(f.errors.isEmpty())
                    }
                }
            }
        }
    }

    test("reconfiguration that arrives during ExecuteTool resumes with ExecutionReconfigured") {
        coroutineScope {
            val plan = pendingPlan("active")
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var samples = 0
            mockOpenAiClient {}.use { client ->
                val responses = ResponsesLlmProvider(client)
                val provider = object : ScriptedProvider({ turn ->
                    if (++samples == 1) {
                        commit(currentFrontier(), listOf(UnstableSnapshot(listOf(plan))))
                        RequestFinish.Continue
                    } else {
                        assertEquals(ResumeReason.ExecutionReconfigured, turn.resumeReason)
                        assertEquals("/test/changed", storage.getSettingsAt(storage.latestIndex()).cwd.path)
                        RequestFinish.Finish
                    }
                }) {
                    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
                        responses.completeToolCall(host, completed)
                }
                updatePlanTool().use { delegate ->
                    val tool = object : Tool by delegate {
                        override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
                            entered.complete(Unit)
                            finish.await()
                            return delegate.handle(pending)
                        }
                    }
                    fixture(provider, tools = listOf(tool)) { f ->
                        f.store.enqueueControl(testAgent, steer("start"))
                        val worker = async { f.runtime.drainControls() }
                        withTimeout(5_000) { entered.await() }
                        f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Workspace(ExecutionWorkspace("changed"))))
                        finish.complete(Unit)
                        withTimeout(5_000) { worker.await() }
                        assertEquals(2, samples)
                        assertTrue(f.errors.isEmpty())
                    }
                }
            }
        }
    }

    test("R3: reconfiguration arriving during tool A yields before B; B skips on success, runs once on rejection, and obeys Steer prefix") {
        for (mode in listOf("accept", "reject", "behind_steer")) coroutineScope {
            val toolA = pendingPlan("tool-a")
            val toolB = pendingPlan("tool-b")
            val enteredA = CompletableDeferred<Unit>()
            val finishA = CompletableDeferred<Unit>()
            val dispatched = mutableListOf<String>()
            val turns = mutableListOf<ProviderTurn>()
            var samples = 0
            mockOpenAiClient {}.use { client ->
                val responses = ResponsesLlmProvider(client)
                val provider = object : ScriptedProvider({ turn ->
                    turns += turn
                    if (++samples == 1) {
                        commit(currentFrontier(), listOf(UnstableSnapshot(listOf(toolA, toolB))))
                        RequestFinish.Continue
                    } else {
                        RequestFinish.Finish
                    }
                }) {
                    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
                        responses.completeToolCall(host, completed)
                }
                val hooks = object : ExecutionReconfigureHooks {
                    override suspend fun validateAndNormalize(
                        agentId: AgentId, previous: KodexAgentSettings, targetCwd: AgentCwd,
                        targetConfig: AgentProviderConfig, continuation: ContinuationCursor?,
                        explicit: ResponsesExplicitFields, responsesOptions: AgentRunnerSettings.Responses?,
                    ) = if (mode == "reject") {
                        ExecutionReconfigureHooks.Validation.Rejected(SwitchLlmRejection.InvalidWorkspace, "rejected")
                    } else {
                        ExecutionReconfigureHooks.Validation.Accepted(targetCwd, targetConfig, responsesOptions)
                    }
                }
                updatePlanTool().use { delegate ->
                    val tool = object : Tool by delegate {
                        override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
                            dispatched += pending.callId
                            if (pending.callId == "tool-a") {
                                enteredA.complete(Unit)
                                finishA.await()
                            }
                            return delegate.handle(pending)
                        }
                    }
                    fixture(provider, tools = listOf(tool), reconfigureHooks = hooks) { f ->
                        f.store.enqueueControl(testAgent, steer("start-batch"))
                        val worker = async { f.runtime.drainControls() }
                        withTimeout(5_000) { enteredA.await() }
                        val epoch = f.storage.currentHead().revertClock
                        if (mode == "behind_steer") {
                            f.store.enqueueControl(testAgent, steer("prefix-steer"))
                        }
                        f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg-$mode", epoch, ResponsesPatch(model = OpenAiModelId("m-$mode"))))
                        finishA.complete(Unit)
                        withTimeout(5_000) { worker.await() }

                        val results = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate))
                            .map { assertIs<StablePlanUpdate>(it.commit) }
                        assertEquals(listOf("tool-a", "tool-b"), results.map { it.callId })
                        assertIs<StablePlanUpdateResult.Success>(results[0].result)
                        when (mode) {
                            "accept" -> {
                                assertEquals(listOf("tool-a"), dispatched)
                                assertContains(assertIs<StablePlanUpdateResult.Failure>(results[1].result).message, "before dispatch")
                                assertEquals(2, samples)
                                assertEquals(ResumeReason.ExecutionReconfigured, turns.last().resumeReason)
                                assertEquals(ContinuationObligation.SettledWork, turns.last().continuationObligation)
                                assertEquals(OpenAiModelId("m-accept"), (f.storage.getSettingsAt(f.storage.latestIndex()).runner as AgentRunnerSettings.Responses).providerConfig.model)
                                assertTrue(f.errors.isEmpty())
                            }
                            "reject" -> {
                                assertEquals(listOf("tool-a", "tool-b"), dispatched)
                                assertIs<StablePlanUpdateResult.Success>(results[1].result)
                                assertEquals(2, samples)
                                assertEquals(listOf(SwitchLlmRejection.InvalidWorkspace.name), f.errors.map { it.code })
                                assertEquals(OpenAiModelId("test-model"), (f.storage.getSettingsAt(f.storage.latestIndex()).runner as AgentRunnerSettings.Responses).providerConfig.model)
                            }
                            "behind_steer" -> {
                                // R behind Steer does NOT jump ahead during ToolPending; B completes normally before Steer + R run in FIFO.
                                assertEquals(listOf("tool-a", "tool-b"), dispatched)
                                assertIs<StablePlanUpdateResult.Success>(results[1].result)
                                assertEquals(2, samples)
                                assertEquals(ResumeReason.ExecutionReconfigured, turns.last().resumeReason)
                                assertEquals(OpenAiModelId("m-behind_steer"), (f.storage.getSettingsAt(f.storage.latestIndex()).runner as AgentRunnerSettings.Responses).providerConfig.model)
                                assertTrue(f.errors.isEmpty())
                            }
                        }
                    }
                }
            }
        }
    }

    test("Resume bypasses the leading AwaitTimeout and Steer prefix while tools are pending") {
        coroutineScope {
            val selections = mutableListOf<List<String>>()
            mockOpenAiClient {}.use { client ->
                val provider = completingProvider(ResponsesLlmProvider(client)) {
                    selections += storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.UserMessage))
                        .map { (it.commit as StableUserMessage).content.filterIsInstance<ContentItem.InputText>().single().text }
                    RequestFinish.Finish
                }
                fixture(provider) { f ->
                    f.storage.append(UnstableSnapshot(listOf(pendingPlan("interrupted-plan"))))
                    f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("stale", f.storage.currentHead().revertClock, "absent"))
                    f.store.enqueueControl(testAgent, steer("queued"))
                    f.store.enqueueControl(testAgent, TurnControl.Resume("resume"))
                    f.runtime.drainControls()
                    assertEquals(listOf(listOf("queued")), selections)
                    assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                    assertEquals(emptyList(), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                    assertTrue(f.errors.isEmpty())
                }
            }
        }
    }

    test("Stop during ExecuteTool clears ordinary pending tools before idle and does not sample again") {
        coroutineScope {
            val plan = pendingPlan("stopped")
            val await = pendingAwait("parked")
            val entered = CompletableDeferred<Unit>()
            var requests = 0
            mockOpenAiClient {}.use { client ->
                val provider = completingProvider(ResponsesLlmProvider(client)) {
                    assertEquals(1, ++requests, "Only the initial request that produced the tool may run")
                    commit(currentFrontier(), listOf(UnstableSnapshot(listOf(plan, await))))
                    RequestFinish.Continue
                }
                updatePlanTool().use { delegate ->
                    val tool = object : Tool by delegate {
                        override suspend fun handle(pending: PendingToolCall): Nothing {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    fixture(provider, tools = listOf(tool), recoverInterrupted = true) { f ->
                        f.store.enqueueControl(testAgent, steer("start"))
                        val worker = async { f.runtime.drainControls() }
                        withTimeout(5_000) { entered.await() }
                        val live = assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                        assertEquals(TurnPhase.ExecuteTool, live.phase)
                        val pendingWhenIdle = async(start = CoroutineStart.UNDISPATCHED) {
                            f.store.subscribeTurnState(testAgent).first { it == TurnState.NotActive }
                            f.storage.getUnstableAtOrNull(f.storage.latestIndex())
                        }
                        assertEquals(StopResult.Requested, f.store.signalCancel(testAgent, live.leaseId))
                        assertFailsWith<CancellationException> { withTimeout(5_000) { worker.await() } }
                        assertEquals(emptyList(), withTimeout(5_000) { pendingWhenIdle.await() })
                        val result = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate)).single()
                        assertIs<StablePlanUpdateResult.Failure>(assertIs<StablePlanUpdate>(result.commit).result)
                        assertIs<AgentState.Completed.Failure>(f.storage.getStateAt(f.storage.currentHead().revertClock, f.storage.latestIndex()))
                        assertEquals(1, requests, "Zero additional LLM requests after Stop")
                    }
                }
            }
        }
    }

    for (includeAwaits in listOf(false, true)) {
        test("ClearPending(includeAwaits=$includeAwaits) bypasses leading inputs under ToolPending without sampling") {
            coroutineScope {
                mockOpenAiClient {}.use { client ->
                    val responses = ResponsesLlmProvider(client)
                    val clearedModes = mutableListOf<Boolean>()
                    val provider = object : ScriptedProvider({ error("ClearPending must not sample") }) {
                        override suspend fun clearPending(
                            host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
                        ): Int {
                            clearedModes += includeAwaits
                            return responses.clearPending(host, message, includeAwaits, onCommitted)
                        }
                    }
                    fixture(provider) { f ->
                        val await = pendingAwait("parked")
                        f.storage.append(UnstableSnapshot(listOf(pendingPlan("ordinary"), await)))
                        val epoch = f.storage.currentHead().revertClock
                        // The queued inputs must not themselves cause a sample.
                        f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("unrelated-timeout", epoch, "absent"))
                        f.store.enqueueControl(testAgent, steer("stale-steer").copy(targetEpoch = RevertClock(epoch.value + 1)))
                        f.store.enqueueControl(testAgent, TurnControl.ClearPending("clear", epoch, includeAwaits = includeAwaits))
                        f.runtime.drainControls()
                        assertEquals(listOf(includeAwaits), clearedModes)
                        assertEquals(if (includeAwaits) emptyList() else listOf(await), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                        assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                        assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                        assertEquals(listOf("STALE_EPOCH"), f.errors.map { it.code })
                    }
                }
            }
        }
    }

    test("ClearPending drops continuation armed by an earlier Resume") {
        coroutineScope {
            fixture(ScriptedProvider({ error("ClearPending must discard the armed continuation") })) { f ->
                f.storage.append(steer("prior-input").events.single())
                f.store.enqueueControl(testAgent, TurnControl.Resume("resume"))
                f.store.enqueueControl(testAgent, TurnControl.ClearPending("clear", null))
                f.runtime.drainControls()
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    for (cancelling in listOf(true, false)) {
        test("Watchdog recovers expired ToolPending with cancelling=$cancelling") {
            coroutineScope {
                var now = 0L
                val sampled = mutableListOf<ResumeReason?>()
                mockOpenAiClient {}.use { client ->
                    val responses = ResponsesLlmProvider(client)
                    val provider = object : AgentLlmProvider by responses {
                        override suspend fun requestLlm(
                            host: ProviderHost, turn: ProviderTurn,
                            prefix: AgentContextPrefixSource,
                        ): RequestFinish {
                            assertEquals(emptyList(), host.storage.getUnstableAtOrNull(host.storage.latestIndex()))
                            sampled += turn.resumeReason
                            return RequestFinish.Finish
                        }
                    }
                    fixture(provider, nowMs = { now }) { f ->
                        val leaseId = TurnLeaseId("crashed")
                        f.store.startTurn(testAgent, leaseId)
                        val (_, frontier) = f.storage.beginTurn()
                        val running = TurnState.Active(leaseId, frontier.turnClock, TurnPhase.ExecuteTool)
                        assertTrue(f.store.transitionTurnState(testAgent, TurnState.Active(leaseId), running))
                        f.storage.append(UnstableSnapshot(listOf(pendingPlan("interrupted"))))
                        if (cancelling) {
                            assertEquals(StopResult.Requested, f.store.signalCancel(testAgent, leaseId))
                            f.store.enqueueControl(
                                testAgent, steer("stale-steer").copy(targetEpoch = RevertClock(frontier.revertClock.value + 1)),
                            )
                            f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("unrelated-timeout", frontier.revertClock, "absent"))
                        }
                        now += 30_000L
                        val watchdog = TurnWatchdog(f.store) {
                            val current = f.storage.currentMainTrackFrontier()
                            assertIs<AgentState.ToolPending>(f.storage.getStateAt(current.revertClock, current.mainTrackIndex))
                            TurnAgentSnapshot(current, WatchdogAgentPhase.ToolPending)
                        }
                        assertEquals(1, watchdog.reconcileExpired())
                        val queued = f.store.listControlsWithVersion(testAgent).commands
                        if (cancelling) {
                            assertEquals("Turn cancelled.", assertIs<TurnControl.FailTurn>(queued.first()).message)
                        } else {
                            assertEquals(ResumeReason.RecoveryAfterDisconnect, assertIs<TurnControl.Resume>(queued.last()).reason)
                        }
                        f.runtime.drainControls()
                        assertEquals(if (cancelling) emptyList() else listOf(ResumeReason.RecoveryAfterDisconnect), sampled)
                        assertEquals(emptyList(), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                        assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                        if (cancelling) {
                            assertIs<AgentState.Completed.Failure>(f.storage.getStateAt(f.storage.currentHead().revertClock, f.storage.latestIndex()))
                            assertEquals(listOf("CANCELLED"), f.errors.map { it.code })
                        } else {
                            assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                            assertEquals(emptyList(), f.errors.map { it.code })
                        }
                    }
                }
            }
        }
    }

    test("ClearPending retains the first native result on partial failure and a retry only visits remaining calls") {
        coroutineScope {
            mockOpenAiClient {}.use { client ->
                val responses = ResponsesLlmProvider(client)
                var shouldFail = true
                val provider = object : ScriptedProvider({ error("ClearPending must not sample") }) {
                    override suspend fun clearPending(
                        host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
                    ): Int = responses.clearPending(host, message, includeAwaits) {
                        onCommitted(it)
                        if (shouldFail) {
                            shouldFail = false
                            throw IllegalStateException("", java.io.IOException("second tool could not be cancelled"))
                        }
                    }
                }
                fixture(provider) { f ->
                    val first = pendingPlan("one")
                    val second = pendingAwait("two")
                    f.storage.append(UnstableSnapshot(listOf(first, second)))
                    val error = async(start = CoroutineStart.UNDISPATCHED) {
                        f.store.subscribeTurnErrors().first { it.agentId == testAgent }.error
                    }
                    f.store.enqueueControl(testAgent, TurnControl.ClearPending("first-clear", null))
                    f.runtime.drainControls()
                    val diagnostic = withTimeout(5_000) { error.await() }
                    assertEquals(PendingClearPartiallyCommittedCode, diagnostic.code)
                    listOf("IllegalStateException", "IOException", "second tool could not be cancelled")
                        .forEach { assertContains(diagnostic.message, it) }
                    assertEquals(listOf(second), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                    f.store.enqueueControl(testAgent, TurnControl.ClearPending("retry-clear", null))
                    f.runtime.drainControls()
                    assertEquals(emptyList(), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                    val calls = f.storage.getCommitsIn(
                        0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate, AgentCommitType.ToolAwaitEvent),
                    ).map { (it.commit as AgentCommit.CompletedTool).callId }
                    assertEquals(listOf(first.callId, second.callId), calls)
                }
            }
        }
    }

    test("a failed terminal cleanup releases the lease and wakes an already queued ClearPending") {
        coroutineScope {
            val first = pendingPlan("first")
            val second = pendingPlan("second")
            val cleanupEntered = CompletableDeferred<Unit>()
            val retryQueued = CompletableDeferred<Unit>()
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            var secondAttempts = 0
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun commitIfAt(
                    revertClock: RevertClock,
                    turnClock: TurnClock,
                    mainTrackIndex: MainTrackCommitIndex?,
                    commits: List<AgentCommit>,
                    timestamp: Instant,
                    replayThrough: Int?,
                    expectedLeaseId: String?,
                    pendingDrafts: List<io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft>?,
                    sourceEventIds: Map<Int, String>,
                ): Int {
                    if (commits.any { it is StableError }) {
                        cleanupEntered.complete(Unit)
                        retryQueued.await()
                        throw PendingSettlementFailure("terminal")
                    }
                    return backing.commitIfAt(
                        revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough, expectedLeaseId, pendingDrafts, sourceEventIds,
                    )
                }

                override suspend fun settlePendingIfAt(
                    revertClock: RevertClock,
                    turnClock: TurnClock,
                    pending: PendingRecord,
                    completed: AgentCommit.CompletedTool?,
                    timestamp: Instant,
                    trailingCommits: List<AgentCommit>,
                    expectedLeaseId: String?,
                    sourceEventIds: Map<Int, String>,
                    patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
                ): Int {
                    if (pending == second) when (++secondAttempts) {
                        1 -> error("explicit clear failed")
                        2 -> throw PendingSettlementFailure("worker")
                    }
                    return backing.settlePendingIfAt(
                        revertClock, turnClock, pending, completed, timestamp, trailingCommits, expectedLeaseId, sourceEventIds, patchSettings,
                    )
                }
            }
            mockOpenAiClient {}.use { client ->
                val provider = completingProvider(ResponsesLlmProvider(client)) { error("ClearPending must not sample") }
                val wakeups = mutableListOf<AgentId>()
                fixture(
                    provider, storage = storage, nowMs = { testNow.toEpochMilliseconds() },
                    clock = testClock(), onWakeup = { wakeups += it },
                ) { f ->
                    storage.append(UnstableSnapshot(listOf(first, second)))
                    val epoch = storage.currentHead().revertClock
                    val original = TurnControl.ClearPending("clear-partially", epoch)
                    val retry = TurnControl.ClearPending("clear-remainder", epoch)
                    assertEquals(ControlAdmission.Accepted, f.store.enqueueControl(testAgent, original))
                    val worker = async { assertFailsWith<PendingSettlementFailure> { f.runtime.drainControls() } }
                    try {
                        withTimeout(5_000) { cleanupEntered.await() }
                        val diagnostic = f.errors.single()
                        assertEquals(original.commandId, diagnostic.commandId)
                        assertEquals(PendingClearPartiallyCommittedCode, diagnostic.code)
                        assertEquals(listOf(second), storage.getUnstableAtOrNull(storage.latestIndex()))
                        assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                        assertEquals(ControlAdmission.Accepted, f.store.enqueueControl(testAgent, retry))
                        assertEquals(listOf(testAgent), wakeups, "Admission behind the live lease cannot wake the worker")
                    } finally {
                        retryQueued.complete(Unit)
                    }
                    val failure = withTimeout(5_000) { worker.await() }
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                    assertEquals(listOf(testAgent, testAgent), wakeups, "Release must wake the queued control")
                    assertEquals(listOf(retry), f.store.listControlsWithVersion(testAgent).commands)
                    assertEquals("worker", failure.stage)
                    assertEquals("terminal", assertIs<PendingSettlementFailure>(failure.suppressedExceptions.single()).stage)

                    f.runtime.drainControls()
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                    assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                    assertEquals(emptyList(), storage.getUnstableAtOrNull(storage.latestIndex()))
                    val calls = storage.getCommitsIn(
                        0..storage.latestIndex(), setOf(AgentCommitType.PlanUpdate),
                    ).map { (it.commit as StablePlanUpdate).callId }
                    assertEquals(listOf(first.callId, second.callId), calls)
                    assertEquals(listOf(original.commandId), f.errors.map { it.commandId })
                }
            }
        }
    }
}

private class PendingSettlementFailure(val stage: String) : IllegalStateException("$stage cleanup failed")

internal fun pendingPlan(id: String) = PendingPlanUpdate(
    id, arguments = UpdatePlanArgs(plan = listOf(PlanItemArg("Finish $id", StepStatus.InProgress))),
)

private fun completingProvider(responses: ResponsesLlmProvider, sample: suspend ProviderHost.() -> RequestFinish) =
    object : ScriptedProvider({ sample() }) {
        override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
            responses.completeToolCall(host, completed)

        override suspend fun clearPending(
            host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
        ): Int = responses.clearPending(host, message, includeAwaits, onCommitted)
    }
