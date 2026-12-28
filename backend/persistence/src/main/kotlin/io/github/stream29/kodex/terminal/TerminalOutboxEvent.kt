package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.Serializable

@Serializable
public data class TerminalOutboxEvent(
    public val ref: ScriptRunRef,
    public val dispatchTicket: String,
    public val version: Long,
    public val environmentId: String = "",
    public val ownerAgentId: Int? = null,
    public val rootAgentId: Int? = null,
    public val notifyOnExit: Boolean = false,
    public val name: String = "",
    public val command: String = "",
    public val status: StableScriptRunExitedEvent.Status,
    public val exitCode: Int? = null,
)
