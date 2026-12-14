package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlOutcomeUnknown
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class HttpAgentRuntimeBindingTest {
    @Test fun headUpdatesClearCancelledPendingAsksWithoutReconnect() = runTest {
        val http = SessionKernelFixture()
        http.registered.complete(Unit)
        http.queueReady.complete(Unit)
        val core = BuiltInSessionCore(backgroundScope, AgentId(7), http, http.tap, invalidate = { throw it })
        core.awaitInitial()
        for ((index, reason) in AskUserCancellationReason.entries.withIndex()) {
            val request = AskUserEntry(
                askId = AskId(index + 1),
                questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("scope", "Scope", "Which scope?"))),
                createdAt = Instant.fromEpochMilliseconds(1000),
            )
            http.publishAsk(request)
            advanceTimeBy(120.milliseconds)
            runCurrent()
            assertEquals(request, core.pendingAskUser.value, reason.name)

            val cancellation = request.copy(cancelled = AskUserCancellation(reason, Instant.fromEpochMilliseconds(2000)))
            http.publishAsk(cancellation)
            advanceTimeBy(120.milliseconds)
            runCurrent()
            assertEquals(listOf(cancellation), core.askUserUpdates.value?.entries)
            assertNull(core.pendingAskUser.value, reason.name)
        }
    }

    @Test fun waitsForQueueAndRegisteredErrorTapAndCorrelatesEarlyRejection() = runTest {
        val http = SessionKernelFixture()
        val opening = async { backgroundScope.bindHttpAgentRuntime(AgentId(7), http, http.tap) { throw it } }
        runCurrent()
        assertFalse(opening.isCompleted)
        http.registered.complete(Unit)
        runCurrent()
        assertFalse(opening.isCompleted)
        http.queueReady.complete(Unit)
        val binding = opening.await()
        http.onSubmit = { request ->
            http.errors.send(TurnError("other", "steer", "OTHER", "Another command"))
            http.errors.send(TurnError(request.commandId, "steer", "REJECTED", "Not applied"))
        }
        val failure = assertFailsWith<AgentTimelineControlRejected> {
            binding.submit(listOf(ContentItem.InputText("hello")))
        }
        val request = http.requests.single()
        assertEquals(request.commandId, failure.error.commandId)
        assertEquals(RevertClock(7), request.targetEpoch)
        binding.close()
    }

    @Test fun queueDrainWithoutMatchingCommitIsUnknownAndNeverResends() = runTest {
        val http = SessionKernelFixture()
        http.registered.complete(Unit)
        http.queueReady.complete(Unit)
        val binding = backgroundScope.bindHttpAgentRuntime(AgentId(7), http, http.tap) { throw it }
        http.onSubmit = { http.queue.value = ControlsSnapshot(2, emptyList()) }
        val failure = assertFailsWith<AgentTimelineControlOutcomeUnknown> {
            binding.submit(listOf(ContentItem.InputText("hello")))
        }
        assertEquals(http.requests.single().commandId, failure.commandId)
        binding.close()
    }

    @Test fun resumeObservesStartEvenIfTheTurnStopsBeforeAdmissionReturnsWithoutACommit() = runTest {
        val http = SessionKernelFixture()
        http.registered.complete(Unit)
        http.queueReady.complete(Unit)
        val binding = backgroundScope.bindHttpAgentRuntime(AgentId(7), http, http.tap) { throw it }
        http.onResume = {
            http.turn.value = TurnState.Active(TurnLeaseId("resume"), TurnClock(1))
            yield()
            http.turn.value = TurnState.NotActive
            http.queue.value = ControlsSnapshot(2, emptyList())
            yield()
        }
        binding.resume()
        assertEquals(TimelineHead(RevertClock(7), 0), binding.subscriptions.head.value)
        assertEquals(TurnState.NotActive, binding.subscriptions.turnState.value)
        binding.close()
    }
}

private class SessionKernelFixture : BusinessHttpClient {
    val registered = CompletableDeferred<Unit>()
    val queueReady = CompletableDeferred<Unit>()
    val queue = MutableStateFlow(ControlsSnapshot(0, emptyList()))
    val errors = Channel<TurnError>()
    val requests = mutableListOf<TurnControlRequests.Submit>()
    var onSubmit: suspend (TurnControlRequests.Submit) -> Unit = {}
    var onResume: suspend () -> Unit = {}
    val tap = TurnErrorSubscription { _, ready -> flow {
        registered.await()
        ready()
        emitAll(errors.receiveAsFlow())
    } }
    private val head = MutableStateFlow(TimelineHead(RevertClock(7), 0))
    private val asks = mutableListOf<IndexedAgentCommit>()
    val turn = MutableStateFlow<TurnState>(TurnState.NotActive)
    private val settings = KodexAgentSettings(
        cwd = AgentCwd("env", "/repo"),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("provider", OpenAiModelId("model"))),
    )

    fun publishAsk(entry: AskUserEntry) {
        val next = head.value.headIndex + 1
        asks += IndexedAgentCommit(next, AskUserSnapshot(listOf(entry)))
        head.value = head.value.copy(headIndex = next)
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R = when (route.id) {
        StatelessAgentRoutes.stateAt.id -> AgentStateSnapshot.Empty
        AgentBusinessRoutes.getLastCommitsIn.id -> {
            val page = body as BusinessRequests.HistoryPage
            when {
                AgentCommitType.SettingsSnapshot in page.types -> listOf(IndexedAgentCommit(0, settings))
                page.types == AgentCommitType.AskUserTypes -> asks
                    .filter { it.index in page.fromInclusive..page.toInclusive }
                    .takeLast(page.limit)
                else -> emptyList()
            }
        }
        StatelessAgentRoutes.submit.id -> {
            val request = body as TurnControlRequests.Submit
            requests += request
            onSubmit(request)
            TurnControlAccepted(request.commandId)
        }
        StatelessAgentRoutes.resume.id -> {
            val request = body as TurnControlRequests.AtEpoch
            onResume()
            TurnControlAccepted(request.commandId)
        }
        else -> error("Unexpected unary route ${route.id}")
    } as R

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
        when (route) {
            StatelessAgentRoutes.headChanges -> head
            StatelessAgentRoutes.turnState -> turn
            StatelessAgentRoutes.controlsSnapshot -> flow { queueReady.await(); emitAll(queue) }
            AgentBusinessRoutes.getAcpConfigOptionsFlow -> MutableStateFlow(emptyList<Nothing>())
            else -> error("Unexpected stream ${route.id}")
        } as Flow<R>

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = error("Not used")
    override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
        error("Not used")
}
