package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.CliOAuthResumeTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks.Validation
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliAgentConfigChange
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOperationRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.canBeUnqualifiedCwd
import io.github.stream29.kodex.app.cloudbackend.cli.core.isTombstoneEnvironment
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliAgentSnapshot
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.CliOAuthBackend
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.matchCwdEnvironment
import io.github.stream29.kodex.env.workspace.parseQualifiedCwd
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.server.AgentAskDisabled
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

internal class CloudCliBackend(
    private val services: BackendServices,
    private val turnStore: TurnStore,
    private val terminals: CloudTerminalOperations?,
    private val connectStore: CloudEnvironmentConnectStore,
    private val oauthStore: RedisOAuthAttemptStore,
    private val backendUrl: () -> String,
    override val clock: Clock,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
) : CliCoreBackend, CliOAuthBackend {
    private val agent get() = services.agent
    private val global get() = services.global
    private val oauth get() = services.oauthAttempts
    override val publicBackendUrl: String? get() = backendUrl().takeIf(String::isNotEmpty)

    override suspend fun getEnvironments() = global.getEnvironments()
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest) =
        globalOutcome {
            connectStore.issueConnectCommand(publicBackendUrl ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE), request)
        }
    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String) =
        globalOutcome { global.renameEnvironment(environmentId, displayName) }
    override suspend fun revokeEnvironment(environmentId: EnvironmentId) = global.revokeEnvironment(environmentId)

    override suspend fun listEnvironmentShells(environmentId: EnvironmentId) =
        globalOutcome { global.listEnvironmentShells(environmentId) }
    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest) =
        globalOutcome { global.upsertEnvironmentShell(request) }
    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest) =
        globalOutcome { global.deleteEnvironmentShell(request) }
    override suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest) =
        globalOutcome { global.setEnvironmentDefaultShell(request) }
    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId) =
        globalOutcome { global.refreshEnvironmentShells(environmentId) }

    private fun terminals() = terminals ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
    override suspend fun spawnEnvironmentTerminal(host: AgentCliHostKey?, request: EnvironmentTerminalSpawnRequest) =
        terminals().spawn(host, request)
    override suspend fun listEnvironmentTerminals(environmentName: String?) = terminals().list(environmentName)
    override suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef) = terminals().details(ref)
    override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
        terminals().read(ref, offset, limit)
    override suspend fun writeEnvironmentTerminal(
        host: AgentCliHostKey?, ref: EnvironmentTerminalRef, request: EnvironmentTerminalWriteRequest,
    ) = terminals().write(host, ref, request)
    override suspend fun killEnvironmentTerminal(host: AgentCliHostKey?, ref: EnvironmentTerminalRef) =
        terminals().kill(host, ref)

    private suspend inline fun <T> askOutcome(call: () -> T): T = globalOutcome {
        try {
            call()
        } catch (failure: AgentAskDisabled) {
            rejectBusiness(BusinessErrorCode.ASK_DISABLED, cause = failure)
        }
    }

    override suspend fun createAskUser(agentId: AgentId, arguments: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
        askOutcome { agent.createAskUser(agentId, BusinessRequests.CreateAsk(arguments, deliveryMode)) }
    override suspend fun createAskUserWithEpoch(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ) = askOutcome { agent.createAskUserWithRevertClock(agentId, BusinessRequests.CreateAsk(arguments, deliveryMode)) }
    override suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId) =
        askOutcome { agent.readAskUserAtCurrentEpoch(agentId, askId) }
    override suspend fun readAskUserAtEpoch(agentId: AgentId, askId: AskId, expectedRevertClock: RevertClock) =
        askOutcome { agent.readAskUserAtEpoch(agentId, askId, expectedRevertClock) }
    override suspend fun listAskUsers(agentId: AgentId) = listAskUsersWithEpoch(agentId).first
    override suspend fun listAskUsersWithEpoch(agentId: AgentId): Pair<List<AskUserEntry>, RevertClock> {
        val head = agent.getHead(agentId)
        val storage = storage(agentId)
        val entries = storage.getAskUsersAt(head.headIndex)
        if (storage.currentHead().revertClock != head.revertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
        return entries to head.revertClock
    }
    override suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, expectedEpoch: RevertClock, response: RequestUserInputResponse,
    ): AskUserEntry = agent.submitAskUserAnswer(agentId, askId, BusinessRequests.SubmitAnswer(expectedEpoch, response))

    override suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String) =
        globalOutcome { global.createSchedule(agentId, trigger, description) }
    override suspend fun listSchedules(agentId: AgentId) =
        globalOutcome { global.listSchedules(agentId) }
    override suspend fun listAllSchedules() = global.listAllSchedules()
    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) =
        globalOutcome { global.updateSchedule(scheduleId, trigger, description) }
    override suspend fun deleteSchedule(scheduleId: Long) = global.deleteSchedule(scheduleId)

    override suspend fun getSessionCatalog(includeArchived: Boolean) = global.getSessionCatalog(includeArchived)
    override suspend fun isRootAgent(agentId: AgentId) = global.isRootAgent(agentId)
    override suspend fun spawnSession(request: SessionSpawnRequest) =
        globalMarkerOutcome { global.spawnSession(request) }
    override suspend fun renameSession(rootAgentId: AgentId, name: String) = agent.renameSession(rootAgentId, name)
    override suspend fun archiveSession(rootAgentId: AgentId) =
        globalMarkerOutcome { global.archiveSession(rootAgentId) }
    override suspend fun unarchiveSession(rootAgentId: AgentId) =
        globalMarkerOutcome { global.unarchiveSession(rootAgentId) }
    override suspend fun deleteSession(rootAgentId: AgentId) =
        globalMarkerOutcome { global.deleteSession(rootAgentId) }

    private suspend fun storage(agentId: AgentId) =
        services.sessionRepository.getAgentStorage(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)

    override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot {
        val storage = storage(agentId)
        val head = agent.getHead(agentId)
        val settings = storage.getSettingsAt(head.headIndex)
        val meta = storage.getLlmRequestMetaAtOrNull(head.headIndex)
        val state = storage.getStateAt(head.revertClock, head.headIndex)
        val status = agent.getAgentStatusSnapshot(agentId)
        val isRoot = status.parentAgentId == null
        val completion = if (isRoot) null else services.sessionRepository.getAgentRecord(agentId)?.completionStatus
        val lifecycle = if (isRoot) services.sessionRepository.getEntry(agentId).lifecycle else null
        if (storage.currentHead().revertClock != head.revertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
        return CliAgentSnapshot(
            latestIndex = head.headIndex,
            settings = settings,
            running = status.active,
            tokenMeta = meta,
            completionStatus = completion,
            lifecycle = lifecycle,
            hasError = state == AgentState.Error,
            revertClock = head.revertClock,
            active = status.active,
            turnClock = status.turnClock.value,
            currentStopEventId = status.currentStopEventId,
            lastStopEventId = status.lastStopEventId,
            nextStopEventId = status.nextStopEventId,
            completionEventId = if (isRoot) null else status.completionEventId,
        )
    }

    override suspend fun readAgentCwd(agentId: AgentId): AgentCwd? =
        services.sessionRepository.getAgentCwd(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)

    override suspend fun appendMessageCommit(agentId: AgentId, message: String) = agent.appendMessageCommit(agentId, message)

    override suspend fun setAgentConfig(agentId: AgentId, commandId: String, change: CliAgentConfigChange): io.github.stream29.kodex.rpc.models.TurnControlAccepted {
        val storage = storage(agentId)
        val head = storage.currentHead()
        val previous = storage.getSettingsAt(head.headIndex)
        val old = previous.runner.providerConfig
        val cwd = change.cwd?.let { raw ->
            val named = parseQualifiedCwd(raw)
            if (named == null) previous.cwd.copy(path = raw)
            else when (val match = environmentBridge.getEnvironments().filterNot(::isTombstoneEnvironment)
                .matchCwdEnvironment(named.environmentName) { it.displayName }) {
                is CwdEnvironmentMatch.Unique -> AgentCwd(match.environment.environmentId.value, named.path)
                CwdEnvironmentMatch.Unknown -> if (canBeUnqualifiedCwd(raw)) previous.cwd.copy(path = raw)
                    else throw CliOperationRejected("InvalidWorkspace", "Unknown environment '${named.environmentName}'.")
                CwdEnvironmentMatch.Ambiguous ->
                    throw CliOperationRejected("InvalidWorkspace", "Ambiguous environment '${named.environmentName}'.")
            }
        } ?: previous.cwd
        val config = when {
            change.hasAcpOptions -> {
                val oldAcp = old as? AgentProviderConfig.Acp
                val id = change.acpClientId ?: oldAcp?.clientConfigId
                    ?: throw CliOperationRejected("AcpEnvironmentMismatch", "Specify --acp-client to select an ACP profile.")
                val overrides = oldAcp?.takeIf { it.clientConfigId == id }?.configOverrides.orEmpty().toMutableMap()
                for ((name, value) in change.acpOverrides) {
                    if (value == null) overrides.remove(name) else overrides[name] = value
                }
                AgentProviderConfig.Acp(id, overrides)
            }
            change.hasResponsesOptions -> {
                val base = (old as? AgentProviderConfig.Responses)?.toSelection()
                    ?: (getSettings().newSession.providerConfig as? AgentProviderSelection.Responses)
                    ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
                AgentProviderConfig.Responses(
                    providerId = change.providerId ?: base.providerId ?: services.providerStore.defaultLlmProviderId()
                        ?: throw CliOperationRejected("TargetUnavailable", "No Responses provider is configured."),
                    model = change.model ?: base.model,
                    reasoningEffort = change.reasoningEffort ?: base.reasoningEffort,
                    serviceTier = change.serviceTier ?: base.serviceTier,
                )
            }
            else -> old
        }
        val validator = CloudExecutionTargetValidator(
            environmentBridge,
            findAcpClient = { id -> global.listAcpClientConfigs().firstOrNull { it.id == id } },
            providerAvailable = { services.providerStore.resolveLlmExecutionTarget(it) != null },
        )
        val validated = when (val result = validator.validate(previous, cwd, config)) {
            is Validation.Rejected -> throw CliOperationRejected(result.reason.name, result.detail)
            is Validation.Accepted -> result
        }
        // Preflight never owns the Turn; the worker validates again under its own guard.
        val intent = try {
            // Keep the caller's path in the intent. The worker owns authoritative normalization,
            // including resolution against the current workspace for relative same-host paths.
            val targetCwd = cwd
            when {
                !change.hasAcpOptions && !change.hasResponsesOptions -> ExecutionConfigurationIntent.Patch.Workspace(targetCwd)
                change.cwd == null && change.acpClientId == null && change.hasAcpOptions ->
                    ExecutionConfigurationIntent.Patch.AcpOptions(change.acpOverrides)
                else -> ExecutionConfigurationIntent.Target(targetCwd, when (val target = validated.normalizedConfig) {
                    is AgentProviderConfig.Acp -> ExecutionRunnerTarget.Acp(target.clientConfigId, target.configOverrides)
                    is AgentProviderConfig.Responses -> {
                        val current = previous.runner as? AgentRunnerSettings.Responses
                            ?: AgentRunnerSettings.Responses(target)
                        ExecutionRunnerTarget.Responses(
                            model = target.model, providerId = target.providerId,
                            reasoning = current.reasoning.copy(effort = target.reasoningEffort), serviceTier = target.serviceTier,
                            toolChoice = current.toolChoice, parallelToolCalls = current.parallelToolCalls, include = current.include,
                            text = current.text, promptCacheKey = current.promptCacheKey,
                        )
                    }
                })
            }
        } finally {
            validated.releaseGuard?.invoke()
        }
        return agent.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, head.revertClock, intent))
    }

    override suspend fun spawnSubagent(request: SubagentSpawnRequest) = agent.spawnSubagent(request)
    override suspend fun submitAgentMessage(
        agentId: AgentId, commandId: String, content: List<ContentItem>, expectedInvocationId: String?,
    ) = agent.submit(agentId, TurnControlRequests.Submit(commandId, content, expectedInvocationId = expectedInvocationId))
    override suspend fun resumeAgent(agentId: AgentId, commandId: String) =
        agent.resume(agentId, TurnControlRequests.AtEpoch(commandId, targetEpoch = null))
    override suspend fun compactAgent(agentId: AgentId, commandId: String) =
        agent.compact(agentId, TurnControlRequests.AtEpoch(commandId, targetEpoch = null))
    override suspend fun clearPendingTools(agentId: AgentId, commandId: String) =
        agent.clearPending(agentId, TurnControlRequests.AtEpoch(commandId, targetEpoch = null))
    override suspend fun getActiveTurnLeaseId(agentId: AgentId) =
        (turnStore.getTurnState(agentId) as? TurnState.Active)?.leaseId
    override suspend fun stopAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?) =
        agent.stop(agentId, AgentControlStopRequest(expectedLeaseId))
    override suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
        expectedInvocationId: String?,
    ) = agent.completeAgent(agentId, BusinessRequests.CompleteAgent(outcome, reason, expectedInvocationId))

    override suspend fun reopenAgent(agentId: AgentId) = agent.reopenAgent(agentId)
    override suspend fun forkAgent(agentId: AgentId) = globalMarkerOutcome { global.forkAgent(agentId) }

    override suspend fun listAcpEnvironments() = global.listAcpEnvironments()
    override suspend fun listAcpClientConfigs() = global.listAcpClientConfigs()
    override suspend fun getAcpClientAccountUsage(id: String) = globalOutcome { global.getAcpClientAccountUsage(id) }
    override suspend fun refreshAcpClientAccountUsage(id: String, maxAgeSeconds: Long?) =
        globalOutcome { global.refreshAcpClientAccountUsage(id, maxAgeSeconds) }
    override suspend fun upsertAcpClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
    ) = globalOutcome { global.upsertAcpClientConfig(id, name, environmentId, command, args, defaults) }
    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?) =
        globalOutcome { global.probeAcpClientConfigOptions(id, cwd) }
    override suspend fun deleteAcpClientConfig(id: String) =
        globalOutcome { global.deleteAcpClientConfig(id) }

    override suspend fun getMcpServers() = global.getMcpServers()
    override fun observeMcpServers() = global.getMcpServersFlow()
    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean) =
        globalOutcome { global.setMcpServerEnabled(serverName, enabled) }
    override suspend fun reconnectMcpServer(serverName: String) =
        globalOutcome { global.reconnectMcpServer(serverName) }
    override suspend fun logoutMcpServer(serverName: String) =
        globalOutcome { global.logoutMcpServer(serverName) }
    override suspend fun listMcpTools() = global.listMcpTools()
    override suspend fun callMcpTool(serverName: String, toolName: String, arguments: JsonObject) =
        globalOutcome { global.callMcpTool(serverName, toolName, arguments) }

    override suspend fun listProviders() = global.listProviders()
    override suspend fun getProviderCatalogs() = global.getProviderCatalogs()
    override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest) =
        globalOutcome { global.upsertCodexApiProvider(request) }
    override suspend fun updateProvider(request: UpdateProviderRequest) =
        globalOutcome { global.updateProvider(request) }
    override suspend fun deleteProvider(providerId: String) =
        globalOutcome { global.deleteProvider(providerId) }
    override suspend fun testProviderConnection(providerId: String) =
        globalOutcome { global.testProviderConnection(providerId) }
    override suspend fun refreshProviderModelCatalog(providerId: String) =
        globalOutcome { global.refreshProviderModelCatalog(providerId) }

    override suspend fun getSettings() = global.getSettings()
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings) =
        globalOutcome { global.compareAndSetSettings(expect, update) }
    override suspend fun getFrontendSettings() = global.getFrontendSettings()
    override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings) =
        globalOutcome { global.compareAndSetFrontendSettings(expect, update) }

    override suspend fun runWebSearch(agentId: AgentId?, commands: SearchCommands) =
        globalOutcome {
            if (agentId == null) services.providerTools.runGlobalWebSearch(commands) else agent.runWebSearch(agentId, commands)
        }

    override suspend fun startOAuthAttempt(target: OAuthTarget) = oauthOutcome { oauth.start(target, oauthStore) }
    override suspend fun validateOAuthResume(ref: AttemptRef, target: CliOAuthResumeTarget) {
        val expected = when (target) {
            is CliOAuthResumeTarget.ProviderLogin -> OAuthTarget.OpenAi(
                target.reloginProviderId?.let { OpenAiOAuthTarget.Relogin(it) } ?: OpenAiOAuthTarget.CreateNew(),
            )
            is CliOAuthResumeTarget.McpLogin -> OAuthTarget.Mcp(target.serverName)
            is CliOAuthResumeTarget.McpAdd -> OAuthTarget.Mcp(target.serverName)
        }
        oauthStore.read(ref, oauth, expectedTarget = expected)
    }
    override suspend fun getOAuthAttempt(ref: AttemptRef) = oauthStore.read(ref, oauth)
    override fun observeOAuthAttempt(ref: AttemptRef) = oauthStore.observe(ref, oauth)
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) = oauth.releasePending(ref, oauthStore)
}
