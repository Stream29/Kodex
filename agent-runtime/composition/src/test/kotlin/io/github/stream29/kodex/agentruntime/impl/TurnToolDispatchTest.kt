package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.plan.updatePlanTool
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertIs
import kotlin.test.assertTrue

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

    test("Resume bypasses exactly the leading Steer prefix while tools are pending") {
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
                    f.store.enqueueControl(testAgent, steer("queued"))
                    f.store.enqueueControl(testAgent, TurnControl.Resume("resume"))
                    f.runtime.drainControls()
                    assertEquals(listOf(listOf("queued")), selections)
                    assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                    assertEquals(emptyList(), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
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

private fun pendingPlan(id: String) = PendingPlanUpdate(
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
