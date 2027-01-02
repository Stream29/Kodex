package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One wait allowance per environment for this lease only. */
internal class TurnWorkspace(
    private val controlSignals: Flow<Long>,
    private val currentMount: () -> WorkspaceMount?,
    private val clock: TimeSource,
) : ToolWorkspaceAccess {
    private val remaining = mutableMapOf<String, Duration>()

    override fun mount(): WorkspaceMount? = currentMount()?.also(::checkMount)

    override fun checkMount(original: WorkspaceMount) {
        if (currentMount() !== original || !original.accepting) {
            throw RecoverableTurnInterruptionException("Workspace mount changed or stopped accepting calls.")
        }
    }

    override suspend fun lookup(mount: WorkspaceMount, id: String): WorkspaceOwner? {
        currentCoroutineContext().ensureActive()
        checkMount(mount)
        val owner = mount.lookup(id)
        currentCoroutineContext().ensureActive()
        checkMount(mount)
        return owner
    }

    /**
     * Null means no inventory evidence, not permission to repeat a call. A registered target with
     * no owner (or still on the rejected generation) can use this lease's remaining wait allowance.
     * Only the suspended receive is timed; neither lookup nor a remote operation is cancelled by it.
     */
    override suspend fun select(
        mount: WorkspaceMount,
        id: String,
        initial: WorkspaceOwner?,
        rejected: Long?,
        checkControl: (suspend () -> Unit)?,
    ): WorkspaceOwner? {
        fun needsConnection(owner: WorkspaceOwner?): Boolean =
            owner != null && (owner.generation == null || owner.generation == rejected)

        if (!needsConnection(initial) || remaining[id] == Duration.ZERO) return initial
        return coroutineScope {
            val wake = Channel<Unit>(Channel.CONFLATED)
            val connections = launch(start = CoroutineStart.UNDISPATCHED) {
                mount.changes(id).collect { wake.trySend(Unit) }
            }
            val controls = if (checkControl == null) null else launch(start = CoroutineStart.UNDISPATCHED) {
                controlSignals.collect { wake.trySend(Unit) }
            }
            try {
                var owner = lookup(mount, id)
                while (needsConnection(owner)) {
                    checkControl?.invoke()
                    checkMount(mount)
                    val budget = remaining[id] ?: 20.seconds
                    if (!budget.isPositive()) break
                    val start = clock.markNow()
                    var timedOut = false
                    try {
                        timedOut = withTimeoutOrNull(budget) { wake.receive() } == null
                    } finally {
                        remaining[id] = if (timedOut) Duration.ZERO
                        else (budget - start.elapsedNow()).coerceAtLeast(Duration.ZERO)
                    }
                    // Notifications are hints. A timeout also gets one last authoritative read.
                    owner = lookup(mount, id)
                }
                owner
            } finally {
                connections.cancel()
                controls?.cancel()
                wake.cancel()
            }
        }
    }
}
