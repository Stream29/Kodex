package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.provider.llm.AcpOutputSealMode
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.RemoteToolWrites
import io.github.stream29.kodex.provider.llm.RequestControl
import io.github.stream29.kodex.provider.llm.RequestWrites
import io.github.stream29.kodex.provider.llm.hasActiveAcpContinuation
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamInitializationUnavailable
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublishResult
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.contract.TurnStreamWriter
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.contract.AcpDispatchReadback
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskCleanupOutcome
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
import io.github.stream29.kodex.agentstorage.contract.BoundPendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.BuiltinAwaitBatchSettlementResult
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.FailureBatchInput
import io.github.stream29.kodex.agentstorage.contract.FailureBatchReceipt
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionCommitResult
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionFollowup
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionPendingFence
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionWriteOutcome
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TerminalAwaitTransition
import io.github.stream29.kodex.agentstorage.contract.compactionReceipt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnStreamRenewalResult
import io.github.stream29.kodex.agentturn.contract.TurnStreamSealResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val turnOwnerLogger = KotlinLogging.logger {}
private val inMemoryTerminalRefClocks = ConcurrentHashMap<AgentId, AtomicLong>()

// A malformed entry is a FIFO barrier until the worker isolates it at the head.
internal val RawControlsSnapshot.commands: List<TurnControl>
    get() = buildList {
        for (entry in entries) add((entry as? QueuedControlEntry.Valid)?.control ?: break)
    }

internal enum class ExactAckOutcome {
    ConfirmedRemoved,
    NotFound,
}

internal class ControlsMirror(
    private val store: TurnStore,
    private val agentId: AgentId,
    private val leaseId: TurnLeaseId,
) {
    private val snapshots = MutableStateFlow<RawControlsSnapshot?>(null)
    val changes = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    suspend fun refresh(): RawControlsSnapshot {
        val snapshot = store.listRawControlsWithVersion(agentId)
        snapshots.update { current -> if (current == null || snapshot.version >= current.version) snapshot else current }
        return checkNotNull(snapshots.value)
    }

    suspend fun observe() {
        store.subscribeControls(agentId).collect {
            if (it.version != snapshots.value?.version) refresh()
            changes.tryEmit(Unit) // Re-arming a paused wait can wake us without changing Q.
        }
    }

    fun current(): RawControlsSnapshot = checkNotNull(snapshots.value)

    fun currentOrNull(): RawControlsSnapshot? = snapshots.value

    fun observeVersion(): Flow<Long> = snapshots.mapNotNull { it?.version }.distinctUntilChanged()

    suspend fun ackControl(
        rawToken: String,
        expectedVersion: Long? = null,
        expectedIndex: Int? = null,
        refreshOnSuccess: Boolean = true,
    ): Boolean {
        val acked = store.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex)
        if (!acked || refreshOnSuccess) refresh()
        return acked
    }

    suspend fun isolateCorrupted(entry: QueuedControlEntry.Corrupted, version: Long, index: Int): Boolean {
        turnOwnerLogger.warn { "Isolating malformed control: ${entry.errorMessage}" }
        return ackControl(entry.rawToken, version, index)
    }

    suspend fun ackExact(
        entry: QueuedControlEntry.Valid,
        version: Long,
        refreshOnSuccess: Boolean = true,
        verifyRetry: suspend () -> Unit,
    ): ExactAckOutcome {
        var expectedVersion = version
        var index = entry.index
        repeat(8) {
            if (ackControl(entry.rawToken, expectedVersion, index, refreshOnSuccess)) return ExactAckOutcome.ConfirmedRemoved
            val latest = current() // A CAS miss always refreshes the mirror.
            val match = latest.entries.firstOrNull {
                it is QueuedControlEntry.Valid && it.rawToken == entry.rawToken &&
                    it.control == entry.control
            } ?: return ExactAckOutcome.NotFound
            verifyRetry()
            expectedVersion = latest.version
            index = match.index
        }
        throw RecoverableTurnInterruptionException(
            "Queue kept changing while acknowledging ${entry.control.commandId}; retaining exact wrapper for recovery.",
        )
    }
}

internal fun TurnControl.AwaitTimeout.matchesActiveAwait(
    phase: AgentState,
    frontier: MainTrackFrontier,
): Boolean = targetRevertClock == frontier.revertClock && when (val anchor = anchor) {
    is AwaitTimeoutAnchor.Builtin -> phase is AgentState.AwaitPending && phase.events.any { it.callId == anchor.callId }
    is AwaitTimeoutAnchor.Acp -> false
}

private fun PendingAwaitRecord.targetEventIds(): List<String> = when (this) {
    is PendingAwait -> arguments.eventIds.orEmpty()
    is PendingSpawnTerminalAwait -> listOf(DynamicEventId.Exited(terminalId).encode())
}

internal fun List<PendingRecord>.hasActiveBuiltinAwaitFor(eventId: String): Boolean =
    any { record -> record is PendingAwaitRecord && !record.hasImmediateOutcome && eventId in record.targetEventIds() }

internal fun TurnControl.Steer.pureListenerObservedEventIdOrNull(self: AgentId): String? {
    if (ownerAgentId == self) return null
    val observed = events.singleOrNull() as? Work.Event.DynamicEventObserved ?: return null
    return observed.eventId
}

internal suspend fun KodexAgentStorage.isValidPendingManualCompact(
    command: TurnControl.Compact,
    frontier: MainTrackFrontier,
): Boolean {
    if (command.targetRevertClock != null && command.targetRevertClock != frontier.revertClock) return false
    val self = agentId
    if (self != null && getManualCompactionReceipt(self, command.commandId) != null) return false
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) return false
    val legacy = compactionReceipt(command.commandId, head)
    return legacy.terminal == null && !legacy.sourceOccupied
}

internal suspend fun KodexAgentStorage.hasValidPreemptingHead(
    commands: List<TurnControl>, frontier: MainTrackFrontier,
    admission: ExecutionAdmission,
): Boolean {
    val ids = commands.filterIsInstance<TurnControl.Steer>().mapNotNullTo(mutableSetOf()) { it.sourceEventId }
    val committed = if (ids.isEmpty()) emptySet() else findCommittedSourceEventIds(ids, frontier.revertClock)
    var behindResumeBarrier = false
    for (command in commands) {
        if (command.targetRevertClock != null && command.targetRevertClock != frontier.revertClock) continue
        when (command) {
            is TurnControl.ProgressNote, is TurnControl.AwaitTimeout -> continue
            is TurnControl.Resume -> {
                behindResumeBarrier = true
                continue
            }
            is TurnControl.Compact -> {
                // Valid manual Compact may penetrate a Resume barrier solely to request yielding
                // (never grants early execution or ACK, and never jumps ahead of an earlier Revert).
                if (isValidPendingManualCompact(command, frontier)) return true
                continue
            }
            is TurnControl.Steer -> {
                if (behindResumeBarrier) continue
                if (command.sourceEventId in committed) continue
                val self = agentId
                if (self != null) {
                    val observedEventId = command.pureListenerObservedEventIdOrNull(self)
                    if (observedEventId != null &&
                        !getPendingToolsAtOrNull(frontier.mainTrackIndex).orEmpty().hasActiveBuiltinAwaitFor(observedEventId)
                    ) {
                        continue
                    }
                }
                val events = liveSubagentAskSteer(command).events
                val refs = events.terminalExitCandidateRefs()
                val absorbed = findAbsorbedTerminalRefs(frontier.revertClock, frontier.mainTrackIndex, refs)
                if (events.any { it !is StableScriptRunExitedEvent || it.terminalId !in absorbed }) return true
            }
            is TurnControl.ReconfigureExecution -> {
                if (behindResumeBarrier) continue
                val current = getSettingsAtOrNull(frontier.mainTrackIndex) ?: return true
                if (!admission.isUnchangedForSampling(current, command.intent)) return true
            }
            is TurnControl.Revert -> {
                if (behindResumeBarrier) continue
                return true
            }
        }
    }
    return false
}

internal suspend fun KodexAgentStorage.liveSubagentAskSteer(command: TurnControl.Steer): TurnControl.Steer {
    if (command.events.none { it is StableSubagentAskEvent }) return command
    val dynamic = this as? DynamicEventAgentStorage
    return command.copy(events = command.events.filter { event ->
        event !is StableSubagentAskEvent || dynamic?.isPendingSubagentAsk(event) == true
    })
}

internal class TurnOwnershipLost private constructor(
    message: String,
    val lostLeaseId: TurnLeaseId?,
) : CancellationException(message) {
    constructor() : this(null)
    constructor(lostLeaseId: TurnLeaseId?) : this("Turn no longer owns its lease.", lostLeaseId)
    constructor(lateMs: Long, callMs: Long) : this("Turn no longer owns its lease. (lateMs=$lateMs callMs=$callMs)", null)
}
internal class TurnStopRequested : CancellationException("Turn is cancelling.")

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal class TurnOwner(
    private val mutableStorage: MutableKodexAgentStorage,
    private val store: TurnStore,
    private val agentId: AgentId,
    private val leaseId: TurnLeaseId,
    initial: MainTrackFrontier,
    private val job: Job,
    val controls: ControlsMirror,
    private val clock: Clock,
    private val turnStreamSink: TurnStreamSink?,
    private val turnNotificationCallbacks: TurnNotificationCallbacks? = null,
    private val isSubagent: Boolean = false,
    private val admission: ExecutionAdmission,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val leaseTtlMs: Long = 5_000L,
) : RequestWrites, RequestControl, RemoteToolWrites {
    override val storage: KodexAgentStorage get() = mutableStorage
    private val writes = Mutex()
    @Volatile
    private var revertClock = initial.revertClock
    private var activeOutput: OutputScope? = null
    @Volatile
    private var writer: TurnStreamWriter? = null
    @Volatile
    private var commitSource: Pair<String, (AgentCommit) -> Boolean>? = null
    @Volatile
    private var acpCommitSealMode: AcpOutputSealMode = AcpOutputSealMode.None
    val turnClock = initial.turnClock

    private suspend fun ownState(): TurnState.Active {
        currentCoroutineContext().ensureActive()
        job.ensureActive()
        val active = ownedLease()
        if (active.phase is TurnPhase.Cancelling) throw TurnStopRequested()
        return active
    }

    private fun TurnState.Active.matchesLease(): Boolean =
        leaseId == this@TurnOwner.leaseId && turnClock == this@TurnOwner.turnClock

    private suspend fun ownedLeaseOrNull(): TurnState.Active? =
        (store.getTurnState(agentId) as? TurnState.Active)?.takeIf { it.matchesLease() }

    private suspend fun ownedLease(): TurnState.Active = ownedLeaseOrNull() ?: throw TurnOwnershipLost(leaseId)

    override suspend fun holdsTurnLease(): Boolean = ownedLeaseOrNull() != null

    private fun Exception.confirmsWriteRevocation(): Boolean =
        !job.isActive || this is TurnStopRequested || this is TurnOwnershipLost && lostLeaseId == leaseId

    override suspend fun isTurnWriteRevoked(cause: Exception): Boolean {
        if (cause.confirmsWriteRevocation()) return true
        try {
            ownState()
        } catch (failure: Exception) {
            if (failure.confirmsWriteRevocation()) return true
            throw failure
        }
        return !job.isActive
    }

    override suspend fun requireActiveTurn() {
        ownState()
    }

    override suspend fun currentFrontier(): MainTrackFrontier = writes.withLock { ownedFrontier() }

    private suspend fun publishRecoveredTerminalHead() {
        ownedLease()
        val head = mutableStorage.currentHead()
        if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
        store.publishHead(agentId, head)
    }

    private suspend fun ownedFrontier(cleanup: Boolean = false): MainTrackFrontier {
        if (cleanup) ownedLease() else ownState()
        val actual = checkedFrontier()
        activeOutput?.reconcileFrontier(actual, allowClearPending = !cleanup)
        return actual
    }

    private suspend fun checkedFrontier(): MainTrackFrontier =
        mutableStorage.currentMainTrackFrontier().also {
            if (it.revertClock != revertClock) {
                val mismatch = RevertClockMismatchException(revertClock, it.revertClock)
                activeOutput?.let { output -> withContext(NonCancellable) { output.retire(primary = mismatch) } }
                throw mismatch
            }
            if (it.turnClock != turnClock) {
                val mismatch = MainTrackFrontierMismatchException(turnClock, null, it)
                activeOutput?.let { output -> withContext(NonCancellable) { output.retire(primary = mismatch) } }
                throw mismatch
            }
        }

    private suspend inline fun <T> runWrite(block: () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        activeOutput?.markAnchorCheckPending()
        throw failure
    }

    private suspend fun reconcileAfterWrite() {
        val output = activeOutput ?: return
        if (!output.hasAnchor) return
        val actual = try {
            mutableStorage.currentMainTrackFrontier()
        } catch (failure: Throwable) {
            output.markAnchorCheckPending()
            if (failure is CancellationException || failure !is Exception) throw failure
            turnOwnerLogger.warn(failure) {
                "Failed to verify main-track frontier after durable write for agent $agentId; deferring check."
            }
            return
        }
        output.reconcileFrontier(actual, allowClearPending = false)
    }

    /** Recovery may finish existing calls, but cannot start a request, bind a terminal or ACK controls. */
    inner class Settlement(
        private val cleanup: Boolean,
        allowStoppedTurn: Boolean = false,
    ) {
        private val writeLeaseId = if (cleanup && allowStoppedTurn) null else leaseId.value
        val storage: KodexAgentStorage get() = this@TurnOwner.storage

        suspend fun currentFrontier() = writes.withLock { ownedFrontier(cleanup) }
        suspend fun terminalControls() = controls.refresh()
        suspend fun publishRecoveredTerminalHead() = this@TurnOwner.publishRecoveredTerminalHead()

        suspend fun awaitTerminal(pending: PendingSpawnTerminal, startedAt: Instant) =
            replacePendingWithTerminalAwait(pending, startedAt, pending.arguments.timeout, cleanup, recovering = true)

        suspend fun settlePending(
            pending: PendingRecord,
            completed: AgentCommit.CompletedTool?,
            trailingCommits: List<AgentCommit> = emptyList(),
        ): Long = settleAt(pending, completed, trailingCommits, null, cleanup, writeLeaseId)

        suspend fun commitFailureBatch(
            expected: MainTrackFrontier,
            commits: List<AgentCommit>,
            sourceEventIds: Map<Int, String>,
        ): FailureBatchReceipt {
            require(commits.lastOrNull() is Completed.Failure)
            require(sourceEventIds[commits.lastIndex] == expected.failureReceipt)
            val batch = FailureBatchInput(
                commits = commits,
                sourceEventIds = sourceEventIds,
                primarySourceEventId = expected.failureReceipt,
            )
            return writes.withLock {
                val actual = ownedFrontier(cleanup)
                if (expected.revertClock != actual.revertClock) {
                    throw RevertClockMismatchException(expected.revertClock, actual.revertClock)
                }
                if (expected.turnClock != actual.turnClock || actual.mainTrackIndex < expected.mainTrackIndex) {
                    throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, actual)
                }
                val receipt = runWrite {
                    mutableStorage.commitFailureBatchIfAt(
                        revertClock = expected.revertClock,
                        turnClock = expected.turnClock,
                        mainTrackIndex = expected.mainTrackIndex,
                        batch = batch,
                        timestamp = clock.now(),
                        expectedLeaseId = writeLeaseId,
                    )
                }
                withContext(NonCancellable) {
                    when (receipt) {
                        is FailureBatchReceipt.AlreadyCommitted -> {
                            reconcileAfterWrite()
                        }
                        is FailureBatchReceipt.Written -> {
                            if (receipt.commits.any { it.commitType !in CommitType.NonMainTrackCommitTypes }) {
                                revokeSealedStreamBestEffort()
                            }
                            reconcileAfterWrite()
                            onCommit(expected.revertClock, receipt.commitIndex, receipt.commits)
                        }
                    }
                    receipt
                }
            }
        }
    }

    override fun observePreemptingControl(): Flow<Unit> =
        controls.changes.filter { controls.currentOrNull()?.entries?.isNotEmpty() == true }

    override suspend fun currentControlsVersion(): Long = controls.refresh().version

    override fun observeControlsVersion(): Flow<Long> = controls.observeVersion()

    override suspend fun hasValidPreemptingControl(): Boolean {
        val snapshot = controls.refresh()
        return mutableStorage.hasValidPreemptingHead(snapshot.commands, currentFrontier(), admission)
    }

    /**
     * Waits up to [delayMs] for a bounded backoff requested by a provider step, waking immediately
     * when a valid preempting control arrives (returns `true`) or cancellation fires.
     */
    suspend fun awaitDelayOrPreempt(delayMs: Long): Boolean {
        if (hasValidPreemptingControl()) return true
        if (delayMs <= 0L) return false
        return coroutineScope {
            val preempted = java.util.concurrent.atomic.AtomicBoolean(false)
            val timer = launch { delay(delayMs) }
            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                observePreemptingControl().first {
                    try {
                        hasValidPreemptingControl()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }
                preempted.set(true)
                timer.cancel()
            }
            try {
                timer.join()
                preempted.get()
            } finally {
                withContext(NonCancellable) {
                    observer.cancelAndJoin()
                    timer.cancelAndJoin()
                }
            }
        }
    }

    suspend fun phase(phase: TurnPhase) {
        val active = ownState()
        if (!store.transitionTurnState(agentId, active, active.copy(phase = phase))) {
            ownState()
            throw TurnOwnershipLost()
        }
    }

    override suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T = withStreamingOutput(openOnEntry = true, block = block)

    override suspend fun <T> withStreamingOutput(
        openOnEntry: Boolean,
        block: suspend ProviderStreamSink.() -> T,
    ): T = coroutineScope {
        val output = OutputScope(this, openOnEntry)
        var primary: Throwable? = null
        var ownsScope = false
        try {
            writes.withLock {
                val current = ownedFrontier()
                check(activeOutput == null) { "A provider output scope is already open." }
                activeOutput = output
                ownsScope = true
                if (openOnEntry) output.open(current)
            }
            output.block()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (ownsScope) {
                withContext(NonCancellable) {
                    writes.withLock {
                        activeOutput = null
                        output.retire(primary)
                    }
                }
            }
        }
    }

    override suspend fun settleRecoveredModelResponse(
        expected: MainTrackFrontier,
        commitIndex: Long,
        hasSealableOutput: Boolean,
    ) {
        withContext(NonCancellable) {
            writes.withLock {
                val active = ownState()
                val actual = checkedFrontier()
                val output = activeOutput
                output?.clearReconcilingCommit()
                val expectedMain = if (hasSealableOutput) commitIndex else expected.mainTrackIndex
                if (expected.revertClock != actual.revertClock ||
                    expected.turnClock != actual.turnClock ||
                    actual.mainTrackIndex != expectedMain
                ) {
                    output?.retire(primary = null)
                    throw MainTrackFrontierMismatchException(expected.turnClock, expectedMain, actual)
                }
                if (active.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                if (output != null) {
                    val shouldSeal = hasSealableOutput && commitIndex > expected.mainTrackIndex
                    output.finalizeTakenWriterLocked(commitIndex, commitIndex, shouldSeal = shouldSeal)
                }
                val committed = mutableStorage.getCommitsIn(
                    commitIndex..commitIndex,
                    expectedRevertClock = expected.revertClock,
                ).map { it.commit }
                onCommit(expected.revertClock, commitIndex, committed)
            }
        }
    }

    override suspend fun discardStreamingOutput() {
        withContext(NonCancellable) {
            writes.withLock {
                activeOutput?.discardSegmentLocked()
            }
        }
    }

    override suspend fun <T> withAcpCommitSeal(
        mode: AcpOutputSealMode,
        block: suspend () -> T,
    ): T {
        val previous = acpCommitSealMode
        acpCommitSealMode = mode
        return try {
            block()
        } finally {
            acpCommitSealMode = previous
        }
    }

    override suspend fun confirmAcpRecoveredSeal(
        expected: MainTrackFrontier,
        commitIndex: Long,
        mode: AcpOutputSealMode,
    ) {
        withContext(NonCancellable) {
            writes.withLock {
                ownState()
                val actual = checkedFrontier()
                val output = activeOutput
                output?.clearReconcilingCommit()
                if (expected.revertClock != actual.revertClock ||
                    expected.turnClock != actual.turnClock ||
                    actual.mainTrackIndex != commitIndex
                ) {
                    output?.abortAcpSealLocked()
                    throw MainTrackFrontierMismatchException(expected.turnClock, commitIndex, actual)
                }
                if (output == null) return@withLock
                when (mode) {
                    AcpOutputSealMode.SealCommitted ->
                        output.armPendingAcpSealLocked(commitIndex, actual)
                    AcpOutputSealMode.DeferReasoning ->
                        output.armDeferredAcpSealLocked(commitIndex, actual)
                    AcpOutputSealMode.SealDeferredHandover ->
                        output.finalizeDeferredAcpHandoverLocked(
                            expectedBefore = expected,
                            afterIndex = commitIndex,
                            isInvalidating = commitIndex > expected.mainTrackIndex,
                        )
                    AcpOutputSealMode.None ->
                        output.abortAcpSealLocked()
                }
            }
        }
    }

    override suspend fun completeAcpOutputSeal(mode: AcpOutputSealMode) {
        withContext(NonCancellable) {
            writes.withLock {
                val output = activeOutput ?: return@withLock
                when (mode) {
                    AcpOutputSealMode.SealCommitted -> output.completePendingAcpSealLocked()
                    AcpOutputSealMode.SealDeferredHandover -> output.completeDeferredAcpHandoverWithoutWriteLocked()
                    AcpOutputSealMode.DeferReasoning -> Unit
                    AcpOutputSealMode.None -> output.abortAcpSealLocked()
                }
            }
        }
    }

    override suspend fun abortAcpOutputSeal() {
        withContext(NonCancellable) {
            writes.withLock {
                activeOutput?.abortAcpSealLocked()
            }
        }
    }

    private suspend fun revokeSealedStreamBestEffort(
        expectedRevertClock: RevertClock? = null,
        expectedTurnClock: io.github.stream29.kodex.agentstorage.contract.TurnClock? = null,
    ) {
        if (turnStreamSink == null) return
        try {
            store.revokeSealedStream(
                agentId = agentId,
                expectedLeaseId = leaseId,
                expectedRevertClock = expectedRevertClock,
                expectedTurnClock = expectedTurnClock,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            turnOwnerLogger.warn(failure) {
                "Failed to revoke sealed display stream for agent $agentId lease $leaseId."
            }
        }
    }

    private inner class LocalWriter(override val stream: TurnStream) : TurnStreamWriter {
        override suspend fun publish(event: AgentStreamEvent) = retryPending()
        override suspend fun retryPending(): TurnStreamPublishResult =
            if (writer === this) TurnStreamPublishResult.NoDelta else TurnStreamPublishResult.FencedRejected
        override suspend fun renew(): TurnStreamRenewalResult = TurnStreamRenewalResult.Unconfirmed()
        override suspend fun close() = Unit
    }

    private enum class PartState { Pending, Started, HistoryOnly, PrefixLost }

    private enum class PublishStep { Stop, Continue, ReportMissing }

    private fun AgentStreamEvent.isSegmentStart(): Boolean =
        this is AgentStreamEvent.MessageStarted ||
            this is AgentStreamEvent.AgentMessageStarted ||
            this is AgentStreamEvent.ReasoningStarted ||
            this is AgentStreamEvent.ToolCallStarted

    private inner class OutputScope(
        private val renewalScope: CoroutineScope,
        private val openOnEntry: Boolean,
    ) : ProviderStreamSink {
        private var part = PartState.Pending
        private var historyOnlyAnchor: MainTrackFrontier? = null
        private var pendingAnchorCheck = false
        private var renewalJob: Job? = null
        private var segmentGeneration: Long = 0L
        private var reconcilingCommit: MainTrackFrontier? = null
        private var pendingAcpSeal: PendingAcpSeal? = null
        private var deferredAcpSeal: PendingAcpSeal? = null

        val hasAnchor: Boolean
            get() = writer != null || historyOnlyAnchor != null

        fun markReconcilingCommit(expected: MainTrackFrontier) {
            if (writer != null) {
                reconcilingCommit = expected
                pendingAnchorCheck = true
            }
        }

        fun clearReconcilingCommit() {
            reconcilingCommit = null
        }

        fun armPendingAcpSealLocked(commitIndex: Long, anchor: MainTrackFrontier) {
            val active = writer ?: return
            pendingAcpSeal = PendingAcpSeal(active, commitIndex, anchor)
            pendingAnchorCheck = false
        }

        fun armDeferredAcpSealLocked(commitIndex: Long, anchor: MainTrackFrontier) {
            val active = writer ?: return
            deferredAcpSeal = PendingAcpSeal(active, commitIndex, anchor)
            pendingAnchorCheck = false
        }

        suspend fun completePendingAcpSealLocked() {
            val pending = pendingAcpSeal ?: return
            pendingAcpSeal = null
            finalizeTakenWriterLocked(
                commitIndex = pending.commitIndex,
                sealedThrough = pending.commitIndex,
                shouldSeal = true,
                taken = pending.handle,
            )
        }

        suspend fun completeDeferredAcpHandoverWithoutWriteLocked() {
            val deferred = deferredAcpSeal ?: return
            deferredAcpSeal = null
            finalizeTakenWriterLocked(
                commitIndex = deferred.commitIndex,
                sealedThrough = deferred.commitIndex,
                shouldSeal = true,
                taken = deferred.handle,
            )
        }

        suspend fun finalizeDeferredAcpHandoverLocked(
            expectedBefore: MainTrackFrontier,
            afterIndex: Long,
            isInvalidating: Boolean,
        ) {
            val deferred = deferredAcpSeal
            deferredAcpSeal = null
            if (deferred != null && deferred.anchor == expectedBefore && writer === deferred.handle) {
                val through = if (isInvalidating && afterIndex > expectedBefore.mainTrackIndex) {
                    afterIndex
                } else {
                    deferred.commitIndex
                }
                finalizeTakenWriterLocked(
                    commitIndex = deferred.commitIndex,
                    sealedThrough = through,
                    shouldSeal = true,
                    taken = deferred.handle,
                )
            } else {
                abortAcpSealLocked()
                if (isInvalidating) revokeSealedStreamBestEffort()
            }
        }

        suspend fun abortAcpSealLocked() {
            pendingAcpSeal = null
            deferredAcpSeal = null
            reconcilingCommit = null
            if (writer != null) {
                retire(primary = null, nextPart = if (part == PartState.PrefixLost) PartState.PrefixLost else PartState.Pending)
            }
        }

        suspend fun discardSegmentLocked() {
            pendingAcpSeal = null
            deferredAcpSeal = null
            reconcilingCommit = null
            if (writer != null) {
                retire(primary = null, nextPart = PartState.Pending)
            } else {
                part = PartState.Pending
                historyOnlyAnchor = null
                pendingAnchorCheck = false
            }
        }

        private fun currentAnchor(): MainTrackFrontier? =
            writer?.stream?.let { MainTrackFrontier(it.revertClock, it.turnClock, it.mainTrackIndex) }
                ?: historyOnlyAnchor

        fun markAnchorCheckPending() {
            if (hasAnchor) pendingAnchorCheck = true
        }

        private fun matchesActiveWriter(handle: TurnStreamWriter, expectedGeneration: Long): Boolean =
            activeOutput === this@OutputScope &&
                writer === handle &&
                segmentGeneration == expectedGeneration &&
                part != PartState.PrefixLost

        private fun abandonMissingLocked(handle: TurnStreamWriter, fromRenewal: Boolean): Boolean {
            val first = part != PartState.PrefixLost
            part = PartState.PrefixLost
            handle.abandonMissing()
            val activeRenewal = renewalJob
            renewalJob = null
            if (!fromRenewal) activeRenewal?.cancel()
            return first
        }

        private suspend fun reportStreamNotRetainedBestEffort(flowId: String) {
            turnOwnerLogger.error {
                "Streaming output not retained for agent $agentId flow $flowId."
            }
            try {
                val delivered = withTimeoutOrNull(2.seconds) {
                    store.publishTurnError(
                        agentId,
                        TurnError(leaseId.value, "stream", "STREAM_CONFLICT", "stream_not_retained"),
                    )
                }
                if (delivered == null) {
                    turnOwnerLogger.warn {
                        "Timed out reporting stream_not_retained for agent $agentId flow $flowId."
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                turnOwnerLogger.warn(failure) {
                    "Failed to report stream_not_retained for agent $agentId flow $flowId."
                }
            }
        }

        private fun startRenewal(
            handle: TurnStreamWriter,
            initialStart: TimeMark,
            expectedGeneration: Long,
        ): Job {
            val intervalMs = (handle.renewalIntervalMs ?: (leaseTtlMs / 3L)).coerceAtLeast(1L)
            return renewalScope.launch {
                var lastStart = initialStart
                while (true) {
                    val elapsedMs = lastStart.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                    val remainingMs = (intervalMs - elapsedMs).coerceAtLeast(0L)
                    if (remainingMs > 0L) delay(remainingMs)
                    currentCoroutineContext().ensureActive()
                    lastStart = timeSource.markNow()
                    val result = try {
                        withTimeoutOrNull(intervalMs) {
                            handle.renew()
                        } ?: TurnStreamRenewalResult.Unconfirmed().also {
                            turnOwnerLogger.warn {
                                "Timed out renewing preview stream for agent $agentId flow ${handle.stream.flowId} after ${intervalMs}ms."
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        turnOwnerLogger.error(failure) {
                            "Stopping preview stream renewal after unrecoverable error for agent $agentId flow ${handle.stream.flowId}."
                        }
                        return@launch
                    }
                    when (result) {
                        TurnStreamRenewalResult.Renewed -> Unit
                        is TurnStreamRenewalResult.Unconfirmed -> {
                            result.cause?.let { cause ->
                                turnOwnerLogger.warn(cause) {
                                    "Failed to confirm preview stream renewal for agent $agentId flow ${handle.stream.flowId}; retrying on next interval."
                                }
                            }
                        }
                        TurnStreamRenewalResult.StreamMissing -> {
                            val shouldReport = writes.withLock {
                                if (!matchesActiveWriter(handle, expectedGeneration)) return@withLock false
                                abandonMissingLocked(handle, fromRenewal = true)
                            }
                            if (shouldReport) {
                                reportStreamNotRetainedBestEffort(handle.stream.flowId)
                            }
                            return@launch
                        }
                        TurnStreamRenewalResult.Cancelling,
                        TurnStreamRenewalResult.FencedRejected,
                        -> {
                            writes.withLock {
                                if (!matchesActiveWriter(handle, expectedGeneration)) return@withLock
                                renewalJob = null
                                val cancellation = if (result == TurnStreamRenewalResult.Cancelling) {
                                    TurnStopRequested()
                                } else {
                                    TurnOwnershipLost()
                                }
                                job.cancel(cancellation)
                            }
                            return@launch
                        }
                    }
                }
            }
        }

        suspend fun reconcileFrontier(actual: MainTrackFrontier, allowClearPending: Boolean) {
            val anchor = currentAnchor() ?: return
            if (actual.revertClock != anchor.revertClock) {
                val mismatch = RevertClockMismatchException(anchor.revertClock, actual.revertClock)
                withContext(NonCancellable) { retire(primary = mismatch) }
                throw mismatch
            }
            if (actual.turnClock != anchor.turnClock || actual.mainTrackIndex < anchor.mainTrackIndex) {
                val mismatch = MainTrackFrontierMismatchException(anchor.turnClock, anchor.mainTrackIndex, actual)
                withContext(NonCancellable) { retire(primary = mismatch) }
                throw mismatch
            }
            if (actual.mainTrackIndex > anchor.mainTrackIndex) {
                if (reconcilingCommit != null) return
                if (pendingAcpSeal?.anchor == actual || deferredAcpSeal?.anchor == actual) {
                    if (allowClearPending) pendingAnchorCheck = false
                    return
                }
                withContext(NonCancellable) {
                    retire(
                        primary = null,
                        nextPart = if (part == PartState.PrefixLost) PartState.PrefixLost else PartState.Pending,
                        retryPhaseClearOnce = true,
                    )
                }
            } else if (allowClearPending) {
                pendingAnchorCheck = false
            }
        }

        override suspend fun emit(event: AgentStreamEvent) {
            emitEvent(event, recovery = null)
        }

        override suspend fun emit(event: AgentStreamEvent, recovery: () -> List<AgentStreamEvent>) {
            emitEvent(event, recovery = recovery)
        }

        private suspend fun emitEvent(
            event: AgentStreamEvent,
            recovery: (() -> List<AgentStreamEvent>)?,
        ) {
            if (event is AgentStreamEvent.ToolStatusChanged || event is AgentStreamEvent.UnknownItem) return
            var missingFlowId: String? = null
            writes.withLock {
                currentCoroutineContext().ensureActive()
                job.ensureActive()
                if (activeOutput !== this@OutputScope) throw TurnOwnershipLost()
                val checked = if (pendingAnchorCheck) {
                    try {
                        ownedFrontier()
                    } catch (failure: Throwable) {
                        withContext(NonCancellable) {
                            retire(
                                primary = failure,
                                nextPart = if (part == PartState.PrefixLost) PartState.PrefixLost else PartState.Pending,
                            )
                        }
                        throw failure
                    }
                } else null
                if (part == PartState.HistoryOnly) return@withLock
                val sealHolder = pendingAcpSeal ?: deferredAcpSeal
                if (sealHolder != null) {
                    if (event == AgentStreamEvent.PartEnded && !sealHolder.partEndedSent && writer === sealHolder.handle) {
                        sealHolder.partEndedSent = true
                        if (sealHolder.handle.publishStreamEvent(event) == PublishStep.ReportMissing) {
                            missingFlowId = sealHolder.handle.stream.flowId
                        }
                    }
                    return@withLock
                }
                val isNewSegmentStart = writer == null && recovery == null && event.isSegmentStart()
                if (part == PartState.PrefixLost && !isNewSegmentStart) return@withLock
                if (!openOnEntry && writer == null && event == AgentStreamEvent.PartEnded) return@withLock
                val isRecovery = writer == null && recovery != null &&
                    (event is AgentStreamEvent.TextDelta || event is AgentStreamEvent.ReasoningDelta)
                // A replacement or delta cannot reconstruct the prefix lost at retirement.
                val nextPart = when {
                    event.isSegmentStart() -> PartState.Started
                    event == AgentStreamEvent.PartEnded -> PartState.Pending
                    part == PartState.Started -> part
                    isRecovery -> PartState.Started
                    else -> return@withLock
                }
                val active = writer ?: open(checked ?: ownedFrontier(), event) ?: return@withLock
                part = nextPart
                val recover = if (isRecovery && turnStreamSink != null) recovery else null
                if (recover != null) {
                    for (recoveryEvent in recover()) {
                        when (active.publishStreamEvent(recoveryEvent)) {
                            PublishStep.Continue -> Unit
                            PublishStep.Stop -> break
                            PublishStep.ReportMissing -> {
                                missingFlowId = active.stream.flowId
                                break
                            }
                        }
                    }
                } else {
                    if (active.publishStreamEvent(event) == PublishStep.ReportMissing) {
                        missingFlowId = active.stream.flowId
                    }
                }
            }
            missingFlowId?.let { reportStreamNotRetainedBestEffort(it) }
        }

        private suspend fun TurnStreamWriter.publishStreamEvent(event: AgentStreamEvent): PublishStep {
            when (val result = publish(event)) {
                TurnStreamPublishResult.NoDelta -> return PublishStep.Stop
                is TurnStreamPublishResult.Appended,
                is TurnStreamPublishResult.DuplicateIdempotent,
                -> return PublishStep.Continue
                TurnStreamPublishResult.FencedRejected -> throw TurnOwnershipLost()
                TurnStreamPublishResult.StreamNotRetained -> {
                    return if (abandonMissingLocked(this, fromRenewal = false)) {
                        PublishStep.ReportMissing
                    } else {
                        PublishStep.Stop
                    }
                }
                is TurnStreamPublishResult.GapOrConflict -> {
                    val anchor = MainTrackFrontier(stream.revertClock, stream.turnClock, stream.mainTrackIndex)
                    turnOwnerLogger.error {
                        "Streaming output gap/conflict for agent $agentId flow ${stream.flowId}: ${result.reason}"
                    }
                    var primary: Throwable? = null
                    try {
                        store.publishTurnError(
                            agentId,
                            TurnError(leaseId.value, "stream", "STREAM_CONFLICT", result.reason),
                        )
                    } catch (failure: Exception) {
                        if (failure is CancellationException) {
                            primary = failure
                            throw failure
                        }
                        turnOwnerLogger.warn(failure) {
                            "Failed to report streaming conflict for agent $agentId."
                        }
                    } catch (error: Throwable) {
                        primary = error
                        throw error
                    } finally {
                        withContext(NonCancellable) {
                            val keepHistoryOnly = activeOutput === this@OutputScope
                            retire(
                                primary = primary,
                                nextPart = if (keepHistoryOnly) PartState.HistoryOnly else PartState.Pending,
                                nextAnchor = if (keepHistoryOnly) anchor else null,
                            )
                        }
                    }
                    return PublishStep.Stop
                }
                is TurnStreamPublishResult.UnknownTransportFailure -> {
                    turnOwnerLogger.warn(result.cause) {
                        "Streaming output transport failure for agent $agentId flow ${stream.flowId}; frozen batch kept for retry."
                    }
                    return PublishStep.Continue
                }
            }
        }

        suspend fun open(frontier: MainTrackFrontier, event: AgentStreamEvent? = null): TurnStreamWriter? {
            val next = TurnStream(frontier.revertClock, frontier.turnClock, Uuid.random().toString(), frontier.mainTrackIndex)
            val openStartedAt = timeSource.markNow()
            val candidate = try {
                turnStreamSink?.openStream(agentId, leaseId, next) ?: LocalWriter(next)
            } catch (failure: TurnStreamInitializationUnavailable) {
                checkedFrontier()
                val phase = ownState().phase
                currentCoroutineContext().ensureActive()
                job.ensureActive()
                if (phase != TurnPhase.RequestLlm()) throw failure
                // A trailing end belongs to the retired generation, not the next part.
                if (event != AgentStreamEvent.PartEnded) {
                    part = PartState.HistoryOnly
                    historyOnlyAnchor = frontier
                }
                turnOwnerLogger.warn(failure) { "Skipping unavailable stream preview for agent $agentId." }
                return null
            }
            try {
                phase(TurnPhase.RequestLlm(candidate.stream))
            } catch (failure: Throwable) {
                withContext(NonCancellable) { candidate.closeAfter(failure) }
                throw failure
            }
            writer = candidate
            val generation = ++segmentGeneration
            historyOnlyAnchor = null
            pendingAnchorCheck = false
            if (turnStreamSink != null && candidate !is LocalWriter) {
                renewalJob = startRenewal(candidate, openStartedAt, generation)
            }
            return candidate
        }

        private suspend fun clearRetiredPhaseLocked(retired: TurnStreamWriter) {
            val live = store.getTurnState(agentId) as? TurnState.Active
            if (live != null && live.leaseId == leaseId && live.turnClock == turnClock &&
                (live.phase as? TurnPhase.RequestLlm)?.stream == retired.stream
            ) {
                try {
                    store.transitionTurnState(agentId, live, live.copy(phase = TurnPhase.RequestLlm()))
                } catch (transitionFailure: Throwable) {
                    if (transitionFailure is CancellationException || transitionFailure !is Exception) {
                        throw transitionFailure
                    }
                    val readBack = try {
                        withTimeoutOrNull(2.seconds) { store.getTurnState(agentId) }
                    } catch (readBackFailure: CancellationException) {
                        throw readBackFailure
                    } catch (readBackFailure: Exception) {
                        transitionFailure.addSuppressed(readBackFailure)
                        null
                    }
                    val activeAfter = readBack as? TurnState.Active
                    if (readBack != null &&
                        (activeAfter?.leaseId != leaseId ||
                            (activeAfter.phase as? TurnPhase.RequestLlm)?.stream != retired.stream)
                    ) {
                        turnOwnerLogger.info {
                            "Active display stream ${retired.stream.flowId} for agent $agentId was no longer current on read-back after retire transition failure."
                        }
                    } else {
                        throw transitionFailure
                    }
                }
            }
        }

        suspend fun finalizeTakenWriterLocked(
            commitIndex: Long,
            sealedThrough: Long,
            shouldSeal: Boolean,
            taken: TurnStreamWriter? = null,
        ) {
            pendingAcpSeal = null
            deferredAcpSeal = null
            reconcilingCommit = null
            part = if (part == PartState.PrefixLost) PartState.PrefixLost else PartState.Pending
            historyOnlyAnchor = null
            pendingAnchorCheck = false
            val activeRenewal = renewalJob
            renewalJob = null
            activeRenewal?.cancel()
            val retired = taken ?: writer ?: return
            if (writer === retired) writer = null
            segmentGeneration++
            if (turnStreamSink == null || retired is LocalWriter || !shouldSeal) {
                try {
                    clearRetiredPhaseLocked(retired)
                } catch (cleanup: Exception) {
                    if (cleanup is CancellationException) throw cleanup
                    turnOwnerLogger.warn(cleanup) {
                        "Failed to retire unsealed display stream after commit for agent $agentId."
                    }
                } finally {
                    retired.closeAfter(null)
                }
                return
            }
            var sealed = false
            var ownershipLost = false
            try {
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live == null || !live.matchesLease()) {
                    ownershipLost = true
                    throw TurnOwnershipLost(leaseId)
                }
                if (live.phase is TurnPhase.Cancelling) {
                    ownershipLost = true
                    throw TurnStopRequested()
                }
                if ((live.phase as? TurnPhase.RequestLlm)?.stream != retired.stream) {
                    turnOwnerLogger.info {
                        "Display stream ${retired.stream.flowId} for agent $agentId was already cleared or replaced before seal."
                    }
                    return
                }
                val nextState = live.copy(phase = TurnPhase.RequestLlm(null))
                var result = retired.seal(live, nextState, commitIndex, sealedThrough)
                if (result is TurnStreamSealResult.Unconfirmed) {
                    result = retired.seal(live, nextState, commitIndex, sealedThrough)
                }
                when (result) {
                    TurnStreamSealResult.Sealed, TurnStreamSealResult.AlreadySealed -> {
                        sealed = true
                    }
                    TurnStreamSealResult.FencedRejected -> {
                        ownershipLost = true
                        val current = store.getTurnState(agentId) as? TurnState.Active
                        if (current?.leaseId == leaseId && current.phase is TurnPhase.Cancelling) {
                            throw TurnStopRequested()
                        }
                        throw TurnOwnershipLost(if (current?.matchesLease() == true) null else leaseId)
                    }
                    TurnStreamSealResult.StreamMissing -> {
                        turnOwnerLogger.warn {
                            "Preview stream ${retired.stream.flowId} for agent $agentId was missing before seal."
                        }
                    }
                    is TurnStreamSealResult.Rejected -> {
                        turnOwnerLogger.warn {
                            "Preview stream ${retired.stream.flowId} for agent $agentId was not sealed: ${result.reason}"
                        }
                    }
                    is TurnStreamSealResult.Unconfirmed -> {
                        turnOwnerLogger.warn(result.cause) {
                            "Could not confirm seal of preview stream ${retired.stream.flowId} for agent $agentId; clearing only if still writable."
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cleanup: Exception) {
                turnOwnerLogger.warn(cleanup) {
                    "Preview stream seal failed for agent $agentId flow ${retired.stream.flowId}; preserving durable commit."
                }
            } finally {
                if (!sealed && !ownershipLost) {
                    try {
                        clearRetiredPhaseLocked(retired)
                    } catch (clearFailure: Exception) {
                        if (clearFailure is CancellationException) throw clearFailure
                        turnOwnerLogger.warn(clearFailure) {
                            "Failed to conditionally clear unsealed display stream ${retired.stream.flowId} for agent $agentId."
                        }
                    }
                }
                retired.closeAfter(null)
            }
        }

        suspend fun retire(
            primary: Throwable?,
            nextPart: PartState = PartState.Pending,
            nextAnchor: MainTrackFrontier? = null,
            retryPhaseClearOnce: Boolean = false,
        ) {
            part = nextPart
            historyOnlyAnchor = nextAnchor
            pendingAnchorCheck = false
            reconcilingCommit = null
            pendingAcpSeal = null
            deferredAcpSeal = null
            val activeRenewal = renewalJob
            renewalJob = null
            activeRenewal?.cancel()
            val retired = writer ?: return
            writer = null
            segmentGeneration++
            var failure = primary
            try {
                try {
                    clearRetiredPhaseLocked(retired)
                } catch (first: Exception) {
                    if (first is CancellationException ||
                        !retryPhaseClearOnce || primary != null || activeOutput !== this
                    ) {
                        throw first
                    }
                    clearRetiredPhaseLocked(retired)
                }
            } catch (cleanup: Throwable) {
                when {
                    primary != null -> if (primary !== cleanup) primary.addSuppressed(cleanup)
                    // A durable commit retires only the segment, leaving this scope open.
                    activeOutput === this && cleanup is Exception && cleanup !is CancellationException -> {
                        turnOwnerLogger.warn(cleanup) {
                            "Failed to retire active display stream after durable commit for agent $agentId."
                        }
                    }
                    else -> {
                        failure = cleanup
                        throw cleanup
                    }
                }
            } finally {
                retired.closeAfter(failure)
            }
        }

        private suspend fun TurnStreamWriter.closeAfter(primary: Throwable?) {
            try {
                close()
            } catch (cleanup: Throwable) {
                if (primary != null) {
                    if (primary !== cleanup) primary.addSuppressed(cleanup)
                } else {
                    if (cleanup is CancellationException || cleanup !is Exception) throw cleanup
                    turnOwnerLogger.warn(cleanup) { "Failed to close display stream for agent $agentId lease $leaseId." }
                }
            }
        }
    }

    private class PendingAcpSeal(
        val handle: TurnStreamWriter,
        val commitIndex: Long,
        val anchor: MainTrackFrontier,
        var partEndedSent: Boolean = false,
    )

    suspend fun <T> withSteerSourceEventId(sourceEventId: String?, block: suspend () -> T): T {
        if (sourceEventId == null) return block()
        return withCommitSource(sourceEventId, { it is AgentCommit.Steerable }, block)
    }

    suspend fun <T> withControlSource(commandId: String, matches: (AgentCommit) -> Boolean = { it is Resume }, block: suspend () -> T): T =
        withCommitSource("control:$commandId", matches, block)

    private suspend fun <T> withCommitSource(
        id: String,
        matches: (AgentCommit) -> Boolean,
        block: suspend () -> T,
    ): T {
        val previous = commitSource
        commitSource = id to matches
        return try {
            block()
        } finally {
            commitSource = previous
        }
    }

    override suspend fun readBackAcpDispatch(
        before: MainTrackFrontier,
        expectedCursor: Continuation.Acp,
    ): AcpDispatchReadback {
        require(before.mainTrackIndex >= 0L) { "Main track index ${before.mainTrackIndex} must be non-negative." }
        return writes.withLock {
            ownState()
            if (before.revertClock != revertClock) {
                throw RevertClockMismatchException(before.revertClock, revertClock)
            }
            if (before.turnClock != turnClock) {
                throw MainTrackFrontierMismatchException(before.turnClock, before.mainTrackIndex, checkedFrontier())
            }
            val result = mutableStorage.readBackAcpDispatch(
                before = before,
                expectedCursor = expectedCursor,
                verifyLease = { runBlocking { withTimeout(2_000) { ownState() } } },
            )
            ownState()
            if (result is AcpDispatchReadback.Unique) {
                if (result.frontier.revertClock != revertClock) {
                    throw RevertClockMismatchException(revertClock, result.frontier.revertClock)
                }
                if (result.frontier.turnClock != turnClock) {
                    throw MainTrackFrontierMismatchException(turnClock, before.mainTrackIndex, result.frontier)
                }
            }
            result
        }
    }

    override suspend fun commit(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long?,
        expectedPending: List<PendingRecord>?,
    ): Long = commitStrict(expected, commits, replayThrough, cleanup = false, expectedPending = expectedPending)

    override suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>?,
        replayThrough: Long?,
    ): Long = commitStrict(expected, commits, replayThrough, cleanup = false, pendingDrafts = pendingDrafts, protectCommit = true)

    suspend fun commitResume(expected: MainTrackFrontier, resume: Resume, sourceId: String?): Long =
        commitStrict(
            expected, listOf(resume), replayThrough = null, cleanup = false,
            explicitSourceEventIds = sourceId?.let { mapOf(0 to it) }.orEmpty(),
        )

    suspend fun commitResumeClearingPause(
        expected: MainTrackFrontier,
        settings: KodexAgentSettings,
        resume: Resume,
        sourceId: String?,
    ): Long =
        commitStrict(
            expected, listOf(settings.copy(pausedThrough = null), resume), replayThrough = null, cleanup = false,
            explicitSourceEventIds = sourceId?.let { mapOf(1 to it) }.orEmpty(),
        )

    suspend fun commitManualCompaction(
        commandId: String,
        targetRevertClock: Long?,
        resumeIntent: ResumeIntent,
        outcome: ManualCompactionWriteOutcome,
        executionFollowup: ManualCompactionFollowup,
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long?,
        sourceEventIds: Map<Int, String> = emptyMap(),
        pendingFence: ManualCompactionPendingFence? = null,
    ): ManualCompactionCommitResult = writes.withLock {
        val actual = ownedFrontier(cleanup = false)
        if (expected.revertClock != actual.revertClock) {
            throw RevertClockMismatchException(expected.revertClock, actual.revertClock)
        }
        if (expected != actual) {
            throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, actual)
        }
        val result = runWrite {
            mutableStorage.commitManualCompactionIfAt(
                commandId = commandId,
                targetRevertClock = targetRevertClock,
                resumeIntent = resumeIntent,
                outcome = outcome,
                executionFollowup = executionFollowup,
                revertClock = expected.revertClock,
                turnClock = expected.turnClock,
                mainTrackIndex = expected.mainTrackIndex,
                commits = commits,
                timestamp = clock.now(),
                replayThrough = replayThrough,
                expectedLeaseId = leaseId.value,
                sourceEventIds = sourceEventIds,
                pendingFence = pendingFence,
            )
        }
        val writtenIndex = result.commitIndex
        if (writtenIndex != null && !result.replayed) {
            withContext(NonCancellable) {
                if (commits.any { it.commitType !in CommitType.NonMainTrackCommitTypes }) {
                    revokeSealedStreamBestEffort()
                }
                reconcileAfterWrite()
                onCommit(expected.revertClock, writtenIndex, commits)
            }
        }
        result
    }

    suspend fun commitProgressNote(command: TurnControl.ProgressNote): Long = writes.withLock {
        persistProgressNoteLocked(command)
    }

    override suspend fun drainDeferredProgressNotes() {
        writes.withLock {
            while (true) {
                val current = ownedFrontier()
                val snapshot = controls.refresh()
                val selected = selectRunnable(snapshot, current.revertClock, ControlSelectionMode.Ready) ?: return
                when (val entry = selected.entry) {
                    is QueuedControlEntry.Corrupted -> controls.isolateCorrupted(entry, snapshot.version, selected.index)
                    is QueuedControlEntry.Valid -> {
                        val note = entry.control as? TurnControl.ProgressNote ?: return
                        if (note.targetRevertClock == current.revertClock) persistProgressNoteLocked(note, current)
                        controls.ackExact(entry, snapshot.version, refreshOnSuccess = false) {}
                    }
                }
            }
        }
    }

    private suspend fun persistProgressNoteLocked(
        command: TurnControl.ProgressNote,
        frontier: MainTrackFrontier? = null,
    ): Long {
        val current = frontier ?: ownedFrontier()
        if (command.targetRevertClock != current.revertClock) {
            throw RevertClockMismatchException(command.targetRevertClock, current.revertClock)
        }
        val commitIndex = mutableStorage.appendProgressNoteIfAt(
            expectedRevertClock = current.revertClock,
            expectedTurnClock = turnClock,
            message = command.message,
            sourceEventId = "control:${command.commandId}",
            timestamp = clock.now(),
            verifyLease = { runBlocking { withTimeout(2_000) { ownState() } } },
        )
        onCommit(current.revertClock, commitIndex, listOf(IndexEvent.NoSteer.ProgressNote(command.message)))
        return commitIndex
    }

    private suspend fun commitStrict(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long?,
        cleanup: Boolean,
        pendingDrafts: List<PendingToolDraft>? = null,
        protectCommit: Boolean = false,
        writeLeaseId: String? = leaseId.value,
        expectedPending: List<PendingRecord>? = null,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): Long {
        require((replayThrough == null && expectedPending == null) || !cleanup) {
            "Settlement does not permit replay-fenced or pending-fenced commits."
        }
        return writes.withLock {
            val actual = ownedFrontier(cleanup)
            if (expected.revertClock != actual.revertClock) {
                throw RevertClockMismatchException(expected.revertClock, actual.revertClock)
            }
            if (expected != actual) {
                throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, actual)
            }
            val sourceEventIds = buildMap {
                putAll(explicitSourceEventIds)
                if (cleanup && commits.lastOrNull()?.commitType == CommitType.CompletedFailure) {
                    putIfAbsent(commits.lastIndex, expected.failureReceipt)
                } else if (isEmpty()) {
                    commitSource?.let { (id, matches) ->
                        commits.indexOfFirst(matches).takeIf { it >= 0 }?.let { put(it, id) }
                    }
                }
            }
            suspend fun persist() = mutableStorage.commitIfAt(
                revertClock = expected.revertClock,
                turnClock = expected.turnClock,
                mainTrackIndex = expected.mainTrackIndex,
                commits = commits,
                timestamp = clock.now(),
                replayThrough = replayThrough,
                expectedLeaseId = writeLeaseId,
                pendingDrafts = pendingDrafts,
                sourceEventIds = sourceEventIds,
                expectedPending = expectedPending,
            )
            // Only a validated model result protects the write itself. Publication is always protected.
            val hasSealableOutput = !pendingDrafts.isNullOrEmpty() ||
                commits.any { it.commitType !in CommitType.NonMainTrackCommitTypes }
            val committed = if (protectCommit) null else runWrite { persist() }
            withContext(NonCancellable) {
                val commitIndex = committed ?: try {
                    runWrite { persist() }
                } catch (failure: Throwable) {
                    if (failure !is CancellationException && failure is Exception) {
                        activeOutput?.markReconcilingCommit(expected)
                    }
                    throw failure
                }
                if (protectCommit) {
                    val shouldSeal = hasSealableOutput && commitIndex > expected.mainTrackIndex
                    activeOutput?.finalizeTakenWriterLocked(
                        commitIndex = commitIndex,
                        sealedThrough = commitIndex,
                        shouldSeal = shouldSeal,
                    )
                } else {
                    if (hasSealableOutput) revokeSealedStreamBestEffort()
                    reconcileAfterWrite()
                }
                onCommit(expected.revertClock, commitIndex, commits)
                commitIndex
            }
        }
    }

    override suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        pendingDrafts: List<PendingToolDraft>?,
    ): Long = writes.withLock {
        val current = ownedFrontier()
        val timestamp = clock.now()
        val mode = acpCommitSealMode
        val hasOutput = commits.any { it is AssistantMessage || it is StableReasoning }
        val isInvalidating = patchSettings != null ||
            !pendingDrafts.isNullOrEmpty() ||
            commits.any { it.commitType !in CommitType.NonMainTrackCommitTypes }
        val index = try {
            when {
                patchSettings != null -> {
                    require(pendingDrafts == null) { "pendingDrafts cannot be combined with patchSettings." }
                    runWrite {
                        mutableStorage.patchSettingsIfAt(
                            expectedRevertClock = current.revertClock,
                            expectedTurnClock = turnClock,
                            trailingCommits = commits,
                            timestamp = timestamp,
                            expectedLeaseId = leaseId.value,
                            transform = patchSettings,
                        )
                    }
                }
                commits.isEmpty() && pendingDrafts == null -> null
                else -> runWrite {
                    mutableStorage.commitIfAt(
                        revertClock = current.revertClock,
                        turnClock = turnClock,
                        mainTrackIndex = null,
                        commits = commits,
                        timestamp = timestamp,
                        expectedLeaseId = leaseId.value,
                        pendingDrafts = pendingDrafts,
                    )
                }
            }
        } catch (failure: Throwable) {
            if (mode != AcpOutputSealMode.None && failure !is CancellationException && failure is Exception) {
                activeOutput?.markReconcilingCommit(current)
            }
            throw failure
        }
        if (index != null) {
            withContext(NonCancellable) {
                val afterFrontier = if (isInvalidating) current.copy(mainTrackIndex = index) else current
                when {
                    mode == AcpOutputSealMode.SealCommitted && hasOutput && isInvalidating &&
                        index > current.mainTrackIndex ->
                        activeOutput?.armPendingAcpSealLocked(index, afterFrontier)
                    mode == AcpOutputSealMode.DeferReasoning && hasOutput && isInvalidating &&
                        index > current.mainTrackIndex ->
                        activeOutput?.armDeferredAcpSealLocked(index, afterFrontier)
                    mode == AcpOutputSealMode.SealDeferredHandover ->
                        activeOutput?.finalizeDeferredAcpHandoverLocked(current, index, isInvalidating)
                    isInvalidating -> {
                        activeOutput?.abortAcpSealLocked()
                        revokeSealedStreamBestEffort()
                        reconcileAfterWrite()
                    }
                    else -> reconcileAfterWrite()
                }
                onCommit(current.revertClock, index, commits)
            }
            index
        } else {
            current.mainTrackIndex
        }
    }

    override suspend fun recordResponsesObservation(observation: StableResponsesObservation) {
        // Stop can already have won. Only this non-main-track record is legal while cancelling.
        val current = writes.withLock { ownedFrontier(cleanup = true) }
        commitStrict(current, listOf(observation), replayThrough = null, cleanup = true)
    }

    override suspend fun addPending(pending: PendingRecord): Long = writes.withLock {
        val current = ownedFrontier()
        runWrite {
            mutableStorage.addPendingIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                pending = pending,
                timestamp = clock.now(),
                expectedLeaseId = leaseId.value,
            )
        }.also {
            revokeSealedStreamBestEffort()
            reconcileAfterWrite()
            notifyLocalWrite()
        }
    }

    override suspend fun settlePending(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Long = settleAt(pending, completed, trailingCommits, patchSettings, cleanup = false)

    private suspend fun settleAt(
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        cleanup: Boolean,
        writeLeaseId: String? = leaseId.value,
    ): Long =
        writes.withLock {
            val current = ownedFrontier(cleanup)
            runWrite {
                mutableStorage.settlePendingIfAt(
                    revertClock = current.revertClock,
                    turnClock = turnClock,
                    pending = pending,
                    completed = completed,
                    timestamp = clock.now(),
                    trailingCommits = trailingCommits,
                    expectedLeaseId = writeLeaseId,
                    patchSettings = patchSettings,
                )
            }.also { commitIndex ->
                revokeSealedStreamBestEffort()
                reconcileAfterWrite()
                onCommit(current.revertClock, commitIndex, listOfNotNull(completed) + trailingCommits)
            }
        }

    suspend fun bindPendingSpawnTerminal(
        expected: MainTrackFrontier,
        pending: PendingSpawnTerminal,
        dispatchTicket: String,
    ): BoundPendingSpawnTerminal = writes.withLock {
        val current = ownedFrontier()
        check(current == expected)
        require(pending.dispatchTicket == null || pending.dispatchTicket == dispatchTicket)
        val now = clock.now()
        val dynamic = mutableStorage as? DynamicEventAgentStorage
        val receipt = if (dynamic != null) {
            dynamic.bindPendingSpawnTerminalIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                expectedLeaseId = leaseId.value,
                pending = pending,
                dispatchTicket = dispatchTicket,
                timestamp = now,
            )
        } else {
            if (pending.terminalId != null && pending.dispatchTicket != null) {
                BoundPendingSpawnTerminal(
                    updatedPending = pending,
                    terminalId = checkNotNull(pending.terminalId),
                    dispatchTicket = checkNotNull(pending.dispatchTicket),
                    commitIndex = null,
                )
            } else {
                val sequence = inMemoryTerminalRefClocks.computeIfAbsent(agentId) { AtomicLong() }
                    .updateAndGet { current -> Math.incrementExact(current) }
                val ref = ScriptRunRef.forAgent(agentId.value, sequence)
                val bound = pending.copy(terminalId = ref, dispatchTicket = dispatchTicket)
                val idx = mutableStorage.replacePendingIfAt(
                    revertClock = current.revertClock,
                    turnClock = turnClock,
                    oldPending = pending,
                    newPending = bound,
                    timestamp = now,
                    expectedLeaseId = leaseId.value,
                )
                notifyLocalWrite()
                BoundPendingSpawnTerminal(bound, ref, dispatchTicket, idx)
            }
        }
        check(receipt.dispatchTicket == dispatchTicket)
        check(receipt.updatedPending == pending.copy(terminalId = receipt.terminalId, dispatchTicket = dispatchTicket))
        val index = receipt.commitIndex
        if (pending.terminalId == null) {
            check(index != null && index > current.mainTrackIndex)
        } else {
            check(index == null && receipt.updatedPending == pending)
        }
        check(ownedFrontier() == current.copy(mainTrackIndex = index ?: current.mainTrackIndex))
        receipt
    }

    suspend fun replacePendingWithTerminalAwait(
        oldPending: PendingSpawnTerminal,
        startedAt: Instant,
        timeoutSeconds: Long,
        cleanup: Boolean = false,
        recovering: Boolean = false,
    ): TerminalAwaitTransition = writes.withLock {
        val current = ownedFrontier(cleanup)
        val now = clock.now()
        val dynamic = mutableStorage as? DynamicEventAgentStorage
        if (dynamic != null) {
            dynamic.replacePendingWithTerminalAwaitIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                expectedLeaseId = leaseId.value,
                oldPending = oldPending,
                startedAt = startedAt,
                timeoutSeconds = timeoutSeconds,
                timestamp = now,
            )
        } else {
            val ref = checkNotNull(oldPending.terminalId)
            val newPending = PendingSpawnTerminalAwait(
                callId = oldPending.callId,
                itemId = oldPending.itemId,
                arguments = oldPending.arguments,
                terminalId = ref,
                startedAt = startedAt,
                timeoutAt = (if (recovering) now else startedAt) + timeoutSeconds.seconds,
            )
            val idx = mutableStorage.replacePendingIfAt(
                revertClock = current.revertClock,
                turnClock = turnClock,
                oldPending = oldPending,
                newPending = newPending,
                timestamp = now,
                expectedLeaseId = leaseId.value,
            )
            notifyLocalWrite()
            TerminalAwaitTransition(idx, newPending)
        }
    }

    suspend fun settleBuiltinAwaitsBatch(
        targets: List<PendingRecord>,
        trailingCommits: List<AgentCommit> = emptyList(),
        trailingSourceEventIds: Map<Int, String> = emptyMap(),
        inboundOccurred: EventOutcome.Occurred? = null,
        buildCompletedCommit: (PendingRecord, EventOutcome?, Instant) -> AgentCommit.CompletedTool,
    ): BuiltinAwaitBatchSettlementResult = writes.withLock {
        val current = ownedFrontier()
        val dynamic = checkNotNull(mutableStorage as? DynamicEventAgentStorage) {
            "settleBuiltinAwaitsBatch requires DynamicEventAgentStorage."
        }
        val result = dynamic.settleBuiltinAwaitsBatchIfAt(
            revertClock = current.revertClock,
            turnClock = turnClock,
            expectedLeaseId = leaseId.value,
            targets = targets,
            trailingCommits = trailingCommits,
            trailingSourceEventIds = trailingSourceEventIds,
            inboundOccurred = inboundOccurred,
            buildCompletedCommit = buildCompletedCommit,
            timestamp = clock.now(),
        )
        withContext(NonCancellable) {
            revokeSealedStreamBestEffort()
            onCommit(current.revertClock, result.commitIndex, trailingCommits)
        }
        result
    }

    private suspend fun onCommit(revertClock: RevertClock, commitIndex: Long, commits: List<AgentCommit>) {
        notifyLocalWrite()
        notifyCallbacks("commit notification") {
            onCommitsCommitted(agentId, leaseId, revertClock, commitIndex, commits)
        }
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Long =
        writes.withLock {
            val frontier = ownedFrontier()
            runWrite {
                mutableStorage.replacePendingIfAt(
                    revertClock = frontier.revertClock,
                    turnClock = turnClock,
                    oldPending = oldPending,
                    newPending = newPending,
                    timestamp = clock.now(),
                    expectedLeaseId = leaseId.value,
                )
            }.also {
                revokeSealedStreamBestEffort()
                reconcileAfterWrite()
                notifyLocalWrite()
            }
        }

    suspend fun revert(command: TurnControl.Revert) = writes.withLock {
        val current = ownedFrontier()
        revokeSealedStreamBestEffort(
            expectedRevertClock = current.revertClock,
            expectedTurnClock = turnClock,
        )
        mutableStorage.revertTo(
            current.revertClock, turnClock, command.untilExclusive - 1,
            expectedLeaseId = leaseId.value, resume = command.resume, commandId = command.commandId,
            verifyLease = { retainedTail ->
                runBlocking {
                    withTimeout(2_000) {
                        val active = ownState()
                        val boundary = active.workBoundary ?: return@withTimeout
                        val updated = active.copy(workBoundary = boundary.copy(revertedHeadIndex = retainedTail))
                        if (!store.transitionTurnState(agentId, active, updated)) {
                            ownState()
                            throw TurnOwnershipLost()
                        }
                    }
                }
            },
        ).also {
            revertClock = it.revertClock
            notifyCallbacks("revert notification") { onTurnReverted(agentId, leaseId) }
        }
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource.AcpNative,
        expectedAcpCursor: HistoryPosition,
    ) = writes.withLock {
        val current = ownedFrontier()
        val timestamp = clock.now()
        val fence = AcpNativeAskDispatchFence(
            revertClock = current.revertClock,
            turnClock = turnClock,
            cursorCommitIndex = expectedAcpCursor.commitIndex,
            cursorPartIndex = expectedAcpCursor.partIndex,
            externalSessionId = source.externalSessionId,
        )
        val creation = mutableStorage.createAskUser(
            questions,
            timestamp,
            deliveryMode,
            current.revertClock,
            source,
            acpDispatchFence = fence,
        )
        if (!creation.created) return@withLock creation.entry
        publishCreatedAskUser(current.revertClock, creation.entry)
        creation.entry
    }

    private suspend fun publishCreatedAskUser(
        revertClock: RevertClock,
        entry: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry,
    ) {
        notifyLocalWrite()
        if (!isSubagent && entry.isPending) {
            notifyCallbacks("ask user notification") {
                onAskUserCreated(agentId, leaseId, revertClock, entry.askId)
            }
        }
    }

    override suspend fun withdrawPendingAcpNativeAsksSinceCursor(
        cursorPosition: HistoryPosition,
        externalSessionId: String,
    ): AcpNativeAskCleanupOutcome = writes.withLock {
        val current = ownedFrontier()
        val fence = AcpNativeAskDispatchFence(
            revertClock = current.revertClock,
            turnClock = turnClock,
            cursorCommitIndex = cursorPosition.commitIndex,
            cursorPartIndex = cursorPosition.partIndex,
            externalSessionId = externalSessionId,
        )
        mutableStorage.withdrawPendingAcpNativeAsksIfAtCursor(fence, clock.now()).also { outcome ->
            if (outcome == AcpNativeAskCleanupOutcome.Withdrawn) {
                notifyLocalWrite()
            }
        }
    }

    private inline fun notifyCallbacks(action: String, block: TurnNotificationCallbacks.() -> Unit) {
        val callbacks = turnNotificationCallbacks ?: return
        try {
            callbacks.block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            turnOwnerLogger.warn(failure) { "Failed to deliver $action for agent $agentId." }
        }
    }

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
        historyUpperBound: Long?,
    ): Boolean {
        return writes.withLock {
            val frontier = ownedFrontier(cleanup = true)
            if (frontier.mainTrackIndex == 0L) return@withLock false
            val settings = mutableStorage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return@withLock false
            if (!storage.hasActiveAcpContinuation(settings, frontier, externalSessionId)) return@withLock false
            runWrite {
                mutableStorage.commitIfAt(
                    revertClock = frontier.revertClock,
                    turnClock = turnClock,
                    mainTrackIndex = frontier.mainTrackIndex,
                    commits = listOf(Continuation.Invalid(reason, historyUpperBound)),
                    timestamp = clock.now(),
                    expectedLeaseId = leaseId.value,
                )
            }
            revokeSealedStreamBestEffort()
            reconcileAfterWrite()
            notifyLocalWrite()
            true
        }
    }

    private suspend fun notifyLocalWrite() {
        // PostgreSQL already enqueued the exact committed head before returning.
        if (mutableStorage is DynamicEventAgentStorage) return
        try {
            store.publishHead(agentId, mutableStorage.currentHead())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            turnOwnerLogger.warn(failure) {
                "Failed to publish durable head to turn store after commit for agent $agentId."
            }
        }
    }
}
