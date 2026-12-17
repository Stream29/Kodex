package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparation
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparationResult
import io.github.stream29.kodex.agentstate.contract.SwitchIncrementalReplay
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.SwitchPendingSettlementPreparer
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySource
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchMode
import io.github.stream29.kodex.agentstorage.contract.ext.switchHandoffAt
import io.github.stream29.kodex.agentstorage.contract.ext.unclippedWindowAt
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Commits already claimed Steer events in queue order at an owned safe point. */
@OptIn(ExperimentalUuidApi::class)
public suspend fun ProviderHost.consumeSteer(events: List<AgentCommit.Steerable>): Int {
    val frontier = ownedFrontier()
    if (events.isEmpty()) return frontier.mainTrackIndex
    val index = frontier.mainTrackIndex
    check(index >= 0) { "Steering requires initialized settings." }
    when (val state = storage.getStateAt(frontier.revertClock, index)) {
        is AgentState.ToolPending, is AgentState.AwaitPending -> error("Cannot steer while $state.")
        else -> Unit
    }

    // A batch has at most one settings snapshot. Only the final request-facing turn ID of
    // this already-claimed batch is needed; the durable turn fence stays unchanged.
    var startsNewTurn = storage.lastTypeAt(frontier, AgentCommitType.TurnStartBoundaryTypes) in
        AgentCommitType.TurnTerminalTypes
    var rotateTurnId = false
    for (event in events) {
        val type = event.commitType
        when {
            type in AgentCommitType.TurnTerminalTypes -> startsNewTurn = true
            type in AgentCommitType.TurnStartBoundaryTypes &&
                type != AgentCommitType.AssistantMessageCommentary -> {
                rotateTurnId = rotateTurnId || startsNewTurn
                startsNewTurn = false
            }
            type == AgentCommitType.AssistantMessageCommentary -> startsNewTurn = false
        }
    }
    val commits = if (rotateTurnId) {
        listOf(storage.settingsAt(frontier).copy(turnId = Uuid.generateV7().toString())) + events
    } else {
        events
    }
    return commit(frontier, commits)
}

/** Resume interrupts only ordinary calls; ClearPending also interrupts waits. */
public suspend fun ProviderHost.clearInterruptedPending(
    provider: AgentLlmProvider,
    includeAwaits: Boolean,
    onCommitted: (Int) -> Unit = {},
): Int {
    requireActiveTurn()
    return provider.clearPending(this, "tool execution interrupted before completion", includeAwaits, onCommitted)
}

public suspend fun ProviderHost.compactAtSafePoint(
    provider: AgentLlmProvider,
    prefixSource: AgentContextPrefixSource,
    trigger: CompactionTrigger,
    reason: CompactionReason,
    phase: CompactionPhase,
): Int {
    val frontier = ownedFrontier()
    check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
        "Cannot compact empty history or history with pending tools."
    }
    return provider.compact(this, prefixSource, trigger, reason, phase)
}

/** Updates only non-execution settings; execution bindings are changed via [switchLlm]. */
public suspend fun MutableKodexAgentStorage.compareAndSetSettings(
    expect: KodexAgentSettings, update: KodexAgentSettings, clock: Clock,
): Boolean {
    try {
        var matched = false
        patchSettingsIfAt(currentHead().revertClock, timestamp = clock.now()) { current ->
            if (current != expect) return@patchSettingsIfAt null
            require(expect.cwd == update.cwd && expect.runner == update.runner) {
                "Use switchLlm to change cwd or runner."
            }
            matched = true
            update
        }
        return matched
    } catch (_: RevertClockMismatchException) {
        return false
    }
}

/**
 * Validates replay at an owned safe point. Commits settings, optional checkpoint and continuation
 * changes together with the explicit operation's successor. A rejection does not advance history.
 */
public suspend fun ProviderHost.switchLlm(
    request: SwitchLlmRequest,
    targetCodec: SwitchCodec,
    settlementPreparer: SwitchPendingSettlementPreparer? = null,
    commitPreparation: SwitchCommitPreparation? = null,
): SwitchLlmResult = try {
    switchAt(ownedFrontier(), request, targetCodec, settlementPreparer, commitPreparation)
} catch (failure: RevertClockMismatchException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
} catch (failure: MainTrackFrontierMismatchException) {
    if (failure.isProviderWriteOwnershipLost()) throw failure
    SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
} catch (failure: ProviderUnavailableException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, openAiFailureSummary(failure))
}

    private suspend fun ProviderHost.switchAt(
        frontier: MainTrackFrontier,
        request: SwitchLlmRequest,
        targetCodec: SwitchCodec,
        settlementPreparer: SwitchPendingSettlementPreparer?,
        commitPreparation: SwitchCommitPreparation?,
    ): SwitchLlmResult {
        val index = frontier.mainTrackIndex
        val revertClock = frontier.revertClock
        val expectedEpoch = request.expectedRevertClock
        if (expectedEpoch != null && revertClock != expectedEpoch) {
            return SwitchLlmResult.Rejected(
                SwitchLlmRejection.StaleEpoch,
                "Timeline epoch mismatch: expected ${expectedEpoch.value}, actual ${revertClock.value}.",
            )
        }
        val source = if (index >= 0) storage.settingsAtOrNull(frontier) else null
        if (source == null) {
            return SwitchLlmResult.Rejected(
                SwitchLlmRejection.InvalidState, "Execution switching requires initialized settings.",
            )
        }
        val head = storage.currentHead()
        if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
        val replayThrough = head.headIndex
        if (replayThrough < index) {
            throw MainTrackFrontierMismatchException(frontier.turnClock, index, frontier)
        }
        val pending: List<PendingRecord> = when (val phase = storage.getStateAt(revertClock, index)) {
            is AgentState.ToolPending -> phase.events
            is AgentState.AwaitPending -> phase.events
            else -> emptyList()
        }
        if (request.resume != null && pending.isNotEmpty()) {
            return SwitchLlmResult.Rejected(
                SwitchLlmRejection.InvalidState, "Cannot change execution configuration while tools or awaits are pending.",
            )
        }
        val target = source.copy(cwd = request.cwd, runner = source.switchRunner(request))
        val activeContinuation = storage.activeContinuationWithOrdinalAt(revertClock, index)
        val canReuseWithoutDelta = activeContinuation != null &&
            targetCodec.canReuseContinuation(source, activeContinuation.cursor, request)
        val successor = when (request.resume) {
            true -> StableResume(ResumeReason.ExecutionReconfigured, request.commandId)
            false -> StableAgentCompleted(AgentCompletionOutcome.Success)
            null -> null
        }
        if (target == source && (canReuseWithoutDelta || activeContinuation == null)) {
            if (successor != null) {
                val commitIndex = commit(frontier, listOf(target, successor))
                return SwitchLlmResult.Applied(commitIndex, compacted = false, continuationReused = canReuseWithoutDelta)
            }
            val actual = ownedFrontier()
            return if (actual == frontier) {
                SwitchLlmResult.Applied(index, compacted = false, continuationReused = canReuseWithoutDelta)
            } else {
                SwitchLlmResult.Rejected(
                    SwitchLlmRejection.FrontierChanged, "Main-track frontier mismatch: expected $frontier, actual $actual.",
                )
            }
        }

        val delta: List<AgentCommit> = if (pending.isEmpty()) {
            emptyList()
        } else {
            val prepared = if (settlementPreparer != null) {
                settlementPreparer.prepare(frontier, pending)
            } else {
                prepareDefaultSwitchSettlement(pending)
            }
            require(prepared.none { it is UnstableSnapshot || it is KodexAgentSettings || it is StableError }) {
                "Prepared switch settlement must contain only stable settlement records."
            }
            prepared
        }
        val deltaInvalidatesContinuation = delta.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes }
        val reuse = canReuseWithoutDelta && !deltaInvalidatesContinuation

        val deltaClean = delta.filter { it.commitType in AgentCommitType.CleanEventTypes }
        val persisted = storage.unclippedWindowAt(replayThrough, revertClock)
        val projectedWindow = persisted.map { it.commit } + deltaClean
        val incremental = if (reuse) {
            val suffixBeforeDelta = storage.getCommitsIn(
                activeContinuation.index..replayThrough,
                AgentCommitType.CleanEventTypes,
                revertClock,
            ).filter {
                it.index > activeContinuation.index || it.ordinal > activeContinuation.ordinal
            }.map { it.commit }
            val continuationTurnId = storage.settingsAtOrNull(
                frontier.copy(mainTrackIndex = activeContinuation.index),
            )?.turnId
            SwitchIncrementalReplay(
                continuation = activeContinuation.cursor,
                continuationTurnId = continuationTurnId,
                suffix = suffixBeforeDelta + deltaClean,
            )
        } else {
            null
        }
        val checkpointProviderId = if (projectedWindow.any { it is StableContextCompaction }) {
            storage.getLastCommitsIn(0..replayThrough, AgentCommitType.CompactionCheckpointTypes, 1, revertClock)
                .lastOrNull()?.index
                ?.let { storage.settingsAtOrNull(frontier.copy(mainTrackIndex = it)) }
                ?.let { (it.runner as? AgentRunnerSettings.Responses)?.providerConfig?.providerId }
        } else {
            null
        }
        val sourceHistory = SwitchReplaySource(storage, replayThrough, revertClock) {
            val actual = ownedFrontier()
            if (actual != frontier) throw MainTrackFrontierMismatchException(frontier.turnClock, index, actual)
        }
        val selected = when (val result = targetCodec.validateReplay(
            SwitchReplayInput(
                projectedWindow, incremental, persisted, sourceHistory,
                validateTurnPrefix = request.resume == null || source.cwd == target.cwd,
            ),
            request,
            target,
            checkpointProviderId,
        )) {
            is SwitchReplayRejection ->
                return SwitchLlmResult.Rejected(SwitchLlmRejection.MigrationFailed, result.detail, result.reason)
            is SwitchReplaySelection -> result
        }
        val selectedReuse = selected.continuationReused
        check(!selectedReuse || reuse)
        val next = if (selected.checkpoint != null) target.nextContextWindow() else target
        // A switch back to ACP must also retire the previous Responses view.
        val marker = selected.handoff ?: storage.switchHandoffAt(replayThrough, revertClock)?.let {
            StableSwitchHandoff(SwitchMode.Replay, 0, accepted = true)
        }
        sourceHistory.requireCurrent()
        selected.verifyTarget()

        var onCommitFailed: (suspend (Boolean) -> Unit)? = null
        if (commitPreparation != null) {
            when (val prep = commitPreparation.beforeCommit(source, next, activeContinuation?.cursor, selectedReuse)) {
                is SwitchCommitPreparationResult.Ready -> onCommitFailed = prep.onCommitFailed
                is SwitchCommitPreparationResult.Rejected ->
                    return SwitchLlmResult.Rejected(prep.reason, prep.detail)
            }
        }

        val commits = buildList {
            if (pending.isNotEmpty()) {
                add(UnstableSnapshot(emptyList()))
                addAll(delta)
            }
            selected.checkpoint?.let { add(it) }
            add(next)
            if (selected.checkpoint != null) add(LlmRequestMeta.Compaction(0))
            if (!selectedReuse && activeContinuation != null) {
                add(StableContinuationInvalid(reason = "switch_llm"))
            }
            marker?.let { add(it) }
            successor?.let { add(it) }
        }
        val commitIndex = try {
            commit(frontier, commits, replayThrough = replayThrough)
        } catch (failure: Throwable) {
            val outcomeUnknown = failure !is RevertClockMismatchException &&
                failure !is MainTrackFrontierMismatchException
            onCommitFailed?.let { compensate ->
                withContext(NonCancellable) {
                    try {
                        compensate(outcomeUnknown)
                    } catch (compensationFailure: Throwable) {
                        if (compensationFailure !== failure) failure.addSuppressed(compensationFailure)
                    }
                }
            }
            throw failure
        }
        if (next != source || (activeContinuation != null && !selectedReuse)) resetTurnSession()
        return SwitchLlmResult.Applied(commitIndex, compacted = selected.checkpoint != null, continuationReused = selectedReuse)
    }

private data class ActiveContinuationRecord(
    val index: Int,
    val ordinal: Int,
    val cursor: ContinuationCursor,
)

private suspend fun KodexAgentStorage.activeContinuationWithOrdinalAt(
    revertClock: RevertClock,
    throughIndex: Int,
): ActiveContinuationRecord? {
    if (throughIndex < 0) return null
    val contextStart = getLastCommitsIn(
        0..throughIndex, AgentCommitType.CompactionCheckpointTypes, 1, revertClock,
    ).lastOrNull()?.index ?: 0
    val latest = getLastCommitsIn(
        contextStart..throughIndex, AgentCommitType.ContinuationTypes, 1, revertClock,
    ).lastOrNull() ?: return null
    val continuation = latest.commit as? StableContinuation ?: return null
    if (continuation.revertClock != revertClock.value) return null
    if (latest.index < throughIndex && countCommitsIn(
            (latest.index + 1)..throughIndex,
            AgentCommitType.ContinuationInvalidatingTypes,
            revertClock,
        ) > 0
    ) {
        return null
    }
    return ActiveContinuationRecord(latest.index, latest.ordinal, continuation.cursor)
}

private fun prepareDefaultSwitchSettlement(pending: List<PendingRecord>): List<AgentCommit> {
    check(pending.none { it is PendingSpawnTerminalAwait }) {
        "Settling PendingSpawnTerminalAwait during switch requires an explicit SwitchPendingSettlementPreparer."
    }
    return pending.mapNotNull { record ->
        val message = when (record) {
            is PendingAwait -> "await interrupted due to execution reconfiguration"
            else -> "tool execution interrupted due to execution reconfiguration"
        }
        record.toFailedCommitOrNull(message)
    }
}

private suspend fun ProviderHost.ownedFrontier(): MainTrackFrontier {
    requireActiveTurn()
    return currentFrontier()
}

private suspend fun KodexAgentStorage.settingsAt(frontier: MainTrackFrontier): KodexAgentSettings =
    checkNotNull(settingsAtOrNull(frontier)) { "No settings are visible at index ${frontier.mainTrackIndex}." }

private suspend fun KodexAgentStorage.settingsAtOrNull(frontier: MainTrackFrontier): KodexAgentSettings? =
    getLastCommitsIn(0..frontier.mainTrackIndex, AgentCommitType.SettingsTypes, 1, frontier.revertClock)
        .lastOrNull()?.commit as? KodexAgentSettings

private suspend fun KodexAgentStorage.lastTypeAt(
    frontier: MainTrackFrontier,
    types: Set<AgentCommitType>,
): AgentCommitType? =
    getLastCommitsIn(0..frontier.mainTrackIndex, types, 1, frontier.revertClock).lastOrNull()?.commit?.commitType

private fun KodexAgentSettings.switchRunner(request: SwitchLlmRequest): AgentRunnerSettings =
    when (val target = request.providerConfig) {
        is AgentProviderConfig.Acp -> AgentRunnerSettings.Acp(target)
        is AgentProviderConfig.Gemini -> AgentRunnerSettings.Gemini(target)
        is AgentProviderConfig.Responses -> {
            val source = runner as? AgentRunnerSettings.Responses
            val sameBinding = source?.takeIf {
                cwd == request.cwd && it.providerConfig.providerId == target.providerId
            }
            (request.responsesOptions ?: source ?: AgentRunnerSettings.Responses(target)).copy(
                providerConfig = target,
                installationId = sameBinding?.installationId,
                sessionId = sameBinding?.sessionId,
            )
        }
    }
