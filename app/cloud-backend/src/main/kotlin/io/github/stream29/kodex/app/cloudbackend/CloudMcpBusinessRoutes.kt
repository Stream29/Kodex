@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.mcp.backend.McpLogin
import io.github.stream29.kodex.mcp.cloud.McpServerRef
import io.github.stream29.kodex.mcp.cloud.RemoteMcpService
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.McpServerExpectation
import io.github.stream29.kodex.rpc.models.McpServerMutationReceipt
import io.github.stream29.kodex.rpc.models.McpServerMutationTarget
import io.github.stream29.kodex.rpc.models.McpServerTarget
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun PostgresMcpServerStore.requireServer(
    caller: UserContext, owner: ResourceOwner, name: String,
): McpServerRef = reference(caller, name)?.takeIf { it.owner == owner }
    ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)

internal fun PostgresMcpServerStore.requireServer(
    caller: UserContext, owner: ResourceOwner, target: McpServerTarget,
): McpServerRef = requireServer(caller, owner, target.serverName).takeIf { it.serverId == target.serverId }
    ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)

internal fun McpServerExpectation.toServerRef(owner: ResourceOwner): McpServerRef =
    McpServerRef(serverId = target.serverId, owner = owner, name = target.serverName, generation = generation)

internal fun CloudBusinessRoutes.registerMcpDomains(
    admission: CloudAdmission,
    store: PostgresMcpServerStore,
    mcp: McpBackendManager,
    login: McpLogin,
    oauth: ProviderOAuth,
    refreshMcpAuthorizing: suspend () -> Unit = {},
) {
    // G30: discovery / live stream must not trigger OAuth authorization refresh.
    stream(G.getMcpServersFlow) { _, _ -> admission.read { store.servers(identity.user, mcp, includeEditGeneration = true) } }
    // G139: unary read reuses the existing read-only OAuth progress refresh without adding a write RPC.
    unary(G.listMcpServers) { _, _ ->
        admission.read {
            refreshMcpAuthorizing()
            store.servers(identity.user, mcp, includeEditGeneration = true).first()
        }
    }
    unary(G.saveMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        admission.run {
            val expected = b.expected?.toServerRef(owner)
            try {
                val invalid = if (b.draft is McpServerDraft.Stdio) BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
                    else BusinessErrorCode.INVALID_REQUEST
                settingsOutcome(invalid) {
                    store.save(user, owner, b.draft, expected)
                }
            } catch (failure: BusinessRejected) {
                if (failure.code != BusinessErrorCode.INVALID_SETTINGS) throw failure
                rejectBusiness(BusinessErrorCode.RESOURCE_NAME_CONFLICT)
            }
        }
    }
    unary(G.deleteMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        admission.run {
            settingsOutcome {
                when (val target = b.target) {
                    is McpServerMutationTarget.Selected -> store.delete(user, store.requireServer(user, owner, target.target))
                    is McpServerMutationTarget.ByName -> store.delete(user, owner, target.serverName)
                }
            }
        }
    }
    unary(G.setMcpServerEnabled) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        admission.run {
            val saved = settingsOutcome {
                when (val target = b.target) {
                    is McpServerMutationTarget.Selected ->
                        store.setEnabled(user, store.requireServer(user, owner, target.target), b.enabled)
                    is McpServerMutationTarget.ByName ->
                        store.setEnabled(user, owner, target.serverName, b.enabled)
                }
            }
            if (!b.returnState) return@run McpServerMutationReceipt()
            val confirmed = confirmMcpStateAfterWrite(
                store = store,
                mcp = mcp,
                user = user,
                serverId = saved.serverId,
                expectedEnabled = b.enabled,
            )
            McpServerMutationReceipt(state = confirmed)
        }
    }
    unary(G.loginMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        store.requireServer(user, owner, b.serverName)
        oauthOutcome { oauth.startAttempt(user, owner, OAuthTarget.Mcp(b.serverName)) }
    }
    unary(G.reconnectMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        globalOutcome {
            admission.run {
                val targetRef = when (val target = b.target) {
                    is McpServerMutationTarget.Selected -> store.requireServer(user, owner, target.target)
                    is McpServerMutationTarget.ByName ->
                        store.resolveWriteTarget(user, owner, target.serverName, rejectForbiddenScope = true)
                }
                store.reconnect(user, targetRef, mcp)
                if (!b.returnState) return@run McpServerMutationReceipt()
                val confirmed = confirmMcpStateAfterWrite(
                    store = store,
                    mcp = mcp,
                    user = user,
                    serverId = targetRef.serverId,
                    expectedEnabled = null,
                )
                McpServerMutationReceipt(state = confirmed)
            }
        }
    }
    unary(G.logoutMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        globalOutcome { admission.run { store.logout(user, owner, b.serverName, login) } }
    }
}

/**
 * Registers dynamic MCP tool inspection (`G161`) and execution (`G162`) routes onto [CloudBusinessRoutes].
 *
 * `G162` is a `POST + Snapshot + NeverReplay` write-wait route (`SX`) served through
 * `CloudBusinessRoutes.unary` -> `serveWriteWait`: resolves target server/tool before reading
 * `argumentsFile`, enforces image payload budgets, saves inline images with pre-write credential
 * and visibility re-verification, and never retries after dispatch or save failure.
 */
internal fun CloudBusinessRoutes.registerMcpToolDomains(
    admission: CloudAdmission,
    store: PostgresMcpServerStore,
    mcp: McpBackendManager,
    remote: RemoteMcpService,
    database: PostgresDatabase,
    repository: PostgresKodexSessionRepository,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    connectStore: EnvironmentInventory,
    remoteFiles: CloudCliRemoteFileGateway? = null,
    refreshMcpAuthorizing: suspend () -> Unit = {},
    mcpConnectTimeout: Duration = 15.seconds,
) {
    val fileGateway = remoteFiles ?: CloudCliRemoteFileGateway(environmentBridge, admission)

    unary(G.listMcpTools) { _, b ->
        withVerifiedAgentCaller {
            val client = resolveHealthyMcpClient(
                admission = admission,
                store = store,
                mcp = mcp,
                remote = remote,
                user = identity.user,
                serverName = b.serverName,
                refreshMcpAuthorizing = refreshMcpAuthorizing,
                mcpConnectTimeout = mcpConnectTimeout,
                rejectUnavailableAsTargetRejected = false,
            )
            client.listTools().map { tool ->
                McpCatalogTool(
                    serverName = tool.serverName,
                    serverInstructions = tool.serverInstructions,
                    toolName = tool.toolName,
                    description = tool.description,
                    inputSchema = tool.inputSchema,
                    outputSchema = tool.outputSchema,
                )
            }
        }
    }

    unary(G.callMcpTool) { _, b ->
        withVerifiedAgentCaller {
            // Resolve target server and tool before opening any remote argumentsFile.
            // G162 runs only after exclusive nonce admission and before any external dispatch;
            // proven pre-dispatch target server unavailability reports TARGET_REJECTED (422, NotApplied).
            val client = resolveHealthyMcpClient(
                admission = admission,
                store = store,
                mcp = mcp,
                remote = remote,
                user = identity.user,
                serverName = b.serverName,
                refreshMcpAuthorizing = refreshMcpAuthorizing,
                mcpConnectTimeout = mcpConnectTimeout,
                rejectUnavailableAsTargetRejected = true,
            )
            val tool = client.listTools().firstOrNull { it.toolName == b.toolName }
                ?: rejectBusiness(
                    BusinessErrorCode.MCP_TOOL_NOT_FOUND,
                    "Unknown tool '${b.toolName}' on MCP server '${b.serverName}'.",
                )

            val inlineArguments = b.arguments
            val argumentsFile = b.argumentsFile
            val parsedArguments = when {
                inlineArguments != null -> inlineArguments
                argumentsFile != null -> {
                    val rawJson = fileGateway.readText(this, argumentsFile, field = "argumentsFile")
                    parseMcpToolArgumentsObject(rawJson)
                }
                else -> JsonObject(emptyMap())
            }

            val rawResult = try {
                globalOutcome {
                    admission.run(cancelWithCaller = true) {
                        val raw = tool.call(parsedArguments)
                        raw.validateImagePayloadBudget()
                        raw
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: BusinessRejected) {
                throw rejected
            } catch (failure: Exception) {
                rejectBusinessOutcome(
                    code = BusinessErrorCode.PROVIDER_FAILED,
                    effect = BusinessEffect.Unknown,
                    phase = "call_tool",
                    knownIds = mapOf("server_name" to b.serverName, "tool_name" to b.toolName),
                    message = "MCP tool '${b.toolName}' on '${b.serverName}' failed after dispatch.",
                    cause = failure,
                )
            }

            rewriteMcpToolImages(
                call = this,
                database = database,
                repository = repository,
                connectStore = connectStore,
                gateway = fileGateway,
                serverName = b.serverName,
                outputEnvironmentName = b.outputEnvironmentName,
                targetAgent = resolveCallerHint(b.callerHint).agentId,
                result = rawResult,
            )
        }
    }
}

private suspend fun confirmMcpStateAfterWrite(
    store: PostgresMcpServerStore,
    mcp: McpBackendManager,
    user: UserContext,
    serverId: String,
    expectedEnabled: Boolean?,
): McpManagedServerState {
    val snapshot = try {
        store.servers(user, mcp, includeEditGeneration = true).first()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        rejectBusinessOutcome(
            code = BusinessErrorCode.UNAVAILABLE,
            effect = BusinessEffect.Accepted,
            phase = "confirm_state",
            knownIds = mapOf("server_id" to serverId),
            message = "The MCP request for server $serverId was accepted, but confirming the current status failed.",
            cause = failure,
        )
    }
    return snapshot.singleOrNull { state ->
        state.serverId == serverId && (expectedEnabled == null || state.enabled == expectedEnabled)
    } ?: rejectBusinessOutcome(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.Accepted,
        phase = "confirm_state",
        knownIds = mapOf("server_id" to serverId),
        message = buildString {
            append("The MCP request for server $serverId")
            if (expectedEnabled != null) append(" (enabled=$expectedEnabled)")
            append(" was accepted, but the current status did not confirm that server state. ")
            append("Check `kodex mcp list` before making another change.")
        },
    )
}

private suspend fun resolveHealthyMcpClient(
    admission: CloudAdmission,
    store: PostgresMcpServerStore,
    mcp: McpBackendManager,
    remote: RemoteMcpService,
    user: UserContext,
    serverName: String,
    refreshMcpAuthorizing: suspend () -> Unit,
    mcpConnectTimeout: Duration,
    rejectUnavailableAsTargetRejected: Boolean,
): McpClient {
    var servers = admission.read { store.servers(user, mcp, includeEditGeneration = false).first() }
    var state = servers.firstOrNull { it.serverName == serverName }
    var waitStartedAt: TimeMark? = null
    var refreshed = false

    while (true) {
        if (state.isStartingMcpServer()) {
            val remaining = waitStartedAt?.let { mcpConnectTimeout - it.elapsedNow() } ?: run {
                waitStartedAt = TimeSource.Monotonic.markNow()
                mcpConnectTimeout
            }
            if (remaining > Duration.ZERO) {
                withTimeoutOrNull(remaining) {
                    admission.read { store.servers(user, mcp, includeEditGeneration = false) }.firstOrNull { snapshot ->
                        servers = snapshot
                        state = snapshot.firstOrNull { it.serverName == serverName }
                        !state.isStartingMcpServer()
                    }
                }
            }
        }
        if (!refreshed && state.isAuthenticationBlockedMcpServer()) {
            refreshed = true
            admission.read {
                refreshMcpAuthorizing()
                servers = store.servers(user, mcp, includeEditGeneration = false).first()
            }
            state = servers.firstOrNull { it.serverName == serverName }
            continue
        }
        break
    }

    val resolved = state ?: rejectBusiness(
        BusinessErrorCode.MCP_SERVER_NOT_FOUND,
        "MCP server '$serverName' is not configured.",
    )
    if (!resolved.enabled) {
        rejectBusiness(
            BusinessErrorCode.MCP_SERVER_DISABLED,
            "MCP server '$serverName' is disabled.",
        )
    }
    if (resolved.connection != McpClientState.Healthy) {
        if (rejectUnavailableAsTargetRejected) {
            rejectBusinessTarget(
                reason = unavailableMcpTargetRejectionReason(resolved),
                phase = "resolve_mcp_server",
            )
        }
        rejectBusiness(
            BusinessErrorCode.UNAVAILABLE,
            describeUnavailableMcpServer(serverName, resolved, mcpConnectTimeout),
        )
    }
    return admission.read { store.clients(user, remote)[serverName] }
        ?: if (rejectUnavailableAsTargetRejected) {
            rejectBusinessTarget(
                reason = BusinessTargetRejectionReason.McpServerUnavailable,
                phase = "resolve_mcp_server",
            )
        } else {
            rejectBusiness(
                BusinessErrorCode.UNAVAILABLE,
                "MCP server '$serverName' is unavailable.",
            )
        }
}

private fun parseMcpToolArgumentsObject(rawJson: String): JsonObject {
    val parsed = try {
        CliToolStrictJson.parseToJsonElement(rawJson)
    } catch (failure: SerializationException) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidJsonPayload,
            field = "argumentsFile",
            phase = "parse_arguments",
            cause = failure,
        )
    } catch (failure: IllegalArgumentException) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidJsonPayload,
            field = "argumentsFile",
            phase = "parse_arguments",
            cause = failure,
        )
    }
    return parsed as? JsonObject ?: rejectBusinessInput(
        BusinessInputRejectionReason.InvalidJsonObject,
        field = "argumentsFile",
        phase = "parse_arguments",
    )
}

private suspend fun rewriteMcpToolImages(
    call: CloudBusinessCall,
    database: PostgresDatabase,
    repository: PostgresKodexSessionRepository,
    connectStore: EnvironmentInventory,
    gateway: CloudCliRemoteFileGateway,
    serverName: String,
    outputEnvironmentName: String?,
    targetAgent: AgentId?,
    result: CallToolResult,
): CallToolResult {
    if (result.content.none { (it as? JsonObject)?.jsonString("type") == "image" }) return result
    val target = gateway.resolveMediaTargetAfterTool(
        call = call,
        database = database,
        repository = repository,
        connectStore = connectStore,
        outputEnvironmentName = outputEnvironmentName,
        targetAgent = targetAgent,
        effectOnFailure = BusinessEffect.Accepted,
    )
    val safeServer = serverName
        .map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_' }
        .joinToString("")
    var savedCount = 0
    val rewritten = result.content.map { item ->
        val image = (item as? JsonObject)?.takeIf { it.jsonString("type") == "image" } ?: return@map item
        val failureEffect = if (savedCount > 0) BusinessEffect.Partial else BusinessEffect.Accepted
        val mimeType = image.jsonString("mimeType") ?: image.jsonString("mime_type") ?: "application/octet-stream"
        val bytes = image.jsonString("data")?.let { decodeMcpMediaBase64(it.substringAfter(";base64,", it)) }
            ?: rejectBusinessOutcome(
                code = BusinessErrorCode.PROVIDER_FAILED,
                effect = failureEffect,
                phase = "save_media",
                message = "MCP server returned an invalid or oversized inline image.",
            )
        val extension = when (mimeType.lowercase()) {
            "image/png" -> "png"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/bmp" -> "bmp"
            "image/svg+xml" -> "svg"
            "image/avif" -> "avif"
            else -> "bin"
        }
        val path = gateway.saveMediaAfterTool(
            call = call,
            target = target,
            homeRelativePath = "media/mcp/$safeServer/${Uuid.random()}.$extension",
            bytes = bytes,
            effectOnFailure = failureEffect,
        )
        savedCount++
        buildJsonObject {
            put("type", "image_file")
            put("mimeType", mimeType)
            put("path", path)
        }
    }
    return result.copy(content = rewritten)
}

private fun McpManagedServerState?.isStartingMcpServer(): Boolean =
    this != null && enabled &&
        (connection == null || connection == McpClientState.Initializing || connection == McpClientState.Connecting)

private fun McpManagedServerState?.isAuthenticationBlockedMcpServer(): Boolean =
    this != null && enabled && connection == McpClientState.AuthenticationBlocked

private fun unavailableMcpTargetRejectionReason(
    state: McpManagedServerState,
): BusinessTargetRejectionReason = when (val connection = state.connection) {
    McpClientState.AuthenticationBlocked -> BusinessTargetRejectionReason.McpServerAuthRequired
    null, McpClientState.Connecting, McpClientState.Initializing ->
        BusinessTargetRejectionReason.McpServerNotReady
    is McpClientState.Failed -> when (connection.reason) {
        McpClientFailureReason.EnvironmentOffline ->
            BusinessTargetRejectionReason.McpServerEnvironmentOffline
        else -> BusinessTargetRejectionReason.McpServerConnectionFailed
    }
    McpClientState.Closed -> BusinessTargetRejectionReason.McpServerClosed
    McpClientState.Healthy -> BusinessTargetRejectionReason.McpServerUnavailable
}

private fun describeUnavailableMcpServer(
    serverName: String,
    state: McpManagedServerState,
    connectTimeout: Duration,
): String = when (val connection = state.connection) {
    McpClientState.AuthenticationBlocked -> {
        val authStatus = when (val auth = state.authentication) {
            McpAuthenticationState.NotConfigured -> "not configured"
            McpAuthenticationState.LoginRequired -> "login required"
            McpAuthenticationState.ReauthorizationRequired -> "reauthorization required"
            McpAuthenticationState.Authorizing -> "authorizing"
            McpAuthenticationState.Authorized -> "authorized"
            McpAuthenticationState.Refreshing -> "refreshing"
            is McpAuthenticationState.Failed -> "failed: ${auth.message}"
        }
        "MCP server '$serverName' requires authentication ($authStatus)."
    }
    null, McpClientState.Connecting, McpClientState.Initializing ->
        "MCP server '$serverName' did not become ready within $connectTimeout."
    is McpClientState.Failed -> when (connection.reason) {
        McpClientFailureReason.EnvironmentOffline ->
            "MCP server '$serverName' is unavailable because its target environment is offline."
        else ->
            "MCP server '$serverName' failed to connect (${connection.reason})."
    }
    McpClientState.Closed -> "MCP server '$serverName' is closed and unavailable."
    McpClientState.Healthy -> "MCP server '$serverName' is unavailable."
}

private fun JsonObject.jsonString(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
