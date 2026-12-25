package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.serialization.Serializable

@Serializable
public data class TerminalOutboxEvent(
    public val ref: EnvironmentTerminalRef,
    public val dispatchTicket: String,
    public val version: Long,
    public val environmentId: String = "",
    public val ownerAgentId: Int? = null,
    public val rootAgentId: Int? = null,
    public val notifyOnExit: Boolean = false,
    public val name: String = "",
    public val command: String = "",
    public val status: StableTerminalExitedEvent.Status,
    public val exitCode: Int? = null,
)
