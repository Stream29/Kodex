package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ResumeIntent
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import kotlin.uuid.Uuid

internal interface LlmProtocol {
    val replay: SwitchCodec

    suspend fun beforeConsumeSteer(
        host: ModelRequest,
        settings: KodexAgentSettings,
        controlsVersion: Long? = null,
    ): SteerPreflightResult = SteerPreflightResult.Ready

    suspend fun requestLlm(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
    ): RequestFinish = when (val outcome = requestLlmStep(host, turn, prefix, continuation = null)) {
        is SamplingOutcome.Finished -> outcome.response.finish
        is SamplingOutcome.Yield -> if (outcome.attempted) RequestFinish.Continue else RequestFinish.Deferred
    }

    suspend fun requestLlmStep(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        continuation: SamplingContinuation? = null,
    ): SamplingOutcome

    suspend fun requestLlmStep(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        continuation: SamplingContinuation?,
        budget: AutoMaintenanceBudget?,
    ): SamplingOutcome = requestLlmStep(host, turn, prefix, continuation)

    suspend fun maintainContext(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        point: AutoMaintenancePoint,
        budget: AutoMaintenanceBudget,
        incomingEvents: List<AgentCommit.Steerable> = emptyList(),
    ): AutoMaintenanceOutcome = AutoMaintenanceOutcome.NoOp

    suspend fun abandonSampling(host: ModelRequest, continuation: SamplingContinuation) {}

    suspend fun compact(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long

    suspend fun compactManual(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
    ): ManualCompactionStepResult = ManualCompactionStepResult.Compacted(
        compact(
            host, prefix,
            CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn,
        ),
    )
}

internal fun KodexAgentSettings.nextContextWindow(): KodexAgentSettings = copy(
    windowNumber = windowNumber + 1,
    previousWindowId = windowId,
    windowId = @OptIn(kotlin.uuid.ExperimentalUuidApi::class) Uuid.generateV7().toString(),
)

internal class ModelRequest(
    private val writes: RequestWrites,
    private val control: RequestControl,
    remote: RemoteToolWrites,
    val compactionCommandId: String? = null,
    private val checkpoint: CheckpointCommit? = null,
    val interruptedPending: Boolean = false,
    val settledPendingCommits: List<AgentCommit.CompletedTool> = emptyList(),
    val compactionResumeIntent: ResumeIntent? = null,
) : RequestWrites by writes, RequestControl by control, RemoteToolWrites by remote {
    init {
        require(compactionResumeIntent == null || !compactionCommandId.isNullOrBlank()) {
            "compactionResumeIntent requires a non-blank compactionCommandId."
        }
    }
    private data class Confirmation(val position: MainTrackFrontier, val drafts: List<PendingToolDraft>)

    private var confirmation: Confirmation? = null
    var checkpointCommitEntered: Boolean = false
        private set

    override suspend fun commit(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long?,
        expectedPending: List<PendingRecord>?,
    ): Long = if (checkpoint != null && compactionCommandId != null && commits.any { it is CompactionPoint }) {
        checkpointCommitEntered = true
        checkpoint(expected, commits, replayThrough, expectedPending)
    } else {
        writes.commit(expected, commits, replayThrough, expectedPending)
    }

    override suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>?,
        replayThrough: Long?,
    ): Long {
        confirmation = null
        val index = writes.commitModelResponse(expected, commits, pendingDrafts, replayThrough)
        confirmModelResponse(expected, index, pendingDrafts)
        return index
    }

    /** Also used after the protocol verifies a lost receipt for this exact request. */
    fun confirmModelResponse(expected: MainTrackFrontier, index: Long, drafts: List<PendingToolDraft>?) {
        confirmation = if (drafts.isNullOrEmpty() || index <= expected.mainTrackIndex) null
        else Confirmation(expected.copy(mainTrackIndex = index), drafts.toList())
    }

    suspend fun confirmedBatch(before: MainTrackFrontier, finish: RequestFinish): LocalToolBatch? {
        val (position, drafts) = confirmation ?: return null
        confirmation = null
        if (finish != RequestFinish.Finish && finish != RequestFinish.Continue) return null
        if (position.mainTrackIndex <= before.mainTrackIndex ||
            before.copy(mainTrackIndex = position.mainTrackIndex) != position
        ) return null
        requireActiveTurn()
        if (currentFrontier() != position) return null
        val snapshot = storage.getEffectivePendingCommitAt(position.mainTrackIndex, position.revertClock)
            ?.takeIf { it.commitIndex == position.mainTrackIndex } ?: return null
        val pending = (snapshot.commit as? Snapshot.PendingTools)?.items ?: return null
        if (pending.size != drafts.size || drafts.distinctBy { it.callId }.size != drafts.size) return null
        if (!drafts.indices.all { drafts[it].matches(pending[it]) }) return null
        if (drafts.none { it is PendingToolDraft.Ready && it.record !is PendingAwaitRecord }) return null
        return ConfirmedToolBatch(writes, control, position, pending)
    }
}

private fun PendingToolDraft.matches(actual: PendingRecord): Boolean = when (this) {
    is PendingToolDraft.Ready -> record == actual
    is PendingToolDraft.Await -> actual is PendingAwait && actual.callId == intent.callId &&
        actual.itemId == intent.itemId && actual.arguments == intent.arguments
}

/** Only ordinary calls from the confirmed response may be completed through this batch. */
private class ConfirmedToolBatch(
    private val writes: RequestWrites,
    private val control: RequestControl,
    private val position: MainTrackFrontier,
    pending: List<PendingRecord>,
) : LocalToolBatch() {
    override val originalBatch: List<PendingRecord> = pending.toList()
    private val remaining = pending.filterIsInstance<PendingToolCall>()
        .filterNot { it is PendingAwaitRecord }.associateBy { it.callId }.toMutableMap()

    override fun confirmTerminalBinding(original: PendingSpawnTerminal, updatedPending: PendingSpawnTerminal) {
        synchronized(remaining) {
            require(remaining[original.callId] == original)
            require(updatedPending.terminalId != null && updatedPending.dispatchTicket != null)
            require(if (original.terminalId == null) {
                original.copy(terminalId = updatedPending.terminalId, dispatchTicket = updatedPending.dispatchTicket) == updatedPending
            } else original == updatedPending)
            remaining[original.callId] = updatedPending
        }
    }

    override fun confirmPatchTransition(original: PendingPatch, updatedPending: PendingPatch) {
        synchronized(remaining) {
            require(remaining[original.callId] == original)
            require(
                original.itemId == updatedPending.itemId &&
                    original.diff == updatedPending.diff &&
                    (
                        (original.dispatchState == PatchDispatchState.NotDispatched &&
                            updatedPending.dispatchState is PatchDispatchState.MayHaveRun) ||
                            (original.dispatchState is PatchDispatchState.MayHaveRun &&
                                updatedPending.dispatchState == PatchDispatchState.NotDispatched)
                        ),
            ) { "Invalid PendingPatch dispatch-state transition for ${original.callId}." }
            remaining[original.callId] = updatedPending
        }
    }

    override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Long {
        val id = requireNotNull(completed.callId)
        control.requireActiveTurn()
        val frontier = writes.currentFrontier()
        check(frontier.mainTrackIndex >= position.mainTrackIndex &&
            position.copy(mainTrackIndex = frontier.mainTrackIndex) == frontier)
        val snapshot = writes.storage.getEffectivePendingCommitAt(frontier.mainTrackIndex, frontier.revertClock)
        val actual = (snapshot?.commit as? Snapshot.PendingTools)?.items
            ?.filterIsInstance<PendingToolCall>()?.singleOrNull { it.callId == id }
        require(actual != null && actual.matches(completed)) { "Result does not match pending call $id." }
        synchronized(remaining) {
            require(remaining[id] == actual) { "Pending call $id changed after dispatch." }
            remaining.remove(id)
        }
        return writes.settlePending(actual, completed)
    }
}

private fun PendingToolCall.matches(result: AgentCommit.CompletedTool): Boolean = when (this) {
    is PendingSpawnTerminal -> result is StableSpawnTerminal && itemId == result.itemId && arguments == result.arguments &&
        when (val outcome = result.result) {
            is StableSpawnTerminalResult.Failure -> true
            is StableSpawnTerminalResult.Output -> terminalId != null &&
                (outcome.value.terminalId == null || outcome.value.terminalId == terminalId)
        }
    is PendingPatch -> result is StablePatch && itemId == result.itemId && diff == result.diff
    is PendingReadMedia -> result is StableReadMedia && itemId == result.itemId && arguments == result.arguments
    is PendingInvalidToolCall -> result is StableInvalidToolCall && itemId == result.itemId &&
        message == result.message && result.invocation == when (val call = invocation) {
            is PendingInvalidToolInvocation.Function ->
                InvalidToolInvocation.Function(call.name, call.namespace, call.arguments)
            is PendingInvalidToolInvocation.Custom ->
                InvalidToolInvocation.Custom(call.name, call.namespace, call.input)
        }
    is PendingAwaitRecord -> false
}
