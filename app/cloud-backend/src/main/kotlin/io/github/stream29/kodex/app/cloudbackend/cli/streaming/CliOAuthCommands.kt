@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliMcpAddOutput
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliOAuthResumeTarget
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.mcp.contract.DefaultMcpOAuthRedirectUri
import io.github.stream29.kodex.mcp.contract.McpOAuthDraft
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpStreamableHttpDraft
import io.github.stream29.kodex.mcp.contract.toConfiguration
import io.github.stream29.kodex.mcp.contract.validatedName
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val McpOAuthCallbackSuffix: String = "/oauth/mcp/callback"

/**
 * Decoupled server-side port backing streaming OAuth CLI commands (`provider login`,
 * `mcp add --oauth`, and `mcp login`).
 */
internal interface CliOAuthBackend {
    val publicBackendUrl: String? get() = null

    suspend fun getSettings(): BackendSettings
    suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean

    suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted
    suspend fun validateOAuthResume(ref: AttemptRef, target: CliOAuthResumeTarget)
    suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState
    fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState>
    suspend fun releasePendingOAuthAttempt(ref: AttemptRef)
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
internal fun CliHandlers.registerCliOAuthCommands(backend: CliOAuthBackend) {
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
        val redirectUri = args.option("--redirect-uri")?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultMcpOAuthRedirectUri(backend.publicBackendUrl)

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

        val started = if (existingRef != null) null else try {
            backend.startOAuthAttempt(target)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            emit(failure(formatOAuthStartRejection(rejected.code, target)))
            return@flow
        } catch (_: Exception) {
            emit(failure("Unable to prepare $subjectLabel."))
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

private fun formatOAuthStartRejection(code: BusinessErrorCode, target: OAuthTarget): String = when (code) {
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
    BusinessErrorCode.INVALID_OAUTH_TARGET -> when (target) {
        is OAuthTarget.Mcp ->
            "MCP server '${target.serverName}' does not support OAuth login (ensure it is a Streamable HTTP server configured with --oauth)."
        is OAuthTarget.OpenAi ->
            "OAuth is not configured for this provider target."
    }
    else -> "Unable to start OAuth sign-in (${code.name})."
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

private fun defaultMcpOAuthRedirectUri(publicBackendUrl: String?): String =
    publicBackendUrl?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        ?.let { "$it$McpOAuthCallbackSuffix" }
        ?: DefaultMcpOAuthRedirectUri
