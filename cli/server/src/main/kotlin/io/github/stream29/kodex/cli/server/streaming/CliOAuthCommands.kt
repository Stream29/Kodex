@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.server.contract.formatCliArg
import io.github.stream29.kodex.cli.server.contract.formatMcpManagementCommand
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.identity.ResourceScope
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

    public suspend fun saveMcpServer(request: SaveMcpServerRequest)

    public suspend fun startOAuthAttempt(target: OAuthTarget, scope: ResourceScope): OAuthAttemptStarted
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
    fun stream(
        target: CliOAuthResumeTarget, scope: ResourceScope?, label: String? = null, existingRef: AttemptRef? = null,
    ): CliResult.Stream {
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
            scope = scope,
            existingRef = existingRef,
            subjectLabel = if (mcpName == null) "ChatGPT OAuth sign-in" else "MCP OAuth login for ${formatCliArg(mcpName)}",
            unconfirmedHint = if (mcpName == null) "check 'kodex provider list'." else "check:\n${formatMcpManagementCommand("status", mcpName)}",
            resumeTarget = target,
            committedStdout = {
                when (target) {
                    is CliOAuthResumeTarget.ProviderLogin -> cliOperationSuccess(
                        CliProviderLoginOutput.serializer(), CliProviderLoginOutput("committed", target.reloginProviderId),
                    )
                    is CliOAuthResumeTarget.McpLogin -> cliOperationSuccess(
                        CliMcpLoginOutput.serializer(), CliMcpLoginOutput(target.serverName, "committed"),
                    )
                    is CliOAuthResumeTarget.McpAdd -> cliOperationSuccess(
                        CliMcpAddOutput.serializer(),
                        CliMcpAddOutput(target.serverName, "streamable_http", enabled = true, oauthEnabled = true),
                    )
                }.body
            },
        )
    }

    resumeOAuth.register { cursor ->
        val ref = try {
            AttemptRef(cursor.attemptRef)
        } catch (_: IllegalArgumentException) {
            cliUsage("Invalid OAuth attempt reference.")
        }
        backend.validateOAuthResume(ref, cursor.target)
        stream(cursor.target, scope = null, existingRef = ref)
    }
    command(CliCommandId.ProviderLogin) { args ->
        val label = args.option("--label")?.trim()?.also {
            if (it.isEmpty()) cliUsage("Provider label must not be blank.")
        }
        val reloginId = args.option("--relogin")?.trim()?.also {
            if (it.isEmpty()) cliUsage("Provider ID must not be blank.")
        }
        stream(CliOAuthResumeTarget.ProviderLogin(reloginId), args.writeScope, label)
    }
    command(CliCommandId.McpLogin) { args ->
        val name = args.mcpServerNameOperand()
        stream(CliOAuthResumeTarget.McpLogin(name), args.writeScope)
    }
    addMcpWithOAuth.register add@ { args ->
        val url = args.option("--url")!!
        val disabled = args.flag("--disabled")
        val headers = parseMcpHeaders(args.values("--header"))
        val scopes = args.values("--oauth-scope")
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
                        return@add cliOperationFailure(
                            code = "unavailable",
                            message = "MCP OAuth callback URL is not ready yet; wait for the backend to finish starting or pass --disabled to save without signing in.",
                            phase = "validate_redirect_uri",
                            outcome = CliOperationOutcome.Rejected,
                        )
                    is CliMcpOAuthRedirectUri.Invalid ->
                        return@add cliOperationFailure(
                            code = "invalid_oauth_target",
                            message = "${resolved.reason} Pass --disabled to save without signing in.",
                            phase = "validate_redirect_uri",
                            outcome = CliOperationOutcome.Rejected,
                        )
                    is CliMcpOAuthRedirectUri.Ready -> if (explicitRedirectUri != resolved.uri) {
                        return@add cliOperationFailure(
                            code = "invalid_oauth_target",
                            message = "Explicit --redirect-uri '$explicitRedirectUri' does not match the backend MCP OAuth callback URL '${resolved.uri}'. " +
                                "Omit --redirect-uri, pass '${resolved.uri}', or pass --disabled to save without signing in.",
                            phase = "validate_redirect_uri",
                            outcome = CliOperationOutcome.Rejected,
                        )
                    }
                }
            }
            explicitRedirectUri
        } else {
            when (val resolved = backend.resolveMcpOAuthRedirectUri()) {
                is CliMcpOAuthRedirectUri.Ready -> resolved.uri
                CliMcpOAuthRedirectUri.NotReady ->
                    return@add cliOperationFailure(
                        code = "unavailable",
                        message = "MCP OAuth callback URL is not ready yet.",
                        phase = "validate_redirect_uri",
                        outcome = CliOperationOutcome.Rejected,
                    )
                is CliMcpOAuthRedirectUri.Invalid ->
                    return@add cliOperationFailure(
                        code = "invalid_oauth_target",
                        message = resolved.reason,
                        phase = "validate_redirect_uri",
                        outcome = CliOperationOutcome.Rejected,
                    )
            }
        }

        val draft = args.mcpHttpDraft(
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
        )
        val scope = args.writeScope
        val name = submitNewMcpServer(draft, scope, backend::saveMcpServer)

        if (disabled) {
            return@add cliOperationSuccess(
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

        stream(CliOAuthResumeTarget.McpAdd(name), scope)
    }
}

private fun streamOAuthAttempt(
    backend: CliOAuthBackend,
    target: OAuthTarget,
    scope: ResourceScope?,
    existingRef: AttemptRef?,
    subjectLabel: String,
    unconfirmedHint: String,
    resumeTarget: CliOAuthResumeTarget,
    committedStdout: () -> String,
): CliResult.Stream = CliResult.Stream(
    frames = flow {
        val mcpAddDetails = (resumeTarget as? CliOAuthResumeTarget.McpAdd)?.let {
            listOf(
                CliOperationErrorDetail(
                    type = "mcp_oauth",
                    data = buildJsonObject {
                        put("name", it.serverName)
                        put("saved", true)
                    },
                ),
            )
        }
        fun failure(
            code: String,
            message: String,
            phase: String,
            outcome: CliOperationOutcome,
        ): CliStreamFrame.TerminalResult {
            val receipt = cliOperationFailure(
                code = code,
                message = message,
                phase = phase,
                outcome = outcome,
                details = mcpAddDetails,
            )
            return CliStreamFrame.TerminalResult(receipt.body, "", receipt.exitCode, CliResultKind.Operation)
        }

        val savedMcpAddHint = if (existingRef == null && resumeTarget is CliOAuthResumeTarget.McpAdd) {
            " MCP server ${formatCliArg(resumeTarget.serverName)} has already been saved; inspect and sign in instead of repeating 'kodex mcp add':\n" +
                "${formatMcpManagementCommand("status", resumeTarget.serverName)}\n" +
                formatMcpManagementCommand(if (scope == ResourceScope.Tenant) "login --scope tenant" else "login", resumeTarget.serverName)
        } else {
            ""
        }

        val started = if (existingRef != null) null else try {
            withCliRejections { backend.startOAuthAttempt(target, checkNotNull(scope)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            val outcome = if (mcpAddDetails != null) {
                if (rejected.effect == BusinessEffect.NotApplied || rejected.effect == BusinessEffect.Partial) {
                    CliOperationOutcome.Failed
                } else {
                    CliOperationOutcome.Unknown
                }
            } else {
                rejected.effect.toCliOperationOutcome()
            }
            emit(
                failure(
                    code = rejected.code.cliOperationErrorCode(),
                    message = formatOAuthStartRejection(rejected.code, target, rejected.message) + savedMcpAddHint,
                    phase = "oauth_start",
                    outcome = outcome,
                ),
            )
            return@flow
        } catch (_: Exception) {
            emit(
                failure(
                    code = "internal",
                    message = "Unable to prepare $subjectLabel.$savedMcpAddHint",
                    phase = "oauth_start",
                    outcome = CliOperationOutcome.Unknown,
                ),
            )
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
            withCliRejections {
                backend.observeOAuthAttempt(ref).filterIsInstance<OAuthAttemptState.Terminal>().firstOrNull()
                    ?: backend.getOAuthAttempt(ref) as? OAuthAttemptState.Terminal
            } ?: return@flow // The observer stopped, but the attempt is still resumable.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            if (shouldReleaseOnFailure(rejected.code)) releasePendingSafely(backend, ref)
            val outcome = if (rejected.effect == BusinessEffect.Partial) CliOperationOutcome.Failed else CliOperationOutcome.Unknown
            emit(
                failure(
                    code = rejected.code.cliOperationErrorCode(),
                    message = "$subjectLabel outcome could not be confirmed (${rejected.code.name}); $unconfirmedHint",
                    phase = "oauth_observe",
                    outcome = outcome,
                ),
            )
            return@flow
        } catch (_: Exception) {
            releasePendingSafely(backend, ref)
            emit(
                failure(
                    code = "internal",
                    message = "$subjectLabel failed; $unconfirmedHint",
                    phase = "oauth_observe",
                    outcome = CliOperationOutcome.Unknown,
                ),
            )
            return@flow
        }
        emit(
            when (terminal) {
                OAuthAttemptState.Committed -> CliStreamFrame.TerminalResult(committedStdout(), "", 0, CliResultKind.Operation)
                OAuthAttemptState.Cancelled -> failure("oauth_cancelled", "$subjectLabel was cancelled.", "oauth", CliOperationOutcome.Failed)
                OAuthAttemptState.Expired -> failure("oauth_expired", "$subjectLabel expired before completion.", "oauth", CliOperationOutcome.Failed)
                is OAuthAttemptState.Failed -> failure("oauth_failed", "$subjectLabel failed (${terminal.reason}).", "oauth", CliOperationOutcome.Failed)
                OAuthAttemptState.OutcomeUnknown -> failure(
                    "oauth_outcome_unknown",
                    "$subjectLabel outcome could not be confirmed; $unconfirmedHint",
                    "oauth",
                    CliOperationOutcome.Unknown,
                )
            },
        )
    },
    resultKind = CliResultKind.Operation,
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
                "An OAuth authorization attempt is already active for MCP server ${formatCliArg(target.serverName)}."
            is OAuthTarget.OpenAi ->
                "Another sign-in for this target is already in progress."
        }
        BusinessErrorCode.MCP_SERVER_NOT_FOUND -> when (target) {
            is OAuthTarget.Mcp -> "MCP server ${formatCliArg(target.serverName)} is not configured."
            is OAuthTarget.OpenAi -> "OAuth target was not found."
        }
        BusinessErrorCode.INVALID_OAUTH_TARGET -> cleanDetail ?: when (target) {
            is OAuthTarget.Mcp ->
                "MCP server ${formatCliArg(target.serverName)} cannot start OAuth login (ensure it is a Streamable HTTP server configured with --oauth and a matching callback URI)."
            is OAuthTarget.OpenAi ->
                "OAuth is not configured for this provider target."
        }
        BusinessErrorCode.UNAVAILABLE -> cleanDetail ?: "OAuth sign-in is temporarily unavailable."
        else -> cleanDetail ?: "Unable to start OAuth sign-in (${code.name})."
    }
}
