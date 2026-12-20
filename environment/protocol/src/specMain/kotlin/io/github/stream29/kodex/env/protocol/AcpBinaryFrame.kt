package io.github.stream29.kodex.env.protocol

/** Single-source maximum uncompressed or wire payload size per ACP stream chunk (64 KiB). */
public const val AcpStreamMaxChunkBytes: Int = 64 * 1024

/** Single-source per-bridge d2c credit window in chunks (64 chunks, up to 4 MiB). */
public const val AcpStreamCreditWindowChunks: Int = 64

/** Single-source maximum assembled ACP NDJSON-RPC line length in UTF-8 bytes (32 MiB). */
public const val AcpStreamMaxLineBytes: Int = 32 * 1024 * 1024

/** Wire version byte for ACP v1 WebSocket binary frames. */
public const val AcpBinaryFrameVersion: Byte = 0x01

/** Fixed header length before the variable-length UTF-8 bridge ID (18 bytes). */
public const val AcpBinaryFrameFixedHeaderBytes: Int = 18

/** Maximum allowed UTF-8 byte length for a binary ACP frame bridge ID (128 bytes). */
public const val AcpBinaryFrameMaxBridgeIdBytes: Int = 128

/** Maximum total header length including the 128-byte bridge ID (146 bytes). */
public const val AcpBinaryFrameMaxHeaderBytes: Int =
    AcpBinaryFrameFixedHeaderBytes + AcpBinaryFrameMaxBridgeIdBytes

/** Maximum total ACP v1 binary WebSocket message length (65,682 bytes). */
public const val AcpBinaryFrameMaxMessageBytes: Int =
    AcpBinaryFrameMaxHeaderBytes + AcpStreamMaxChunkBytes

/**
 * Payload encoding indicator at offset 5 of an ACP v1 binary WebSocket frame.
 */
public enum class AcpBinaryEncoding(
    public val wireCode: Byte,
) {
    /** Raw uncompressed ACP stdio bytes. */
    Identity(0x00),

    /** Independent RFC 1950 zlib-compressed block (with Adler-32 trailer). */
    Zlib(0x01),
}

/**
 * Trusted routing identity extracted from the validated prefix of an ACP v1 binary frame.
 */
public data class AcpBinaryRoute(
    public val generation: ConnectionGeneration,
    public val bridgeId: String,
)

/**
 * Failure categories produced by strict ACP v1 binary frame decoding.
 */
public enum class AcpBinaryFrameErrorKind {
    TruncatedHeader,
    InvalidMagic,
    UnsupportedVersion,
    InvalidGeneration,
    InvalidBridgeIdLength,
    TruncatedBridgeId,
    InvalidBridgeIdUtf8,
    NonZeroFlags,
    UnknownEncoding,
    EmptyPayload,
    PayloadTooLarge,
}

/**
 * Validated ACP v1 binary WebSocket message carrying either raw or RFC 1950 zlib payload bytes.
 */
public class AcpBinaryFrame(
    public val generation: ConnectionGeneration,
    public val bridgeId: String,
    public val encoding: AcpBinaryEncoding,
    public val payload: ByteArray,
) {
    init {
        val bridgeIdBytes = bridgeId.encodeToByteArray()
        require(bridgeIdBytes.size in 1..AcpBinaryFrameMaxBridgeIdBytes) {
            "ACP binary bridgeId UTF-8 byte length must be in 1..$AcpBinaryFrameMaxBridgeIdBytes, got ${bridgeIdBytes.size}"
        }
        require(payload.size in 1..AcpStreamMaxChunkBytes) {
            "ACP binary payload length must be in 1..$AcpStreamMaxChunkBytes, got ${payload.size}"
        }
    }

    public val route: AcpBinaryRoute
        get() = AcpBinaryRoute(generation = generation, bridgeId = bridgeId)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AcpBinaryFrame) return false
        return generation == other.generation &&
            bridgeId == other.bridgeId &&
            encoding == other.encoding &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = generation.hashCode()
        result = 31 * result + bridgeId.hashCode()
        result = 31 * result + encoding.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    override fun toString(): String =
        "AcpBinaryFrame(generation=$generation, bridgeId=$bridgeId, encoding=$encoding, payloadBytes=${payload.size})"
}

/**
 * Outcome of decoding one complete ACP v1 binary WebSocket message.
 */
public sealed interface AcpBinaryFrameDecodeResult {
    /**
     * Header prefix could not establish a trustworthy `(generation, bridgeId)` route.
     * Receivers should rate-limit log the reason and length and drop without touching live bridges.
     */
    public data class Unroutable(
        public val kind: AcpBinaryFrameErrorKind,
        public val reason: String,
        public val wireBytes: Long,
    ) : AcpBinaryFrameDecodeResult

    /**
     * Prefix established [route], but flags, encoding, or payload framing is invalid.
     * Receivers must first verify [route] matches a live bridge on the current connection
     * before terminating that bridge; stale or unknown routes are dropped silently.
     */
    public data class RoutedError(
        public val route: AcpBinaryRoute,
        public val kind: AcpBinaryFrameErrorKind,
        public val reason: String,
        public val wireBytes: Long,
    ) : AcpBinaryFrameDecodeResult

    /**
     * Framing is valid; callers must verify `frame.route` against live bridges before
     * decompressing any [AcpBinaryEncoding.Zlib] payload.
     */
    public class Valid(
        public val frame: AcpBinaryFrame,
        public val wireBytes: Long,
    ) : AcpBinaryFrameDecodeResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Valid) return false
            return frame == other.frame && wireBytes == other.wireBytes
        }

        override fun hashCode(): Int = 31 * frame.hashCode() + wireBytes.hashCode()

        override fun toString(): String = "Valid(frame=$frame, wireBytes=$wireBytes)"
    }
}

/**
 * Stateful bounded reassembler for WebSocket binary message fragments.
 *
 * Accumulates fragments in order until `fin == true`. If total message bytes exceed
 * [AcpBinaryFrameMaxMessageBytes], stops saving body bytes and retains at most the
 * [AcpBinaryFrameMaxHeaderBytes]-byte prefix needed to identify a live bridge upon `fin`.
 */
public interface AcpBinaryFragmentAssembler {
    /** Whether a fragmented binary message is currently in progress awaiting `fin == true`. */
    public val hasPendingFragments: Boolean

    /**
     * Feeds one binary WebSocket fragment. Returns `null` while awaiting further fragments,
     * or the decoded message result once `fin == true`.
     */
    public fun accept(fragment: ByteArray, fin: Boolean): AcpBinaryFrameDecodeResult?

    /** Discards any in-progress fragment state (e.g. on disconnect, superseding, or framing reset). */
    public fun reset()
}

/** Encodes [frame] into the canonical big-endian ACP v1 binary wire format. */
public expect fun encodeAcpBinaryFrame(frame: AcpBinaryFrame): ByteArray

/** Encodes an ACP v1 binary wire frame from components. */
public expect fun encodeAcpBinaryFrame(
    generation: ConnectionGeneration,
    bridgeId: String,
    encoding: AcpBinaryEncoding,
    payload: ByteArray,
): ByteArray

/**
 * Strictly decodes an ACP v1 binary message (or a bounded prefix of an oversized message
 * whose full length is [actualWireBytes]).
 *
 * Validates magic, version, positive generation, bridgeId length, and strict UTF-8 bridgeId
 * before inspecting flags, encoding, or payload bounds, and checks payload bounds before copying.
 */
public expect fun decodeAcpBinaryFrame(
    bytes: ByteArray,
    actualWireBytes: Long = bytes.size.toLong(),
): AcpBinaryFrameDecodeResult

/** Creates a fresh [AcpBinaryFragmentAssembler] for one WebSocket connection. */
public expect fun AcpBinaryFragmentAssembler(): AcpBinaryFragmentAssembler
