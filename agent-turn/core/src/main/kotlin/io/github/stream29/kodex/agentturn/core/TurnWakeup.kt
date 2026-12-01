package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnWakeupEvent
import io.github.stream29.kodex.agentturn.contract.TurnWakeupQueue
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

private val wakeupLogger = KotlinLogging.logger {}

/**
 * Ensures [TurnWakeupQueue] is declared and publishes a lightweight [TurnWakeupEvent] for [agentId].
 */
public suspend fun publishTurnWakeup(
    mq: MqBroker,
    agentId: AgentId,
) {
    mq.declareQueue(TurnWakeupQueue)
    val payload = TurnControlJson.encodeToString(TurnWakeupEvent.serializer(), TurnWakeupEvent(agentId))
        .encodeToByteArray()
    mq.publish(
        exchange = "",
        routingKey = TurnWakeupQueue,
        body = payload,
    )
}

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
public fun TurnWakeupWorker(
    mq: MqBroker,
    prefetch: Int = 8,
    onWakeup: suspend (AgentId) -> Unit,
): TurnWakeupWorker = TurnWakeupWorkerImpl(
    mq = mq,
    prefetch = prefetch,
    onWakeup = onWakeup,
)

private class TurnWakeupWorkerImpl(
    private val mq: MqBroker,
    private val prefetch: Int,
    private val onWakeup: suspend (AgentId) -> Unit,
) : TurnWakeupWorker {
    init {
        require(prefetch >= 0) { "prefetch must be non-negative, got $prefetch." }
    }

    override suspend fun run() {
        mq.declareQueue(TurnWakeupQueue)
        val semaphore = if (prefetch > 0) Semaphore(prefetch) else null
        coroutineScope {
            mq.consumeQueue(TurnWakeupQueue, prefetch = prefetch).collect { delivery ->
                semaphore?.acquire()
                launch {
                    try {
                        handleDelivery(delivery)
                    } finally {
                        semaphore?.release()
                    }
                }
            }
        }
    }

    private suspend fun handleDelivery(delivery: MqDelivery) {
        val event = try {
            val text = delivery.message.body.decodeToString()
            TurnControlJson.decodeFromString(TurnWakeupEvent.serializer(), text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            wakeupLogger.warn(e) { "Discarding malformed TurnWakeupEvent payload on $TurnWakeupQueue" }
            delivery.ack()
            return
        }

        try {
            onWakeup(event.agentId)
            delivery.ack()
        } catch (_: TurnAlreadyActiveException) {
            wakeupLogger.debug { "Ignoring wakeup for agent=${event.agentId.value}: turn already active" }
            delivery.ack()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            wakeupLogger.warn(e) { "Turn wakeup handler failed for agent=${event.agentId.value}; requeueing delivery" }
            withContext(NonCancellable) {
                try {
                    delivery.nack(requeue = true)
                } catch (nackErr: Throwable) {
                    wakeupLogger.warn(nackErr) { "Failed to nack wakeup delivery for agent=${event.agentId.value}" }
                }
            }
        }
    }
}
