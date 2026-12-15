package io.github.stream29.kodex.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One physical Responses attempt. Offsets are monotonic nanoseconds from this attempt's start;
 * start_ns is relative to the logical request. No payloads, headers or exception text.
 */
@Serializable
public data class ResponsesAttemptDiagnostics(
    @SerialName("start_ns") public val startNs: Long,
    public val transport: String?,
    public val outcome: String,
    public val stage: String,
    public val reason: String? = null,
    @SerialName("http_status") public val httpStatus: Int? = null,
    @SerialName("connection_generation") public val connectionGeneration: Long? = null,
    @SerialName("connection_reused") public val connectionReused: Boolean? = null,
    @SerialName("handshake_ns") public val handshakeNs: Long? = null,
    @SerialName("request_mode") public val requestMode: String? = null,
    /** UTF-8 application body before compression. Encoded bytes are available only for HTTP. */
    @SerialName("request_raw_bytes") public val requestRawBytes: Long? = null,
    /** Full projection before trimming; can be known even for a rejected, unsent WS message. */
    @SerialName("request_full_raw_bytes") public val requestFullRawBytes: Long? = null,
    @SerialName("request_encoded_bytes") public val requestEncodedBytes: Long? = null,
    @SerialName("request_encoding") public val requestEncoding: String? = null,
    /** Concurrent sampling attempts with this provider ID in this process, including this attempt. */
    @SerialName("provider_in_flight") public val providerInFlight: Int? = null,
    @SerialName("prepare_ns") public val prepareNs: Long? = null,
    @SerialName("submit_ns") public val submitNs: Long? = null,
    /** OkHttp WebSocket.send accepted the frame. This is not a socket write timestamp. */
    @SerialName("enqueue_ns") public val enqueueNs: Long? = null,
    @SerialName("first_inbound_ns") public val firstInboundNs: Long? = null,
    @SerialName("first_progress_ns") public val firstProgressNs: Long? = null,
    @SerialName("response_end_ns") public val responseEndNs: Long? = null,
    @SerialName("duration_ns") public val durationNs: Long,
    @SerialName("consume_count") public val consumeCount: Long = 0,
    @SerialName("consume_max_ns") public val consumeMaxNs: Long? = null,
    @SerialName("consume_total_ns") public val consumeTotalNs: Long? = null,
)
