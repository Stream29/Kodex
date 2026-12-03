package io.github.stream29.kodex.app.mcpsettings

import io.github.stream29.kodex.mcp.contract.DefaultMcpOAuthRedirectUri
import io.github.stream29.kodex.mcp.contract.McpOAuthDraft
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpStdioDraft
import io.github.stream29.kodex.mcp.contract.McpStreamableHttpDraft
import io.github.stream29.kodex.mcp.contract.McpTransportKind

/** Baseline renderer parsers moved intact to the business owner; no secret resolution occurs here. */
internal fun McpEditorDraft.validatedDraft(): McpServerDraft {
    val serverName = name.trim()
    require(serverName.isNotEmpty()) { "Server name is required." }
    val endpointValue = when (transport) {
        McpTransportKind.StreamableHttp -> httpUrl.trim()
        McpTransportKind.Stdio -> command
    }
    require(endpointValue.isNotBlank()) { "A URL or command is required." }
    return when (transport) {
        McpTransportKind.StreamableHttp -> McpServerDraft.StreamableHttp(
            serverName = serverName,
            enabled = enabled,
            description = description,
            configuration = McpStreamableHttpDraft(
                url = endpointValue,
                headers = parseSecretEntries(headers),
                oauth = if (oauthEnabled) {
                    val redirectUri = oauthRedirect.trim()
                    require(redirectUri.isNotEmpty()) { "OAuth redirect URI is required." }
                    McpOAuthDraft(
                        clientId = oauthClientId.trim().ifEmpty { null },
                        clientSecret = oauthClientSecret.toOptionalSecretDraft(),
                        redirectUri = redirectUri,
                        authorizationEndpoint = oauthAuthorizationEndpoint.trim().ifEmpty { null },
                        tokenEndpoint = oauthTokenEndpoint.trim().ifEmpty { null },
                        resource = oauthResource.trim().ifEmpty { null },
                        scopes = oauthScopes.split(',').map(String::trim).filter(String::isNotEmpty),
                    )
                } else null,
            ),
        )
        McpTransportKind.Stdio -> McpServerDraft.Stdio(
            serverName = serverName,
            enabled = enabled,
            description = description,
            configuration = McpStdioDraft(
                command = endpointValue,
                environmentId = requireNotNull(stdioEnvironmentId?.takeUnless { it.isBlank() }) {
                    "A stdio environment is required."
                },
            ),
        )
    }
}

internal fun McpServerDraft?.editorFields(): McpEditorDraft {
    if (this == null) return McpEditorDraft()
    val http = (this as? McpServerDraft.StreamableHttp)?.configuration
    val stdio = (this as? McpServerDraft.Stdio)?.configuration
    val oauth = http?.oauth
    return McpEditorDraft(
        name = serverName, enabled = enabled,
        transport = if (stdio != null) McpTransportKind.Stdio else McpTransportKind.StreamableHttp,
        httpUrl = http?.url.orEmpty(), command = stdio?.command.orEmpty(),
        headers = http?.headers?.formatSecrets().orEmpty(),
        stdioEnvironmentId = stdio?.environmentId,
        description = description,
        oauthEnabled = oauth != null,
        oauthClientId = oauth?.clientId.orEmpty(),
        oauthClientSecret = oauth?.clientSecret?.editorText().orEmpty(),
        oauthRedirect = oauth?.redirectUri ?: DefaultMcpOAuthRedirectUri,
        oauthAuthorizationEndpoint = oauth?.authorizationEndpoint.orEmpty(),
        oauthTokenEndpoint = oauth?.tokenEndpoint.orEmpty(),
        oauthResource = oauth?.resource.orEmpty(),
        oauthScopes = oauth?.scopes?.joinToString(",").orEmpty(),
    )
}

private fun McpSecretDraft.editorText(): String = when (this) {
    McpSecretDraft.Keep -> KeepValueMarker
    is McpSecretDraft.Replace -> value
}

private fun Map<String, McpSecretDraft>.formatSecrets(): String =
    entries.joinToString(";") { (name, value) -> "$name=${value.editorText()}" }

private fun parseSecretEntries(text: String): Map<String, McpSecretDraft> =
    buildMap {
        text.split(';').map(String::trim).filter(String::isNotEmpty).forEach { entry ->
            val separator = entry.indexOf('=')
            require(separator > 0) { "Each secret entry must use KEY=value." }
            val name = entry.substring(0, separator).trim()
            val value = entry.substring(separator + 1)
            require(name.isNotEmpty()) { "A secret entry name must not be blank." }
            require(name !in this) { "Secret entry names must be unique." }
            put(name, if (value == KeepValueMarker) McpSecretDraft.Keep else McpSecretDraft.Replace(value))
        }
    }

private fun String.toOptionalSecretDraft(): McpSecretDraft? = when (this) {
    "" -> null
    KeepValueMarker -> McpSecretDraft.Keep
    else -> McpSecretDraft.Replace(this)
}

private const val KeepValueMarker: String = "<keep>"
