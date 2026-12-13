package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** The provider (when required) and fenced host selected by the runtime for this turn, not resident Agent state. */
public class AgentStateExecution(public val provider: AgentLlmProvider?, public val host: ProviderHost)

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

    override suspend fun clearPendingMatching(
        includeAwaits: Boolean,
        shouldClear: (PendingRecord) -> Boolean,
        onCommitted: (Int) -> Unit,
    ): Int {
        val active = requireExecution()
        val provider = requireProvider(active)
        active.host.requireActiveTurn()
        return provider.clearPendingMatching(
            active.host, "tool execution interrupted before completion", includeAwaits, shouldClear, onCommitted,
        )
    }

    override suspend fun compact(trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase): Int {
        val active = requireExecution()
        val provider = requireProvider(active)
        val frontier = active.host.ownedFrontier()
        check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).canCompact) {
            "Cannot compact empty history or history with pending tools."
        }
        return provider.compact(
            active.host, ProviderTurn(emptyList(), frontier.mainTrackIndex), trigger, reason, phase,
        )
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
        val host = execution?.host ?: return SwitchLlmResult.Rejected(SwitchLlmRejection.InvalidState)
        return try {
            switchAt(host, host.ownedFrontier(), request, targetCodec)
        } catch (failure: RevertClockMismatchException) {
            SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged, openAiFailureSummary(failure))
        } catch (failure: MainTrackFrontierMismatchException) {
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
        when (storage.getStateAt(revertClock, index)) {
            is AgentState.ToolPending, is AgentState.AwaitPending ->
                return SwitchLlmResult.Rejected(SwitchLlmRejection.PendingTools)
            else -> Unit
        }
        val source = storage.settingsAtOrNull(frontier) ?: return SwitchLlmResult.Rejected(
            SwitchLlmRejection.InvalidState, "Execution switching requires initialized settings.",
        )
        val target = source.copy(cwd = request.cwd, runner = source.switchRunner(request))
        val continuation = storage.latestActiveContinuation(revertClock.value, index)
        val reuse = continuation != null && targetCodec.canReuseContinuation(source, continuation.cursor, request)
        if (target == source && (reuse || continuation == null)) {
            val actual = host.ownedFrontier()
            return if (actual == frontier) {
                SwitchLlmResult.Applied(index, compacted = false, continuationReused = reuse)
            } else {
                SwitchLlmResult.Rejected(
                    SwitchLlmRejection.FrontierChanged, "Main-track frontier mismatch: expected $frontier, actual $actual.",
                )
            }
        }

        // A new ACP binding onboards history on its first turn. The Responses target preflights
        // the same active window it will replay. A refusal never changes settings or compacts.
        if (!reuse && request.providerConfig is AgentProviderConfig.Responses) {
            val head = storage.currentHead()
            if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
            val window = storage.activeMessageWindowAt(head.headIndex, revertClock)
            val checkpointProviderId = if (window.any { it is StableContextCompaction }) {
                storage.getLastCommitsIn(0..index, AgentCommitType.CompactionCheckpointTypes, 1, revertClock)
                    .lastOrNull()?.index
                    ?.let { storage.settingsAtOrNull(frontier.copy(mainTrackIndex = it)) }
                    ?.let { (it.runner as? AgentRunnerSettings.Responses)?.providerConfig?.providerId }
            } else {
                null
            }
            targetCodec.validateReplay(window, request, target, checkpointProviderId)?.let {
                return SwitchLlmResult.Rejected(SwitchLlmRejection.MigrationFailed, it.detail, it.reason)
            }
        }
        val commits = if (!reuse && continuation != null) {
            listOf(target, StableContinuationInvalid(reason = "switch_llm"))
        } else {
            listOf(target)
        }
        return SwitchLlmResult.Applied(host.commit(frontier, commits), compacted = false, continuationReused = reuse)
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
