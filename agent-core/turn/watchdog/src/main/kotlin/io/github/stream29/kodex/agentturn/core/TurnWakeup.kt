package io.github.stream29.kodex.agentturn.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope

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
 * A Watchdog wakeup uses the same handler as normal admission; recovery is a queued `Resume`,
 * not a separate consumer operation.
 *
 * Acknowledges (`XACK`) only on:
 * - malformed agent IDs or absent/deleting owners
 * - durable handoff / normal completion
 * - business `Stop` (`CancellationException` while the worker coroutine is still active)
 * - `TurnAlreadyActiveException`
 *
 * Transient failures return `false` so entries remain pending for `XAUTOCLAIM` recovery.
 */
public fun TurnWakeupWorker(
    source: TurnWakeupSource,
    prefetch: Int = 8,
    activeOwner: suspend (AgentId) -> UserContext?,
    onStorageHandoff: () -> Unit = {},
    onWakeup: suspend (AgentId) -> Unit,
): TurnWakeupWorker = TurnWakeupWorkerImpl(
    source = source,
    prefetch = prefetch,
    activeOwner = activeOwner,
    onStorageHandoff = onStorageHandoff,
    onWakeup = onWakeup,
)

private class TurnWakeupWorkerImpl(
    private val source: TurnWakeupSource,
    private val prefetch: Int,
    private val activeOwner: suspend (AgentId) -> UserContext?,
    private val onStorageHandoff: () -> Unit,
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
        currentCoroutineContext().ensureActive()
        val parsedId = agentIdValue.toIntOrNull()?.takeIf { it >= 0 }
        if (parsedId == null) {
            wakeupLogger.warn { "Discarding malformed agent_id='$agentIdValue' from turn wakeup stream" }
            return true
        }
        val agentId = AgentId(parsedId)
        return supervisorScope {
            // A cancelled database lookup is not a business Stop and must not acknowledge the entry.
            val owner = try {
                activeOwner(agentId) ?: return@supervisorScope true
            } catch (_: StorageHandoff) {
                runCatching { onStorageHandoff() }
                return@supervisorScope false
            } catch (failure: Exception) {
                ensureActive()
                wakeupLogger.warn(failure) { "Could not resolve owner for agent=${agentId.value}; leaving wakeup pending" }
                return@supervisorScope false
            }
            try {
                async(userContextElement(owner)) { onWakeup(agentId) }.await()
                true
            } catch (_: TurnAlreadyActiveException) {
                wakeupLogger.debug { "Ignoring wakeup for agent=${agentId.value}: turn already active" }
                true
            } catch (_: StorageHandoff) {
                // Version fence before handoff must leave the entry in PEL without treating it as business Stop.
                runCatching { onStorageHandoff() }
                false
            } catch (_: CancellationException) {
                // Only the child Turn was cancelled on business Stop, not this consumer scope.
                ensureActive()
                wakeupLogger.debug { "Wakeup for agent=${agentId.value} ended via business Stop; acknowledging" }
                true
            } catch (e: Throwable) {
                ensureActive()
                wakeupLogger.warn(e) {
                    "Turn wakeup handler failed for agent=${agentId.value}; leaving pending for recovery"
                }
                false
            }
        }
    }
}
