package io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.time.Duration

public actual fun createTrailingRefreshScheduler(
    scope: CoroutineScope,
    window: Duration,
    initialActive: Boolean,
    initialDirty: Boolean,
    onRefresh: suspend () -> Unit,
): TrailingRefreshScheduler {
    require(window >= Duration.ZERO) { "Trailing refresh window must be non-negative: $window" }
    return TrailingRefreshSchedulerImpl(scope, window, initialActive, initialDirty, onRefresh)
}

private class TrailingRefreshSchedulerImpl(
    scope: CoroutineScope,
    private val window: Duration,
    initialActive: Boolean,
    initialDirty: Boolean,
    private val onRefresh: suspend () -> Unit,
) : TrailingRefreshScheduler {
    private data class RefreshState(
        val version: Long = 0L,
        val claimedVersion: Long = 0L,
        val active: Boolean = true,
        val force: Boolean = false,
        val flushedOnActivate: Boolean = false,
        val closed: Boolean = false,
    ) {
        val isDirty: Boolean get() = version > claimedVersion
    }

    private val state = MutableStateFlow(
        RefreshState(
            version = if (initialDirty) 1L else 0L,
            claimedVersion = 0L,
            active = initialActive,
        ),
    )
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val workerJob = scope.launch { runLoop() }

    init {
        workerJob.invokeOnCompletion {
            state.update { it.copy(closed = true) }
            wakeups.close()
        }
    }

    override fun requestRefresh() {
        var shouldWake = false
        state.update { current ->
            if (current.closed) {
                shouldWake = false
                current
            } else {
                shouldWake = true
                current.copy(version = current.version + 1L)
            }
        }
        if (shouldWake) wakeups.trySend(Unit)
    }

    override fun requestImmediateRefresh() {
        var shouldWake = false
        state.update { current ->
            if (current.closed) {
                shouldWake = false
                current
            } else {
                shouldWake = true
                current.copy(
                    version = current.version + 1L,
                    force = true,
                )
            }
        }
        if (shouldWake) wakeups.trySend(Unit)
    }

    override fun setRefreshEnabled(active: Boolean) {
        var shouldWake = false
        state.update { current ->
            if (current.closed || current.active == active) {
                shouldWake = false
                current
            } else {
                shouldWake = true
                current.copy(
                    active = active,
                    flushedOnActivate = active && current.isDirty,
                )
            }
        }
        if (shouldWake) wakeups.trySend(Unit)
    }

    override fun close() {
        state.update { it.copy(closed = true) }
        wakeups.trySend(Unit)
        workerJob.cancel()
        wakeups.close()
    }

    private suspend fun runLoop() {
        var hasStartedFirstRead = false
        while (true) {
            val snapshot = state.value
            if (snapshot.closed) return

            val eligible = snapshot.force || (snapshot.active && snapshot.isDirty)
            if (!eligible) {
                wakeups.receiveCatching().getOrNull() ?: return
                continue
            }

            val immediate = !hasStartedFirstRead ||
                snapshot.force ||
                (snapshot.active && snapshot.flushedOnActivate)
            if (!immediate && window > Duration.ZERO) {
                waitWindowOrImmediate(window)
                val afterWait = state.value
                if (afterWait.closed) return
                if (!afterWait.force && !(afterWait.active && afterWait.isDirty)) {
                    continue
                }
            }

            var claimed = false
            state.update { current ->
                if (current.closed) {
                    claimed = false
                    current
                } else if (!current.force && !(current.active && current.isDirty)) {
                    claimed = false
                    current
                } else {
                    claimed = true
                    current.copy(
                        claimedVersion = current.version,
                        force = false,
                        flushedOnActivate = false,
                    )
                }
            }
            if (!claimed) continue

            hasStartedFirstRead = true
            onRefresh()
        }
    }

    private suspend fun waitWindowOrImmediate(window: Duration) {
        if (window <= Duration.ZERO) return
        coroutineScope {
            val timer = launch(start = CoroutineStart.UNDISPATCHED) { delay(window) }
            try {
                while (true) {
                    val current = state.value
                    if (current.closed) return@coroutineScope
                    if (current.force || (current.active && current.flushedOnActivate && current.isDirty)) {
                        return@coroutineScope
                    }
                    if (!current.active) {
                        return@coroutineScope
                    }
                    if (timer.isCompleted) {
                        return@coroutineScope
                    }
                    select<Unit> {
                        timer.onJoin { }
                        wakeups.onReceiveCatching { }
                    }
                }
            } finally {
                timer.cancel()
            }
        }
    }
}
