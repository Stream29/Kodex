package io.github.stream29.kodex.app.mcpsettings

import io.github.stream29.kodex.mcp.contract.McpOAuthDraft
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpStdioDraft
import io.github.stream29.kodex.mcp.contract.McpStreamableHttpDraft
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.mcp.contract.resolveMcpServerName

/** Validate against the opened editor, leaving secret resolution to the server. */
internal fun McpEditorDraft.validatedDraft(originalName: String?, initialDraft: McpServerDraft?): McpServerDraft {
    val serverName = resolveMcpServerName(name, originalName)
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
                headers = headers.toHeaderMap(initialDraft),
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
        headers = http?.headers.orEmpty().keys.map { McpHeaderDraft(it, KeepValueMarker) }
            .ifEmpty { listOf(McpHeaderDraft()) },
        stdioEnvironmentId = stdio?.environmentId,
        description = description,
        oauthEnabled = oauth != null,
        oauthClientId = oauth?.clientId.orEmpty(),
        oauthClientSecret = oauth?.clientSecret?.editorText().orEmpty(),
        oauthRedirect = oauth?.redirectUri.orEmpty(),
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

private fun List<McpHeaderDraft>.toHeaderMap(initialDraft: McpServerDraft?): Map<String, McpSecretDraft> = buildMap {
    val original = (initialDraft as? McpServerDraft.StreamableHttp)?.configuration?.headers.orEmpty()
    for ((rawName, value) in this@toHeaderMap) {
        val name = rawName.trim()
        if (name.isEmpty() && value.isEmpty()) continue
        require(name.isNotEmpty()) { "Enter a name for each header value." }
        require(name in original || ('=' !in name && ';' !in name)) {
            "New header names cannot contain '=' or ';'. Enter the value in the value field."
        }
        require(name !in this) { "Header names must be unique." }
        put(name, if (value == KeepValueMarker) McpSecretDraft.Keep else McpSecretDraft.Replace(value))
    }
}

private fun String.toOptionalSecretDraft(): McpSecretDraft? = when (this) {
    "" -> null
    KeepValueMarker -> McpSecretDraft.Keep
    else -> McpSecretDraft.Replace(this)
}

private const val KeepValueMarker: String = "<keep>"
