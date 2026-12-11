package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.createAgentTimelineControls
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

public actual suspend fun CoroutineScope.bindHttpAgentRuntime(
    agentId: AgentId,
    client: BusinessHttpClient,
    turnErrors: TurnErrorSubscription,
    onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding = bindHttpRuntime(agentId, client, turnErrors, onOwnerInvalid)

internal suspend fun CoroutineScope.bindHttpRuntime(
    agentId: AgentId,
    client: BusinessHttpClient,
    turnErrors: TurnErrorSubscription,
    onOwnerInvalid: (Throwable) -> Unit,
    notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
): HttpBoundAgent {
    val job = SupervisorJob(coroutineContext.job)
    val owner = CoroutineScope(coroutineContext + job)
    val core = BuiltInSessionCore(owner, agentId, client, turnErrors, {
        job.cancel()
        onOwnerInvalid(it)
    }, notifications = notifications)
    return try {
        core.awaitInitial()
        HttpBoundAgent(agentId, owner, core)
    } catch (failure: Throwable) {
        withContext(NonCancellable) { job.cancelAndJoin() }
        throw failure
    }
}

internal class HttpBoundAgent(
    override val agentId: AgentId,
    private val owner: CoroutineScope,
    val core: BuiltInSessionCore,
) : HttpAgentRuntimeBinding {
    private val runtime = core.runtime
    override val subscriptions = core.subscriptions
    override val storage = core.storage
    override val state = core.state
    override val pendingSteer = subscriptions.controls.projectState { snapshot ->
        snapshot.commands.filterIsInstance<TurnControl.Steer>().flatMap(TurnControl.Steer::events)
    }
    override val timelineControls = createAgentTimelineControls(owner, subscriptions, storage) { command ->
        core.admit {
            when (command) {
                is TurnControl.Revert -> runtime.revertTo(agentId, TurnControlRequests.RevertTo(
                    command.commandId, command.targetEpoch, command.untilExclusive,
                ))
                is TurnControl.ClearPending ->
                    runtime.clearPending(agentId, TurnControlRequests.AtEpoch(command.commandId, command.targetEpoch))
                is TurnControl.Compact ->
                    runtime.compact(agentId, TurnControlRequests.AtEpoch(command.commandId, command.targetEpoch))
                else -> error("Not a timeline command.")
            }
        }
    }

    override fun close() { owner.coroutineContext.job.cancel() }

    override suspend fun submit(content: List<ContentItem>, expectedInvocationId: String?) {
        val id = Uuid.random().toString()
        core.observeCommand(id, { before ->
            runtime.submit(agentId, TurnControlRequests.Submit(id, content, before.revertClock, expectedInvocationId))
        }) { before, head, _ ->
            head.headIndex > before.headIndex && storage.getFirstCommitsIn(
                (before.headIndex + 1)..head.headIndex, setOf(AgentCommitType.UserMessage),
                expectedRevertClock = head.revertClock,
            ).any { it.commit == StableUserMessage(content) }
        }
    }

    override suspend fun resume() {
        val id = Uuid.random().toString()
        val priorTurn = (subscriptions.turnState.value as? TurnState.Active)?.turnClock
        core.observeCommand(id, { before ->
            runtime.resume(agentId, TurnControlRequests.AtEpoch(id, before.revertClock))
        }) { before, head, turn ->
            head.headIndex > before.headIndex && (
                (turn as? TurnState.Active)?.turnClock?.let { it != priorTurn } == true ||
                    storage.countCommitsIn(
                        (before.headIndex + 1)..head.headIndex, ResumeEvidenceTypes, head.revertClock,
                    ) > 0
                )
        }
    }

    override suspend fun stop() {
        core.commandEpoch()
        runtime.stop(agentId, AgentControlStopRequest((subscriptions.turnState.value as? TurnState.Active)?.leaseId))
    }

    override suspend fun submitAskUserAnswer(askId: AskId, response: RequestUserInputResponse) {
        val id = Uuid.random().toString()
        core.observeCommand(id, {
            runtime.submitAskUserAnswer(agentId, askId, TurnControlRequests.SubmitAskUserAnswer(id, response))
        }) { before, head, _ ->
            head.headIndex > before.headIndex && (storage.getLastCommitsIn(
                (before.headIndex + 1)..head.headIndex, AgentCommitType.AskUserTypes, 1, head.revertClock,
            ).lastOrNull()?.commit as? AskUserSnapshot)?.entries?.any {
                it.askId == askId && it.answer?.response == response
            } == true
        }
    }

    suspend fun admitAskUserAnswer(askId: AskId, request: TurnControlRequests.SubmitAskUserAnswer): TurnControlAccepted =
        core.admit { runtime.submitAskUserAnswer(agentId, askId, request) }

    suspend fun admitSubmit(request: TurnControlRequests.Submit): TurnControlAccepted = core.admit {
        runtime.submit(agentId, request.copy(targetEpoch = request.targetEpoch ?: subscriptions.head.value.revertClock))
    }
}

private val ResumeEvidenceTypes = AgentCommitType.All.filterTo(mutableSetOf()) { it.track.invalidatesDisplayStream }
