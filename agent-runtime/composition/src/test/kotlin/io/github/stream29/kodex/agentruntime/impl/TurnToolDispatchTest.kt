package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.plan.updatePlanTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val turnToolDispatchTest by testSuite {
    test("a plan tool uses the ordinary completion path exactly once before follow-up sampling") {
        coroutineScope {
            val plan = pendingPlan("plan")
            var samples = 0
            mockOpenAiClient {}.use { client ->
                val provider = completingProvider(ResponsesLlmProvider(client)) {
                    if (++samples == 1) {
                        commit(currentFrontier(), listOf(UnstableSnapshot(listOf(plan))))
                        RequestFinish.Continue
                    } else {
                        assertEquals(emptyList(), storage.getUnstableAtOrNull(storage.latestIndex()))
                        RequestFinish.Finish
                    }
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
                        f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("changed")))
                        finish.complete(Unit)
                        withTimeout(5_000) { worker.await() }
                        assertEquals(2, samples)
                        assertTrue(f.errors.isEmpty())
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
                    val second = pendingPlan("two")
                    f.storage.append(UnstableSnapshot(listOf(first, second)))
                    val error = async(start = CoroutineStart.UNDISPATCHED) { f.store.subscribeTurnErrors(testAgent).first() }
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
                    val calls = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate))
                        .map { (it.commit as StablePlanUpdate).callId }
                    assertEquals(listOf(first.callId, second.callId), calls)
                }
            }
        }
    }
}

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
