package io.github.stream29.kodex.mcp.cloud

import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.openai.CallToolResult
import kotlinx.serialization.json.JsonObject

/** One API-wide pool is keyed by stable server IDs. Names are local to a tenant. */
public data class McpServerRef(
    public val serverId: String,
    public val owner: ResourceOwner,
    public val name: String,
    public val generation: Long,
) {
    init {
        require(owner != ResourceOwner.Platform) { "Only User and Tenant may own MCP servers." }
    }

    public fun bind(state: McpManagedServerState): McpManagedServerState? {
        if (state.serverName != serverId) return null
        return state.copy(serverName = name, serverId = serverId, owner = owner, editGeneration = generation)
    }

    public fun project(caller: UserContext, state: McpManagedServerState): McpManagedServerState? =
        bind(state)?.projectFor(caller)

    /** The underlying client and catalog remain shared. Never hand out its unguarded reconnect handle. */
    public fun bind(
        caller: UserContext, client: McpClient, requireCurrent: suspend (write: Boolean) -> Unit,
    ): McpClient? {
        if (!owner.isVisibleTo(caller) || client.serverName != serverId) return null
        return object : McpClient by client {
            override val serverName: String = name
            override suspend fun reconnect() {
                require(owner.canWriteBy(caller))
                requireCurrent(true)
                client.reconnect()
            }

            override fun listTools(): List<McpTool> = client.listTools().map { tool ->
                object : McpTool by tool {
                    override val serverName: String = name
                    override suspend fun call(arguments: JsonObject): CallToolResult {
                        requireCurrent(false)
                        return tool.call(arguments)
                    }
                }
            }
        }
    }
}

/** Apply caller visibility to a summary already bound to its source row. */
public fun McpManagedServerState.projectFor(caller: UserContext): McpManagedServerState? {
    val boundOwner = owner ?: return null
    if (serverId.isNullOrBlank() || boundOwner == ResourceOwner.Platform || !boundOwner.isVisibleTo(caller)) return null
    if (boundOwner.canWriteBy(caller)) return if (readOnly && editGeneration != null) copy(editGeneration = null) else this
    return copy(
        readOnly = true, headerNames = emptyList(), oauth = null, streamableHttpUrl = null,
        description = "", stdioCommand = null,
        authentication = if (authentication is McpAuthenticationState.Failed) {
            McpAuthenticationState.Failed("Authentication failed.")
        } else authentication,
        connection = (connection as? McpClientState.Failed)?.copy(diagnostic = null) ?: connection,
        editGeneration = null,
    )
}
