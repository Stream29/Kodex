package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * HTTP route prefix for Environment Agent terminal reporting (`/agent/v1/terminals`).
 * Active metadata reports use `{prefix}/{ref}/report/v2`; legacy `{prefix}/{ref}/report`
 * is retired and returns `400 Bad Request`. Retained for route assembly and maintenance checks.
 */
public const val AgentTerminalReportPathPrefix: String = "/agent/v1/terminals"

/** Trusted daemon only. POST {prefix}/{ref}/report/v2, no output bytes. ACK is 204. */
public const val TerminalMetadataReportSuffix: String = "/report/v2"
public const val MaxTerminalMetadataReportBytes: Int = 1024

/**
 * Canonical UTF-8 JSON from this codec only. The count is an unsigned decimal string, never
 * a floating-point number. The authenticated environment is deliberately not a wire field.
 */
public class TerminalMetadataReport(
    public val dispatchTicket: String,
    public val totalByteCount: ULong,
    public val exitCode: Int?,
) {
    @Serializable
    private class Wire(val dispatchTicket: String, val totalByteCount: String, val exitCode: Int? = null)

    public fun encode(): ByteArray? {
        if (dispatchTicket.length !in 1..MaxTerminalMetadataReportBytes || dispatchTicket.isBlank()) return null
        val wire = Wire(dispatchTicket, totalByteCount.toString(), exitCode)
        return try {
            Json.encodeToString(Wire.serializer(), wire).encodeToByteArray(throwOnInvalidSequence = true)
                .takeIf { it.size <= MaxTerminalMetadataReportBytes }
        } catch (_: CharacterCodingException) {
            null
        }
    }

    public companion object {
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        private val decoder = Json { exceptionsWithDebugInfo = false }

        public fun decode(bytes: ByteArray): TerminalMetadataReport? {
            if (bytes.size > MaxTerminalMetadataReportBytes) return null
            return try {
                val wire = decoder.decodeFromString(Wire.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
                val count = wire.totalByteCount.toULongOrNull() ?: return null
                val report = TerminalMetadataReport(wire.dispatchTicket, count, wire.exitCode)
                // Also reject duplicate keys, mixed formats and noncanonical numeric forms.
                report.takeIf { bytes.contentEquals(it.encode()) }
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: CharacterCodingException) {
                null
            }
        }
    }
}

/**
 * Legacy binary terminal report offset header name, rejected by `POST {prefix}/{ref}/report/v2`.
 */
public const val TerminalReportOffsetHeader: String = "X-Kodex-Terminal-Offset"

/**
 * Legacy binary terminal report exit-code header name, rejected by `POST {prefix}/{ref}/report/v2`.
 */
public const val TerminalReportExitCodeHeader: String = "X-Kodex-Terminal-Exit-Code"

/**
 * Default idle heartbeat interval in milliseconds for running remote terminals (20 seconds).
 */
public const val DefaultTerminalReportHeartbeatMillis: Long = 20_000L

/**
 * Retired legacy JSON payload for `POST /agent/v1/terminals/{ref}/report`.
 * The backend no longer accepts writes on that endpoint (returns `400 Bad Request`);
 * this declaration does not provide runtime compatibility and is retained only until
 * legacy clients are confirmed offline and drained.
 */
@Serializable
public data class TerminalReportRequest(
    public val offset: ULong,
    public val dataBase64: String = "",
    public val exitCode: Int? = null,
)
