package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCommandSettlement
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControls
import io.github.stream29.kodex.frontend.rpc.cache.ContextAxisCachePort
import io.github.stream29.kodex.frontend.rpc.cache.HistorySummaryCachePort
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceAgentRecord
import io.github.stream29.kodex.frontend.rpc.projection.WorkspaceProjectionState
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.CompactResultStatus
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val CompactResultRouteId: String = "A71"
private val CompactResultInitialPollDelay: Duration = 250.milliseconds
private val CompactResultMaxPollDelay: Duration = 4.seconds
private val CompactResultBusyMinPollDelay: Duration = 2.seconds

internal suspend fun CoroutineScope.bindHttpRuntime(
    agentId: AgentId,
    runtime: AgentBusiness,
    liveErrors: SharedFlow<AgentTurnError>? = null,
    onOwnerInvalid: (Throwable) -> Unit,
    notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    historyCache: HistorySummaryCachePort? = null,
    contextAxisCache: ContextAxisCachePort? = null,
    workspaceProjection: StateFlow<WorkspaceProjectionState>? = null,
    unifiedProjection: StateFlow<WorkspaceAgentRecord?>? = null,
    initialForeground: Boolean = true,
): HttpBoundAgent {
    val job = SupervisorJob(coroutineContext.job)
    val owner = CoroutineScope(coroutineContext + job)
    val core = BuiltInSessionCore(
        page = owner,
        agentId = agentId,
        runtime = runtime,
        liveErrors = liveErrors,
        invalidate = {
            job.cancel()
            onOwnerInvalid(it)
        },
        notifications = notifications,
        historyCache = historyCache,
        contextAxisCache = contextAxisCache,
        workspaceProjection = workspaceProjection,
        unifiedProjection = unifiedProjection,
        initialForeground = initialForeground,
    )
    return try {
        core.awaitInitial()
        HttpBoundAgent(agentId, owner, core)
    } catch (failure: Throwable) {
        withContext(NonCancellable) { job.cancelAndJoin() }
        throw failure
    }
}

internal class HttpBoundAgent(
    val agentId: AgentId,
    private val owner: CoroutineScope,
    val core: BuiltInSessionCore,
) {
    private val runtime = core.runtime
    val subscriptions = core.subscriptions
    val projection = core.projection
    val contextAxis = core.contextAxis
    val contextSourcesAccess = core.contextSourcesAccess
    val contextCurrentSources = core.contextCurrentSources
    val publishedCore = core.publishedCore
    val initialOpen = core.initialOpen
    val state = core.state
    val pendingSteer = subscriptions.controls.projectState { snapshot ->
        snapshot.commands.filterIsInstance<TurnControl.Steer>().flatMap(TurnControl.Steer::events)
    }

    /**
     * Routes both `revert` and `compact` strictly through [BuiltInSessionCore.observeCommand] so
     * command settlement honors the A52 post-admission causal barrier
     * (`!internalActiveOrReserved && !retainedOrClaimed` + 2s idle grace -> Unknown) and retains
     * A52 observation across background tab switches until settled (§4.4, U18).
     */
    val timelineControls: AgentTimelineControls = CoreBackedTimelineControls(
        agentId = agentId,
        owner = owner,
        core = core,
        runtime = runtime,
    )

    suspend fun resume() {
        var priorTurn = core.lastActiveTurnClock.value
        core.observeCommand({ commandId, before ->
            priorTurn = core.lastActiveTurnClock.value
            runtime.resume(agentId, TurnControlRequests.AtRevertClock(commandId, before.revertClock))
        }, extraObservation = core.lastActiveTurnClock) { obs ->
            if (obs.head.revertClock != obs.before.revertClock) return@observeCommand AgentCommandSettlement.Unknown
            val resumed = core.lastActiveTurnClock.value?.let { it != priorTurn } == true ||
                obs.publishedCore?.takeIf { it.head.revertClock == obs.before.revertClock }
                    ?.core?.lastStreamInvalidatingIndex?.let { it > obs.before.headIndex } == true
            if (resumed) AgentCommandSettlement.Settled(Unit) else AgentCommandSettlement.Pending
        }
    }

    fun captureStopTarget(): AgentControlStopRequest? {
        val active = subscriptions.turnState.value as? TurnState.Active
        if (active != null) return AgentControlStopRequest(expectedLeaseId = active.leaseId)
        val snapshot = core.parkedStopSnapshot.value ?: return null
        return AgentControlStopRequest(
            revertClock = snapshot.head.revertClock,
            pendingSnapshotIndex = checkNotNull(snapshot.core.pendingSnapshotIndex),
        )
    }

    suspend fun stop(request: AgentControlStopRequest): StopResult {
        core.commandEpoch()
        return runtime.stop(agentId, request)
    }

    suspend fun submitAskUserAnswer(askId: AskId, request: BusinessRequests.SubmitAnswer): AskUserEntry =
        runtime.submitAskUserAnswer(agentId, askId, request)

    suspend fun admitSubmit(request: TurnControlRequests.Submit): TurnControlAccepted = core.admit {
        runtime.submit(agentId, request.copy(targetRevertClock = request.targetRevertClock ?: subscriptions.head.value.revertClock))
    }
}

private class CoreBackedTimelineControls(
    private val agentId: AgentId,
    private val owner: CoroutineScope,
    private val core: BuiltInSessionCore,
    private val runtime: AgentBusiness,
) : AgentTimelineControls {
    private val busy = MutableStateFlow(false)
    override val inProgress: StateFlow<Boolean> = busy.asStateFlow()

    override suspend fun revert(untilExclusive: Long, expectedRevertClock: RevertClock, resume: Boolean) {
        runSingleFlight(ignoreBusy = false) {
            core.observeCommand(
                write = { commandId, head ->
                    if (head.revertClock != expectedRevertClock) {
                        throw RevertClockMismatchException(expectedRevertClock, head.revertClock)
                    }
                    require(untilExclusive > 1L && untilExclusive - 1L <= head.headIndex) {
                        "Invalid history boundary: $untilExclusive."
                    }
                    runtime.revertTo(
                        agentId,
                        TurnControlRequests.RevertTo(
                            commandId = commandId,
                            targetRevertClock = expectedRevertClock,
                            untilExclusive = untilExclusive,
                            resume = resume,
                        ),
                    )
                },
            ) { obs ->
                if (obs.leftQueue &&
                    obs.head.revertClock.value > obs.before.revertClock.value &&
                    obs.head.revertClock.value - obs.before.revertClock.value == 1L
                ) {
                    AgentCommandSettlement.Settled(Unit)
                } else {
                    AgentCommandSettlement.Pending
                }
            }
        }
    }

    override suspend fun compact(resume: Boolean?): CompactResult? =
        runSingleFlight(ignoreBusy = true) {
            var issuedCommandId: String? = null
            var targetRevertClock: RevertClock? = null
            var queriedAfterLeftQueue = false
            var lastQueriedHead: TimelineHead? = null
            var pollDelay = CompactResultInitialPollDelay
            val clock = TimeSource.Monotonic
            var nextPollAt = clock.markNow() + CompactResultInitialPollDelay

            core.observeCommand(
                write = { commandId, head ->
                    issuedCommandId = commandId
                    targetRevertClock = head.revertClock
                    runtime.compact(
                        agentId,
                        TurnControlRequests.Compact(
                            commandId = commandId,
                            targetRevertClock = head.revertClock,
                            resume = resume,
                        ),
                    )
                },
            ) { obs ->
                val commandId = checkNotNull(issuedCommandId) {
                    "Compact command ID was not captured before observation."
                }
                val targetClock = checkNotNull(targetRevertClock) {
                    "Compact target revert clock was not captured before observation."
                }
                val query = CompactResultQuery(commandId, targetClock)
                var settled: CompactResult? = null
                while (settled == null) {
                    val currentHead = core.subscriptions.head.value
                    val leftQueueNow = obs.leftQueue && !queriedAfterLeftQueue
                    val headChangedNow = currentHead != lastQueriedHead && currentHead != obs.before
                    val wait = when {
                        leftQueueNow -> {
                            queriedAfterLeftQueue = true
                            lastQueriedHead = currentHead
                            pollDelay = CompactResultInitialPollDelay
                            Duration.ZERO
                        }
                        headChangedNow -> {
                            lastQueriedHead = currentHead
                            pollDelay = CompactResultInitialPollDelay
                            Duration.ZERO
                        }
                        else -> -nextPollAt.elapsedNow()
                    }
                    if (wait.isPositive()) {
                        delay(wait)
                    }
                    currentCoroutineContext().ensureActive()
                    val currentDelay = pollDelay
                    nextPollAt = clock.markNow() + currentDelay
                    val result = try {
                        runtime.compactResult(agentId, query)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        if (!failure.isRetryableCompactResultQuery()) throw failure
                        val retryDelay = if (failure.isBusyCompactResultQuery()) {
                            maxOf(currentDelay, CompactResultBusyMinPollDelay)
                        } else {
                            currentDelay
                        }
                        nextPollAt = clock.markNow() + retryDelay
                        pollDelay = (retryDelay * 2).coerceAtMost(CompactResultMaxPollDelay)
                        continue
                    }
                    currentCoroutineContext().ensureActive()
                    settled = result.toSettledCompactResultOrNull(query)
                    if (settled == null) {
                        nextPollAt = clock.markNow() + currentDelay
                        pollDelay = (currentDelay * 2).coerceAtMost(CompactResultMaxPollDelay)
                    }
                }
                AgentCommandSettlement.Settled(settled)
            }
        }

    private suspend fun <T> runSingleFlight(
        ignoreBusy: Boolean,
        operationBlock: suspend () -> T,
    ): T? {
        currentCoroutineContext().ensureActive()
        if (!busy.compareAndSet(expect = false, update = true)) {
            check(ignoreBusy) { "Wait for the current timeline command before reverting history." }
            return null
        }
        val operation = owner.async {
            try {
                Result.success(operationBlock())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
        operation.invokeOnCompletion { busy.value = false }
        return operation.await().getOrThrow()
    }
}

private fun CompactResult.toSettledCompactResultOrNull(query: CompactResultQuery): CompactResult? {
    if (commandId != query.commandId) {
        throw BusinessCallException(
            BusinessCallFailure.Unconfirmed,
            CompactResultRouteId,
            "Returned a different command ID",
        )
    }
    if (query.targetRevertClock != null && targetRevertClock != null && targetRevertClock != query.targetRevertClock) {
        throw BusinessCallException(
            BusinessCallFailure.Unconfirmed,
            CompactResultRouteId,
            "Returned a different target revert clock",
        )
    }
    return when (status) {
        CompactResultStatus.Queued,
        CompactResultStatus.Unknown,
        -> null
        CompactResultStatus.Compacted -> {
            val index = checkpointIndex
            if (index == null || index <= 0L) {
                throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    CompactResultRouteId,
                    "Compacted result is missing a valid checkpointIndex.",
                )
            }
            this
        }
        CompactResultStatus.Unchanged -> {
            if (reason.isNullOrBlank()) {
                throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    CompactResultRouteId,
                    "Unchanged result is missing a reason.",
                )
            }
            this
        }
        CompactResultStatus.Superseded,
        CompactResultStatus.Rejected,
        -> this
    }
}

private fun Throwable.isRetryableCompactResultQuery(): Boolean {
    val call = this as? BusinessCallException ?: return false
    return when (val failure = call.failure) {
        BusinessCallFailure.Transient -> true
        is BusinessCallFailure.Reported -> when (failure.error.code) {
            BusinessErrorCode.BUSY,
            BusinessErrorCode.UNAVAILABLE,
            BusinessErrorCode.DEADLINE_EXCEEDED,
            -> true
            else -> false
        }
        BusinessCallFailure.NotSent,
        BusinessCallFailure.Unconfirmed,
        -> false
    }
}

private fun Throwable.isBusyCompactResultQuery(): Boolean =
    ((this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error?.code == BusinessErrorCode.BUSY
