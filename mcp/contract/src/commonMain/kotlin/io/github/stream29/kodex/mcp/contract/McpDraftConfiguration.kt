@file:kotlin.jvm.JvmName("McpDraftConfigurationImplKt")

package io.github.stream29.kodex.mcp.contract

public actual fun isMountableMcpServerName(name: String): Boolean =
    name.isNotBlank() &&
        !name.startsWith('-') &&
        '\u0000' !in name &&
        name !in ReservedMcpServerNames

public actual fun resolveMcpServerName(serverName: String, originalName: String?): String {
    if (originalName != null && serverName == originalName) return originalName
    val trimmed = serverName.trim()
    require(isMountableMcpServerName(trimmed)) {
        when {
            trimmed.isBlank() -> "An MCP server name must not be blank."
            trimmed.startsWith('-') -> "An MCP server name must not start with a dash."
            '\u0000' in trimmed -> "An MCP server name must not contain NUL characters."
            trimmed in ReservedMcpServerNames ->
                "MCP server name '$trimmed' is reserved by a built-in or retired kodex CLI command."
            else -> "Invalid MCP server name."
        }
    }
    return trimmed
}

public actual fun McpServerDraft.validatedName(): String = resolveMcpServerName(serverName)

public actual fun McpServerDraft.toConfiguration(
    existing: McpServerConfiguration?,
    preserveOAuth: Boolean,
): McpServerConfiguration = when (this) {
    is McpServerDraft.StreamableHttp -> {
        val previous = existing as? McpServerConfiguration.StreamableHttp
        val url = configuration.url.trim()
        require(url.isNotEmpty()) { "An MCP Streamable HTTP URL must not be blank." }
        McpServerConfiguration.StreamableHttp(
            url = url,
            headers = configuration.headers.resolveSecrets(previous?.headers.orEmpty(), "header"),
            oauth = configuration.oauth?.toConfiguration(previous?.oauth, preserveOAuth && previous?.url == url),
            enabled = enabled,
            description = description,
        )
    }
    is McpServerDraft.Stdio -> {
        McpServerConfiguration.Stdio(
            command = configuration.command,
            environmentId = configuration.environmentId,
            enabled = enabled,
            description = description,
        )
    }
}

private fun McpOAuthDraft.toConfiguration(
    existing: McpOAuthConfiguration?,
    preserveOAuth: Boolean,
): McpOAuthConfiguration {
    val client = McpOAuthClient(
        clientId = clientId.normalizedOptional(),
        clientSecret = clientSecret.resolveOptionalSecret(existing?.client?.clientSecret, "client secret"),
        redirectUri = redirectUri.trim(),
        authorizationEndpoint = authorizationEndpoint.normalizedOptional(),
        tokenEndpoint = tokenEndpoint.normalizedOptional(),
    )
    val value = McpOAuthConfiguration.Uninitialized(
        client = client, resource = resource.normalizedOptional(),
        scopes = scopes.map(String::trim).filter(String::isNotEmpty).distinct(),
    )
    return if (preserveOAuth && existing is McpOAuthConfiguration.Initialized &&
        existing.client == client && existing.resource == value.resource && existing.scopes == value.scopes
    ) existing.copy(client = client, resource = value.resource, scopes = value.scopes) else value
}

private fun Map<String, McpSecretDraft>.resolveSecrets(
    existing: Map<String, McpSecret>,
    kind: String,
): Map<String, McpSecret> {
    val drafts = this
    return buildMap {
        drafts.forEach { (rawName, draft) ->
            val name = rawName.trim()
            require(name.isNotEmpty()) { "An MCP $kind name must not be blank." }
            require(name !in this) { "MCP $kind names must be unique." }
            val secret = when (draft) {
                McpSecretDraft.Keep -> existing[name]
                    ?: throw IllegalArgumentException("MCP $kind '$name' has no existing value to retain.")
                is McpSecretDraft.Replace -> McpSecret(draft.value)
            }
            put(name, secret)
        }
    }
}

private fun McpSecretDraft?.resolveOptionalSecret(existing: McpSecret?, kind: String): McpSecret? = when (this) {
    null -> null
    McpSecretDraft.Keep -> existing
        ?: throw IllegalArgumentException("The MCP $kind has no existing value to retain.")
    is McpSecretDraft.Replace -> McpSecret(value)
}

private fun String?.normalizedOptional(): String? = this?.trim()?.takeIf(String::isNotEmpty)
