@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.agentsession.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Workspace
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val sessionAwaitEventTest by testSuite {
    test("a terminal that has already exited completes in one write without parking") {
        runTest {
            val terminal = FixtureTerminal().apply {
                status = TerminalExecutionStatus.Exited
                start = { SpawnTerminalStart(id, output()) }
            }
            sessionFixture(spawnCall(), terminal) {
                begin()
                assertEquals(TerminalExecutionStatus.Exited, commandOutput().status)
                assertEquals(0, commandOutput().exitCode)
                assertTrue(terminal.snapshots.isEmpty())
                assertTrue(commits(AgentCommitType.EventTerminalExited).isEmpty())
                assertFinished()
            }
        }
    }

    test("a short command exiting just after spawn is settled by its Steer without a duplicate event") {
        runTest {
            val terminal = FixtureTerminal()
            sessionFixture(spawnCall(), terminal) {
                terminal.start = { args ->
                    terminal.status = TerminalExecutionStatus.Exited
                    enqueue(TurnControl.Steer("early-exit", epoch(), listOf(terminal.exitEvent(args))))
                    SpawnTerminalStart(terminal.id, null)
                }
                begin()
                assertEquals(TerminalExecutionStatus.Exited, commandOutput().status)
                assertEquals(0, commandOutput().exitCode)
                assertEquals(listOf(false), terminal.snapshots)
                assertTrue(commits(AgentCommitType.EventTerminalExited).isEmpty())
                assertEquals(1, commits(AgentCommitType.UserMessage).size)
                assertFinished()
                elapse(5_000)
                assertTrue(controls().isEmpty())
            }
        }
    }

    test("user Steer settles a running terminal, preserves the message, and cancels the deadline") {
        runTest {
            val terminal = FixtureTerminal()
            sessionFixture(spawnCall(), terminal) {
                begin()
                val pending = assertIs<PendingSpawnTerminalAwait>(parked().events.single())
                assertEquals(terminal.id, pending.terminalId)
                assertEquals(clock.now() + 5.seconds, pending.timeoutAt)
                assertTrue(commits(AgentCommitType.ToolSpawnTerminal).isEmpty())
                val followUp = userMessage("User interruption")
                enqueue(TurnControl.Steer("interrupt", epoch(), listOf(followUp)))
                drain()
                val output = commandOutput()
                assertEquals(TerminalExecutionStatus.Running, output.status)
                assertFalse(output.timedOut)
                assertEquals(followUp, commits(AgentCommitType.UserMessage).last())
                assertTrue(requests.last().input.toString().contains("User interruption"))
                assertEquals(listOf(false), terminal.snapshots)
                assertFinished()
                elapse(5_000)
                assertTrue(controls().isEmpty())
            }
        }
    }

    test("spawn_terminal timeout delivers once at the replacement deadline and snapshots Running") {
        runTest {
            val terminal = FixtureTerminal()
            sessionFixture(spawnCall(), terminal) {
                begin()
                parked()
                elapse(4_999)
                assertTrue(controls().isEmpty())
                elapse(1)
                val delivered = assertIs<TurnControl.BuiltinAwaitEvent>(controls().single())
                assertEquals(epoch(), delivered.targetEpoch)
                assertEquals("spawn", delivered.callId)
                assertEquals("wait:${delivered.awaitId.value}", delivered.commandId)
                assertIs<io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome.TimedOut>(delivered.outcome)
                drain()
                val output = commandOutput()
                assertEquals(terminal.id, output.terminalId)
                assertEquals(TerminalExecutionStatus.Running, output.status)
                assertTrue(output.timedOut)
                assertEquals(listOf(true), terminal.snapshots)
                assertFinished()
            }
        }
    }

    test("timeout zero with notify_on_exit false does not park or arm a deadline") {
        runTest {
            val terminal = FixtureTerminal().apply {
                start = { SpawnTerminalStart(id, output()) }
            }
            sessionFixture(spawnCall(timeout = 0, notifyOnExit = false), terminal) {
                begin()
                assertEquals(0L, terminal.starts.single().timeout)
                assertFalse(terminal.starts.single().notifyOnExit)
                assertEquals(TerminalExecutionStatus.Running, commandOutput().status)
                assertFalse(commandOutput().timedOut)
                assertTrue(terminal.snapshots.isEmpty())
                assertTrue(commits(AgentCommitType.EventTerminalExited).isEmpty())
                elapse(5_000)
                assertFinished()
            }
        }
    }

    test("mailbox await_event wakes on a Steer and preserves its input") {
        runTest {
            sessionFixture(awaitCall()) {
                begin()
                val pending = assertIs<PendingAwait>(parked().events.single())
                assertEquals(AwaitEventArguments("Wait for input", 2), pending.arguments)
                assertEquals(clock.now() + 2.seconds, pending.timeoutAt)
                val message = userMessage("Mailbox reply")
                enqueue(TurnControl.Steer("reply", epoch(), listOf(message)))
                drain()
                val result = awaitOutput()
                assertFalse(result.timedOut)
                assertTrue(result.triggered.isEmpty())
                assertEquals(message, commits(AgentCommitType.UserMessage).last())
                elapse(2_000)
                assertFinished()
            }
        }
    }

    test("mailbox await_event times out without a Steer and continues inference") {
        runTest {
            sessionFixture(awaitCall()) {
                begin()
                parked()
                elapse(1_999)
                assertTrue(controls().isEmpty())
                elapse(1)
                val delivered = assertIs<TurnControl.BuiltinAwaitEvent>(controls().single())
                assertEquals("await", delivered.callId)
                assertIs<io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome.TimedOut>(delivered.outcome)
                drain()
                assertTrue(awaitOutput().timedOut)
                assertEquals(clock.now(), awaitOutput().timestamp)
                assertEquals(1, commits(AgentCommitType.UserMessage).size)
                assertFinished()
            }
        }
    }

    test("wrong epoch and wrong call timeouts are silent even with a live pending await") {
        runTest {
            sessionFixture(awaitCall()) {
                begin()
                val pending = parked()
                val before = storage.currentHead()
                enqueue(TurnControl.AwaitTimeout("wrong-epoch", RevertClock(epoch().value + 1), "await"))
                enqueue(TurnControl.AwaitTimeout("wrong-call", epoch(), "unrelated"))
                drain()
                assertEquals(before, storage.currentHead())
                assertEquals(pending, parked())
                assertTrue(controls().isEmpty())
                assertNoErrors()
            }
        }
    }

    test("an already settled timeout is silent and does not infer or write again") {
        runTest {
            sessionFixture(awaitCall()) {
                begin()
                val timeout = TurnControl.AwaitTimeout("delivery-in-flight", epoch(), "await")
                enqueue(TurnControl.Steer("reply", epoch(), listOf(userMessage("settle first"))))
                enqueue(timeout)
                drain()
                assertFalse(awaitOutput().timedOut)
                val settled = storage.currentHead()
                enqueue(timeout.copy(commandId = "late-delivery"))
                drain()
                elapse(2_000)
                assertEquals(settled, storage.currentHead())
                assertFinished()
            }
        }
    }

    test("revert cancels the delayed timeout and a delivered old-epoch timeout is a silent no-op") {
        runTest {
            sessionFixture(awaitCall()) {
                begin()
                parked()
                val oldEpoch = epoch()
                enqueue(TurnControl.Revert("rewind", oldEpoch, untilExclusive = 1))
                drain()
                val rewound = storage.currentHead()
                assertEquals(RevertClock(oldEpoch.value + 1), rewound.revertClock)
                elapse(2_000)
                assertTrue(controls().isEmpty())
                enqueue(TurnControl.AwaitTimeout("old-delivery", oldEpoch, "await"))
                drain()
                assertEquals(rewound, storage.currentHead())
                assertEquals(AgentState.Empty, storage.projectState())
                assertEquals(1, requests.size)
                assertTrue(controls().isEmpty())
                assertNoErrors()
            }
        }
    }

    test("appendMessageCommit during a ToolPending Turn publishes head without moving the fence or entering replay") {
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val terminal = FixtureTerminal().apply {
                start = {
                    entered.complete(Unit)
                    release.await()
                    SpawnTerminalStart(id, output())
                }
            }
            sessionFixture(spawnCall(timeout = 0), terminal) {
                val worker = async { begin() }
                entered.await()
                assertIs<TurnState.Active>(repo.turnStore.getTurnState(id))
                val phase = assertIs<AgentState.ToolPending>(storage.projectState())
                val frontier = storage.currentMainTrackFrontier()
                val head = storage.currentHead()
                val published = async(start = CoroutineStart.UNDISPATCHED) {
                    repo.turnStore.subscribeHead(id).first { it.headIndex > head.headIndex }
                }
                val note = StableMessageCommit("timeline-only checkpoint")
                val record = storage.appendMessageCommit(note.message, clock.now(), epoch())
                assertEquals(note, record.commit)
                assertEquals(head.headIndex + 1, record.index)
                assertEquals(0, record.ordinal)
                assertEquals(storage.currentHead(), published.await())
                assertEquals(frontier, storage.currentMainTrackFrontier())
                assertEquals(phase, storage.projectState())
                release.complete(Unit)
                worker.await()
                assertEquals(AgentState.Completed.Success, storage.projectState())
                assertTrue(storage.currentMainTrackFrontier().mainTrackIndex > record.index)
                commandOutput()
                assertFinished()

                // Moving the workspace invalidates the cursor. The next request must replay history.
                enqueue(TurnControl.ReconfigureExecution("move", epoch(), Workspace(ExecutionWorkspace("/other"))))
                drain()
                assertEquals(2, requests.size)
                enqueue(TurnControl.Steer("next", epoch(), listOf(userMessage("Next turn"))))
                drain()
                val replay = requests.last()
                assertEquals(3, requests.size)
                assertNull(replay.previousResponseId)
                assertTrue(replay.input.toString().contains("Initial mailbox input"))
                assertFalse(requests.any { it.input.toString().contains(note.message) })
                assertEquals(listOf(note), commits(AgentCommitType.MessageCommit))
                assertFinished(requestCount = 3)
            }
        }
    }

    test("leading Steer and ReconfigureExecution both preempt Responses; reconfiguration stays idle later") {
        runTest {
            for (reconfigure in listOf(false, true)) {
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                val hook = NormalizingHooks()
                sessionFixture(hooks = hook, initialResponse = flow {
                    try {
                        started.complete(Unit)
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }) {
                    val worker = async { begin() }
                    started.await()
                    if (reconfigure) enqueue(TurnControl.ReconfigureExecution("move", epoch(), Workspace(ExecutionWorkspace("/new"))))
                    else enqueue(TurnControl.Steer("preempt", epoch(), listOf(userMessage("Updated input"))))
                    worker.await()
                    assertTrue(cancelled.isCompleted)
                    assertFinished()
                    if (reconfigure) {
                        assertEquals("/new/normalized", workspace().path)
                        assertEquals(listOf("/new/normalized"), hook.reclaimed)
                    } else {
                        assertEquals(userMessage("Updated input"), commits(AgentCommitType.UserMessage).last())
                        assertTrue(hook.reclaimed.isEmpty())
                    }
                    enqueue(TurnControl.ReconfigureExecution("idle-move", epoch(), Workspace(ExecutionWorkspace("/idle"))))
                    drain()
                    assertEquals("/idle/normalized", workspace().path)
                    assertEquals("/idle/normalized", hook.reclaimed.last())
                    assertFinished()
                }
            }
        }
    }

    test("the session passes ExecutionReconfigured to the resumed ACP provider") {
        runTest {
            val entered = CompletableDeferred<Unit>()
            val turns = mutableListOf<ProviderTurn>()
            val settings = fixtureSettings().copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("profile")))
            val provider = FixtureAcpProvider { turn ->
                turns += turn
                if (turns.size == 1) {
                    entered.complete(Unit)
                    observePreemptingControl().first()
                    assertTrue(hasValidPreemptingControl())
                    RequestFinish.Continue
                } else {
                    assertEquals("/changed", storage.getSettingsAt(storage.latestIndex()).cwd.path)
                    RequestFinish.Finish
                }
            }
            sessionFixture(
                settings = settings,
                acpFactory = AcpProviderFactory { _, _, _, _ -> provider },
            ) {
                val worker = async { begin() }
                entered.await()
                enqueue(TurnControl.ReconfigureExecution("active-move", epoch(), Workspace(ExecutionWorkspace("/changed"))))
                worker.await()
                assertEquals(listOf(null, ResumeReason.ExecutionReconfigured), turns.map { it.resumeReason })
                assertNull(turns.last().beforeInputsIndex)
                enqueue(TurnControl.ReconfigureExecution("idle-move", epoch(), Workspace(ExecutionWorkspace("/idle"))))
                drain()
                assertEquals("/idle", workspace().path)
                assertEquals(2, turns.size)
                assertTrue(requests.isEmpty())
                assertNoErrors()
            }
        }
    }

    test("ReconfigureExecution over parked spawn_terminal atomically settles snapshot, cancels scheduled timeout, and resumes") {
        runTest {
            val terminal = FixtureTerminal()
            sessionFixture(spawnCall(timeout = 5, notifyOnExit = false), terminal) {
                begin()
                parked()
                enqueue(TurnControl.ReconfigureExecution("reconf-parked", epoch(), Workspace(ExecutionWorkspace("/switched"))))
                drain()
                assertEquals("/switched", workspace().path)
                val output = commandOutput()
                assertEquals(TerminalExecutionStatus.Running, output.status)
                assertFalse(output.timedOut)
                assertEquals(listOf(false), terminal.snapshots)
                assertFinished()
                // Original 5s timeout must have been cancelled when commitIfAt wrote UnstableSnapshot(emptyList()).
                elapse(5_000)
                assertTrue(controls().isEmpty())
                assertNoErrors()
            }
        }
    }
}

private fun spawnCall(timeout: Long = 5, notifyOnExit: Boolean = true) = ResponseItem.FunctionCall(
    name = "spawn_terminal", callId = "spawn",
    arguments = Json.encodeToString(SpawnTerminalArguments("printf fixture", "Run fixture", timeout, notifyOnExit)),
)

private fun awaitCall() = ResponseItem.FunctionCall(
    name = "await_event", callId = "await",
    arguments = Json.encodeToString(AwaitEventArguments("Wait for input", 2)),
)

private fun finalResponse(sequence: Int) = flowOf(
    ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
        role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("done")),
    )),
    ResponsesStreamEvent.Completed(Response(id = "final-$sequence", endTurn = true)),
)

private suspend fun TestScope.sessionFixture(
    call: ResponseItem.FunctionCall? = null,
    terminal: FixtureTerminal = FixtureTerminal(),
    hooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
    initialResponse: Flow<ResponsesStreamEvent>? = null,
    settings: KodexAgentSettings = fixtureSettings(),
    acpFactory: AcpProviderFactory? = null,
    block: suspend SessionFixture.() -> Unit,
) {
    val requests = mutableListOf<ResponsesApiRequest>()
    val client = mockOpenAiClient {
        createResponse { request ->
            requests += request
            when {
                requests.size == 1 && initialResponse != null -> initialResponse
                requests.size == 1 && call != null -> flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, call),
                    ResponsesStreamEvent.Completed(Response(id = "tools", endTurn = false)),
                )
                else -> finalResponse(requests.size)
            }
        }
    }
    val clock = object : Clock {
        override fun now() = Instant.fromEpochSeconds(1_700_000_000) + testScheduler.currentTime.milliseconds
    }
    InMemoryTurnStore(nowMs = { clock.now().toEpochMilliseconds() }).use { store ->
        testKodexAgentDependencies(client, clock, store, terminal, acpFactory).use { dependencies ->
            val repo = backgroundScope.InMemoryKodexSessionRepository(dependencies, executionReconfigureHooks = hooks)
            val id = repo.createInitialized(settings)
            val errors = mutableListOf<TurnError>()
            val observer = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.subscribeTurnErrors().collect { if (it.agentId == id) errors += it.error }
            }
            try {
                SessionFixture(this, repo, id, assertNotNull(repo.storageOrNull(id)), clock, requests, errors).block()
            } finally {
                observer.cancel()
            }
        }
    }
}

private class SessionFixture(
    private val scope: TestScope,
    val repo: InMemoryKodexSessionRepository,
    val id: AgentId,
    val storage: MutableObservableKodexAgentStorage,
    val clock: Clock,
    val requests: List<ResponsesApiRequest>,
    private val errors: List<TurnError>,
) {
    fun elapse(millis: Long) {
        scope.testScheduler.advanceTimeBy(millis)
        scope.testScheduler.runCurrent()
    }

    suspend fun epoch() = storage.currentHead().revertClock
    suspend fun workspace() = storage.getSettingsAt(storage.latestIndex()).cwd
    suspend fun enqueue(control: TurnControl) = assertEquals(ControlAdmission.Accepted, repo.enqueue(id, control))
    suspend fun controls() = repo.turnStore.listControlsWithVersion(id).commands
    suspend fun drain() = repo.drainControls(id)
    suspend fun begin() {
        enqueue(TurnControl.Steer("initial", epoch(), listOf(userMessage("Initial mailbox input"))))
        drain()
    }

    suspend fun commits(type: AgentCommitType) = storage.getCommitsIn(0..storage.latestIndex(), setOf(type)).map { it.commit }

    suspend fun commandOutput() = assertIs<StableSpawnTerminalResult.Output>(
        assertIs<StableSpawnTerminal>(commits(AgentCommitType.ToolSpawnTerminal).single()).result,
    ).value

    suspend fun awaitOutput() = assertIs<StableAwaitEventResult.Output>(
        assertIs<StableAwait>(commits(AgentCommitType.ToolAwaitEvent).single()).result,
    ).value

    suspend fun parked(): AgentState.AwaitPending {
        assertEquals(1, requests.size)
        assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
        return assertIs<AgentState.AwaitPending>(storage.projectState())
    }

    fun assertNoErrors() {
        scope.testScheduler.runCurrent()
        assertTrue(errors.isEmpty(), "Unexpected TurnErrors: $errors")
    }

    suspend fun assertFinished(requestCount: Int = 2) {
        assertEquals(requestCount, requests.size)
        assertEquals(AgentState.Completed.Success, storage.projectState())
        assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
        assertTrue(controls().isEmpty())
        assertNoErrors()
    }
}

private class FixtureTerminal : SpawnTerminalClient {
    var id = EnvironmentTerminalRef.random()
    val starts = mutableListOf<SpawnTerminalArguments>()
    val snapshots = mutableListOf<Boolean>()
    var status = TerminalExecutionStatus.Running
    var start: suspend (SpawnTerminalArguments) -> SpawnTerminalStart = { SpawnTerminalStart(id, null) }
    override val activeSessions = MutableStateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>(emptyMap())
    override fun close() = Unit

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart {
        starts += arguments
        check(starts.size == 1) { "The terminal must not respawn during settlement" }
        id = terminalId
        return start(arguments)
    }

    fun exitEvent(args: SpawnTerminalArguments) =
        StableTerminalExitedEvent(terminalId = id, name = args.name, command = args.cmd, exitCode = 0)

    fun output(timedOut: Boolean = false) = SpawnTerminalOutput(
        chunkId = "fixture", wallTimeSeconds = 0.0, originalTokenCount = 1, output = "fixture",
        terminalId = id, status = status, exitCode = if (status == TerminalExecutionStatus.Exited) 0 else null, timedOut = timedOut,
    )

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef, maxOutputTokens: Long, startedAt: Instant, timedOut: Boolean,
    ): SpawnTerminalOutput {
        assertEquals(id, terminalId)
        assertEquals(starts.single().maxOutputTokens, maxOutputTokens)
        snapshots += timedOut
        return output(timedOut)
    }
}

private class NormalizingHooks : ExecutionReconfigureHooks {
    val reclaimed = mutableListOf<String>()

    override suspend fun validateAndNormalize(
        agentId: AgentId, previous: KodexAgentSettings, targetCwd: AgentCwd,
        targetConfig: AgentProviderConfig, continuation: ContinuationCursor?,
        explicit: io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields,
        responsesOptions: AgentRunnerSettings.Responses?,
    ) = ExecutionReconfigureHooks.Validation.Accepted(
        targetCwd.copy(path = "${targetCwd.path}/normalized"), targetConfig, responsesOptions,
    )

    override suspend fun onReconfigured(
        agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
    ) {
        reclaimed += applied.cwd.path
    }
}

private class FixtureAcpProvider(
    private val sample: suspend ProviderHost.(ProviderTurn) -> RequestFinish,
) : AgentLlmProvider {
    override val switchCodec = object : SwitchCodec {
        override suspend fun canReuseContinuation(
            source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest,
        ) = false

        override suspend fun validateReplay(
            replay: SwitchReplayInput, target: SwitchLlmRequest, targetSettings: KodexAgentSettings,
            nativeCheckpointProviderId: String?,
        ) = SwitchReplaySelection(replay.incremental != null)
    }

    override suspend fun requestLlm(
        host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource,
    ) = host.sample(turn)

    override suspend fun compact(
        host: ProviderHost, prefix: AgentContextPrefixSource, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
    ): Nothing = error("Unexpected compaction")

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Nothing =
        error("Unexpected tool completion")

    override suspend fun clearPending(
        host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
    ): Nothing = error("Unexpected pending cleanup")
}
