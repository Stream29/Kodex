package io.github.stream29.kodex.openai.client.contract

import io.github.stream29.kodex.openai.ResponsesStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration

/** A protocol event paired with any observations made by the client that received it. */
public data class ObservedResponseEvent(
    public val event: ResponsesStreamEvent,
    public val completion: ObservedResponseCompletion? = null,
    /** False if the final output is unsafe as an incremental WebSocket baseline. */
    public val outputAligned: Boolean = true,
    /** Kept only until delivery through the transport's idle-timeout queue. */
    internal val receivedAt: ComparableTimeMark? = null,
)

/** Missing timing or reported usage is not a measured zero. These fields are not provider wire fields. */
public data class ObservedResponseCompletion(
    public val elapsed: Duration?,
    public val reportedOutputTokens: Long?,
    public val reportedTotalTokens: Long?,
    /** Successful WS/SSE attempt: send invocation to the first meaningful inbound event. */
    @SerialName("ttft_ns")
    public val ttftNanoseconds: Long? = null,
    /** Server-reported counts of stripped reasoning items by bounded reason (`null` if unreported). */
    public val reasoningRemovals: Map<String, Long>? = null,
    /** Successful attempt: send invocation to receipt of response.completed. */
    public val totalElapsedNanoseconds: Long? = null,
) {
    init {
        require(ttftNanoseconds == null || ttftNanoseconds > 0) { "ttftNanoseconds must be positive." }
        require(totalElapsedNanoseconds == null || totalElapsedNanoseconds > 0)
    }
}

/** The observed view of the same cold stream, not a separate request to collect alongside it. */
public interface OpenAiResponseObservationSource {
    public val eventsWithObservations: Flow<ObservedResponseEvent>
}

/** Exposes client observations when available; otherwise preserves wire events without inventing observations. */
public fun Flow<ResponsesStreamEvent>.withReadObservations(): Flow<ObservedResponseEvent> =
    (this as? OpenAiResponseObservationSource)?.eventsWithObservations ?: map { ObservedResponseEvent(it) }
