package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * HTTP route prefix used by Environment Agents to report remote terminal output,
 * heartbeats, and exit status (`POST /agent/v1/terminals/{ref}/report`).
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
 * Default maximum raw bytes carried in one HTTP terminal report chunk (64 KiB).
 */
public const val DefaultTerminalReportChunkBytes: Int = 64 * 1024

/**
 * Maximum HTTP wire body size accepted by `POST /agent/v1/terminals/{ref}/report` (256 KiB).
 */
public const val MaxTerminalReportWireBodyBytes: Int = 256 * 1024

/**
 * Maximum decoded raw output bytes accepted by one HTTP terminal report request (128 KiB).
 */
public const val MaxTerminalReportDecodedBytes: Int = 128 * 1024

/**
 * Required request header carrying the uncompressed unsigned byte offset (`ULong`)
 * for binary (`application/octet-stream`) HTTP terminal reports.
 */
public const val TerminalReportOffsetHeader: String = "X-Kodex-Terminal-Offset"

/**
 * Optional request header carrying the signed decimal process exit code (`Int`)
 * for binary (`application/octet-stream`) HTTP terminal reports.
 */
public const val TerminalReportExitCodeHeader: String = "X-Kodex-Terminal-Exit-Code"

/**
 * Default idle heartbeat interval in milliseconds for running remote terminals (20 seconds).
 */
public const val DefaultTerminalReportHeartbeatMillis: Long = 20_000L

/**
 * Transitional legacy JSON payload accepted by the Backend during rolling upgrades of
 * `POST /agent/v1/terminals/{ref}/report`. New writers send `application/octet-stream`
 * with [TerminalReportOffsetHeader] and optional [TerminalReportExitCodeHeader].
 */
@Serializable
public data class TerminalReportRequest(
    public val offset: ULong,
    public val dataBase64: String = "",
    public val exitCode: Int? = null,
)

/**
 * 200 OK acknowledgement returned by the Backend after accepting a terminal report chunk
 * or heartbeat.
 */
@Serializable
public data class TerminalReportResponse(
    public val acceptedOffset: ULong,
    public val leaseSeconds: Long,
)

/**
 * 409 Conflict payload returned when a terminal report [TerminalReportRequest.offset]
 * is ahead of the Backend's current byte count.
 */
@Serializable
public data class TerminalReportConflictResponse(
    public val error: String,
    public val expectedOffset: ULong,
)
