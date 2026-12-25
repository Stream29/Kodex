package io.github.stream29.kodex.mcp.contract

/**
 * Validates complete proposals at the persistence boundary. Unlike draft
 * editing this does not normalize values or silently change the CAS update.
 * Runtime credentials cannot be transplanted to a new server identity.
 */
public actual fun validateMcpConfigurationUpdate(
    current: Map<String, McpServerConfiguration>,
    update: Map<String, McpServerConfiguration>,
    validateStdioEnvironment: (String) -> Unit,
) {
    validateNames(update.keys, "server")
    val addedNames = update.keys - current.keys
    addedNames.forEach { name ->
        require(name.isNotBlank()) { "An MCP server name must not be blank." }
        require(name == name.trim()) { "An MCP server name must not have leading or trailing whitespace." }
        require(resolveMcpServerName(name) == name) { "Invalid MCP server name." }
    }
    update.forEach { (name, configuration) ->
        if (configuration == current[name]) return@forEach
        when (configuration) {
            is McpServerConfiguration.Stdio -> {
                val previous = current[name] as? McpServerConfiguration.Stdio
                if (previous?.environmentId != configuration.environmentId) {
                    validateStdioEnvironment(configuration.environmentId)
                }
            }
            is McpServerConfiguration.StreamableHttp -> {
                require(configuration.url.isNotBlank()) { "An MCP Streamable HTTP URL must not be blank." }
                validateNames(configuration.headers.keys, "header")
                val oauth = configuration.oauth
                if (oauth is McpOAuthConfiguration.Initialized) {
                    val previous = current[name] as? McpServerConfiguration.StreamableHttp
                    val previousOAuth = previous?.oauth as? McpOAuthConfiguration.Initialized
                    require(
                        previous?.url == configuration.url &&
                            previousOAuth != null &&
                            previousOAuth.loginIdentity() == oauth.loginIdentity()
                    ) { "MCP credentials must be reauthorized after a server identity change." }
                }
            }
        }
    }
}

private fun validateNames(names: Set<String>, kind: String) {
    val normalized = names.map(String::trim)
    require(normalized.none(String::isEmpty)) { "An MCP $kind name must not be blank." }
    require(normalized.distinct().size == normalized.size) { "MCP $kind names must be unique." }
}
