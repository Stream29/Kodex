package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.AgentProviderUnavailable
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.CreationConditions
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.readAgentCommits
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.compactionReceipt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.app.backend.persistence.McpOAuthRedirectUriResolution
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.resolveMcpOAuthRedirectUri as resolveBackendMcpOAuthRedirectUri
import io.github.stream29.kodex.cli.server.core.CliAgentConfigChange
import io.github.stream29.kodex.cli.server.core.CliAgentSnapshot
import io.github.stream29.kodex.cli.server.core.CliCompactionStatus
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.CliOperationRejected
import io.github.stream29.kodex.cli.server.core.CLI_CWD_USAGE
import io.github.stream29.kodex.cli.server.core.CliCwd
import io.github.stream29.kodex.cli.server.core.resolveCliCwd
import io.github.stream29.kodex.cli.server.streaming.CliImageBackend
import io.github.stream29.kodex.cli.server.streaming.CliMcpOAuthRedirectUri
import io.github.stream29.kodex.cli.server.streaming.CliOAuthBackend
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.app.settings.contract.GeminiDefaultModel
import io.github.stream29.kodex.app.settings.contract.remoteModels
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.CliOAuthResumeTarget
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.cloud.RemoteMcpService
import io.github.stream29.kodex.mcp.backend.McpLogin
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiErrorResponse
import io.github.stream29.kodex.openai.OpenAiResponseResultException
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.github.stream29.kodex.provider.ImagePayloadInputRejected
import io.github.stream29.kodex.provider.ImagePayloadProviderFailed
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.provider.generateImageForCli
import io.github.stream29.kodex.provider.searchForCli
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.terminal.TerminalService
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlin.time.Clock
import kotlinx.serialization.json.JsonObject

internal class CloudCliBackend(
    private val admission: CloudAdmission,
    private val sessions: SessionOperations,
    private val schedules: ScheduleService,
    private val providers: ProviderManager,
    private val unified: PostgresUnifiedSettingsStore,
    private val edits: CloudSettingsEdits,
    private val acp: AcpClientConfigService,
    private val usage: AcpAccountUsageStore,
    private val shells: ShellCatalogService,
    private val mcp: McpBackendManager,
    private val login: McpLogin,
    private val agent: AgentControlOperations,
    private val asks: AskOperations,
    private val repository: PostgresKodexSessionRepository,
    private val remote: RemoteMcpService,
    private val client: OpenAiClient,
    private val turnStore: TurnStore,
    private val terminals: TerminalService,
    private val connectStore: EnvironmentInventory,
    private val oauthStore: ProviderOAuth,
    private val backendUrl: () -> String,
    override val clock: Clock,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
    private val executionAdmission: ExecutionAdmission,
    private val refreshMcpAuthorizing: suspend () -> Unit = {},
) : CliCoreBackend, CliOAuthBackend, CliImageBackend {
    override val publicBackendUrl: String? get() = backendUrl().takeIf(String::isNotEmpty)

    override fun resolveMcpOAuthRedirectUri(): CliMcpOAuthRedirectUri =
        when (val resolved = resolveBackendMcpOAuthRedirectUri(backendUrl())) {
            is McpOAuthRedirectUriResolution.Ready -> CliMcpOAuthRedirectUri.Ready(resolved.uri)
            McpOAuthRedirectUriResolution.NotReady -> CliMcpOAuthRedirectUri.NotReady
            is McpOAuthRedirectUriResolution.Invalid -> CliMcpOAuthRedirectUri.Invalid(resolved.reason)
        }

    override suspend fun getEnvironments() = admission.read { environmentBridge.getEnvironments() }
    override suspend fun getEnvironmentsForCwdDisplay() =
        admission.read { environmentBridge.currentMount()?.environments.orEmpty() }
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest) =
        globalOutcome {
            connectStore.createConnectCommand(publicBackendUrl ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE), request)
        }
    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String) =
        globalOutcome { admission.run { connectStore.renameChecked(environmentId, displayName) } }
    override suspend fun revokeEnvironment(environmentId: EnvironmentId) = admission.run { connectStore.revoke(environmentId) }

    override suspend fun listEnvironmentShells(environmentId: EnvironmentId) =
        globalOutcome { admission.read { shells.list(environmentId) } }
    override suspend fun upsertEnvironmentShell(
        environmentId: EnvironmentId,
        name: String,
        mode: UpsertEnvironmentShellMode,
        base: String?,
        script: String?,
        description: String?,
    ) = globalOutcome { admission.run { shells.upsert(environmentId, name, mode, base, script, description) } }
    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest) =
        globalOutcome { admission.run { shells.removeDerived(request) } }
    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId) =
        globalOutcome { admission.run { shells.refresh(environmentId) } }

    override suspend fun spawnEnvironmentTerminal(host: AgentCliHostKey?, request: EnvironmentTerminalSpawnRequest) =
        terminals.spawn(host, request)
    override suspend fun listEnvironmentTerminals(environmentName: String?) = terminals.list(environmentName)
    override suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef) = terminals.details(ref)
    override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
        terminals.read(ref, offset, limit)
    override suspend fun writeEnvironmentTerminal(
        host: AgentCliHostKey?, ref: EnvironmentTerminalRef, request: EnvironmentTerminalWriteRequest,
    ) = terminals.write(host, ref, request)
    override suspend fun killEnvironmentTerminal(host: AgentCliHostKey?, ref: EnvironmentTerminalRef) =
        terminals.kill(host, ref)

    override suspend fun createAskUserWithRevertClock(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ) = globalOutcome { asks.createAskUserWithRevertClock(agentId, arguments, deliveryMode) }
    override suspend fun readAskUserAtCurrentRevertClock(agentId: AgentId, askId: AskId) =
        globalOutcome { asks.readAskUserAtCurrentRevertClock(agentId, askId) }
    override suspend fun listAskUsers(agentId: AgentId?) = globalOutcome { asks.listAskUsers(agentId) }
    override suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, expectedRevertClock: RevertClock?, response: RequestUserInputResponse,
    ): AskUserEntry = globalOutcome { asks.answer(agentId, askId, response, expectedRevertClock) }

    override suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String, message: String) =
        globalOutcome { admission.run { schedules.create(agentId, trigger, description, message) } }
    override suspend fun listSchedules(agentId: AgentId) =
        globalOutcome { admission.run { schedules.list(agentId) } }
    override suspend fun listAllSchedules() = admission.read { schedules.listSummaries() }
    override suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ) = globalOutcome { admission.run { schedules.update(scheduleId, trigger, description, message, enabled) } }
    override suspend fun deleteSchedule(scheduleId: Long) = admission.run { schedules.delete(scheduleId) }

    override suspend fun listSessionSummaries(includeArchived: Boolean) = sessions.listSessionSummaries(includeArchived)
    override suspend fun isRootAgent(agentId: AgentId) = sessions.isRootAgent(agentId)
    override suspend fun spawnSession(request: SessionSpawnRequest, conditions: CreationConditions?) =
        globalMarkerOutcome { sessions.spawnSession(request, conditions) }
    override suspend fun renameSession(rootAgentId: AgentId, name: String): String = sessions.renameSession(rootAgentId, name)
    override suspend fun archiveSession(rootAgentId: AgentId) =
        globalMarkerOutcome { sessions.archiveSession(rootAgentId) }
    override suspend fun unarchiveSession(rootAgentId: AgentId) =
        globalMarkerOutcome { sessions.unarchiveSession(rootAgentId) }
    override suspend fun deleteSession(rootAgentId: AgentId) =
        globalMarkerOutcome { sessions.deleteSession(rootAgentId) }

    private suspend fun storage(agentId: AgentId) =
        repository.getAgentStorage(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)

    override suspend fun listAgents(query: AgentCatalogQuery) = sessions.listAgents(query)
    override suspend fun renameAgent(agentId: AgentId, name: String): String = sessions.renameAgent(agentId, name)
    override suspend fun readAgentCommits(
        agentId: AgentId, types: Set<CommitType>, from: Long, to: Long?,
        first: Int?, last: Int?, expectedEpoch: RevertClock?,
    ) = globalOutcome { admission.read { repository.readAgentCommits(agentId, types, from, to, first, last, expectedEpoch) } }

    override suspend fun readCreationFacts(agentId: AgentId) =
        sessions.readCreationFacts(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)

    override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot {
        val storage = storage(agentId)
        val head = agent.getHead(agentId)
        val core = agent.snapshot(agentId, AgentSnapshotQuery.Core(head)).core
        val status = agent.getAgentStatusSnapshot(agentId)
        val isRoot = status.parentAgentId == null
        val lifecycle = if (isRoot) repository.readRootLifecycle(agentId) else null
        val position = core.state.value.durablePosition
        if (storage.currentHead().revertClock != head.revertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
        return CliAgentSnapshot(
            latestIndex = head.headIndex,
            settings = core.settings.copy(name = repository.getAgentName(agentId).orEmpty()),
            state = if (status.active) AgentStateValue.Running(position) else position,
            tokenMeta = core.llmRequestMeta,
            lifecycle = lifecycle,
            revertClock = head.revertClock,
            turnClock = status.turnClock.value,
            currentStopEventId = status.currentStopEventId,
            lastStopEventId = status.lastStopEventId,
            nextStopEventId = status.nextStopEventId,
            completionEventId = status.completionEventId,
            pendingSnapshotIndex = core.pendingSnapshotIndex,
        )
    }

    override suspend fun readAgentCwd(agentId: AgentId): AgentCwd? =
        repository.getAgentCwd(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)

    override suspend fun commitProgress(agentId: AgentId, commandId: String, message: String) =
        agent.commitProgress(agentId, commandId, message)

    override suspend fun setAgentConfig(agentId: AgentId, commandId: String, change: CliAgentConfigChange, resume: Boolean): io.github.stream29.kodex.rpc.models.TurnControlAccepted {
        val storage = storage(agentId)
        val head = storage.currentHead()
        val previous = storage.getSettingsAt(head.headIndex)
        val old = previous.runner.providerConfig
        val workspace = change.cwd?.let { raw ->
            val resolved = when (val cwd = resolveCliCwd(raw, environmentBridge::getEnvironments)) {
                null -> throw CliOperationRejected("InvalidWorkspace", CLI_CWD_USAGE)
                is CliCwd.Collision -> throw CliOperationRejected("InvalidWorkspace", cwd.message)
                is CliCwd.Path -> return@let ExecutionWorkspace(cwd.path)
                is CliCwd.Named -> cwd
            }
            val named = resolved.cwd
            when (val match = resolved.match) {
                is EnvironmentNameMatch.Unique -> ExecutionWorkspace(named.path, match.environment.environmentId.value)
                EnvironmentNameMatch.Unknown ->
                    throw CliOperationRejected("InvalidWorkspace", "Unknown environment '${named.environmentName}'.")
                EnvironmentNameMatch.Ambiguous ->
                    throw CliOperationRejected(
                        "InvalidWorkspace",
                        "Ambiguous environment '${named.environmentName}'; rename or remove duplicates in Settings first.",
                    )
                EnvironmentNameMatch.Revoked ->
                    throw CliOperationRejected("InvalidWorkspace", "Environment '${named.environmentName}' has been revoked.")
            }
        }
        if (change.hasAcpOptions && change.hasProviderOptions) {
            throw CliOperationRejected("Unsupported", "Provider and model options cannot be used with ACP options.")
        }
        val intent = try {
            val runnerChange = when {
                change.hasAcpOptions -> {
                    val currentId = (old as? AgentProviderConfig.Acp)?.clientConfigId
                    val id = change.acpClientId ?: currentId
                        ?: throw CliOperationRejected("AcpEnvironmentMismatch", "Specify --acp-client to select an ACP profile.")
                    if (id == currentId) RunnerPatch.AcpOptions(change.acpOverrides)
                    else ExecutionRunnerTarget.Acp(id, change.acpOverrides.mapNotNull { (key, value) ->
                        value?.let { key to it }
                    }.toMap())
                }
                change.hasProviderOptions -> {
                    val entry = change.providerId?.let { id -> getProviderCatalogs().firstOrNull { it.provider.id == id } }
                    val isGeminiTarget = entry != null && entry.provider.protocol == ProviderProtocol.GeminiInteractions
                    if (entry != null && isGeminiTarget && change.model == null &&
                        (old as? AgentProviderConfig.Gemini)?.providerId != change.providerId &&
                        entry.remoteModels.none { it.slug == GeminiDefaultModel }
                    ) {
                        // Configured Hydrogen never satisfies an implicit Gemini default recommendation.
                        throw CliOperationRejected(
                            "Unsupported",
                            "Gemini provider '${entry.provider.id}' has no remote default model '${GeminiDefaultModel.value}'. Specify --model explicitly.",
                        )
                    }
                    executionAdmission.providerChange(
                        previous.runner, change.providerId, change.model, change.reasoningEffort, change.serviceTier,
                        GeminiDefaultModel.takeIf { isGeminiTarget },
                    )
                }
                else -> null
            }
            when (runnerChange) {
                null -> ExecutionConfigurationIntent.Workspace(requireNotNull(workspace))
                is RunnerPatch -> workspace?.let { ExecutionConfigurationIntent.Target(it, runnerChange) } ?: runnerChange
                is ExecutionRunnerTarget -> ExecutionConfigurationIntent.Target(workspace, runnerChange)
            }.also {
                // Queue the intent, never the settings or permission observed during preflight.
                executionAdmission.resolve(previous, it).releaseGuard?.invoke()
            }
        } catch (rejected: RejectedControl) {
            throw CliOperationRejected(rejected.code, requireNotNull(rejected.message))
        }
        return agent.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, head.revertClock, intent, resume))
    }

    override suspend fun spawnSubagent(request: SubagentSpawnRequest, conditions: CreationConditions?) =
        sessions.spawnSubagent(request, conditions)
    override suspend fun submitAgentMessage(
        agentId: AgentId, commandId: String, content: List<ContentItem>, expectedInvocationId: String?,
    ) = agent.submit(agentId, TurnControlRequests.Submit(commandId, content, expectedInvocationId = expectedInvocationId))
    override suspend fun resumeAgent(agentId: AgentId, commandId: String) =
        agent.resume(agentId, TurnControlRequests.AtEpoch(commandId, targetEpoch = null))
    override suspend fun compactAgent(agentId: AgentId, commandId: String, resume: Boolean) =
        agent.compact(agentId, TurnControlRequests.Compact(commandId, targetEpoch = null, resume = resume))

    override suspend fun readCompactionStatus(agentId: AgentId, commandId: String): CliCompactionStatus {
        val storage = storage(agentId)
        val head = agent.getHead(agentId)
        storage.compactionReceipt(commandId, head).terminal?.let { return CliCompactionStatus(it) }
        // An absent command alone is not evidence of completion.
        return CliCompactionStatus(queued = turnStore.listRawControlsWithVersion(agentId).entries.any {
            val command = (it as? QueuedControlEntry.Valid)?.control
            command is TurnControl.Compact && command.commandId == commandId
        })
    }

    override suspend fun revertAgent(agentId: AgentId, commandId: String, expectedEpoch: RevertClock, untilExclusive: Long, resume: Boolean) =
        agent.revertTo(agentId, TurnControlRequests.RevertTo(commandId, expectedEpoch, untilExclusive, resume))
    override suspend fun getActiveTurnLeaseId(agentId: AgentId) =
        (turnStore.getTurnState(agentId) as? TurnState.Active)?.leaseId
    override suspend fun stopAgentTurn(agentId: AgentId, request: AgentControlStopRequest) =
        agent.stop(agentId, request)
    override suspend fun throwAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String) =
        agent.throwTurn(agentId, expectedLeaseId, message)

    override suspend fun forkAgent(agentId: AgentId) = globalMarkerOutcome { sessions.forkAgent(agentId) }

    override suspend fun listAcpEnvironments() = admission.read { acp.listEnvironments() }
    override suspend fun listAcpClientConfigs() = admission.run { acp.listClientConfigs() }
    override suspend fun getAcpClientAccountUsage(id: String) = globalOutcome { admission.run(cancelWithCaller = true) { usage.readUsage(id) } }
    override suspend fun refreshAcpClientAccountUsage(id: String, maxAgeSeconds: Long?) =
        globalOutcome { admission.run { usage.refreshChecked(id, maxAgeSeconds) } }
    override suspend fun upsertAcpClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ) = globalOutcome { admission.run { acp.upsertChecked(id, name, environmentId, command, args, defaults) } }
    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?) =
        globalOutcome { admission.run { acp.probeChecked(id, cwd) } }
    override suspend fun deleteAcpClientConfig(id: String) =
        globalOutcome { admission.run { acp.deleteClientConfig(id) } }

    override suspend fun getMcpServers() = admission.read {
        refreshMcpAuthorizing()
        mcp.servers.value
    }
    override fun observeMcpServers() = admission.read { mcp.servers }
    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean) =
        globalOutcome { admission.run { edits.setMcpServerEnabled(serverName, enabled) } }
    override suspend fun reconnectMcpServer(serverName: String) =
        globalOutcome { admission.run { mcp.reconnect(serverName) } }
    override suspend fun logoutMcpServer(serverName: String) =
        globalOutcome { admission.run { login.logout(serverName, oauthStore) } }
    override suspend fun mcpClient(serverName: String): McpClient? = admission.read {
        remote.clients.value[serverName]
    }

    override suspend fun callMcpTool(
        client: McpClient,
        toolName: String,
        arguments: suspend () -> JsonObject,
    ): CallToolResult? {
        val tool = client.listTools().firstOrNull { it.toolName == toolName } ?: return null
        val parsedArguments = arguments()
        return globalOutcome {
            admission.run(cancelWithCaller = true) {
                val serverName = client.serverName
                val current = remote.clients.value[serverName]
                if (current == null) {
                    val code = when (unified.settings.value.mcpServers[serverName]?.enabled) {
                        null -> BusinessErrorCode.MCP_SERVER_NOT_FOUND
                        false -> BusinessErrorCode.MCP_SERVER_DISABLED
                        true -> BusinessErrorCode.UNAVAILABLE
                    }
                    throw globalRejection(code, "MCP server '$serverName' is not enabled or does not exist.")
                }
                if (current !== client) {
                    if (current.state.value == McpClientState.Healthy && current.listTools().none { it.toolName == toolName }) {
                        throw globalRejection(
                            BusinessErrorCode.MCP_TOOL_NOT_FOUND,
                            "MCP server '$serverName' has no tool named '$toolName'.",
                        )
                    }
                    throw globalRejection(
                        BusinessErrorCode.UNAVAILABLE,
                        "MCP server '$serverName' was replaced before tool '$toolName' was invoked.",
                    )
                }
                val raw = tool.call(parsedArguments)
                raw.validateImagePayloadBudget()
                raw
            }
        }
    }

    override suspend fun listProviders() = admission.read { providers.list() }
    override suspend fun getProviderCatalogs() = admission.read { providers.catalog.currentCatalogs() }
    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest) =
        globalOutcome { admission.run { providers.upsertApiKey(request) } }
    override suspend fun updateProvider(request: UpdateProviderRequest) =
        globalOutcome { admission.run { providers.update(request) } }
    override suspend fun deleteProvider(providerId: String) =
        globalOutcome { admission.run { providers.delete(providerId) } }
    override suspend fun testProviderConnection(providerId: String) =
        globalOutcome { admission.run { providers.testConnection(providerId) } }
    override suspend fun refreshProviderModelCatalog(providerId: String) =
        globalOutcome { admission.run { providers.catalog.refreshModelCatalog(providerId) } }

    override suspend fun getSettings() = admission.read { unified.settings.value }
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings) =
        globalOutcome { admission.run { edits.updateBackend(expect, update, providers, acp) } }

    override suspend fun runWebSearch(agentId: AgentId?, commands: SearchCommands) =
        globalOutcome {
            if (agentId == null) admission.run {
                search(commands, "global", BusinessErrorCode.UNAVAILABLE)
            } else sessions.withPersistedAgent(agentId) { record ->
                val settings = repository.getAgentStorage(agentId)?.getSettingsAtOrNull(Long.MAX_VALUE) ?: throw AgentNotFound()
                val id = settings.threadId.ifEmpty { settings.firstWindowId.ifEmpty { "agent:${record.rootAgentId}" } }
                search(commands, id, BusinessErrorCode.PROVIDER_UNAVAILABLE)
            }
        }

    private suspend fun search(commands: SearchCommands, sessionId: String, code: BusinessErrorCode): SearchResponse {
        val route = providers.execution.resolveWebSearchClient { rejectBusiness(code, it) }
            ?: rejectBusiness(code, "No Web Search provider is configured in Settings > Providers > Tool routing.")
        return try {
            client.searchForCli(commands, sessionId, route)
        } catch (failure: OpenAiResponseResultException) {
            val message = "Web search was requested, but processing and billing are uncertain."
            throw BusinessRejected(
                code = code,
                effect = BusinessEffect.Unknown,
                message = message,
                details = "$message ${failure.error.searchDiagnostic()}",
            )
        }
    }

    private fun OpenAiErrorResponse.searchDiagnostic(): String = buildList {
        val facts = diagnostic
        facts?.httpStatus?.let { add("HTTP $it") }
        fun field(name: String, vararg values: String?) {
            values.filterNotNull().distinct().forEach { add("$name=${escapeOpenAiDiagnosticText(it)}") }
        }
        field("requestId", facts?.requestId)
        field("oaiRequestId", facts?.oaiRequestId)
        field("cfRay", facts?.cfRay)
        field("code", error?.code, code, facts?.errorCode)
        field("type", error?.type, type, facts?.errorType)
        field("param", facts?.errorParam)
        field("message", error?.message, message, facts?.errorMessage)
        field("detail", detail)
    }.joinToString("; ")

    override suspend fun generateImage(
        agentId: AgentId?,
        arguments: ImageGenToolArguments,
    ): GeneratedImagePayload = globalOutcome {
        try {
            if (agentId == null) admission.run {
                val (target, model) = providers.execution.resolveImageClient() ?: throw globalRejection(
                    BusinessErrorCode.UNAVAILABLE,
                    "No Image Generation provider is configured in Settings > Providers > Tool routing.",
                )
                client.generateImageForCli(arguments, imageModel = model, target = target)
            } else sessions.withPersistedAgent(agentId) {
                val (target, model) = providers.execution.resolveImageClient()
                    ?: throw AgentProviderUnavailable("No Image Generation provider is configured.")
                client.generateImageForCli(arguments, imageModel = model, target = target)
            }
        } catch (failure: AgentProviderUnavailable) {
            rejectBusiness(BusinessErrorCode.PROVIDER_UNAVAILABLE, failure.message)
        } catch (failure: ImagePayloadInputRejected) {
            rejectBusiness(
                BusinessErrorCode.INVALID_REQUEST,
                failure.message?.takeIf(String::isNotBlank) ?: "Image request was rejected.",
            )
        } catch (failure: ImagePayloadProviderFailed) {
            throw BusinessRejected(
                BusinessErrorCode.PROVIDER_FAILED,
                BusinessEffect.Unknown,
                message = failure.message?.takeIf(String::isNotBlank) ?: "Image generation failed.",
            )
        }
    }

    override suspend fun startOAuthAttempt(target: OAuthTarget) = oauthOutcome { oauthStore.startAttempt(target) }
    override suspend fun validateOAuthResume(ref: AttemptRef, target: CliOAuthResumeTarget) {
        val expected = when (target) {
            is CliOAuthResumeTarget.ProviderLogin -> OAuthTarget.OpenAi(
                target.reloginProviderId?.let { OpenAiOAuthTarget.Relogin(it) } ?: OpenAiOAuthTarget.CreateNew(),
            )
            is CliOAuthResumeTarget.McpLogin -> OAuthTarget.Mcp(target.serverName)
            is CliOAuthResumeTarget.McpAdd -> OAuthTarget.Mcp(target.serverName)
        }
        oauthStore.readAttempt(ref, expectedTarget = expected)
    }
    override suspend fun getOAuthAttempt(ref: AttemptRef) = oauthStore.readAttempt(ref)
    override fun observeOAuthAttempt(ref: AttemptRef) = oauthStore.observeAttempt(ref)
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) = oauthStore.releasePending(ref)
}
