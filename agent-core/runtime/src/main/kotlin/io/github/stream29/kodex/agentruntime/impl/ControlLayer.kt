package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.*
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val MAX_EXACT_ACK_ATTEMPTS: Int = 8
private const val MAX_STABLE_POSITION_READS: Int = 4
private const val MIN_CAPACITY_EXCEEDED_CODE: String = "MINIMUM_CAPACITY_EXCEEDED"
private const val RECONFIGURE_HOOK_FAILED_CODE: String = "RECONFIGURE_POST_COMMIT_HOOK_FAILED"
private val RECOVERY_STOP_TYPES: Set<CommitType> = setOf(
    CommitType.AssistantMessageFinal, CommitType.CompactionPoint, CommitType.CompletedSuccess, CommitType.CompletedFailure,
)
private val SAFE_SWITCH_CODES: Set<String> = setOf(
    SwitchLlmRejection.InvalidState.name, SwitchLlmRejection.TargetUnavailable.name, SwitchLlmRejection.MigrationFailed.name,
    SwitchLlmRejection.Unsupported.name, SwitchLlmRejection.AcpEnvironmentMismatch.name, SwitchLlmRejection.InvalidWorkspace.name,
    "FORBIDDEN", MIN_CAPACITY_EXCEEDED_CODE, "PRECONDITION_FAILED", "INVALID_PAYLOAD",
)

internal interface ControlStateAccess {
    val agentId: AgentId
    val storage: MutableKodexAgentStorage
    val admission: ExecutionAdmission
    val leaseId: String
    suspend fun readPosition(): DurablePosition = storage.readDurablePosition()
    suspend fun verifyOwnership()
    fun verifyOwnershipSync()
    fun verifyOwnershipAndRecordRevertedHeadSync(retainedTail: Long) = verifyOwnershipSync()
    suspend fun readControls(): RawControlsSnapshot
    fun observeControlSignals(): Flow<Long>
    suspend fun ackControl(rawToken: String, expectedVersion: Long, expectedIndex: Int): Boolean
    suspend fun pruneControls(oldRevertClock: RevertClock)
    suspend fun publishHead(head: TimelineHead)
    suspend fun publishTurnError(error: TurnError)
}
internal data class RejectedControlFailureOutcome(val acknowledgeOwner: Boolean, val ackableNoteSourceIds: Set<String> = emptySet())
/** Mandatory external ports wired by root (no default stubs, fallback answers, or anonymous defaults). */
internal interface ControlExternalPorts {
    suspend fun retireBridgeFallback()
    suspend fun awaitAcpEnvironmentOnline(owner: ControlEntryRef, position: DurablePosition): Boolean
    suspend fun failRejectedWithPending(owner: ControlEntryRef, position: DurablePosition, rejection: RejectedControl, sourceEventId: String?): RejectedControlFailureOutcome
}
internal interface ControlCommandOps {
    suspend fun prepareSteer(owner: ControlEntryRef, position: DurablePosition)
    suspend fun commitSteer(position: DurablePosition, events: List<AgentCommit.Steerable>, sourceEventId: String?)
    suspend fun failRejectedControl(owner: ControlEntryRef, position: DurablePosition, readyNotes: List<ControlEntryRef>, rejection: RejectedControl, sourceEventId: String?): RejectedControlFailureOutcome
    suspend fun captureRetirement(): AcpRetirement
    suspend fun finalizeRevert(previous: DurablePosition, updatedHead: TimelineHead, retirement: AcpRetirement, recovered: Boolean)
    suspend fun onConfigurationCommitted(previous: DurablePosition, current: DurablePosition, verification: ReconfigureVerification.AppliedWithCommit, previousCursor: AcpSessionCursor?, retirement: AcpRetirement?)
}
internal enum class ControlDelegationKind { NormalWork, SteerPreMaintenance, SteerAwaitSettle, AwaitTimeoutSettle, RevertPreAdjudicate, CompactOrReconfigure }
internal data class ControlSlice(val kind: ControlDelegationKind, val position: DurablePosition, val projection: ControlProjection, val owner: ControlEntryRef? = null)
internal interface ControlView {
    val lastObservedVersion: Long?
    fun currentProjection(): ControlProjection?
    fun activeSlice(): ControlSlice?
    suspend fun checkPreemption(scope: ControlPreemptionScope): ControlPreemptionResult
    suspend fun isPreempted(scope: ControlPreemptionScope): Boolean = checkPreemption(scope).isBlocked
    suspend fun <T> withProtectedWrite(block: suspend () -> T): T
}

/** Narrow same-Agent [ControlCommandOps] reusing storage [ExecutionWrite], [ExecutionAdmission], and [ExecutionReconfigureHooks]. */
@OptIn(ExperimentalUuidApi::class)
internal fun storageControlCommandOps(
    state: ControlStateAccess, reconfigureHooks: ExecutionReconfigureHooks, external: ControlExternalPorts,
    nextTurnId: () -> String = { Uuid.generateV7().toString() },
): ControlCommandOps = object : ControlCommandOps {
    override suspend fun prepareSteer(owner: ControlEntryRef, position: DurablePosition) {
        val settings = position.settings ?: throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
        resolveAdmittedTarget(state.admission, settings, ExecutionConfigurationIntent.Workspace(settings.cwd)) ?: throw PositionChanged()
        if (settings.runner is AgentRunnerSettings.Acp && !mapProviderUnavailable("ACP environment is unavailable.") { external.awaitAcpEnvironmentOnline(owner, position) }) throw PositionChanged()
    }
    override suspend fun commitSteer(position: DurablePosition, events: List<AgentCommit.Steerable>, sourceEventId: String?) {
        val phase = position.execution.state
        val settings = requireNotNull(position.settings) { "Steering requires initialized settings." }
        require(position.boundary.status == TurnStatus.Open && events.isNotEmpty() && phase !is AgentState.ToolPending && phase !is AgentState.AwaitPending)
        val commits: List<AgentCommit> = if (phase is AgentState.Completed || settings.pausedThrough != null) listOf(settings.copy(turnId = nextTurnId(), pausedThrough = null)) + events else events
        state.commitExecution(position, commits, sourceEventId?.let { mapOf(commits.indexOfFirst { p -> p is AgentCommit.Steerable } to it) }.orEmpty())
    }
    override suspend fun failRejectedControl(
        owner: ControlEntryRef, position: DurablePosition, readyNotes: List<ControlEntryRef>, rejection: RejectedControl, sourceEventId: String?,
    ): RejectedControlFailureOutcome {
        if (position.execution.pending.isNotEmpty()) return external.failRejectedWithPending(owner, position, rejection, sourceEventId)
        val cmd = owner.controlOrNull ?: return RejectedControlFailureOutcome(acknowledgeOwner = false)
        val frontier = position.boundary.frontier
        val failureReceipt = frontier.turnFailureSourceId()
        val notes = readyNotes.mapNotNull { it.controlOrNull as? TurnControl.ProgressNote }.distinctBy { it.commandId }
        val committedIds = state.storage.findCommittedSourceEventIds(
            notes.mapTo(mutableSetOf(failureReceipt)) { "control:${it.commandId}" }.apply { sourceEventId?.let(::add) }, frontier.revertClock,
        )
        if (failureReceipt in committedIds || (sourceEventId != null && sourceEventId in committedIds)) {
            state.publishCurrentHead()
            return RejectedControlFailureOutcome(cmd is TurnControl.Resume || (sourceEventId != null && sourceEventId in committedIds), committedIds)
        }
        val message = rejection.message?.takeIf(String::isNotBlank) ?: rejection.code
        val sourceMap = LinkedHashMap<Int, String>()
        val commits = buildList<AgentCommit> {
            for (note in notes.filter { "control:${it.commandId}" !in committedIds }) {
                sourceMap[size] = "control:${note.commandId}"
                add(IndexEvent.NoSteer.ProgressNote(note.message))
            }
            if (sourceEventId != null && sourceEventId !in sourceMap.values) sourceMap[size] = sourceEventId
            add(IndexEvent.NoSteer.FailureNotice(message))
            sourceMap[size] = failureReceipt
            add(Completed.Failure(message, abortReason = null))
        }
        state.commitExecution(position, commits, sourceMap)
        runBestEffort { state.publishTurnError(TurnError(cmd.commandId, "turn", rejection.code, message)) }
        return RejectedControlFailureOutcome(true, committedIds + sourceMap.values)
    }
    override suspend fun captureRetirement(): AcpRetirement =
        (reconfigureHooks as? AcpRetirementSource)?.captureRetirement(state.agentId) ?: AcpRetirement { external.retireBridgeFallback() }
    override suspend fun finalizeRevert(previous: DurablePosition, updatedHead: TimelineHead, retirement: AcpRetirement, recovered: Boolean) {
        val prevEnv = previous.settings?.cwd?.environmentId
        val envChanged = !recovered && prevEnv != null && updatedHead.headIndex > 0L &&
            (state.storage.getLastCommitsIn(1L..updatedHead.headIndex, setOf(CommitType.SnapshotLlmSettings), 1, updatedHead.revertClock)
                .lastOrNull()?.commit as? KodexAgentSettings)?.cwd?.environmentId?.let { it != prevEnv } == true
        if (recovered || envChanged) runBestEffort { reconfigureHooks.onEnvironmentReverted(state.agentId) }
        val retireFailure = runCatching { retirement.retire() }.exceptionOrNull()
        try { state.publishHead(updatedHead) } catch (e: Exception) {
            if (retireFailure == null) { if (e.isOwnershipOrStopEscape()) throw e } else if (retireFailure !== e) retireFailure.addSuppressed(e)
        }
        retireFailure?.let { throw it }
    }
    override suspend fun onConfigurationCommitted(
        previous: DurablePosition, current: DurablePosition, verification: ReconfigureVerification.AppliedWithCommit,
        previousCursor: AcpSessionCursor?, retirement: AcpRetirement?,
    ) {
        val prev = previous.settings ?: return
        val applied = verification.applied
        val currentCursor = if (applied.runner is AgentRunnerSettings.Acp) readPostCommitAcpCursor(state, current, applied) else null
        val reused = isSettingsContinuationReused(prev, applied, previousCursor, currentCursor, verification.compacted, verification.invalidated)
        var postFailure: Exception? = null
        withContext(NonCancellable) {
            try { postFailure = runCapturingPostCommit(postFailure) { reconfigureHooks.onReconfigured(state.agentId, prev, applied, reused) } }
            finally { if (!reused && retirement != null) postFailure = runCapturingPostCommit(postFailure) { retirement.retire() } }
            state.publishCurrentHead()
        }
        postFailure?.let { throw it }
    }
}

private inline fun <T> mapProviderUnavailable(defaultMsg: String, block: () -> T): T = try { block() } catch (u: ProviderUnavailableException) {
    throw RejectedControl(SwitchLlmRejection.TargetUnavailable.name, u.message?.takeIf(String::isNotBlank) ?: defaultMsg, u, unavailable = true)
}
private suspend fun resolveAdmittedTarget(admission: ExecutionAdmission, previous: KodexAgentSettings, intent: ExecutionConfigurationIntent): Pair<KodexAgentSettings, Boolean>? = try {
    mapProviderUnavailable("Provider is unavailable.") {
        val admitted = admission.resolve(previous, intent)
        try {
            admitted.revalidateCatalog?.invoke()
            (admitted.releaseGuard as? RevalidatingDirectoryGuard)?.revalidate()
            admitted.settings to admitted.unchanged
        } finally { admitted.releaseGuard?.invoke() }
    }
} catch (rejected: RejectedControl) { if (rejected.code == SwitchLlmRejection.FrontierChanged.name) null else throw rejected }
private suspend fun readPostCommitAcpCursor(state: ControlStateAccess, current: DurablePosition, applied: KodexAgentSettings): AcpSessionCursor? {
    var boundary = current.boundary
    repeat(MAX_STABLE_POSITION_READS) {
        try { return state.storage.readAcpCursor(boundary) } catch (_: PositionChanged) {
            val latest = try { state.readPosition() } catch (_: PositionChanged) { return@repeat }
            if (latest.boundary.frontier != current.boundary.frontier || latest.settings != applied) return null
            boundary = latest.boundary
        }
    }
    return null
}
private suspend fun ControlStateAccess.commitExecution(pos: DurablePosition, commits: List<AgentCommit>, sources: Map<Int, String> = emptyMap()): Long {
    val write = ExecutionWrite(pos.boundary, leaseId, commits, sources)
    var attempt = 0
    while (true) {
        val written = try { storage.commitExecutionIfAt(write) } catch (failure: Exception) {
            if (failure.isDeterministicWriteEscape()) throw failure
            currentCoroutineContext().ensureActive()
            val res = try {
                verifyOwnership()
                storage.reconcileExecution(write)
            } catch (e: Exception) {
                if (e.isOwnershipOrStopEscape()) throw e
                throw RecoverableTurnInterruptionException("Failed to reconcile execution write; retaining control.", failure)
            }
            if (res is ExecutionWriteResult.Written) res.commitIndex
            else if (res == ExecutionWriteResult.NotWritten && attempt++ == 0) {
                verifyOwnership()
                continue
            } else throw RecoverableTurnInterruptionException("Execution write outcome unconfirmed ($res); retaining control.", failure)
        }
        runBestEffort { publishHead(TimelineHead(pos.boundary.frontier.revertClock, written)) }
        return written
    }
}

private class ControlPreemptedCancellation : CancellationException("Preempted by a real control.")
private enum class DelegationOutcome { Completed, Preempted }
private data class NoProgressKey(val boundary: ExecutionBoundary, val controlsVersion: Long, val rawToken: String?)

/** RL33 §2 & §4 serial control and pre-authorization preemption layer (`L -> ControlLayer -> T`). */
internal class ControlLayer(
    private val state: ControlStateAccess, private val commands: ControlCommandOps, private val inner: RuntimeLayer, private val clock: Clock = Clock.System,
) : RuntimeLayer {
    private val latestSnapshotRef = AtomicReference<RawControlsSnapshot?>(null)
    private val activeSliceRef = AtomicReference<ControlSlice?>(null)
    private val activeSignalsRef = AtomicReference<Channel<Unit>?>(null)
    private val writeShieldLock = Any()
    private var writeShieldDepth: Int = 0
    private var pendingPreemptAfterWrite: Boolean = false

    val view: ControlView = object : ControlView {
        override val lastObservedVersion: Long? get() = latestSnapshotRef.get()?.version
        override fun currentProjection(): ControlProjection? = activeSliceRef.get()?.projection
        override fun activeSlice(): ControlSlice? = activeSliceRef.get()
        override suspend fun checkPreemption(scope: ControlPreemptionScope): ControlPreemptionResult {
            currentCoroutineContext().ensureActive()
            state.verifyOwnership()
            return checkControlPreemption(state.readPosition(), refreshControls(), state.storage, state.admission, scope)
        }
        override suspend fun <T> withProtectedWrite(block: suspend () -> T): T {
            currentCoroutineContext().ensureActive()
            synchronized(writeShieldLock) { writeShieldDepth += 1 }
            return try { block() } finally {
                if (synchronized(writeShieldLock) { (--writeShieldDepth == 0 && pendingPreemptAfterWrite).also { if (it) pendingPreemptAfterWrite = false } }) activeSignalsRef.get()?.trySend(Unit)
            }
        }
    }
    override suspend fun resume() = coroutineScope {
        val signals = Channel<Unit>(Channel.CONFLATED)
        activeSignalsRef.set(signals)
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { state.observeControlSignals().collect { signals.trySend(Unit) } }
        try {
            refreshControls()
            runSerialLoop(signals)
        } finally {
            activeSliceRef.set(null)
            activeSignalsRef.set(null)
            watcher.cancelAndJoin()
            signals.close()
        }
    }
    private suspend fun runSerialLoop(signals: Channel<Unit>) {
        var lastControlNoProgress: NoProgressKey? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            state.verifyOwnership()
            val position = readPositionOrNull() ?: continue
            val snapshot = refreshControls()
            val projection = projectControls(position, snapshot, state.storage)
            if (position.boundary.status != TurnStatus.Open) {
                if (!handleSilentPreTurn(position, projection)) return
                lastControlNoProgress = null
                continue
            }
            when (val kind = projection.selectedKind) {
                null -> {
                    lastControlNoProgress = null
                    val outcome = delegate(ControlDelegationKind.NormalWork, position, projection, signals)
                    val afterPos = readPositionOrNull() ?: continue
                    if (outcome == DelegationOutcome.Completed && afterPos.boundary == position.boundary && refreshControls().version == snapshot.version) return
                }
                SelectedControlKind.MainControl -> {
                    val owner = checkNotNull(projection.selected)
                    if (handleMainControl(position, projection, owner, signals)) return
                    val key = readPositionOrNull()?.takeIf { it.boundary == position.boundary && refreshControls().version == snapshot.version }
                        ?.let { NoProgressKey(it.boundary, snapshot.version, owner.rawToken) }
                    if (key != null && lastControlNoProgress == key) throw RecoverableTurnInterruptionException("Control ${owner.controlOrNull?.commandId} made no progress; retaining item.")
                    lastControlNoProgress = key
                }
                else -> {
                    handleSilentEntry(position, checkNotNull(projection.selected), kind)
                    lastControlNoProgress = null
                }
            }
        }
    }

    private suspend fun handleSilentPreTurn(pos: DurablePosition, projection: ControlProjection): Boolean {
        val owner = projection.selected ?: return false
        val kind = projection.selectedKind ?: return false
        if (kind != SelectedControlKind.MainControl) return true.also { handleSilentEntry(pos, owner, kind) }
        val valid = owner.validOrNull ?: return false
        if (tryDismissOrRecoverControl(pos, owner, valid, preTurn = true)) return true
        val cmd = valid.control as? TurnControl.ReconfigureExecution ?: return false
        val settings = pos.settings ?: return false
        if (pos.boundary.frontier.mainTrackIndex == 0L || !cmd.matchesRevertClock(pos.boundary.frontier.revertClock) || !state.admission.canDrain(settings, cmd.intent)) return false
        val rejectionCode = try {
            val exp = resolveReconfigureExpectation(pos, settings, cmd) ?: return true
            if (!exp.targetUnchanged || exp.requiresLifecycleWrite) return false
            null
        } catch (rejected: RejectedControl) { safeSwitchRejectionCode(rejected.code) }
        if (readPositionOrNull()?.boundary != pos.boundary) return true
        state.verifyOwnership()
        if (rejectionCode != null) rejectAndAck(cmd, owner, rejectionCode) else ackExactPreAction(owner)
        return true
    }
    private suspend fun tryDismissOrRecoverControl(pos: DurablePosition, owner: ControlEntryRef, valid: QueuedControlEntry.Valid, preTurn: Boolean): Boolean {
        val revertClock = pos.boundary.frontier.revertClock
        val pending = pos.execution.pending
        return when (val cmd = valid.control) {
            is TurnControl.AwaitTimeout -> !cmd.matchesActiveWait(pos.execution.state, revertClock) && ackExactPreAction(owner)
            is TurnControl.Steer -> {
                if (!cmd.matchesRevertClock(revertClock)) return false
                cmd.bodylessRevocationEventIdOrNull()?.let { return !pending.hasActiveAwaitForEvent(it) && ackExactPreAction(owner) }
                val sourceId = valid.steerSourceEventIdOrNull()
                if ((!preTurn || pos.execution.state is AgentState.Completed.Failure) && sourceId != null && isSourceCommitted(sourceId, revertClock)) {
                    return ackAlreadyCommitted(owner, revertClock, sourceId)
                }
                cmd.pureListenerEventIdOrNull(state.agentId)?.let { !pending.hasActiveAwaitForEvent(it) && ackExactPreAction(owner) } == true
            }
            is TurnControl.Resume -> {
                if (!cmd.matchesRevertClock(revertClock) || (preTurn && pos.execution.state !is AgentState.Completed)) return false
                val source = try { explicitResumeSourceOrNull(cmd.commandId, valid.deliveryId, cmd.reason, cmd.interruptedAtIndex) } catch (e: IllegalArgumentException) {
                    if (preTurn) return false else throw RejectedControl("INVALID_PAYLOAD", e.message ?: "Invalid resume source token.", e)
                } ?: return false
                when (val receipt = state.storage.findExplicitResumeReceipt(source, pos.boundary.through, state.agentId)) {
                    is ExplicitResumeReceipt.Committed -> ackAlreadyCommitted(owner, revertClock, receipt.matchedSourceEventId)
                    is ExplicitResumeReceipt.SourceConflict -> if (preTurn) false else throw RejectedControl("SOURCE_CONFLICT", "Resume source ${receipt.conflictingSourceEventId} already belongs to another commit.")
                    ExplicitResumeReceipt.NotFound -> false
                }
            }
            else -> false
        }
    }
    private suspend fun handleSilentEntry(pos: DurablePosition, owner: ControlEntryRef, kind: SelectedControlKind) {
        if (kind != SelectedControlKind.ReadyProgressNote) return Unit.also { if (kind != SelectedControlKind.MainControl) ackExactPreAction(owner) }
        val note = owner.controlOrNull as? TurnControl.ProgressNote ?: return
        val frontier = pos.boundary.frontier
        val sourceId = "control:${note.commandId}"
        view.withProtectedWrite { state.storage.appendProgressNoteIfAt(frontier.revertClock, frontier.turnClock, note.message, sourceId, clock.now(), state::verifyOwnershipSync) }
        ackAlreadyCommitted(owner, frontier.revertClock, sourceId, refreshOnSuccess = false)
    }
    private suspend fun handleMainControl(pos: DurablePosition, projection: ControlProjection, owner: ControlEntryRef, signals: Channel<Unit>): Boolean {
        val valid = owner.validOrNull ?: return false
        val cmd = valid.control
        val revertClock = pos.boundary.frontier.revertClock
        val steerSourceId = valid.steerSourceEventIdOrNull()
        try {
            projection.reverifySelected(refreshControls())
            if (tryDismissOrRecoverControl(pos, owner, valid, preTurn = false)) return false
            if (cmd !is TurnControl.AwaitTimeout && !cmd.matchesRevertClock(revertClock)) {
                if (cmd is TurnControl.Revert && recoverCommittedRevert(pos, cmd)) return true
                rejectAndAck(cmd, owner, "REVERT_CLOCK_MISMATCH", "Revert clock mismatch: expected ${cmd.targetRevertClock?.value}, actual ${revertClock.value}.")
                return false
            }
            return when (cmd) {
                is TurnControl.AwaitTimeout -> false.also {
                    if (delegate(ControlDelegationKind.AwaitTimeoutSettle, pos, projection, signals, owner) != DelegationOutcome.Preempted) {
                        readStablePosition(cmd.commandId).takeIf { it.boundary != pos.boundary || !cmd.matchesActiveWait(it.execution.state, it.boundary.frontier.revertClock) }?.let { ackRelocatedExact(owner) }
                    }
                }
                is TurnControl.Steer -> handleSteer(pos, projection, owner, cmd, steerSourceId, signals)
                is TurnControl.Resume -> handleResume(pos, owner, valid, cmd)
                is TurnControl.Revert -> handleRevert(pos, projection, owner, cmd, signals)
                is TurnControl.Compact -> handleCompact(pos, projection, owner, cmd, signals)
                is TurnControl.ReconfigureExecution -> handleReconfigure(pos, projection, owner, cmd, signals)
                is TurnControl.ProgressNote -> false.also { handleSilentEntry(pos, owner, SelectedControlKind.ReadyProgressNote) }
            }
        } catch (e: Exception) {
            if (e.isDriftEscape()) return false
            if (e.isOwnershipOrStopEscape()) throw e
            if (e is RejectedControl) return handlePreWriteRejection(pos, owner, cmd, e, steerSourceId)
            if (e is DuplicateSourceEventException && cmd !is TurnControl.ReconfigureExecution) {
                return handlePreWriteRejection(pos, owner, cmd, RejectedControl("SOURCE_CONFLICT", e.message?.takeIf(String::isNotBlank) ?: "Command ID already belongs to another control.", e), steerSourceId)
            }
            throw RecoverableTurnInterruptionException("Control ${cmd.commandId} outcome unconfirmed; retaining queue item.", e)
        }
    }
    private suspend fun handleSteer(
        pos: DurablePosition, projection: ControlProjection, owner: ControlEntryRef, cmd: TurnControl.Steer, sourceId: String?, signals: Channel<Unit>,
    ): Boolean {
        val revertClock = pos.boundary.frontier.revertClock
        val liveEvents = cmd.liveSteerEvents(pos, state.storage)
        if (liveEvents.isEmpty()) return dismissPreAction(owner)
        if (pos.boundary.frontier.mainTrackIndex == 0L) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
        if (pos.execution.state is AgentState.AwaitPending) {
            if (delegate(ControlDelegationKind.SteerAwaitSettle, pos, projection, signals, owner) == DelegationOutcome.Preempted) return false
            val after = readStablePosition(cmd.commandId)
            val listenerId = cmd.bodylessRevocationEventIdOrNull() ?: cmd.pureListenerEventIdOrNull(state.agentId)
            val committed = sourceId != null && isSourceCommitted(sourceId, revertClock)
            val settled = committed || (liveEvents.all { it is StableScriptRunExitedEvent } && cmd.liveSteerEvents(after, state.storage).isEmpty()) ||
                (listenerId != null && (after.boundary != pos.boundary || !after.execution.pending.hasActiveAwaitForEvent(listenerId)))
            if (settled) if (committed) ackCommittedSource(owner, revertClock, checkNotNull(sourceId)) else ackRelocatedExact(owner)
            return false
        }
        if (!liveEvents.containsObjectiveEvent() && runUnderPreemption(null, signals, ControlPreemptionScope.ControlExecution(owner)) { commands.prepareSteer(owner, pos) } == DelegationOutcome.Preempted) return false
        var writePos = pos
        if (pos.settings?.runner !is AgentRunnerSettings.Acp && pos.execution.state !is AgentState.ToolPending) {
            if (delegate(ControlDelegationKind.SteerPreMaintenance, pos, projection, signals, owner) == DelegationOutcome.Preempted) return false
            writePos = state.readPosition()
            if (writePos.boundary.frontier.revertClock != revertClock || writePos.execution.state is AgentState.AwaitPending || writePos.execution.state is AgentState.ToolPending) return false
        }
        commitProtected(owner) { commands.commitSteer(writePos, liveEvents, sourceId) }
        if (sourceId != null) ackCommittedSource(owner, revertClock, sourceId) else ackRelocatedExact(owner)
        return false
    }
    private suspend fun handleResume(pos: DurablePosition, owner: ControlEntryRef, valid: QueuedControlEntry.Valid, cmd: TurnControl.Resume): Boolean {
        val revertClock = pos.boundary.frontier.revertClock
        val source = explicitResumeSourceOrNull(cmd.commandId, valid.deliveryId, cmd.reason, cmd.interruptedAtIndex)
        val phase = pos.execution.state
        if (pos.boundary.frontier.mainTrackIndex == 0L || phase == AgentState.Empty || phase is AgentState.AwaitPending) throw RejectedControl("PRECONDITION_FAILED", "Cannot resume in state $phase.")
        val interruptedAt = cmd.interruptedAtIndex
        if (interruptedAt != null && !stillNeedsRecoveryResume(pos, interruptedAt)) return dismissPreAction(owner)
        if ((cmd.reason == ResumeReason.Recovery && (phase.canPark || pos.paused)) || !phase.canResume(cmd.reason)) {
            return if (cmd.reason == ResumeReason.Recovery) dismissPreAction(owner) else throw RejectedControl("PRECONDITION_FAILED", "Resume ${cmd.reason} is not valid in state $phase.")
        }
        val recorded = (pos.execution.stateCommit?.commit as? Resume)?.takeIf { phase == AgentState.Resuming && !pos.paused }
        val merged = mergeResumeReason(recorded?.reason, cmd.reason)
        val clearPause = cmd.reason != ResumeReason.Recovery && (pos.settings?.pausedThrough != null || pos.paused)
        if (!clearPause && source == null && recorded?.reason == merged) return dismissPreAction(owner)
        commitProtected(owner) {
            val commits: List<AgentCommit> = if (clearPause) listOf(requireNotNull(pos.settings) { "Clearing pause requires initialized settings." }.copy(pausedThrough = null), Resume(merged)) else listOf(Resume(merged))
            state.commitExecution(pos, commits, source?.let { explicitResumeSourceMap(commits, it) }.orEmpty())
        }
        source?.writeSourceEventId?.let { ackCommittedSource(owner, revertClock, it) } ?: ackRelocatedExact(owner)
        return false
    }
    private suspend fun handleRevert(pos: DurablePosition, projection: ControlProjection, owner: ControlEntryRef, cmd: TurnControl.Revert, signals: Channel<Unit>): Boolean {
        val targetIndex = cmd.untilExclusive - 1L
        if (targetIndex < 1L || targetIndex > pos.boundary.through.headIndex) throw RejectedControl("INVALID_PAYLOAD", "Invalid history boundary.")
        var revertPos = pos
        if (pos.execution.pending.isNotEmpty()) {
            if (delegate(ControlDelegationKind.RevertPreAdjudicate, pos, projection, signals, owner) == DelegationOutcome.Preempted) return false
            revertPos = state.readPosition()
            if (revertPos.boundary.frontier.revertClock != pos.boundary.frontier.revertClock) return false
            if (targetIndex > revertPos.boundary.through.headIndex) throw RejectedControl("INVALID_PAYLOAD", "Invalid history boundary.")
        }
        val retirement = commands.captureRetirement()
        val updated = commitProtected(owner) {
            withContext(NonCancellable) {
                try {
                    state.storage.revertTo(revertPos.boundary.frontier.revertClock, revertPos.boundary.frontier.turnClock, targetIndex, state.leaseId, cmd.resume, cmd.commandId) { retainedTail ->
                        state.verifyOwnershipAndRecordRevertedHeadSync(retainedTail)
                    }
                } catch (e: Exception) {
                    throw when (e) {
                        is RevertInitializationUnavailableException, is RevertContinuationUnavailableException -> RejectedControl("PRECONDITION_FAILED", e.message ?: "Revert precondition failed.", e)
                        is InvalidHistoryBoundaryException -> RejectedControl("INVALID_PAYLOAD", e.message ?: "Invalid history boundary.", e)
                        else -> e
                    }
                }
            }
        }
        finishRevert(revertPos, updated, revertPos.boundary.frontier.revertClock, retirement, recovered = false)
        return true
    }
    private suspend fun recoverCommittedRevert(pos: DurablePosition, cmd: TurnControl.Revert): Boolean {
        val revertClock = pos.boundary.frontier.revertClock
        if (cmd.targetRevertClock.value >= Long.MAX_VALUE || revertClock.value != cmd.targetRevertClock.value + 1L || !isSourceCommitted("control:${cmd.commandId}", revertClock)) return false
        finishRevert(pos, state.storage.currentHead(), cmd.targetRevertClock, commands.captureRetirement(), recovered = true)
        return true
    }
    private suspend fun finishRevert(prev: DurablePosition, updated: TimelineHead, pruneClock: RevertClock, retirement: AcpRetirement, recovered: Boolean) = withContext(NonCancellable) {
        commands.finalizeRevert(prev, updated, retirement, recovered)
        state.pruneControls(pruneClock)
    }
    private suspend fun handleCompact(pos: DurablePosition, projection: ControlProjection, owner: ControlEntryRef, cmd: TurnControl.Compact, signals: Channel<Unit>): Boolean {
        if (cmd.commandId.isBlank() || '\u0000' in cmd.commandId) throw RejectedControl("INVALID_PAYLOAD", "Compaction commandId is invalid.")
        val lookup = state.storage.lookupManualCompactionSettlement(cmd.commandId, cmd.resumeIntent(), pos.boundary.through)
        if (lookup is ManualCompactionSettlementLookup.NarrowTerminal) {
            state.publishCurrentHead()
            ackRelocatedExact(owner)
            return false
        }
        if (lookup.isConflict) throw RejectedControl("SOURCE_CONFLICT", "Compaction command ${cmd.commandId} conflicts with prior record.")
        val outcome = try { delegate(ControlDelegationKind.CompactOrReconfigure, pos, projection, signals, owner) }
        catch (c: ManualCompactionReceiptConflictException) { throw RejectedControl("SOURCE_CONFLICT", c.message ?: "Compaction receipt conflict.", c) }
        if (outcome == DelegationOutcome.Preempted) return false
        val after = readStablePosition(cmd.commandId)
        if (isCompactTerminal(cmd, after.boundary.through)) ackRelocatedExact(owner)
        return false
    }
    private suspend fun resolveReconfigureExpectation(
        pos: DurablePosition, settings: KodexAgentSettings, cmd: TurnControl.ReconfigureExecution, previousCursor: AcpSessionCursor? = null,
    ): ReconfigureExpectation? = resolveAdmittedTarget(state.admission, settings, cmd.intent)?.let { (target, unchanged) ->
        ReconfigureExpectation(pos.boundary, pos.execution.state, pos.paused, pos.asks, settings, target, unchanged, cmd.resume, previousCursor)
    }
    private suspend fun handleReconfigure(
        pos: DurablePosition, projection: ControlProjection, owner: ControlEntryRef, cmd: TurnControl.ReconfigureExecution, signals: Channel<Unit>,
    ): Boolean {
        val prevSettings = pos.settings?.takeIf { pos.boundary.frontier.mainTrackIndex > 0L } ?: throw RejectedControl(SwitchLlmRejection.InvalidState.name, "Agent is not initialized.")
        if (pos.execution.pending.any { it !is PendingAwaitRecord }) throw RejectedControl(SwitchLlmRejection.InvalidState.name, "Ordinary tools are pending.")
        val prevCursor = if (prevSettings.runner is AgentRunnerSettings.Acp) state.storage.readAcpCursor(pos.boundary) else null
        val expectation = resolveReconfigureExpectation(pos, prevSettings, cmd, prevCursor) ?: return false
        if (state.readPosition().boundary != pos.boundary) return false
        if (expectation.targetUnchanged && !expectation.requiresLifecycleWrite) {
            state.verifyOwnership()
            return dismissPreAction(owner)
        }
        val retirement = if (prevSettings.runner is AgentRunnerSettings.Acp) commands.captureRetirement() else null
        val outcome = try { delegate(ControlDelegationKind.CompactOrReconfigure, pos, projection, signals, owner) }
        catch (e: Exception) { if (e.isDriftEscape()) DelegationOutcome.Preempted else throw e }
        val after = readStablePosition(cmd.commandId)
        if (outcome == DelegationOutcome.Preempted && after.boundary.frontier == pos.boundary.frontier && after.boundary.pending == pos.boundary.pending) return false
        return when (val verified = verifyReconfigureOutcome(expectation, after, state.storage)) {
            ReconfigureVerification.VerifiedNoOp -> false.also { ackRelocatedExact(owner) }
            is ReconfigureVerification.AppliedWithCommit -> {
                if (expectation.targetUnchanged) state.publishCurrentHead()
                else try { commands.onConfigurationCommitted(pos, after, verified, prevCursor, retirement) } catch (e: Exception) {
                    if (e.isOwnershipOrStopEscape()) throw e
                    publishRejectionSafe(cmd, RECONFIGURE_HOOK_FAILED_CODE, "Execution configuration committed, but post-commit resource handoff failed.")
                }
                ackRelocatedExact(owner)
                expectation.previousSettings.cwd != expectation.targetSettings.cwd || after.paused
            }
            ReconfigureVerification.Unconfirmed -> throw RecoverableTurnInterruptionException("Reconfigure ${cmd.commandId} outcome unconfirmed; retaining item.")
        }
    }
    private suspend fun handlePreWriteRejection(pos: DurablePosition, owner: ControlEntryRef, cmd: TurnControl, rejection: RejectedControl, sourceId: String?): Boolean {
        val current = readStablePosition(cmd.commandId).boundary
        if (cmd is TurnControl.ReconfigureExecution && rejection.code == SwitchLlmRejection.FrontierChanged.name &&
            current.frontier == pos.boundary.frontier && current.pending == pos.boundary.pending
        ) return false
        if (current != pos.boundary) throw RecoverableTurnInterruptionException("Post-write rejection ambiguity for ${cmd.commandId}; retaining item.", rejection)
        val message = rejection.message?.takeIf(String::isNotBlank) ?: rejection.code
        if (cmd is TurnControl.Steer || (cmd is TurnControl.Resume && rejection.code != "PRECONDITION_FAILED")) {
            val revertClock = pos.boundary.frontier.revertClock
            val readyNotes = refreshControls().readyProgressNotes(revertClock)
            val outcome = view.withProtectedWrite { commands.failRejectedControl(owner, pos, readyNotes, rejection, sourceId) }
            for (noteRef in readyNotes) {
                val noteSource = "control:${(noteRef.controlOrNull as TurnControl.ProgressNote).commandId}"
                if (noteSource in outcome.ackableNoteSourceIds) runBestEffort { ackCommittedSource(noteRef, revertClock, noteSource, refreshOnSuccess = false) }
            }
            if (outcome.acknowledgeOwner) {
                if (cmd is TurnControl.Steer && sourceId != null) ackCommittedSource(owner, revertClock, sourceId) else ackRelocatedExact(owner)
            }
            return true
        }
        val code = if (cmd is TurnControl.ReconfigureExecution) safeSwitchRejectionCode(rejection.code) else rejection.code
        if (cmd is TurnControl.Compact) view.withProtectedWrite {
            if (isCompactTerminal(cmd, pos.boundary.through)) state.publishCurrentHead() else {
                val src = "control:${cmd.commandId}".takeIf { state.storage.findSourceRow(it, pos.boundary.through) == null }
                state.commitExecution(pos, listOf(IndexEvent.NoSteer.CompactionRejected(message, ManualCompactionResult(cmd.commandId, ManualCompactionResult.Status.Rejected, code))), src?.let { mapOf(0 to it) }.orEmpty())
            }
        }
        state.verifyOwnership()
        rejectAndAck(cmd, owner, code, if (cmd is TurnControl.ReconfigureExecution) code else message)
        return false
    }
    private suspend fun isCompactTerminal(cmd: TurnControl.Compact, through: TimelineHead): Boolean =
        state.storage.lookupManualCompactionSettlement(cmd.commandId, cmd.resumeIntent(), through, state.agentId) is ManualCompactionSettlementLookup.NarrowTerminal
    private suspend fun delegate(kind: ControlDelegationKind, pos: DurablePosition, proj: ControlProjection, signals: Channel<Unit>, owner: ControlEntryRef? = null): DelegationOutcome = runUnderPreemption(ControlSlice(kind, pos, proj, owner), signals)
    private suspend fun runUnderPreemption(
        slice: ControlSlice?, signals: Channel<Unit>, fixedScope: ControlPreemptionScope? = null, action: suspend () -> Unit = { inner.resume() },
    ): DelegationOutcome {
        activeSliceRef.set(slice)
        val childFailure = AtomicReference<Throwable?>(null)
        val preemptorFailure = AtomicReference<Throwable?>(null)
        val stopping = AtomicBoolean(false)
        var preempted = false
        try {
            coroutineScope {
                val child = launch { try { action() } catch (t: Throwable) { throw t.also { if (it !is ControlPreemptedCancellation) childFailure.compareAndSet(null, it) } } }
                synchronized(writeShieldLock) { pendingPreemptAfterWrite = false }
                val preemptor = launch {
                    try {
                        signals.trySend(Unit)
                        while (signals.receiveCatching().isSuccess && child.isActive) {
                            state.verifyOwnership()
                            val latest = refreshControls()
                            val pos = readPositionOrNull() ?: continue
                            val scope = fixedScope ?: slice?.let { livePreemptionScope(it, pos) } ?: continue
                            if (!checkControlPreemption(pos, latest, state.storage, state.admission, scope).isBlocked) continue
                            if (synchronized(writeShieldLock) { (writeShieldDepth == 0).also { if (it) preempted = true else pendingPreemptAfterWrite = true } }) {
                                child.cancel(ControlPreemptedCancellation())
                                break
                            }
                        }
                    } catch (t: Throwable) {
                        if (t !is CancellationException || !stopping.get()) {
                            preemptorFailure.compareAndSet(null, t)
                            child.cancel(t as? CancellationException ?: CancellationException("Preemption observer failed.", t))
                        }
                        throw t
                    }
                }
                try { child.join() } finally {
                    stopping.set(true)
                    preemptor.cancelAndJoin()
                    synchronized(writeShieldLock) { pendingPreemptAfterWrite = false }
                }
            }
        } finally { activeSliceRef.set(null) }
        currentCoroutineContext().ensureActive()
        preemptorFailure.get()?.let { throw it }
        childFailure.get()?.let { throw it }
        return if (preempted) DelegationOutcome.Preempted else DelegationOutcome.Completed
    }

    private suspend fun readPositionOrNull(): DurablePosition? = try { state.readPosition() } catch (_: PositionChanged) { null }
    private suspend fun readStablePosition(contextId: String): DurablePosition {
        repeat(MAX_STABLE_POSITION_READS) { readPositionOrNull()?.let { return it } }
        throw RecoverableTurnInterruptionException("Durable position remained unstable for $contextId; retaining item.")
    }
    private suspend fun <T> commitProtected(owner: ControlEntryRef, block: suspend () -> T): T {
        owner.requireExact(refreshControls())
        state.verifyOwnership()
        return view.withProtectedWrite(block)
    }
    private fun livePreemptionScope(slice: ControlSlice, current: DurablePosition): ControlPreemptionScope? = when {
        slice.owner != null -> ControlPreemptionScope.ControlExecution(slice.owner)
        current.execution.state is AgentState.ToolPending -> null
        current.execution.state is AgentState.AwaitPending -> ControlPreemptionScope.AwaitWait
        else -> ControlPreemptionScope.Sampling
    }
    private suspend fun refreshControls(): RawControlsSnapshot = state.readControls().also { snap ->
        latestSnapshotRef.updateAndGet { prev -> if (prev == null || snap.version >= prev.version) snap else prev }
    }.let { latestSnapshotRef.get() ?: it }
    private suspend fun isSourceCommitted(sourceId: String, revertClock: RevertClock): Boolean = sourceId in state.storage.findCommittedSourceEventIds(setOf(sourceId), revertClock)
    private suspend fun ackExactPreAction(ref: ControlEntryRef): Boolean = state.ackControl(ref.rawToken, ref.version, ref.index).also { refreshControls() }
    private suspend fun dismissPreAction(ref: ControlEntryRef): Boolean = false.also { ackExactPreAction(ref) }
    private suspend fun publishRejectionSafe(cmd: TurnControl, code: String, message: String) = runBestEffort { state.publishTurnError(TurnError(cmd.commandId, cmd.wireKind(), code, message)) }
    private suspend fun rejectAndAck(cmd: TurnControl, owner: ControlEntryRef, code: String, message: String = code) {
        publishRejectionSafe(cmd, code, message)
        ackRelocatedExact(owner)
    }
    private suspend fun ackAlreadyCommitted(owner: ControlEntryRef, revertClock: RevertClock, sourceId: String, refreshOnSuccess: Boolean = true): Boolean {
        state.publishCurrentHead()
        ackCommittedSource(owner, revertClock, sourceId, refreshOnSuccess)
        return true
    }
    private suspend fun ackCommittedSource(ref: ControlEntryRef, revertClock: RevertClock, sourceId: String, refreshOnSuccess: Boolean = true) = ackRelocatedExact(ref, refreshOnSuccess) { check(isSourceCommitted(sourceId, revertClock)) }
    private suspend fun ackRelocatedExact(ref: ControlEntryRef, refreshOnSuccess: Boolean = true, verifyBeforeRetry: suspend () -> Unit = {}) {
        var current = ref
        repeat(MAX_EXACT_ACK_ATTEMPTS) {
            if (state.ackControl(current.rawToken, current.version, current.index)) return Unit.also { if (refreshOnSuccess) refreshControls() }
            current = ref.relocateIn(refreshControls()) ?: return
            state.verifyOwnership()
            verifyBeforeRetry()
        }
        throw RecoverableTurnInterruptionException("Queue drifted repeatedly while acknowledging ${ref.controlOrNull?.commandId}; retaining exact wrapper.")
    }
    private suspend fun stillNeedsRecoveryResume(pos: DurablePosition, since: Long): Boolean =
        since <= pos.boundary.frontier.mainTrackIndex && !pos.paused &&
            state.storage.getLastCommitsIn(since..pos.boundary.frontier.mainTrackIndex, RECOVERY_STOP_TYPES, limit = 1, expectedRevertClock = pos.boundary.frontier.revertClock).isEmpty()
}

private suspend fun ControlStateAccess.publishCurrentHead() = runBestEffort { publishHead(storage.currentHead()) }
private inline fun runBestEffort(block: () -> Unit) { try { block() } catch (e: Exception) { if (e.isOwnershipOrStopEscape()) throw e } }
private inline fun runCapturingPostCommit(current: Exception?, block: () -> Unit): Exception? = try {
    block()
    current
} catch (next: Exception) {
    if (next.isOwnershipOrStopEscape()) throw next
    if (current == null) next else current.also { if (it !== next) it.addSuppressed(next) }
}
private fun safeSwitchRejectionCode(code: String?): String = when {
    code == SwitchLlmRejection.MinimumCapacityExceeded.name -> MIN_CAPACITY_EXCEEDED_CODE
    code != null && code in SAFE_SWITCH_CODES -> code
    else -> SwitchLlmRejection.Unsupported.name
}
private fun TurnControl.wireKind(): String = when (this) {
    is TurnControl.Steer -> "steer"
    is TurnControl.Resume -> "resume"
    is TurnControl.AwaitTimeout -> "await_timeout"
    is TurnControl.ReconfigureExecution -> "reconfigure_execution"
    is TurnControl.Compact -> "compact"
    is TurnControl.Revert -> "revert"
    is TurnControl.ProgressNote -> "progress_note"
}
private fun Throwable.isDriftEscape(): Boolean = this is ControlVersionDrift || this is PositionChanged || this is RevertClockMismatchException || this is MainTrackFrontierMismatchException
private fun Throwable.isDeterministicWriteEscape(): Boolean = isOwnershipOrStopEscape() || isDriftEscape() || this is PendingRecordMismatchException || this is DuplicateSourceEventException || this is RejectedControl || this is ManualCompactionReceiptConflictException
private fun Throwable.isOwnershipOrStopEscape(): Boolean = this is CancellationException || containsStorageHandoff() || this is RecoverableTurnInterruptionException || this is TurnInvalidException || this is TurnCancellingException || this is TurnAgentDeletedException || this is TurnErrorAlreadyCommittedException || this is AgentWriteDenied || isProviderWriteOwnershipLost()
