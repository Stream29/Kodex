package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstructions
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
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
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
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
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val EmptyAgentContextPrefixSource: AgentContextPrefixSource = AgentContextPrefixSource { settings, _ ->
    AgentContextPrefix(
        cwd = settings.cwd.path,
        agentMd = AgentsMdInstructions(),
        availableSkills = emptyList(),
        sessionMeta = AgentSessionMeta(agentId = null, name = settings.name),
        requestUserInputMode = settings.requestUserInputMode,
    )
}

/** The provider (when required) and fenced host selected by the runtime for this turn, not resident Agent state. */
public class AgentStateExecution(
    public val provider: AgentLlmProvider?,
    public val host: ProviderHost,
    public val prepareSwitchSettlement: SwitchPendingSettlementPreparer? = null,
    public val switchCommitPreparation: SwitchCommitPreparation? = null,
    public val prefixSource: AgentContextPrefixSource = EmptyAgentContextPrefixSource,
)

/**
 * Creates domain operations over durable storage. Turn transitions require [execution]; this
 * factory does not open a turn, own provider resources, or observe or consume the runtime queue.
 *
 * [answerAskUser] is the composition's atomic answer transaction: persist the A-track answer and
 * publish its event, recording a durable wakeup only for SteerTurn delivery. The state machine
 * must not emulate this by writing storage and then enqueueing a separate control.
 */
public fun KodexAgentState(
    storage: MutableKodexAgentStorage,
    answerAskUser: suspend (AskId, RequestUserInputResponse) -> AskUserEntry,
    execution: AgentStateExecution? = null,
    clock: Clock = Clock.System,
): KodexAgentState = KodexAgentStateImpl(storage, answerAskUser, execution, clock)

private class KodexAgentStateImpl(
    private val mutableStorage: MutableKodexAgentStorage,
    private val persistAnswer: suspend (AskId, RequestUserInputResponse) -> AskUserEntry,
    private val execution: AgentStateExecution?,
    private val clock: Clock,
) : KodexAgentState {
    override val storage: KodexAgentStorage get() = mutableStorage

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun consumeSteer(events: List<AgentCommit.Steerable>): Int {
        val host = requireExecution().host
        val frontier = host.ownedFrontier()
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
        return host.commit(frontier, commits)
    }

    override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int {
        val active = requireExecution()
        val provider = requireProvider(active)
        active.host.requireActiveTurn()
        return provider.completeToolCall(active.host, completed)
    }

    override suspend fun clearPending(includeAwaits: Boolean, onCommitted: (Int) -> Unit): Int {
        val active = requireExecution()
        val provider = requireProvider(active)
        active.host.requireActiveTurn()
        return provider.clearPending(
            active.host, "tool execution interrupted before completion", includeAwaits, onCommitted,
        )
    }

    override suspend fun compact(trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase): Int {
        val active = requireExecution()
        val provider = requireProvider(active)
        val frontier = active.host.ownedFrontier()
        check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
            "Cannot compact empty history or history with pending tools."
        }
        return provider.compact(active.host, active.prefixSource, trigger, reason, phase)
    }

    override suspend fun recordSubagentCreation(event: StableSubagentCreatedEvent) {
        mutableStorage.patchSettingsIfAt(
            storage.currentHead().revertClock, trailingCommits = listOf(event), timestamp = clock.now(),
        ) { null }
    }

    override suspend fun compareAndSetSettings(expect: KodexAgentSettings, update: KodexAgentSettings): Boolean {
        try {
            var matched = false
            mutableStorage.patchSettingsIfAt(storage.currentHead().revertClock, timestamp = clock.now()) { current ->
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

    override suspend fun switchLlm(request: SwitchLlmRequest, targetCodec: SwitchCodec): SwitchLlmResult {
        val activeExecution = execution ?: return SwitchLlmResult.Rejected(SwitchLlmRejection.InvalidState)
        val host = activeExecution.host
        return try {
            switchAt(
                host = host,
                frontier = host.ownedFrontier(),
                request = request,
                targetCodec = targetCodec,
                settlementPreparer = activeExecution.prepareSwitchSettlement,
                commitPreparation = activeExecution.switchCommitPreparation,
            )
        } catch (failure: RevertClockMismatchException) {
            SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
        } catch (failure: MainTrackFrontierMismatchException) {
            if (failure.isProviderWriteOwnershipLost()) throw failure
            SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
        } catch (failure: ProviderUnavailableException) {
            SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, openAiFailureSummary(failure))
        }
    }

    private suspend fun switchAt(
        host: ProviderHost,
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
        val target = source.copy(cwd = request.cwd, runner = source.switchRunner(request))
        val activeContinuation = storage.activeContinuationWithOrdinalAt(revertClock, index)
        val canReuseWithoutDelta = activeContinuation != null &&
            targetCodec.canReuseContinuation(source, activeContinuation.cursor, request)
        if (target == source && (canReuseWithoutDelta || activeContinuation == null)) {
            val actual = host.ownedFrontier()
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
            val actual = host.ownedFrontier()
            if (actual != frontier) throw MainTrackFrontierMismatchException(frontier.turnClock, index, actual)
        }
        val selected = when (val result = targetCodec.validateReplay(
            SwitchReplayInput(projectedWindow, incremental, persisted, sourceHistory),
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
        }
        host.resetTurnSession()
        val commitIndex = try {
            host.commit(frontier, commits, replayThrough = replayThrough)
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
        return SwitchLlmResult.Applied(commitIndex, compacted = selected.checkpoint != null, continuationReused = selectedReuse)
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry {
        val revertClock = execution?.host?.ownedFrontier()?.revertClock ?: storage.currentHead().revertClock
        return mutableStorage.createAskUser(questions, clock.now(), deliveryMode, revertClock)
    }

    override suspend fun answerAskUser(askId: AskId, response: RequestUserInputResponse): AskUserEntry =
        persistAnswer(askId, response)

    private fun requireExecution(): AgentStateExecution =
        checkNotNull(execution) { "This operation requires an owned turn." }

    private fun requireProvider(active: AgentStateExecution): AgentLlmProvider =
        checkNotNull(active.provider) { "This operation requires an active LLM provider." }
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
        is AgentProviderConfig.Responses -> {
            val source = runner as? AgentRunnerSettings.Responses
            val defaults = source ?: AgentRunnerSettings.Responses(target)
            val sameBinding = source?.takeIf {
                cwd == request.cwd && it.providerConfig.providerId == target.providerId
            }
            val options = request.responsesOptions
            defaults.copy(
                providerConfig = target,
                reasoningSummary = options?.reasoningSummary ?: defaults.reasoningSummary,
                reasoningContext = options?.reasoningContext ?: defaults.reasoningContext,
                toolChoice = options?.toolChoice ?: defaults.toolChoice,
                parallelToolCalls = options?.parallelToolCalls ?: defaults.parallelToolCalls,
                include = options?.include ?: defaults.include,
                text = options?.text ?: defaults.text,
                promptCacheKey = if (options != null) options.promptCacheKey else defaults.promptCacheKey,
                installationId = sameBinding?.installationId,
                sessionId = sameBinding?.sessionId,
            )
        }
    }
