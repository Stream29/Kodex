package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlin.time.Instant

/**
 * Unanchored `await_event` tool-call intent produced by model output projection before
 * durable storage anchors its deadline against the database clock and allocates an [AwaitId].
 *
 * Intentionally not `@Serializable` and not a [PendingRecord] so unanchored waits cannot be
 * persisted into `UnstableSnapshot` without violating [PendingAwait]'s timeout invariant.
 */
public data class PendingAwaitIntent(
    public val callId: String,
    public val itemId: ResponseItemId? = null,
    public val arguments: AwaitEventArguments,
) {
    /** Anchors this intent against authoritative storage time [now] and optional allocated [awaitId]. */
    public fun anchor(now: Instant, awaitId: AwaitId? = null): PendingAwait =
        PendingAwait(
            callId = callId,
            itemId = itemId,
            arguments = arguments,
            timeoutAt = arguments.timeoutAt(now),
            armedForAgentId = null,
            awaitId = awaitId,
        )
}

/**
 * Ordered entry of a pending tool batch before storage materializes unanchored [PendingAwaitIntent]s
 * into durable [PendingAwait] records under the write lock.
 */
public sealed interface PendingToolDraft {
    public val callId: String

    public data class Ready(public val record: PendingToolCall) : PendingToolDraft {
        override val callId: String get() = record.callId
    }

    public data class Await(public val intent: PendingAwaitIntent) : PendingToolDraft {
        override val callId: String get() = intent.callId
    }
}
