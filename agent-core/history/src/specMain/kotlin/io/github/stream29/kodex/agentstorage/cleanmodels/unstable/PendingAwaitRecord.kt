package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** A pending tool call waiting for an event or a deadline. */
@Serializable
public sealed interface PendingAwaitRecord : PendingToolCall {
    public val timeoutAt: Instant?
}

public val PendingAwaitRecord.hasImmediateOutcome: Boolean
    get() = this is PendingAwait && (outcomeFrozen || immediateOutcome != null)
