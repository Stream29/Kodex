@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Authoritative backend MCP OAuth callback URI resolution for CLI OAuth commands. */
public sealed interface CliMcpOAuthRedirectUri {
    public data class Ready(public val uri: String) : CliMcpOAuthRedirectUri
    public data object NotReady : CliMcpOAuthRedirectUri
    public data class Invalid(public val reason: String) : CliMcpOAuthRedirectUri
}

/**
 * Decoupled server-side port backing streaming OAuth CLI commands (`provider login`,
 * `mcp add --oauth`, and `mcp login`).
 */
public interface CliOAuthBackend {
    public fun resolveMcpOAuthRedirectUri(): CliMcpOAuthRedirectUri = CliMcpOAuthRedirectUri.NotReady

    public suspend fun getSettings(): BackendSettings
    public suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean

    public suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted
    public suspend fun validateOAuthResume(ref: AttemptRef, target: CliOAuthResumeTarget): Unit
    public suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState
    public fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState>
    public suspend fun releasePendingOAuthAttempt(ref: AttemptRef): Unit
}

@Serializable
internal data class CliProviderLoginOutput(
    val status: String,
    @SerialName("relogin_provider_id") val reloginProviderId: String? = null,
)

@Serializable
internal data class CliMcpLoginOutput(
    val name: String,
    val status: String,
)

/**
 * Registers streaming OAuth CLI handlers (`provider login`, `mcp add --oauth`, and `mcp login`)
 * onto [CliHandlers].
 */
public fun CliHandlers.registerCliOAuthCommands(backend: CliOAuthBackend): Unit {
    fun stream(target: CliOAuthResumeTarget, label: String? = null, existingRef: AttemptRef? = null): CliResult.Stream {
        val oauthTarget = when (target) {
            is CliOAuthResumeTarget.ProviderLogin -> OAuthTarget.OpenAi(
                target.reloginProviderId?.let { OpenAiOAuthTarget.Relogin(it) } ?: OpenAiOAuthTarget.CreateNew(label),
            )
            is CliOAuthResumeTarget.McpLogin -> OAuthTarget.Mcp(target.serverName)
            is CliOAuthResumeTarget.McpAdd -> OAuthTarget.Mcp(target.serverName)
        }
        val mcpName = (oauthTarget as? OAuthTarget.Mcp)?.serverName
        return streamOAuthAttempt(
            backend = backend,
            target = oauthTarget,
            existingRef = existingRef,
            subjectLabel = if (mcpName == null) "ChatGPT OAuth sign-in" else "MCP OAuth login for '$mcpName'",
            unconfirmedHint = if (mcpName == null) "check 'kodex provider list'" else "check 'kodex mcp status $mcpName'",
            resumeTarget = target,
            committedStdout = {
                when (target) {
                    is CliOAuthResumeTarget.ProviderLogin -> cliJson(
                        CliProviderLoginOutput.serializer(), CliProviderLoginOutput("committed", target.reloginProviderId),
                    )
                    is CliOAuthResumeTarget.McpLogin -> cliJson(
                        CliMcpLoginOutput.serializer(), CliMcpLoginOutput(target.serverName, "committed"),
                    )
                    is CliOAuthResumeTarget.McpAdd -> cliJson(
                        CliMcpAddOutput.serializer(),
                        CliMcpAddOutput(target.serverName, "streamable_http", enabled = true, oauthEnabled = true),
                    )
                }.body
            },
        )
    }

    resumeOAuth = { cursor ->
        val ref = try {
            AttemptRef(cursor.attemptRef)
        } catch (_: IllegalArgumentException) {
            cliUsage("Invalid OAuth attempt reference.")
        }
        backend.validateOAuthResume(ref, cursor.target)
        stream(cursor.target, existingRef = ref)
    }
    command(CliCommandId.ProviderLogin) { args ->
        val label = args.option("--label")?.trim()?.also {
            if (it.isEmpty()) cliUsage("Provider label must not be blank.")
        }
        val reloginId = args.option("--relogin")?.trim()?.also {
            if (it.isEmpty()) cliUsage("Provider ID must not be blank.")
        }
        stream(CliOAuthResumeTarget.ProviderLogin(reloginId), label)
    }
    command(CliCommandId.McpLogin) { args ->
        val name = args.operand(0, "server").trim()
        if (name.isEmpty()) cliUsage("An MCP server name must not be blank.")
        stream(CliOAuthResumeTarget.McpLogin(name))
    }
    addMcpWithOAuth = add@ { args ->
        val rawName = args.operand(0, "server")
        val url = args.option("--url")
        val hasStdio = args.option("--env") != null || args.option("--command") != null
        if (hasStdio) {
            cliUsage("OAuth options cannot be used with a Stdio MCP server.")
        }
        if (url == null) {
            cliUsage("Specify --url for an OAuth Streamable HTTP MCP server.")
        }

        val description = args.option("--description") ?: ""
        val disabled = args.flag("--disabled")
        val headers = parseOAuthMcpHeaders(args.values("--header"))
        val scopes = args.values("--scope")
            .flatMap { it.split(',') }
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
        val clientSecret = args.option("--client-secret")?.let { secret ->
            if (secret.isBlank()) cliUsage("An MCP OAuth client secret must not be blank.")
            McpSecretDraft.Replace(secret)
        }
        val explicitRedirectUri = args.option("--redirect-uri")?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) cliUsage("An MCP OAuth redirect URI must not be blank.")
            trimmed
        }
        val redirectUri = if (explicitRedirectUri != null) {
            if (!disabled) {
                when (val resolved = backend.resolveMcpOAuthRedirectUri()) {
                    CliMcpOAuthRedirectUri.NotReady ->
                        return@add CliResult.Text(
                            "MCP OAuth callback URL is not ready yet; wait for the backend to finish starting or pass --disabled to save without signing in.\n",
                            exitCode = 1,
                        )
                    is CliMcpOAuthRedirectUri.Invalid ->
                        return@add CliResult.Text(
                            "${resolved.reason} Pass --disabled to save without signing in.\n",
                            exitCode = 1,
                        )
                    is CliMcpOAuthRedirectUri.Ready -> if (explicitRedirectUri != resolved.uri) {
                        return@add CliResult.Text(
                            "Explicit --redirect-uri '$explicitRedirectUri' does not match the backend MCP OAuth callback URL '${resolved.uri}'. " +
                                "Omit --redirect-uri, pass '${resolved.uri}', or pass --disabled to save without signing in.\n",
                            exitCode = 1,
                        )
                    }
                }
            }
            explicitRedirectUri
        } else {
            when (val resolved = backend.resolveMcpOAuthRedirectUri()) {
                is CliMcpOAuthRedirectUri.Ready -> resolved.uri
                CliMcpOAuthRedirectUri.NotReady ->
                    return@add CliResult.Text("MCP OAuth callback URL is not ready yet.\n", exitCode = 1)
                is CliMcpOAuthRedirectUri.Invalid ->
                    return@add CliResult.Text("${resolved.reason}\n", exitCode = 1)
            }
        }

        val draft = McpServerDraft.StreamableHttp(
            serverName = rawName,
            enabled = !disabled,
            description = description,
            configuration = McpStreamableHttpDraft(
                url = url,
                headers = headers,
                oauth = McpOAuthDraft(
                    clientId = args.option("--client-id")?.trim()?.ifEmpty { null },
                    clientSecret = clientSecret,
                    redirectUri = redirectUri,
                    authorizationEndpoint = args.option("--authorization-endpoint")?.trim()?.ifEmpty { null },
                    tokenEndpoint = args.option("--token-endpoint")?.trim()?.ifEmpty { null },
                    resource = args.option("--resource")?.trim()?.ifEmpty { null },
                    scopes = scopes,
                ),
            ),
        )

        val name = try {
            draft.validatedName()
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid MCP server name.")
        }
        val configuration = try {
            draft.toConfiguration(existing = null, preserveOAuth = false)
        } catch (invalid: IllegalArgumentException) {
            cliUsage(invalid.message ?: "Invalid MCP server configuration.")
        }

        val current = backend.getSettings()
        if (name in current.mcpServers) {
            return@add CliResult.Text("MCP server '$name' already exists.\n", exitCode = 1)
        }
        val updated = current.copy(mcpServers = current.mcpServers + (name to configuration))
        if (!backend.compareAndSetSettings(current, updated)) {
            return@add CliResult.Text(
                "Settings conflict: settings changed concurrently; retry 'kodex mcp add'.\n",
                exitCode = 1,
            )
        }

        if (disabled) {
            return@add cliJson(
                CliMcpAddOutput.serializer(),
                CliMcpAddOutput(
                    name = name,
                    transport = "streamable_http",
                    enabled = false,
                    envName = null,
                    oauthEnabled = true,
                ),
            )
        }

        stream(CliOAuthResumeTarget.McpAdd(name))
    }
}

private fun streamOAuthAttempt(
    backend: CliOAuthBackend,
    target: OAuthTarget,
    existingRef: AttemptRef?,
    subjectLabel: String,
    unconfirmedHint: String,
    resumeTarget: CliOAuthResumeTarget,
    committedStdout: () -> String,
): CliResult.Stream = CliResult.Stream(
    flow {
        fun failure(message: String) = CliStreamFrame.TerminalResult("", "$message\n", 1)

        val savedMcpAddHint = if (existingRef == null && resumeTarget is CliOAuthResumeTarget.McpAdd) {
            " MCP server '${resumeTarget.serverName}' has already been saved; check 'kodex mcp status ${resumeTarget.serverName}' " +
                "and run 'kodex mcp login ${resumeTarget.serverName}' instead of repeating 'kodex mcp add'."
        } else {
            ""
        }

        val started = if (existingRef != null) null else try {
            backend.startOAuthAttempt(target)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            emit(failure(formatOAuthStartRejection(rejected.code, target, rejected.message) + savedMcpAddHint))
            return@flow
        } catch (_: Exception) {
            emit(failure("Unable to prepare $subjectLabel.$savedMcpAddHint"))
            return@flow
        }
        val ref = existingRef ?: checkNotNull(started).ref
        emit(
            CliStreamFrame.Cursor(
                CliResumeCursor.OAuthAttempt(ref.value, resumeTarget),
                stderr = started?.let { formatOAuthChallenge(it.challenge) + "\n" }.orEmpty(),
            ),
        )

        // Only an observer failure can release a pending attempt, never a disconnected writer.
        val terminal = try {
            backend.observeOAuthAttempt(ref).filterIsInstance<OAuthAttemptState.Terminal>().firstOrNull()
                ?: backend.getOAuthAttempt(ref) as? OAuthAttemptState.Terminal
                ?: return@flow // The observer stopped, but the attempt is still resumable.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            if (shouldReleaseOnFailure(rejected.code)) releasePendingSafely(backend, ref)
            emit(failure("$subjectLabel outcome could not be confirmed (${rejected.code.name}); $unconfirmedHint."))
            return@flow
        } catch (_: Exception) {
            releasePendingSafely(backend, ref)
            emit(failure("$subjectLabel failed; $unconfirmedHint."))
            return@flow
        }
        emit(
            when (terminal) {
                OAuthAttemptState.Committed -> CliStreamFrame.TerminalResult(committedStdout(), "", 0)
                OAuthAttemptState.Cancelled -> failure("$subjectLabel was cancelled.")
                OAuthAttemptState.Expired -> failure("$subjectLabel expired before completion.")
                is OAuthAttemptState.Failed -> failure("$subjectLabel failed (${terminal.reason}).")
                OAuthAttemptState.OutcomeUnknown ->
                    failure("$subjectLabel outcome could not be confirmed; $unconfirmedHint.")
            },
        )
    },
)

private suspend fun releasePendingSafely(backend: CliOAuthBackend, ref: AttemptRef) {
    currentCoroutineContext().ensureActive()
    withContext(NonCancellable) {
        runCatching { backend.releasePendingOAuthAttempt(ref) }
    }
}

private fun shouldReleaseOnFailure(code: BusinessErrorCode): Boolean =
    code != BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE &&
        code != BusinessErrorCode.UNAUTHENTICATED &&
        code != BusinessErrorCode.FORBIDDEN

private fun formatOAuthChallenge(challenge: OAuthChallenge): String = when (challenge) {
    is OAuthChallenge.DeviceCode ->
        "Open ${challenge.verificationUrl} in your browser and enter code: ${challenge.userCode}"
    is OAuthChallenge.BrowserRedirect ->
        "Open ${challenge.url} in your browser to complete sign-in."
}

private fun formatOAuthStartRejection(
    code: BusinessErrorCode,
    target: OAuthTarget,
    detail: String? = null,
): String {
    val cleanDetail = detail?.trim()?.takeIf(String::isNotEmpty)
    return when (code) {
        BusinessErrorCode.OAUTH_BUSY -> when (target) {
            is OAuthTarget.Mcp ->
                "An OAuth authorization attempt is already active for MCP server '${target.serverName}'."
            is OAuthTarget.OpenAi ->
                "Another sign-in for this target is already in progress."
        }
        BusinessErrorCode.MCP_SERVER_NOT_FOUND -> when (target) {
            is OAuthTarget.Mcp -> "MCP server '${target.serverName}' is not configured."
            is OAuthTarget.OpenAi -> "OAuth target was not found."
        }
        BusinessErrorCode.INVALID_OAUTH_TARGET -> cleanDetail ?: when (target) {
            is OAuthTarget.Mcp ->
                "MCP server '${target.serverName}' cannot start OAuth login (ensure it is a Streamable HTTP server configured with --oauth and a matching callback URI)."
            is OAuthTarget.OpenAi ->
                "OAuth is not configured for this provider target."
        }
        BusinessErrorCode.UNAVAILABLE -> cleanDetail ?: "OAuth sign-in is temporarily unavailable."
        else -> cleanDetail ?: "Unable to start OAuth sign-in (${code.name})."
    }
}

private fun parseOAuthMcpHeaders(entries: List<String>): Map<String, McpSecretDraft> = buildMap {
    for (entry in entries) {
        val eq = entry.indexOf('=')
        if (eq <= 0) cliUsage("Invalid --header format: expected NAME=VALUE with a non-blank header name.")
        val name = entry.substring(0, eq).trim()
        if (name.isEmpty()) cliUsage("Invalid --header format: header name must not be blank.")
        if (name in this) cliUsage("Duplicate HTTP header name '$name'.")
        put(name, McpSecretDraft.Replace(entry.substring(eq + 1)))
    }
}
