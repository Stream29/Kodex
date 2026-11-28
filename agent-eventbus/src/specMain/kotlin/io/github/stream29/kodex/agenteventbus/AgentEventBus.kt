package io.github.stream29.kodex.agenteventbus

import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.mq.MqBroker

/**
 * Backend-global event delivery bus enumerating all external wakeup paths into an Agent.
 *
 * When a distributed [TurnStore] is configured, ID-addressed steer submissions enqueue
 * `TurnControl.Steer` into [TurnStore] and publish a `TurnWakeupEvent` on `kodex.turn.wakeups`
 * (a single consolidated RabbitMQ wakeup pipeline). When no external [TurnStore] is wired
 * (single-process / in-memory mode), submissions resolve the target directly via
 * [KodexSessionRepository.openAgent] and invoke the runtime synchronously.
 *
 * Deadline submissions open only a matching await. Captured-session operations and watched
 * terminal exits stay local.
 */
public interface AgentEventBus {
    /** Broker shared by turn wakeups and backend broadcast publishers and subscribers. */
    public val broker: MqBroker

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

    /**
     * Waits for the runtime's check of [expected] to finish. A stale deadline is acknowledged
     * without waking the runtime or reopening an evicted Agent.
     */
    public suspend fun submitAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline)
}

/**
 * Creates an [AgentEventBus] backed by [repository] and [broker], and starts watched terminal
 * exit observation in [repository]'s scope.
 *
 * When [turnStore] is provided, steer submissions route through [turnStore] + `kodex.turn.wakeups`
 * instead of opening a local session. Optional [readTargetEpoch] and [answerAskUser] hooks let
 * distributed hosts supply frontier epochs and direct database AskUser updates without opening a session.
 */
public expect fun AgentEventBus(
    repository: KodexSessionRepository,
    broker: MqBroker,
    turnStore: TurnStore? = null,
    readTargetEpoch: (suspend (AgentId) -> Long?)? = null,
    answerAskUser: (suspend (AgentId, AskId, RequestUserInputResponse) -> Pair<AskUserEntry, Long?>)? = null,
): AgentEventBus
