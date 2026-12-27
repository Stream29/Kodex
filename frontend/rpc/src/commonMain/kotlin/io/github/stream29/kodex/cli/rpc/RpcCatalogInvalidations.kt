package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidation
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidationSource
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogScope
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogSlotSignal
import io.github.stream29.kodex.app.sessioncatalog.contract.matches
import io.github.stream29.kodex.app.sessioncatalog.contract.mergePendingCatalogInvalidation
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

private const val SharedStreamLingerMillis: Long = 5_000L

/**
 * Single workspace-wide consumer of `G146 GET /api/session-catalog/invalidations`.
 *
 * - Shares one SSE connection across Sessions, Tasks, Schedules, Subagents, and Tabs.
 * - Switching parents, sidebars, pages, or tabs never rebuilds the stream.
 * - Stops and clears readiness 5 seconds after the last consumer leaves.
 * - Never buffers raw `Changed` deltas in a `replay = 1` flow; dispatches strictly by scope.
 */
internal class RpcCatalogInvalidations(
    private val scope: CoroutineScope,
    private val global: GlobalBusiness,
    private val notifications: RpcReconnectNotifications,
) : CatalogInvalidationSource {
    private val lock = SynchronizedObject()
    private var connectionGen = 0L
    private var ready = false
    private var upstreamJob: Job? = null
    private var lingerJob: Job? = null

    private class ScopeListener(val scope: CatalogScope) {
        private val lock = SynchronizedObject()
        private var pendingReady: Long? = null
        private var pendingChanged = false
        private var pendingCalibrate = false
        private var pendingResync = false
        val wake = Channel<Unit>(Channel.CONFLATED)

        fun offer(signal: CatalogSlotSignal) {
            synchronized(lock) {
                when (signal) {
                    is CatalogSlotSignal.Ready -> pendingReady = maxOf(pendingReady ?: 0L, signal.connectionGen)
                    CatalogSlotSignal.Changed -> pendingChanged = true
                    CatalogSlotSignal.Calibrate -> pendingCalibrate = true
                    CatalogSlotSignal.ResyncAll -> pendingResync = true
                }
            }
            wake.trySend(Unit)
        }

        fun drain(): List<CatalogSlotSignal> = synchronized(lock) {
            val out = ArrayList<CatalogSlotSignal>(4)
            pendingReady?.let {
                pendingReady = null
                out.add(CatalogSlotSignal.Ready(it))
            }
            if (pendingResync) {
                pendingResync = false
                out.add(CatalogSlotSignal.ResyncAll)
            }
            if (pendingChanged) {
                pendingChanged = false
                out.add(CatalogSlotSignal.Changed)
            }
            if (pendingCalibrate) {
                pendingCalibrate = false
                out.add(CatalogSlotSignal.Calibrate)
            }
            out
        }

        fun close() { wake.close() }
    }

    private class TabsListener {
        private val lock = SynchronizedObject()
        private var pendingReady: Long? = null
        private var pendingChanged: CatalogInvalidation.Changed? = null
        private var pendingCalibrate = false
        private var pendingResync = false
        val wake = Channel<Unit>(Channel.CONFLATED)

        fun offer(event: CatalogInvalidation, readyGen: Long? = null) {
            synchronized(lock) {
                when (event) {
                    CatalogInvalidation.Ready -> if (readyGen != null) {
                        pendingReady = maxOf(pendingReady ?: 0L, readyGen)
                    }
                    CatalogInvalidation.Calibrate -> pendingCalibrate = true
                    CatalogInvalidation.ResyncAll -> {
                        pendingChanged = null
                        pendingResync = true
                    }
                    is CatalogInvalidation.Changed -> {
                        if (!pendingResync && event.tabAgentIds.isNotEmpty()) {
                            val tabOnly = CatalogInvalidation.Changed(tabAgentIds = event.tabAgentIds)
                            when (val merged = mergePendingCatalogInvalidation(pendingChanged, tabOnly)) {
                                CatalogInvalidation.ResyncAll -> {
                                    pendingChanged = null
                                    pendingResync = true
                                }
                                is CatalogInvalidation.Changed -> pendingChanged = merged
                                else -> Unit
                            }
                        }
                    }
                }
            }
            wake.trySend(Unit)
        }

        fun drain(): List<Pair<CatalogInvalidation, Long?>> = synchronized(lock) {
            val out = ArrayList<Pair<CatalogInvalidation, Long?>>(4)
            pendingReady?.let {
                pendingReady = null
                out.add(CatalogInvalidation.Ready to it)
            }
            if (pendingResync) {
                pendingResync = false
                pendingChanged = null
                out.add(CatalogInvalidation.ResyncAll to null)
            } else {
                pendingChanged?.let {
                    pendingChanged = null
                    out.add(it to null)
                }
            }
            if (pendingCalibrate) {
                pendingCalibrate = false
                out.add(CatalogInvalidation.Calibrate to null)
            }
            out
        }

        fun close() { wake.close() }
    }

    private val scopeListeners = mutableSetOf<ScopeListener>()
    private val tabListeners = mutableSetOf<TabsListener>()

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            val (scopes, tabs) = synchronized(lock) {
                lingerJob?.cancel()
                lingerJob = null
                upstreamJob?.cancel()
                upstreamJob = null
                ready = false
                scopeListeners.toList().also { scopeListeners.clear() } to
                    tabListeners.toList().also { tabListeners.clear() }
            }
            scopes.forEach(ScopeListener::close)
            tabs.forEach(TabsListener::close)
        }
    }

    override fun currentReadiness(): Pair<Long, Boolean> = synchronized(lock) {
        connectionGen to ready
    }

    override fun observe(scope: CatalogScope): Flow<CatalogSlotSignal> = flow {
        val listener = ScopeListener(scope)
        val initialReady = synchronized(lock) {
            scopeListeners.add(listener)
            ensureUpstreamLocked()
            if (ready) connectionGen else null
        }
        if (initialReady != null) listener.offer(CatalogSlotSignal.Ready(initialReady))
        try {
            for (ignored in listener.wake) {
                for (signal in listener.drain()) emit(signal)
            }
        } finally {
            synchronized(lock) {
                scopeListeners.remove(listener)
                maybeScheduleLingerLocked()
            }
            listener.close()
        }
    }

    /** Dedicated stream for `RpcSessionViews` carrying exact owner-verified `tabAgentIds` unions. */
    fun observeTabs(): Flow<Pair<CatalogInvalidation, Long?>> = flow {
        val listener = TabsListener()
        val initialReady = synchronized(lock) {
            tabListeners.add(listener)
            ensureUpstreamLocked()
            if (ready) connectionGen else null
        }
        if (initialReady != null) listener.offer(CatalogInvalidation.Ready, initialReady)
        try {
            for (ignored in listener.wake) {
                for (event in listener.drain()) emit(event)
            }
        } finally {
            synchronized(lock) {
                tabListeners.remove(listener)
                maybeScheduleLingerLocked()
            }
            listener.close()
        }
    }

    private fun ensureUpstreamLocked() {
        lingerJob?.cancel()
        lingerJob = null
        if (upstreamJob?.isActive == true) return
        upstreamJob = scope.launch {
            resilientRpcFlow(
                name = "Session catalog invalidations",
                getFlow = global::sessionCatalogInvalidations,
                notifications = notifications,
                route = GlobalBusinessRoutes.sessionCatalogInvalidations,
                onInterrupted = { _, _ ->
                    synchronized(lock) { ready = false }
                },
                onStopped = {
                    synchronized(lock) { ready = false }
                },
            ).collect { frame ->
                dispatch(frame)
            }
        }
    }

    private fun maybeScheduleLingerLocked() {
        if (scopeListeners.isNotEmpty() || tabListeners.isNotEmpty()) return
        if (upstreamJob == null || lingerJob != null) return
        lingerJob = scope.launch {
            delay(SharedStreamLingerMillis)
            synchronized(lock) {
                if (scopeListeners.isEmpty() && tabListeners.isEmpty()) {
                    upstreamJob?.cancel()
                    upstreamJob = null
                    ready = false
                    connectionGen = 0L
                }
                lingerJob = null
            }
        }
    }

    private fun dispatch(frame: CatalogInvalidation) {
        val (scopes, tabs, readyGen) = synchronized(lock) {
            val gen = if (frame is CatalogInvalidation.Ready) {
                ready = true
                ++connectionGen
            } else {
                null
            }
            Triple(scopeListeners.toList(), tabListeners.toList(), gen)
        }
        when (frame) {
            CatalogInvalidation.Ready -> {
                val gen = checkNotNull(readyGen)
                scopes.forEach { it.offer(CatalogSlotSignal.Ready(gen)) }
                tabs.forEach { it.offer(CatalogInvalidation.Ready, gen) }
            }
            CatalogInvalidation.Calibrate -> {
                scopes.forEach { it.offer(CatalogSlotSignal.Calibrate) }
                tabs.forEach { it.offer(CatalogInvalidation.Calibrate) }
            }
            CatalogInvalidation.ResyncAll -> {
                scopes.forEach { it.offer(CatalogSlotSignal.ResyncAll) }
                tabs.forEach { it.offer(CatalogInvalidation.ResyncAll) }
            }
            is CatalogInvalidation.Changed -> {
                for (listener in scopes) {
                    if (listener.scope.matches(frame)) listener.offer(CatalogSlotSignal.Changed)
                }
                if (frame.tabAgentIds.isNotEmpty()) {
                    tabs.forEach { it.offer(frame) }
                }
            }
        }
    }
}
