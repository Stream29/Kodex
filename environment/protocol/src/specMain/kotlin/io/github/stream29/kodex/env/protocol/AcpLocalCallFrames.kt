package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpWriteKind
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.acp.contract.AcpV1PromptResult
import io.github.stream29.kodex.acp.contract.AcpV1SessionUpdate
import kotlin.io.encoding.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Raw UTF-8 chunk size limit for ACP event/stage payloads (64 KiB). */
public const val AcpStreamMaxChunkBytes: Int = 64 * 1024

/** Per-call monotonic credit window size (`64 × 64 KiB = 4 MiB` logical payload). */
public const val AcpStreamCreditWindowChunks: Int = 64

/** Maximum raw UTF-8 byte length for one ACP JSON-RPC NDJSON line (32 MiB). */
public const val AcpStreamMaxLineBytes: Int = 32 * 1024 * 1024

/** Upper bound on per-event JSON envelope overhead beyond the 32 MiB ACP line limit. */
public const val MaxAcpLocalEventEnvelopeOverheadBytes: Int = 256 * 1024

/** Maximum assembled raw UTF-8 byte length for one encoded [AcpLocalCallEvent]. */
public const val MaxAcpLocalEventBytes: Int = AcpStreamMaxLineBytes + MaxAcpLocalEventEnvelopeOverheadBytes

/** Maximum raw UTF-8 byte length for one staged `session/prompt` parts payload. */
public const val MaxAcpLocalStagePayloadBytes: Int = AcpStreamMaxLineBytes

/** Maximum time allowed for one cooperative `session/cancel` wire write (3 s). */
public const val MaxAcpLocalCancelWriteMillis: Long = 3_000L

/** Maximum time allowed for prompt write, native `/compact`, or live config write (30 s). */
public const val MaxAcpLocalOperationTimeoutMillis: Long = 30_000L

/** Maximum time allowed for one independent credential-free config probe (25 s). */
public const val MaxAcpLocalProbeTimeoutMillis: Long = 25_000L

/** Maximum time allowed for closing a temporary probe session (2 s). */
public const val MaxAcpLocalProbeCloseTimeoutMillis: Long = 2_000L

/** Lossless JSON codec for [AcpLocalCallEvent] envelopes (preserves explicit nulls in raw tool deltas). */
public val AcpLocalEventJson: Json = Json {
    classDiscriminator = "event_type"
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = false
}

/** One contiguous slice of a raw UTF-8 payload, Base64-encoded for safe control-frame transport. */
public data class AcpRawByteChunk(
    public val chunkOffset: Int,
    public val totalBytes: Int,
    public val isLastChunk: Boolean,
    public val payloadBase64: String,
)

/** Splits [bytes] into contiguous chunks of at most [maxChunkBytes] raw bytes each. */
public fun encodeAcpRawChunks(
    bytes: ByteArray,
    maxTotalBytes: Int,
    maxChunkBytes: Int = AcpStreamMaxChunkBytes,
): List<AcpRawByteChunk> {
    require(maxTotalBytes > 0) { "maxTotalBytes must be positive." }
    require(maxChunkBytes in 1..AcpStreamMaxChunkBytes) {
        "maxChunkBytes must be within 1..$AcpStreamMaxChunkBytes."
    }
    require(bytes.size in 1..maxTotalBytes) {
        "ACP payload length ${bytes.size} must be within 1..$maxTotalBytes bytes."
    }
    val chunks = ArrayList<AcpRawByteChunk>((bytes.size + maxChunkBytes - 1) / maxChunkBytes)
    var offset = 0
    while (offset < bytes.size) {
        val end = minOf(offset + maxChunkBytes, bytes.size)
        val slice = if (offset == 0 && end == bytes.size) bytes else bytes.copyOfRange(offset, end)
        chunks.add(
            AcpRawByteChunk(
                chunkOffset = offset,
                totalBytes = bytes.size,
                isLastChunk = end == bytes.size,
                payloadBase64 = Base64.Default.encode(slice),
            ),
        )
        offset = end
    }
    return chunks
}

/**
 * Bounded single-event incremental assembler enforcing contiguous byte offsets,
 * consistent `totalBytes`, chunk caps (`<= 64 KiB`), and `maxTotalBytes`.
 * Callers deduplicate repeated chunk sequences before calling [accept].
 */
public class AcpLocalByteAssembler(
    private val maxTotalBytes: Int,
) {
    init {
        require(maxTotalBytes > 0) { "maxTotalBytes must be positive." }
    }

    private var expectedTotalBytes: Int = -1
    private var buffer: ByteArray? = null
    private var receivedBytes: Int = 0

    public val inProgress: Boolean get() = expectedTotalBytes >= 0

    /** Returns the completed payload once [isLastChunk] is true, or `null` while awaiting more chunks. */
    public fun accept(
        chunkOffset: Int,
        totalBytes: Int,
        isLastChunk: Boolean,
        payloadBase64: String,
    ): ByteArray? {
        require(totalBytes in 1..maxTotalBytes) {
            "ACP event totalBytes=$totalBytes exceeds limit $maxTotalBytes."
        }
        val decoded = Base64.Default.decode(payloadBase64)
        require(decoded.size in 1..AcpStreamMaxChunkBytes) {
            "ACP chunk raw size=${decoded.size} must be within 1..$AcpStreamMaxChunkBytes bytes."
        }
        if (expectedTotalBytes < 0) {
            require(chunkOffset == 0) { "First ACP chunk must start at offset 0, got $chunkOffset." }
            expectedTotalBytes = totalBytes
            buffer = ByteArray(totalBytes)
            receivedBytes = 0
        } else {
            require(totalBytes == expectedTotalBytes) {
                "ACP chunk totalBytes mismatch: expected $expectedTotalBytes, got $totalBytes."
            }
            require(chunkOffset == receivedBytes) {
                "ACP chunk offset mismatch: expected $receivedBytes, got $chunkOffset."
            }
        }
        require(decoded.size <= expectedTotalBytes - receivedBytes) {
            "ACP chunk overflows totalBytes=$expectedTotalBytes at offset=$receivedBytes."
        }
        val target = checkNotNull(buffer)
        decoded.copyInto(target, destinationOffset = receivedBytes)
        receivedBytes += decoded.size
        val complete = receivedBytes == expectedTotalBytes
        require(isLastChunk == complete) {
            "ACP chunk isLastChunk=$isLastChunk disagrees with received=$receivedBytes total=$expectedTotalBytes."
        }
        return if (complete) {
            reset()
            target
        } else {
            null
        }
    }

    public fun reset() {
        expectedTotalBytes = -1
        buffer = null
        receivedBytes = 0
    }
}

/**
 * Structured event emitted by Daemon for one authorized local ACP call.
 * Preserves raw tool deltas/IDs, usage, config, stop reason, duration, and top-level RPC error fields.
 */
@Serializable
public sealed interface AcpLocalCallEvent {
    public val isTerminal: Boolean
        get() = when (this) {
            is Completed, is NotAttempted, is Failed, is Interrupted -> true
            is SessionUpdate, is SessionUpdateBatch, is ConfigObserved, is CompactSupport -> false
        }

    @Serializable
    @SerialName("session_update")
    public data class SessionUpdate(
        public val update: AcpV1SessionUpdate,
    ) : AcpLocalCallEvent {
        override fun toString(): String = "AcpLocalCallEvent.SessionUpdate(type=${update.updateType})"
    }

    @Serializable
    @SerialName("session_update_batch")
    public data class SessionUpdateBatch(
        public val updates: List<AcpV1SessionUpdate>,
    ) : AcpLocalCallEvent {
        init {
            require(updates.isNotEmpty()) { "SessionUpdateBatch must not be empty." }
        }

        override fun toString(): String = "AcpLocalCallEvent.SessionUpdateBatch(count=${updates.size})"
    }

    @Serializable
    @SerialName("config_observed")
    public data class ConfigObserved(
        public val externalSessionId: String,
        public val configRev: Long,
        public val options: List<AcpConfigOption>,
    ) : AcpLocalCallEvent {
        init {
            require(externalSessionId.isNotBlank()) { "externalSessionId must not be blank." }
            require(configRev > 0L) { "configRev must be positive." }
        }

        override fun toString(): String =
            "AcpLocalCallEvent.ConfigObserved(configRev=$configRev, options=${options.size})"
    }

    @Serializable
    @SerialName("compact_support")
    public data class CompactSupport(
        public val externalSessionId: String,
        public val supported: Boolean,
    ) : AcpLocalCallEvent {
        init {
            require(externalSessionId.isNotBlank()) { "externalSessionId must not be blank." }
        }

        override fun toString(): String = "AcpLocalCallEvent.CompactSupport(supported=$supported)"
    }

    @Serializable
    @SerialName("completed")
    public data class Completed(
        public val result: AcpV1PromptResult,
        public val cancelWritesEntered: Int,
        public val dirtyCancelExit: Boolean,
    ) : AcpLocalCallEvent {
        init {
            require(cancelWritesEntered >= 0) { "cancelWritesEntered must be non-negative." }
        }

        override fun toString(): String =
            "AcpLocalCallEvent.Completed(stopReason=${result.stopReason}, cancelWritesEntered=$cancelWritesEntered, dirty=$dirtyCancelExit)"
    }

    @Serializable
    @SerialName("not_attempted")
    public data class NotAttempted(
        public val stage: String,
        public val message: String,
        public val retryable: Boolean,
    ) : AcpLocalCallEvent {
        override fun toString(): String = "AcpLocalCallEvent.NotAttempted(stage=$stage, retryable=$retryable)"
    }

    @Serializable
    @SerialName("failed")
    public data class Failed(
        public val stage: String,
        public val message: String,
        public val rpcCode: String? = null,
        public val rpcMessage: String? = null,
        public val rpcDataJson: String? = null,
        public val retryable: Boolean = false,
        public val cancelWritesEntered: Int = 0,
        public val dirtyCancelExit: Boolean = false,
        public val wireSendEntered: Boolean = true,
    ) : AcpLocalCallEvent {
        init {
            require(cancelWritesEntered >= 0) { "cancelWritesEntered must be non-negative." }
        }

        override fun toString(): String =
            "AcpLocalCallEvent.Failed(stage=$stage, rpcCode=$rpcCode, retryable=$retryable, cancelWritesEntered=$cancelWritesEntered, dirty=$dirtyCancelExit)"
    }

    @Serializable
    @SerialName("interrupted")
    public data class Interrupted(
        public val message: String,
        public val wireSendEntered: Boolean,
    ) : AcpLocalCallEvent {
        override fun toString(): String = "AcpLocalCallEvent.Interrupted(wireSendEntered=$wireSendEntered)"
    }
}

public fun encodeAcpLocalCallEvent(event: AcpLocalCallEvent): ByteArray =
    AcpLocalEventJson.encodeToString(AcpLocalCallEvent.serializer(), event).encodeToByteArray()

public fun decodeAcpLocalCallEvent(bytes: ByteArray): AcpLocalCallEvent =
    AcpLocalEventJson.decodeFromString(AcpLocalCallEvent.serializer(), bytes.decodeToString())

/** Result of staging ordered prompt parts before PG commits the dispatch cursor. */
@Serializable
public sealed interface AcpLocalStageOutcome {
    public val stageId: String

    @Serializable
    @SerialName("staged")
    public data class Staged(
        override val stageId: String,
        public val lineBytes: Int,
        public val step: AcpWriteStep,
    ) : AcpLocalStageOutcome {
        init {
            require(step.kind != AcpWriteKind.Configure)
            require(stageId.isNotBlank()) { "stageId must not be blank." }
            require(lineBytes in 1..AcpStreamMaxLineBytes) {
                "lineBytes=$lineBytes must be within 1..$AcpStreamMaxLineBytes."
            }
        }
    }

    @Serializable
    @SerialName("rejected")
    public data class Rejected(
        override val stageId: String,
        public val stage: String,
        public val message: String,
        public val retryable: Boolean,
    ) : AcpLocalStageOutcome {
        override fun toString(): String =
            "AcpLocalStageOutcome.Rejected(stageId=$stageId, stage=$stage, retryable=$retryable)"
    }

    @Serializable
    @SerialName("stale")
    public data class Stale(
        override val stageId: String,
    ) : AcpLocalStageOutcome
}

/** Result of one serialized `session/set_config_option` call on a held Daemon attachment. */
@Serializable
public sealed interface AcpLocalConfigOutcome {
    @Serializable
    @SerialName("succeeded")
    public data class Succeeded(
        public val options: List<AcpConfigOption>,
        public val freshObservedValue: String?,
        public val configRev: Long,
    ) : AcpLocalConfigOutcome {
        init {
            require(configRev >= 0L) { "configRev must be non-negative." }
        }

        override fun toString(): String =
            "AcpLocalConfigOutcome.Succeeded(options=${options.size}, configRev=$configRev)"
    }

    @Serializable
    @SerialName("rejected")
    public data class Rejected(
        public val stage: String,
        public val message: String,
        public val rpcCode: String? = null,
        public val retryable: Boolean = false,
    ) : AcpLocalConfigOutcome {
        override fun toString(): String =
            "AcpLocalConfigOutcome.Rejected(stage=$stage, rpcCode=$rpcCode, retryable=$retryable)"
    }

    @Serializable
    @SerialName("disconnected")
    public data object Disconnected : AcpLocalConfigOutcome

    @Serializable
    @SerialName("stale")
    public data object Stale : AcpLocalConfigOutcome
}

/** Reply status for one deduplicated, sequence-gated cooperative `session/cancel`. */
@Serializable
public enum class AcpLocalCancelStatus {
    Entered,
    IgnoredNotReady,
    IgnoredSealed,
    IgnoredDuplicate,
    RejectedNeedsFence,
    Stale,
}

/** The last writer compares the original stage, connection, step and bytes before consuming it. */
@Serializable
public data class AcpLocalPromptAuthorization(
    public val binding: AcpCallBinding,
    public val stageId: String,
    public val step: AcpWriteStep,
    public val writeTimeoutMs: Long,
) {
    init {
        require(stageId.isNotBlank()) { "stageId must not be blank." }
        require(step.kind != AcpWriteKind.Configure && step.matchesPurpose(binding.call.pin))
        require(writeTimeoutMs in 1L..MaxAcpLocalOperationTimeoutMillis) {
            "writeTimeoutMs=$writeTimeoutMs must be within 1..$MaxAcpLocalOperationTimeoutMillis."
        }
    }

    override fun toString(): String =
        "AcpLocalPromptAuthorization(binding=$binding, stageId=$stageId, step=${step.index}, kind=${step.kind})"
}

/** Result of one independent, short-lived, credential-free Daemon ACP config probe. */
@Serializable
public sealed interface AcpLocalProbeOutcome {
    @Serializable
    @SerialName("succeeded")
    public data class Succeeded(
        public val configOptions: List<AcpConfigOption>,
    ) : AcpLocalProbeOutcome {
        override fun toString(): String =
            "AcpLocalProbeOutcome.Succeeded(options=${configOptions.size})"
    }

    @Serializable
    @SerialName("empty_agy_catalog")
    public data class EmptyAgyCatalog(
        public val message: String,
    ) : AcpLocalProbeOutcome {
        override fun toString(): String = "AcpLocalProbeOutcome.EmptyAgyCatalog"
    }

    @Serializable
    @SerialName("failed")
    public data class Failed(
        public val stage: String,
        public val message: String,
        public val retryable: Boolean = false,
    ) : AcpLocalProbeOutcome {
        override fun toString(): String =
            "AcpLocalProbeOutcome.Failed(stage=$stage, retryable=$retryable)"
    }

    @Serializable
    @SerialName("timed_out")
    public data object TimedOut : AcpLocalProbeOutcome

    @Serializable
    @SerialName("disconnected")
    public data object Disconnected : AcpLocalProbeOutcome
}
