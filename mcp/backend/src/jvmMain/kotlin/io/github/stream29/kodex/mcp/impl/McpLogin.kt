package io.github.stream29.kodex.mcp.impl

import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOperationRejected

public class McpLogin(
    private val mcp: McpManagerImpl,
    private val client: DefaultMcpOAuthClient,
) {
    public suspend fun prepareMcp(serverName: String, redirectUri: String): PreparedMcpOAuthLogin =
        mcp.prepareLogin(serverName, redirectUri)

    public suspend fun completeMcp(
        serverName: String,
        context: McpOAuthPendingContext,
        code: String,
    ): McpOAuthConfiguration.Initialized {
        val initialized = client.exchangeAuthorizationCode(context, code)
        mcp.commitLogin(serverName, context, initialized)
        return initialized
    }

    public suspend fun logoutMcpServer(name: String, busy: Boolean): Unit {
        if (busy) {
            throw IllegalArgumentException("MCP server '$name' is currently authorizing.", McpOperationRejected.oauthBusy())
        }
        mcp.logout(name)
    }
}
