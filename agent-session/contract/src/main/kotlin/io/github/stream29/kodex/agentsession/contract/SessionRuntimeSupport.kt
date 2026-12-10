package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark

public class DetachedSessionHandle internal constructor(
    internal val session: KodexAgentSession,
    internal val storageScope: CoroutineScope,
    internal var deadline: Duration,
) {
    internal var renewalJob: Job? = null
    internal var expiryJob: Job? = null
    internal var completionWatcher: Job? = null
}

/**
 * Coordinates open [KodexAgentSession] handles, active-turn TTL renewal, idle TTL eviction,
 * completion cleanup, and orderly shutdown draining for session repositories.
 */
public class SessionResidencyTable(
    private val scope: CoroutineScope,
    private val mutex: Mutex,
    private val sessionTtl: Duration,
    private val origin: TimeMark,
    private val onTurnActiveRenewal: suspend () -> Unit,
    private val turnRenewalInterval: () -> Duration,
    private val turnStore: TurnStore,
) {
    private val openRoots = linkedMapOf<AgentId, DetachedSessionHandle>()
    private val mutableOpenSessions = MutableStateFlow<Map<AgentId, KodexAgentSession>>(emptyMap())

    public val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = mutableOpenSessions.asStateFlow()

    /** Returns an active session under [mutex] and renews its TTL, or closes stale handles and returns `null`. */
    public suspend fun reuseOrCleanupLocked(agentId: AgentId): KodexAgentSession? {
        val existing = openRoots[agentId] ?: return null
        if (existing.session.coroutineContext[Job]?.isActive == true) {
            renewLocked(existing)
            return existing.session
        }
        withContext(NonCancellable) {
            closeHandleLocked(agentId, existing)
        }
        return null
    }

    public fun activeSessionOrNullLocked(agentId: AgentId): KodexAgentSession? =
        openRoots[agentId]?.session?.takeIf { it.coroutineContext[Job]?.isActive == true }

    /** Registers [session] and its [storageScope] under [mutex] and starts renewal/expiry/completion watchers. */
    public fun installLocked(
        agentId: AgentId,
        session: KodexAgentSession,
        storageScope: CoroutineScope,
    ): KodexAgentSession {
        val initialDeadline = if (sessionTtl.isFinite()) origin.elapsedNow() + sessionTtl else Duration.INFINITE
        val handle = DetachedSessionHandle(
            session = session,
            storageScope = storageScope,
            deadline = initialDeadline,
        )
        openRoots[agentId] = handle
        publishOpenSessionsLocked()

        handle.renewalJob = scope.launch {
            turnStore.subscribeTurnState(agentId).collectLatest { turn ->
                if (turn is TurnState.Active) {
                    while (true) {
                        val current = turnStore.getTurnState(agentId) as? TurnState.Active
                        if (current?.leaseId != turn.leaseId) return@collectLatest
                        val renewed = mutex.withLock {
                            if (openRoots[agentId] !== handle ||
                                session.coroutineContext[Job]?.isActive != true
                            ) {
                                false
                            } else {
                                renewLocked(handle)
                                true
                            }
                        }
                        if (!renewed) return@collectLatest
                        onTurnActiveRenewal()
                        delay(nextRenewalDelay())
                    }
                }
            }
        }

        handle.expiryJob = if (sessionTtl.isFinite()) {
            scope.launch {
                while (true) {
                    val remaining = mutex.withLock {
                        if (openRoots[agentId] !== handle) return@launch
                        handle.deadline - origin.elapsedNow()
                    }
                    if (remaining.isPositive()) {
                        delay(remaining)
                    }
                    val activeTurn = turnStore.getTurnState(agentId) is TurnState.Active
                    val expired = mutex.withLock {
                        if (openRoots[agentId] !== handle) return@launch
                        if (activeTurn || session.runtime.unifiedExecToolClient.hasActiveResidencyClaim) {
                            renewLocked(handle)
                            false
                        } else if (handle.deadline > origin.elapsedNow()) {
                            false
                        } else {
                            closeHandleLocked(agentId, handle)
                            true
                        }
                    }
                    if (expired) return@launch
                }
            }
        } else {
            null
        }

        handle.completionWatcher = scope.launch {
            session.coroutineContext.job.join()
            mutex.withLock {
                if (openRoots[agentId] === handle) {
                    withContext(NonCancellable) {
                        openRoots.remove(agentId)
                        publishOpenSessionsLocked()
                        handle.renewalJob?.cancelJobAndJoin()
                        handle.expiryJob?.cancelJobAndJoin()
                        handle.storageScope.cancelAndJoin()
                    }
                }
            }
        }

        return session
    }

    public suspend fun closeLocked(agentId: AgentId) {
        val handle = openRoots[agentId] ?: return
        withContext(NonCancellable) {
            closeHandleLocked(agentId, handle)
        }
    }

    public suspend fun closeAllLocked() {
        if (openRoots.isEmpty()) return
        withContext(NonCancellable) {
            for ((index, handle) in openRoots.toList()) {
                closeHandleLocked(index, handle)
            }
        }
    }

    /** Removes [agentId] from [openSessions] under [mutex], returning a handle to drain via [drainDetached]. */
    public fun detachLocked(agentId: AgentId): DetachedSessionHandle? =
        openRoots.remove(agentId)?.also { publishOpenSessionsLocked() }

    /** Removes all open handles under [mutex], returning them for [drainDetached]. */
    public fun detachAllLocked(): List<DetachedSessionHandle> {
        val handles = openRoots.values.toList()
        openRoots.clear()
        mutableOpenSessions.value = emptyMap()
        return handles
    }

    public suspend fun drainDetached(handle: DetachedSessionHandle) {
        drainHandleJobs(handle, currentCoroutineContext()[Job])
    }

    private fun renewLocked(handle: DetachedSessionHandle) {
        if (sessionTtl.isFinite()) {
            handle.deadline = maxOf(handle.deadline, origin.elapsedNow() + sessionTtl)
        }
    }

    private fun nextRenewalDelay(): Duration {
        val candidate = minOf(DefaultKodexSessionRenewalInterval, turnRenewalInterval())
        return if (sessionTtl.isFinite()) {
            minOf(candidate, (sessionTtl / 3).coerceAtLeast(1.milliseconds))
        } else {
            candidate.coerceAtLeast(1.milliseconds)
        }
    }

    private suspend fun closeHandleLocked(agentId: AgentId, handle: DetachedSessionHandle) {
        val caller = currentCoroutineContext()[Job]
        if (openRoots[agentId] === handle) {
            openRoots.remove(agentId)
            publishOpenSessionsLocked()
        }
        drainHandleJobs(handle, caller)
    }

    private suspend fun drainHandleJobs(handle: DetachedSessionHandle, caller: Job?) =
        withContext(NonCancellable) {
            if (handle.completionWatcher !== caller) {
                handle.completionWatcher?.cancelJobAndJoin()
            }
            if (handle.renewalJob !== caller) {
                handle.renewalJob?.cancelJobAndJoin()
            }
            if (handle.expiryJob !== caller) {
                handle.expiryJob?.cancelJobAndJoin()
            }
            handle.session.cancelAndJoin()
            handle.storageScope.cancelAndJoin()
        }

    private fun publishOpenSessionsLocked() {
        mutableOpenSessions.value = openRoots
            .filterValues { it.session.coroutineContext[Job]?.isActive == true }
            .mapValues { it.value.session }
    }
}
