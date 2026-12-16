@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.backend.http

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

public const val BusinessHttpPrefix: String = "/api"
/** Request header carrying the client's Kodex release version for business compatibility. */
public const val BusinessProtocolHeader: String = "X-Kodex-Protocol"

/**
 * Formats the full `X-Kodex-Protocol` wire version enforced by the backend's HTTP 426 gate.
 * [BusinessWireRevision] is generated from `kodex.businessWireRevision` in gradle.properties.
 *
 * Uses `-bw<rev>` (strictly within `[0-9A-Za-z._-]`) so already-deployed thin `kodex` launchers
 * accept `manifest.business_protocol` during auto-update and query parameters stay URL-safe.
 */
public fun businessProtocolVersion(applicationVersion: String): String =
    "$applicationVersion-bw$BusinessWireRevision"
public const val BusinessJsonContentType: String = "application/json"
public const val BusinessSseContentType: String = "text/event-stream; charset=utf-8"
public const val BusinessCacheControl: String = "no-store"
public const val BusinessMaxUrlBytes: Int = 8 * 1024
/** A turn-control admission receipt, not an execution result. */
public const val BusinessControlAcceptedStatus: Int = 202
/** One timestamp and UUIDv4 per explicit NeverReplay command, not a request correlation ID. */
public const val BusinessCommandNonceHeader: String = "X-Kodex-Command-Nonce"

/**
 * Safe diagnostics for a rejected wire value. [details] contains `category` and `message`, plus
 * `field` (a declared schema path), `offset` (a zero-based UTF-16 position when known), and
 * `expected` where applicable. It never includes input values, unknown keys, or raw causes.
 */
public class BusinessWireException internal constructor(
    message: String,
    public val details: JsonObject,
) : SerializationException(message)

/** UTF-8 JSON, typed 64-bit decimal strings and padded Base64 bytes, without modifying legacy JSON. */
public expect object BusinessJson {
    /** @throws kotlinx.serialization.SerializationException for invalid wire JSON or a value that cannot be encoded. */
    public fun <T> encode(serializer: SerializationStrategy<T>, value: T): String

    /** Encodes [value] into its wire-normalized JSON element tree without rendering to text. */
    public fun <T> encodeToElement(serializer: SerializationStrategy<T>, value: T): JsonElement

    /** @throws kotlinx.serialization.SerializationException for invalid JSON or a typed wire violation. */
    public fun <T> decode(deserializer: DeserializationStrategy<T>, text: String): T

    /** Decodes [element] from a wire-normalized JSON element tree. */
    public fun <T> decodeFromElement(deserializer: DeserializationStrategy<T>, element: JsonElement): T

    /** @throws kotlinx.serialization.SerializationException for invalid UTF-8 or a typed wire violation. */
    public fun <T> decode(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T
}

/** Absolute next byte position of one field, never an event id or UTF-16 index. */
public expect object BusinessUtf8 {
    /** @throws IllegalArgumentException if [text] contains an unpaired surrogate. */
    public fun byteCount(text: String): UInt

    /** @throws IllegalArgumentException for invalid Unicode or an overflowing position. */
    public fun advance(offset: UInt, text: String): UInt

    /** Checks a position relative to a whole, valid UTF-8 buffer (including its current end). */
    public fun isBoundary(utf8: ByteArray, offset: UInt): Boolean
}

/** Canonical decimal scalar grammar, shared by URL fields and typed JSON. */
public expect object BusinessDecimal {
    public fun intOrNull(text: String): Int?
    public fun uintOrNull(text: String): UInt?
    public fun longOrNull(text: String): Long?
    public fun ulongOrNull(text: String): ULong?
}

/** Exactly 128 bits encoded using unpadded, canonical base64url. */
public expect fun isBusinessOpaqueReference(text: String): Boolean

/** Only set from trusted evidence about the effect of this particular operation. */
@Serializable
public enum class BusinessEffect {
    @SerialName("not_applied") NotApplied,
    @SerialName("accepted") Accepted,
    @SerialName("partial") Partial,
    @SerialName("unknown") Unknown,
}

/** Machine-classified failures; domain result values are not represented here. */
@Serializable
public enum class BusinessErrorCode(public val status: Int) {
    INVALID_REQUEST(400), INVALID_EVENT_ID(400),
    UNAUTHENTICATED(401),
    FORBIDDEN(403), SQL_REQUIRES_OPERATOR_BEARER(403),
    AGENT_NOT_FOUND(404), SESSION_NOT_FOUND(404), SHELL_NOT_REGISTERED(404), SCHEDULE_NOT_FOUND(404),
    MCP_SERVER_NOT_FOUND(404), MCP_TOOL_NOT_FOUND(404), ASK_NOT_FOUND(404), CREDENTIAL_NOT_FOUND(404),
    SUBSCRIPTION_STREAM_NOT_FOUND(404), NOT_FOUND(404),
    SESSION_HAS_RUNNING_SUBAGENTS(409), SESSION_HAS_SCHEDULES(409),
    CACHE_NONCE_MISMATCH(409), TURN_BUSY(409), OAUTH_BUSY(409), MCP_SERVER_DISABLED(409), CREDENTIAL_LABEL_CONFLICT(409),
    PROVIDER_GENERATION_CONFLICT(409),
    ASK_ALREADY_ANSWERED(409), ASK_ALREADY_CANCELLED(409), SHELL_STDIN_CLOSED(409), OUTPUT_NOT_CURRENT(409),
    COMMAND_ATTEMPT_UNCONFIRMED(409), GENERATION_EXHAUSTED(409),
    UNISSUED_GENERATION(409), STALE_GENERATION(409), SCHEDULE_DEAD_LETTERED(409),
    ACP_CLIENT_CONFIG_CONFLICT(409),
    ACP_CLIENT_NOT_FOUND(404),
    CONTROL_PAYLOAD_CONFLICT(409), REVERT_CLOCK_MISMATCH(409), STREAM_NOT_CURRENT(409),
    OAUTH_RESULT_UNAVAILABLE(410), OUTPUT_NOT_RETAINED(410), STREAM_NOT_RETAINED(410),
    EVENT_EXPIRED(410), CURSOR_EXPIRED(410),
    REQUEST_TOO_LARGE(413), UNSUPPORTED_MEDIA_TYPE(415),
    OFFSET_OUT_OF_RANGE(416), OFFSET_NOT_UTF8_BOUNDARY(416),
    INVALID_SETTINGS(422), INVALID_HISTORY_BOUNDARY(422), INVALID_ENVIRONMENT_OR_DIRECTORY(422),
    INVALID_SCHEDULE(422), INVALID_ACCESS_TARGET(422), ASK_DISABLED(422), INVALID_OAUTH_TARGET(422),
    FORK_NOT_ALLOWED(422), UNSUPPORTED_IMAGE_INPUT(422),
    UPGRADE_REQUIRED(426), BUSY(429),
    INTERNAL(500), SUBAGENT_NOTICE_FAILED(500), AGENT_RUN_FAILURE_REPORTED(500), PENDING_CLEAR_PARTIALLY_COMMITTED(500),
    PROVIDER_FAILED(502),
    UNAVAILABLE(503), PROVIDER_UNAVAILABLE(503), RESPONSE_LIMIT(503),
    DEADLINE_EXCEEDED(504),
}

/** [requestId] is for correlation, not idempotency. [details] must be safe structured diagnostics. */
@Serializable
public data class BusinessError(
    public val code: BusinessErrorCode,
    public val requestId: String,
    public val effect: BusinessEffect? = null,
    public val details: JsonElement? = null,
)

/** Distinguishes failure before sending, authoritative failure, and unconfirmed receipt/effect. */
public sealed interface BusinessCallFailure {
    public data object NotSent : BusinessCallFailure
    public data class Reported(public val error: BusinessError) : BusinessCallFailure
    public data object Unconfirmed : BusinessCallFailure
    /** Interrupted read-only stream attempt; its caller may retry with a revised request. */
    public data object Transient : BusinessCallFailure
}

/** Failure carrier for transport adapters, not a substitute for domain result values. */
public class BusinessCallException(
    public val failure: BusinessCallFailure,
    public val routeId: String? = null,
    public val detail: String? = null,
    cause: Throwable? = null,
    /** Validated rejection, when known; it does not establish the effect of an ambiguous command. */
    public val reportedError: BusinessError? = (failure as? BusinessCallFailure.Reported)?.error,
) : Exception(formatBusinessCallFailureMessage(failure, routeId, detail, cause), cause)

/** Human-readable diagnostics; callers must not use this text to classify failures. */
public expect fun formatBusinessCallFailureMessage(
    failure: BusinessCallFailure,
    routeId: String? = null,
    detail: String? = null,
    cause: Throwable? = null,
): String

public enum class BusinessSseEvent(public val wireName: String) {
    Snapshot("snapshot"), Text("text"), Error("error"),
}

/** Shared framing, independent of stream IO. EOF, truncation and keepalive do not deliver a value. */
public expect object BusinessSse {
    /** Encodes one event with exactly one JSON data line and no SSE id. */
    public fun <T> frame(event: BusinessSseEvent, serializer: SerializationStrategy<T>, value: T): String

    /** Decodes one complete UTF-8 frame of this protocol, or null for the keepalive comment. */
    public fun <T> decodeFrame(
        frame: ByteArray,
        expected: BusinessSseEvent,
        deserializer: DeserializationStrategy<T>,
    ): BusinessSseFrame<T>?
}

public sealed interface BusinessSseFrame<out T> {
    public data class Value<T>(public val value: T) : BusinessSseFrame<T>
    /** Terminal for the subscription, not proof of business completion. */
    public data class Error(public val error: BusinessError) : BusinessSseFrame<Nothing>
}

public const val BusinessSseKeepalive: String = ": keepalive\n\n"
public const val BusinessSseInFlightBytes: Int = 128 * 1024 * 1024
public const val BusinessSseMaxConsecutiveFailures: Int = 5
public val BusinessSseKeepaliveInterval: Duration = 15.seconds
public val BusinessSseWriteTimeout: Duration = 15.seconds
public val BusinessSseInitialBackoff: Duration = 0.5.seconds
public val BusinessSseMaxBackoff: Duration = 15.seconds
public val BusinessHttpConnectTimeout: Duration = 5.seconds
public val BusinessHttpClientDeadlineGrace: Duration = 5.seconds
