package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** The history owner borrows the projection and stream for one fixed Agent binding. */
public data class AgentHistorySource(
    public val projection: HistoryProjectionPort,
    public val streaming: HistoryStreamingSource? = null,
    /** Increments on recovery of the same Agent binding, without invalidating its history. */
    public val recoverySignal: StateFlow<Long>? = null,
    /** When false, defer automatic retries until the core is ready. */
    public val coreReady: StateFlow<Boolean>? = null,
    /** Identifies temporary read failures; local adapters do not retry by default. */
    public val isRetryableFailure: (Throwable) -> Boolean = { false },
)

/** The v0.15 runtime and its ordered replay-and-live subscription, bound to the same Agent. */
public data class HistoryStreamingSource(
    public val turnState: StateFlow<TurnState>,
    public val reportFailure: (Throwable) -> Unit = {},
    /** The observed stream has retired; only a new identity from [turnState] can be followed. */
    public val isRetiredStreamFailure: (Throwable) -> Boolean = { false },
    /** The replay log expired; refresh persisted history instead of retrying this cursor. */
    public val isStreamNotRetained: (Throwable) -> Boolean = { false },
    public val observe: (StreamingCursor) -> Flow<StreamingContentFrame>,
)
