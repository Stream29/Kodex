package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Boundary
import io.github.stream29.kodex.agentstorage.contract.PageContinuation
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WindowView
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.Metadata
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val stopTestAgent = AgentId(19)
private val stopTestHead = TimelineHead(RevertClock(3L), 25L)
private val stopTestAwait = PendingAwait(
    callId = "await-1",
    arguments = AwaitEventArguments(message = "wait", timeoutSeconds = 30),
    timeoutAt = Instant.fromEpochSeconds(30),
)
private val stopTestAsk = AskUserEntry(
    askId = AskId(1L),
    questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Prompt", "Continue?"))),
    createdAt = Instant.fromEpochSeconds(1),
)
private val stopTestAnsweredAsk = stopTestAsk.copy(
    answer = AskUserAnswer(
        response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(answers = listOf("yes")))),
        answeredAt = Instant.fromEpochSeconds(2),
        resolvedEpoch = stopTestHead.revertClock,
    ),
)
private val stopTestWindow = WindowView(
    emptyList(), null, PageContinuation.Exhausted, PageContinuation.Exhausted, Boundary(null), null,
    emptyList(), emptyList(),
)

private fun stopTestCore(
    state: AgentStateValue = AgentStateValue.AwaitPending(listOf(stopTestAwait)),
    pendingSnapshotIndex: Long? = 24L,
    ask: AskUserSnapshot? = null,
): AgentCoreView = AgentCoreView(
    state = AgentStateSnapshot(state, pending = if (state.durablePosition is AgentStateValue.AwaitPending) listOf(stopTestAwait) else emptyList()),
    settings = KodexAgentSettings(
        AgentCwd("test", "/repo"),
        runner = AgentRunnerSettings.Gemini(AgentProviderConfig.Gemini("test", OpenAiModelId("test"))),
    ),
    settingsCommitIndex = 1L,
    previousSettingsCwd = null,
    ask = ask,
    llmRequestMeta = null,
    latestResponseTpsSample = null,
    lastStreamInvalidatingIndex = null,
    lastCompactionIndex = null,
    activeTurnStart = null,
    updatedAt = null,
    pendingSnapshotIndex = pendingSnapshotIndex,
)

private class StopTestClient(
    var core: AgentCoreView = stopTestCore(),
    initialTurn: TurnState = TurnState.NotActive,
    initialHead: TimelineHead = stopTestHead,
) : BusinessHttpClient {
    val headFlow = MutableStateFlow(initialHead)
    val turnFlow = MutableStateFlow(initialTurn)
    val stopRequests = mutableListOf<AgentControlStopRequest>()
    var onStop: suspend (AgentControlStopRequest) -> StopResult = { StopResult.SettledParked }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>,
        parameters: P,
        body: B,
        mayRetry: () -> Boolean,
    ): R {
        val value: Any = when (route.id) {
            AgentBusinessRoutes.snapshot.id -> when (val query = body as AgentSnapshotQuery) {
                is AgentSnapshotQuery.Open -> {
                    val selected = SubagentSummary(
                        stopTestAgent, null, stopTestAgent, "worker",
                        core.settings.cwd, core.settings.runner.providerConfig,
                        core.state.value, null, true,
                        hasPendingAsk = core.ask?.entries?.any(AskUserEntry::isPending) == true,
                    )
                    AgentSnapshotResult.Open(
                        headFlow.value, core, stopTestWindow,
                        Metadata(selected, null, SessionLifecycle.Active),
                    )
                }
                is AgentSnapshotQuery.Core -> AgentSnapshotResult.Core(query.atHead, core)
            }
            AgentBusinessRoutes.history.id -> {
                val query = body as AgentHistoryQuery.Window
                AgentHistoryResult.Window(query.atHead ?: headFlow.value, stopTestWindow, null)
            }
            StatelessAgentRoutes.stop.id -> {
                val request = body as AgentControlStopRequest
                stopRequests += request
                onStop(request)
            }
            else -> error("Unexpected unary route: ${route.id}")
        }
        return value as R
    }

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> {
        val frames: Flow<*> = when (route.id) {
            StatelessAgentRoutes.headChanges.id -> headFlow
            StatelessAgentRoutes.turnState.id -> turnFlow
            StatelessAgentRoutes.controlsSnapshot.id -> flow {
                emit(ControlsSnapshot(0L, emptyList()))
                awaitCancellation()
            }
            else -> error("Unexpected stream route: ${route.id}")
        }
        return frames as Flow<R>
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = error("Unexpected OAuth")
}

@OptIn(ExperimentalCoroutinesApi::class)
class RpcStopTargetTest {
    @Test
    fun captureStopTargetDistinguishesLiveParkedAskExcludedAndIdleStates() = runTest {
        val client = StopTestClient(
            core = stopTestCore(pendingSnapshotIndex = 24L, ask = null),
            initialTurn = TurnState.NotActive,
        )
        val bound = backgroundScope.bindHttpRuntime(stopTestAgent, client, onOwnerInvalid = {})
        try {
            runCurrent()
            assertEquals(
                AgentControlStopRequest(epoch = stopTestHead.revertClock, pendingSnapshotIndex = 24L),
                bound.captureStopTarget(),
            )

            // Active turn takes precedence over parked state.
            val lease = TurnLeaseId("lease-live-1")
            client.turnFlow.value = TurnState.Active(lease, TurnClock(2), TurnPhase.Running)
            runCurrent()
            assertEquals(AgentControlStopRequest(expectedLeaseId = lease), bound.captureStopTarget())

            // Back to parked, but with a pending AskUser -> excluded.
            client.turnFlow.value = TurnState.NotActive
            client.core = stopTestCore(pendingSnapshotIndex = 24L, ask = AskUserSnapshot(listOf(stopTestAsk)))
            client.headFlow.value = stopTestHead.copy(headIndex = 26L)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(client.headFlow.value, bound.publishedCore.value?.head)
            assertNull(bound.captureStopTarget())
            assertEquals(StopResult.NoActiveWork, bound.stop())
            assertTrue(client.stopRequests.isEmpty())

            // Once AskUser is answered -> parked AwaitPending becomes stoppable again.
            client.core = stopTestCore(pendingSnapshotIndex = 24L, ask = AskUserSnapshot(listOf(stopTestAnsweredAsk)))
            client.headFlow.value = stopTestHead.copy(headIndex = 27L)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(client.headFlow.value, bound.publishedCore.value?.head)
            assertEquals(
                AgentControlStopRequest(epoch = stopTestHead.revertClock, pendingSnapshotIndex = 24L),
                bound.captureStopTarget(),
            )

            // Missing pendingSnapshotIndex -> excluded even when state is AwaitPending.
            client.core = stopTestCore(pendingSnapshotIndex = null, ask = null)
            client.headFlow.value = stopTestHead.copy(headIndex = 28L)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(client.headFlow.value, bound.publishedCore.value?.head)
            assertNull(bound.captureStopTarget())

            // Completed state -> excluded even if pendingSnapshotIndex were somehow set.
            client.core = stopTestCore(state = AgentStateValue.Completed.Success, pendingSnapshotIndex = 24L)
            client.headFlow.value = stopTestHead.copy(headIndex = 29L)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(client.headFlow.value, bound.publishedCore.value?.head)
            assertNull(bound.captureStopTarget())
        } finally {
            bound.close()
        }
    }

    @Test
    fun cancelFreezesObservedTargetAtClickTimeAndNeverDowngradesOrRetries() = runTest {
        val lease1 = TurnLeaseId("lease-1")
        val lease2 = TurnLeaseId("lease-2")
        val client = StopTestClient(
            core = stopTestCore(pendingSnapshotIndex = 24L),
            initialTurn = TurnState.Active(lease1, TurnClock(1), TurnPhase.Running),
        )
        val errors = mutableListOf<Throwable>()
        val binding = RpcSessionBinding.createFromHttp(
            global = httpGlobalBusiness(client),
            runtime = httpAgentBusiness(client),
            client = client,
            scope = backgroundScope,
            agentId = stopTestAgent,
            invalidate = {},
        )
        val viewModel = createRpcAgentViewModel(binding, backgroundScope, reportUnhandledError = { errors += it })
        try {
            runCurrent()

            // Click Stop while Active(lease1), then turn parks before async dispatch runs.
            client.onStop = { StopResult.LeaseChanged }
            viewModel.cancel()
            client.turnFlow.value = TurnState.NotActive
            runCurrent()
            assertEquals(listOf(AgentControlStopRequest(expectedLeaseId = lease1)), client.stopRequests)
            assertEquals(1, errors.size)

            // Click Stop while parked AwaitPending, then a new active turn starts before dispatch runs.
            errors.clear()
            client.stopRequests.clear()
            client.onStop = { StopResult.TargetChanged }
            viewModel.cancel()
            client.turnFlow.value = TurnState.Active(lease2, TurnClock(2), TurnPhase.Running)
            runCurrent()
            assertEquals(
                listOf(AgentControlStopRequest(epoch = stopTestHead.revertClock, pendingSnapshotIndex = 24L)),
                client.stopRequests,
            )
            assertEquals(1, errors.size)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun cancelHandlesAllSevenStopResultsWithoutFalseSuccessOrAutoRetry() = runTest {
        val client = StopTestClient(
            core = stopTestCore(pendingSnapshotIndex = 24L),
            initialTurn = TurnState.NotActive,
        )
        val errors = mutableListOf<Throwable>()
        val binding = RpcSessionBinding.createFromHttp(
            global = httpGlobalBusiness(client),
            runtime = httpAgentBusiness(client),
            client = client,
            scope = backgroundScope,
            agentId = stopTestAgent,
            invalidate = {},
        )
        val viewModel = createRpcAgentViewModel(binding, backgroundScope, reportUnhandledError = { errors += it })
        try {
            runCurrent()
            val expectedRequest = AgentControlStopRequest(
                epoch = stopTestHead.revertClock,
                pendingSnapshotIndex = 24L,
            )
            for (okResult in listOf(StopResult.Requested, StopResult.AlreadyRequested, StopResult.SettledParked)) {
                errors.clear()
                client.stopRequests.clear()
                client.onStop = { okResult }
                viewModel.cancel()
                runCurrent()
                assertEquals(listOf(expectedRequest), client.stopRequests, okResult.name)
                assertTrue(errors.isEmpty(), "Expected no error for $okResult, got $errors")
            }
            for (rejected in listOf(
                StopResult.LeaseChanged,
                StopResult.TargetChanged,
                StopResult.NoActiveLease,
                StopResult.NoActiveWork,
            )) {
                errors.clear()
                client.stopRequests.clear()
                client.onStop = { rejected }
                viewModel.cancel()
                runCurrent()
                assertEquals(listOf(expectedRequest), client.stopRequests, rejected.name)
                assertEquals(1, errors.size, "Expected single rejection report for $rejected")
            }
        } finally {
            viewModel.close()
        }
    }
}
