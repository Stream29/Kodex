package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

private val wakeupLogger = KotlinLogging.logger {}

/**
 * Abstraction over the wakeup stream transport so [TurnWakeupWorker] can run against
 * [RedisTurnWakeups] in production and an in-memory source in unit tests.
 */
public interface TurnWakeupSource {
    /** Real readiness state of the underlying consumer loop (for `/readyz`). */
    public val isReady: Boolean

    /**
     * Consumes wakeup entries with concurrency bound [prefetch].
     * [onWakeup] returns `true` to acknowledge the entry, or `false` to leave it pending for recovery.
     */
    public suspend fun consume(
        prefetch: Int,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    )
}

/** Adapts [RedisTurnWakeups] as a [TurnWakeupSource]. */
public fun RedisTurnWakeups.asTurnWakeupSource(): TurnWakeupSource = object : TurnWakeupSource {
    override val isReady: Boolean
        get() = this@asTurnWakeupSource.isReady

    override suspend fun consume(
        prefetch: Int,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    ) {
        this@asTurnWakeupSource.runConsumer(prefetch = prefetch, onWakeup = onWakeup)
    }
}

/**
 * Competing-consumer worker that drains turn wakeups and invokes a Turn wakeup handler concurrently.
 */
public interface TurnWakeupWorker {
    /** Real readiness state of the wakeup consumer loop (for `/readyz`). */
    public val isReady: Boolean

    /** Runs the wakeup consumer loop until the calling coroutine is cancelled. */
    public suspend fun run()
}

/**
 * Creates a [TurnWakeupWorker] bound to [source] with bounded concurrency [prefetch].
 *
 * Each wakeup handler executes on an independent child [Job] so that a business `Stop`
 * cancelling the Turn job never cancels the wakeup consumer itself.
 *
 * Acknowledges (`XACK`) only on:
 * - malformed agent IDs
 * - durable handoff / normal completion
 * - business `Stop` (`CancellationException` while the worker coroutine is still active)
 * - `TurnAlreadyActiveException`
 * - terminal rejections matched by [isTerminalRejection]
 *
 * Transient failures return `false` so entries remain pending for `XAUTOCLAIM` recovery.
 */
public fun TurnWakeupWorker(
    source: TurnWakeupSource,
    prefetch: Int = 8,
    isTerminalRejection: (Throwable) -> Boolean = { false },
    onWakeup: suspend (AgentId) -> Unit,
): TurnWakeupWorker = TurnWakeupWorkerImpl(
    source = source,
    prefetch = prefetch,
    isTerminalRejection = isTerminalRejection,
    onWakeup = onWakeup,
)

/** Convenience overload binding directly to [RedisTurnWakeups]. */
public fun TurnWakeupWorker(
    wakeups: RedisTurnWakeups,
    prefetch: Int = 8,
    isTerminalRejection: (Throwable) -> Boolean = { false },
    onWakeup: suspend (AgentId) -> Unit,
): TurnWakeupWorker = TurnWakeupWorker(
    source = wakeups.asTurnWakeupSource(),
    prefetch = prefetch,
    isTerminalRejection = isTerminalRejection,
    onWakeup = onWakeup,
)

private class TurnWakeupWorkerImpl(
    private val source: TurnWakeupSource,
    private val prefetch: Int,
    private val isTerminalRejection: (Throwable) -> Boolean,
    private val onWakeup: suspend (AgentId) -> Unit,
) : TurnWakeupWorker {
    init {
        require(prefetch >= 0) { "prefetch must be non-negative, got $prefetch." }
    }

    override val isReady: Boolean
        get() = source.isReady

    override suspend fun run() {
        source.consume(prefetch = prefetch) { agentIdValue ->
            handleWakeup(agentIdValue)
        }
    }

    private suspend fun handleWakeup(agentIdValue: String): Boolean {
        val parsedId = agentIdValue.toIntOrNull()?.takeIf { it >= 0 }
        if (parsedId == null) {
            wakeupLogger.warn { "Discarding malformed agent_id='$agentIdValue' from turn wakeup stream" }
            return true
        }
        val agentId = AgentId(parsedId)
        val workerCtx = currentCoroutineContext()
        val isolatedJob = SupervisorJob(workerCtx[Job])
        return try {
            val task = CoroutineScope(workerCtx + isolatedJob).async {
                onWakeup(agentId)
            }
            task.await()
            true
        } catch (_: TurnAlreadyActiveException) {
            wakeupLogger.debug { "Ignoring wakeup for agent=${agentId.value}: turn already active" }
            true
        } catch (e: CancellationException) {
            if (!workerCtx.isActive) {
                throw e
            }
            // Business Stop cancelled the isolated Turn job while the worker remains active.
            wakeupLogger.debug { "Wakeup for agent=${agentId.value} ended via business Stop; acknowledging" }
            true
        } catch (e: Throwable) {
            if (isTerminalRejection(e)) {
                wakeupLogger.debug(e) { "Terminal rejection for agent=${agentId.value}; acknowledging wakeup" }
                true
            } else {
                wakeupLogger.warn(e) {
                    "Turn wakeup handler failed for agent=${agentId.value}; leaving pending for recovery"
                }
                false
            }
        } finally {
            isolatedJob.cancel()
        }
    }
}
