package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.mcp.contract.DefaultMcpOAuthRedirectUri
import io.github.stream29.kodex.mcp.contract.McpOAuthDraft
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpStdioDraft
import io.github.stream29.kodex.mcp.contract.McpStreamableHttpDraft
import io.github.stream29.kodex.mcp.contract.toConfiguration
import io.github.stream29.kodex.mcp.contract.validatedName
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val CloudMcpOAuthCallbackPathSuffix: String = "/oauth/mcp/callback"

@Serializable
internal data class CliMcpAddOutput(
    val name: String,
    val transport: String,
    val enabled: Boolean,
    @SerialName("env_name")
    val envName: String? = null,
    @SerialName("oauth_enabled")
    val oauthEnabled: Boolean? = null,
)

@Serializable
internal data class CliMcpRemoveOutput(
    val name: String,
    val removed: Boolean,
)

@Serializable
internal data class CliMcpLoginOutput(
    val name: String,
    val status: String,
)

@Serializable
internal data class CliMcpLogoutOutput(
    val name: String,
    @SerialName("logged_out")
    val loggedOut: Boolean,
)

internal suspend fun executeMcpAdd(
    command: McpAddCommand,
    rpc: GlobalBusiness,
    backendUrl: String?,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val hasUrl = command.url != null
    val hasStdio = command.envName != null || command.command != null
    val oauthRequested = command.oauth ||
        command.clientId != null ||
        command.clientSecret != null ||
        command.redirectUri != null ||
        command.authorizationEndpoint != null ||
        command.tokenEndpoint != null ||
        command.resource != null ||
        command.scopes.isNotEmpty()
    val hasHttpOnlyFlags = command.headers.isNotEmpty() || oauthRequested

    if (hasUrl && hasStdio) {
        writeStderr("Specify either --url (Streamable HTTP) or --env and --command (Stdio), not both.")
        return 1
    }
    if (!hasUrl && !hasStdio) {
        writeStderr("Specify --url for a Streamable HTTP server or --env and --command for a Stdio server.")
        return 1
    }

    var resolvedEnvName: String? = null
    val draft: McpServerDraft = try {
        if (hasUrl) {
            val headers = parseCliMcpHeaders(command.headers)
            val scopes = command.scopes
                .flatMap { it.split(',') }
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
            val oauthDraft = if (oauthRequested) {
                val redirect = command.redirectUri?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaultCliMcpRedirectUri(backendUrl)
                McpOAuthDraft(
                    clientId = command.clientId?.trim()?.ifEmpty { null },
                    clientSecret = command.clientSecret?.let { secret ->
                        require(secret.isNotBlank()) { "An MCP OAuth client secret must not be blank." }
                        McpSecretDraft.Replace(secret)
                    },
                    redirectUri = redirect,
                    authorizationEndpoint = command.authorizationEndpoint?.trim()?.ifEmpty { null },
                    tokenEndpoint = command.tokenEndpoint?.trim()?.ifEmpty { null },
                    resource = command.resource?.trim()?.ifEmpty { null },
                    scopes = scopes,
                )
            } else {
                null
            }
            McpServerDraft.StreamableHttp(
                serverName = command.serverName,
                enabled = !command.disabled,
                description = command.description,
                configuration = McpStreamableHttpDraft(
                    url = command.url.orEmpty(),
                    headers = headers,
                    oauth = oauthDraft,
                ),
            )
        } else {
            if (hasHttpOnlyFlags) {
                writeStderr(
                    "HTTP/OAuth options (--header, --oauth, --client-*, --redirect-uri, --authorization-endpoint, " +
                        "--token-endpoint, --resource, --scope) cannot be used with a Stdio MCP server.",
                )
                return 1
            }
            val envName = command.envName?.trim().orEmpty()
            val shellCommand = command.command.orEmpty()
            if (envName.isEmpty() || shellCommand.isBlank()) {
                writeStderr("Stdio MCP servers require both --env and --command.")
                return 1
            }
            val targetEnv = try {
                resolveMutableEnvironmentByName(rpc.getEnvironments(), envName)
            } catch (rejected: OperationRejected) {
                writeStderr(rejected.diagnostic)
                return 1
            }
            resolvedEnvName = targetEnv.displayName
            McpServerDraft.Stdio(
                serverName = command.serverName,
                enabled = !command.disabled,
                description = command.description,
                configuration = McpStdioDraft(
                    command = shellCommand,
                    environmentId = targetEnv.environmentId.value,
                ),
            )
        }
    } catch (failure: IllegalArgumentException) {
        writeStderr(failure.message ?: "Invalid MCP server configuration.")
        return 1
    }

    val (name, configuration) = try {
        draft.validatedName() to draft.toConfiguration(existing = null, preserveOAuth = false)
    } catch (failure: IllegalArgumentException) {
        writeStderr(failure.message ?: "Invalid MCP server configuration.")
        return 1
    }

    val current = readSettings(rpc, writeStderr) ?: return 1
    if (name in current.mcpServers) {
        writeStderr("An MCP server named '$name' already exists. Remove it first with 'kodex mcp remove $name'.")
        return 1
    }
    val updated = current.copy(mcpServers = current.mcpServers + (name to configuration))
    if (!commitBackendSettingsUpdate(rpc, current, updated, "Retry 'kodex mcp add'.", writeStderr)) return 1

    writeStdout(
        CliToolJson.encodeToString(
            CliMcpAddOutput.serializer(),
            CliMcpAddOutput(
                name = name,
                transport = when (configuration) {
                    is McpServerConfiguration.StreamableHttp -> "streamable_http"
                    is McpServerConfiguration.Stdio -> "stdio"
                },
                enabled = configuration.enabled,
                envName = resolvedEnvName,
                oauthEnabled = if (configuration is McpServerConfiguration.StreamableHttp) {
                    configuration.oauth != null
                } else {
                    null
                },
            ),
        ),
    )
    return 0
}

internal suspend fun executeMcpRemove(
    command: McpRemoveCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val name = command.serverName.trim()
    if (name.isEmpty()) {
        writeStderr("An MCP server name must not be blank.")
        return 1
    }
    val current = readSettings(rpc, writeStderr) ?: return 1
    if (name !in current.mcpServers) {
        writeStderr("MCP server '$name' is not configured.")
        return 1
    }
    val updated = current.copy(mcpServers = current.mcpServers - name)
    if (!commitBackendSettingsUpdate(rpc, current, updated, "Retry 'kodex mcp remove'.", writeStderr)) return 1

    writeStdout(
        CliToolJson.encodeToString(
            CliMcpRemoveOutput.serializer(),
            CliMcpRemoveOutput(name = name, removed = true),
        ),
    )
    return 0
}

internal suspend fun executeMcpLogin(
    command: McpLoginCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val name = command.serverName.trim()
    if (name.isEmpty()) {
        writeStderr("An MCP server name must not be blank.")
        return 1
    }
    return try {
        awaitOAuthAttempt(
            rpc = rpc,
            target = OAuthTarget.Mcp(name),
            subjectLabel = "MCP OAuth login for '$name'",
            unconfirmedHint = "check 'kodex mcp status $name'",
            writeStderr = writeStderr,
        ) {
            writeStdout(
                CliToolJson.encodeToString(
                    CliMcpLoginOutput.serializer(),
                    CliMcpLoginOutput(name = name, status = "committed"),
                ),
            )
            0
        }
    } catch (failure: Throwable) {
        if (failure is CancellationException || failure is Error) throw failure
        currentCoroutineContext().ensureActive()
        val diagnostic = mcpOAuthFailureMessage(failure, name, isLogout = false) ?: throw failure
        writeStderr(diagnostic)
        1
    }
}

internal suspend fun executeMcpLogout(
    command: McpLogoutCommand,
    rpc: GlobalBusiness,
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit,
): Int {
    val name = command.serverName.trim()
    if (name.isEmpty()) {
        writeStderr("An MCP server name must not be blank.")
        return 1
    }
    try {
        rpc.logoutMcpServer(name)
    } catch (failure: Throwable) {
        if (failure is CancellationException || failure is Error) throw failure
        currentCoroutineContext().ensureActive()
        val diagnostic = mcpOAuthFailureMessage(failure, name, isLogout = true) ?: throw failure
        writeStderr(diagnostic)
        return 1
    }
    writeStdout(
        CliToolJson.encodeToString(
            CliMcpLogoutOutput.serializer(),
            CliMcpLogoutOutput(name = name, loggedOut = true),
        ),
    )
    return 0
}

private fun parseCliMcpHeaders(entries: List<String>): Map<String, McpSecretDraft> = buildMap {
    for (entry in entries) {
        val eq = entry.indexOf('=')
        require(eq > 0) { "Invalid --header format: expected NAME=VALUE with a non-blank header name." }
        val name = entry.substring(0, eq).trim()
        require(name.isNotEmpty()) { "Invalid --header format: header name must not be blank." }
        require(name !in this) { "Duplicate HTTP header name '$name'." }
        put(name, McpSecretDraft.Replace(entry.substring(eq + 1)))
    }
}

private fun defaultCliMcpRedirectUri(backendUrl: String?): String =
    backendUrl?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        ?.let { "$it$CloudMcpOAuthCallbackPathSuffix" }
        ?: DefaultMcpOAuthRedirectUri

private fun mcpOAuthFailureMessage(failure: Throwable, serverName: String, isLogout: Boolean): String? =
    when (val reported = ((failure as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error) {
        null -> (failure as? IllegalArgumentException)?.message
        else -> when (reported.code) {
            BusinessErrorCode.MCP_SERVER_NOT_FOUND -> "MCP server '$serverName' is not configured."
            BusinessErrorCode.OAUTH_BUSY -> "An OAuth authorization attempt is already active for MCP server '$serverName'."
            BusinessErrorCode.INVALID_OAUTH_TARGET ->
                "MCP server '$serverName' does not support OAuth login (ensure it is a Streamable HTTP server configured with --oauth)."
            BusinessErrorCode.FORBIDDEN ->
                if (isLogout) "Operator access is required for 'kodex mcp logout'."
                else "Operator access is required for 'kodex mcp login'."
            else -> "MCP ${if (isLogout) "logout" else "login"} rejected (${reported.code})."
        }
    }
