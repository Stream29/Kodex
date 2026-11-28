package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.utils.mq.MqBroker

/**
 * Global competing-consumer MQ queue used to wake worker nodes for Agents with queued controls.
 */
public const val TurnWakeupQueue: String = "kodex.turn.wakeups"

/**
 * Ensures [TurnWakeupQueue] is declared and publishes a lightweight [TurnWakeupEvent] for [agentId].
 */
public expect suspend fun publishTurnWakeup(
    mq: MqBroker,
    agentId: AgentId,
)

/**
 * Competing-consumer worker that drains [TurnWakeupQueue] and invokes a Turn wakeup handler concurrently.
 */
public interface TurnWakeupWorker {
    /**
     * Runs the wakeup consumer loop until the calling coroutine is cancelled.
     */
    public suspend fun run()
}

/**
 * Creates a [TurnWakeupWorker] bound to [mq] with bounded concurrency [prefetch].
 *
 * Malformed payloads and `TurnAlreadyActiveException` are acknowledged cleanly without requeue;
 * unexpected non-cancellation failures are negatively acknowledged with requeue so transient errors recover.
 */
public expect fun TurnWakeupWorker(
    mq: MqBroker,
    prefetch: Int = 8,
    onWakeup: suspend (AgentId) -> Unit,
): TurnWakeupWorker
