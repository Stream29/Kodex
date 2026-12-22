package io.github.stream29.kodex.mcp.contract

public actual fun projectMcpServers(
    configs: Map<String, McpServerConfiguration>,
    clients: Map<String, McpClient>,
    authStates: Map<String, McpAuthenticationState>,
    authorizingServers: Set<String>,
): List<McpManagedServerState> =
    configs.entries
        .sortedBy(Map.Entry<String, McpServerConfiguration>::key)
        .map { (name, configuration) ->
            val client = if (configuration.enabled) clients[name] else null
            val http = configuration as? McpServerConfiguration.StreamableHttp
            val stdio = configuration as? McpServerConfiguration.Stdio
            val baseAuthentication = authStates[name] ?: configuration.persistedAuthenticationState()
            val authentication = if (http?.oauth != null && name in authorizingServers) {
                McpAuthenticationState.Authorizing
            } else {
                baseAuthentication
            }
            McpManagedServerState(
                serverName = name,
                transport = when (configuration) {
                    is McpServerConfiguration.StreamableHttp -> McpTransportKind.StreamableHttp
                    is McpServerConfiguration.Stdio -> McpTransportKind.Stdio
                },
                enabled = configuration.enabled,
                authentication = authentication,
                connection = client?.state?.value,
                toolCount = client?.listTools()?.size ?: 0,
                headerNames = http?.headers?.keys?.sorted().orEmpty(),
                oauth = http?.oauth?.toSummary(),
                streamableHttpUrl = http?.url,
                description = configuration.description,
                stdioEnvironmentId = stdio?.environmentId,
                stdioCommand = stdio?.command,
            )
        }

internal fun McpServerConfiguration.persistedAuthenticationState(): McpAuthenticationState =
    when (this) {
        is McpServerConfiguration.Stdio -> McpAuthenticationState.NotConfigured
        is McpServerConfiguration.StreamableHttp -> when (oauth) {
            null -> McpAuthenticationState.NotConfigured
            is McpOAuthConfiguration.Uninitialized -> McpAuthenticationState.LoginRequired
            is McpOAuthConfiguration.Initialized -> McpAuthenticationState.Authorized
        }
    }

private fun McpOAuthConfiguration.toSummary(): McpOAuthSummary =
    McpOAuthSummary(
        clientId = client.clientId,
        hasClientSecret = client.clientSecret != null,
        redirectUri = client.redirectUri,
        authorizationEndpoint = client.authorizationEndpoint,
        tokenEndpoint = client.tokenEndpoint,
        resource = resource,
        scopes = scopes,
    )
