package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** A pending tool call waiting for a mailbox event or a deadline. */
@Serializable
public sealed interface PendingAwaitRecord : PendingToolCall {
    public val timeoutAt: Instant?
}
