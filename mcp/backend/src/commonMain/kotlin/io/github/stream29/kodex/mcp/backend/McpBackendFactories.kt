@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.backend

import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.contract.McpOAuthPendingContext
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.contract.McpRefreshCoordinator
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.PreparedMcpOAuthLogin
import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.mcp.impl.McpAuthenticationBlockedClient
import io.github.stream29.kodex.mcp.impl.McpClientImpl
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.McpServiceImpl
import io.github.stream29.kodex.mcp.impl.sameHttpConnection
import io.github.stream29.kodex.utils.shellclient.HostShellClient
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path

public actual val McpClient.httpBinding: McpHttpBinding?
    get() = when (this) {
        is McpClientImpl -> creationBinding
        is McpAuthenticationBlockedClient -> creationBinding
        else -> null
    }

public actual val McpClient.isHttpClient: Boolean
    get() = when (this) {
        is McpClientImpl -> !isStdio
        is McpAuthenticationBlockedClient -> true
        else -> false
    }

public actual fun McpServerConfiguration.StreamableHttp.sameConnectionAs(
    other: McpServerConfiguration.StreamableHttp,
): Boolean = sameHttpConnection(this, other)

public actual fun CoroutineScope.createMcpManager(
    store: McpConfigurationStore,
    service: McpService,
    loginPreparer: McpOAuthLoginPreparer,
    authorizingServers: StateFlow<Set<String>>?,
): McpBackendManager = McpManagerImpl(store, service, loginPreparer, authorizingServers)

public actual fun CoroutineScope.createMcpOAuthClient(): McpOAuthOperations = DefaultMcpOAuthClient()

public actual suspend fun McpClient.awaitOrdinaryStdioInitialFailure(): Boolean =
    (this as? McpClientImpl)?.awaitOrdinaryInitialFailure() ?: false

public actual fun CoroutineScope.createMcpService(
    settings: StateFlow<McpSettings>,
    configurationStore: McpConfigurationStore?,
    tokenRefresher: McpOAuthTokenRefresher?,
    stdioWorkingDirectoryOverride: Path?,
    httpClientFactory: (() -> HttpClient)?,
    shellClientFactory: (() -> HostShellClient)?,
    coordinateRefresh: McpRefreshCoordinator?,
    backgroundAdmission: McpBackgroundAdmission?,
): ManagedMcpService = McpServiceImpl(
    settings = settings,
    configurationStore = configurationStore,
    tokenRefresher = tokenRefresher,
    stdioWorkingDirectoryOverride = stdioWorkingDirectoryOverride,
    httpClientFactory = httpClientFactory,
    shellClientFactory = shellClientFactory,
    coordinateRefresh = coordinateRefresh,
    backgroundAdmission = backgroundAdmission,
)

public actual class McpLogin actual constructor(
    private val mcp: McpBackendManager,
    private val client: McpOAuthOperations,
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
