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
 * Default idle heartbeat interval in milliseconds for running remote terminals (20 seconds).
 */
public const val DefaultTerminalReportHeartbeatMillis: Long = 20_000L

/**
 * Ordered HTTP report payload sent by an Environment Agent to
 * `POST /agent/v1/terminals/{ref}/report`.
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
