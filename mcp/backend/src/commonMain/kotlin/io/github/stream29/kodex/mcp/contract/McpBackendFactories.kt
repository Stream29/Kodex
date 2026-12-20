@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.contract

import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.McpServiceImpl
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

public actual fun CoroutineScope.createMcpService(
    settings: StateFlow<McpSettings>,
    configurationStore: McpConfigurationStore?,
    tokenRefresher: McpOAuthTokenRefresher?,
    stdioWorkingDirectoryOverride: Path?,
    httpClientFactory: (() -> HttpClient)?,
    processClientFactory: (() -> ProcessClient)?,
    coordinateRefresh: McpRefreshCoordinator?,
): McpService = McpServiceImpl(
    settings = settings,
    configurationStore = configurationStore,
    tokenRefresher = tokenRefresher,
    stdioWorkingDirectoryOverride = stdioWorkingDirectoryOverride,
    httpClientFactory = httpClientFactory,
    processClientFactory = processClientFactory,
    coordinateRefresh = coordinateRefresh,
)

public actual class McpLogin actual constructor(
    private val mcp: McpManagerImpl,
    private val client: DefaultMcpOAuthClient,
) {
    public actual suspend fun prepareMcp(serverName: String, redirectUri: String): PreparedMcpOAuthLogin =
        mcp.prepareLogin(serverName, redirectUri)

    public actual suspend fun completeMcp(
        serverName: String,
        context: McpOAuthPendingContext,
        code: String,
    ): McpOAuthConfiguration.Initialized {
        val initialized = client.exchangeAuthorizationCode(context, code)
        mcp.commitLogin(serverName, context, initialized)
        return initialized
    }

    public actual suspend fun logoutMcpServer(name: String, busy: Boolean) {
        if (busy) {
            throw IllegalArgumentException("MCP server '$name' is currently authorizing.", McpOperationRejected.oauthBusy())
        }
        mcp.logout(name)
    }
}
