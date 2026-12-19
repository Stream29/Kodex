package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.impl.PreparedMcpOAuthLogin
import io.github.stream29.kodex.provider.OAuthAttemptStore
import io.github.stream29.kodex.rpc.models.OAuthTarget

public class McpLogin internal constructor(
    private val mcp: McpManagerImpl,
    private val client: DefaultMcpOAuthClient,
) {
    public suspend fun prepareMcp(target: OAuthTarget.Mcp, redirectUri: String): PreparedMcpOAuthLogin =
        mcp.prepareLogin(target.serverName, redirectUri)

    public suspend fun completeMcp(
        target: OAuthTarget.Mcp,
        context: McpOAuthPendingContext,
        code: String,
    ): McpOAuthConfiguration.Initialized {
        val initialized = client.exchangeAuthorizationCode(context, code)
        mcp.commitLogin(target.serverName, context, initialized)
        return initialized
    }

    internal suspend fun logoutMcpServer(name: String, attempts: OAuthAttemptStore?) {
        if (attempts?.isBusy(OAuthTarget.Mcp(name)) == true) {
            throw IllegalArgumentException("MCP server '$name' is currently authorizing.", McpOperationRejected.oauthBusy())
        }
        mcp.logout(name)
    }
}
