package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable

/**
 * HTTP route prefix used by Environment Agents to report remote terminal output,
 * heartbeats, and exit status (`POST /agent/v1/terminals/{ref}/report`).
 */
public const val AgentTerminalReportPathPrefix: String = "/agent/v1/terminals"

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
