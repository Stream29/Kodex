package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64

/** Maximum raw source bytes returned by one snapshot pull (256 KiB). */
public const val MaxTerminalOutputSnapshotBytes: UInt = 262_144u

/** Maximum raw source bytes returned by one follow pull (16 KiB). */
public const val TerminalOutputFollowChunkBytes: UInt = 16_384u

/** Maximum combined Base64 payload size (in ASCII bytes / chars) carried by one pull reply (384 KiB). */
public const val MaxTerminalOutputPullEncodedBytes: Int = 384 * 1024

/** End-to-end budget per pull slice, including at most one transient retry (5 seconds). */
public const val TerminalOutputPullTimeoutMillis: Long = 5_000L

/** Maximum wait on Daemon or server metadata when caught up during follow (2 seconds). */
public const val TerminalOutputPullWaitMillis: Long = 2_000L

/** Per-replica concurrent outgoing pull call limit. */
public const val MaxReplicaTerminalPullCalls: Int = 32

/** Per-replica concurrent owner execution limit for incoming pulls. */
public const val MaxReplicaTerminalPullExecutions: Int = 32

/** Per-connection concurrent pull limit on the Backend host. */
public const val MaxConnectionTerminalPulls: Int = 8

/** Per-Daemon concurrent pull limit. */
public const val MaxDaemonTerminalPulls: Int = 8

/** Machine-readable wire error codes returned in `EnvironmentCallOutcome.ToolError.code` for pull calls. */
public object TerminalOutputPullError {
    public const val Busy: String = "TERMINAL_PULL_BUSY"
    public const val InvalidCursor: String = "INVALID_TERMINAL_CURSOR"
    public const val Unavailable: String = "TERMINAL_OUTPUT_UNAVAILABLE"
}

/** Discriminator for [EnvironmentOperationResult.TerminalOutputChunk]. */
@Serializable
public enum class TerminalOutputPullStatus {
    @SerialName("chunk")
    Chunk,

    @SerialName("not_retained")
    NotRetained,

    @SerialName("offset_out_of_range")
    OffsetOutOfRange,
}

/** Result of validating and decoding a wire [EnvironmentOperationResult.TerminalOutputChunk]. */
public sealed interface DecodedTerminalOutputChunk {
    public data class Chunk(
        public val slice: StdoutSlice,
        public val sealed: Boolean,
        public val sealIncomplete: Boolean,
    ) : DecodedTerminalOutputChunk

    public data object NotRetained : DecodedTerminalOutputChunk

    public data class OffsetOutOfRange(public val totalByteCount: ULong) : DecodedTerminalOutputChunk

    public data class Invalid(public val reason: String) : DecodedTerminalOutputChunk
}

/** Encodes a validated [StdoutSlice] into a bounded Base64 wire result. */
public fun encodeTerminalOutputChunk(
    slice: StdoutSlice,
    sealed: Boolean,
    sealIncomplete: Boolean,
): EnvironmentOperationResult.TerminalOutputChunk {
    require(slice.offset <= slice.nextOffset && slice.nextOffset <= slice.totalByteCount) {
        "Terminal output slice bounds are invalid."
    }
    val rawBytes = slice.head.size + slice.tail.size
    require(rawBytes <= MaxTerminalOutputSnapshotBytes.toInt()) {
        "Terminal output slice raw size $rawBytes exceeds $MaxTerminalOutputSnapshotBytes bytes."
    }
    require(slice.nextOffset - slice.offset == slice.head.size.toULong() + slice.omittedByteCount + slice.tail.size.toULong()) {
        "Terminal output slice violates byte conservation."
    }
    val headEncoded = if (slice.head.isEmpty()) "" else Base64.encode(slice.head)
    val tailEncoded = if (slice.tail.isEmpty()) "" else Base64.encode(slice.tail)
    require(headEncoded.length + tailEncoded.length <= MaxTerminalOutputPullEncodedBytes) {
        "Encoded terminal output exceeds $MaxTerminalOutputPullEncodedBytes bytes."
    }
    return EnvironmentOperationResult.TerminalOutputChunk(
        status = TerminalOutputPullStatus.Chunk,
        totalByteCount = slice.totalByteCount,
        offset = slice.offset,
        nextOffset = slice.nextOffset,
        omittedByteCount = slice.omittedByteCount,
        headBase64 = headEncoded,
        tailBase64 = tailEncoded,
        sealed = sealed,
        sealIncomplete = sealIncomplete,
    )
}

/** Validates bounds, Base64 syntax, and byte conservation on a received wire chunk. */
public fun decodeTerminalOutputChunk(
    wire: EnvironmentOperationResult.TerminalOutputChunk,
): DecodedTerminalOutputChunk = when (wire.status) {
    TerminalOutputPullStatus.NotRetained -> {
        if (wire.headBase64.isNotEmpty() || wire.tailBase64.isNotEmpty()) {
            DecodedTerminalOutputChunk.Invalid("Unexpected bytes in not_retained reply.")
        } else {
            DecodedTerminalOutputChunk.NotRetained
        }
    }

    TerminalOutputPullStatus.OffsetOutOfRange -> {
        if (wire.headBase64.isNotEmpty() || wire.tailBase64.isNotEmpty()) {
            DecodedTerminalOutputChunk.Invalid("Unexpected bytes in offset_out_of_range reply.")
        } else {
            DecodedTerminalOutputChunk.OffsetOutOfRange(wire.totalByteCount)
        }
    }

    TerminalOutputPullStatus.Chunk -> {
        if (wire.headBase64.length + wire.tailBase64.length > MaxTerminalOutputPullEncodedBytes) {
            DecodedTerminalOutputChunk.Invalid("Encoded terminal output exceeds size limit.")
        } else {
            val headBytes = if (wire.headBase64.isEmpty()) {
                ByteArray(0)
            } else {
                try {
                    Base64.decode(wire.headBase64)
                } catch (_: IllegalArgumentException) {
                    return DecodedTerminalOutputChunk.Invalid("Invalid head Base64 payload.")
                }
            }
            val tailBytes = if (wire.tailBase64.isEmpty()) {
                ByteArray(0)
            } else {
                try {
                    Base64.decode(wire.tailBase64)
                } catch (_: IllegalArgumentException) {
                    return DecodedTerminalOutputChunk.Invalid("Invalid tail Base64 payload.")
                }
            }
            val rawSize = headBytes.size.toLong() + tailBytes.size.toLong()
            val expectedSpan = headBytes.size.toULong() + wire.omittedByteCount + tailBytes.size.toULong()
            when {
                rawSize > MaxTerminalOutputSnapshotBytes.toLong() ->
                    DecodedTerminalOutputChunk.Invalid("Decoded terminal output exceeds size limit.")
                wire.offset > wire.nextOffset || wire.nextOffset > wire.totalByteCount ->
                    DecodedTerminalOutputChunk.Invalid("Terminal output offsets are out of bounds.")
                wire.nextOffset - wire.offset != expectedSpan ->
                    DecodedTerminalOutputChunk.Invalid("Terminal output violates byte conservation.")
                else -> DecodedTerminalOutputChunk.Chunk(
                    slice = StdoutSlice(
                        head = headBytes,
                        tail = tailBytes,
                        omittedByteCount = wire.omittedByteCount,
                        offset = wire.offset,
                        nextOffset = wire.nextOffset,
                        totalByteCount = wire.totalByteCount,
                    ),
                    sealed = wire.sealed,
                    sealIncomplete = wire.sealIncomplete,
                )
            }
        }
    }
}
