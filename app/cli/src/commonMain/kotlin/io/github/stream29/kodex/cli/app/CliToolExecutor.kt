@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.wireKind
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.AgentControlStopResult
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.QualifiedCwd
import io.github.stream29.kodex.env.workspace.isCwdEnvironmentName
import io.github.stream29.kodex.env.workspace.matchCwdEnvironment
import io.github.stream29.kodex.env.workspace.parseQualifiedCwd
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.openai.resolvedAutoCompactionTokenLimit
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.GeneratedImageArtifact
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlInputBytes
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.models.ReferencedImageInput
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnStage
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.KodexAgentIdEnvironmentVariable
import io.github.stream29.kodex.tool.unifiedexec.KodexHomeEnvironmentVariable
import io.github.stream29.kodex.tool.unifiedexec.KodexInvocationIdEnvironmentVariable
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
internal data class CliEnvironmentTerminalKillOutput(
    val ref: EnvironmentTerminalRef,
    val terminated: Boolean,
)

@Serializable
internal data class CliScheduleDeleteOutput(
    @SerialName("schedule_id")
    val scheduleId: Long,
    val deleted: Boolean,
)

@Serializable
internal data class CliMcpServerSummary(
    val state: McpManagedServerState,
    @SerialName("reserved_name_conflict")
    val reservedNameConflict: Boolean = false,
)

@Serializable
internal data class CliMcpServerDetail(
    val state: McpManagedServerState,
    @SerialName("reserved_name_conflict")
    val reservedNameConflict: Boolean = false,
    val tools: List<McpCatalogTool> = emptyList(),
)

internal val DefaultCliMcpConnectTimeout: Duration = 30.seconds

private sealed interface DynamicMcpResolution {
    data class Available(val domains: List<McpServerDomainCommand>) : DynamicMcpResolution
    data class Unavailable(val diagnostic: String) : DynamicMcpResolution
}

/**
 * Dispatches [arguments] with at most one lexical RPC connection across dynamic MCP domain
 * discovery and leaf tool command execution, without background jobs or deferred handles.
 */
internal suspend fun dispatchCliWithToolRpc(
    arguments: List<String>,
    output: (message: String, error: Boolean) -> Unit,
    env: (String) -> String? = ::environmentVariable,
    resolveBackend: suspend (CliBackendTarget?) -> CloudBackendConfig = { target ->
        resolveCloudBackendConfig(target, env)
    },
    mcpConnectTimeout: Duration = DefaultCliMcpConnectTimeout,
    openServices: suspend (CloudBackendConfig, suspend (FrontendBusiness) -> Int) -> Int =
        { config, use ->
            withCloudNativeBusinessClient(config.backendUrl, config.token) { http ->
                val oauth = httpOAuthAttemptBusiness(http)
                use(
                    object : FrontendBusiness {
                        override val global: GlobalBusiness = httpGlobalBusiness(http, oauth)
                        override val agent: AgentBusiness = httpAgentBusiness(http, httpAgentPreview(http))
                    },
                )
            }
        },
    executeTool: (suspend (KodexToolLeafCommand, FrontendBusiness) -> Int)? = null,
    executeLeaf: suspend (
        command: KodexLeafCommand,
        invokeTool: suspend (KodexToolLeafCommand) -> Int,
    ) -> Int,
): Int {
    suspend fun executeWithBackend(command: KodexToolLeafCommand, services: FrontendBusiness, backendUrl: String): Int =
        executeTool?.invoke(command, services) ?: executeCliToolCommand(
            command, services, env = env, writeStdout = { output(it, false) }, backendUrl = backendUrl,
            writeStderr = { output(it, true) },
        )

    var preopened: Triple<CliBackendTarget?, FrontendBusiness, String>? = null
    return dispatchCliWithEnvironment(
        arguments = arguments,
        output = output,
        env = env,
        withMcpDomains = { target, block ->
            val serverName = checkNotNull(arguments.firstOrNull()) {
                "Dynamic MCP dispatch requires a target server name."
            }
            var enteredBlock = false
            try {
                val config = resolveBackend(target)
                openServices(config) { services ->
                    when (val resolution = resolveDynamicMcpDomains(services, serverName, mcpConnectTimeout)) {
                        is DynamicMcpResolution.Available -> {
                            enteredBlock = true
                            preopened = Triple(target, services, config.backendUrl)
                            try {
                                block(resolution.domains)
                            } finally {
                                preopened = null
                            }
                        }
                        is DynamicMcpResolution.Unavailable -> {
                            output("Unable to run Kodex: ${resolution.diagnostic}", true)
                            1
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (failure is Error || enteredBlock) throw failure
                currentCoroutineContext().ensureActive()
                output("Unable to run Kodex: ${failure.message ?: "operation failed"}", true)
                1
            }
        },
        execute = { leaf ->
            executeLeaf(leaf) invokeTool@{ toolLeaf ->
                val target = toolLeaf.backend.resolve()
                val current = preopened
                if (current != null && current.first == target) {
                    executeWithBackend(toolLeaf, current.second, current.third)
                } else {
                    var entered = false
                    var exitCode: Int? = null
                    try {
                        val config = resolveBackend(target)
                        openServices(config) { services ->
                            entered = true
                            executeWithBackend(toolLeaf, services, config.backendUrl).also { exitCode = it }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        if (toolLeaf !is SessionAgentOperation && toolLeaf !is AgentSqlCommand) throw failure
                        if (failure is Error) throw failure
                        currentCoroutineContext().ensureActive()
                        exitCode?.let { return@invokeTool it } // A known reply survives connection teardown failure.
                        if (entered) throw failure
                        val reason = when (failure) {
                            is MissingCloudBackendConfigurationException, is BusinessCallException -> failure.message
                            else -> null
                        } ?: "Could not connect to the selected backend."
                        if (toolLeaf is AgentSqlCommand) return@invokeTool writeAgentSqlError(
                            AgentSqlError.UNAVAILABLE, reason,
                        ) { output(it, false) }
                        writeOperationFailure("connection_failed", reason,
                            "connect", CliOperationOutcome.Failed,
                            (toolLeaf as? ExplicitAgentOperation)?.agentId ?: (toolLeaf as? AgentCompleteCommand)?.agentId
                                ?: (toolLeaf as? AskAnswerCommand)?.agentId,
                            (toolLeaf as? ExplicitSessionOperation)?.rootAgentId, write = { output(it, false) })
                    }
                }
            }
        },
    )
}

private suspend fun resolveDynamicMcpDomains(
    services: FrontendBusiness,
    serverName: String,
    mcpConnectTimeout: Duration,
): DynamicMcpResolution {
    var servers = services.global.getMcpServers()
    var state = servers.firstOrNull { it.serverName == serverName }
    if (state.isStarting()) {
        withTimeoutOrNull(mcpConnectTimeout) {
            services.global.getMcpServersFlow().firstOrNull { snapshot ->
                servers = snapshot
                state = snapshot.firstOrNull { it.serverName == serverName }
                !state.isStarting()
            }
        }
    }

    // A previous catalog can stay published during reconnect or failure; only mount a healthy server.
    if (state?.let { it.enabled && it.connection == McpClientState.Healthy } == true) {
        val tools = services.global.listMcpTools().filter { it.serverName == serverName }
        if (tools.isNotEmpty()) {
            return DynamicMcpResolution.Available(
                listOf(McpServerDomainCommand(serverName, tools.first().serverInstructions, tools)),
            )
        }
    }

    return DynamicMcpResolution.Unavailable(
        formatUnavailableMcpServerDiagnostic(serverName, state, servers, mcpConnectTimeout),
    )
}

private fun McpManagedServerState?.isStarting(): Boolean =
    this != null && enabled &&
        (connection == null || connection == McpClientState.Initializing || connection == McpClientState.Connecting)

private fun McpManagedServerState.stdioTargetForCli(): String =
    stdioEnvironmentId?.let { "stdio environment '$it'" } ?: "the target environment"

private fun formatUnavailableMcpServerDiagnostic(
    serverName: String,
    state: McpManagedServerState?,
    allServers: List<McpManagedServerState>,
    mcpConnectTimeout: Duration,
): String {
    if (state == null) {
        val available = allServers.map { it.serverName }.filter { it !in ReservedMcpServerNames }.sorted()
        return if (available.isNotEmpty()) {
            "MCP server '$serverName' is not configured. Configured MCP servers: ${available.joinToString(", ")}. " +
                "Run 'kodex mcp list' or 'kodex --help' for available commands."
        } else {
            "MCP server '$serverName' is not configured (no MCP servers are configured). " +
                "Run 'kodex --help' for built-in commands."
        }
    }
    if (!state.enabled) {
        return "MCP server '$serverName' is disabled. Run 'kodex mcp enable $serverName' to enable it."
    }
    return when (val connection = state.connection) {
        McpClientState.AuthenticationBlocked ->
            "MCP server '$serverName' requires authentication (${state.authentication.describeForCli()}). " +
                "Run 'kodex mcp status $serverName' to inspect it."
        null, McpClientState.Connecting, McpClientState.Initializing -> {
            val status = if (connection == McpClientState.Initializing) {
                "still initializing on ${state.stdioTargetForCli()}"
            } else {
                "still connecting"
            }
            "MCP server '$serverName' is $status and did not become ready within $mcpConnectTimeout. " +
                "Run 'kodex mcp status $serverName' to inspect it."
        }
        is McpClientState.Failed -> when (connection.reason) {
            McpClientFailureReason.EnvironmentOffline ->
                "MCP server '$serverName' is unavailable: ${state.stdioTargetForCli()} is offline. " +
                    "Start its daemon with 'kodex daemon run' or select an online environment in backend settings."
            McpClientFailureReason.EnvironmentUnsupported ->
                "MCP server '$serverName' is unavailable: ${state.stdioTargetForCli()} does not support stdio MCP. " +
                    "Upgrade its daemon or select an environment that supports stdio MCP in backend settings."
            else ->
                "MCP server '$serverName' failed to connect (${connection.reason}). " +
                    "Run 'kodex mcp status $serverName' or 'kodex mcp reconnect $serverName'."
        }
        McpClientState.Closed ->
            "MCP server '$serverName' is closed and unavailable. " +
                "Run 'kodex mcp status $serverName' or 'kodex mcp reconnect $serverName'."
        McpClientState.Healthy ->
            "MCP server '$serverName' is connected but publishes no tools."
    }
}

private fun McpAuthenticationState.describeForCli(): String = when (this) {
    McpAuthenticationState.NotConfigured -> "not configured"
    McpAuthenticationState.LoginRequired -> "login required"
    McpAuthenticationState.ReauthorizationRequired -> "reauthorization required"
    McpAuthenticationState.Authorizing -> "authorizing"
    McpAuthenticationState.Authorized -> "authorized"
    McpAuthenticationState.Refreshing -> "refreshing"
    is McpAuthenticationState.Failed -> "failed: $message"
}

internal fun resolveTargetAgentId(
    options: AgentTargetOptions,
    env: (String) -> String? = ::environmentVariable,
): AgentId = resolveOptionalTargetAgentId(options, env)
    ?: error("Missing target Agent ID: pass --agent <id> or set $KodexAgentIdEnvironmentVariable.")

private fun resolveOptionalTargetAgentId(
    options: AgentTargetOptions,
    env: (String) -> String?,
): AgentId? {
    options.agentId?.let { return it }
    val raw = env(KodexAgentIdEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null
    return parseAgentEnvironmentId(raw)
}

private fun parseAgentEnvironmentId(raw: String): AgentId {
    val parsed = raw.toIntOrNull()
        ?: error("Invalid $KodexAgentIdEnvironmentVariable '$raw': expected a non-negative integer.")
    require(parsed >= 0) { "Invalid $KodexAgentIdEnvironmentVariable '$raw': Agent ID must be non-negative." }
    return AgentId(parsed)
}

internal fun resolveScheduleTarget(command: ScheduleTargetCommand, env: (String) -> String?): AgentId =
    resolveTargetAgentId(command.agent, env)

private fun CliScheduleTrigger.toScheduleTriggerSpec(): ScheduleTriggerSpec = when (this) {
    is CliScheduleTrigger.DelaySeconds -> ScheduleTriggerSpec.DelaySeconds(seconds)
    is CliScheduleTrigger.At -> ScheduleTriggerSpec.At(triggerAt)
    is CliScheduleTrigger.Cron -> ScheduleTriggerSpec.Cron(expression)
}

private fun McpManagedServerState.toolListSummary(): String = description.ifBlank {
    val status = if (!enabled) {
        "disabled"
    } else {
        when (val state = connection) {
            null -> "not yet connected"
            McpClientState.Initializing -> "initializing"
            McpClientState.Connecting -> "connecting"
            McpClientState.AuthenticationBlocked -> "authentication required"
            McpClientState.Healthy -> "connected"
            McpClientState.Closed -> "closed"
            is McpClientState.Failed -> when (state.reason) {
                McpClientFailureReason.EnvironmentOffline -> "environment offline"
                McpClientFailureReason.EnvironmentUnsupported -> "environment does not support stdio MCP"
                else -> "connection failed: ${state.reason}"
            }
        }
    }
    val target = stdioEnvironmentId?.let { "; ${stdioTargetForCli()}" }.orEmpty()
    "MCP server ($status$target)."
}

internal suspend fun executeCliToolCommand(
    command: KodexToolLeafCommand,
    services: FrontendBusiness,
    env: (String) -> String? = ::environmentVariable,
    readStdin: () -> String = when (command) {
        is AgentSqlCommand -> { { readCliStdinTextStrict(AgentSqlInputBytes) } }
        is SessionAgentOperation, is SettingsSetCommand, is EventAwaitCommand ->
            { { readCliStdinTextStrict() } }
        else -> ::readCliStdinText
    },
    writeStdout: (String) -> Unit = ::println,
    now: () -> Instant = Clock.System::now,
    backendUrl: String? = null,
    writeStderr: (String) -> Unit = { printCliMessage(it, true) },
    timeSource: TimeSource = TimeSource.Monotonic,
): Int {
    when (command) {
        is AcpToolCommand -> return executeAcpCommand(command, services, writeStdout)
        is TerminalSpawnCommand -> {
            val result = services.global.spawnEnvironmentTerminal(
                EnvironmentTerminalSpawnRequest(
                    environmentName = command.environmentName,
                    command = command.command,
                    cwd = command.cwd,
                    shell = command.shell,
                    yieldTimeMs = command.yieldTimeMs,
                    maxOutputTokens = command.maxOutputTokens,
                    tty = !command.noTty,
                    login = !command.noLogin,
                    ttlSeconds = command.ttlSeconds,
                ),
            )
            writeStdout(CliToolJson.encodeToString(EnvironmentTerminalOutputResult.serializer(), result))
        }
        is TerminalListCommand -> {
            val terminals = services.global.listEnvironmentTerminals(command.environmentName)
            writeStdout(CliToolJson.encodeToString(ListSerializer(EnvironmentTerminalSummary.serializer()), terminals))
        }
        is TerminalDetailsCommand -> {
            val summary = withTerminalRegistration { services.global.getEnvironmentTerminalDetails(command.ref) }
            writeStdout(CliToolJson.encodeToString(EnvironmentTerminalSummary.serializer(), summary))
        }
        is TerminalReadCommand -> {
            if (command.follow) {
                var emittedAny = false
                withTerminalRegistration {
                    services.global.followEnvironmentTerminalOutput(command.ref, command.offset).collect { chunk ->
                        val isTerminal = chunk.status != EnvironmentTerminalStatus.Running
                        if (!emittedAny || chunk.text.isNotEmpty() || isTerminal) {
                            writeStdout(CliToolJson.encodeToString(EnvironmentTerminalFollowChunk.serializer(), chunk))
                            emittedAny = true
                        }
                    }
                }
            } else {
                val slice = withTerminalRegistration {
                    services.global.readEnvironmentTerminalOutput(command.ref, command.offset, command.limit)
                }
                writeStdout(CliToolJson.encodeToString(StdoutSlice.serializer(), slice))
            }
        }
        is TerminalWriteCommand -> {
            val text = when {
                command.useStdin -> readStdin()
                command.chars != null -> command.chars!!
                else -> ""
            }
            val result = withTerminalRegistration {
                services.global.writeEnvironmentTerminal(
                    ref = command.ref,
                    request = EnvironmentTerminalWriteRequest(
                        chars = text,
                        closeInput = command.closeInput,
                        yieldTimeMs = command.yieldTimeMs,
                        maxOutputTokens = command.maxOutputTokens,
                    ),
                )
            }
            writeStdout(CliToolJson.encodeToString(EnvironmentTerminalOutputResult.serializer(), result))
        }
        is EventAwaitCommand -> {
            val request = when (val input = command.arguments) {
                is CliPayloadInput.Inline -> input.value
                CliPayloadInput.Stdin -> decodeCliAwaitEvents(readStdin())
            }
            val result = awaitCliEvents(services.global, request, now, timeSource)
            writeStdout(CliToolJson.encodeToString(AwaitEventsResult.serializer(), result))
        }
        is TerminalKillCommand -> {
            withTerminalRegistration { services.global.killEnvironmentTerminal(command.ref) }
            writeStdout(
                CliToolJson.encodeToString(
                    CliEnvironmentTerminalKillOutput.serializer(),
                    CliEnvironmentTerminalKillOutput(ref = command.ref, terminated = true),
                ),
            )
        }
        is AskCreateCommand -> {
            val agentId = resolveTargetAgentId(command.agent, env)
            val payload = command.arguments.resolve(JsonObject.serializer(), readStdin)
            val args = CliToolJson.decodeFromJsonElement(RequestUserInputArgs.serializer(), payload)
            services.agent.keepAgentAlive(agentId)
            val deliveryMode = if (command.waitForAnswer) AskUserDeliveryMode.SynchronousCli else AskUserDeliveryMode.SteerTurn
            val created = services.agent.createAskUser(agentId, args, deliveryMode = deliveryMode)
            if (command.waitForAnswer) {
                val answer = services.agent.awaitAskUserAnswer(agentId, created.askId)
                writeStdout(CliToolJson.encodeToString(RequestUserInputResponse.serializer(), answer))
            } else {
                writeStdout(CliToolJson.encodeToString(AskUserEntry.serializer(), created))
            }
        }
        is AskListCommand -> {
            val agentId = resolveTargetAgentId(command.agent, env)
            services.agent.keepAgentAlive(agentId)
            val entries = readAskUsers(services.agent, agentId)
            writeStdout(CliToolJson.encodeToString(ListSerializer(AskUserEntry.serializer()), entries))
        }
        is AskGetCommand -> {
            val agentId = resolveTargetAgentId(command.agent, env)
            services.agent.keepAgentAlive(agentId)
            val entry = readAskUsers(services.agent, agentId).firstOrNull { it.askId == command.askId }
                ?: error("Ask entry ${command.askId} not found in Agent $agentId.")
            writeStdout(CliToolJson.encodeToString(AskUserEntry.serializer(), entry))
        }
        is ScheduleCreateCommand -> {
            val triggerSpec = command.trigger.toScheduleTriggerSpec()
            val targetAgentId = resolveScheduleTarget(command, env)
            val created = withRootScheduleTarget(targetAgentId) {
                services.global.createSchedule(targetAgentId, triggerSpec, command.description)
            }
            writeStdout(CliToolJson.encodeToString(ScheduleRecord.serializer(), created))
        }
        is ScheduleListCommand -> {
            if (command.all) {
                val records = services.global.listAllSchedules()
                writeStdout(CliToolJson.encodeToString(ListSerializer(CliManagedScheduleEntry.serializer()), records.map {
                    CliManagedScheduleEntry(it.record, it.rootAgentId, it.sessionName, it.cwd, it.environmentId)
                }))
            } else {
                val targetAgentId = resolveScheduleTarget(command, env)
                val records = withRootScheduleTarget(targetAgentId) {
                    services.global.listSchedules(targetAgentId)
                }
                writeStdout(CliToolJson.encodeToString(ListSerializer(ScheduleRecord.serializer()), records))
            }
        }
        is ScheduleUpdateCommand -> {
            val updated = services.global.updateSchedule(
                command.scheduleId, command.trigger?.toScheduleTriggerSpec(), command.description,
            )
            writeStdout(CliToolJson.encodeToString(ScheduleRecord.serializer(), updated))
        }
        is ScheduleDeleteCommand -> {
            val deleted = services.global.deleteSchedule(command.scheduleId)
            if (!deleted) error("Schedule ${command.scheduleId} not found.")
            writeStdout(
                CliToolJson.encodeToString(
                    CliScheduleDeleteOutput.serializer(),
                    CliScheduleDeleteOutput(scheduleId = command.scheduleId, deleted = true),
                ),
            )
        }
        is SessionAgentOperation -> return executeSessionAgentOperation(command, services, writeStdout, now, env, readStdin, backendUrl)
        is AgentSqlCommand -> return executeAgentSql(command, services, readStdin, writeStdout)
        is SearchCommand -> {
            val agentId = resolveOptionalTargetAgentId(command.agent, env)
            val commands = command.resolveCommands().resolve(SearchCommands.serializer(), readStdin)
            val response = if (agentId == null) {
                services.global.runGlobalWebSearch(commands)
            } else {
                services.agent.keepAgentAlive(agentId)
                services.agent.runWebSearch(agentId, commands)
            }
            writeStdout(response.output)
        }
        is ImageCommand -> {
            val agentId = resolveOptionalTargetAgentId(command.agent, env)
            val arguments = ImageGenToolArguments(
                prompt = command.prompt,
                referencedImages = readLocalReferencedImages(command.referencedImagePaths),
            )
            val payload = if (agentId == null) {
                services.global.generateGlobalImage(arguments)
            } else {
                services.agent.keepAgentAlive(agentId)
                services.agent.generateImage(agentId, arguments)
            }
            val savedPath = persistGeneratedImageLocally(
                mediaRoot = resolveCliMediaRoot(env),
                agentId = agentId,
                base64 = payload.base64,
                mimeType = payload.mimeType,
            )
            val artifact = GeneratedImageArtifact(
                path = savedPath.toString(),
                mimeType = payload.mimeType,
            )
            writeStdout(CliToolJson.encodeToString(GeneratedImageArtifact.serializer(), artifact))
        }
        is McpListCommand -> {
            val summaries = services.global.getMcpServers().map { state ->
                CliMcpServerSummary(
                    state = state,
                    reservedNameConflict = state.serverName in ReservedMcpServerNames,
                )
            }
            writeStdout(CliToolJson.encodeToString(ListSerializer(CliMcpServerSummary.serializer()), summaries))
        }
        is McpStatusCommand -> {
            val state = services.global.getMcpServers().firstOrNull { it.serverName == command.serverName }
                ?: error("MCP server '${command.serverName}' is not configured.")
            val tools = services.global.listMcpTools().filter { it.serverName == command.serverName }
            writeStdout(
                CliToolJson.encodeToString(
                    CliMcpServerDetail.serializer(),
                    CliMcpServerDetail(
                        state = state,
                        reservedNameConflict = state.serverName in ReservedMcpServerNames,
                        tools = tools,
                    ),
                ),
            )
        }
        is McpAddCommand -> return executeMcpAdd(command, services.global, backendUrl, writeStdout, writeStderr)
        is McpRemoveCommand -> return executeMcpRemove(command, services.global, writeStdout, writeStderr)
        is McpReconnectCommand -> {
            services.global.reconnectMcpServer(command.serverName)
            val state = services.global.getMcpServers().firstOrNull { it.serverName == command.serverName }
                ?: error("MCP server '${command.serverName}' is not configured.")
            writeStdout(CliToolJson.encodeToString(McpManagedServerState.serializer(), state))
        }
        is McpSetEnabledCommand -> {
            val state = setMcpServerEnabled(services, command.serverName, enabled = command.enabled)
            writeStdout(CliToolJson.encodeToString(McpManagedServerState.serializer(), state))
        }
        is McpLoginCommand -> return executeMcpLogin(command, services.global, writeStdout, writeStderr)
        is McpLogoutCommand -> return executeMcpLogout(command, services.global, writeStdout, writeStderr)
        is McpServerToolCommand -> {
            val arguments = command.arguments.resolve(JsonObject.serializer(), readStdin)
            val rawResult = services.global.callMcpTool(command.tool.serverName, command.tool.toolName, arguments)
            val materialized = rawResult.materializeImageBlocksLocally(
                mediaRoot = resolveCliMediaRoot(env),
                serverName = command.tool.serverName,
            )
            writeStdout(CliToolJson.encodeToString(CallToolResult.serializer(), materialized))
        }
        is ProviderListCommand -> return executeProviderList(services.global, writeStdout)
        is ProviderAddCodexApiCommand -> return executeProviderAddCodexApi(command, services.global, readStdin, writeStdout)
        is ProviderUpdateCommand -> return executeProviderUpdate(command, services.global, readStdin, writeStdout)
        is ProviderDeleteCommand -> return executeProviderDelete(command, services.global, writeStdout)
        is ProviderTestCommand -> return executeProviderTest(command, services.global, writeStdout)
        is ProviderLoginCommand -> return executeProviderLogin(command, services.global, writeStdout, writeStderr)
        is ProviderRoutingCommand -> return executeProviderRouting(command, services.global, writeStdout, writeStderr)
        is ProviderModelsRefreshCommand -> return executeProviderModelsRefresh(command, services.global, writeStdout)
        is SettingsGetCommand -> return getCliSettings(services.global, writeStdout, writeStderr)
        is SettingsSetCommand -> return setCliSettings(command, services.global, readStdin, writeStderr)
        is HookListCommand -> return listCliHooks(command, services.global, writeStdout)
        is HookAddCommand -> return addCliHook(command, services.global, writeStdout, writeStderr)
        is HookRemoveCommand -> return removeCliHook(command, services.global, writeStdout, writeStderr)
        is EnvironmentListCommand -> {
            val rows = projectCliEnvironments(services.global.getEnvironments())
            writeStdout(CliToolJson.encodeToString(ListSerializer(CliEnvironmentListRow.serializer()), rows))
        }
        is EnvironmentConnectCommand -> {
            val issued = services.global.createEnvironmentConnectCommand(
                EnvironmentConnectRequest(displayName = command.displayName, foreground = command.foreground),
            )
            writeStdout(
                CliToolJson.encodeToString(
                    CliEnvironmentConnectOutput.serializer(),
                    CliEnvironmentConnectOutput(
                        unixCommand = issued.unixCommand,
                        windowsCommand = issued.windowsCommand,
                        expiresAt = issued.expiresAt.toString(),
                        displayName = issued.displayName,
                        foreground = issued.foreground,
                    ),
                ),
            )
        }
        is EnvironmentRenameCommand -> {
            val target = try {
                resolveMutableEnvironmentByName(services.global.getEnvironments(), command.currentName)
            } catch (rejected: OperationRejected) {
                return writeOperationFailure(
                    code = rejected.code,
                    message = rejected.diagnostic,
                    phase = "resolve_environment",
                    outcome = CliOperationOutcome.Rejected,
                    write = writeStdout,
                )
            }
            val updated = services.global.renameEnvironment(target.environmentId, command.newName)
            val status = when (updated.status) {
                EnvironmentStatus.Online -> "online"
                EnvironmentStatus.Offline -> "offline"
                EnvironmentStatus.Revoked -> "revoked"
            }
            writeStdout(
                CliToolJson.encodeToString(
                    CliEnvironmentRenameOutput.serializer(),
                    CliEnvironmentRenameOutput(envName = updated.displayName, status = status),
                ),
            )
        }
        is EnvironmentRemoveCommand -> {
            val target = try {
                resolveMutableEnvironmentByName(services.global.getEnvironments(), command.targetName)
            } catch (rejected: OperationRejected) {
                return writeOperationFailure(
                    code = rejected.code,
                    message = rejected.diagnostic,
                    phase = "resolve_environment",
                    outcome = CliOperationOutcome.Rejected,
                    write = writeStdout,
                )
            }
            val removed = services.global.revokeEnvironment(target.environmentId)
            writeStdout(
                CliToolJson.encodeToString(
                    CliEnvironmentRemoveOutput.serializer(),
                    CliEnvironmentRemoveOutput(envName = target.displayName, removed = removed),
                ),
            )
        }
        is ToolListCommand -> {
            val servers = services.global.getMcpServers()
            collectToolListLines(KodexCommand()).forEach(writeStdout)
            servers.asSequence()
                .filterNot { it.serverName in ReservedMcpServerNames }
                .sortedBy { it.serverName }
                .forEach { writeStdout(formatToolListLine("kodex ${it.serverName}", it.toolListSummary())) }
        }
    }
    return 0
}

// `schedule list --all` keeps its CLI shape even though G72/G73 now use typed session refs.
@Serializable
internal data class CliManagedScheduleEntry(
    val record: ScheduleRecord,
    @SerialName("root_agent_id") val rootAgentId: AgentId? = null,
    @SerialName("session_name") val sessionName: String? = null,
    val cwd: String? = null,
    @SerialName("environment_id") val environmentId: String = "",
)

private suspend inline fun <T> withRootScheduleTarget(agentId: AgentId, call: () -> T): T = try {
    call()
} catch (failure: BusinessCallException) {
    val error = (failure.failure as? BusinessCallFailure.Reported)?.error
    if (error?.code == BusinessErrorCode.INVALID_SCHEDULE && error.effect == BusinessEffect.NotApplied) {
        throw IllegalArgumentException(
            "Invalid schedule for Agent ${agentId.value}: schedules require a root Session and a valid trigger."
                .withFailureDiagnostic(failure),
            failure,
        )
    }
    throw failure
}

private fun writeOperationFailure(
    code: String, message: String, phase: String, outcome: CliOperationOutcome, agentId: AgentId? = null,
    rootAgentId: AgentId? = null,
    write: (String) -> Unit,
    parentAgentId: AgentId? = null,
): Int {
    val failure = CliOperationFailure(
        code, message, phase, outcome, rootAgentId = rootAgentId, agentId = agentId, parentAgentId = parentAgentId,
    )
    write(CliToolJson.encodeToString(CliOperationEnvelope.serializer(), CliOperationEnvelope(ok = false, error = failure)))
    return 1
}

internal class OperationRejected(val code: String, val diagnostic: String) : Exception(diagnostic)

private suspend fun executeSessionAgentOperation(
    command: SessionAgentOperation, services: FrontendBusiness, write: (String) -> Unit, now: () -> Instant,
    env: (String) -> String?, readStdin: () -> String, backendUrl: String?,
): Int {
    var agentId = (command as? ExplicitAgentOperation)?.agentId ?: (command as? AgentCompleteCommand)?.agentId
        ?: (command as? AskAnswerCommand)?.agentId ?: (command as? AgentHistoryCommand)?.agentId
    var rootAgentId = (command as? ExplicitSessionOperation)?.rootAgentId
    var parentAgentId: AgentId? = null
    var phase = "input"
    var mutationStarted = false
    suspend fun activate(id: AgentId) {
        phase = "activate"
        services.agent.keepAgentAlive(id)
    }
    suspend fun submit(id: AgentId, text: String, invocationId: String? = null) {
        if (invocationId == null) activate(id)
        phase = "submit"
        mutationStarted = true
        val epoch = services.agent.getCacheNonce(id)
        val command = TurnControl.Steer(
            commandId = Uuid.generateV7().toString(),
            targetEpoch = epoch,
            events = listOf(StableUserMessage(listOf(ContentItem.InputText(text)))),
        )
        when (services.agent.submitControl(id, command, invocationId)) {
            ControlAdmission.Accepted, is ControlAdmission.AlreadySettled -> Unit
            ControlAdmission.PayloadConflict -> error("Control command identity conflict.")
        }
    }
    fun agentReceipt(id: AgentId, accepted: Boolean = false): JsonObject = buildJsonObject {
        put("agent_id", id.value)
        if (accepted) put("accepted", true)
    }
    fun fail(code: String, message: String, outcome: CliOperationOutcome): Int =
        writeOperationFailure(code, message, phase, outcome, agentId, rootAgentId, write, parentAgentId)

    suspend fun foldSpawnOptions(command: SpawnOperation, source: SessionSpawnSource?): Pair<AgentCwd?, AgentProviderSelection?> {
        var environments: List<EnvironmentDescriptor>? = null
        suspend fun loadEnvironments(): List<EnvironmentDescriptor> =
            environments ?: services.global.getEnvironments().also { environments = it }
        var defaults: KodexNewSessionSettings? = null
        suspend fun loadDefaults(): KodexNewSessionSettings =
            defaults ?: services.global.getSettings().newSession.also { defaults = it }
        var caller: KodexAgentSettings? = null
        suspend fun loadCaller(source: SessionSpawnSource): KodexAgentSettings =
            caller ?: (readLatestCommitOrNull(services.agent, source.agentId, AgentCommitType.SettingsTypes)
                ?.commit as? KodexAgentSettings)?.also { caller = it }
            ?: throw OperationRejected("invalid_source", "The calling Agent has no committed settings.")

        val cwd = command.cwd?.let { path ->
            phase = "resolve_environment"
            val namedCwd = parseQualifiedCwd(path)?.let {
                resolveNamedSpawnCwd(it, loadEnvironments(), allowUnqualified = canBeUnqualifiedCwd(path))
            }
            namedCwd ?: run {
                val environmentId = if (source != null) loadCaller(source).cwd.environmentId
                else loadDefaults().defaultEnvironmentId
                    ?: loadEnvironments().singleOrNull { it.status == EnvironmentStatus.Online }?.environmentId?.value
                    ?: throw OperationRejected(
                        "environment_required",
                        "An online Kodex daemon is required. Run `kodex environment list` and specify `--cwd <env_name>:<path>`.",
                    )
                AgentCwd(environmentId, path)
            }
        }
        if (!command.hasResponsesOptions && !command.hasAcpOptions) return cwd to null

        phase = "resolve_configuration"
        suspend fun baseProvider(): AgentProviderSelection =
            if (source == null) loadDefaults().providerConfig else when (val config = loadCaller(source).runner.providerConfig) {
                is AgentProviderConfig.Responses -> config.toSelection()
                is AgentProviderConfig.Acp -> config
            }
        val provider = if (command.hasAcpOptions) {
            val base = baseProvider() as? AgentProviderConfig.Acp
            val clientId = command.acpClientConfigId ?: base?.clientConfigId ?: throw OperationRejected(
                "invalid_configuration", "--acp-config requires an inherited ACP profile or --acp-client.",
            )
            val inheritedOverrides = base?.takeIf { it.clientConfigId == clientId }?.configOverrides.orEmpty()
            AgentProviderConfig.Acp(clientId, inheritedOverrides + command.acpConfigOverrides.toMap())
        } else {
            val base = if (command.providerId != null && command.model != null &&
                command.reasoningEffort != null && command.serviceTier != null
            ) null else baseProvider() as? AgentProviderSelection.Responses
                ?: loadDefaults().providerConfig as? AgentProviderSelection.Responses
                // Explicitly switching from ACP when the new-Session default is also ACP.
                ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
            AgentProviderSelection.Responses(
                providerId = command.providerId,
                model = command.model ?: checkNotNull(base).model,
                reasoningEffort = command.reasoningEffort ?: checkNotNull(base).reasoningEffort,
                serviceTier = command.serviceTier ?: checkNotNull(base).serviceTier,
            )
        }
        return cwd to provider
    }

    val result: JsonElement = try {
        when (command) {
            is SessionListCommand -> {
                phase = "list"
                val rows = services.global.getSessionCatalog(command.includeArchived).map { entry ->
                    CliSessionCatalogRow(
                        entry.rootAgentId, entry.name, entry.archived, entry.running,
                        entry.isActive, entry.createdAt?.toString(), entry.updatedAt?.toString(),
                    )
                }
                CliToolJson.encodeToJsonElement(CliSessionCatalogOutput.serializer(), CliSessionCatalogOutput(rows))
            }
            is AgentStatusCommand -> {
                phase = "status"
                CliToolJson.encodeToJsonElement(CliAgentStatusOutput.serializer(), readAgentStatus(services, command.agentId, now))
            }
            is AgentSpawnCommand -> {
                val text = command.message.readText(readStdin)
                if (text.isBlank()) throw OperationRejected("invalid_message", "A nonblank task is required.")
                val source = readInvocationSource(env)
                    ?: throw OperationRejected("invalid_source", "Run this command from the calling Agent's tool context.")
                val (cwd, provider) = foldSpawnOptions(command, source)
                phase = "spawn"
                mutationStarted = true
                when (val reply = services.agent.spawnSubagent(
                    SubagentSpawnRequest(
                        source = source,
                        message = text,
                        name = command.name,
                        cwd = cwd,
                        providerConfig = provider,
                        requestUserInputMode = command.requestUserInputMode,
                    ),
                )) {
                    is SubagentSpawnResult.Created -> buildJsonObject {
                        put("root_agent_id", reply.rootAgentId.value)
                        put("parent_agent_id", reply.parentAgentId.value)
                        put("agent_id", reply.agentId.value)
                        put("submitted", true)
                    }
                    is SubagentSpawnResult.Rejected -> throw when (reply.reason) {
                        SubagentSpawnRejection.InvalidSource ->
                            OperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
                        SubagentSpawnRejection.CreationRejected ->
                            OperationRejected("creation_rejected", "The calling Agent's settings do not allow creating children.")
                        SubagentSpawnRejection.InvalidDirectory ->
                            OperationRejected("invalid_directory", "The child's working directory is not a valid directory.")
                        SubagentSpawnRejection.InvalidConfiguration ->
                            OperationRejected("invalid_configuration", "The child's name or model configuration is invalid.")
                        SubagentSpawnRejection.ProviderUnavailable ->
                            OperationRejected("provider_unavailable", "No usable Responses provider matches the request.")
                        SubagentSpawnRejection.InvalidMessage ->
                            OperationRejected("invalid_message", "A nonblank task is required.")
                        SubagentSpawnRejection.UnknownEnvironment ->
                            OperationRejected("unknown_environment", "The selected daemon is not registered.")
                        SubagentSpawnRejection.EnvironmentOffline ->
                            OperationRejected("environment_offline", "The selected daemon is offline.")
                        SubagentSpawnRejection.EnvironmentRevoked ->
                            OperationRejected("environment_revoked", "The selected daemon has been revoked.")
                    }
                    is SubagentSpawnResult.Partial -> {
                        rootAgentId = reply.rootAgentId
                        parentAgentId = reply.parentAgentId
                        agentId = reply.agentId
                        phase = when (reply.stage) {
                            SubagentSpawnStage.Record -> "record"
                            SubagentSpawnStage.Submit -> "submit"
                        }
                        return fail("subagent_partial", "The child exists, but the operation did not finish. Do not replay spawn.", CliOperationOutcome.Failed)
                    }
                }
            }
            is SessionSpawnCommand -> {
                val message = command.message?.readText(readStdin)
                val source = readInvocationSource(env)
                val (cwd, provider) = foldSpawnOptions(command, source)
                phase = "create"
                mutationStarted = true
                val response = services.global.spawnSession(SessionSpawnRequest(
                    cwd = cwd,
                    providerConfig = provider,
                    source = source,
                    requestUserInputMode = command.requestUserInputMode,
                ))
                val created = when (response) {
                    is SessionSpawnResult.Created -> response
                    is SessionSpawnResult.Rejected -> when (response.reason) {
                        SessionSpawnRejection.InvalidSource -> throw OperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
                        SessionSpawnRejection.InvalidDirectory -> throw OperationRejected("invalid_directory", "The initial working directory is not a valid directory.")
                        SessionSpawnRejection.InvalidConfiguration -> throw OperationRejected("invalid_configuration", "The selected model does not support the requested configuration.")
                        SessionSpawnRejection.ProviderUnavailable -> throw OperationRejected("provider_unavailable", "No usable Responses provider matches the request.")
                        SessionSpawnRejection.EnvironmentRequired -> throw OperationRejected(
                            "environment_required", "An online Kodex daemon is required. Run `kodex environment list` and specify `--cwd <env_name>:<path>`.",
                        )
                        SessionSpawnRejection.UnknownEnvironment -> throw OperationRejected(
                            "unknown_environment", "The selected environment is not registered. Run `kodex environment list` and retry with `--cwd <env_name>:<path>`.",
                        )
                        SessionSpawnRejection.EnvironmentOffline -> throw OperationRejected(
                            "environment_offline", "The selected daemon is offline. Run `kodex environment list` and retry with an online environment.",
                        )
                        SessionSpawnRejection.EnvironmentRevoked -> throw OperationRejected(
                            "environment_revoked", "The selected daemon has been revoked. Run `kodex environment list` and choose another online environment.",
                        )
                    }
                }
                rootAgentId = created.rootAgentId
                agentId = created.rootAgentId
                mutationStarted = false
                if (message != null) submit(created.rootAgentId, message, created.invocationId)
                buildJsonObject {
                    put("root_agent_id", created.rootAgentId.value)
                    put("submitted", message != null)
                }
            }
            is AgentSubmitCommand -> {
                submit(command.agentId, command.message.readText(readStdin))
                agentReceipt(command.agentId, accepted = true)
            }
            is AgentHistoryCommand -> {
                val target = command.agentId ?: env(KodexAgentIdEnvironmentVariable)?.toIntOrNull()
                    ?.takeIf { it >= 0 }?.let(::AgentId)
                    ?: throw OperationRejected("missing_agent", "Pass --agent or set a valid $KodexAgentIdEnvironmentVariable.")
                agentId = target
                phase = "history"
                write(readAgentHistory(services.agent, target, command).toString())
                return 0
            }
            is AgentResumeCommand -> {
                activate(command.agentId)
                phase = "resume"
                mutationStarted = true
                val resume = TurnControl.Resume(
                    commandId = Uuid.generateV7().toString(),
                    targetEpoch = services.agent.getCacheNonce(command.agentId),
                )
                when (services.agent.submitControl(command.agentId, resume)) {
                    ControlAdmission.Accepted, is ControlAdmission.AlreadySettled -> Unit
                    ControlAdmission.PayloadConflict ->
                        throw OperationRejected("resume_not_admitted", "The Agent could not accept this resume command.")
                }
                agentReceipt(command.agentId, accepted = true)
            }
            is AgentStopCommand -> {
                activate(command.agentId)
                phase = "stop"
                mutationStarted = true
                val observedLease = services.agent.getControlLease(command.agentId)?.leaseId
                when (services.agent.stopTurn(command.agentId, observedLease)) {
                    AgentControlStopResult.Requested,
                    AgentControlStopResult.AlreadyRequested,
                    AgentControlStopResult.NoActiveLease,
                    -> Unit
                    AgentControlStopResult.LeaseChanged ->
                        throw OperationRejected("stop_target_changed", "The running turn changed before Stop was applied.")
                }
                agentReceipt(command.agentId)
            }
            is AgentCompleteCommand -> {
                val source = if (command.agentId == null) {
                    readInvocationSource(env) ?: throw OperationRejected(
                        "invalid_source", "Complete requires a calling Agent context or --agent <id>.",
                    )
                } else {
                    null
                }
                val target = command.agentId ?: checkNotNull(source).agentId
                agentId = target
                if (source == null) activate(target)
                phase = "complete"
                mutationStarted = true
                try {
                    services.agent.completeAgent(target, source?.invocationId)
                } catch (failure: BusinessCallException) {
                    val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
                    if (source != null && reported != null && reported.effect == BusinessEffect.NotApplied &&
                        (reported.code == BusinessErrorCode.AGENT_NOT_ACTIVE ||
                            reported.code == BusinessErrorCode.AGENT_NOT_FOUND ||
                            reported.code == BusinessErrorCode.FORBIDDEN)
                    ) {
                        throw OperationRejected("invalid_source", "The calling Agent is not live on the selected backend.")
                    }
                    throw failure
                }
                buildJsonObject {
                    put("agent_id", target.value)
                    put("completed", true)
                }
            }
            is SessionRenameCommand -> {
                phase = "activate"
                if (!services.global.isRootAgent(command.rootAgentId)) {
                    throw OperationRejected("target_not_found", "The target does not exist.")
                }
                activate(command.rootAgentId)
                phase = "rename"
                mutationStarted = true
                services.agent.renameSession(command.rootAgentId, command.name)
                buildJsonObject {
                    put("root_agent_id", command.rootAgentId.value)
                    put("name", command.name)
                }
            }
            is AgentForkCommand -> {
                phase = "fork"
                mutationStarted = true
                val forked = services.global.forkAgent(command.agentId)
                rootAgentId = forked
                buildJsonObject {
                    put("root_agent_id", forked.value)
                }
            }
            is SessionArchiveCommand, is SessionUnarchiveCommand -> {
                val target = checkNotNull(rootAgentId)
                val archive = command is SessionArchiveCommand
                phase = if (archive) "archive" else "unarchive"
                mutationStarted = true
                if (archive) services.global.archiveSession(target) else services.global.unarchiveSession(target)
                buildJsonObject {
                    put("root_agent_id", target.value)
                    put("archived", archive)
                }
            }
            is SessionDeleteCommand -> {
                phase = "delete"
                mutationStarted = true
                val deleted = services.global.deleteSession(command.rootAgentId)
                buildJsonObject {
                    put("root_agent_id", command.rootAgentId.value)
                    put("deleted", deleted)
                }
            }
            is AgentCompactCommand, is AgentClearPendingCommand -> {
                val target = checkNotNull(agentId)
                val compact = command is AgentCompactCommand
                activate(target)
                phase = if (compact) "compact" else "clear_pending"
                mutationStarted = true
                val commandId = Uuid.generateV7().toString()
                val epoch = services.agent.getCacheNonce(target)
                val control = if (compact) {
                    TurnControl.Compact(commandId, epoch)
                } else {
                    TurnControl.ClearPending(commandId, epoch)
                }
                val admission = services.agent.submitControl(target, control)
                val initial = (admission as? ControlAdmission.AlreadySettled)?.result
                if (admission == ControlAdmission.PayloadConflict) error("Control command identity conflict.")
                var result = initial ?: services.agent.getControlResult(target, commandId)
                while (result == null) {
                    kotlinx.coroutines.delay(50)
                    result = services.agent.getControlResult(target, commandId)
                }
                val latest = when (result) {
                    is ControlResult.Applied -> result.commitIndex
                    is ControlResult.Rejected -> throw OperationRejected(
                        "control_rejected", result.detail ?: "The control command was rejected: ${result.reason}.",
                    )
                    ControlResult.Cancelled -> throw OperationRejected("control_cancelled", "The control command was cancelled.")
                    is ControlResult.OutcomeUnknown -> throw OperationRejected(
                        "control_outcome_unknown", result.detail ?: "The control command outcome is unknown.",
                    )
                }
                buildJsonObject {
                    put("agent_id", target.value)
                    put("latest_index", latest)
                }
            }
            is AskAnswerCommand -> {
                val target = command.agentId
                    ?: env(KodexAgentIdEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }?.let(::parseAgentEnvironmentId)
                    ?: throw OperationRejected("target_required", "Specify --agent <id> or set $KodexAgentIdEnvironmentVariable.")
                agentId = target
                val input = command.response.readText(readStdin)
                val response = CliToolJson.decodeFromString(RequestUserInputResponse.serializer(), input)
                activate(target)
                phase = "answer"
                mutationStarted = true
                services.agent.submitAskUserAnswer(target, command.askId, response)
                buildJsonObject {
                    put("agent_id", target.value)
                    put("ask_id", command.askId.value)
                    put("accepted", true)
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (rejected: OperationRejected) {
        return fail(rejected.code, rejected.diagnostic, CliOperationOutcome.Rejected)
    } catch (failure: BusinessCallException) {
        fun failWithDiagnostic(code: String, message: String, outcome: CliOperationOutcome): Int =
            fail(code, message.withFailureDiagnostic(failure), outcome)
        val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
        if (reported?.code == BusinessErrorCode.SUBAGENT_NOTICE_FAILED) {
            phase = "notify"
            return failWithDiagnostic("completion_notice_failed", "Completion was recorded, but notifying the parent failed.", CliOperationOutcome.Failed)
        }
        if (reported != null && reported.effect == BusinessEffect.NotApplied) {
            when (reported.code) {
                BusinessErrorCode.ASK_ALREADY_ANSWERED ->
                    return failWithDiagnostic("already_answered", "The question has already been answered.", CliOperationOutcome.Rejected)
                BusinessErrorCode.ASK_NOT_FOUND ->
                    return failWithDiagnostic("ask_not_found", "The question does not exist on the target Agent.", CliOperationOutcome.Rejected)
                BusinessErrorCode.SESSION_NOT_FOUND ->
                    return failWithDiagnostic("target_not_found", "The target does not exist.", CliOperationOutcome.Rejected)
                BusinessErrorCode.AGENT_NOT_FOUND ->
                    return failWithDiagnostic("target_not_found", "The target Agent does not exist.", CliOperationOutcome.Rejected)
                BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS ->
                    return failWithDiagnostic("session_has_running_subagents", "The Session has running subagents and was not deleted.", CliOperationOutcome.Rejected)
                BusinessErrorCode.AGENT_NOT_ACTIVE ->
                    return failWithDiagnostic("agent_not_active", "The target Agent is no longer active.", CliOperationOutcome.Rejected)
                BusinessErrorCode.AGENT_COMPLETED ->
                    return failWithDiagnostic("agent_completed", "The completed Agent does not accept new work.", CliOperationOutcome.Rejected)
                BusinessErrorCode.FORBIDDEN ->
                    return failWithDiagnostic("forbidden", "The selected credential is not authorized for this operation.", CliOperationOutcome.Rejected)
                else -> Unit
            }
        }
        return when {
            phase == "input" -> failWithDiagnostic("invalid_input", "Input must be valid, nonempty UTF-8 in the required format.", CliOperationOutcome.Rejected)
            mutationStarted -> failWithDiagnostic("result_unknown", "The selected backend did not confirm the operation. Do not replay it blindly.", CliOperationOutcome.Unknown)
            else -> failWithDiagnostic("operation_failed", "The selected backend did not complete this operation.", CliOperationOutcome.Failed)
        }
    } catch (failure: Throwable) {
        if (failure is Error) throw failure
        currentCoroutineContext().ensureActive()
        return when {
            phase == "input" -> fail("invalid_input", "Input must be valid, nonempty UTF-8 in the required format.", CliOperationOutcome.Rejected)
            mutationStarted -> fail("result_unknown", "The selected backend did not confirm the operation. Do not replay it blindly.", CliOperationOutcome.Unknown)
            else -> fail("operation_failed", "The selected backend did not complete this operation.", CliOperationOutcome.Failed)
        }
    }
    write(CliToolJson.encodeToString(CliOperationEnvelope.serializer(), CliOperationEnvelope(ok = true, result = result)))
    return 0
}

private fun Throwable.isCacheNonceMismatch(): Boolean {
    val reported = ((this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error
    return reported?.code == BusinessErrorCode.CACHE_NONCE_MISMATCH && reported.effect == BusinessEffect.NotApplied
}

private suspend fun renameSessionTitle(
    agent: AgentBusiness, id: AgentId, name: String, onCompareAndSet: (Boolean) -> Unit,
) {
    fun conflict(): Nothing = throw OperationRejected("rename_conflict", "The Session title or history changed concurrently.")
    val nonce = agent.getCacheNonce(id)
    suspend fun read(): KodexAgentSettings {
        val top = agent.getLatestIndex(id)
        if (top < 0) throw OperationRejected("uninitialized_session", "The Session does not have initial settings.")
        return try {
            agent.getLastCommitsIn(id, nonce, 0, top, AgentCommitType.SettingsTypes, limit = 1)
                .lastOrNull()?.commit as? KodexAgentSettings
                ?: throw OperationRejected("uninitialized_session", "The Session does not have initial settings.")
        } catch (failure: Throwable) {
            if (failure.isCacheNonceMismatch()) conflict()
            throw failure
        }
    }
    var current = read()
    val originalTitle = current.name
    repeat(12) {
        if (current.name != originalTitle) conflict()
        if (current.name == name) return
        onCompareAndSet(true)
        if (agent.compareAndSetSettings(id, current, current.copy(name = name))) return
        onCompareAndSet(false) // A false CAS attests no title write by this attempt.
        current = read()
    }
    conflict()
}

internal fun CliPayloadInput<String>.readText(readStdin: () -> String): String =
    (when (this) {
        is CliPayloadInput.Inline -> value
        CliPayloadInput.Stdin -> readStdin()
    }).also { require(it.isNotEmpty()) }

private fun readInvocationSource(env: (String) -> String?): SessionSpawnSource? {
    val id = env(KodexAgentIdEnvironmentVariable)
    val owner = env(KodexInvocationIdEnvironmentVariable)
    if (id == null && owner == null) return null
    if (id != null && owner.isNullOrBlank()) {
        throw OperationRejected(
            "invalid_source",
            "$KodexInvocationIdEnvironmentVariable is missing or blank while $KodexAgentIdEnvironmentVariable is set. " +
                "Report the broken invocation context to the operator.",
        )
    }
    val index = id?.toIntOrNull()
    if (index == null || index < 0 || owner.isNullOrBlank()) {
        throw OperationRejected("invalid_source", "The calling Agent context could not be verified.")
    }
    return SessionSpawnSource(AgentId(index), owner)
}

private fun resolveNamedSpawnCwd(
    cwd: QualifiedCwd, inventory: List<EnvironmentDescriptor>, allowUnqualified: Boolean,
): AgentCwd? =
    when (val match = inventory.filterNot(::isTombstoneEnvironment)
        .matchCwdEnvironment(cwd.environmentName, EnvironmentDescriptor::displayName)) {
        CwdEnvironmentMatch.Unknown -> if (allowUnqualified) null else throw OperationRejected(
            "unknown_environment",
            "No environment is registered with that exact name. Run `kodex environment list` to view available environments.",
        )
        CwdEnvironmentMatch.Ambiguous -> throw OperationRejected(
            "ambiguous_environment", "Multiple registered environments share that name.",
        )
        is CwdEnvironmentMatch.Unique -> when (match.environment.status) {
            EnvironmentStatus.Online -> AgentCwd(match.environment.environmentId.value, cwd.path)
            EnvironmentStatus.Offline -> throw OperationRejected(
                "environment_offline",
                "The selected environment is offline. Start it or choose another online environment via `kodex environment list`.",
            )
            EnvironmentStatus.Revoked -> throw OperationRejected(
                "environment_revoked",
                "The selected environment has been revoked. Choose another online environment via `kodex environment list`.",
            )
        }
    }

private suspend fun readAgentStatus(services: FrontendBusiness, agentId: AgentId, now: () -> Instant): CliAgentStatusOutput {
    services.agent.keepAgentAlive(agentId)
    val (latestIndex, settings, tokenMeta) = readAgentStatusSnapshot(services.agent, agentId)
    val running = services.agent.getRunningTurn(agentId)
    val runner = settings.runner
    val provider = runner.providerConfig
    val contextWindow = when (provider) {
        is AgentProviderConfig.Responses -> {
            val catalogs = services.global.getProviderCatalogs()
            val providerModels = catalogs.firstOrNull { it.provider.id == provider.providerId }?.models.orEmpty()
            val modelInfo = providerModels.firstOrNull { it.slug == provider.model }
            modelInfo?.effectiveContextWindow()?.let { effectiveWindow ->
                if (tokenMeta != null) {
                    val status = modelInfo.contextWindowTokenStatus(
                        activeContextTokens = tokenMeta.totalTokens,
                        configuredAutoCompactionTokenLimit = settings.autoCompactionTokenLimit,
                    )
                    val budgetLimit = status.autoCompactionTokenLimit ?: effectiveWindow
                    val remaining = status.tokensUntilCompaction
                    val percent = if (budgetLimit > 0L && remaining != null) {
                        ((remaining * 100L) / budgetLimit).toInt().coerceIn(0, 100)
                    } else null
                    CliContextWindowSummary(effectiveWindow, tokenMeta.totalTokens, remaining, percent)
                } else {
                    val autoLimit = modelInfo.resolvedAutoCompactionTokenLimit(settings.autoCompactionTokenLimit)
                    val initialRemaining = if (autoLimit != null) minOf(autoLimit, effectiveWindow) else effectiveWindow
                    CliContextWindowSummary(effectiveWindow, remainingTokens = initialRemaining, remainingPercent = 100)
                }
            }
        }
        is AgentProviderConfig.Acp -> {
            val usage = tokenMeta as? LlmRequestMeta.Usage
            val window = usage?.contextWindowTokens
            if (window != null && window > 0L) {
                val used = usage.totalTokens
                val remaining = (window - used).coerceAtLeast(0L)
                val percent = ((remaining * 100L) / window).toInt().coerceIn(0, 100)
                CliContextWindowSummary(window, used, remaining, percent)
            } else null
        }
    }
    val responses = provider as? AgentProviderConfig.Responses
    return CliAgentStatusOutput(
        agentId = agentId,
        name = settings.name,
        cwd = settings.cwd.path,
        runnerKind = runner.wireKind,
        providerId = responses?.providerId,
        clientConfigId = (provider as? AgentProviderConfig.Acp)?.clientConfigId,
        model = responses?.model,
        reasoningEffort = responses?.reasoningEffort,
        serviceTier = responses?.serviceTier,
        requestUserInputMode = settings.requestUserInputMode,
        running = running,
        latestIndex = latestIndex,
        now = now().toString(),
        contextWindow = contextWindow,
    )
}

private fun <T> CliPayloadInput<T>.resolve(
    serializer: KSerializer<T>,
    readStdin: () -> String,
): T = when (this) {
    is CliPayloadInput.Inline -> value
    is CliPayloadInput.Stdin -> CliToolJson.decodeFromString(serializer, readStdin())
}

private suspend fun setMcpServerEnabled(
    services: FrontendBusiness,
    serverName: String,
    enabled: Boolean,
): McpManagedServerState = services.global.setMcpServerEnabled(serverName, enabled)

private fun resolveCliMediaRoot(env: (String) -> String?): Path {
    val configured = env(KodexHomeEnvironmentVariable)?.trim()
    return if (!configured.isNullOrEmpty() && '\u0000' !in configured) {
        Path(configured)
    } else {
        KodexHome
    }
}

private suspend fun readLocalReferencedImages(paths: List<String>): List<ReferencedImageInput> {
    if (paths.isEmpty()) return emptyList()
    var totalEncodedBytes = 0L
    val maxRawBytes = (MaxMediaPayloadBytes.toLong() / 4L) * 3L
    return paths.map { rawPath ->
        val trimmed = rawPath.trim()
        require(trimmed.isNotEmpty()) { "`--image` path must not be blank." }
        val filePath = Path(trimmed)
        val bytes = SystemCoroutineFileSystem.readBytes(filePath, maxByteCount = maxRawBytes + 1L)
        require(bytes.size.toLong() <= maxRawBytes) {
            "Referenced image '$trimmed' exceeds 10 MiB encoded payload budget."
        }
        val encoded = Base64.encode(bytes)
        totalEncodedBytes += encoded.length.toLong()
        require(totalEncodedBytes <= MaxMediaPayloadBytes.toLong()) {
            "Total referenced images encoded payload ($totalEncodedBytes bytes) exceeds 10 MiB budget."
        }
        val mime = sniffCliImageMimeType(bytes) ?: inferImageMimeFromExtension(trimmed) ?: "image/png"
        ReferencedImageInput(
            base64 = encoded,
            mimeType = mime,
            fileName = filePath.name,
        )
    }
}

private suspend fun persistGeneratedImageLocally(
    mediaRoot: Path,
    agentId: AgentId?,
    base64: String,
    mimeType: String,
): Path {
    val cleaned = base64.trim()
    require(cleaned.length <= MaxMediaPayloadBytes) {
        "Generated image encoded payload (${cleaned.length} bytes) exceeds 10 MiB budget."
    }
    val bytes = Base64.decode(cleaned)
    val ext = when (mimeType.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "png"
    }
    val dir = Path(mediaRoot, "media", "generated", agentId?.value?.toString() ?: "global")
    SystemCoroutineFileSystem.createDirectories(dir)
    val outPath = Path(dir, "${Uuid.generateV7()}.$ext")
    SystemCoroutineFileSystem.writeBytes(outPath, bytes)
    return outPath
}

private suspend fun CallToolResult.materializeImageBlocksLocally(
    mediaRoot: Path,
    serverName: String,
): CallToolResult {
    val rewritten = content.map { block ->
        val obj = block as? JsonObject ?: return@map block
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        if (type != "image") return@map block
        val rawData = (obj["data"] as? JsonPrimitive)?.contentOrNull ?: return@map block
        require(rawData.length <= MaxMediaPayloadBytes) {
            "MCP tool image encoded payload (${rawData.length} bytes) exceeds 10 MiB budget."
        }
        val payload = if (rawData.startsWith("data:", ignoreCase = true)) {
            rawData.substringAfter(',', "")
        } else {
            rawData
        }
        val bytes = runCatching { Base64.Mime.decode(payload.trim()) }.getOrNull() ?: return@map block
        val declaredMime = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        val resolvedMime = declaredMime ?: sniffCliImageMimeType(bytes)
        val ext = when (resolvedMime?.lowercase()) {
            "image/png" -> "png"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            else -> "bin"
        }
        val safeServer = serverName.map { ch ->
            if (ch.isLetterOrDigit() && ch.code < 128 || ch == '-' || ch == '_') ch else '_'
        }.joinToString("").ifEmpty { "mcp" }
        val directory = Path(mediaRoot, "media", "mcp", safeServer)
        SystemCoroutineFileSystem.createDirectories(directory)
        val savedPath = Path(directory, "${Uuid.generateV7()}.$ext")
        SystemCoroutineFileSystem.writeBytes(savedPath, bytes)
        buildJsonObject {
            put("type", JsonPrimitive("image_file"))
            put("path", JsonPrimitive(savedPath.toString()))
            if (resolvedMime != null) {
                put("mimeType", JsonPrimitive(resolvedMime))
            }
            obj["annotations"]?.let { put("annotations", it) }
            obj["_meta"]?.let { put("_meta", it) }
        }
    }
    return if (rewritten == content) this else copy(content = rewritten)
}

private fun sniffCliImageMimeType(bytes: ByteArray): String? = when {
    bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() -> "image/png"
    bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte() -> "image/jpeg"
    bytes.size >= 6 &&
        bytes[0] == 0x47.toByte() &&
        bytes[1] == 0x49.toByte() &&
        bytes[2] == 0x46.toByte() &&
        bytes[3] == 0x38.toByte() -> "image/gif"
    bytes.size >= 12 &&
        bytes[0] == 0x52.toByte() &&
        bytes[1] == 0x49.toByte() &&
        bytes[2] == 0x46.toByte() &&
        bytes[3] == 0x46.toByte() &&
        bytes[8] == 0x57.toByte() &&
        bytes[9] == 0x45.toByte() &&
        bytes[10] == 0x42.toByte() &&
        bytes[11] == 0x50.toByte() -> "image/webp"
    else -> null
}

private fun inferImageMimeFromExtension(path: String): String? = when (path.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> null
}

private suspend fun <T> withConsistentStorageSnapshot(
    agent: AgentBusiness,
    agentId: AgentId,
    block: suspend (cacheNonce: Long, latestIndex: Int) -> T,
): T {
    while (true) {
        val nonce = agent.getCacheNonce(agentId)
        val latestIndex = agent.getLatestIndex(agentId)
        try {
            return block(nonce, latestIndex)
        } catch (failure: Throwable) {
            if (!failure.isCacheNonceMismatch()) throw failure
            delay(10)
        }
    }
}

internal suspend fun <R> withTerminalRegistration(action: suspend () -> R): R = try {
    action()
} catch (failure: BusinessCallException) {
    val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
    if (reported?.code == BusinessErrorCode.SHELL_NOT_REGISTERED && reported.effect == BusinessEffect.NotApplied) {
        error("Shell session is no longer registered.")
    }
    throw failure
}

private suspend fun readAskUsers(
    agent: AgentBusiness,
    agentId: AgentId,
): List<AskUserEntry> {
    val commit = readLatestCommitOrNull(agent, agentId, AgentCommitType.AskUserTypes)?.commit as? AskUserSnapshot
    return commit?.entries ?: emptyList()
}

private suspend fun readAgentStatusSnapshot(
    agent: AgentBusiness,
    agentId: AgentId,
): Triple<Int, KodexAgentSettings, LlmRequestMeta?> =
    withConsistentStorageSnapshot(agent, agentId) { nonce, latestIndex ->
        if (latestIndex < 0) error("Agent $agentId storage is not initialized.")
        val settingsCommit = agent.getLastCommitsIn(
            agentId = agentId,
            cacheNonce = nonce,
            fromInclusive = 0,
            toInclusive = latestIndex,
            types = AgentCommitType.SettingsTypes,
            limit = 1,
        ).lastOrNull()?.commit as? KodexAgentSettings
            ?: error("Agent $agentId has no committed settings.")
        val tokenMeta = agent.getLastCommitsIn(
            agentId = agentId,
            cacheNonce = nonce,
            fromInclusive = 0,
            toInclusive = latestIndex,
            types = AgentCommitType.LlmRequestMetaTypes,
            limit = 1,
        ).lastOrNull()?.commit as? LlmRequestMeta
        Triple(latestIndex, settingsCommit, tokenMeta)
    }

private suspend fun readLatestCommitOrNull(
    agent: AgentBusiness,
    agentId: AgentId,
    types: Set<AgentCommitType>,
): IndexedAgentCommit? =
    withConsistentStorageSnapshot(agent, agentId) { nonce, latestIndex ->
        if (latestIndex < 0) null
        else agent.getLastCommitsIn(
            agentId = agentId,
            cacheNonce = nonce,
            fromInclusive = 0,
            toInclusive = latestIndex,
            types = types,
            limit = 1,
        ).lastOrNull()
    }

private fun isTombstoneEnvironment(descriptor: EnvironmentDescriptor): Boolean =
    descriptor.status == EnvironmentStatus.Revoked && descriptor.displayName == descriptor.environmentId.value

internal fun projectCliEnvironments(environments: List<EnvironmentDescriptor>): List<CliEnvironmentListRow> {
    val publicNames = environments.map { env ->
        if (isTombstoneEnvironment(env) || env.displayName.isBlank()) null else env.displayName
    }
    val counts = publicNames.filterNotNull().groupingBy { it }.eachCount()
    return environments.mapIndexed { index, env ->
        val publicName = publicNames[index]
        val status = when (env.status) {
            EnvironmentStatus.Online -> "online"
            EnvironmentStatus.Offline -> "offline"
            EnvironmentStatus.Revoked -> "revoked"
        }
        val reason = when {
            publicName == null -> "name_unavailable"
            !isCwdEnvironmentName(publicName) -> "name_contains_colon"
            (counts[publicName] ?: 0) > 1 -> "ambiguous_name"
            else -> null
        }
        CliEnvironmentListRow(
            envName = publicName,
            status = status,
            cwdUnusableReason = reason,
        )
    }
}

internal fun resolveMutableEnvironmentByName(
    environments: List<EnvironmentDescriptor>,
    requestedName: String,
): EnvironmentDescriptor {
    val active = environments.filter { !isTombstoneEnvironment(it) && it.status != EnvironmentStatus.Revoked }
    val matches = active.filter { it.displayName == requestedName }
    return when {
        matches.isEmpty() -> throw OperationRejected(
            "unknown_environment",
            "Unknown execution environment '$requestedName'. Run `kodex environment list` to inspect available environments.",
        )
        matches.size > 1 -> throw OperationRejected(
            "ambiguous_environment",
            "Environment name '$requestedName' matches multiple environments; rename or remove duplicates in Settings first.",
        )
        else -> matches.single()
    }
}
