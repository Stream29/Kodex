package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Owned by the serial TurnRunner, not by the resident runtime or its shared tools. */
internal class TurnWorkspace(
    private val host: RuntimeProviderHost,
    private val currentMount: () -> WorkspaceMount?,
    private val clock: TimeSource,
) {
    private val remaining = mutableMapOf<String, Duration>()

    fun mount(): WorkspaceMount? = currentMount()?.also(::checkMount)

    fun checkMount(original: WorkspaceMount) {
        if (currentMount() !== original || !original.accepting) {
            throw RecoverableTurnInterruptionException("Workspace mount changed or stopped accepting calls.")
        }
    }

    suspend fun lookup(mount: WorkspaceMount, id: String): WorkspaceOwner? {
        currentCoroutineContext().ensureActive()
        checkMount(mount)
        val owner = mount.lookup(id)
        currentCoroutineContext().ensureActive()
        checkMount(mount)
        return owner
    }

    /** Only an explicitly unsent attempt on a known generation can reach this path. */
    suspend fun replacement(
        mount: WorkspaceMount,
        id: String,
        rejected: Long,
        checkControl: (suspend () -> Unit)? = null,
    ): WorkspaceOwner? =
        select(mount, id, lookup(mount, id), rejected, checkControl)
            ?.takeIf { it.generation != null && it.generation != rejected }

    /**
     * Null means no inventory evidence, not permission to repeat a call. A registered target with
     * no owner (or still on the rejected generation) can use this lease's remaining wait allowance.
     * Only the suspended receive is timed; neither lookup nor a remote operation is cancelled by it.
     */
    suspend fun select(
        mount: WorkspaceMount,
        id: String,
        initial: WorkspaceOwner?,
        rejected: Long? = null,
        checkControl: (suspend () -> Unit)? = null,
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
                host.observeControlsVersion().collect { wake.trySend(Unit) }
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
