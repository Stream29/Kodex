package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentruntime.composition.BoundTerminalInspector
import io.github.stream29.kodex.agentruntime.composition.BoundTerminalReadOnlyState
import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.composition.WorkspaceScan
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.DurablePosition
import io.github.stream29.kodex.agentstate.contract.readDurablePosition
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PatchDispatchState
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.ExecutionWrite
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.FreeformToolFormat
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.ToolDispatchResult
import io.github.stream29.kodex.tool.contract.ToolDispatchTarget
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalObservation
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalObservingClient
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalRecoveryResult
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val grantRegressionLogger = KotlinLogging.logger {}
private val grantRegressionNow: Instant = Instant.parse("2027-01-02T00:00:00Z")
private const val GRANT_TEST_ENV_ID: String = "grant-test-env"
private const val GRANT_TEST_WORKDIR: String = "/workspace/grant-test"

private class FixedTestClock(
    private val instant: Instant = grantRegressionNow,
) : Clock {
    override fun now(): Instant = instant
}

private fun grantTestSettings(): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd(GRANT_TEST_ENV_ID, GRANT_TEST_WORKDIR),
    runner = AgentRunnerSettings.fresh(
        LlmConfig.Codex("test-provider", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium),
    ),
)

private fun grantTestAdmission(): ExecutionAdmission = ExecutionAdmission(
    resolveResponses = { recorded ->
        when (recorded) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> error("Unexpected legacy Responses configuration.")
        }
    },
    resolveGemini = { error("Unexpected Gemini configuration.") },
    acpDefaultModel = { _, _ -> error("Unexpected ACP configuration.") },
    guardDirectory = { _, target -> target to {} },
)

private fun grantTestPatch(): Patch = Patch(
    patch = "*** Begin Patch\n*** Add File: notes.txt\n+hello\n*** End Patch",
    hunks = listOf(AddFileHunk(path = "notes.txt", contents = "hello\n")),
)

private fun grantTestMixedBatch(): List<PendingRecord> = listOf(
    PendingSpawnTerminal(
        callId = "call-script-a",
        itemId = ResponseItemId("item-script-a"),
        arguments = SpawnTerminalArguments(cmd = "echo script-a", name = "script A", timeout = 30),
    ),
    PendingAwait(
        callId = "call-await",
        itemId = ResponseItemId("item-await"),
        arguments = AwaitEventArguments(message = "wait for external event", timeoutSeconds = 60),
        timeoutAt = grantRegressionNow + 60.seconds,
    ),
    PendingPatch(
        callId = "call-patch",
        itemId = ResponseItemId("item-patch"),
        diff = grantTestPatch(),
        dispatchState = PatchDispatchState.NotDispatched,
    ),
    PendingSpawnTerminal(
        callId = "call-script-b",
        itemId = ResponseItemId("item-script-b"),
        arguments = SpawnTerminalArguments(cmd = "echo script-b", name = "script B", timeout = 30),
    ),
)

private fun applyPatchSpec(): FreeformTool = FreeformTool(
    name = "apply_patch",
    description = "Apply a patch in regression tests.",
    format = FreeformToolFormat(
        type = "grammar",
        syntax = "lark",
        definition = "start: /.+/",
    ),
)

private data class SpawnCallRecord(
    val command: String,
    val terminalId: ScriptRunRef,
    val dispatchTicket: String,
)

private data class BoundObservationRecord(
    val command: String,
    val terminalId: ScriptRunRef,
    val dispatchTicket: String,
)

private class ControlledSpawnTerminalClient(
    private val onSpawn: suspend (SpawnTerminalArguments, ScriptRunRef, String) -> SpawnTerminalStart = { _, ref, _ ->
        SpawnTerminalStart(ref, immediateResult = null)
    },
    private val onObserveBound: suspend (SpawnTerminalArguments, ScriptRunRef, String) -> BoundTerminalObservation = { _, ref, ticket ->
        BoundTerminalRecoveryResult.UnknownOutcome(
            "Unknown outcome: terminal ${ref.value} ticket $ticket was not confirmed.",
        )
    },
) : BoundTerminalObservingClient {
    private val sessionsFlow = MutableStateFlow<Map<ScriptRunRef, SpawnTerminalProcessSession>>(emptyMap())
    override val activeSessions: StateFlow<Map<ScriptRunRef, SpawnTerminalProcessSession>> get() = sessionsFlow

    val spawnCalls = mutableListOf<SpawnCallRecord>()
    val observedBindings = mutableListOf<BoundObservationRecord>()

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): SpawnTerminalStart {
        spawnCalls += SpawnCallRecord(arguments.cmd, terminalId, dispatchTicket)
        return onSpawn(arguments, terminalId, dispatchTicket)
    }

    override suspend fun observeBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): BoundTerminalObservation {
        observedBindings += BoundObservationRecord(arguments.cmd, terminalId, dispatchTicket)
        return onObserveBound(arguments, terminalId, dispatchTicket)
    }

    override fun close(): Unit = Unit
}

private class ControlledWorkspaceMount(
    initialOwner: WorkspaceOwner? = WorkspaceOwner(generation = 1L, displayName = "dev-box"),
    private val onLookup: suspend (String, Int, WorkspaceOwner?) -> WorkspaceOwner? = { _, _, owner -> owner },
) : WorkspaceMount {
    override val channelIdentity: Any = Any()
    override val accepting: Boolean = true
    private val changeSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    @Volatile
    var currentOwner: WorkspaceOwner? = initialOwner
    private var lookupCount: Int = 0

    fun updateOwner(next: WorkspaceOwner?) {
        currentOwner = next
        changeSignals.tryEmit(Unit)
    }

    override fun changes(environmentId: String): Flow<Unit> = changeSignals

    override suspend fun lookup(environmentId: String): WorkspaceOwner? {
        val count = ++lookupCount
        return onLookup(environmentId, count, currentOwner)
    }

    override suspend fun scan(
        agentId: AgentId,
        cwd: AgentCwd,
        sources: AgentContextSourceSettings,
        expectedGeneration: Long?,
        customRootIndices: List<Int>,
        environmentName: String?,
    ): WorkspaceScan = WorkspaceScan(documents = emptyList())

    override suspend fun scanCustomRoots(
        agentId: AgentId,
        environmentId: String,
        customSources: List<AgentContextCustomSource>,
        customRootIndices: List<Int>,
        expectedGeneration: Long?,
        environmentName: String?,
    ): WorkspaceScan = WorkspaceScan(documents = emptyList())
}

private class RollbackFaultInjectingStorage(
    private val delegate: MutableKodexAgentStorage,
) : MutableKodexAgentStorage by delegate {
    @Volatile
    var failPatchRollbackWrite: Boolean = false

    override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Long {
        if (failPatchRollbackWrite &&
            oldPending is PendingPatch &&
            oldPending.dispatchState is PatchDispatchState.MayHaveRun &&
            newPending is PendingPatch &&
            newPending.dispatchState == PatchDispatchState.NotDispatched
        ) {
            failPatchRollbackWrite = false
            throw IllegalStateException("Simulated lost reply while rolling back PendingPatch MayHaveRun.")
        }
        return delegate.replacePendingIfAt(
            revertClock = revertClock,
            turnClock = turnClock,
            oldPending = oldPending,
            newPending = newPending,
            timestamp = timestamp,
            expectedLeaseId = expectedLeaseId,
        )
    }
}

private data class LayerStack(
    val leaseContext: TurnLeaseContext,
    val controlLayer: ControlLayer,
    val toolLayer: ToolAndAwaitLayer,
    val toolRuntime: KodexToolRuntime,
    val publishedErrors: MutableList<TurnError>,
)

private fun buildLayerStack(
    agentId: AgentId,
    storage: MutableKodexAgentStorage,
    store: InMemoryTurnStore,
    leaseId: TurnLeaseId,
    mount: ControlledWorkspaceMount,
    spawnClient: ControlledSpawnTerminalClient,
    patchTool: Tool,
    clock: Clock = FixedTestClock(),
    batchToProduceOnce: List<PendingRecord>? = null,
    workspaceControlSignals: Flow<Long>? = null,
    observeYield: (() -> Flow<Unit>)? = null,
    onReadControls: (suspend (RawControlsSnapshot) -> Unit)? = null,
    onAckControl: (suspend (String, Boolean) -> Unit)? = null,
    terminalRefCounter: AtomicLong = AtomicLong(0L),
): LayerStack {
    val leaseContext = TurnLeaseContext(agentId, store).apply { attach(leaseId) }
    val baseState = leaseContext.asControlStateAccess(storage, grantTestAdmission())
    val publishedErrors = mutableListOf<TurnError>()
    val controlState = object : ControlStateAccess by baseState {
        override suspend fun readControls(): RawControlsSnapshot =
            baseState.readControls().also { onReadControls?.invoke(it) }

        override suspend fun ackControl(rawToken: String, expectedVersion: Long, expectedIndex: Int): Boolean =
            baseState.ackControl(rawToken, expectedVersion, expectedIndex).also { acked ->
                onAckControl?.invoke(rawToken, acked)
            }

        override suspend fun publishTurnError(error: TurnError) {
            publishedErrors += error
            baseState.publishTurnError(error)
        }
    }
    val workspace = TurnWorkspace(
        controlSignals = workspaceControlSignals ?: controlState.observeControlSignals(),
        currentMount = { mount },
        clock = TimeSource.Monotonic,
    )
    val waiting = WaitingProjection(
        storage = storage,
        spawnTerminalClient = spawnClient,
        inspectBoundTerminal = BoundTerminalInspector { _, _ -> BoundTerminalReadOnlyState.MissingEvidence },
        currentControls = controlState::readControls,
        clock = clock,
        verifyOwnership = { leaseContext.verifyOwnership() },
    )
    var producedBatch = false
    val modelBatchCompaction = RuntimeLayer {
        if (batchToProduceOnce != null && !producedBatch) {
            producedBatch = true
            val boundary = storage.executionBoundary()
            storage.commitExecutionIfAt(
                ExecutionWrite(
                    expected = boundary,
                    leaseId = leaseId.value,
                    commits = listOf(Snapshot.PendingTools(batchToProduceOnce)),
                    sourceEventIds = emptyMap(),
                ),
            )
        }
    }
    lateinit var controlLayer: ControlLayer
    lateinit var toolLayer: ToolAndAwaitLayer
    val controlViewProxy = object : ControlView {
        override val lastObservedVersion: Long? get() = controlLayer.view.lastObservedVersion
        override fun currentProjection(): ControlProjection? = controlLayer.view.currentProjection()
        override fun activeSlice(): ControlSlice? = controlLayer.view.activeSlice()
        override suspend fun checkPreemption(scope: ControlPreemptionScope): ControlPreemptionResult =
            controlLayer.view.checkPreemption(scope)
        override suspend fun <T> withProtectedWrite(block: suspend () -> T): T =
            controlLayer.view.withProtectedWrite(block)
    }
    val toolState = controlState.asToolAndAwaitStateAccess()
    val toolRuntime = KodexToolRuntime(
        state = toolState,
        controlView = controlViewProxy,
        tools = listOf(patchTool),
        spawnTerminalClient = spawnClient,
        clock = clock,
        logger = grantRegressionLogger,
        workspace = workspace,
        observeYield = observeYield,
        allocateInMemoryTerminalRef = {
            ScriptRunRef.forAgent(agentId.value, terminalRefCounter.incrementAndGet())
        },
    )
    toolLayer = ToolAndAwaitLayer(
        state = toolState,
        controlView = controlViewProxy,
        waiting = waiting,
        spawnTerminalClient = spawnClient,
        toolDispatcher = toolRuntime,
        compaction = modelBatchCompaction,
        clock = clock,
    )
    val externalPorts = object : ControlExternalPorts {
        override suspend fun retireBridgeFallback() = Unit
        override suspend fun awaitAcpEnvironmentOnline(owner: ControlEntryRef, position: DurablePosition): Boolean = false
        override suspend fun failRejectedWithPending(
            owner: ControlEntryRef,
            position: DurablePosition,
            rejection: RejectedControl,
            sourceEventId: String?,
        ): RejectedControlFailureOutcome = toolLayer.failRejectedControlWithPending(owner, position, rejection, sourceEventId)
    }
    val reconfigureHooks = object : ExecutionReconfigureHooks {
        override suspend fun onReconfigured(
            agentId: AgentId,
            previous: KodexAgentSettings,
            applied: KodexAgentSettings,
            continuationReused: Boolean,
        ) = Unit
        override suspend fun onEnvironmentReverted(agentId: AgentId) = Unit
    }
    val commands = storageControlCommandOps(controlState, reconfigureHooks, externalPorts)
    controlLayer = ControlLayer(controlState, commands, toolLayer, clock)
    return LayerStack(leaseContext, controlLayer, toolLayer, toolRuntime, publishedErrors)
}

private fun scriptedPatchTool(
    mount: WorkspaceMount,
    onAttempt: suspend (PendingPatch, Long?) -> ToolDispatchResult,
): Tool = typedTool(
    spec = applyPatchSpec(),
    select = { it as? PendingPatch },
) { pending, permit ->
    val target = ToolDispatchTarget(
        environmentId = GRANT_TEST_ENV_ID,
        workingDirectory = GRANT_TEST_WORKDIR,
        channelIdentity = mount.channelIdentity,
    )
    fun failureCompletion(message: String): StablePatch = StablePatch(
        callId = pending.callId,
        itemId = pending.itemId,
        diff = pending.diff,
        result = StablePatchToolExecutionResult.Failure(message),
    )
    if (permit == null) {
        onAttempt(pending, null).completion
    } else {
        permit.dispatch(
            target = target,
            revalidate = { true },
            failure = ::failureCompletion,
            attempt = { expectedGeneration -> onAttempt(pending, expectedGeneration) },
        )
    }
}

private fun patchSuccess(pending: PendingPatch): StablePatch = StablePatch(
    callId = pending.callId,
    itemId = pending.itemId,
    diff = pending.diff,
    result = StablePatchToolExecutionResult.Success(
        PatchApplyResult(PatchAffectedPaths(added = listOf("notes.txt"), modified = emptyList(), deleted = emptyList())),
    ),
)

private fun patchOfflineFailure(pending: PendingPatch, generation: Long?): StablePatch = StablePatch(
    callId = pending.callId,
    itemId = pending.itemId,
    diff = pending.diff,
    result = StablePatchToolExecutionResult.Failure(
        "FAILED_NOT_DISPATCHED: Environment 'dev-box' ($GRANT_TEST_ENV_ID) offline on generation=$generation; command was NOT dispatched.",
    ),
)

val toolAndAwaitGrantRegressionTest by testSuite {
    test("mixed batch dispatches different-id positive-timeout script A, patch, and script B in order while preserving await") {
        val agentId = AgentId(2401)
        val leaseId = TurnLeaseId("lease-order")
        val storage = InMemoryKodexAgentStorage(grantTestSettings(), agentId)
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        try {
            storage.beginTurn()
            store.startTurn(agentId, leaseId) {}
            val mount = ControlledWorkspaceMount(WorkspaceOwner(generation = 1L, displayName = "dev-box"))
            val dispatchOrder = mutableListOf<String>()
            val spawnClient = ControlledSpawnTerminalClient(
                onSpawn = { args, ref, _ ->
                    dispatchOrder += "spawn:${args.cmd}"
                    SpawnTerminalStart(ref, immediateResult = null)
                },
            )
            val patchTool = scriptedPatchTool(mount) { pending, generation ->
                assertEquals(1L, generation)
                dispatchOrder += "patch:${pending.callId}"
                ToolDispatchResult(completion = patchSuccess(pending), offlineBeforeDispatch = false)
            }
            val stack = buildLayerStack(
                agentId = agentId,
                storage = storage,
                store = store,
                leaseId = leaseId,
                mount = mount,
                spawnClient = spawnClient,
                patchTool = patchTool,
                batchToProduceOnce = grantTestMixedBatch(),
            )

            stack.controlLayer.resume()

            assertEquals(
                listOf("spawn:echo script-a", "patch:call-patch", "spawn:echo script-b"),
                dispatchOrder,
            )
            assertEquals(2, spawnClient.spawnCalls.size)
            assertEquals("echo script-a", spawnClient.spawnCalls[0].command)
            assertEquals("echo script-b", spawnClient.spawnCalls[1].command)
            assertNull(stack.toolLayer.currentGrantOrNull())

            val finalPos = storage.readDurablePosition()
            val awaitPhase = assertIs<AgentState.AwaitPending>(finalPos.execution.state)
            assertEquals(listOf("call-script-a", "call-await", "call-script-b"), awaitPhase.events.map { it.callId })
            val waitA = assertIs<PendingSpawnTerminalAwait>(awaitPhase.events[0])
            val waitExplicit = assertIs<PendingAwait>(awaitPhase.events[1])
            val waitB = assertIs<PendingSpawnTerminalAwait>(awaitPhase.events[2])
            assertNotEquals(waitA.terminalId, waitB.terminalId)
            assertEquals(spawnClient.spawnCalls[0].terminalId, waitA.terminalId)
            assertEquals(ResponseItemId("item-script-a"), waitA.itemId)
            assertEquals(ResponseItemId("item-await"), waitExplicit.itemId)
            assertEquals(spawnClient.spawnCalls[1].terminalId, waitB.terminalId)
            assertEquals(ResponseItemId("item-script-b"), waitB.itemId)

            val completedTools = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.WorkCompletedTool),
                finalPos.boundary.frontier.revertClock,
            ).map { it.commit }
            assertEquals(1, completedTools.size)
            val completedPatch = assertIs<StablePatch>(completedTools.single())
            assertEquals("call-patch", completedPatch.callId)
            assertEquals(ResponseItemId("item-patch"), completedPatch.itemId)
            assertIs<StablePatchToolExecutionResult.Success>(completedPatch.result)
        } finally {
            store.close()
        }
    }

    test("confirmed offlineBeforeDispatch patch rollback rebinds grant after out-of-bounds Revert rejection and retries once without losing patch or script B or redispatching A") {
        val agentId = AgentId(2402)
        val leaseId = TurnLeaseId("lease-rollback-rebind")
        val storage = InMemoryKodexAgentStorage(grantTestSettings(), agentId)
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        try {
            storage.beginTurn()
            store.startTurn(agentId, leaseId) {}

            val yieldSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
            val patchAttemptGenerations = mutableListOf<Long?>()
            var firstPatchOfflineReturned = false
            var enqueuedOutOfBoundsRevert = false
            var sawMayHaveRunBeforeOfflineReturn = false
            lateinit var mount: ControlledWorkspaceMount

            mount = ControlledWorkspaceMount(
                initialOwner = WorkspaceOwner(generation = 1L, displayName = "dev-box"),
                onLookup = { _, _, owner ->
                    if (firstPatchOfflineReturned && !enqueuedOutOfBoundsRevert) {
                        enqueuedOutOfBoundsRevert = true
                        // Enqueue same-generation out-of-bounds Revert before proactive replacement check;
                        // yieldSignals stays silent so proactive checkControl() yields before observer revocation.
                        val rc = storage.executionBoundary().frontier.revertClock
                        store.enqueueControl(
                            agentId,
                            TurnControl.Revert(
                                commandId = "rev-oob-rebind",
                                targetRevertClock = rc,
                                untilExclusive = 9_999L,
                                resume = false,
                            ),
                        )
                    }
                    owner
                },
            )
            val spawnClient = ControlledSpawnTerminalClient()
            val patchTool = scriptedPatchTool(mount) { pending, generation ->
                patchAttemptGenerations += generation
                if (patchAttemptGenerations.size == 1) {
                    val duringFirst = storage.readDurablePosition().execution.pending
                        .filterIsInstance<PendingPatch>()
                        .single { it.callId == pending.callId }
                    sawMayHaveRunBeforeOfflineReturn = duringFirst.dispatchState is PatchDispatchState.MayHaveRun
                    firstPatchOfflineReturned = true
                    ToolDispatchResult(
                        completion = patchOfflineFailure(pending, generation),
                        offlineBeforeDispatch = true,
                    )
                } else {
                    ToolDispatchResult(
                        completion = patchSuccess(pending),
                        offlineBeforeDispatch = false,
                    )
                }
            }
            val stack = buildLayerStack(
                agentId = agentId,
                storage = storage,
                store = store,
                leaseId = leaseId,
                mount = mount,
                spawnClient = spawnClient,
                patchTool = patchTool,
                batchToProduceOnce = grantTestMixedBatch(),
                observeYield = { yieldSignals },
                onAckControl = { _, acked ->
                    if (acked && mount.currentOwner?.generation == 1L) {
                        mount.updateOwner(WorkspaceOwner(generation = 2L, displayName = "dev-box"))
                    }
                },
            )

            stack.controlLayer.resume()

            assertTrue(sawMayHaveRunBeforeOfflineReturn, "First patch attempt must persist MayHaveRun before dispatch.")
            assertTrue(enqueuedOutOfBoundsRevert, "Out-of-bounds Revert must have been enqueued before replacement dispatch.")
            assertEquals(listOf<Long?>(1L, 2L), patchAttemptGenerations)
            assertEquals(listOf("echo script-a", "echo script-b"), spawnClient.spawnCalls.map { it.command })
            assertTrue(
                stack.publishedErrors.any { it.commandId == "rev-oob-rebind" && it.code == "INVALID_PAYLOAD" },
                "Out-of-bounds Revert must be rejected with INVALID_PAYLOAD.",
            )
            assertTrue(store.listRawControlsWithVersion(agentId).entries.isEmpty())
            assertNull(stack.toolLayer.currentGrantOrNull())

            val finalPos = storage.readDurablePosition()
            val awaitPhase = assertIs<AgentState.AwaitPending>(finalPos.execution.state)
            assertEquals(listOf("call-script-a", "call-await", "call-script-b"), awaitPhase.events.map { it.callId })
            val waitA = assertIs<PendingSpawnTerminalAwait>(awaitPhase.events[0])
            val waitExplicit = assertIs<PendingAwait>(awaitPhase.events[1])
            val waitB = assertIs<PendingSpawnTerminalAwait>(awaitPhase.events[2])
            assertNotEquals(waitA.terminalId, waitB.terminalId)
            assertEquals(spawnClient.spawnCalls[0].terminalId, waitA.terminalId)
            assertEquals(ResponseItemId("item-script-a"), waitA.itemId)
            assertEquals(ResponseItemId("item-await"), waitExplicit.itemId)
            assertEquals(spawnClient.spawnCalls[1].terminalId, waitB.terminalId)
            assertEquals(ResponseItemId("item-script-b"), waitB.itemId)

            val patchStates = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.SnapshotPendingTools),
                finalPos.boundary.frontier.revertClock,
            ).mapNotNull { row ->
                (row.commit as? Snapshot.PendingTools)?.items
                    ?.filterIsInstance<PendingPatch>()
                    ?.firstOrNull { it.callId == "call-patch" }
                    ?.dispatchState
            }
            val distinctConsecutive = buildList<PatchDispatchState> {
                for (state in patchStates) {
                    if (lastOrNull() != state) add(state)
                }
            }
            assertEquals(4, distinctConsecutive.size, "Expected NotDispatched -> MayHaveRun -> NotDispatched -> MayHaveRun sequence, got $distinctConsecutive")
            assertEquals(PatchDispatchState.NotDispatched, distinctConsecutive[0])
            assertIs<PatchDispatchState.MayHaveRun>(distinctConsecutive[1])
            assertEquals(PatchDispatchState.NotDispatched, distinctConsecutive[2])
            assertIs<PatchDispatchState.MayHaveRun>(distinctConsecutive[3])

            val completedTools = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.WorkCompletedTool),
                finalPos.boundary.frontier.revertClock,
            ).map { it.commit }
            assertEquals(1, completedTools.size)
            val completedPatch = assertIs<StablePatch>(completedTools.single())
            assertEquals("call-patch", completedPatch.callId)
            assertEquals(ResponseItemId("item-patch"), completedPatch.itemId)
            assertIs<StablePatchToolExecutionResult.Success>(completedPatch.result)
        } finally {
            store.close()
        }
    }

    test("confirmed patch rollback retries at most once on a replacement generation even when second attempt is offline") {
        val agentId = AgentId(2403)
        val leaseId = TurnLeaseId("lease-at-most-once")
        val storage = InMemoryKodexAgentStorage(grantTestSettings(), agentId)
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        try {
            storage.beginTurn()
            store.startTurn(agentId, leaseId) {}

            val yieldSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
            val patchAttemptGenerations = mutableListOf<Long?>()
            var firstPatchOfflineReturned = false
            var enqueuedRevert = false
            lateinit var mount: ControlledWorkspaceMount

            mount = ControlledWorkspaceMount(
                initialOwner = WorkspaceOwner(generation = 1L, displayName = "dev-box"),
                onLookup = { _, _, owner ->
                    if (firstPatchOfflineReturned && !enqueuedRevert) {
                        enqueuedRevert = true
                        val rc = storage.executionBoundary().frontier.revertClock
                        store.enqueueControl(
                            agentId,
                            TurnControl.Revert("rev-oob-once", rc, untilExclusive = 9_999L, resume = false),
                        )
                    }
                    owner
                },
            )
            val spawnClient = ControlledSpawnTerminalClient()
            val patchTool = scriptedPatchTool(mount) { pending, generation ->
                patchAttemptGenerations += generation
                firstPatchOfflineReturned = true
                ToolDispatchResult(
                    completion = patchOfflineFailure(pending, generation),
                    offlineBeforeDispatch = true,
                )
            }
            val stack = buildLayerStack(
                agentId = agentId,
                storage = storage,
                store = store,
                leaseId = leaseId,
                mount = mount,
                spawnClient = spawnClient,
                patchTool = patchTool,
                batchToProduceOnce = grantTestMixedBatch(),
                observeYield = { yieldSignals },
                onAckControl = { _, acked ->
                    if (acked && mount.currentOwner?.generation == 1L) {
                        mount.updateOwner(WorkspaceOwner(generation = 2L, displayName = "dev-box"))
                    }
                },
            )

            stack.controlLayer.resume()

            assertEquals(listOf<Long?>(1L, 2L), patchAttemptGenerations)
            assertEquals(listOf("echo script-a", "echo script-b"), spawnClient.spawnCalls.map { it.command })
            val finalPos = storage.readDurablePosition()
            val completedPatch = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.WorkCompletedTool),
                finalPos.boundary.frontier.revertClock,
            ).map { it.commit }.filterIsInstance<StablePatch>().single()
            val failure = assertIs<StablePatchToolExecutionResult.Failure>(completedPatch.result)
            assertTrue("generation=2" in failure.reason, "Expected second-attempt offline failure, got ${failure.reason}")
        } finally {
            store.close()
        }
    }

    test("unconfirmed MayHaveRun rollback clears grant and never redispatches patch") {
        val agentId = AgentId(2404)
        val leaseId = TurnLeaseId("lease-unconfirmed-rollback")
        val rawStorage = InMemoryKodexAgentStorage(grantTestSettings(), agentId)
        val storage = RollbackFaultInjectingStorage(rawStorage).apply { failPatchRollbackWrite = true }
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        try {
            storage.beginTurn()
            store.startTurn(agentId, leaseId) {}
            val mount = ControlledWorkspaceMount(WorkspaceOwner(generation = 1L, displayName = "dev-box"))
            val patchAttemptGenerations = mutableListOf<Long?>()
            val spawnClient = ControlledSpawnTerminalClient()
            val patchTool = scriptedPatchTool(mount) { pending, generation ->
                patchAttemptGenerations += generation
                ToolDispatchResult(
                    completion = patchOfflineFailure(pending, generation),
                    offlineBeforeDispatch = true,
                )
            }
            val stack = buildLayerStack(
                agentId = agentId,
                storage = storage,
                store = store,
                leaseId = leaseId,
                mount = mount,
                spawnClient = spawnClient,
                patchTool = patchTool,
                batchToProduceOnce = grantTestMixedBatch(),
            )

            assertFailsWith<RecoverableTurnInterruptionException> {
                stack.controlLayer.resume()
            }
            assertNull(stack.toolLayer.currentGrantOrNull())
            assertEquals(listOf<Long?>(1L), patchAttemptGenerations)
            val midPos = storage.readDurablePosition()
            val persistedPatch = midPos.execution.pending.filterIsInstance<PendingPatch>().single()
            assertIs<PatchDispatchState.MayHaveRun>(persistedPatch.dispatchState)

            // Re-entering on a replacement connection must settle MayHaveRun as interrupted without redispatch.
            mount.updateOwner(WorkspaceOwner(generation = 2L, displayName = "dev-box"))
            stack.controlLayer.resume()

            assertEquals(listOf<Long?>(1L), patchAttemptGenerations)
            assertEquals(listOf("echo script-a"), spawnClient.spawnCalls.map { it.command })
            val finalPos = storage.readDurablePosition()
            val awaitPhase = assertIs<AgentState.AwaitPending>(finalPos.execution.state)
            assertEquals(listOf("call-script-a", "call-await"), awaitPhase.events.map { it.callId })
            val completed = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.WorkCompletedTool),
                finalPos.boundary.frontier.revertClock,
            ).map { it.commit }
            val settledPatch = completed.filterIsInstance<StablePatch>().single()
            assertIs<StablePatchToolExecutionResult.Failure>(settledPatch.result)
            val settledScriptB = completed.filterIsInstance<StableSpawnTerminal>().single()
            assertEquals("call-script-b", settledScriptB.callId)
            assertIs<StableSpawnTerminalResult.Failure>(settledScriptB.result)
        } finally {
            store.close()
        }
    }

    test("observer revocation winning before replacement dispatch clears grant so patch is not redispatched and script B is not dispatched") {
        val agentId = AgentId(2405)
        val leaseId = TurnLeaseId("lease-observer-revoked")
        val storage = InMemoryKodexAgentStorage(grantTestSettings(), agentId)
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        try {
            storage.beginTurn()
            store.startTurn(agentId, leaseId) {}

            val yieldSignals = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 8)
            val readyForObserverRevocation = CompletableDeferred<Unit>()
            val patchAttemptGenerations = mutableListOf<Long?>()
            val firstPatchOfflineReturned = AtomicBoolean(false)
            val enteredReplacementLookup = AtomicBoolean(false)
            val mount = ControlledWorkspaceMount(
                initialOwner = WorkspaceOwner(generation = 1L, displayName = "dev-box"),
                onLookup = { _, _, owner ->
                    if (firstPatchOfflineReturned.get()) {
                        enteredReplacementLookup.set(true)
                    }
                    owner
                },
            )
            val spawnClient = ControlledSpawnTerminalClient()
            val patchTool = scriptedPatchTool(mount) { pending, generation ->
                patchAttemptGenerations += generation
                firstPatchOfflineReturned.set(true)
                ToolDispatchResult(
                    completion = patchOfflineFailure(pending, generation),
                    offlineBeforeDispatch = true,
                )
            }
            val stack = buildLayerStack(
                agentId = agentId,
                storage = storage,
                store = store,
                leaseId = leaseId,
                mount = mount,
                spawnClient = spawnClient,
                patchTool = patchTool,
                batchToProduceOnce = grantTestMixedBatch(),
                // Hold TurnWorkspace's own control wakeups so the observer coroutine wins deterministically.
                workspaceControlSignals = emptyFlow(),
                observeYield = { yieldSignals },
                onReadControls = { snap ->
                    if (enteredReplacementLookup.get() && snap.entries.isEmpty()) {
                        readyForObserverRevocation.complete(Unit)
                    }
                },
                onAckControl = { _, acked ->
                    if (acked && mount.currentOwner?.generation == 1L) {
                        mount.updateOwner(WorkspaceOwner(generation = 2L, displayName = "dev-box"))
                    }
                },
            )

            coroutineScope {
                val revoker = launch {
                    readyForObserverRevocation.await()
                    val rc = storage.executionBoundary().frontier.revertClock
                    store.enqueueControl(
                        agentId,
                        TurnControl.Revert("rev-oob-observer", rc, untilExclusive = 9_999L, resume = false),
                    )
                    yieldSignals.emit(Unit)
                }
                stack.controlLayer.resume()
                revoker.join()
            }

            assertEquals(listOf<Long?>(1L), patchAttemptGenerations)
            assertEquals(listOf("echo script-a"), spawnClient.spawnCalls.map { it.command })
            assertTrue(
                stack.publishedErrors.any { it.commandId == "rev-oob-observer" && it.code == "INVALID_PAYLOAD" },
                "Out-of-bounds Revert must still be rejected and acknowledged.",
            )
            assertNull(stack.toolLayer.currentGrantOrNull())

            val finalPos = storage.readDurablePosition()
            val awaitPhase = assertIs<AgentState.AwaitPending>(finalPos.execution.state)
            assertEquals(listOf("call-script-a", "call-await"), awaitPhase.events.map { it.callId })
            val patchStates = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.SnapshotPendingTools),
                finalPos.boundary.frontier.revertClock,
            ).mapNotNull { row ->
                (row.commit as? Snapshot.PendingTools)?.items
                    ?.filterIsInstance<PendingPatch>()
                    ?.firstOrNull { it.callId == "call-patch" }
                    ?.dispatchState
            }
            val distinctConsecutive = buildList<PatchDispatchState> {
                for (state in patchStates) {
                    if (lastOrNull() != state) add(state)
                }
            }
            assertEquals(3, distinctConsecutive.size, "Expected NotDispatched -> MayHaveRun -> NotDispatched before observer revocation, got $distinctConsecutive")
            assertEquals(PatchDispatchState.NotDispatched, distinctConsecutive[0])
            assertIs<PatchDispatchState.MayHaveRun>(distinctConsecutive[1])
            assertEquals(PatchDispatchState.NotDispatched, distinctConsecutive[2])
            val completed = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.WorkCompletedTool),
                finalPos.boundary.frontier.revertClock,
            ).map { it.commit }
            val settledPatch = completed.filterIsInstance<StablePatch>().single()
            assertEquals("call-patch", settledPatch.callId)
            assertIs<StablePatchToolExecutionResult.Failure>(settledPatch.result)
            val settledScriptB = completed.filterIsInstance<StableSpawnTerminal>().single()
            assertEquals("call-script-b", settledScriptB.callId)
            assertIs<StableSpawnTerminalResult.Failure>(settledScriptB.result)
        } finally {
            store.close()
        }
    }

    test("bound script A losing ownership before confirmation stops old owner from dispatching remaining items and new owner adjudicates by original ticket without fabricating completion") {
        val agentId = AgentId(2406)
        val oldLease = TurnLeaseId("lease-old-owner")
        val newLease = TurnLeaseId("lease-new-owner")
        val storage = InMemoryKodexAgentStorage(grantTestSettings(), agentId)
        val store = InMemoryTurnStore(leaseTtlMs = 30_000L)
        try {
            storage.beginTurn()
            store.startTurn(agentId, oldLease) {}

            val mount = ControlledWorkspaceMount(WorkspaceOwner(generation = 1L, displayName = "dev-box"))
            val patchAttemptGenerations = mutableListOf<Long?>()
            var boundRef: ScriptRunRef? = null
            var boundTicket: String? = null

            val spawnClient = ControlledSpawnTerminalClient(
                onSpawn = { _, ref, ticket ->
                    boundRef = ref
                    boundTicket = ticket
                    val persistedA = storage.readDurablePosition().execution.pending
                        .filterIsInstance<PendingSpawnTerminal>()
                        .single { it.callId == "call-script-a" }
                    assertEquals(ref, persistedA.terminalId)
                    assertEquals(ticket, persistedA.dispatchTicket)
                    assertEquals(grantRegressionNow, persistedA.startedAt)

                    // Old owner loses lease and new owner opens the next turn before script A is confirmed.
                    store.releaseAndWake(agentId, oldLease)
                    store.startTurn(agentId, newLease) {}
                    storage.beginTurn()
                    SpawnTerminalStart(ref, immediateResult = null)
                },
                onObserveBound = { _, ref, ticket ->
                    BoundTerminalRecoveryResult.UnknownOutcome(
                        "Unknown outcome: original ticket $ticket for ${ref.value} was frozen before confirmation.",
                    )
                },
            )
            val patchTool = scriptedPatchTool(mount) { pending, generation ->
                patchAttemptGenerations += generation
                ToolDispatchResult(completion = patchSuccess(pending), offlineBeforeDispatch = false)
            }
            val refCounter = AtomicLong(0L)
            val oldStack = buildLayerStack(
                agentId = agentId,
                storage = storage,
                store = store,
                leaseId = oldLease,
                mount = mount,
                spawnClient = spawnClient,
                patchTool = patchTool,
                batchToProduceOnce = grantTestMixedBatch(),
                terminalRefCounter = refCounter,
            )

            val oldFailure = assertFailsWith<Throwable> {
                oldStack.controlLayer.resume()
            }
            assertTrue(
                oldFailure is MainTrackFrontierMismatchException || oldFailure is TurnOwnershipLost,
                "Expected old owner to abort on ownership loss or turn clock advance, got $oldFailure",
            )
            assertNull(oldStack.toolLayer.currentGrantOrNull())
            assertEquals(listOf("echo script-a"), spawnClient.spawnCalls.map { it.command })
            assertTrue(patchAttemptGenerations.isEmpty(), "Old owner must not dispatch patch after losing ownership.")

            val expectedRef = checkNotNull(boundRef)
            val expectedTicket = checkNotNull(boundTicket)
            val handoffPos = storage.readDurablePosition()
            assertIs<AgentState.ToolPending>(handoffPos.execution.state)
            val stillBoundA = handoffPos.execution.pending
                .filterIsInstance<PendingSpawnTerminal>()
                .single { it.callId == "call-script-a" }
            assertEquals(expectedRef, stillBoundA.terminalId)
            assertEquals(expectedTicket, stillBoundA.dispatchTicket)
            assertEquals(grantRegressionNow, stillBoundA.startedAt)

            val newStack = buildLayerStack(
                agentId = agentId,
                storage = storage,
                store = store,
                leaseId = newLease,
                mount = mount,
                spawnClient = spawnClient,
                patchTool = patchTool,
                batchToProduceOnce = null,
                terminalRefCounter = refCounter,
            )

            newStack.controlLayer.resume()

            assertEquals(1, spawnClient.spawnCalls.size, "New owner must not re-spawn script A or dispatch script B.")
            assertTrue(patchAttemptGenerations.isEmpty(), "New owner must not dispatch ungranted patch.")
            assertEquals(
                listOf(BoundObservationRecord("echo script-a", expectedRef, expectedTicket)),
                spawnClient.observedBindings,
            )

            val finalPos = storage.readDurablePosition()
            val awaitPhase = assertIs<AgentState.AwaitPending>(finalPos.execution.state)
            assertEquals(listOf("call-await"), awaitPhase.events.map { it.callId })
            assertEquals(ResponseItemId("item-await"), awaitPhase.events.single().itemId)

            val completed = storage.getCommitsIn(
                1L..finalPos.boundary.through.headIndex,
                setOf(CommitType.WorkCompletedTool),
                finalPos.boundary.frontier.revertClock,
            ).map { it.commit }
            val completedTerminals = completed.filterIsInstance<StableSpawnTerminal>().associateBy { it.callId }
            assertEquals(setOf("call-script-a", "call-script-b"), completedTerminals.keys)
            val completedA = completedTerminals.getValue("call-script-a")
            val completedB = completedTerminals.getValue("call-script-b")
            assertEquals(ResponseItemId("item-script-a"), completedA.itemId)
            assertEquals(ResponseItemId("item-script-b"), completedB.itemId)
            val settledA = assertIs<StableSpawnTerminalResult.Failure>(completedA.result)
            assertTrue(
                expectedTicket in settledA.message && "Unknown outcome" in settledA.message,
                "Expected adjudication by original ticket without fabricating completion, got: ${settledA.message}",
            )
            assertIs<StableSpawnTerminalResult.Failure>(completedB.result)
            val settledPatch = completed.filterIsInstance<StablePatch>().single()
            assertEquals("call-patch", settledPatch.callId)
            assertEquals(ResponseItemId("item-patch"), settledPatch.itemId)
            assertIs<StablePatchToolExecutionResult.Failure>(settledPatch.result)
        } finally {
            store.close()
        }
    }
}
