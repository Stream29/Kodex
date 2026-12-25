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

    public fun project(caller: UserContext, state: McpManagedServerState): McpManagedServerState? {
        if (!owner.isVisibleTo(caller) || state.serverName != serverId) return null
        val named = state.copy(serverName = name, serverId = serverId, owner = owner)
        if (owner.canWriteBy(caller)) return named
        return named.copy(
            readOnly = true, headerNames = emptyList(), oauth = null, streamableHttpUrl = null,
            description = "", stdioCommand = null,
            authentication = if (state.authentication is McpAuthenticationState.Failed) {
                McpAuthenticationState.Failed("Authentication failed.")
            } else state.authentication,
            connection = (state.connection as? McpClientState.Failed)?.copy(diagnostic = null) ?: state.connection,
        )
    }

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
