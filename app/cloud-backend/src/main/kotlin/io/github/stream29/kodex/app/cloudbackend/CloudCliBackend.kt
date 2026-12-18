package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.CliOAuthResumeTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommitPage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCompactionStatus

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks.Validation
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.server.toAgentStateValue
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerChange
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliAgentConfigChange
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOperationRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.canBeUnqualifiedCwd
import io.github.stream29.kodex.app.cloudbackend.cli.core.isTombstoneEnvironment
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliAgentSnapshot
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.CliOAuthBackend
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.matchCwdEnvironment
import io.github.stream29.kodex.env.workspace.parseQualifiedCwd
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentControlThrowRequest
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
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.rpc.server.AgentProviderUnavailable
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

internal class CloudCliBackend(
    private val services: BackendServices,
    private val turnStore: TurnStore,
    private val terminals: CloudTerminalOperations,
    private val connectStore: CloudEnvironmentConnectStore,
    private val oauthStore: PostgresOAuthAttemptStore,
    private val backendUrl: () -> String,
    override val clock: Clock,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
) : CliCoreBackend, CliOAuthBackend {
    private val agent get() = services.agent
    private val global get() = services.global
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

    private suspend inline fun <T> askOutcome(call: () -> T): T = try {
        globalOutcome { call() }
    } catch (failure: AgentOperationRejected) {
        rejectBusiness(failure.code, failure.message, failure)
    }

    override suspend fun createAskUserWithEpoch(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ) = askOutcome { agent.createAskUserWithRevertClock(agentId, BusinessRequests.CreateAsk(arguments, deliveryMode)) }
    override suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId) =
        askOutcome { agent.readAskUserAtCurrentEpoch(agentId, askId) }
    override suspend fun listAskUsers(agentId: AgentId?) = askOutcome { agent.listAskUsers(agentId) }
    override suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, expectedEpoch: RevertClock, response: RequestUserInputResponse,
    ): AskUserEntry = askOutcome { agent.submitAskUserAnswer(agentId, askId, BusinessRequests.SubmitAnswer(expectedEpoch, response)) }

    override suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String, message: String) =
        globalOutcome { global.createSchedule(agentId, trigger, description, message) }
    override suspend fun listSchedules(agentId: AgentId) =
        globalOutcome { global.listSchedules(agentId) }
    override suspend fun listAllSchedules() = global.listAllSchedules()
    override suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ) = globalOutcome { global.updateSchedule(scheduleId, trigger, description, message, enabled) }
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

    override suspend fun listAgents(query: AgentCatalogQuery) = global.listAgents(query)
    override suspend fun renameAgent(agentId: AgentId, name: String) = agent.renameAgent(agentId, name)
    override suspend fun readAgentCommits(
        agentId: AgentId, types: Set<AgentCommitType>, from: Int, to: Int?,
        first: Int?, last: Int?, expectedEpoch: RevertClock?,
    ) = services.sessionRepository.readAgentCommits(agentId, types, from, to, first, last, expectedEpoch)

    override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot {
        val storage = storage(agentId)
        val head = agent.getHead(agentId)
        val settings = storage.getSettingsAt(head.headIndex)
        val meta = storage.getLlmRequestMetaAtOrNull(head.headIndex)
        val position = storage.getStateAt(head.revertClock, head.headIndex).toAgentStateValue()
        val status = agent.getAgentStatusSnapshot(agentId)
        val isRoot = status.parentAgentId == null
        val lifecycle = if (isRoot) services.sessionRepository.getEntry(agentId).lifecycle else null
        if (storage.currentHead().revertClock != head.revertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
        return CliAgentSnapshot(
            latestIndex = head.headIndex,
            settings = settings.copy(name = services.sessionRepository.getAgentName(agentId).orEmpty()),
            state = if (status.active) AgentStateValue.Running(position) else position,
            tokenMeta = meta,
            lifecycle = lifecycle,
            revertClock = head.revertClock,
            turnClock = status.turnClock.value,
            currentStopEventId = status.currentStopEventId,
            lastStopEventId = status.lastStopEventId,
            nextStopEventId = status.nextStopEventId,
            completionEventId = status.completionEventId,
        )
    }

    override suspend fun readAgentCwd(agentId: AgentId): AgentCwd? =
        services.sessionRepository.getAgentCwd(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)

    override suspend fun appendMessageCommit(agentId: AgentId, message: String) = agent.appendMessageCommit(agentId, message)

    override suspend fun setAgentConfig(agentId: AgentId, commandId: String, change: CliAgentConfigChange, resume: Boolean): io.github.stream29.kodex.rpc.models.TurnControlAccepted {
        val storage = storage(agentId)
        val head = storage.currentHead()
        val previous = storage.getSettingsAt(head.headIndex)
        val old = previous.runner.providerConfig
        val workspace = change.cwd?.let { raw ->
            if (canBeUnqualifiedCwd(raw)) return@let ExecutionWorkspace(raw)
            val named = parseQualifiedCwd(raw)
                ?: throw CliOperationRejected("InvalidWorkspace", "Expected <env_name>:<path> or a nonblank path.")
            when (val match = environmentBridge.getEnvironments().filterNot(::isTombstoneEnvironment)
                .matchCwdEnvironment(named.environmentName) { it.displayName }) {
                is CwdEnvironmentMatch.Unique -> ExecutionWorkspace(named.path, match.environment.environmentId.value)
                CwdEnvironmentMatch.Unknown ->
                    throw CliOperationRejected("InvalidWorkspace", "Unknown environment '${named.environmentName}'.")
                CwdEnvironmentMatch.Ambiguous ->
                    throw CliOperationRejected("InvalidWorkspace", "Ambiguous environment '${named.environmentName}'.")
            }
        }
        val preflightCwd = workspace?.let {
            if (it.path.isBlank()) throw CliOperationRejected("InvalidWorkspace", "Working directory is blank.")
            AgentCwd(it.environmentId ?: previous.cwd.environmentId, it.path)
        } ?: previous.cwd
        if (change.hasAcpOptions && change.hasResponsesOptions) {
            throw CliOperationRejected("Unsupported", "Provider and model options cannot be used with ACP options.")
        }
        val (config, runnerChange) = when {
            change.hasAcpOptions -> {
                val oldAcp = old as? AgentProviderConfig.Acp
                val id = change.acpClientId ?: oldAcp?.clientConfigId
                    ?: throw CliOperationRejected("AcpEnvironmentMismatch", "Specify --acp-client to select an ACP profile.")
                val overrides = oldAcp?.takeIf { it.clientConfigId == id }?.configOverrides.orEmpty().toMutableMap()
                for ((name, value) in change.acpOverrides) {
                    if (value == null) overrides.remove(name) else overrides[name] = value
                }
                AgentProviderConfig.Acp(id, overrides) to if (change.acpClientId == null) {
                    RunnerPatch.AcpOptions(change.acpOverrides)
                } else {
                    ExecutionRunnerTarget.Acp(id, overrides)
                }
            }
            change.hasResponsesOptions -> resolveProviderChange(old, change)
            else -> old to null
        }
        val validator = CloudExecutionTargetValidator(
            environmentBridge,
            findAcpClient = { id -> global.listAcpClientConfigs().firstOrNull { it.id == id } },
            resolveResponses = services.providerStore::resolveResponses,
            resolveGemini = services.providerStore::resolveGemini,
        )
        val validated = when (val result = validator.validate(previous, preflightCwd, config)) {
            is Validation.Rejected -> throw CliOperationRejected(result.reason.name, result.detail)
            is Validation.Accepted -> result
        }
        // Preflight never owns the Turn; the worker validates again under its own guard.
        val intent = try {
            when (runnerChange) {
                null -> ExecutionConfigurationIntent.Workspace(requireNotNull(workspace))
                is RunnerPatch -> workspace?.let { ExecutionConfigurationIntent.Target(it, runnerChange) } ?: runnerChange
                is ExecutionRunnerTarget -> ExecutionConfigurationIntent.Target(workspace, runnerChange)
            }
        } finally {
            validated.releaseGuard?.invoke()
        }
        return agent.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, head.revertClock, intent, resume))
    }

    private suspend fun resolveProviderChange(
        previous: AgentProviderConfig,
        change: CliAgentConfigChange,
    ): Pair<AgentProviderConfig, ExecutionRunnerChange> {
        val currentGemini = previous as? AgentProviderConfig.Gemini
        val explicitProvider = change.providerId
        val requestedId = explicitProvider ?: currentGemini?.providerId
        val entry = requestedId?.let { id -> global.getProviderCatalogs().firstOrNull { it.provider.id == id } }
        val isGemini = if (explicitProvider == null) currentGemini != null
            else entry?.provider?.protocol == ProviderProtocol.GeminiInteractions
        if (isGemini) {
            if (change.reasoningEffort != null || change.serviceTier != null) {
                throw CliOperationRejected(
                    "Unsupported",
                    "Gemini Interactions does not support --reasoning-effort or --service-tier.",
                )
            }
            val inheritedModel = currentGemini?.takeIf { it.providerId == requestedId }?.model
            val selected = entry?.chooseGemini(change.model ?: inheritedModel) ?: throw CliOperationRejected(
                "Unsupported",
                "Gemini provider '$requestedId' is unavailable or does not support the requested model.",
            )
            return selected to if (explicitProvider == null) RunnerPatch.GeminiPatch(selected.model)
            else ExecutionRunnerTarget.Gemini(selected.providerId, selected.model)
        }

        val patch = RunnerPatch.ResponsesPatch(
            providerId = explicitProvider,
            model = change.model,
            reasoningEffort = change.reasoningEffort,
            serviceTier = change.serviceTier,
        )
        val previousResponses = previous as? AgentProviderConfig.Responses
        val providerId = explicitProvider ?: previousResponses?.providerId
        val selected = services.providerStore.resolveResponses(previousResponses, patch) ?: throw CliOperationRejected(
            "Unsupported",
            providerId?.let { "Responses provider '$it' is unavailable or does not support the requested configuration." }
                ?: "No available provider supports the requested Responses configuration.",
        )
        return selected to patch
    }

    override suspend fun spawnSubagent(request: SubagentSpawnRequest) = agent.spawnSubagent(request)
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
        var end = head.headIndex
        while (end >= 0) {
            val notes = storage.getLastCommitsIn(0..end, AgentCommitType.MessageCommitTypes, 64, head.revertClock)
            if (notes.isEmpty()) break
            val receipt = notes.lastOrNull { (it.commit as? StableMessageCommit)?.compaction?.commandId == commandId }
            if (receipt != null) return CliCompactionStatus(receipt)
            end = notes.first().index - 1
        }
        // An absent command alone is not evidence of completion.
        return CliCompactionStatus(queued = turnStore.listRawControlsWithVersion(agentId).entries.any {
            val command = (it as? QueuedControlEntry.Valid)?.control
            command is TurnControl.Compact && command.commandId == commandId
        })
    }

    override suspend fun clearPendingTools(agentId: AgentId, commandId: String, includeAwaits: Boolean, resume: Boolean) =
        agent.clearPending(agentId, TurnControlRequests.ClearPending(commandId, targetEpoch = null, includeAwaits = includeAwaits, resume = resume))
    override suspend fun revertAgent(agentId: AgentId, commandId: String, expectedEpoch: RevertClock, untilExclusive: Int, resume: Boolean) =
        agent.revertTo(agentId, TurnControlRequests.RevertTo(commandId, expectedEpoch, untilExclusive, resume))
    override suspend fun getActiveTurnLeaseId(agentId: AgentId) =
        (turnStore.getTurnState(agentId) as? TurnState.Active)?.leaseId
    override suspend fun stopAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?) =
        agent.stop(agentId, AgentControlStopRequest(expectedLeaseId))
    override suspend fun throwAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String) =
        agent.throwTurn(agentId, AgentControlThrowRequest(expectedLeaseId, message))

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
    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest) =
        globalOutcome { global.upsertApiKeyProvider(request) }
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
            if (agentId == null) services.providerTools.runGlobalWebSearch(commands) else try {
                agent.runWebSearch(agentId, commands)
            } catch (failure: AgentProviderUnavailable) {
                rejectBusiness(BusinessErrorCode.PROVIDER_UNAVAILABLE, failure.message, failure)
            }
        }

    override suspend fun startOAuthAttempt(target: OAuthTarget) = oauthOutcome { oauthStore.start(target) }
    override suspend fun validateOAuthResume(ref: AttemptRef, target: CliOAuthResumeTarget) {
        val expected = when (target) {
            is CliOAuthResumeTarget.ProviderLogin -> OAuthTarget.OpenAi(
                target.reloginProviderId?.let { OpenAiOAuthTarget.Relogin(it) } ?: OpenAiOAuthTarget.CreateNew(),
            )
            is CliOAuthResumeTarget.McpLogin -> OAuthTarget.Mcp(target.serverName)
            is CliOAuthResumeTarget.McpAdd -> OAuthTarget.Mcp(target.serverName)
        }
        oauthStore.read(ref, expectedTarget = expected)
    }
    override suspend fun getOAuthAttempt(ref: AttemptRef) = oauthStore.read(ref)
    override fun observeOAuthAttempt(ref: AttemptRef) = oauthStore.observe(ref)
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) = oauthStore.cancel(ref, pendingOnly = true)
}

internal suspend fun SessionApplicationService.readAgentCommits(
    agentId: AgentId, types: Set<AgentCommitType>, from: Int, to: Int?,
    first: Int?, last: Int?, expectedEpoch: RevertClock?,
): CliCommitPage = withAgentReadSnapshot(agentId) {
    val head = storage.currentHead()
    if (expectedEpoch != null && expectedEpoch != head.revertClock) {
        throw RevertClockMismatchException(expectedEpoch, head.revertClock)
    }
    val range = from..minOf(to ?: head.headIndex, head.headIndex)
    if (range.isEmpty()) return@withAgentReadSnapshot CliCommitPage(head, range, emptyList(), hasMore = false)
    val limit = first ?: last ?: 20
    // Storage selects distinct indices after filtering and always returns ascending (index, ordinal).
    val commits = if (first != null) {
        storage.getFirstCommitsIn(range, types, limit + 1, expectedRevertClock = head.revertClock)
    } else {
        storage.getLastCommitsIn(range, types, limit + 1, expectedRevertClock = head.revertClock)
    }
    val groups = commits.groupBy { it.index }.values.toList()
    val visible = if (first != null) groups.take(limit) else groups.takeLast(limit)
    CliCommitPage(head, range, visible, hasMore = groups.size > limit)
} ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
