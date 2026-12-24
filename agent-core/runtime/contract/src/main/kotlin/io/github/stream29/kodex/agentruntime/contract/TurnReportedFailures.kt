package io.github.stream29.kodex.agentruntime.contract

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Per-turn tracker recording failures already logged at WARN by the runtime worker catch,
 * allowing handoff callers to avoid duplicate WARN stack traces while keeping independent
 * pre-handoff or cleanup failures diagnosed.
 */
public class TurnReportedFailures : AbstractCoroutineContextElement(Key) {
    private val reported = mutableListOf<Throwable>()

    public fun markReported(failure: Throwable) {
        synchronized(reported) { reported += failure }
    }

    public fun isReported(failure: Throwable): Boolean = synchronized(reported) {
        reported.any { logged ->
            logged === failure || (
                logged::class == failure::class &&
                    logged.message == failure.message &&
                    logged.cause === failure.cause
                )
        }
    }

    public companion object Key : CoroutineContext.Key<TurnReportedFailures>
}
