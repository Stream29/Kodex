package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

/** Domain transitions for one Agent. Every durable effect uses the storage port, not a local state lock. */
public interface KodexAgentState {
    public val storage: KodexAgentStorage

    /** Commits already claimed Steer events in queue order at the current safe point. */
    public suspend fun consumeSteer(events: List<AgentCommit.Steerable>): Int

    public suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int

    /**
     * With [includeAwaits] false (Resume), only ordinary calls are interrupted.
     * With it true (ClearPending), settle every pending call. Each completed call and its remaining
     * pending snapshot share an index. Already committed results survive a later failure or cancellation.
     */
    public suspend fun clearPending(includeAwaits: Boolean, onCommitted: (Int) -> Unit = {}): Int

    public suspend fun clearPendingMatching(
        includeAwaits: Boolean,
        shouldClear: (PendingRecord) -> Boolean = { true },
        onCommitted: (Int) -> Unit = {},
    ): Int = clearPendingUsingLegacy(storage, storage.currentMainTrackFrontier(), includeAwaits, shouldClear) {
        clearPending(includeAwaits, onCommitted)
    }

    public suspend fun compact(trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase): Int

    /** Appends a history anchor without independently starting or steering the parent. */
    public suspend fun recordSubagentCreation(event: StableSubagentCreatedEvent)

    /** Updates only non-execution settings; execution bindings are changed via [switchLlm]. */
    public suspend fun compareAndSetSettings(expect: KodexAgentSettings, update: KodexAgentSettings): Boolean

    /**
     * Validates direct replay at an owned safe point. Commits settings and, if required, continuation
     * invalidation together. A rejection makes no change and never implicitly compacts history.
     */
    public suspend fun switchLlm(request: SwitchLlmRequest, targetCodec: SwitchCodec): SwitchLlmResult

    public suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): AskUserEntry

    /**
     * Updates the parallel A track and routes the answer in the same durable transaction.
     * A SynchronousCli answer must not enqueue Steer; a SteerTurn answer records a wakeup obligation.
     */
    public suspend fun answerAskUser(askId: AskId, response: RequestUserInputResponse): AskUserEntry
}
