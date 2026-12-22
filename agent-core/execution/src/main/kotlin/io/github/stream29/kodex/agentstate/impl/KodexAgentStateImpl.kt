package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.contract.ext.*
import io.github.stream29.kodex.agentstate.contract.switchCommits
import io.github.stream29.kodex.agentstate.contract.FrozenSwitchWindow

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
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt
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
    prefixSource: AgentContextPrefixSource? = null,
): SwitchLlmResult = try {
    switchAt(
        frontier = ownedFrontier(),
        request = request,
        targetCodec = targetCodec,
        commitPreparation = commitPreparation,
        prefixSource = prefixSource,
        frozenPending = emptyList(),
        settled = emptyList(),
    )
} catch (failure: RevertClockMismatchException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
} catch (failure: MainTrackFrontierMismatchException) {
    if (failure.isProviderWriteOwnershipLost()) throw failure
    SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
} catch (failure: ProviderUnavailableException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, failure.message, failure)
} catch (failure: SwitchContextUnavailable) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, failure.message)
} catch (failure: SwitchTargetUnsupportedException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.Unsupported, failure.message)
}

/**
 * Validates replay at a caller-frozen [frozenFrontier], optionally atomically settling
 * [frozenPending] (which must consist solely of [PendingAwaitRecord]s) with [settled]
 * in the same commit group as the settings switch.
 */
public suspend fun ProviderHost.switchLlm(
    frozenFrontier: MainTrackFrontier,
    request: SwitchLlmRequest,
    targetCodec: SwitchCodec,
    commitPreparation: SwitchCommitPreparation? = null,
    frozenPending: List<PendingRecord> = emptyList(),
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    prefixSource: AgentContextPrefixSource? = null,
): SwitchLlmResult = try {
    val actual = ownedFrontier()
    if (actual != frozenFrontier) {
        if (actual.turnClock != frozenFrontier.turnClock) {
            throw MainTrackFrontierMismatchException(frozenFrontier.turnClock, frozenFrontier.mainTrackIndex, actual)
        }
        SwitchLlmResult.Rejected(
            SwitchLlmRejection.FrontierChanged,
            "Main-track frontier mismatch: expected $frozenFrontier, actual $actual.",
        )
    } else {
        switchAt(
            frontier = frozenFrontier,
            request = request,
            targetCodec = targetCodec,
            commitPreparation = commitPreparation,
            prefixSource = prefixSource,
            frozenPending = frozenPending,
            settled = settled,
        )
    }
} catch (failure: RevertClockMismatchException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
} catch (failure: MainTrackFrontierMismatchException) {
    if (failure.isProviderWriteOwnershipLost()) throw failure
    SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
} catch (failure: ProviderUnavailableException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, failure.message, failure)
} catch (failure: SwitchContextUnavailable) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, failure.message)
} catch (failure: SwitchTargetUnsupportedException) {
    SwitchLlmResult.Rejected(SwitchLlmRejection.Unsupported, failure.message)
}

private suspend fun ProviderHost.switchAt(
    frontier: MainTrackFrontier,
    request: SwitchLlmRequest,
    targetCodec: SwitchCodec,
    commitPreparation: SwitchCommitPreparation?,
    prefixSource: AgentContextPrefixSource?,
    frozenPending: List<PendingRecord>,
    settled: List<AgentCommit.CompletedTool>,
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
    val currentPending = storage.getStateAndPendingAt(revertClock, index).pending
    if (frozenPending.isEmpty()) {
        require(settled.isEmpty()) { "Settled commits require non-empty frozenPending." }
        if (currentPending.isNotEmpty()) {
            return SwitchLlmResult.Rejected(
                SwitchLlmRejection.InvalidState, "Cannot change execution configuration while tools or awaits are pending.",
            )
        }
    } else {
        if (frozenPending.any { it !is PendingAwaitRecord }) {
            return SwitchLlmResult.Rejected(
                SwitchLlmRejection.InvalidState, "Cannot change execution configuration while ordinary tools are pending.",
            )
        }
        require(settled.size == frozenPending.size) {
            "Expected ${frozenPending.size} settled await commits, got ${settled.size}."
        }
        if (currentPending != frozenPending) {
            return SwitchLlmResult.Rejected(
                SwitchLlmRejection.FrontierChanged,
                "Pending awaits changed before execution switch commit.",
            )
        }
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
    val cursor = storage.latestActiveContinuationWithIndex(revertClock.value, replayThrough)
    val active = cursor?.cursor
    val through = storage.getLastCommitsIn(replayThrough..replayThrough, limit = 1, expectedRevertClock = revertClock).last().position
    val rows = if (target.runner is AgentRunnerSettings.Acp) emptyList() else storage.modelWindowAt(replayThrough, revertClock)
    val frozen = FrozenSwitchWindow(storage, frontier, replayThrough, through, rows, cursor, settled, prefixSource)
    val preparedCodec = targetCodec.prepare(source, target, frozen)
    val window = rows.map { it.commit }
    val prospectiveWindow = if (settled.isEmpty() || target.runner is AgentRunnerSettings.Acp) {
        window
    } else {
        window + settled
    }
    val plan = preparedCodec.switchCommits(
        source = source,
        target = target,
        window = prospectiveWindow,
        through = through,
        continuation = active,
        resume = request.resume,
        continuationValidAfterSettlement = !(active is Continuation.Acp && settled.isNotEmpty()),
    )
    val selected = plan.commits
    val continuationReused = plan.continuationReused
    val compacted = selected.any { it is CompactionPoint }
    val next = if (compacted) target.nextContextWindow() else target
    val switchCommits = listOf(next) + selected.drop(1)
    val commits = if (frozenPending.isNotEmpty()) {
        listOf(Snapshot.PendingTools(emptyList())) + settled + switchCommits
    } else {
        switchCommits
    }
    var onCommitFailed: (suspend (Boolean) -> Unit)? = null
    if (commitPreparation != null) {
        when (val prep = commitPreparation.beforeCommit(source, next, active, continuationReused)) {
            is SwitchCommitPreparationResult.Ready -> onCommitFailed = prep.onCommitFailed
            is SwitchCommitPreparationResult.Rejected ->
                return SwitchLlmResult.Rejected(prep.reason, prep.detail)
        }
    }

    val expectedPendingForCommit = frozenPending.takeIf { it.isNotEmpty() }
    var writing = false
    val commitIndex = try {
        preparedCodec.revalidate()
        writing = true
        commit(frontier, commits, replayThrough = replayThrough, expectedPending = expectedPendingForCommit)
    } catch (failure: Throwable) {
        val outcomeUnknown = writing && failure !is RevertClockMismatchException &&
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
    if (next != source || !continuationReused) resetTurnSession()
    return SwitchLlmResult.Applied(commitIndex, compacted = compacted, continuationReused = continuationReused)
}

internal suspend fun ProviderHost.completeLocalToolCall(completed: AgentCommit.CompletedTool): Long {
    val frontier = ownedFrontier()
    val callId = requireNotNull(completed.callId) { "Completed local tools must carry a call id." }
    val pending = storage.pendingAt(frontier).filterIsInstance<PendingToolCall>().singleOrNull { it.callId == callId }
    require(pending != null && pending.matches(completed)) {
        "Completed tool ${completed::class.simpleName} does not match pending call $callId."
    }
    return settlePending(pending, completed)
}

private suspend fun ProviderHost.ownedFrontier(): MainTrackFrontier {
    requireActiveTurn()
    return currentFrontier()
}

private suspend fun KodexAgentStorage.pendingAt(frontier: MainTrackFrontier): List<PendingRecord> =
    (getEffectivePendingCommitAt(frontier.mainTrackIndex, frontier.revertClock)?.commit as? Snapshot.PendingTools)?.items.orEmpty()

private fun PendingToolCall.matches(completed: AgentCommit.CompletedTool): Boolean = when (this) {
    is PendingSpawnTerminal -> completed is StableSpawnTerminal
    is PendingPatch -> completed is StablePatch
    is PendingReadMedia -> completed is StableReadMedia
    is PendingAwait -> completed is StableAwait
    is PendingSpawnTerminalAwait -> completed is StableSpawnTerminal
    is PendingInvalidToolCall -> completed is StableInvalidToolCall
}

private suspend fun KodexAgentStorage.settingsAt(frontier: MainTrackFrontier): KodexAgentSettings =
    checkNotNull(settingsAtOrNull(frontier)) { "No settings are visible at index ${frontier.mainTrackIndex}." }

private suspend fun KodexAgentStorage.settingsAtOrNull(frontier: MainTrackFrontier): KodexAgentSettings? =
    getLastCommitsIn(1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), 1, frontier.revertClock)
        .lastOrNull()?.commit as? KodexAgentSettings

private fun KodexAgentSettings.switchRunner(request: SwitchLlmRequest): AgentRunnerSettings =
    when (val target = request.providerConfig) {
        is AgentProviderConfig.Acp -> {
            val source = runner as? AgentRunnerSettings.Acp
            val sameBinding = source?.takeIf {
                cwd == request.cwd && it.providerConfig.clientConfigId == target.clientConfigId
            }
            val base = request.acpOptions
            val frozenDefaultModel = when {
                "model" in target.configOverrides -> null
                base != null -> base.frozenDefaultModel
                else -> source?.takeIf { it.providerConfig.clientConfigId == target.clientConfigId }?.frozenDefaultModel
            }
            AgentRunnerSettings.Acp(
                providerConfig = target,
                lastKnownConfigOptions = sameBinding?.lastKnownConfigOptions.orEmpty(),
                frozenDefaultModel = frozenDefaultModel,
            )
        }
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

internal class SwitchContextUnavailable(message: String) : IllegalStateException(message)
