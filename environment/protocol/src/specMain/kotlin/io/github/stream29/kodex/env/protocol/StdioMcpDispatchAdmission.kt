package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable

/** No command or closure crosses the relay. The owner rechecks this pin at WS enqueue. */
@Serializable
public data class StdioMcpDispatchAdmission(
    public val serverName: String,
    public val commandHash: String,
    public val generation: ConnectionGeneration,
    public val remoteGeneration: Long,
)
