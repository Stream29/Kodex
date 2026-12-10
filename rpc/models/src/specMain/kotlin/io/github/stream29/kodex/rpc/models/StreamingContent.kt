package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Zero-based frame position in one flow. It is neither a byte offset nor an SSE event ID. */
@Serializable
public data class StreamingCursor(
    public val epoch: RevertClock,
    public val turnClock: TurnClock,
    public val flowId: String,
    public val offset: ULong,
) {
    init {
        require(flowId.isNotBlank())
    }
}

/** An initial read starts at zero; reconnects use the next unapplied offset for the same flow. */
public fun TurnStream.streamingCursor(offset: ULong = 0uL): StreamingCursor =
    StreamingCursor(revertClock, turnClock, flowId, offset)

/**
 * Parts are numbered from zero in start order. Emit a start before any payload for that part
 * and an end after its last payload. Payloads for a part keep their kind, message phase and
 * tool identity. All parts share one offset sequence, including their boundary frames.
 */
@Serializable
public sealed interface StreamingDelta {
    public val partIndex: UInt

    @Serializable @SerialName("part_started")
    public data class PartStarted(override val partIndex: UInt) : StreamingDelta

    @Serializable @SerialName("reasoning_delta")
    public data class ReasoningDelta(override val partIndex: UInt, public val text: String) : StreamingDelta

    @Serializable @SerialName("message_delta")
    public data class MessageDelta(
        override val partIndex: UInt, public val phase: MessagePhase, public val text: String,
    ) : StreamingDelta

    @Serializable @SerialName("tool_call_delta")
    public data class ToolCallDelta(
        override val partIndex: UInt, public val callId: String, public val toolName: String, public val argsDelta: String,
    ) : StreamingDelta

    @Serializable @SerialName("part_ended")
    public data class PartEnded(override val partIndex: UInt) : StreamingDelta
}

/** Ordered content frames; never conflate. The last applied delta, not the snapshot, advances the cursor. */
@Serializable
public sealed interface StreamingContentFrame {
    public val cursor: StreamingCursor

    /**
     * The first frame echoes the requested cursor. The producer subscribes to wakeups before
     * reading this high-water mark. Replay `[cursor.offset, liveFromOffset)` in order, then
     * continue from `liveFromOffset` without a reset. The mark carries no data by itself.
     */
    @Serializable @SerialName("snapshot")
    public data class Snapshot(
        override val cursor: StreamingCursor,
        public val liveFromOffset: ULong,
    ) : StreamingContentFrame {
        init {
            require(liveFromOffset >= cursor.offset)
        }
    }

    /** Applies at [cursor]; the immediately following offset is `cursor.offset + 1`. */
    @Serializable @SerialName("delta")
    public data class Delta(
        override val cursor: StreamingCursor,
        public val delta: StreamingDelta,
    ) : StreamingContentFrame {
        init {
            require(cursor.offset < ULong.MAX_VALUE)
        }
    }
}

/** Renew while the flow is active, including while the provider is temporarily silent. */
public val StreamingContentRetention: Duration = 2.minutes
