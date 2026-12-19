package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Target as HistoryTarget
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.*
import io.github.stream29.kodex.rpc.contract.http.*
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.rpc.models.Metadata
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.coroutines.CoroutineContext
import kotlin.test.*
import kotlin.time.Instant

private val agent = AgentId(7)
private val initial = TimelineHead(RevertClock(1), 100)
private val next = initial.copy(headIndex = 101)
private val reverted = TimelineHead(RevertClock(2), 4)
private val question = AskUserEntry(
    AskId(3), RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Name", "Which?"))),
    createdAt = Instant.fromEpochSeconds(1),
)
private val window = WindowView(
    emptyList(), null, PageContinuation.Exhausted, PageContinuation.Exhausted, Boundary(0), null,
    emptyList(), emptyList(),
)

private fun projection(option: String? = null, pending: Boolean = false): AgentCoreView {
    val runner = if (option == null) {
        AgentRunnerSettings.Gemini(AgentProviderConfig.Gemini("test", OpenAiModelId("test")))
    } else {
        AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test"))
    }
    return AgentCoreView(
        state = AgentStateSnapshot(AgentStateValue.Empty),
        settings = KodexAgentSettings(AgentCwd("test", "/"), runner = runner),
        settingsCommitIndex = 0, previousSettingsCwd = null,
        ask = if (pending) AskUserSnapshot(listOf(question)) else null,
        pending = emptyList(), llmRequestMeta = null, latestResponseTpsSample = null,
        lastStreamInvalidatingIndex = null, lastCompactionIndex = null, activeTurnStart = null, updatedAt = null,
        acpConfigOptions = option?.let { listOf(AcpConfigOption("mode", "Mode", currentValue = it)) }.orEmpty(),
    )
}

/** Drive real HTTP domain adapters, including A58 parameters and the live tab summary. */
private class ProjectionClient(val seed: AgentCoreView = projection()) : BusinessHttpClient {
    var opens = 0
    var subscriptions = 0
    var onOpen: suspend () -> Unit = {}
    var readCore: suspend (TimelineHead) -> AgentCoreView = { seed }
    var firstFrame: suspend () -> TimelineHead = { initial }
    val heads = MutableSharedFlow<TimelineHead>()
    val targets = mutableListOf<TimelineHead>()
    val submissions = mutableListOf<Pair<BusinessParameters.Ask, BusinessRequests.SubmitAnswer>>()
    var rejectAnswer = false
    var pauseControls = false
    var windowHead = initial

    private suspend fun snapshot(query: AgentSnapshotQuery): AgentSnapshotResult = when (query) {
        is AgentSnapshotQuery.Open -> {
            opens++
            onOpen()
            val selected = SubagentSummary(
                agent, null, agent, "test", seed.settings.cwd, seed.settings.runner.providerConfig,
                seed.state.value, null, false, hasPendingAsk = seed.ask != null,
            )
            AgentSnapshotResult.Open(initial, seed, window, Metadata(selected, null, SessionLifecycle.Active))
        }
        is AgentSnapshotQuery.Core -> {
            targets += query.atHead
            AgentSnapshotResult.Core(query.atHead, readCore(query.atHead))
        }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        val result: Any = when (route.id) {
            AgentBusinessRoutes.snapshot.id -> snapshot(body as AgentSnapshotQuery)
            AgentBusinessRoutes.history.id -> {
                val query = body as AgentHistoryQuery.Window
                AgentHistoryResult.Window(query.atHead ?: windowHead, window, null)
            }
            GlobalBusinessRoutes.readTabs.id -> TabsSnapshot(listOf(TabLookup.Found(
                agent, agent, null, "test", seed.settings.cwd, SessionLifecycle.Active, seed.state.value,
                hasPendingAsk = seed.ask != null,
            )))
            StatelessAgentRoutes.submitAskUserAnswer.id -> {
                val answer = body as BusinessRequests.SubmitAnswer
                submissions += (parameters as BusinessParameters.Ask) to answer
                if (rejectAnswer) throw BusinessTransportUnavailable()
                question.copy(answer = AskUserAnswer(answer.response, Instant.fromEpochSeconds(2), answer.expectedEpoch))
            }
            else -> error("Unexpected call: ${route.id}")
        }
        return result as R
    }

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> {
        val frames: Flow<*> = when (route.id) {
            StatelessAgentRoutes.headChanges.id -> flow {
                subscriptions++
                emit(firstFrame())
                emitAll(heads)
            }
            StatelessAgentRoutes.controlsSnapshot.id -> flow {
                if (!pauseControls) emit(ControlsSnapshot(0L, emptyList()))
                awaitCancellation()
            }
            StatelessAgentRoutes.turnState.id -> MutableStateFlow(TurnState.NotActive)
            else -> error("Unexpected stream: ${route.id}")
        }
        return frames as Flow<R>
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = error("Unexpected OAuth")

    fun bind(scope: CoroutineScope, initialWindow: InitialWindow = InitialWindow.Latest(10)) =
        BuiltInSessionCore(scope, agent, this, invalidate = {}, jitter = { 1.0 }, initialWindow = initialWindow)
}

private class OvertakingDispatcher : CoroutineDispatcher() {
    private val tasks = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.addLast(block) }
    fun runOldest() = tasks.removeFirst().run()
    fun drainNewestFirst() {
        while (tasks.isNotEmpty()) tasks.removeLast().run()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BuiltInSessionCoreTest {
    @Test fun headCollectorOvertakesWorkerDuringOpen() {
        val dispatcher = OvertakingDispatcher()
        val scope = CoroutineScope(dispatcher)
        val gate = CompletableDeferred<Unit>()
        val client = ProjectionClient().apply {
            onOpen = { gate.await() }
            firstFrame = { next }
        }
        try {
            val core = client.bind(scope)
            while (client.opens == 0) dispatcher.runOldest()
            dispatcher.drainNewestFirst()
            assertEquals(next, core.subscriptions.head.value)
            assertNull(core.publishedCore.value)
            gate.complete(Unit)
            dispatcher.drainNewestFirst()
            assertEquals(listOf(next), client.targets)
            assertEquals(next, core.publishedCore.value?.head)
        } finally {
            scope.cancel()
            dispatcher.drainNewestFirst()
        }
    }

    @Test fun coldReadSurvivesStreamRetryAndPublishesWithoutAnotherFrame() = runTest {
        val gate = CompletableDeferred<Unit>()
        val client = ProjectionClient().apply {
            onOpen = { gate.await() }
            firstFrame = { if (subscriptions == 1) throw BusinessTransportUnavailable() else next }
        }
        val core = client.bind(backgroundScope)
        advanceTimeBy(600)
        assertEquals(2, client.subscriptions)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, client.opens)
        assertEquals(next, core.publishedCore.value?.head)
        assertEquals(AgentCoreSyncState.Ready, core.sync.value)
    }

    @Test fun latestRetriesMismatchButPinnedOpenPropagatesTheOriginalFailure() = runTest {
        val client = ProjectionClient().apply {
            onOpen = { if (opens == 1) throw RevertClockMismatchException(initial.revertClock, reverted.revertClock) }
        }
        client.bind(backgroundScope).awaitInitial()
        assertEquals(2, client.opens)
        val pinned = ProjectionClient().apply {
            onOpen = { throw RevertClockMismatchException(initial.revertClock, reverted.revertClock) }
        }
        val core = pinned.bind(backgroundScope, InitialWindow.Around(
            initial.revertClock, HistoryTarget.ByRow(1, null, true), 1, 1,
        ))
        val failure = assertFailsWith<RevertClockMismatchException> { core.awaitInitial() }
        assertEquals(reverted.revertClock, failure.actual)
        assertEquals(1, pinned.opens)
        assertNull(core.publishedCore.value)
    }

    @Test fun hotBurstCoalescesBehindOneReadAndWindowAdvancementSchedulesAnother() = runTest {
        val client = ProjectionClient()
        val gate = CompletableDeferred<Unit>()
        client.readCore = { gate.await(); client.seed }
        val core = client.bind(backgroundScope)
        runCurrent()
        client.heads.emit(next)
        runCurrent()
        for (index in 102L..200L) client.heads.emit(initial.copy(headIndex = index))
        runCurrent()
        assertEquals(listOf(next), client.targets)
        gate.complete(Unit)
        runCurrent()
        assertEquals(next, core.publishedCore.value?.head)
        advanceTimeBy(300)
        val last = initial.copy(headIndex = 200)
        assertEquals(listOf(next, last), client.targets)
        assertEquals(last, core.publishedCore.value?.head)
        client.windowHead = last.copy(headIndex = 201)
        core.projection.read(AgentHistoryQuery.Window(InitialWindow.Latest(10)))
        advanceTimeBy(300)
        assertEquals(listOf(next, last, client.windowHead), client.targets)
        assertEquals(client.windowHead, core.publishedCore.value?.head)
    }

    @Test fun sameHeadDuringAcpReadOrSwitchToAcpRequiresAnotherCoreForLiveOptions() = runTest {
        for (seed in listOf(projection("initial"), projection())) {
            val gate = CompletableDeferred<Unit>()
            val client = ProjectionClient(seed).apply {
                readCore = { target ->
                    when {
                        target == initial -> seed
                        !gate.isCompleted -> {
                            gate.await()
                            projection("optA")
                        }
                        else -> projection("optB")
                    }
                }
            }
            val core = client.bind(backgroundScope)
            runCurrent()
            client.heads.emit(next)
            advanceTimeBy(200)
            assertEquals(1, client.targets.count { it == next })
            client.heads.emit(next)
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals("optA", core.acpConfigOptions.value.single().currentValue)
            advanceTimeBy(500)
            assertEquals(2, client.targets.count { it == next })
            assertEquals("optB", core.acpConfigOptions.value.single().currentValue)
        }
    }

    @Test fun headMismatchWaitsForStrictNewGenerationOrRebuildsTheSubscription() = runTest {
        for (rebuild in listOf(false, true)) {
            val client = ProjectionClient().apply {
                firstFrame = { if (subscriptions == 1) initial else reverted }
                readCore = {
                    if (it.revertClock == initial.revertClock) {
                        throw RevertClockMismatchException(it.revertClock, reverted.revertClock)
                    }
                    seed
                }
            }
            val core = client.bind(backgroundScope)
            runCurrent()
            client.heads.emit(next)
            runCurrent()
            client.heads.emit(next.copy(headIndex = 102))
            advanceTimeBy(200)
            assertEquals(listOf(next), client.targets)
            if (!rebuild) client.heads.emit(reverted)
            advanceTimeBy(1500)
            assertEquals(if (rebuild) 2 else 1, client.subscriptions)
            assertEquals(listOf(next, reverted), client.targets)
            assertEquals(reverted, core.publishedCore.value?.head)
            assertEquals(AgentCoreSyncState.Ready, core.sync.value)
        }
    }

    @Test fun cancelledReadCannotPublishAfterRebindingTheSameAgent() = runTest {
        val gate = CompletableDeferred<Unit>()
        val client = ProjectionClient().apply {
            readCore = { withContext(NonCancellable) { gate.await() }; projection(pending = true) }
        }
        val old = backgroundScope.bindHttpRuntime(agent, client, onOwnerInvalid = {})
        runCurrent()
        client.heads.emit(next)
        runCurrent()
        assertEquals(listOf(next), client.targets)
        old.close()
        val replacement = backgroundScope.bindHttpRuntime(agent, client, onOwnerInvalid = {})
        gate.complete(Unit)
        runCurrent()
        assertEquals(initial, old.publishedCore.value?.head)
        assertNull(old.core.pendingAskUser.value)
        assertNull(replacement.core.pendingAskUser.value)
        replacement.close()
    }

    @Test fun degradedTabSubmitsDirectlyAndNewGenerationClearsAskBeforeCoreReturns() = runTest {
        val client = ProjectionClient(projection(pending = true)).apply {
            pauseControls = true
            readCore = { awaitCancellation() }
        }
        val views = openHttpSessionViews(
            backgroundScope, httpGlobalBusiness(client), httpAgentBusiness(client), client,
            models = MutableStateFlow(emptyList()), reportUnhandledError = { throw it },
            environments = MutableStateFlow(emptyList()), catalogChanges = MutableSharedFlow(),
        )
        try {
            val tab = views.acquire(agent)
            runCurrent()
            val binding = assertNotNull(tab.binding.value)
            val input = assertNotNull(tab.agent.value).requestUserInput
            fun pending() = assertIs<RequestUserInputState.Pending>(input.state.value)
            assertEquals(AgentCoreSyncState.Reconnecting, binding.coreSync.value)
            assertEquals(true, tab.summary?.hasPendingAsk)
            assertEquals(question, binding.pendingAskUser.value)
            assertTrue(input.updateFreeForm(question.askId, "q", "draft"))
            val draft = pending()
            client.rejectAnswer = true
            input.submit(question.askId, draft.revision)
            assertIs<RequestUserInputSubmissionState.Failed>(pending().submission)
            assertEquals(draft.answers, pending().answers)
            client.rejectAnswer = false
            input.submit(question.askId, pending().revision)
            assertEquals(RequestUserInputSubmissionState.Accepted, pending().submission)
            assertEquals(2, client.submissions.size)
            client.submissions.forEach { (path, body) ->
                assertEquals(BusinessParameters.Ask(agent, question.askId), path)
                assertEquals(initial.revertClock, body.expectedEpoch)
            }
            client.heads.emit(reverted)
            runCurrent()
            assertEquals(initial, binding.publishedCore.value?.head)
            assertEquals(AskUserTrackSnapshot(reverted.revertClock, null), binding.askUserTrackUpdates.value)
            assertNull(binding.askUserUpdates.value)
            assertNull(binding.pendingAskUser.value)
            assertEquals(false, tab.summary?.hasPendingAsk)
            assertEquals(RequestUserInputState.Idle, input.state.value)
        } finally {
            views.shutdown()
        }
    }
}
