@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptCleanupReserve
import io.github.stream29.kodex.rpc.models.OAuthAttemptExchangeAndPersist
import io.github.stream29.kodex.rpc.models.OAuthAttemptPrepareAndWait
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthAttemptTerminalRetention
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Sanitized Redis-facing projection of an OAuth attempt. Never carries URLs, codes, verifiers, or tokens. */
public data class OAuthAttemptProjection(
    public val ref: AttemptRef,
    public val ownerEpoch: String,
    public val revision: Long,
    public val target: OAuthTarget,
    public val state: OAuthAttemptState,
    public val phaseDeadlineMs: Long,
    public val terminalDeadlineMs: Long?,
)

/** Publishes sanitized attempt projections to an external handoff store (Redis). */
public fun interface OAuthAttemptProjectionSink {
    public suspend fun publish(projection: OAuthAttemptProjection): Boolean
}

/** Named deadline stages for deterministic test control alongside real monotonic/wall clocks. */
public enum class OAuthDeadlineStage {
    PrepareAndWait,
    ExchangeAndPersist,
    CleanupReserve,
}

/** Configurable three-stage budgets and deadline waiter for [BackendOwnedOAuth]. */
public data class OAuthAttemptTiming(
    public val prepareAndWait: Duration = OAuthAttemptPrepareAndWait,
    public val exchangeAndPersist: Duration = OAuthAttemptExchangeAndPersist,
    public val cleanupReserve: Duration = OAuthAttemptCleanupReserve,
    public val terminalRetention: Duration = OAuthAttemptTerminalRetention,
    public val awaitDeadline: suspend (OAuthDeadlineStage, Duration) -> Unit = { _, duration -> delay(duration) },
    public val deviceCodePollWait: suspend (Long) -> Unit = { intervalSeconds -> delay(intervalSeconds.seconds) },
) {
    init {
        require(prepareAndWait.isPositive() && prepareAndWait.isFinite()) { "prepareAndWait must be positive and finite." }
        require(exchangeAndPersist.isPositive() && exchangeAndPersist.isFinite()) { "exchangeAndPersist must be positive and finite." }
        require(cleanupReserve.isPositive() && cleanupReserve.isFinite()) { "cleanupReserve must be positive and finite." }
        require(terminalRetention.isPositive() && terminalRetention.isFinite()) { "terminalRetention must be positive and finite." }
    }
}

/**
 * Single-instance backend owner interface consumed by the HTTP OAuth routes (`G25`, `G27`, `OA-*`).
 */
public interface OAuthAttemptOwner {
    public val ownerEpoch: String
    public val isActive: Boolean
    public fun attachProjectionSink(sink: OAuthAttemptProjectionSink)
    public suspend fun start(target: OAuthTarget, sink: OAuthAttemptProjectionSink): OAuthAttemptStarted
    public suspend fun releasePending(ref: AttemptRef, sink: OAuthAttemptProjectionSink)
    public suspend fun cancel(ref: AttemptRef, sink: OAuthAttemptProjectionSink)
    public fun lookupLocal(ref: AttemptRef): OAuthAttemptProjection?
    public fun isOwnerAndAttemptActive(ref: AttemptRef): Boolean
}

/**
 * In-memory per-attempt evidence tracker distinguishing pre-persistence exchange failures/cancellations
 * from interruptions that occur after credential persistence has begun. Transient authorization codes
 * are keyed in memory only during `complete()` and are never persisted or logged.
 */
internal class OAuthPersistenceTracker {
    private val active = ConcurrentHashMap<String, Boolean>()

    fun beginTracking(code: String) {
        active[code] = false
    }

    fun markPersistenceStarted(code: String) {
        active.computeIfPresent(code) { _, _ -> true }
    }

    fun hasPersistenceStarted(code: String): Boolean = active[code] == true

    fun clear(code: String) {
        active.remove(code)
    }
}
