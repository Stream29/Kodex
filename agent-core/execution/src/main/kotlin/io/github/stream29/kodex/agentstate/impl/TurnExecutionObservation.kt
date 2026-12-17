package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** JVM host seam. Queue state and execution are authoritative; an observer never drives either. */
public class TurnExecutionObserver(
    public val start: (AgentId, String, Boolean) -> TurnExecutionObservation,
) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<TurnExecutionObserver>
}

public abstract class TurnExecutionObservation : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<TurnExecutionObservation>

    /** A command actually applied, recovered, or about to perform an owned effect. */
    public abstract fun command(control: TurnControl, recovered: Boolean = false)
    public abstract fun recovery()
    public abstract fun workContext(): CoroutineContext
    public abstract fun failureDiagnosticId(): String?
    public abstract fun finish(outcome: Outcome, ranTurn: Boolean)

    public enum class Outcome { Success, Failure, Cancelled, Interrupted, Parked }
}

public suspend fun <T> observeTurnWork(block: suspend () -> T): T {
    // Instrumentation may add context, but must not transfer work to a different turn's Job.
    val context = currentCoroutineContext()[TurnExecutionObservation]?.workContext()?.minusKey(Job)
        ?: EmptyCoroutineContext
    return if (context === EmptyCoroutineContext) block() else withContext(context) { block() }
}
