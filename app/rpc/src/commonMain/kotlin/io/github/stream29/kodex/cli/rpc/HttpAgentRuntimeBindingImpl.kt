package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.createAgentTimelineControls
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

public actual suspend fun CoroutineScope.bindHttpAgentRuntime(
    agentId: AgentId,
    client: BusinessHttpClient,
    liveErrors: SharedFlow<AgentTurnError>?,
    onOwnerInvalid: (Throwable) -> Unit,
): HttpAgentRuntimeBinding = bindHttpRuntime(agentId, client, liveErrors, onOwnerInvalid)

internal suspend fun CoroutineScope.bindHttpRuntime(
    agentId: AgentId,
    client: BusinessHttpClient,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    onOwnerInvalid: (Throwable) -> Unit,
    notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    runtime: AgentBusiness = httpAgentBusiness(client),
): HttpBoundAgent {
    val job = SupervisorJob(coroutineContext.job)
    val owner = CoroutineScope(coroutineContext + job)
    val core = BuiltInSessionCore(owner, agentId, client, liveErrors, {
        job.cancel()
        onOwnerInvalid(it)
    }, notifications = notifications, runtime = runtime)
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
    override val projection = core.projection
    override val publishedCore = core.publishedCore
    override val initialOpen = core.initialOpen
    override val state = core.state
    override val pendingSteer = subscriptions.controls.projectState { snapshot ->
        snapshot.commands.filterIsInstance<TurnControl.Steer>().flatMap(TurnControl.Steer::events)
    }
    override val timelineControls = createAgentTimelineControls(owner, subscriptions, publishedCore) { command ->
        core.admit {
            when (command) {
                is TurnControl.Revert -> runtime.revertTo(agentId, TurnControlRequests.RevertTo(
                    command.commandId, command.targetEpoch, command.untilExclusive, command.resume,
                ))
                is TurnControl.Compact ->
                    runtime.compact(agentId, TurnControlRequests.Compact(
                        command.commandId, command.targetEpoch, command.resume,
                    ))
                else -> error("Not a timeline command.")
            }
        }
    }

    override fun close() { owner.coroutineContext.job.cancel() }

    override suspend fun submit(content: List<ContentItem>) {
        admitSubmit(TurnControlRequests.Submit(Uuid.random().toString(), content))
    }

    override suspend fun resume() {
        val id = Uuid.random().toString()
        var priorTurn = core.lastActiveTurnClock.value
        core.observeCommand(id, { before ->
            priorTurn = core.lastActiveTurnClock.value
            runtime.resume(agentId, TurnControlRequests.AtEpoch(id, before.revertClock))
        }, extraObservation = core.lastActiveTurnClock) { before, _, _ ->
            core.lastActiveTurnClock.value?.let { it != priorTurn } == true ||
                publishedCore.value?.takeIf { it.head.revertClock == before.revertClock }
                    ?.core?.lastStreamInvalidatingIndex?.let { it > before.headIndex } == true
        }
    }

    override fun captureStopTarget(): AgentControlStopRequest? {
        val active = subscriptions.turnState.value as? TurnState.Active
        if (active != null) return AgentControlStopRequest(expectedLeaseId = active.leaseId)
        val snapshot = publishedCore.value ?: return null
        if (snapshot.head.revertClock != subscriptions.head.value.revertClock) return null
        val coreView = snapshot.core
        if (coreView.state.value.durablePosition !is AgentStateValue.AwaitPending) return null
        val pendingIndex = coreView.pendingSnapshotIndex?.takeIf { it > 0L } ?: return null
        if (coreView.ask?.entries?.any(AskUserEntry::isPending) == true) return null
        return AgentControlStopRequest(
            epoch = snapshot.head.revertClock,
            pendingSnapshotIndex = pendingIndex,
        )
    }

    override suspend fun stop(): StopResult {
        core.commandEpoch()
        val request = captureStopTarget() ?: return StopResult.NoActiveWork
        return runtime.stop(agentId, request)
    }

    override suspend fun stop(request: AgentControlStopRequest): StopResult {
        core.commandEpoch()
        return runtime.stop(agentId, request)
    }

    suspend fun submitAskUserAnswer(askId: AskId, request: BusinessRequests.SubmitAnswer): AskUserEntry =
        runtime.submitAskUserAnswer(agentId, askId, request)

    suspend fun admitSubmit(request: TurnControlRequests.Submit): TurnControlAccepted = core.admit {
        runtime.submit(agentId, request.copy(targetEpoch = request.targetEpoch ?: subscriptions.head.value.revertClock))
            .also { check(it.commandId == request.commandId) { "Admission returned a different command ID." } }
    }
}
