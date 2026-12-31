package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.CliCommand
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliJson
import io.github.stream29.kodex.cli.contract.CliMcpAddOutput
import io.github.stream29.kodex.cli.contract.CliMcpLogoutOutput
import io.github.stream29.kodex.cli.contract.CliMcpRemoveOutput
import io.github.stream29.kodex.cli.contract.CliMcpServerDetail
import io.github.stream29.kodex.cli.contract.CliMcpServerSummary
import io.github.stream29.kodex.cli.contract.CliOperationRejected
import io.github.stream29.kodex.cli.contract.CliParseOptions
import io.github.stream29.kodex.cli.contract.CliRenderedOutput
import io.github.stream29.kodex.cli.contract.DynamicMcpTool
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.contract.cliJsonOutput
import io.github.stream29.kodex.cli.contract.cliOperationErrorCode
import io.github.stream29.kodex.cli.contract.cliOperationFailureOutput
import io.github.stream29.kodex.cli.contract.cliOperationItemsOutput
import io.github.stream29.kodex.cli.contract.cliOperationSuccessOutput
import io.github.stream29.kodex.cli.contract.cliOwner
import io.github.stream29.kodex.cli.contract.projectResourceScopeTransferResult
import io.github.stream29.kodex.cli.contract.resolveCliEnvironmentByName
import io.github.stream29.kodex.cli.contract.toCliOperationOutcome
import io.github.stream29.kodex.cli.contract.withCliOwner
import io.github.stream29.kodex.cli.contract.withFinalNewline
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogSchemaSerializer
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpOAuthDraft
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpStdioDraft
import io.github.stream29.kodex.mcp.contract.McpStreamableHttpDraft
import io.github.stream29.kodex.mcp.contract.toConfiguration
import io.github.stream29.kodex.mcp.contract.validatedName
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.contract.http.BusinessRejectionDetail
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CallMcpToolRequest
import io.github.stream29.kodex.rpc.models.ListMcpToolsRequest
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.SaveMcpServerRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val DefaultMcpConnectTimeout: Duration = 15.seconds

@Serializable
private data class CliMcpLoginOutput(
    val name: String,
    val status: String,
)

private enum class McpOAuthFlowKind {
    McpLogin,
    McpAdd,
}

/**
 * Registers all 10 static `mcp` commands (`McpList` through `McpTransferScope`) and the dynamic
 * MCP help/tool handler onto [CliBusinessLeafRegistryBuilder] over shared [GlobalBusiness] ports.
 *
 * - Never exposes `editGeneration` in CLI output (R5 L110).
 * - Never replays unknown writes, never falls back to legacy `POST /api/cli`, and never
 *   swallows static or retired top-level CLI names.
 * - Dynamic tool calls invoke `G162` directly without pre-fetching help or tool catalogs (R5 L115).
 */
internal fun CliBusinessLeafRegistryBuilder.registerMcpLeaves() {
    command(CliCommandId.McpList) { context, _ ->
        val summaries = context.global.listMcpServers().map { state ->
            val owner = state.owner.cliOwner()
            CliMcpServerSummary(
                state = state.copy(owner = null, editGeneration = null),
                owner = owner,
                reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames,
            )
        }
        CliBusinessOutput.Rendered(cliOperationItemsOutput(CliMcpServerSummary.serializer(), summaries))
    }

    command(CliCommandId.McpStatus) { context, arguments ->
        val serverName = arguments.mcpServerNameOperand()
        val state = context.global.listMcpServers().firstOrNull { it.serverName == serverName }
            ?: return@command CliBusinessOutput.Rendered(
                cliOperationFailureOutput(
                    code = BusinessErrorCode.MCP_SERVER_NOT_FOUND.cliOperationErrorCode(),
                    message = "Operation rejected (${BusinessErrorCode.MCP_SERVER_NOT_FOUND.name}).",
                    phase = context.operationPhase,
                    outcome = CliOperationOutcome.Rejected,
                    statusCode = BusinessErrorCode.MCP_SERVER_NOT_FOUND.status,
                ),
            )
        val tools = if (state.enabled && state.connection == McpClientState.Healthy) {
            try {
                context.global.listMcpTools(ListMcpToolsRequest(serverName))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: BusinessCallException) {
                val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
                if (reported != null && reported.code in McpStatusEmptyToolsCodes) {
                    emptyList()
                } else {
                    throw failure
                }
            }
        } else {
            emptyList()
        }
        val owner = state.owner.cliOwner()
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliMcpServerDetail.serializer(),
                CliMcpServerDetail(
                    state = state.copy(owner = null, editGeneration = null),
                    owner = owner,
                    reservedNameConflict = state.serverName in CliContract.reservedTopLevelNames,
                    tools = tools,
                ),
            ),
        )
    }

    command(CliCommandId.McpAdd) { context, arguments ->
        if (arguments.flag("--oauth")) {
            executeMcpAddWithOAuth(context, arguments)
        } else {
            executeMcpAddNonOAuth(context, arguments)
        }
    }

    command(CliCommandId.McpRemove) { context, arguments ->
        val name = arguments.mcpServerNameOperand()
        val scope = arguments.requiredMcpWriteScope()
        context.global.deleteMcpServerByName(name, scope)
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliMcpRemoveOutput.serializer(),
                CliMcpRemoveOutput(name = name, removed = true),
            ),
        )
    }

    command(CliCommandId.McpReconnect) { context, arguments ->
        val name = arguments.mcpServerNameOperand()
        val scope = arguments.requiredMcpWriteScope()
        val state = context.global.reconnectMcpServerByName(name, scope)
        CliBusinessOutput.Rendered(renderMcpManagedStateSuccess(state))
    }

    command(CliCommandId.McpEnable) { context, arguments ->
        val name = arguments.mcpServerNameOperand()
        val scope = arguments.requiredMcpWriteScope()
        val state = context.global.setMcpServerEnabledByName(name, enabled = true, scope = scope)
        CliBusinessOutput.Rendered(renderMcpManagedStateSuccess(state))
    }

    command(CliCommandId.McpDisable) { context, arguments ->
        val name = arguments.mcpServerNameOperand()
        val scope = arguments.requiredMcpWriteScope()
        val state = context.global.setMcpServerEnabledByName(name, enabled = false, scope = scope)
        CliBusinessOutput.Rendered(renderMcpManagedStateSuccess(state))
    }

    command(CliCommandId.McpLogout) { context, arguments ->
        val name = arguments.mcpServerNameOperand()
        val scope = arguments.requiredMcpWriteScope()
        context.global.logoutMcpServer(name, scope)
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliMcpLogoutOutput.serializer(),
                CliMcpLogoutOutput(name = name, loggedOut = true),
            ),
        )
    }

    command(CliCommandId.McpLogin) { context, arguments ->
        val name = arguments.mcpServerNameOperand()
        val scope = arguments.requiredMcpWriteScope()
        runMcpOAuthFlow(
            context = context,
            serverName = name,
            scope = scope,
            kind = McpOAuthFlowKind.McpLogin,
        )
    }

    command(CliCommandId.McpTransferScope) { context, arguments ->
        val name = arguments.mcpServerNameOperand()
        val targetScope = arguments.requireParsedTargetScope()
        val ref = ResourceRef.McpServer(name)
        val owner = context.global.transferResourceScope(ref, targetScope)
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(projectResourceScopeTransferResult(ref, owner)),
        )
    }

    dynamicMcp(CliDynamicMcpBusinessHandler)
}

private val McpStatusEmptyToolsCodes: Set<BusinessErrorCode> = setOf(
    BusinessErrorCode.MCP_SERVER_NOT_FOUND,
    BusinessErrorCode.MCP_SERVER_DISABLED,
    BusinessErrorCode.UNAVAILABLE,
)

private val McpHelpUnavailableCodes: Set<BusinessErrorCode> = setOf(
    BusinessErrorCode.MCP_SERVER_NOT_FOUND,
    BusinessErrorCode.MCP_SERVER_DISABLED,
    BusinessErrorCode.UNAVAILABLE,
)

private val McpServerUnavailableTargetReasons: Set<BusinessTargetRejectionReason> = setOf(
    BusinessTargetRejectionReason.McpServerAuthRequired,
    BusinessTargetRejectionReason.McpServerNotReady,
    BusinessTargetRejectionReason.McpServerEnvironmentOffline,
    BusinessTargetRejectionReason.McpServerConnectionFailed,
    BusinessTargetRejectionReason.McpServerClosed,
    BusinessTargetRejectionReason.McpServerUnavailable,
)

private suspend fun executeMcpAddNonOAuth(
    context: CliBusinessLeafContext,
    arguments: CliArguments,
): CliBusinessOutput {
    val url = arguments.option("--url")
    val headersRaw = arguments.values("--header")
    if (url == null && headersRaw.isNotEmpty()) {
        throw CliBusinessUsageException("--header is only valid with --url (Streamable HTTP).")
    }

    var resolvedEnvName: String? = null
    val draft: McpServerDraft = if (url != null) {
        arguments.mcpHttpDraft(url = url, headers = parseMcpHeaders(headersRaw), oauth = null)
    } else {
        val envName = checkNotNull(arguments.option("--env")) { "Missing validated --env option." }
        val command = checkNotNull(arguments.option("--command")) { "Missing validated --command option." }
        context.operationPhase = "resolve_environment"
        val environments = context.global.listEnvironmentsLive()
        val target = try {
            resolveCliEnvironmentByName(environments, envName)
        } catch (rejected: CliOperationRejected) {
            return CliBusinessOutput.Rendered(
                cliOperationFailureOutput(
                    code = rejected.code,
                    message = rejected.diagnostic,
                    phase = "resolve_environment",
                    outcome = CliOperationOutcome.Rejected,
                ),
            )
        }
        context.operationPhase = CliContract.defaultFailurePhase(CliCommandId.McpAdd)
        resolvedEnvName = target.displayName
        val configuration = try {
            McpStdioDraft(command = command, environmentId = target.environmentId.value)
        } catch (invalid: IllegalArgumentException) {
            throw CliBusinessUsageException(invalid.message ?: "Invalid MCP server configuration.")
        }
        McpServerDraft.Stdio(
            serverName = arguments.positionals.single(),
            enabled = !arguments.flag("--disabled"),
            description = arguments.option("--description") ?: "",
            configuration = configuration,
        )
    }

    val scope = arguments.requiredMcpWriteScope()
    val name = submitNewMcpServer(draft, scope, context.global::saveMcpServer)
    val transport = when (draft) {
        is McpServerDraft.StreamableHttp -> "streamable_http"
        is McpServerDraft.Stdio -> "stdio"
    }
    return CliBusinessOutput.Rendered(
        cliOperationSuccessOutput(
            CliMcpAddOutput.serializer(),
            CliMcpAddOutput(
                name = name,
                transport = transport,
                enabled = draft.enabled,
                envName = resolvedEnvName,
                oauthEnabled = if (draft is McpServerDraft.StreamableHttp) draft.configuration.oauth != null else null,
            ),
        ),
    )
}

private suspend fun executeMcpAddWithOAuth(
    context: CliBusinessLeafContext,
    arguments: CliArguments,
): CliBusinessOutput {
    val url = checkNotNull(arguments.option("--url")) { "Missing validated --url option." }
    val disabled = arguments.flag("--disabled")
    val headers = parseMcpHeaders(arguments.values("--header"))
    val scopes = arguments.values("--oauth-scope")
        .flatMap { it.split(',') }
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
    val clientSecret = arguments.option("--client-secret")?.let { secret ->
        if (secret.isBlank()) throw CliBusinessUsageException("An MCP OAuth client secret must not be blank.")
        McpSecretDraft.Replace(secret)
    }
    val explicitRedirectUri = arguments.option("--redirect-uri")?.let { raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw CliBusinessUsageException("An MCP OAuth redirect URI must not be blank.")
        trimmed
    }

    val redirectUri = if (explicitRedirectUri != null && disabled) {
        explicitRedirectUri
    } else {
        context.operationPhase = "validate_redirect_uri"
        val resolvedUri = try {
            context.global.getMcpOAuthRedirectUri().redirectUri
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BusinessCallException) {
            if (failure.isInitialUpgradeRequiredNotApplied() && context.canReenterOnUpgradeRequired) {
                throw failure
            }
            val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
            when (reported?.code) {
                BusinessErrorCode.UNAVAILABLE -> {
                    val message = if (explicitRedirectUri != null) {
                        "MCP OAuth callback URL is not ready yet; wait for the backend to finish starting or pass --disabled to save without signing in."
                    } else {
                        "MCP OAuth callback URL is not ready yet."
                    }
                    return CliBusinessOutput.Rendered(
                        cliOperationFailureOutput(
                            code = "unavailable",
                            message = message,
                            phase = "validate_redirect_uri",
                            outcome = CliOperationOutcome.Rejected,
                            statusCode = BusinessErrorCode.UNAVAILABLE.status,
                        ),
                    )
                }
                BusinessErrorCode.INVALID_OAUTH_TARGET -> {
                    val reason = reported.detailsStringField("message")
                        ?: "MCP OAuth callback URL configuration is invalid."
                    val message = (
                        if (explicitRedirectUri != null) "$reason Pass --disabled to save without signing in."
                        else reason
                        ).redactCliDiagnostic(listOf(context.config.token))
                    return CliBusinessOutput.Rendered(
                        cliOperationFailureOutput(
                            code = "invalid_oauth_target",
                            message = message,
                            phase = "validate_redirect_uri",
                            outcome = CliOperationOutcome.Rejected,
                            statusCode = BusinessErrorCode.INVALID_OAUTH_TARGET.status,
                        ),
                    )
                }
                else -> throw failure
            }
        }
        if (explicitRedirectUri != null && explicitRedirectUri != resolvedUri) {
            return CliBusinessOutput.Rendered(
                cliOperationFailureOutput(
                    code = "invalid_oauth_target",
                    message = ("Explicit --redirect-uri '$explicitRedirectUri' does not match the backend MCP OAuth callback URL '$resolvedUri'. " +
                        "Omit --redirect-uri, pass '$resolvedUri', or pass --disabled to save without signing in.")
                        .redactCliDiagnostic(listOf(context.config.token)),
                    phase = "validate_redirect_uri",
                    outcome = CliOperationOutcome.Rejected,
                    statusCode = BusinessErrorCode.INVALID_OAUTH_TARGET.status,
                ),
            )
        }
        explicitRedirectUri ?: resolvedUri
    }

    context.operationPhase = CliContract.defaultFailurePhase(CliCommandId.McpAdd)
    val draft = arguments.mcpHttpDraft(
        url = url,
        headers = headers,
        oauth = McpOAuthDraft(
            clientId = arguments.option("--client-id")?.trim()?.ifEmpty { null },
            clientSecret = clientSecret,
            redirectUri = redirectUri,
            authorizationEndpoint = arguments.option("--authorization-endpoint")?.trim()?.ifEmpty { null },
            tokenEndpoint = arguments.option("--token-endpoint")?.trim()?.ifEmpty { null },
            resource = arguments.option("--resource")?.trim()?.ifEmpty { null },
            scopes = scopes,
        ),
    )
    val scope = arguments.requiredMcpWriteScope()
    val name = submitNewMcpServer(draft, scope, context.global::saveMcpServer)
    // Server persistence has succeeded; disable any post-write 426 re-entry.
    context.markWriteOrStreamStarted()

    if (disabled) {
        return CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                CliMcpAddOutput.serializer(),
                CliMcpAddOutput(
                    name = name,
                    transport = "streamable_http",
                    enabled = false,
                    envName = null,
                    oauthEnabled = true,
                ),
            ),
        )
    }

    return runMcpOAuthFlow(
        context = context,
        serverName = name,
        scope = scope,
        kind = McpOAuthFlowKind.McpAdd,
    )
}

/**
 * Shared MCP OAuth start + single-prompt + OA-SSE observation flow for `mcp login` and
 * `mcp add --oauth`.
 *
 * - Records save, start, and observation outcomes separately.
 * - Prints the challenge to stderr at most once; a broken stderr pipe exits without releasing or
 *   cancelling the attempt and never restarts login (R5 L112).
 * - Relies on `OA-SSE` (`observeOAuthAttempt`) bound strictly to the `AttemptRef` returned by
 *   start; transport recovery only resumes observation on that same `ref`.
 */
private suspend fun runMcpOAuthFlow(
    context: CliBusinessLeafContext,
    serverName: String,
    scope: ResourceScope,
    kind: McpOAuthFlowKind,
): CliBusinessOutput {
    val formattedName = CliContract.formatCliArg(serverName)
    val subjectLabel = "MCP OAuth login for $formattedName"
    val unconfirmedHint = "check:\n${CliContract.formatMcpManagementCommand("status", serverName)}"
    val mcpAddDetails = if (kind == McpOAuthFlowKind.McpAdd) {
        listOf(
            CliOperationErrorDetail(
                type = "mcp_oauth",
                data = buildJsonObject {
                    put("name", serverName)
                    put("saved", true)
                },
            ),
        )
    } else {
        null
    }
    val savedMcpAddHint = if (kind == McpOAuthFlowKind.McpAdd) {
        " MCP server $formattedName has already been saved; inspect and sign in instead of repeating 'kodex mcp add':\n" +
            "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
            CliContract.formatMcpManagementCommand(
                if (scope == ResourceScope.Tenant) "login --scope tenant" else "login",
                serverName,
            )
    } else {
        ""
    }

    fun failureOutput(
        code: String,
        message: String,
        phase: String,
        outcome: CliOperationOutcome,
        statusCode: Int = 200,
    ): CliBusinessOutput = CliBusinessOutput.Rendered(
        cliOperationFailureOutput(
            code = code,
            message = message.redactCliDiagnostic(listOf(context.config.token)),
            phase = phase,
            outcome = outcome,
            details = mcpAddDetails,
            statusCode = statusCode,
        ),
    )

    // Phase 1: start OAuth attempt once (G143). Never replay on unknown outcome.
    context.operationPhase = "oauth_start"
    val started = try {
        context.global.loginMcpServer(serverName, scope)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BusinessCallException) {
        if (failure.isInitialUpgradeRequiredNotApplied() && context.canReenterOnUpgradeRequired) {
            throw failure
        }
        val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
        if (reported != null) {
            val outcome = if (mcpAddDetails != null) {
                if (reported.effect == BusinessEffect.NotApplied || reported.effect == BusinessEffect.Partial) {
                    CliOperationOutcome.Failed
                } else {
                    CliOperationOutcome.Unknown
                }
            } else {
                reported.effect.toCliOperationOutcome()
            }
            val detail = reported.detailsStringField("message")
            return failureOutput(
                code = reported.code.cliOperationErrorCode(),
                message = formatMcpOAuthStartRejection(reported.code, serverName, detail) + savedMcpAddHint,
                phase = "oauth_start",
                outcome = outcome,
                statusCode = reported.code.status,
            )
        }
        val fallbackReported = failure.reportedError
        val (code, outcome, baseMessage, statusCode) = when (failure.failure) {
            BusinessCallFailure.NotSent -> OAuthFailureFields(
                code = "not_sent",
                outcome = if (mcpAddDetails != null) CliOperationOutcome.Failed else CliOperationOutcome.Rejected,
                message = failure.cliDiagnostic(context.config.token).ifBlank { "Unable to prepare $subjectLabel." },
                statusCode = 503,
            )
            BusinessCallFailure.Unconfirmed,
            BusinessCallFailure.Transient,
            -> OAuthFailureFields(
                code = fallbackReported?.code?.cliOperationErrorCode() ?: "unconfirmed",
                outcome = CliOperationOutcome.Unknown,
                message = fallbackReported?.let {
                    formatMcpOAuthStartRejection(it.code, serverName, it.detailsStringField("message"))
                } ?: "Unable to confirm $subjectLabel start; the attempt was not retried.",
                statusCode = fallbackReported?.code?.status ?: 503,
            )
            is BusinessCallFailure.Reported -> error("Handled above.")
        }
        return failureOutput(
            code = code,
            message = baseMessage + savedMcpAddHint,
            phase = "oauth_start",
            outcome = outcome,
            statusCode = statusCode,
        )
    } catch (_: Exception) {
        return failureOutput(
            code = "internal",
            message = "Unable to prepare $subjectLabel.$savedMcpAddHint",
            phase = "oauth_start",
            outcome = CliOperationOutcome.Unknown,
            statusCode = 500,
        )
    }

    // Attempt has been started; permanently forbid 426 re-entry and emit the prompt once.
    context.markWriteOrStreamStarted()
    val ref = started.ref
    val challengeLine = formatOAuthChallenge(started.challenge) + "\n"
    if (!context.writeStderr(challengeLine)) {
        // Disconnected writer must never release or cancel a started OAuth attempt (R5 L112).
        return CliBusinessOutput.Streamed(exitCode = 1)
    }

    // Phase 2: observe the same ref via OA-SSE until terminal state.
    context.operationPhase = "oauth_observe"
    val terminal = try {
        context.global.observeOAuthAttempt(ref)
            .filterIsInstance<OAuthAttemptState.Terminal>()
            .firstOrNull()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BusinessCallException) {
        val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
        if (reported != null) {
            if (shouldReleasePendingAttemptOnReportedError(reported.code)) {
                releasePendingOAuthSafely(context, ref)
            }
            val outcome = if (reported.effect == BusinessEffect.Partial) {
                CliOperationOutcome.Failed
            } else {
                CliOperationOutcome.Unknown
            }
            return failureOutput(
                code = reported.code.cliOperationErrorCode(),
                message = "$subjectLabel outcome could not be confirmed (${reported.code.name}); $unconfirmedHint",
                phase = "oauth_observe",
                outcome = outcome,
                statusCode = reported.code.status,
            )
        }
        val fallbackReported = failure.reportedError
        val code = fallbackReported?.code?.cliOperationErrorCode() ?: when (failure.failure) {
            BusinessCallFailure.NotSent -> "not_sent"
            BusinessCallFailure.Unconfirmed -> "unconfirmed"
            BusinessCallFailure.Transient -> "unavailable"
            is BusinessCallFailure.Reported -> error("Handled above.")
        }
        val detailSuffix = fallbackReported?.let { " (${it.code.name})" }.orEmpty()
        return failureOutput(
            code = code,
            message = "$subjectLabel outcome could not be confirmed$detailSuffix; $unconfirmedHint",
            phase = "oauth_observe",
            outcome = CliOperationOutcome.Unknown,
            statusCode = fallbackReported?.code?.status ?: 503,
        )
    } catch (_: Exception) {
        return failureOutput(
            code = "internal",
            message = "$subjectLabel failed; $unconfirmedHint",
            phase = "oauth_observe",
            outcome = CliOperationOutcome.Unknown,
            statusCode = 500,
        )
    }

    if (terminal == null) {
        return failureOutput(
            code = "oauth_outcome_unknown",
            message = "$subjectLabel outcome could not be confirmed; $unconfirmedHint",
            phase = "oauth_observe",
            outcome = CliOperationOutcome.Unknown,
            statusCode = 503,
        )
    }

    // Phase 3: render terminal OAuth result.
    context.operationPhase = "oauth"
    return when (terminal) {
        OAuthAttemptState.Committed -> when (kind) {
            McpOAuthFlowKind.McpLogin -> CliBusinessOutput.Rendered(
                cliOperationSuccessOutput(
                    CliMcpLoginOutput.serializer(),
                    CliMcpLoginOutput(name = serverName, status = "committed"),
                ),
            )
            McpOAuthFlowKind.McpAdd -> CliBusinessOutput.Rendered(
                cliOperationSuccessOutput(
                    CliMcpAddOutput.serializer(),
                    CliMcpAddOutput(
                        name = serverName,
                        transport = "streamable_http",
                        enabled = true,
                        envName = null,
                        oauthEnabled = true,
                    ),
                ),
            )
        }
        OAuthAttemptState.Cancelled -> failureOutput(
            code = "oauth_cancelled",
            message = "$subjectLabel was cancelled.",
            phase = "oauth",
            outcome = CliOperationOutcome.Failed,
        )
        OAuthAttemptState.Expired -> failureOutput(
            code = "oauth_expired",
            message = "$subjectLabel expired before completion.",
            phase = "oauth",
            outcome = CliOperationOutcome.Failed,
        )
        is OAuthAttemptState.Failed -> failureOutput(
            code = "oauth_failed",
            message = "$subjectLabel failed (${terminal.reason}).",
            phase = "oauth",
            outcome = CliOperationOutcome.Failed,
        )
        OAuthAttemptState.OutcomeUnknown -> failureOutput(
            code = "oauth_outcome_unknown",
            message = "$subjectLabel outcome could not be confirmed; $unconfirmedHint",
            phase = "oauth",
            outcome = CliOperationOutcome.Unknown,
        )
    }
}

private data class OAuthFailureFields(
    val code: String,
    val outcome: CliOperationOutcome,
    val message: String,
    val statusCode: Int,
)

private suspend fun releasePendingOAuthSafely(
    context: CliBusinessLeafContext,
    ref: AttemptRef,
) {
    currentCoroutineContext().ensureActive()
    withContext(NonCancellable) {
        runCatching { context.global.releasePendingOAuthAttempt(ref) }
    }
}

private fun shouldReleasePendingAttemptOnReportedError(code: BusinessErrorCode): Boolean =
    code != BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE &&
        code != BusinessErrorCode.UNAUTHENTICATED &&
        code != BusinessErrorCode.FORBIDDEN &&
        code != BusinessErrorCode.UNAVAILABLE &&
        code != BusinessErrorCode.BUSY &&
        code != BusinessErrorCode.RATE_LIMITED &&
        code != BusinessErrorCode.DEADLINE_EXCEEDED

private fun formatOAuthChallenge(challenge: OAuthChallenge): String = when (challenge) {
    is OAuthChallenge.DeviceCode ->
        "Open ${challenge.verificationUrl} in your browser and enter code: ${challenge.userCode}"
    is OAuthChallenge.BrowserRedirect ->
        "Open ${challenge.url} in your browser to complete sign-in."
}

private fun formatMcpOAuthStartRejection(
    code: BusinessErrorCode,
    serverName: String,
    detail: String? = null,
): String {
    val cleanDetail = detail?.trim()?.takeIf(String::isNotEmpty)
    val formatted = CliContract.formatCliArg(serverName)
    return when (code) {
        BusinessErrorCode.OAUTH_BUSY ->
            "An OAuth authorization attempt is already active for MCP server $formatted."
        BusinessErrorCode.MCP_SERVER_NOT_FOUND ->
            "MCP server $formatted is not configured."
        BusinessErrorCode.INVALID_OAUTH_TARGET -> cleanDetail
            ?: "MCP server $formatted cannot start OAuth login (ensure it is a Streamable HTTP server configured with --oauth and a matching callback URI)."
        BusinessErrorCode.UNAVAILABLE -> cleanDetail ?: "OAuth sign-in is temporarily unavailable."
        else -> cleanDetail ?: "Unable to start OAuth sign-in (${code.name})."
    }
}

private object CliDynamicMcpBusinessHandler : CliBusinessDynamicMcpHandler {
    override suspend fun help(
        context: CliBusinessLeafContext,
        command: CliCommand.DynamicMcp,
    ): CliBusinessOutput {
        ensureDynamicMcpCandidate(command.server)
        val tools = try {
            context.global.listMcpTools(ListMcpToolsRequest(command.server))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BusinessCallException) {
            if (failure.isInitialUpgradeRequiredNotApplied() && context.canReenterOnUpgradeRequired) {
                throw failure
            }
            val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
            if (reported != null && reported.code in McpHelpUnavailableCodes) {
                val diagnostic = resolveUnavailableMcpDiagnosticOrNull(context, command.server, reported.code)
                if (diagnostic != null) {
                    return CliBusinessOutput.Rendered(
                        CliRenderedOutput(
                            body = diagnostic.withFinalNewline(),
                            exitCode = 1,
                            statusCode = reported.code.status,
                            resultKind = CliResultKind.Raw,
                        ),
                    )
                }
            }
            throw failure
        }

        if (tools.isEmpty()) {
            return CliBusinessOutput.Rendered(
                CliRenderedOutput(
                    body = "MCP server ${CliContract.formatCliArg(command.server)} is connected but publishes no tools.\n",
                    exitCode = 1,
                    resultKind = CliResultKind.Raw,
                ),
            )
        }

        val toolName = command.tool
        val text = if (toolName == null) {
            CliContract.renderDynamicMcpServerHelp(
                server = command.server,
                summary = tools.first().serverInstructions.ifBlank {
                    "MCP tools on ${CliContract.formatCliArg(command.server)}."
                },
                tools = tools.map { DynamicMcpTool(it.toolName, it.description) },
            )
        } else {
            val tool = tools.firstOrNull { it.toolName == toolName }
                ?: throw CliBusinessUsageException(
                    "Unknown tool '$toolName' on MCP server ${CliContract.formatCliArg(command.server)}.",
                )
            CliContract.renderDynamicMcpToolHelp(
                server = command.server,
                tool = DynamicMcpTool(
                    name = tool.toolName,
                    summary = tool.description,
                    inputSchemaJson = CliJson.encodeToString(McpCatalogSchemaSerializer, tool.inputSchema),
                ),
                options = CliParseOptions(allowStdin = true),
            )
        }
        return CliBusinessOutput.Rendered(
            CliRenderedOutput(
                body = text.withFinalNewline(),
                exitCode = 0,
                resultKind = CliResultKind.Raw,
            ),
        )
    }

    override suspend fun execute(
        context: CliBusinessLeafContext,
        command: CliCommand.DynamicMcp,
        arguments: CliArguments,
    ): CliBusinessOutput {
        ensureDynamicMcpCandidate(command.server)
        val toolName = command.tool ?: return help(context, command)
        if (toolName.isBlank()) {
            throw CliBusinessUsageException(
                "Unknown tool '$toolName' on MCP server ${CliContract.formatCliArg(command.server)}.",
            )
        }
        val outputEnv = arguments.option("--env")?.also { selector ->
            if (selector.isBlank()) {
                throw CliBusinessUsageException("An environment selector must not be blank.")
            }
        }

        // Reuse validated text-slot / --stdin preflight contract; never pre-fetch MCP help on real calls.
        val resolved = context.resolveDynamicMcpJsonSlot(arguments)
        var inlineArguments: JsonObject? = null
        var argumentsFile: RemoteFileRef? = null
        when (val slot = resolved.slot) {
            CliResolvedTextSlot.Absent -> Unit
            is CliResolvedTextSlot.InlineText -> {
                val parsed = try {
                    Json.parseToJsonElement(slot.text)
                } catch (_: IllegalArgumentException) {
                    throw CliBusinessUsageException("Expected valid JSON input.")
                }
                inlineArguments = parsed as? JsonObject
                    ?: throw CliBusinessUsageException("Tool arguments must be a JSON object.")
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                if (slot.rawPath.isBlank() || '\u0000' in slot.rawPath) {
                    throw CliBusinessUsageException("A file path must not be blank or contain NUL.")
                }
                argumentsFile = context.remoteFileRef(slot.rawPath)
            }
        }

        val request = CallMcpToolRequest(
            serverName = command.server,
            toolName = toolName,
            arguments = inlineArguments,
            argumentsFile = argumentsFile,
            outputEnvironmentName = outputEnv,
            callerHint = context.callerHintOrNull,
        )

        val result = try {
            context.global.callMcpTool(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BusinessCallException) {
            if (failure.isInitialUpgradeRequiredNotApplied() && context.canReenterOnUpgradeRequired) {
                throw failure
            }
            val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
            if (reported != null && (reported.effect == null || reported.effect == BusinessEffect.NotApplied)) {
                when (reported.code) {
                    BusinessErrorCode.MCP_TOOL_NOT_FOUND -> throw CliBusinessUsageException(
                        "Unknown tool '$toolName' on MCP server ${CliContract.formatCliArg(command.server)}.",
                    )
                    BusinessErrorCode.MCP_SERVER_NOT_FOUND,
                    BusinessErrorCode.MCP_SERVER_DISABLED,
                    -> {
                        val diagnostic = resolveUnavailableMcpDiagnosticOrNull(context, command.server, reported.code)
                        if (diagnostic != null) {
                            return CliBusinessOutput.Rendered(
                                CliRenderedOutput(
                                    body = diagnostic.withFinalNewline(),
                                    exitCode = 1,
                                    statusCode = reported.code.status,
                                    resultKind = CliResultKind.Raw,
                                ),
                            )
                        }
                    }
                    BusinessErrorCode.TARGET_REJECTED -> if (reported.effect == BusinessEffect.NotApplied) {
                        val targetDetail = decodeTargetRejectionDetail(reported)
                        val reason = targetDetail?.reason?.takeIf { it in McpServerUnavailableTargetReasons }
                        if (reason != null) {
                            val diagnostic = resolveUnavailableMcpDiagnosticForReasonOrNull(
                                context = context,
                                serverName = command.server,
                                reason = reason,
                            ) ?: formatUnavailableMcpTargetReasonDiagnostic(
                                serverName = command.server,
                                reason = reason,
                                mcpConnectTimeout = DefaultMcpConnectTimeout,
                            )
                            return CliBusinessOutput.Rendered(
                                CliRenderedOutput(
                                    body = diagnostic.withFinalNewline(),
                                    exitCode = 1,
                                    statusCode = reported.code.status,
                                    resultKind = CliResultKind.Raw,
                                ),
                            )
                        }
                    }
                    else -> Unit
                }
            }
            throw failure
        }

        return CliBusinessOutput.Rendered(cliJsonOutput(CallToolResult.serializer(), result))
    }
}

private fun ensureDynamicMcpCandidate(serverName: String) {
    if (!CliContract.isDynamicCandidate(serverName)) {
        throw CliBusinessUsageException(
            "MCP server ${CliContract.formatCliArg(serverName)} is not a mountable dynamic CLI command.",
        )
    }
}

/**
 * Best-effort projection of the existing CLI unavailable-server diagnostic using `G30` first frame
 * without triggering OAuth refresh. Returns `null` if the catalog cannot explain the error (so
 * real backend/transport errors propagate unchanged).
 */
private suspend fun resolveUnavailableMcpDiagnosticOrNull(
    context: CliBusinessLeafContext,
    serverName: String,
    code: BusinessErrorCode,
): String? {
    val servers = try {
        context.global.getMcpServersFlow().first()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    val state = servers.firstOrNull { it.serverName == serverName }
    val contradicts = when (code) {
        BusinessErrorCode.MCP_SERVER_NOT_FOUND -> state != null
        BusinessErrorCode.MCP_SERVER_DISABLED -> state == null || state.enabled
        BusinessErrorCode.UNAVAILABLE -> state != null && state.enabled && state.connection == McpClientState.Healthy
        else -> true
    }
    if (contradicts) return null
    return formatUnavailableMcpServerDiagnostic(
        serverName = serverName,
        state = state,
        allServers = servers,
        mcpConnectTimeout = DefaultMcpConnectTimeout,
    )
}

private suspend fun resolveUnavailableMcpDiagnosticForReasonOrNull(
    context: CliBusinessLeafContext,
    serverName: String,
    reason: BusinessTargetRejectionReason,
): String? {
    val servers = try {
        context.global.getMcpServersFlow().first()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
    val state = servers.firstOrNull { it.serverName == serverName }
    val matchesReason = when (reason) {
        BusinessTargetRejectionReason.McpServerAuthRequired ->
            state != null && state.enabled && state.connection == McpClientState.AuthenticationBlocked
        BusinessTargetRejectionReason.McpServerNotReady ->
            state != null && state.enabled && (
                state.connection == null ||
                    state.connection == McpClientState.Connecting ||
                    state.connection == McpClientState.Initializing
                )
        BusinessTargetRejectionReason.McpServerEnvironmentOffline ->
            state != null && state.enabled &&
                (state.connection as? McpClientState.Failed)?.reason == McpClientFailureReason.EnvironmentOffline
        BusinessTargetRejectionReason.McpServerConnectionFailed ->
            state != null && state.enabled &&
                (state.connection as? McpClientState.Failed)?.let {
                    it.reason != McpClientFailureReason.EnvironmentOffline
                } == true
        BusinessTargetRejectionReason.McpServerClosed ->
            state != null && state.enabled && state.connection == McpClientState.Closed
        BusinessTargetRejectionReason.McpServerUnavailable ->
            state == null || !state.enabled || state.connection != McpClientState.Healthy
        else -> false
    }
    if (!matchesReason) return null
    return formatUnavailableMcpServerDiagnostic(
        serverName = serverName,
        state = state,
        allServers = servers,
        mcpConnectTimeout = DefaultMcpConnectTimeout,
    )
}

private fun formatUnavailableMcpTargetReasonDiagnostic(
    serverName: String,
    reason: BusinessTargetRejectionReason,
    mcpConnectTimeout: Duration,
): String {
    val formattedName = CliContract.formatCliArg(serverName)
    return when (reason) {
        BusinessTargetRejectionReason.McpServerAuthRequired ->
            "MCP server $formattedName requires authentication. Inspect it with:\n" +
                CliContract.formatMcpManagementCommand("status", serverName)
        BusinessTargetRejectionReason.McpServerNotReady ->
            "MCP server $formattedName did not become ready within $mcpConnectTimeout. Inspect it with:\n" +
                CliContract.formatMcpManagementCommand("status", serverName)
        BusinessTargetRejectionReason.McpServerEnvironmentOffline ->
            "MCP server $formattedName is unavailable: its target environment is offline. " +
                "Start its daemon with 'kodex daemon run' or select an online environment in backend settings."
        BusinessTargetRejectionReason.McpServerConnectionFailed ->
            "MCP server $formattedName failed to connect. Inspect or reconnect it with:\n" +
                "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
                CliContract.formatMcpManagementCommand("reconnect", serverName)
        BusinessTargetRejectionReason.McpServerClosed ->
            "MCP server $formattedName is closed and unavailable. Inspect or reconnect it with:\n" +
                "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
                CliContract.formatMcpManagementCommand("reconnect", serverName)
        else ->
            "MCP server $formattedName is unavailable. Inspect or reconnect it with:\n" +
                "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
                CliContract.formatMcpManagementCommand("reconnect", serverName)
    }
}

private fun decodeTargetRejectionDetail(error: BusinessError): BusinessRejectionDetail.Target? {
    if (error.code != BusinessErrorCode.TARGET_REJECTED) return null
    val raw = error.details?.toString() ?: return null
    return try {
        BusinessJson.decode(BusinessRejectionDetail.serializer(), raw) as? BusinessRejectionDetail.Target
    } catch (_: Exception) {
        null
    }
}

private fun formatUnavailableMcpServerDiagnostic(
    serverName: String,
    state: McpManagedServerState?,
    allServers: List<McpManagedServerState>,
    mcpConnectTimeout: Duration,
): String {
    val formattedName = CliContract.formatCliArg(serverName)
    if (state == null) {
        val available = allServers.map { it.serverName }.filter(CliContract::isDynamicCandidate)
        return if (available.isNotEmpty()) {
            "MCP server $formattedName is not configured. Mountable MCP servers: " +
                "${available.joinToString(", ", transform = CliContract::formatCliArg)}. " +
                "Run 'kodex mcp list' or 'kodex --help' for available commands."
        } else {
            "MCP server $formattedName is not configured. No mountable MCP servers are available as CLI commands; " +
                "run 'kodex mcp list' to inspect configured servers or 'kodex --help' for built-in commands."
        }
    }
    fun writeCommand(action: String) = CliContract.formatMcpManagementCommand(
        if (state.owner is ResourceOwner.Tenant) "$action --scope tenant" else action,
        serverName,
    )
    if (!state.enabled) {
        return "MCP server $formattedName is disabled. Enable it with:\n" +
            writeCommand("enable")
    }
    return when (val connection = state.connection) {
        McpClientState.AuthenticationBlocked ->
            "MCP server $formattedName requires authentication (${state.authentication.describeForCli()}). Inspect it with:\n" +
                CliContract.formatMcpManagementCommand("status", serverName)
        null, McpClientState.Connecting, McpClientState.Initializing -> {
            val status = if (connection == McpClientState.Initializing) {
                "still initializing on ${state.stdioTargetForCli()}"
            } else {
                "still connecting"
            }
            "MCP server $formattedName is $status and did not become ready within $mcpConnectTimeout. Inspect it with:\n" +
                CliContract.formatMcpManagementCommand("status", serverName)
        }
        is McpClientState.Failed -> when (connection.reason) {
            McpClientFailureReason.EnvironmentOffline ->
                "MCP server $formattedName is unavailable: ${state.stdioTargetForCli()} is offline. " +
                    "Start its daemon with 'kodex daemon run' or select an online environment in backend settings."
            else ->
                "MCP server $formattedName failed to connect (${connection.reason}). Inspect or reconnect it with:\n" +
                    "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
                    writeCommand("reconnect")
        }
        McpClientState.Closed ->
            "MCP server $formattedName is closed and unavailable. Inspect or reconnect it with:\n" +
                "${CliContract.formatMcpManagementCommand("status", serverName)}\n" +
                writeCommand("reconnect")
        McpClientState.Healthy ->
            "MCP server $formattedName is connected but publishes no tools."
    }
}

private fun McpManagedServerState.stdioTargetForCli(): String =
    stdioEnvironmentId?.let { "stdio environment '$it'" } ?: "the target environment"

private fun McpAuthenticationState.describeForCli(): String = when (this) {
    McpAuthenticationState.NotConfigured -> "not configured"
    McpAuthenticationState.LoginRequired -> "login required"
    McpAuthenticationState.ReauthorizationRequired -> "reauthorization required"
    McpAuthenticationState.Authorizing -> "authorizing"
    McpAuthenticationState.Authorized -> "authorized"
    McpAuthenticationState.Refreshing -> "refreshing"
    is McpAuthenticationState.Failed -> "failed: $message"
}

private fun renderMcpManagedStateSuccess(state: McpManagedServerState): CliRenderedOutput {
    val owner = state.owner.cliOwner()
    val sanitized = state.copy(editGeneration = null)
    return cliOperationSuccessOutput(
        CliJson.encodeToJsonElement(McpManagedServerState.serializer(), sanitized).withCliOwner(owner),
    )
}

private fun CliArguments.mcpServerNameOperand(): String =
    positionals.single().also {
        if (it.isBlank()) throw CliBusinessUsageException("An MCP server name must not be blank.")
    }

private fun CliArguments.requiredMcpWriteScope(): ResourceScope =
    checkNotNull(writeScopeOrNull) { "Missing validated write scope." }

private fun CliArguments.requireParsedTargetScope(): ResourceScope =
    (parsed as? ParsedStaticArgs.TargetScope)?.value
        ?: error("Unexpected parsed arguments ${parsed::class.simpleName} for TargetScope.")

private fun parseMcpHeaders(entries: List<String>): Map<String, McpSecretDraft> = buildMap {
    for (entry in entries) {
        val eq = entry.indexOf('=')
        if (eq <= 0) {
            throw CliBusinessUsageException("Invalid --header format: expected NAME=VALUE with a non-blank header name.")
        }
        val name = entry.substring(0, eq).trim()
        if (name.isEmpty()) {
            throw CliBusinessUsageException("Invalid --header format: header name must not be blank.")
        }
        if (name in this) {
            throw CliBusinessUsageException("Duplicate HTTP header name '$name'.")
        }
        put(name, McpSecretDraft.Replace(entry.substring(eq + 1)))
    }
}

private fun CliArguments.mcpHttpDraft(
    url: String,
    headers: Map<String, McpSecretDraft>,
    oauth: McpOAuthDraft?,
): McpServerDraft.StreamableHttp = McpServerDraft.StreamableHttp(
    serverName = positionals.single(),
    enabled = !flag("--disabled"),
    description = option("--description") ?: "",
    configuration = McpStreamableHttpDraft(url = url, headers = headers, oauth = oauth),
)

private suspend fun submitNewMcpServer(
    draft: McpServerDraft,
    scope: ResourceScope,
    save: suspend (SaveMcpServerRequest) -> Unit,
): String {
    val name = try {
        draft.validatedName()
    } catch (invalid: IllegalArgumentException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid MCP server name.")
    }
    try {
        draft.toConfiguration(existing = null, preserveOAuth = false)
    } catch (invalid: IllegalArgumentException) {
        throw CliBusinessUsageException(invalid.message ?: "Invalid MCP server configuration.")
    }
    save(SaveMcpServerRequest(draft = draft, scope = scope))
    return name
}

private fun BusinessCallException.isInitialUpgradeRequiredNotApplied(): Boolean {
    val reported = (failure as? BusinessCallFailure.Reported)?.error ?: return false
    if (reported.code != BusinessErrorCode.UPGRADE_REQUIRED) return false
    return reported.effect == null || reported.effect == BusinessEffect.NotApplied
}

private fun BusinessError.detailsStringField(name: String): String? {
    val obj = details as? JsonObject ?: return null
    val primitive = obj[name] as? JsonPrimitive ?: return null
    return primitive.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
}
