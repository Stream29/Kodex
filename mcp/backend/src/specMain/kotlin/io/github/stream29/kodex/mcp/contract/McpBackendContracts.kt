@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.mcp.contract

import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlinx.serialization.Serializable

/** Prepares one listener-free browser OAuth login from an uninitialized server declaration. */
public fun interface McpOAuthLoginPreparer {
    /**
     * Discovers/registers OAuth metadata and prepares PKCE without opening a callback listener.
     *
     * @throws Throwable if validation, discovery, or dynamic registration fails.
     */
    public suspend fun prepare(
        configuration: McpServerConfiguration.StreamableHttp,
    ): PreparedMcpOAuthLogin
}

/** Only the owner invokes exchangeAndSave; peers return the current durable credentials. */
public fun interface McpRefreshCoordinator {
    public suspend fun coordinate(
        name: String,
        old: McpOAuthConfiguration.Initialized,
        exchangeAndSave: suspend () -> McpOAuthConfiguration.Initialized?,
    ): McpOAuthConfiguration.Initialized?
}

/** Private server-side binding. Never part of a public login challenge. */
@Serializable
public class McpOAuthPendingContext(
    public val serverUrl: String,
    public val oauth: McpOAuthConfiguration.Uninitialized,
    public val resolvedMetadata: ResolvedOAuthMetadata,
    public val verifier: String,
)

@Serializable
public data class ResolvedOAuthMetadata(
    public val authorizationEndpoint: String,
    public val tokenEndpoint: String,
    public val tokenEndpointAuthMethods: List<String>,
    public val registrationEndpoint: String?,
    public val resource: String,
    public val scopes: List<String>,
    public val tokenEndpointAuthMethod: McpOAuthTokenEndpointAuthMethod = McpOAuthTokenEndpointAuthMethod.None,
)

public class PreparedMcpOAuthLogin(
    public val context: McpOAuthPendingContext,
    public val state: String,
    public val authorizationUrl: String,
) {
    public val preparedConfiguration: McpOAuthConfiguration.Uninitialized get() = context.oauth
}

/**
 * Validates complete proposals at the persistence boundary without normalizing values or silently
 * changing the CAS update. Runtime credentials cannot move to a different server identity.
 * [validateStdioEnvironment] is called only for new stdio servers or a changed environment ID.
 *
 * @throws IllegalArgumentException if names are blank, a changed transport's required
 * configuration is blank, or initialized credentials are moved to a different server identity.
 */
public expect fun validateMcpConfigurationUpdate(
    current: Map<String, McpServerConfiguration>,
    update: Map<String, McpServerConfiguration>,
    validateStdioEnvironment: (String) -> Unit = {},
)

/** Creates an independently cancellable MCP service under this scope via contract boundary. */
public expect fun CoroutineScope.createMcpService(
    settings: StateFlow<McpSettings>,
    configurationStore: McpConfigurationStore? = null,
    tokenRefresher: McpOAuthTokenRefresher? = null,
    stdioWorkingDirectoryOverride: Path? = null,
    httpClientFactory: (() -> HttpClient)? = null,
    processClientFactory: (() -> ProcessClient)? = null,
    coordinateRefresh: McpRefreshCoordinator? = null,
): McpService

/** Coordinates MCP OAuth browser login and logout operations against a manager and OAuth client. */
public expect class McpLogin(
    mcp: McpManagerImpl,
    client: DefaultMcpOAuthClient,
) {
    public suspend fun prepareMcp(serverName: String, redirectUri: String): PreparedMcpOAuthLogin

    public suspend fun completeMcp(
        serverName: String,
        context: McpOAuthPendingContext,
        code: String,
    ): McpOAuthConfiguration.Initialized

    public suspend fun logoutMcpServer(name: String, busy: Boolean)
}
