package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.isCurrentProgressNote
import io.github.stream29.kodex.agentruntime.contract.isStaleProgressNote
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

private val NON_ASK_COMMIT_TYPES: Set<CommitType> = CommitType.entries.toSet() - CommitType.SnapshotAskUser

internal class ControlVersionDrift(
    val expectedVersion: Long, val actualVersion: Long, val expectedIndex: Int? = null,
    message: String = "Control queue drifted: expected version=$expectedVersion index=$expectedIndex, actual version=$actualVersion.",
) : IllegalStateException(message)
internal data class ControlEntryRef(val version: Long, val index: Int, val entry: QueuedControlEntry) {
    val rawToken: String get() = entry.rawToken
    val validOrNull: QueuedControlEntry.Valid? get() = entry as? QueuedControlEntry.Valid
    val controlOrNull: TurnControl? get() = validOrNull?.control
    fun sameWrapperAs(other: QueuedControlEntry): Boolean = when (entry) {
        is QueuedControlEntry.Valid -> other is QueuedControlEntry.Valid && other.rawToken == entry.rawToken && other.control == entry.control && other.deliveryId == entry.deliveryId
        is QueuedControlEntry.Corrupted -> other is QueuedControlEntry.Corrupted && other.rawToken == entry.rawToken && other.errorMessage == entry.errorMessage && other.commandId == entry.commandId
    }
    fun matchesExact(snapshot: RawControlsSnapshot): Boolean = snapshot.version == version && snapshot.entries.getOrNull(index)?.let(::sameWrapperAs) == true
    fun requireExact(snapshot: RawControlsSnapshot) { if (!matchesExact(snapshot)) throw ControlVersionDrift(version, snapshot.version, index) }
    fun relocateIn(snapshot: RawControlsSnapshot): ControlEntryRef? =
        snapshot.entries.getOrNull(index)?.takeIf(::sameWrapperAs)?.let { ControlEntryRef(snapshot.version, index, it) }
            ?: snapshot.entries.indexOfFirst(::sameWrapperAs).takeIf { it >= 0 }?.let { ControlEntryRef(snapshot.version, it, snapshot.entries[it]) }
}
internal sealed interface ControlPreemptionScope {
    data object Sampling : ControlPreemptionScope
    data object ToolBatch : ControlPreemptionScope
    data object AwaitWait : ControlPreemptionScope
    data class ControlExecution(val owner: ControlEntryRef) : ControlPreemptionScope
}
internal sealed interface ControlPreemptionResult {
    data object Clear : ControlPreemptionResult
    data class Preempted(val by: ControlEntryRef) : ControlPreemptionResult
    data class OwnerInvalidated(val owner: ControlEntryRef, val actualVersion: Long) : ControlPreemptionResult
    val isBlocked: Boolean get() = this !is Clear
}

/** Read-only Q projection fixed to one `(version, revertClock)` snapshot for ControlLayer and inner slices. */
internal data class ControlProjection(
    val version: Long, val revertClock: RevertClock, val mode: ControlSelectionMode,
    val selected: ControlEntryRef?, val selectedKind: SelectedControlKind?, val hasDeferredProgressNote: Boolean,
    val readyNotes: List<ControlEntryRef>, val staleNotes: List<ControlEntryRef>,
    val firstMainControl: ControlEntryRef?, val firstValidCompact: ControlEntryRef?,
    val firstValidTrailingCompact: ControlEntryRef?, val terminalExits: Map<ScriptRunRef, DynamicEventBody.ScriptRunExited>,
) {
    val requiresOpenTurn: Boolean get() = selectedKind == SelectedControlKind.MainControl
    val yieldsToolBatch: Boolean get() = mode == ControlSelectionMode.ToolPending && (firstValidTrailingCompact != null ||
        (selectedKind == SelectedControlKind.MainControl && (selected?.controlOrNull is TurnControl.Revert || (selected != null && selected.index == firstValidCompact?.index))))
    fun terminalExitFor(ref: ScriptRunRef, inbound: EventOutcome.Occurred? = null): DynamicEventBody.ScriptRunExited? = inbound.terminalExit()?.takeIf { it.terminalId == ref } ?: terminalExits[ref]
    fun terminalExitsFor(refs: Set<ScriptRunRef>, inbound: EventOutcome.Occurred? = null): Map<ScriptRunRef, DynamicEventBody.ScriptRunExited> = buildMap { for (ref in refs) terminalExitFor(ref, inbound)?.let { put(ref, it) } }
    fun requireSameVersion(latest: RawControlsSnapshot) { if (latest.version != version) throw ControlVersionDrift(version, latest.version, selected?.index) }
    fun reverifySelected(latest: RawControlsSnapshot): ControlEntryRef? = also { requireSameVersion(latest) }.selected?.also { it.requireExact(latest) }
}

/** Pre-commit resolved target snapshot for ReconfigureExecution; never re-resolves relative cwd against post-state. */
internal data class ReconfigureExpectation(
    val beforeBoundary: ExecutionBoundary, val beforePhase: AgentState, val beforePaused: Boolean,
    val beforeAsks: List<AskUserEntry>, val previousSettings: KodexAgentSettings,
    val targetSettings: KodexAgentSettings, val targetUnchanged: Boolean,
    val resumeIntent: Boolean?, val previousCursor: AcpSessionCursor? = null,
) {
    val beforePending: List<PendingRecord> get() = beforeBoundary.pending.items
    val requiresLifecycleWrite: Boolean get() = reconfigureNeedsLifecycleWrite(resumeIntent, beforePhase, beforePaused)
}
internal sealed interface ReconfigureVerification {
    data class AppliedWithCommit(val applied: KodexAgentSettings, val compacted: Boolean, val invalidated: Boolean) : ReconfigureVerification
    data object VerifiedNoOp : ReconfigureVerification
    data object Unconfirmed : ReconfigureVerification
}

internal val ManualCompactionSettlementLookup.isConflict: Boolean
    get() = this is ManualCompactionSettlementLookup.NarrowIntentConflict || this is ManualCompactionSettlementLookup.LegacySourceConflict ||
        this is ManualCompactionSettlementLookup.PreReclaimIntentConflict || this is ManualCompactionSettlementLookup.PreReclaimSourceConflict
internal fun reconfigureNeedsLifecycleWrite(resume: Boolean?, phase: AgentState, paused: Boolean): Boolean = when (resume) {
    null -> false
    false -> !paused && phase.canRequestLlm
    true -> paused || phase is AgentState.Completed || phase is AgentState.AwaitPending
}
internal fun RawControlsSnapshot.readyProgressNotes(revertClock: RevertClock): List<ControlEntryRef> =
    entries.withIndex().filter { (_, e) -> e.isCurrentProgressNote(revertClock) }.map { (i, e) -> ControlEntryRef(version, i, e) }
internal suspend fun isPendingManualCompact(command: TurnControl.Compact, position: DurablePosition, storage: KodexAgentStorage): Boolean {
    if (command.commandId.isBlank() || '\u0000' in command.commandId || !command.matchesRevertClock(position.boundary.through.revertClock)) return false
    val lookup = storage.lookupManualCompactionSettlement(command.commandId, command.resumeIntent(), position.boundary.through)
    return lookup is ManualCompactionSettlementLookup.None || lookup is ManualCompactionSettlementLookup.PreReclaimed
}

internal suspend fun projectControls(position: DurablePosition, snapshot: RawControlsSnapshot, storage: KodexAgentStorage): ControlProjection {
    val revertClock = position.boundary.frontier.revertClock
    val picked = selectRunnable(position.execution.state, position.execution.pending, snapshot, revertClock)
    val v = snapshot.version
    val validPrefix = snapshot.validPrefixBeforeCorrupted()
    val firstMain = validPrefix.firstMainRef(v)
    val firstCompact = validPrefix.firstValidCompactRef(v, position, storage)
    return ControlProjection(
        v, revertClock, selectionModeFor(position.execution.state), picked?.let { ControlEntryRef(v, it.index, it.entry) },
        picked?.kind(revertClock), picked?.hasDeferredProgressNote == true, snapshot.readyProgressNotes(revertClock),
        snapshot.entries.withIndex().filter { (_, e) -> e.isStaleProgressNote(revertClock) }.map { (i, e) -> ControlEntryRef(v, i, e) },
        firstMain, firstCompact, firstCompact?.takeIf { firstMain == null || it.index > firstMain.index }, snapshot.terminalExits(revertClock),
    )
}

internal suspend fun checkControlPreemption(
    position: DurablePosition, snapshot: RawControlsSnapshot, storage: KodexAgentStorage,
    admission: ExecutionAdmission, scope: ControlPreemptionScope,
): ControlPreemptionResult {
    val revertClock = position.boundary.frontier.revertClock
    val v = snapshot.version
    val validPrefix = snapshot.validPrefixBeforeCorrupted()
    if (scope is ControlPreemptionScope.ControlExecution) {
        val relocated = scope.owner.relocateIn(snapshot)?.takeIf { isOwnerControlValid(it, position, storage, admission) } ?: return ControlPreemptionResult.OwnerInvalidated(scope.owner, v)
        return validPrefix.withIndex().firstOrNull { (idx, entry) -> idx < relocated.index && (entry.control as? TurnControl.Revert)?.targetRevertClock == revertClock }
            ?.let { ControlPreemptionResult.Preempted(ControlEntryRef(v, it.index, it.value)) } ?: ControlPreemptionResult.Clear
    }
    if (scope == ControlPreemptionScope.ToolBatch) {
        val firstMain = validPrefix.firstMainRef(v)
        return if ((firstMain?.controlOrNull as? TurnControl.Revert)?.targetRevertClock == revertClock) ControlPreemptionResult.Preempted(firstMain)
        else validPrefix.firstValidCompactRef(v, position, storage)?.let(ControlPreemptionResult::Preempted) ?: ControlPreemptionResult.Clear
    }
    val steerEvidence = preloadSteerEvidence(validPrefix, position, storage)
    var behindResumeBarrier = false
    for ((idx, entry) in validPrefix.withIndex()) {
        val command = entry.control
        if (!command.matchesRevertClock(revertClock)) continue
        val preempts = when (command) {
            is TurnControl.ProgressNote -> false
            is TurnControl.Resume -> false.also { behindResumeBarrier = true }
            is TurnControl.Compact -> isPendingManualCompact(command, position, storage)
            is TurnControl.Revert -> !behindResumeBarrier
            is TurnControl.AwaitTimeout -> scope == ControlPreemptionScope.AwaitWait && !behindResumeBarrier && command.matchesActiveWait(position.execution.state, revertClock)
            is TurnControl.Steer -> !behindResumeBarrier && isActionableSteer(entry, command, position, storage, steerEvidence)
            is TurnControl.ReconfigureExecution -> !behindResumeBarrier && isActionableReconfigure(command, position, admission)
        }
        if (preempts) return ControlPreemptionResult.Preempted(ControlEntryRef(v, idx, entry))
    }
    return ControlPreemptionResult.Clear
}

/** Verifies post-delegation ReconfigureExecution against pre-resolved [expectation], `(e, k)`, 3-valued intent, and exact group. */
internal suspend fun verifyReconfigureOutcome(
    expectation: ReconfigureExpectation, after: DurablePosition, storage: KodexAgentStorage,
): ReconfigureVerification {
    val unconfirmed = ReconfigureVerification.Unconfirmed
    val before = expectation.beforeBoundary
    val beforeE = before.frontier.revertClock
    if (after.boundary.frontier.revertClock != beforeE || after.boundary.frontier.turnClock != before.frontier.turnClock || after.boundary.status != before.status) return unconfirmed
    if (after.boundary == before) {
        val noOp = expectation.targetUnchanged && !expectation.requiresLifecycleWrite && after.settings == expectation.previousSettings && after.paused == expectation.beforePaused
        return if (noOp) ReconfigureVerification.VerifiedNoOp else unconfirmed
    }
    val beforeHead = before.through.headIndex
    val targetIndex = after.boundary.frontier.mainTrackIndex
    if ((expectation.targetUnchanged && !expectation.requiresLifecycleWrite) || beforeHead == Long.MAX_VALUE || targetIndex <= beforeHead || after.execution.pending.isNotEmpty() ||
        storage.hasNonAskCommitsIn((beforeHead + 1L)..<targetIndex, beforeE) || storage.hasNonAskCommitsIn((targetIndex + 1L)..after.boundary.through.headIndex, beforeE)
    ) return unconfirmed
    val group = storage.getCommitsIn(targetIndex..targetIndex, expectedRevertClock = beforeE)
    if (group.isEmpty() || !group.indices.all { i -> group[i].partIndex == i }) return unconfirmed
    val commits = group.map { it.commit }
    val beforePending = expectation.beforePending
    val settingsIdx = if (beforePending.isEmpty()) 0 else beforePending.size + 1
    if (commits.size <= settingsIdx) return unconfirmed
    val settled = if (beforePending.isEmpty()) emptyList() else {
        if ((commits[0] as? Snapshot.PendingTools)?.items?.isEmpty() != true) return unconfirmed
        commits.subList(1, settingsIdx).mapIndexed { i, part -> (part as? AgentCommit.CompletedTool)?.takeIf { matchesSettledAwait(beforePending[i], it) } ?: return unconfirmed }
    }
    val applied = (commits[settingsIdx] as? KodexAgentSettings)?.takeIf { after.settings == it } ?: return unconfirmed
    val tail = commits.subList(settingsIdx + 1, commits.size)
    val compacted = tail.count { it is CompactionPoint }
    val invalidations = tail.count { it is Continuation.Invalid }
    val resumes = tail.filterIsInstance<Resume>()
    val asks = tail.filterIsInstance<AskUserSnapshot>()
    val tailValid = compacted + invalidations + resumes.size + asks.size == tail.size && compacted <= 1 && invalidations <= 1 && resumes.size <= 1 && asks.size <= 1 &&
        resumes.none { it.reason == ResumeReason.Recovery } && !(expectation.targetUnchanged && (compacted > 0 || invalidations > 0 || asks.isNotEmpty())) &&
        (asks.isEmpty() || matchesAcpUnbindAskSnapshot(expectation, targetIndex, beforeE, asks.single(), storage))
    if (!tailValid || !matchesReconfigureTargetSettings(expectation, applied, compacted == 1)) return unconfirmed
    val expectedResume = when (expectation.resumeIntent) {
        true -> settled.isNotEmpty() || expectation.beforePhase.canResume(ResumeReason.UserRequest)
        false -> false
        null -> (expectation.beforePhase as? AgentState.AwaitPending)?.let { it.hasImmediateOutcome || settled.any(AgentCommit.CompletedTool::isDeliveredAwaitOutcome) }
            ?: (expectation.beforePhase.canRequestLlm && !expectation.beforePaused)
    }
    val lifecycleOk = when {
        expectedResume -> applied.pausedThrough == null && after.execution.state.canRequestLlm && !after.paused
        expectation.beforePhase.canRequestLlm || settled.isNotEmpty() -> resumes.isEmpty() && after.paused &&
            (applied.pausedThrough == targetIndex || (settled.isEmpty() && expectation.beforePaused && applied.pausedThrough == expectation.previousSettings.pausedThrough))
        else -> resumes.isEmpty() && (applied.pausedThrough == expectation.previousSettings.pausedThrough || applied.pausedThrough == targetIndex) &&
            (!after.execution.state.canRequestLlm || after.paused)
    }
    return if (lifecycleOk) ReconfigureVerification.AppliedWithCommit(applied, compacted == 1, invalidations == 1) else unconfirmed
}

internal fun List<AgentCommit.Steerable>.containsObjectiveEvent(): Boolean = any {
    it is StableScriptRunExitedEvent || it is StableSubagentCompletedEvent || it is StableSubagentAskEvent || it is Work.Event || it is StableScheduleEvent || it is StableAskUserEvent
}
internal fun MainTrackFrontier.turnFailureSourceId(): String = "turn-failure:${revertClock.value}:${turnClock.value}"
internal suspend fun TurnControl.Steer.liveSteerEvents(pos: DurablePosition, storage: KodexAgentStorage, preloadedAbsorbed: Set<ScriptRunRef>? = null): List<AgentCommit.Steerable> {
    val dynamic = storage as? DynamicEventAgentStorage
    val liveAsks = events.filter { it !is StableSubagentAskEvent || dynamic?.isPendingSubagentAsk(it) == true }
    val absorbed = preloadedAbsorbed ?: liveAsks.terminalExitCandidateRefs().takeIf { it.isNotEmpty() }
        ?.let { storage.findAbsorbedTerminalRefs(pos.boundary.frontier.revertClock, pos.boundary.through.headIndex, it) }.orEmpty()
    return if (absorbed.isEmpty()) liveAsks else liveAsks.filter { it !is StableScriptRunExitedEvent || it.terminalId?.let { id -> id !in absorbed } ?: true }
}
internal fun isSettingsContinuationReused(
    previous: KodexAgentSettings, current: KodexAgentSettings, previousCursor: AcpSessionCursor?, currentCursor: AcpSessionCursor?,
    compacted: Boolean = false, invalidated: Boolean = false,
): Boolean = !compacted && !invalidated && previous.cwd == current.cwd && when (val prevRunner = previous.runner) {
    is AgentRunnerSettings.Acp -> (current.runner as? AgentRunnerSettings.Acp)?.let { curRunner ->
        prevRunner.providerConfig.value.clientConfigId == curRunner.providerConfig.value.clientConfigId &&
            previousCursor != null && currentCursor != null && currentCursor.externalSessionId == previousCursor.externalSessionId &&
            currentCursor.clientConfigId == previousCursor.clientConfigId && currentCursor.cwd == previousCursor.cwd
    } == true
    is AgentRunnerSettings.Responses, is AgentRunnerSettings.Gemini ->
        current.runner.wireKind == prevRunner.wireKind && previous.windowId == current.windowId && previous.windowNumber == current.windowNumber
}

private suspend fun KodexAgentStorage.hasNonAskCommitsIn(range: LongRange, revertClock: RevertClock): Boolean =
    !range.isEmpty() && countCommitsIn(range, NON_ASK_COMMIT_TYPES, revertClock) > 0
private suspend fun matchesAcpUnbindAskSnapshot(
    expectation: ReconfigureExpectation, targetIndex: Long, revertClock: RevertClock, snapshot: AskUserSnapshot, storage: KodexAgentStorage,
): Boolean = expectation.previousCursor?.let { cursor ->
    val prevAsks = if (targetIndex == expectation.beforeBoundary.through.headIndex + 1L) expectation.beforeAsks
    else (storage.getLastCommitsIn(1L..(targetIndex - 1L), setOf(CommitType.SnapshotAskUser), 1, revertClock).lastOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty()
    unbindAcpNativeAsks(prevAsks, cursor.externalSessionId) == snapshot.entries
} == true
private fun matchesSettledAwait(rec: PendingRecord, tool: AgentCommit.CompletedTool): Boolean = when (rec) {
    is PendingAwait -> tool is StableAwait && tool.callId == rec.callId && tool.itemId == rec.itemId && tool.arguments == rec.arguments
    is PendingSpawnTerminalAwait -> tool is StableSpawnTerminal && tool.callId == rec.callId && tool.itemId == rec.itemId && tool.arguments == rec.arguments
    else -> false
}
private fun matchesReconfigureTargetSettings(expectation: ReconfigureExpectation, applied: KodexAgentSettings, compacted: Boolean): Boolean {
    val exp = expectation.targetSettings
    val baseOk = applied.copy(windowNumber = exp.windowNumber, previousWindowId = exp.previousWindowId, windowId = exp.windowId, privateInvalidThrough = exp.privateInvalidThrough, pausedThrough = exp.pausedThrough) == exp
    val windowOk = if (compacted) applied.windowNumber == exp.windowNumber + 1L && applied.previousWindowId == exp.windowId && applied.windowId.isNotBlank() && applied.windowId != exp.windowId
    else applied.windowNumber == exp.windowNumber && applied.previousWindowId == exp.previousWindowId && applied.windowId == exp.windowId
    val prevInvalid = expectation.previousSettings.privateInvalidThrough
    val appliedInvalid = applied.privateInvalidThrough
    return baseOk && windowOk && if (expectation.targetUnchanged) appliedInvalid == prevInvalid
    else prevInvalid == null || (appliedInvalid != null && appliedInvalid >= prevInvalid)
}
private fun AgentCommit.CompletedTool.isDeliveredAwaitOutcome(): Boolean = when (this) {
    is StableAwait -> (result as? StableAwaitEventResult.Output)?.value?.let { !it.interrupted && it.retiredReason == null && it.deliveryFailedReason == null && (it.timedOut || it.eventId != null) } == true
    is StableSpawnTerminal -> (result as? StableSpawnTerminalResult.Output)?.value.isFinalExit
    else -> false
}
private fun List<QueuedControlEntry.Valid>.firstMainRef(version: Long): ControlEntryRef? =
    withIndex().firstOrNull { it.value.control !is TurnControl.ProgressNote }?.let { ControlEntryRef(version, it.index, it.value) }
private suspend fun List<QueuedControlEntry.Valid>.firstValidCompactRef(version: Long, position: DurablePosition, storage: KodexAgentStorage): ControlEntryRef? =
    withIndex().firstOrNull { (_, entry) -> (entry.control as? TurnControl.Compact)?.let { isPendingManualCompact(it, position, storage) } == true }?.let { ControlEntryRef(version, it.index, it.value) }
private data class SteerPreemptionEvidence(val committedSourceIds: Set<String>, val absorbedRefs: Set<ScriptRunRef>)
private suspend fun preloadSteerEvidence(entries: List<QueuedControlEntry.Valid>, position: DurablePosition, storage: KodexAgentStorage): SteerPreemptionEvidence {
    val revertClock = position.boundary.frontier.revertClock
    val steers = entries.filter { (it.control as? TurnControl.Steer)?.matchesRevertClock(revertClock) == true }
    val sourceIds = steers.mapNotNullTo(HashSet()) { it.steerSourceEventIdOrNull() }
    val candidateRefs = steers.flatMapTo(HashSet()) { (it.control as TurnControl.Steer).events.terminalExitCandidateRefs() }
    return SteerPreemptionEvidence(
        if (sourceIds.isEmpty()) emptySet() else storage.findCommittedSourceEventIds(sourceIds, revertClock),
        if (candidateRefs.isEmpty()) emptySet() else storage.findAbsorbedTerminalRefs(revertClock, position.boundary.through.headIndex, candidateRefs),
    )
}
private suspend fun isActionableSteer(entry: QueuedControlEntry.Valid, steer: TurnControl.Steer, position: DurablePosition, storage: KodexAgentStorage, evidence: SteerPreemptionEvidence): Boolean {
    val pending = position.execution.pending
    steer.bodylessRevocationEventIdOrNull()?.let { return pending.hasActiveAwaitForEvent(it) }
    if (entry.steerSourceEventIdOrNull() in evidence.committedSourceIds) return false
    steer.pureListenerEventIdOrNull(storage.agentId)?.let { if (!pending.hasActiveAwaitForEvent(it)) return false }
    return steer.liveSteerEvents(position, storage, evidence.absorbedRefs).isNotEmpty()
}
private suspend fun isActionableReconfigure(command: TurnControl.ReconfigureExecution, position: DurablePosition, admission: ExecutionAdmission): Boolean =
    position.settings?.let { !admission.isUnchangedForSampling(it, command.intent) || reconfigureNeedsLifecycleWrite(command.resume, position.execution.state, position.paused) } ?: true
private suspend fun isOwnerControlValid(owner: ControlEntryRef, position: DurablePosition, storage: KodexAgentStorage, admission: ExecutionAdmission): Boolean {
    val valid = owner.validOrNull ?: return false
    val revertClock = position.boundary.frontier.revertClock
    val command = valid.control
    if (!command.matchesRevertClock(revertClock)) return false
    return when (command) {
        is TurnControl.ProgressNote, is TurnControl.Revert -> command.targetRevertClock == revertClock
        is TurnControl.Compact -> isPendingManualCompact(command, position, storage)
        is TurnControl.AwaitTimeout -> command.matchesActiveWait(position.execution.state, revertClock)
        is TurnControl.ReconfigureExecution -> isActionableReconfigure(command, position, admission)
        is TurnControl.Steer -> isActionableSteer(valid, command, position, storage, preloadSteerEvidence(listOf(valid), position, storage))
        is TurnControl.Resume -> explicitResumeSourceOrNull(command.commandId, valid.deliveryId, command.reason, command.interruptedAtIndex)
            ?.let { storage.findExplicitResumeReceipt(it, position.boundary.through) is ExplicitResumeReceipt.NotFound } ?: true
    }
}
