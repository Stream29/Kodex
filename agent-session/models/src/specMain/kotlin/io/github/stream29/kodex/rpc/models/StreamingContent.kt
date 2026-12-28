package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Zero-based delta position in one flow. It is neither a byte offset nor an SSE event ID. */
@Serializable
public data class StreamingCursor(
    public val revertClock: RevertClock,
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
    public data class PartStarted(
        override val partIndex: UInt,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val pendingTool: Boolean = false,
    ) : StreamingDelta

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

    /** The first frame acknowledges the requested cursor before replay and live delivery. */
    @Serializable @SerialName("snapshot")
    public data class Snapshot(override val cursor: StreamingCursor) : StreamingContentFrame

    /** One or more contiguous deltas starting at [cursor]. Batch boundaries may change on replay. */
    @Serializable @SerialName("deltas")
    public data class Deltas(
        override val cursor: StreamingCursor,
        public val deltas: List<StreamingDelta>,
    ) : StreamingContentFrame {
        init {
            require(deltas.isNotEmpty() && cursor.offset <= ULong.MAX_VALUE - deltas.size.toULong())
        }
    }

    /** Terminal frame emitted once after draining a sealed segment at [cursor] (`F@N`). */
    @Serializable @SerialName("finished")
    public data class Finished(
        override val cursor: StreamingCursor,
        public val commitIndex: Long,
        public val sealedThrough: Long,
    ) : StreamingContentFrame {
        init {
            require(commitIndex > 0L && sealedThrough >= commitIndex) {
                "Finished requires 0 < commitIndex <= sealedThrough, got commitIndex=$commitIndex, sealedThrough=$sealedThrough."
            }
        }
    }
}

/** Renew while the flow is active, including while the provider is temporarily silent. */
public val StreamingContentRetention: Duration = 2.minutes
