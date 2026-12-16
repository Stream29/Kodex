package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Read dependencies for one fixed Agent's History, including its multiple storage timelines.
 *
 * [storage] supplies index, work, unstable events and timestamps; [latestIndex] is the committed
 * storage cursor, not a count of visible rows. [externalWrite] is a legacy invalidation hint.
 * [cacheNonce], when supplied by legacy remote storage, is the authoritative
 * destructive-replacement generation even when the cursor is unchanged. Without it the History
 * implementation uses its local external-write invalidation generation.
 *
 * All inputs are borrowed. History may cancel its own reads but never closes storage, mutates the
 * Agent, or substitutes the currently selected Agent for this captured source. Constructor and
 * viewport entry do not create a second storage cache or a second History ViewModel.
 */
public data class AgentHistorySource(
    public val storage: KodexAgentStorage,
    public val latestIndex: StateFlow<Int>,
    public val externalWrite: StateFlow<Boolean>? = null,
    public val cacheNonce: StateFlow<Long>? = null,
    /** Local observation identity for a recoverable page; null value means temporarily unreadable. */
    public val readEpoch: StateFlow<Any?>? = null,
    /** When supplied, atomic Head replaces the legacy index/nonce observations. */
    public val head: StateFlow<TimelineHead>? = null,
    /** Null only for pre-v0.15 adapters. */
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
