@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentruntime.composition

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AcpTurn
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentRuntimeFactory
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.RetainedCancellingHandoffResult
import io.github.stream29.kodex.agentruntime.contract.RetainedCancellingTurnTakeover
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.impl.AcpNativeCompactionOutcome
import io.github.stream29.kodex.agentruntime.impl.CompactionLayer
import io.github.stream29.kodex.agentruntime.impl.CompactionRemotePort
import io.github.stream29.kodex.agentruntime.impl.ControlEntryRef
import io.github.stream29.kodex.agentruntime.impl.ControlExternalPorts
import io.github.stream29.kodex.agentruntime.impl.ControlLayer
import io.github.stream29.kodex.agentruntime.impl.ControlPreemptionScope
import io.github.stream29.kodex.agentruntime.impl.ControlView
import io.github.stream29.kodex.agentruntime.impl.KodexToolRuntime
import io.github.stream29.kodex.agentruntime.impl.LeaseAndLifecycleLayer
import io.github.stream29.kodex.agentruntime.impl.LlmSamplingLayer
import io.github.stream29.kodex.agentruntime.impl.RejectedControlFailureOutcome
import io.github.stream29.kodex.agentruntime.impl.RetryLayer
import io.github.stream29.kodex.agentruntime.impl.RuntimeLayer
import io.github.stream29.kodex.agentruntime.impl.SamplingStateAccess
import io.github.stream29.kodex.agentruntime.impl.ToolAndAwaitLayer
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.agentruntime.impl.TurnCancellationDebtStatus
import io.github.stream29.kodex.agentruntime.impl.TurnCancellationSettlementProof
import io.github.stream29.kodex.agentruntime.impl.TurnCompanionBridge
import io.github.stream29.kodex.agentruntime.impl.TurnLeaseContext
import io.github.stream29.kodex.agentruntime.impl.TurnOwnershipLost
import io.github.stream29.kodex.agentruntime.impl.TurnWorkspace
import io.github.stream29.kodex.agentruntime.impl.WaitingProjection
import io.github.stream29.kodex.agentruntime.impl.WorkspaceContextSourceFactory
import io.github.stream29.kodex.agentruntime.impl.advertisedLocalToolNames
import io.github.stream29.kodex.agentruntime.impl.asCompactionStateAccess
import io.github.stream29.kodex.agentruntime.impl.asControlStateAccess
import io.github.stream29.kodex.agentruntime.impl.asLeaseSettlementGuard
import io.github.stream29.kodex.agentruntime.impl.asToolAndAwaitStateAccess
import io.github.stream29.kodex.agentruntime.impl.fixedTools
import io.github.stream29.kodex.agentruntime.impl.recoveryOperation
import io.github.stream29.kodex.agentruntime.impl.retryStateAccess
import io.github.stream29.kodex.agentruntime.impl.revokeOwnedSealedStreamBestEffort
import io.github.stream29.kodex.agentruntime.impl.samplingPreviewScope
import io.github.stream29.kodex.agentruntime.impl.storageControlCommandOps
import io.github.stream29.kodex.agentruntime.impl.withRecoveryLease
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.DurablePosition
import io.github.stream29.kodex.agentstate.contract.PositionChanged
import io.github.stream29.kodex.agentstate.contract.readDurablePosition
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
import io.github.stream29.kodex.agentstorage.contract.AcpQuestionObligations
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.CancellingHandoffSettlementReceipt
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.agentstorage.contract.ExecutionWrite
import io.github.stream29.kodex.agentstorage.contract.FailureBatchReceipt
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionPreReclaimSource
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.LiveTurnConfirmResult
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnCompanionCorruptedException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.agentturn.contract.resumeIntent
import io.github.stream29.kodex.agentturn.contract.settlementMessage
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.provider.llm.ModelInput
import io.github.stream29.kodex.provider.llm.NativeAcpCompactionResult
import io.github.stream29.kodex.provider.llm.ProviderAuthority
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val masterRuntimeLogger = KotlinLogging.logger {}
private const val SYNC_CANCELLING_LEASE_TIMEOUT_MS: Long = 2_000L
private const val MAX_HANDOFF_POSITION_READ_RETRIES: Int = 8
private const val MAX_HANDOFF_SEAL_RETRIES: Int = 4
private const val MAX_HANDOFF_NOTE_ACK_RETRIES: Int = 4

private class TurnOwnerMissingException : RuntimeException()

private class StorageTurnCompanionBridge(
    private val agentId: AgentId,
    private val storage: MutableKodexAgentStorage,
    private val turnStore: TurnStore,
    private val leaseContext: TurnLeaseContext,
) : TurnCompanionBridge {
    override suspend fun checkRunGenerationContinuous(): Boolean = true

    override suspend fun inspectCancellationDebt(expected: ExecutionBoundary): TurnCancellationDebtStatus {
        val status = storage.currentTurnHandoffStatus()
        return if (!status.cancellingHandoffPending) {
            TurnCancellationDebtStatus.Clear
        } else {
            TurnCancellationDebtStatus.Pending(status.turnClock, TurnStopReason.Cancelled)
        }
    }

    override suspend fun preBindClock(leaseId: TurnLeaseId, proposed: TurnClock) = Unit

    override suspend fun publishIssuedClock(
        leaseId: TurnLeaseId,
        issued: TurnClock,
        workBoundary: TurnWorkBoundary,
    ) {
        when (
            val confirmed = turnStore.confirmLiveTurnIssued(
                agentId = agentId,
                pg = CommittedPgTurn(
                    turnClock = issued,
                    turnOpen = true,
                    cancellingHandoffPending = false,
                ),
                expectedLeaseId = leaseId,
            )
        ) {
            is LiveTurnConfirmResult.Confirmed, is LiveTurnConfirmResult.AlreadyIssued -> Unit
            is LiveTurnConfirmResult.Corrupted -> throw TurnCompanionCorruptedException(agentId, confirmed.reason)
            LiveTurnConfirmResult.NotFound, is LiveTurnConfirmResult.Rejected -> throw TurnOwnershipLost(leaseId)
        }
    }

    override suspend fun installCancellationHandoff(
        turnClock: TurnClock,
        leaseId: TurnLeaseId,
        reason: TurnStopReason,
    ) {
        val status = storage.currentTurnHandoffStatus()
        if (status.turnClock != turnClock) throw TurnOwnershipLost(leaseId)
        when (
            val confirmed = turnStore.confirmLiveTurnIssued(
                agentId = agentId,
                pg = CommittedPgTurn(
                    turnClock = turnClock,
                    turnOpen = status.turnOpen,
                    cancellingHandoffPending = status.cancellingHandoffPending,
                ),
                expectedLeaseId = leaseId,
            )
        ) {
            is LiveTurnConfirmResult.Confirmed, is LiveTurnConfirmResult.AlreadyIssued -> Unit
            is LiveTurnConfirmResult.Corrupted -> throw TurnCompanionCorruptedException(agentId, confirmed.reason)
            LiveTurnConfirmResult.NotFound, is LiveTurnConfirmResult.Rejected -> throw TurnOwnershipLost(leaseId)
        }
    }

    override suspend fun confirmCancellationDebtCleared(
        turnClock: TurnClock,
        proof: TurnCancellationSettlementProof,
    ): Boolean {
        if (proof is TurnCancellationSettlementProof.Unproven) return false
        val status = storage.currentTurnHandoffStatus()
        if (status.isHandoffClearedFor(turnClock)) return true
        val leaseId = leaseContext.requireLeaseId()
        val live = (turnStore.getTurnState(agentId) as? TurnState.Active)
            ?.takeIf { it.leaseId == leaseId && it.turnClock == turnClock && it.phase is TurnPhase.Cancelling }
            ?: throw TurnOwnershipLost(leaseId)
        val nonWrite = storage.settleCancellingHandoffByEvidence(
            turnClock = turnClock,
            verifyLease = { verifyCancellingLeaseSync(turnStore, agentId, leaseId, turnClock) },
            successLowerBoundFor = { rc -> live.workBoundary?.successLowerBoundForRevertClock(rc) },
        )
        return nonWrite.allowsStopSettledRelease
    }
}

/**
 * Bind resources on the execution coroutine, not the request or wakeup that opened storage.
 * [activeOwner] returns null for absent agents and owners being removed; lookup failures propagate.
 */
public fun ownerBoundAgentRuntimeFactory(
    activeOwner: suspend (AgentId) -> UserContext?,
    build: suspend (
        owner: UserContext,
        storage: MutableKodexAgentStorage,
        isSubagent: Boolean,
        loadAgentPath: suspend (AgentId) -> List<AgentId>,
        readAgentState: suspend (AgentId) -> AgentState?,
        verifyBeforeStart: suspend () -> Unit,
    ) -> AgentRuntime,
): AgentRuntimeFactory = AgentRuntimeFactory { storage, isSubagent, loadAgentPath, readAgentState ->
    val agentId = checkNotNull(storage.agentId)
    object : AgentRuntime {
        override suspend fun drainControls(onLeaseAcquired: () -> Unit) {
            val owner = activeOwner(agentId) ?: return
            withContext(userContextElement(owner)) {
                val verifyBeforeStart: suspend () -> Unit = {
                    // Building the effective settings and tools can suspend across a removal or role change.
                    val current = activeOwner(agentId) ?: throw TurnOwnerMissingException()
                    if (current != owner) throw RecoverableTurnInterruptionException("Turn owner changed during admission.")
                }
                val runtime = build(owner, storage, isSubagent, loadAgentPath, readAgentState, verifyBeforeStart)
                try {
                    runtime.drainControls(onLeaseAcquired)
                } catch (_: TurnOwnerMissingException) {
                    return@withContext
                }
            }
        }

        override suspend fun settleRetainedCancellingHandoff(
            expectedRetainedLeaseId: TurnLeaseId,
            expectedTurnClock: TurnClock,
            takeover: RetainedCancellingTurnTakeover,
        ): RetainedCancellingHandoffResult {
            require(!expectedRetainedLeaseId.isParkedStopLease()) {
                "Retained cancelling takeover rejects parked-stop leaseId '${expectedRetainedLeaseId.value}'."
            }
            require(expectedTurnClock.value > 0L) {
                "Retained cancelling takeover requires a positive expectedTurnClock, got ${expectedTurnClock.value}."
            }
            currentCoroutineContext().ensureActive()
            val owner = activeOwner(agentId) ?: return RetainedCancellingHandoffResult.OwnerUnavailable
            return withContext(userContextElement(owner)) {
                val verifyBeforeStart: suspend () -> Unit = {
                    // Building the effective settings and tools can suspend across a removal or role change.
                    val current = activeOwner(agentId) ?: throw TurnOwnerMissingException()
                    if (current != owner) throw RecoverableTurnInterruptionException("Turn owner changed during admission.")
                }
                val runtime = build(owner, storage, isSubagent, loadAgentPath, readAgentState, verifyBeforeStart)
                try {
                    runtime.settleRetainedCancellingHandoff(
                        expectedRetainedLeaseId = expectedRetainedLeaseId,
                        expectedTurnClock = expectedTurnClock,
                        takeover = takeover,
                    )
                } catch (_: TurnOwnerMissingException) {
                    RetainedCancellingHandoffResult.OwnerUnavailable
                }
            }
        }
    }
}

/** Creates a disposable runtime over durable storage. Terminal handles and ACP bridges belong to the host. */
public fun buildMasterAgentRuntime(
    storage: MutableKodexAgentStorage,
    dependencies: KodexAgentDependencies,
    turnStore: TurnStore = checkNotNull(dependencies.turnStore),
    recoverInterruptedTurns: Boolean = false,
    executionReconfigureHooks: ExecutionReconfigureHooks,
    isSubagent: Boolean = false,
    turnStreamSink: TurnStreamSink? = null,
    turnNotificationCallbacks: TurnNotificationCallbacks? = null,
    timeSource: TimeSource = TimeSource.Monotonic,
    wakeupConditionalStart: Boolean = false,
    verifyBeforeStart: suspend () -> Unit,
): AgentRuntime {
    val agentId = checkNotNull(storage.agentId) { "MasterAgentRuntime requires a non-null AgentId." }
    val invocationId = Uuid.random().toString()
    val fixedTools = storage.fixedTools(dependencies, invocationId)
    val leaseContext = TurnLeaseContext(agentId, turnStore)
    val controlState = leaseContext.asControlStateAccess(storage, dependencies.llm.admission)
    val workspace = dependencies.workspaceMount?.let { mountProvider ->
        TurnWorkspace(controlState.observeControlSignals(), mountProvider, timeSource)
    }
    val workspaceContext = WorkspaceContextSourceFactory(
        agentId = agentId,
        dependencies = dependencies,
        workspace = workspace,
        currentFrontier = { storage.executionBoundary().frontier },
    )

    lateinit var controlLayer: ControlLayer
    lateinit var toolAndAwaitLayer: ToolAndAwaitLayer

    val providerAuthority = object : ProviderAuthority {
        override suspend fun requireSend(input: ModelInput) {
            leaseContext.verifyOwnership()
            if (storage.executionBoundary() != input.boundary) throw PositionChanged()
            val scope = activePreemptionScope(controlLayer.view)
            if (controlLayer.view.isPreempted(scope)) throw PositionChanged()
        }

        override suspend fun requireAcpMutation(input: ModelInput, externalSessionId: String, commandId: String?) {
            leaseContext.verifyOwnership()
            val expectedCursor = input.acpCursor?.takeIf { it.externalSessionId == externalSessionId }
                ?: return
            val preReclaim = commandId?.let { cmdId ->
                val compact = controlLayer.view.activeSlice()?.owner?.controlOrNull as? TurnControl.Compact
                val intent = compact?.takeIf { it.commandId == cmdId }?.resumeIntent()
                    ?: throw RecoverableTurnInterruptionException("Missing active manual compaction intent for ACP pre-reclaim ($cmdId).")
                ManualCompactionPreReclaimSource(cmdId, intent)
            }
            controlLayer.view.withProtectedWrite {
                storage.takeAcpCursorIfAt(input.boundary, expectedCursor, leaseContext.requireLeaseId().value, preReclaim)
            }
        }

        override suspend fun inspectAcpQuestions(expected: ExecutionBoundary?, cursor: AcpSessionCursor): AcpQuestionObligations {
            val boundary = expected ?: storage.executionBoundary()
            return storage.readAcpQuestions(boundary, cursor)
        }

        override suspend fun createAcpNativeAsk(
            questions: RequestUserInputArgs,
            source: AskUserSource.AcpNative,
            fence: AcpNativeAskDispatchFence,
        ): AskUserCreation = controlLayer.view.withProtectedWrite {
            storage.createAskUser(
                questions = questions,
                timestamp = dependencies.clock.now(),
                deliveryMode = AskUserDeliveryMode.SteerTurn,
                expectedRevertClock = fence.revertClock,
                source = source,
                acpDispatchFence = fence,
            )
        }

        override suspend fun withdrawPendingAcpNativeAsks(fence: AcpNativeAskDispatchFence): Boolean =
            controlLayer.view.withProtectedWrite {
                storage.withdrawPendingAcpNativeAsksIfOwned(fence)
            }

        override fun observePreemptingControls(): Flow<Unit> =
            controlState.observeControlSignals().map { _ -> }

        override suspend fun hasValidPreemptingControl(): Boolean =
            controlLayer.view.isPreempted(activePreemptionScope(controlLayer.view))

        override suspend fun holdsTurnLease(): Boolean = try {
            leaseContext.verifyOwnership()
            true
        } catch (_: Throwable) {
            false
        }
    }

    val turn = dependencies.llm.openTurn(agentId, fixedTools.specs, providerAuthority)
    val planner = dependencies.llm.windowPlanner(fixedTools.specs)
    val previewScope = samplingPreviewScope(
        agentId = agentId,
        store = turnStore,
        storage = storage,
        turnStreamSink = turnStreamSink,
        timeSource = timeSource,
    )

    val samplingState = object : SamplingStateAccess {
        override val storage: MutableKodexAgentStorage get() = storage
        override val prefix: AgentContextPrefixSource get() = workspaceContext.prefixSource
        override fun createWorkspacePrefix(): AgentContextPrefixSource = workspaceContext.workspacePrefix(waitForConnection = true)
        override suspend fun verifyOwnership(): TurnLeaseId = leaseContext.verifyOwnership()
        override suspend fun verifyBinding(position: DurablePosition, settings: KodexAgentSettings): Boolean =
            leaseContext.matchesOpeningBinding(position, settings)
        override suspend fun isPreempted(): Boolean = controlLayer.view.isPreempted(ControlPreemptionScope.Sampling)
        override suspend fun <T> withProtectedWrite(block: suspend () -> T): T = controlLayer.view.withProtectedWrite(block)
        override suspend fun onCommitted(write: ExecutionWrite, commitIndex: Long) {
            turnStore.publishHead(agentId, TimelineHead(write.expected.frontier.revertClock, commitIndex))
        }
    }
    val samplingLayer = LlmSamplingLayer(
        state = samplingState,
        turn = turn,
        advertisedToolNames = advertisedLocalToolNames(fixedTools.specs),
        previewScope = previewScope,
    )
    val retryLayer = RetryLayer(
        state = retryStateAccess(
            storage = storage,
            verifyOwnership = { leaseContext.verifyOwnership() },
            isPreempted = { controlLayer.view.isPreempted(ControlPreemptionScope.Sampling) },
        ),
        sampling = samplingLayer,
    )

    val waiting = WaitingProjection(
        storage = storage,
        spawnTerminalClient = fixedTools.spawnTerminalClient,
        inspectBoundTerminal = dependencies.inspectBoundTerminal,
        currentControls = controlState::readControls,
        clock = dependencies.clock,
        verifyOwnership = { leaseContext.verifyOwnership() },
        timeSource = timeSource,
    )
    val compactionRemote = object : CompactionRemotePort {
        override suspend fun compactResponsesRemoteV2(input: ModelInput, commandId: String?): CompactionPoint? =
            turn.compactWindowOnce(input, commandId)

        override suspend fun compactAcpNative(
            input: ModelInput,
            commandId: String,
            resumeIntent: ResumeIntent,
        ): AcpNativeCompactionOutcome = when (val outcome = turn.compactNativeAcpOnce(input, commandId)) {
            is NativeAcpCompactionResult.RetainedCursor -> AcpNativeCompactionOutcome.RetainedCursor(outcome.cursor, outcome.usageTokens)
            NativeAcpCompactionResult.Unsupported -> AcpNativeCompactionOutcome.Unsupported
            NativeAcpCompactionResult.NotAttempted -> AcpNativeCompactionOutcome.NotAttempted
            NativeAcpCompactionResult.Unconfirmed -> AcpNativeCompactionOutcome.Unconfirmed
        }
    }
    val compactionLayer = CompactionLayer(
        state = controlState.asCompactionStateAccess(
            prefixSource = workspaceContext.prefixSource,
            workspacePrefixFactory = { workspaceContext.workspacePrefix(waitForConnection = false) },
        ),
        controlView = object : ControlView {
            override val lastObservedVersion: Long? get() = controlLayer.view.lastObservedVersion
            override fun currentProjection() = controlLayer.view.currentProjection()
            override fun activeSlice() = controlLayer.view.activeSlice()
            override suspend fun checkPreemption(scope: ControlPreemptionScope) = controlLayer.view.checkPreemption(scope)
            override suspend fun <T> withProtectedWrite(block: suspend () -> T): T = controlLayer.view.withProtectedWrite(block)
        },
        waiting = waiting,
        turn = turn,
        planner = planner,
        remote = compactionRemote,
        inner = retryLayer,
        clock = dependencies.clock,
    )

    val toolState = controlState.asToolAndAwaitStateAccess()
    val controlViewProxy = object : ControlView {
        override val lastObservedVersion: Long? get() = controlLayer.view.lastObservedVersion
        override fun currentProjection() = controlLayer.view.currentProjection()
        override fun activeSlice() = controlLayer.view.activeSlice()
        override suspend fun checkPreemption(scope: ControlPreemptionScope) = controlLayer.view.checkPreemption(scope)
        override suspend fun <T> withProtectedWrite(block: suspend () -> T): T = controlLayer.view.withProtectedWrite(block)
    }
    val toolDispatcher = KodexToolRuntime(
        state = toolState,
        controlView = controlViewProxy,
        tools = fixedTools.tools,
        spawnTerminalClient = fixedTools.spawnTerminalClient,
        clock = dependencies.clock,
        logger = masterRuntimeLogger,
        workspace = workspace,
        observeYield = { controlState.observeControlSignals().map { _ -> } },
    )
    toolAndAwaitLayer = ToolAndAwaitLayer(
        state = toolState,
        controlView = controlViewProxy,
        waiting = waiting,
        spawnTerminalClient = fixedTools.spawnTerminalClient,
        toolDispatcher = toolDispatcher,
        compaction = compactionLayer,
        clock = dependencies.clock,
        timeSource = timeSource,
    )

    val controlExternal = object : ControlExternalPorts {
        override suspend fun retireBridgeFallback() = dependencies.llm.retire(agentId)
        override suspend fun awaitAcpEnvironmentOnline(owner: ControlEntryRef, position: DurablePosition): Boolean {
            val settings = position.settings ?: return false
            return dependencies.llm.awaitAcpEnvironmentOnline(
                agentId = agentId,
                settings = settings,
                verifyAuthority = { leaseContext.verifyOwnership() },
                currentControlsVersion = { controlState.readControls().version },
                observeControlsVersion = controlState::observeControlSignals,
                baselineControlsVersion = owner.version,
                observeDirectoryChanges = { workspace?.mount()?.changes(settings.cwd.environmentId) ?: emptyFlow() },
            )
        }
        override suspend fun failRejectedWithPending(
            owner: ControlEntryRef,
            position: DurablePosition,
            rejection: RejectedControl,
            sourceEventId: String?,
        ): RejectedControlFailureOutcome =
            toolAndAwaitLayer.failRejectedControlWithPending(owner, position, rejection, sourceEventId)
    }
    val controlCommands = storageControlCommandOps(controlState, executionReconfigureHooks, controlExternal)
    controlLayer = ControlLayer(controlState, controlCommands, toolAndAwaitLayer, dependencies.clock)

    val leaseSettlementPort = toolAndAwaitLayer.asLeaseSettlementPort(leaseContext.asLeaseSettlementGuard())
    val companionBridge = StorageTurnCompanionBridge(agentId, storage, turnStore, leaseContext)
    val leaseLayer = LeaseAndLifecycleLayer(
        leaseContext = leaseContext,
        storage = storage,
        controlView = controlLayer.view,
        settlement = leaseSettlementPort,
        companion = companionBridge,
        inner = RuntimeLayer {
            val before = storage.executionBoundary()
            controlLayer.resume()
            val after = storage.executionBoundary()
            val lease = leaseContext.currentLeaseIdOrNull
            if (lease != null && after.frontier.turnClock.value > 0L && after.head != before.head) {
                revokeOwnedSealedStreamBestEffort(turnStore, agentId, lease, after.frontier.revertClock, after.frontier.turnClock)
            }
        },
        recoverInterruptedTurns = recoverInterruptedTurns,
        wakeupConditionalStart = wakeupConditionalStart,
        turnStreamSink = turnStreamSink,
        turnNotificationCallbacks = turnNotificationCallbacks,
        timeSource = timeSource,
        verifyBeforeStart = verifyBeforeStart,
    )

    suspend fun readHandoffPositionRetryingDrift(): DurablePosition {
        repeat(MAX_HANDOFF_POSITION_READ_RETRIES) {
            try {
                return recoveryOperation { storage.readDurablePosition() }
            } catch (_: PositionChanged) {
                currentCoroutineContext().ensureActive()
            }
        }
        throw RecoverableTurnInterruptionException("Durable position drifted repeatedly during cancelling handoff for agent=${agentId.value}.")
    }

    suspend fun ackSettledHandoffNotesBestEffort(
        leaseId: TurnLeaseId,
        snapshot: RawControlsSnapshot,
        revertClock: RevertClock,
        ackableIds: Set<String>,
    ) {
        if (ackableIds.isEmpty()) return
        for ((idx, entry) in snapshot.entries.withIndex()) {
            val valid = entry as? QueuedControlEntry.Valid ?: continue
            val note = valid.control as? TurnControl.ProgressNote ?: continue
            if (note.targetRevertClock != revertClock || "control:${note.commandId}" !in ackableIds) continue
            val ref = ControlEntryRef(snapshot.version, idx, valid)
            try {
                var target = ref
                var tries = 0
                while (tries++ < MAX_HANDOFF_NOTE_ACK_RETRIES) {
                    if (turnStore.ackControl(agentId, leaseId, target.rawToken, target.version, target.index)) break
                    target = ref.relocateIn(turnStore.listRawControlsWithVersion(agentId)) ?: break
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                masterRuntimeLogger.warn(failure) {
                    "Best-effort ack settled ProgressNote ${note.commandId} failed for agent=${agentId.value}."
                }
            }
        }
    }

    suspend fun publishHeadBestEffort(head: TimelineHead) {
        try {
            turnStore.publishHead(agentId, head)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            masterRuntimeLogger.warn(failure) { "Best-effort publishHead $head failed for agent=${agentId.value}." }
        }
    }

    suspend fun sealExactClockBestEffort(clock: TurnClock) {
        try {
            var target = storage.executionBoundary()
            var tries = 0
            while (tries++ < MAX_HANDOFF_SEAL_RETRIES) {
                if (target.frontier.turnClock != clock || target.status != TurnStatus.Open) break
                if (storage.sealTurnIfAt(target, TurnStatus.Parked)) {
                    if (storage !is DynamicEventAgentStorage) publishHeadBestEffort(storage.currentHead())
                    break
                }
                target = storage.executionBoundary()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            masterRuntimeLogger.warn(failure) {
                "Best-effort seal PG turn clock=${clock.value} failed for agent=${agentId.value}."
            }
        }
    }

    return object : AgentRuntime {
        override suspend fun drainControls(onLeaseAcquired: () -> Unit) {
            try {
                leaseLayer.drainControls(onLeaseAcquired)
            } finally {
                turn.close()
            }
        }

        override suspend fun settleRetainedCancellingHandoff(
            expectedRetainedLeaseId: TurnLeaseId,
            expectedTurnClock: TurnClock,
            takeover: RetainedCancellingTurnTakeover,
        ): RetainedCancellingHandoffResult {
            require(!expectedRetainedLeaseId.isParkedStopLease()) {
                "Retained cancelling takeover rejects parked-stop leaseId '${expectedRetainedLeaseId.value}'."
            }
            require(expectedTurnClock.value > 0L) {
                "Retained cancelling takeover requires a positive expectedTurnClock, got ${expectedTurnClock.value}."
            }
            currentCoroutineContext().ensureActive()
            try {
                val leaseId = generateTakeoverLeaseId(expectedRetainedLeaseId)
                var verifiedCompletions = 0
                val verifyAndMark: suspend () -> Unit = {
                    verifyBeforeStart()
                    verifiedCompletions++
                }
                val lease = takeover.takeOverRetainedCancellingTurn(
                    agentId = agentId,
                    leaseId = leaseId,
                    expectedRetainedLeaseId = expectedRetainedLeaseId,
                    expectedTurnClock = expectedTurnClock,
                    verifyBeforeStart = verifyAndMark,
                )
                if (lease == null) {
                    check(verifiedCompletions == 1) {
                        "RetainedCancellingTurnTakeover must invoke verifyBeforeStart once before returning null, got $verifiedCompletions."
                    }
                    return RetainedCancellingHandoffResult.NotMatched
                }
                check(verifiedCompletions == 1) {
                    "RetainedCancellingTurnTakeover must invoke verifyBeforeStart once before acquiring a lease, got $verifiedCompletions."
                }
                check(lease.leaseId == leaseId) {
                    "RetainedCancellingTurnTakeover returned leaseId '${lease.leaseId.value}', expected '${leaseId.value}'."
                }
                return withContext(NonCancellable + AcpTurn(agentId, leaseId)) {
                    leaseContext.attach(leaseId)
                    try {
                        withRecoveryLease(lease, timeSource, { turnStore.heartbeatTurn(agentId, leaseId) }) { stopRenewal ->
                            val live = (recoveryOperation { turnStore.getTurnState(agentId) } as? TurnState.Active)
                                ?.takeIf { it.leaseId == leaseId }
                                ?: throw TurnOwnershipLost(leaseId)
                            val cancellation = live.phase as? TurnPhase.Cancelling
                                ?: return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                    turnClock = expectedTurnClock,
                                    detail = "Taken-over lease '${leaseId.value}' is not in Cancelling phase for agent=${agentId.value}.",
                                )
                            if (live.turnClock != expectedTurnClock) {
                                return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                    turnClock = expectedTurnClock,
                                    detail = "Taken-over turnClock=${live.turnClock?.value} disagreed with expectedTurnClock=${expectedTurnClock.value}.",
                                )
                            }
                            val handoffStatus = recoveryOperation { storage.currentTurnHandoffStatus() }
                            if (handoffStatus.turnClock != expectedTurnClock) {
                                return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                    turnClock = expectedTurnClock,
                                    detail = "Durable turnClock=${handoffStatus.turnClock.value} disagreed with expectedTurnClock=${expectedTurnClock.value}.",
                                )
                            }
                            when (
                                val confirmed = recoveryOperation {
                                    turnStore.confirmLiveTurnIssued(
                                        agentId = agentId,
                                        pg = CommittedPgTurn(
                                            turnClock = expectedTurnClock,
                                            turnOpen = handoffStatus.turnOpen,
                                            cancellingHandoffPending = handoffStatus.cancellingHandoffPending,
                                        ),
                                        expectedLeaseId = leaseId,
                                    )
                                }
                            ) {
                                is LiveTurnConfirmResult.Confirmed, is LiveTurnConfirmResult.AlreadyIssued -> Unit
                                is LiveTurnConfirmResult.Corrupted ->
                                    throw TurnCompanionCorruptedException(agentId, confirmed.reason)
                                LiveTurnConfirmResult.NotFound ->
                                    return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                        turnClock = expectedTurnClock,
                                        detail = "Live cancelling turn vanished before companion confirmation for agent=${agentId.value}.",
                                    )
                                is LiveTurnConfirmResult.Rejected ->
                                    return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                        turnClock = expectedTurnClock,
                                        detail = "Companion confirmation rejected (${confirmed.reason}) for agent=${agentId.value}.",
                                    )
                            }
                            val verifyLeaseSync: () -> Unit = {
                                verifyCancellingLeaseSync(turnStore, agentId, leaseId, expectedTurnClock)
                            }
                            val successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex? = { rc ->
                                live.workBoundary?.successLowerBoundForRevertClock(rc)
                            }
                            val snap = recoveryOperation { turnStore.listRawControlsWithVersion(agentId) }
                            val receipt: CancellingHandoffSettlementReceipt = when (
                                val initialEvidence = recoveryOperation {
                                    storage.settleCancellingHandoffByEvidence(
                                        turnClock = expectedTurnClock,
                                        verifyLease = verifyLeaseSync,
                                        successLowerBoundFor = successLowerBoundFor,
                                    )
                                }
                            ) {
                                is CancellingHandoffSettlementReceipt.AlreadySettled,
                                is CancellingHandoffSettlementReceipt.SuccessWon,
                                -> initialEvidence
                                is CancellingHandoffSettlementReceipt.Unconfirmed -> {
                                    if (initialEvidence.actualTurnClock != expectedTurnClock) {
                                        return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                            turnClock = expectedTurnClock,
                                            receipt = initialEvidence,
                                            detail = "Locked durable turnClock=${initialEvidence.actualTurnClock.value} disagreed with expectedTurnClock=${expectedTurnClock.value}.",
                                        )
                                    }
                                    val pos = readHandoffPositionRetryingDrift()
                                    if (pos.boundary.frontier.turnClock != expectedTurnClock) {
                                        return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                            turnClock = expectedTurnClock,
                                            receipt = initialEvidence,
                                            detail = "Durable position turnClock=${pos.boundary.frontier.turnClock.value} disagreed with expectedTurnClock=${expectedTurnClock.value}.",
                                        )
                                    }
                                    val proof = leaseSettlementPort.settleCancellation(
                                        leaseId = leaseId,
                                        turn = live,
                                        position = pos,
                                        snapshot = snap,
                                        reason = cancellation.reason,
                                        handoff = true,
                                    )
                                    when (proof) {
                                        is TurnCancellationSettlementProof.Unproven ->
                                            return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                                turnClock = expectedTurnClock,
                                                receipt = initialEvidence,
                                                detail = proof.detail,
                                            )
                                        is TurnCancellationSettlementProof.Written -> {
                                            val afterStatus = recoveryOperation { storage.currentTurnHandoffStatus() }
                                            if (afterStatus.isHandoffClearedFor(expectedTurnClock)) {
                                                val stored = recoveryOperation {
                                                    storage.getCommitsIn(
                                                        proof.commitIndex..proof.commitIndex,
                                                        expectedRevertClock = afterStatus.revertClock,
                                                    )
                                                }.map { it.commit }
                                                if (stored.isNotEmpty()) {
                                                    CancellingHandoffSettlementReceipt.Written(
                                                        revertClock = afterStatus.revertClock,
                                                        turnClock = expectedTurnClock,
                                                        receipt = FailureBatchReceipt.Written(
                                                            commitIndex = proof.commitIndex,
                                                            commits = stored,
                                                            ackableSourceEventIds = proof.ackableNoteSourceIds,
                                                            cancellingHandoffCleared = true,
                                                        ),
                                                    )
                                                } else {
                                                    CancellingHandoffSettlementReceipt.AlreadySettled(
                                                        revertClock = afterStatus.revertClock,
                                                        turnClock = expectedTurnClock,
                                                        commitIndex = proof.commitIndex,
                                                        ackableSourceEventIds = proof.ackableNoteSourceIds,
                                                    )
                                                }
                                            } else {
                                                when (
                                                    val cleared = recoveryOperation {
                                                        storage.settleCancellingHandoffByEvidence(
                                                            turnClock = expectedTurnClock,
                                                            verifyLease = verifyLeaseSync,
                                                            successLowerBoundFor = successLowerBoundFor,
                                                        )
                                                    }
                                                ) {
                                                    is CancellingHandoffSettlementReceipt.AlreadySettled ->
                                                        cleared.copy(ackableSourceEventIds = proof.ackableNoteSourceIds)
                                                    is CancellingHandoffSettlementReceipt.SuccessWon -> cleared
                                                    is CancellingHandoffSettlementReceipt.Unconfirmed ->
                                                        return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                                            turnClock = expectedTurnClock,
                                                            receipt = cleared,
                                                            detail = "cancelling_handoff_pending remained uncleared after failure batch write.",
                                                        )
                                                }
                                            }
                                        }
                                        is TurnCancellationSettlementProof.AlreadySettled -> {
                                            val afterStatus = recoveryOperation { storage.currentTurnHandoffStatus() }
                                            if (afterStatus.isHandoffClearedFor(expectedTurnClock)) {
                                                CancellingHandoffSettlementReceipt.AlreadySettled(
                                                    revertClock = afterStatus.revertClock,
                                                    turnClock = expectedTurnClock,
                                                    commitIndex = proof.commitIndex,
                                                    ackableSourceEventIds = proof.ackableNoteSourceIds,
                                                )
                                            } else {
                                                when (
                                                    val cleared = recoveryOperation {
                                                        storage.settleCancellingHandoffByEvidence(
                                                            turnClock = expectedTurnClock,
                                                            verifyLease = verifyLeaseSync,
                                                            successLowerBoundFor = successLowerBoundFor,
                                                        )
                                                    }
                                                ) {
                                                    is CancellingHandoffSettlementReceipt.AlreadySettled ->
                                                        cleared.copy(ackableSourceEventIds = proof.ackableNoteSourceIds)
                                                    is CancellingHandoffSettlementReceipt.SuccessWon -> cleared
                                                    is CancellingHandoffSettlementReceipt.Unconfirmed ->
                                                        return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                                            turnClock = expectedTurnClock,
                                                            receipt = cleared,
                                                            detail = "cancelling_handoff_pending remained uncleared after AlreadySettled check.",
                                                        )
                                                }
                                            }
                                        }
                                        TurnCancellationSettlementProof.SuccessWon -> {
                                            when (
                                                val cleared = recoveryOperation {
                                                    storage.settleCancellingHandoffByEvidence(
                                                        turnClock = expectedTurnClock,
                                                        verifyLease = verifyLeaseSync,
                                                        successLowerBoundFor = successLowerBoundFor,
                                                    )
                                                }
                                            ) {
                                                is CancellingHandoffSettlementReceipt.AlreadySettled,
                                                is CancellingHandoffSettlementReceipt.SuccessWon,
                                                -> cleared
                                                is CancellingHandoffSettlementReceipt.Unconfirmed ->
                                                    return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                                        turnClock = expectedTurnClock,
                                                        receipt = cleared,
                                                        detail = "SuccessWon evidence could not confirm cancelling_handoff_pending clearance.",
                                                    )
                                            }
                                        }
                                    }
                                }
                            }

                            when (receipt) {
                                is CancellingHandoffSettlementReceipt.Written -> {
                                    ackSettledHandoffNotesBestEffort(
                                        leaseId = leaseId,
                                        snapshot = snap,
                                        revertClock = receipt.revertClock,
                                        ackableIds = receipt.receipt.ackableSourceEventIds,
                                    )
                                    val cancelled = cancellation.reason == TurnStopReason.Cancelled
                                    val error = TurnError(
                                        commandId = leaseId.value,
                                        kind = if (cancelled) "stop" else "fail_turn",
                                        code = if (cancelled) "CANCELLED" else "EXECUTION_FAILED",
                                        message = cancellation.reason.settlementMessage(),
                                    )
                                    try {
                                        turnStore.publishTurnError(agentId, error)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        masterRuntimeLogger.warn(e) { "Best-effort publishTurnError failed for agent=${agentId.value}." }
                                    }
                                    try {
                                        turnNotificationCallbacks?.onTurnFailed(agentId, leaseId, receipt.revertClock, error)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        masterRuntimeLogger.warn(e) { "Best-effort onTurnFailed failed for agent=${agentId.value}." }
                                    }
                                }
                                is CancellingHandoffSettlementReceipt.AlreadySettled -> {
                                    ackSettledHandoffNotesBestEffort(
                                        leaseId = leaseId,
                                        snapshot = snap,
                                        revertClock = receipt.revertClock,
                                        ackableIds = receipt.ackableSourceEventIds,
                                    )
                                    publishHeadBestEffort(storage.currentHead())
                                }
                                is CancellingHandoffSettlementReceipt.SuccessWon -> {
                                    publishHeadBestEffort(storage.currentHead())
                                }
                                is CancellingHandoffSettlementReceipt.Unconfirmed ->
                                    return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                        turnClock = expectedTurnClock,
                                        receipt = receipt,
                                        detail = "Durable cancelling handoff remained unconfirmed.",
                                    )
                            }

                            stopRenewal()
                            try {
                                turnStore.releaseAndWake(agentId, leaseId, stopSettled = true)
                            } catch (failedRelease: TurnInvalidException) {
                                return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                    turnClock = expectedTurnClock,
                                    detail = "Redis releaseAndWake(stopSettled=true) rejected lease: ${failedRelease.message ?: "TurnInvalidException"}",
                                )
                            } catch (failedRelease: TurnCancellingException) {
                                return@withRecoveryLease RetainedCancellingHandoffResult.Unconfirmed(
                                    turnClock = expectedTurnClock,
                                    detail = "Redis releaseAndWake(stopSettled=true) rejected cancelling state: ${failedRelease.message ?: "TurnCancellingException"}",
                                )
                            }
                            sealExactClockBestEffort(expectedTurnClock)
                            RetainedCancellingHandoffResult.Settled(
                                turnClock = expectedTurnClock,
                                leaseId = leaseId,
                                receipt = receipt,
                            )
                        }
                    } finally {
                        leaseContext.clear()
                    }
                }
            } finally {
                turn.close()
            }
        }
    }
}

private fun verifyCancellingLeaseSync(
    turnStore: TurnStore,
    agentId: AgentId,
    leaseId: TurnLeaseId,
    expectedTurnClock: TurnClock,
) {
    val live = runBlocking {
        withTimeout(SYNC_CANCELLING_LEASE_TIMEOUT_MS) { turnStore.getTurnState(agentId) }
    } as? TurnState.Active
    if (live?.leaseId != leaseId || live.turnClock != expectedTurnClock || live.phase !is TurnPhase.Cancelling) {
        throw TurnOwnershipLost(leaseId)
    }
}

private fun TurnWorkBoundary.successLowerBoundForRevertClock(currentRevertClock: RevertClock): MainTrackCommitIndex? =
    when {
        currentRevertClock == revertClock -> mainTrackIndex
        revertClock.value < Long.MAX_VALUE && currentRevertClock.value == revertClock.value + 1L -> revertedHeadIndex
        else -> null
    }

private fun generateTakeoverLeaseId(excluded: TurnLeaseId): TurnLeaseId {
    while (true) {
        val candidate = TurnLeaseId(Uuid.random().toString())
        if (candidate != excluded && !candidate.isParkedStopLease()) return candidate
    }
}

private fun activePreemptionScope(view: ControlView): ControlPreemptionScope =
    view.activeSlice()?.owner?.let(ControlPreemptionScope::ControlExecution) ?: ControlPreemptionScope.Sampling
