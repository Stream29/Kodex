package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.contract.ext.*
import io.github.stream29.kodex.agentstate.contract.switchCommits

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparation
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparationResult
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Commits already claimed Steer events in queue order at an owned safe point. */
@OptIn(ExperimentalUuidApi::class)
public suspend fun ProviderHost.consumeSteer(events: List<AgentCommit.Steerable>): Long {
    val frontier = ownedFrontier()
    if (events.isEmpty()) return frontier.mainTrackIndex
    val index = frontier.mainTrackIndex
    check(index > 0) { "Steering requires initialized settings." }
    val state = storage.getStateAt(frontier.revertClock, index)
    when (state) {
        is AgentState.ToolPending, is AgentState.AwaitPending -> error("Cannot steer while $state.")
        else -> Unit
    }

    // A batch has at most one settings snapshot. Only the final request-facing turn ID of
    // this already-claimed batch is needed; the durable turn fence stays unchanged.
    val rotateTurnId = state is AgentState.Completed
    val commits = if (rotateTurnId) {
        listOf(storage.settingsAt(frontier).copy(turnId = Uuid.generateV7().toString())) + events
    } else {
        events
    }
    return commit(frontier, commits)
}

public suspend fun ProviderHost.compactAtSafePoint(
    provider: AgentLlmProvider,
    prefixSource: AgentContextPrefixSource,
    trigger: CompactionTrigger,
    reason: CompactionReason,
    phase: CompactionPhase,
): Long {
    val frontier = ownedFrontier()
    check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
        "Cannot compact empty history or history with pending tools."
    }
    return provider.compact(this, prefixSource, trigger, reason, phase)
}

/**
 * Validates replay at an owned safe point. Commits settings, optional checkpoint and continuation
 * changes together with the explicit operation's successor. A rejection does not advance history.
 */
public suspend fun ProviderHost.switchLlm(
    request: SwitchLlmRequest,
    targetCodec: SwitchCodec,
    commitPreparation: SwitchCommitPreparation? = null,
): SwitchLlmResult = try {
    switchAt(ownedFrontier(), request, targetCodec, commitPreparation)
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
    val source = if (index > 0) storage.settingsAtOrNull(frontier) else null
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
    if (pending.isNotEmpty()) {
        return SwitchLlmResult.Rejected(
            SwitchLlmRejection.InvalidState, "Cannot change execution configuration while tools or awaits are pending.",
        )
    }
    val target = source.copy(
        cwd = request.cwd,
        runner = source.switchRunner(request),
        autoCompactionTokenLimit = if (request.updateAutoCompactionTokenLimit) {
            request.autoCompactionTokenLimit
        } else {
            source.autoCompactionTokenLimit
        },
    )
    val active = storage.latestActiveContinuationWithIndex(revertClock.value, index)?.cursor
    val through = storage.getLastCommitsIn(replayThrough..replayThrough, limit = 1, expectedRevertClock = revertClock).last().position
    val window = if (target.runner is AgentRunnerSettings.Acp) emptyList() else
        storage.modelWindowAt(replayThrough, revertClock).map { it.commit }.flatMap { it.expandWindow() }
    val selected = targetCodec.switchCommits(source, target, window, through, active, request.resume)
    val selectedReuse = selected.none { it is Continuation.Invalid }
    val compacted = selected.any { it is CompactionPoint }
    val next = if (compacted) target.nextContextWindow() else target
    val commits = listOf(next) + selected.drop(1)
    var onCommitFailed: (suspend (Boolean) -> Unit)? = null
    if (commitPreparation != null) {
        when (val prep = commitPreparation.beforeCommit(source, next, active, selectedReuse)) {
            is SwitchCommitPreparationResult.Ready -> onCommitFailed = prep.onCommitFailed
            is SwitchCommitPreparationResult.Rejected ->
                return SwitchLlmResult.Rejected(prep.reason, prep.detail)
        }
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
    if (next != source || (active != null && !selectedReuse)) resetTurnSession()
    return SwitchLlmResult.Applied(commitIndex, compacted = compacted, continuationReused = selectedReuse)
}

internal fun AgentCommit.expandWindow(): List<AgentCommit> = when (this) {
    is CompactionPoint.Repaired -> items.flatMap { it.expandWindow() }
    is CompactionPoint.Pruned -> items.flatMap { it.expandWindow() }
    else -> listOf(this)
}

private suspend fun ProviderHost.ownedFrontier(): MainTrackFrontier {
    requireActiveTurn()
    return currentFrontier()
}

private suspend fun KodexAgentStorage.settingsAt(frontier: MainTrackFrontier): KodexAgentSettings =
    checkNotNull(settingsAtOrNull(frontier)) { "No settings are visible at index ${frontier.mainTrackIndex}." }

private suspend fun KodexAgentStorage.settingsAtOrNull(frontier: MainTrackFrontier): KodexAgentSettings? =
    getLastCommitsIn(1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), 1, frontier.revertClock)
        .lastOrNull()?.commit as? KodexAgentSettings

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
