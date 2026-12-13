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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val McpOAuthCallbackSuffix: String = "/oauth/mcp/callback"

internal val DefaultOAuthSegmentDuration: Duration = 5.minutes
internal val DefaultOAuthKeepaliveInterval: Duration = 17.seconds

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
internal fun CliHandlers.registerCliOAuthCommands(
    backend: CliOAuthBackend,
    segmentDuration: Duration? = DefaultOAuthSegmentDuration,
    keepaliveInterval: Duration? = DefaultOAuthKeepaliveInterval,
) {
    require(segmentDuration == null || (segmentDuration.isPositive() && segmentDuration.isFinite())) {
        "segmentDuration must be null or positive and finite."
    }
    require(keepaliveInterval == null || (keepaliveInterval.isPositive() && keepaliveInterval.isFinite())) {
        "keepaliveInterval must be null or positive and finite."
    }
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
            segmentDuration = segmentDuration,
            keepaliveInterval = keepaliveInterval,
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
    segmentDuration: Duration?,
    keepaliveInterval: Duration?,
    resumeTarget: CliOAuthResumeTarget,
    committedStdout: () -> String,
): CliResult.Stream = CliResult.Stream(
    channelFlow<CliStreamFrame?> {
        val ref: AttemptRef = existingRef ?: try {
            val started = backend.startOAuthAttempt(target)
            try {
                send(CliStreamFrame.Stderr(formatOAuthChallenge(started.challenge) + "\n"))
            } catch (cancelled: CancellationException) {
                releasePendingSafely(backend, started.ref)
                throw cancelled
            }
            started.ref
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            send(CliStreamFrame.Stderr(formatOAuthStartRejection(rejected.code, target) + "\n"))
            send(CliStreamFrame.Exit(1))
            return@channelFlow
        } catch (_: Exception) {
            send(CliStreamFrame.Stderr("Unable to prepare $subjectLabel.\n"))
            send(CliStreamFrame.Exit(1))
            return@channelFlow
        }

        var terminalObserved = false
        var handedOffForReconnect = false

        try {
            val keepaliveJob = keepaliveInterval?.let { interval ->
                launch {
                    while (true) {
                        delay(interval)
                        send(null)
                    }
                }
            }
            val outcome = try {
                awaitTerminalInSegment(backend, ref, segmentDuration)
            } finally {
                keepaliveJob?.cancel()
            }
            when (outcome) {
                is OAuthSegmentOutcome.TimedOut -> {
                    handedOffForReconnect = true
                    send(CliStreamFrame.Reconnect(CliResumeCursor.OAuthAttempt(ref.value, resumeTarget), remainingMs = null))
                    return@channelFlow
                }
                is OAuthSegmentOutcome.Settled -> {
                    terminalObserved = true
                    emitTerminalFrames(
                        terminal = outcome.terminal,
                        subjectLabel = subjectLabel,
                        unconfirmedHint = unconfirmedHint,
                        committedStdout = committedStdout,
                        emitFrame = { send(it) },
                    )
                }
                is OAuthSegmentOutcome.Unconfirmed -> {
                    terminalObserved = true
                    send(CliStreamFrame.Stderr("$subjectLabel outcome could not be confirmed; $unconfirmedHint.\n"))
                    send(CliStreamFrame.Exit(1))
                }
            }
        } catch (cancelled: CancellationException) {
            if (!terminalObserved && !handedOffForReconnect) {
                releasePendingSafely(backend, ref)
            }
            throw cancelled
        } catch (rejected: BusinessRejected) {
            if (!terminalObserved && !handedOffForReconnect && shouldReleaseOnFailure(rejected.code)) {
                releasePendingSafely(backend, ref)
            }
            send(CliStreamFrame.Stderr("$subjectLabel outcome could not be confirmed (${rejected.code.name}); $unconfirmedHint.\n"))
            send(CliStreamFrame.Exit(1))
        } catch (_: Exception) {
            if (!terminalObserved && !handedOffForReconnect) {
                releasePendingSafely(backend, ref)
            }
            send(CliStreamFrame.Stderr("$subjectLabel failed; $unconfirmedHint.\n"))
            send(CliStreamFrame.Exit(1))
        }
    }.buffer(Channel.RENDEZVOUS),
)

private sealed interface OAuthSegmentOutcome {
    data object TimedOut : OAuthSegmentOutcome
    data class Settled(val terminal: OAuthAttemptState.Terminal) : OAuthSegmentOutcome
    data object Unconfirmed : OAuthSegmentOutcome
}

private suspend fun awaitTerminalInSegment(
    backend: CliOAuthBackend,
    ref: AttemptRef,
    segmentDuration: Duration?,
): OAuthSegmentOutcome {
    suspend fun awaitTerminal(): OAuthSegmentOutcome {
        val observed = backend.observeOAuthAttempt(ref)
            .firstOrNull { it is OAuthAttemptState.Terminal } as? OAuthAttemptState.Terminal
        if (observed != null) return OAuthSegmentOutcome.Settled(observed)
        val fallback = backend.getOAuthAttempt(ref) as? OAuthAttemptState.Terminal
        return if (fallback != null) OAuthSegmentOutcome.Settled(fallback) else OAuthSegmentOutcome.Unconfirmed
    }
    if (segmentDuration == null) return awaitTerminal()
    return withTimeoutOrNull(segmentDuration) { awaitTerminal() } ?: OAuthSegmentOutcome.TimedOut
}

private suspend fun emitTerminalFrames(
    terminal: OAuthAttemptState.Terminal,
    subjectLabel: String,
    unconfirmedHint: String,
    committedStdout: () -> String,
    emitFrame: suspend (CliStreamFrame) -> Unit,
) {
    when (terminal) {
        OAuthAttemptState.Committed -> {
            emitFrame(CliStreamFrame.Stdout(committedStdout()))
            emitFrame(CliStreamFrame.Exit(0))
        }
        OAuthAttemptState.Cancelled -> {
            emitFrame(CliStreamFrame.Stderr("$subjectLabel was cancelled.\n"))
            emitFrame(CliStreamFrame.Exit(1))
        }
        OAuthAttemptState.Expired -> {
            emitFrame(CliStreamFrame.Stderr("$subjectLabel expired before completion.\n"))
            emitFrame(CliStreamFrame.Exit(1))
        }
        is OAuthAttemptState.Failed -> {
            emitFrame(CliStreamFrame.Stderr("$subjectLabel failed (${terminal.reason}).\n"))
            emitFrame(CliStreamFrame.Exit(1))
        }
        OAuthAttemptState.OutcomeUnknown -> {
            emitFrame(CliStreamFrame.Stderr("$subjectLabel outcome could not be confirmed; $unconfirmedHint.\n"))
            emitFrame(CliStreamFrame.Exit(1))
        }
    }
}

private suspend fun releasePendingSafely(backend: CliOAuthBackend, ref: AttemptRef) {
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
