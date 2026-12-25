package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId

/** Terminals survive WS replacement. A process without a terminal is bound to one WS generation. */
public data class AgentCliHostKey(
    public val agentId: AgentId,
    public val invocationId: String,
    public val environmentId: EnvironmentId,
    public val connectionGeneration: ConnectionGeneration? = null,
    public val terminalId: EnvironmentTerminalRef? = null,
)
