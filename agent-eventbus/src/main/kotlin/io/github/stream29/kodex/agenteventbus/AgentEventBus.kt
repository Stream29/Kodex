package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpSessionStoppedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

/**
 * Backend-global event delivery bus enumerating all external wakeup paths into an Agent.
 *
 * When a distributed [TurnStore] is configured, ID-addressed steer submissions atomically
 * enqueue `TurnControl.Steer` + arm Watchdog + emit a wakeup into [TurnStore]. When no external
 * [TurnStore] is wired (single-process / in-memory mode), submissions resolve the target directly
 * via [KodexSessionRepository.openAgent] and invoke the runtime synchronously.
 *
 * Deadline submissions open only a matching await. Captured-session operations and watched
 * terminal exits stay local.
 */
public interface AgentEventBus {
    /**
     * Delivers a user message (`StableUserMessage`) to [agentId].
     *
     * Empty [content] is a no-op. Does not include session-title generation.
     */
    public suspend fun submitUserMessage(
        agentId: AgentId,
        content: List<ContentItem>,
    )

    /** Delivers to a previously verified owner without re-resolving a reusable numeric id. */
    public suspend fun submitUserMessage(session: KodexAgentSession, content: List<ContentItem>)

    /** Records creation on the captured calling parent without waking or steering it. */
    public suspend fun recordSubagentCreation(parent: KodexAgentSession, event: StableSubagentCreatedEvent)

    /** Queues a completion notification for the child’s direct parent through normal steer. */
    public suspend fun submitSubagentCompletion(parentAgentId: AgentId, childAgentId: AgentId)

    /**
     * Records first-time [response] for [askId] in [agentId]'s `AskUserSnapshot` timeline and
     * enqueues the corresponding `StableAskUserEvent` into `TurnStore`'s steer control channel,
     * waking [agentId] when `runningTurn == null`.
     *
     * @throws AskUserEntryNotFound if [askId] does not exist in [agentId]'s current `AskUserSnapshot`.
     * @throws AskUserAlreadyAnswered if [askId] has already been answered.
     */
    public suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    )

    /**
     * Delivers a fired schedule trigger (`StableScheduleEvent`) to [agentId].
     */
    public suspend fun submitScheduleTrigger(
        agentId: AgentId,
        scheduleId: Long,
        description: String,
    )

    /** Delivers an ACP stop to a waiting [agentId] through normal steer. */
    public suspend fun submitAcpSessionStopped(agentId: AgentId, event: StableAcpSessionStoppedEvent)

    /**
     * Waits for the runtime's check of [expected] to finish. A stale deadline is acknowledged
     * without waking the runtime or reopening an evicted Agent.
     */
    public suspend fun submitAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline)
}
