package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.AgentProviderUnavailable
import io.github.stream29.kodex.agentsession.AgentStatusSnapshot
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.CreationConditions
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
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
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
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
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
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
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.mcp.contract.McpClient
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
import io.github.stream29.kodex.rpc.models.CompareAndSetTenantSettingsRequest
import io.github.stream29.kodex.rpc.models.CompareAndSetUserSettingsRequest
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.SaveMcpServerRequest
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.terminal.TerminalService
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject

private const val ProviderPreferencesHint = "Check Settings > User > Shared settings > Provider preferences."

internal class CloudCliBackend(
    private val database: PostgresDatabase,
    private val admission: CloudAdmission,
    private val sessions: SessionOperations,
    private val schedules: ScheduleService,
    private val providers: ProviderManager,
    private val unified: PostgresUnifiedSettingsStore,
    private val hooks: PostgresUserNotificationHookStore,
    private val mcpStore: PostgresMcpServerStore,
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

    private val user: UserContext get() = currentUser()

    override suspend fun getEnvironments() = admission.read { environmentBridge.getEnvironments() }
    override suspend fun getEnvironmentsForCwdDisplay() =
        admission.read { connectStore.snapshot(user) }
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest) =
        globalOutcome {
            connectStore.createConnectCommand(
                user, user.requireWriteOwner(request.scope), publicBackendUrl ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE), request,
            )
        }

    private suspend fun <T> environmentWrite(id: EnvironmentId, scope: ResourceScope?, write: suspend () -> T) =
        globalOutcome { admission.run {
            connectStore.requireEnvironment(user, id, user.requireWriteOwner(scope))
            write()
        } }

    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String, scope: ResourceScope) =
        environmentWrite(environmentId, scope) { connectStore.renameChecked(user, environmentId, displayName) }
    override suspend fun revokeEnvironment(environmentId: EnvironmentId, scope: ResourceScope) =
        environmentWrite(environmentId, scope) { connectStore.revoke(user, environmentId) }

    override suspend fun listEnvironmentShells(environmentId: EnvironmentId) =
        globalOutcome { admission.read {
            connectStore.requireEnvironment(user, environmentId)
            shells.list(environmentId)
        } }
    override suspend fun upsertEnvironmentShell(
        environmentId: EnvironmentId,
        name: String,
        mode: UpsertEnvironmentShellMode,
        base: String?,
        script: String?,
        description: String?,
        scope: ResourceScope,
    ) = environmentWrite(environmentId, scope) { shells.upsert(environmentId, name, mode, base, script, description) }
    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest) =
        environmentWrite(request.environmentId, request.scope) { shells.removeDerived(request) }
    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId, scope: ResourceScope) =
        environmentWrite(environmentId, scope) { shells.refresh(environmentId) }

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
    ) = globalOutcome { admission.read { agent.readAgentCommits(agentId, types, from, to, first, last, expectedEpoch) } }

    override suspend fun readCreationFacts(agentId: AgentId) =
        sessions.readCreationFacts(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)

    override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot =
        readAgentSnapshot(agentId, forStatus = false)

    override suspend fun readAgentStatusSnapshot(agentId: AgentId): CliAgentSnapshot =
        readAgentSnapshot(agentId, forStatus = true)

    private suspend fun readAgentSnapshot(agentId: AgentId, forStatus: Boolean): CliAgentSnapshot {
        val initial = agent.getHead(agentId)
        val storage = storage(agentId)
        var head = initial
        var sampled: AgentStatusSnapshot? = null
        if (forStatus && initial.headIndex > 0L) {
            // A main-track append can retire pending tools between reading the head and sampling the lease.
            for (attempt in 1..3) {
                val candidate = agent.getAgentStatusSnapshot(agentId)
                val frontier = storage.currentMainTrackFrontier()
                if (frontier.revertClock != initial.revertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
                if (frontier.mainTrackIndex <= head.headIndex) {
                    sampled = candidate
                    break
                }
                if (attempt == 3) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                delay(Random.nextLong(1, 6))
                head = storage.currentHead()
                if (head.revertClock != initial.revertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
            }
        }
        val core = agent.snapshot(agentId, AgentSnapshotQuery.Core(head)).core
        val status = sampled ?: agent.getAgentStatusSnapshot(agentId)
        val isRoot = status.parentAgentId == null
        val lifecycle = if (isRoot) repository.readRootLifecycle(agentId) else null
        val position = core.state.value.durablePosition
        if (storage.currentHead().revertClock != initial.revertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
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

    override suspend fun requireMediaAgent(agentId: AgentId) {
        database.requireAgentOwner(agentId, AgentAction.Media)
    }

    override suspend fun readAgentCwd(agentId: AgentId): AgentCwd {
        database.requireAgentOwner(agentId, AgentAction.Media)
        val cwd = repository.getAgentCwd(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        connectStore.requireEnvironment(user, EnvironmentId(cwd.environmentId))
        return cwd
    }

    override suspend fun commitProgress(agentId: AgentId, commandId: String, message: String) =
        agent.commitProgress(agentId, commandId, message)

    override suspend fun setAgentConfig(agentId: AgentId, commandId: String, change: CliAgentConfigChange, resume: Boolean): io.github.stream29.kodex.rpc.models.TurnControlAccepted {
        val owner = database.requireAgentOwner(agentId, AgentAction.Configure)
        val storage = storage(agentId)
        val head = storage.currentHead()
        val previous = storage.getSettingsAt(head.headIndex)
        val old = previous.runner.providerConfig
        val workspace = change.cwd?.let { raw ->
            val resolved = when (val cwd = resolveCliCwd(raw, ::getEnvironments)) {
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
                // A peer's opaque references are resolved only by the target's execution owner.
                if (owner.userId == originalAgentCaller().userId) executionAdmission.resolve(previous, it).releaseGuard?.invoke()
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
        val head = agent.getHead(agentId)
        val storage = storage(agentId)
        storage.compactionReceipt(commandId, head).terminal?.let { return CliCompactionStatus(it) }
        // An absent command alone is not evidence of completion.
        return CliCompactionStatus(queued = turnStore.listRawControlsWithVersion(agentId).entries.any {
            val command = (it as? QueuedControlEntry.Valid)?.control
            command is TurnControl.Compact && command.commandId == commandId
        })
    }

    override suspend fun revertAgent(agentId: AgentId, commandId: String, expectedEpoch: RevertClock, untilExclusive: Long, resume: Boolean) =
        agent.revertTo(agentId, TurnControlRequests.RevertTo(commandId, expectedEpoch, untilExclusive, resume))
    override suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId? {
        database.requireAgentOwner(agentId, AgentAction.Control)
        return (turnStore.getTurnState(agentId) as? TurnState.Active)?.leaseId
    }
    override suspend fun stopAgentTurn(agentId: AgentId, request: AgentControlStopRequest) =
        agent.stop(agentId, request)
    override suspend fun throwAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String) =
        agent.throwTurn(agentId, expectedLeaseId, message)

    override suspend fun forkAgent(agentId: AgentId) = globalMarkerOutcome { sessions.forkAgent(agentId) }

    override suspend fun listAcpEnvironments() = admission.read { acp.listEnvironments(user) }
    override suspend fun listAcpClientConfigs() = admission.read { acp.listClientConfigs(user) }
    override suspend fun getAcpClientAccountUsage(id: String) =
        globalOutcome { admission.run(cancelWithCaller = true) { usage.readUsage(user, id) } }
    override suspend fun refreshAcpClientAccountUsage(id: String, maxAgeSeconds: Long?, scope: ResourceScope) =
        globalOutcome { admission.run {
            acp.requireClientScope(user, id, scope)
            usage.refreshChecked(user, id, maxAgeSeconds)
        } }
    override suspend fun upsertAcpClientConfig(
        id: String?, name: String, environmentId: String, command: String, args: List<String>, defaults: Map<String, String>,
        scope: ResourceScope,
    ) = globalOutcome { admission.run {
        acp.upsertChecked(user, user.requireWriteOwner(scope), id, name, environmentId, command, args, defaults)
    } }
    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?, scope: ResourceScope) =
        globalOutcome { admission.run {
            acp.requireClientScope(user, id, scope)
            acp.probeChecked(user, id, cwd)
        } }
    override suspend fun deleteAcpClientConfig(id: String, scope: ResourceScope) =
        globalOutcome { admission.run { acp.deleteClientConfig(user, user.requireWriteOwner(scope), id) } }

    override suspend fun getMcpServers() = admission.read {
        refreshMcpAuthorizing()
        mcpStore.servers(user, mcp, includeEditGeneration = false).first()
    }
    override fun observeMcpServers() = admission.read { mcpStore.servers(user, mcp, includeEditGeneration = false) }
    override suspend fun saveMcpServer(request: SaveMcpServerRequest) = admission.run {
        val owner = user.requireWriteOwner(request.scope)
        val expected = request.expected?.toServerRef(owner)
        try {
            settingsOutcome(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY) {
                mcpStore.save(user, owner, request.draft, expected)
            }
        } catch (failure: BusinessRejected) {
            if (failure.code != BusinessErrorCode.INVALID_SETTINGS) throw failure
            rejectBusiness(BusinessErrorCode.RESOURCE_NAME_CONFLICT)
        }
        Unit
    }
    override suspend fun deleteMcpServer(serverName: String, scope: ResourceScope) = admission.run {
        val owner = user.requireWriteOwner(scope)
        settingsOutcome { mcpStore.delete(user, owner, serverName) }
    }
    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean, scope: ResourceScope) = admission.run {
        val owner = user.requireWriteOwner(scope)
        val saved = settingsOutcome { mcpStore.setEnabled(user, owner, serverName, enabled) }
        mcpStore.servers(user, mcp, includeEditGeneration = false).first().singleOrNull { it.serverId == saved.serverId && it.enabled == enabled }
            ?: throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.Accepted,
                message = "The MCP request for server ${saved.serverId} (enabled=$enabled) was accepted, " +
                    "but the current status did not confirm that setting. Check `kodex mcp list` before making another change.",
            )
    }
    override suspend fun reconnectMcpServer(serverName: String, scope: ResourceScope) =
        globalOutcome { admission.run {
            val target = mcpStore.resolveWriteTarget(user, user.requireWriteOwner(scope), serverName, rejectForbiddenScope = true)
            mcpStore.reconnect(user, target, mcp)
        } }
    override suspend fun logoutMcpServer(serverName: String, scope: ResourceScope) =
        globalOutcome { admission.run { mcpStore.logout(user, user.requireWriteOwner(scope), serverName, login) } }
    override suspend fun mcpClient(serverName: String): McpClient? = admission.read {
        mcpStore.clients(user, remote)[serverName]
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
                // Recheck membership and the original HTTP publication or Stdio row and environment at dispatch.
                val raw = tool.call(parsedArguments)
                raw.validateImagePayloadBudget()
                raw
            }
        }
    }

    override suspend fun listProviders() = admission.read { providers.list(user) }
    override suspend fun getProviderCatalogs() = admission.read { providers.catalog(user).currentCatalogs() }
    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest) =
        globalOutcome { admission.run {
            user.requireWriteOwner(request.scope)
            providers.upsertApiKey(user, request)
        } }
    override suspend fun updateProvider(request: UpdateProviderRequest) =
        globalOutcome { admission.run {
            user.requireWriteOwner(request.scope)
            providers.update(user, request)
        } }
    private suspend fun <T> providerWrite(id: String, scope: ResourceScope, write: suspend () -> T) =
        globalOutcome { admission.run {
            providers.requireProviderScope(user, id, scope)
            write()
        } }
    override suspend fun deleteProvider(providerId: String, scope: ResourceScope) =
        providerWrite(providerId, scope) { providers.delete(user, providerId) }
    override suspend fun testProviderConnection(providerId: String, scope: ResourceScope) =
        providerWrite(providerId, scope) { providers.testConnection(user, providerId) }
    override suspend fun refreshProviderModelCatalog(providerId: String, scope: ResourceScope) =
        providerWrite(providerId, scope) { providers.catalog(user).refreshModelCatalog(providerId) }
    override suspend fun transferResourceScope(resource: ResourceRef, targetScope: ResourceScope): ResourceOwner =
        globalOutcome {
            admission.run {
                executeResourceScopeTransfer(user, resource, targetScope, providers, connectStore, mcpStore, acp)
            }
        }

    override val unboundResponsesMeansAutomatic: Boolean get() = false
    override suspend fun getNewSessionSettings() = getCreationDefaults().legacySettings()
    override suspend fun getCreationDefaults() = admission.read { unified.bind(user).newSessionSettings() }
    override suspend fun getSharedSettings() = admission.read { unified.read(user) }
    override suspend fun compareAndSetUserSettings(request: CompareAndSetUserSettingsRequest) = admission.run {
        settingsOutcome {
            unified.compareAndSetUser(
                user, request.expectedRevision, request.patch, request.rejectedTenantContextDirs, request.userCustomContextDirs,
            )
        }
    }
    override suspend fun compareAndSetTenantSettings(request: CompareAndSetTenantSettingsRequest) = admission.run {
        user.requireWriteOwner(ResourceScope.Tenant)
        settingsOutcome { unified.compareAndSetTenant(user, request.expectedRevision, request.patch, request.tenantContextDirs) }
    }
    override suspend fun listUserNotificationHooks(kind: UserNotificationHookKind) = admission.read { hooks.list(user, kind) }
    override suspend fun saveUserNotificationHook(request: SaveUserNotificationHookRequest) = admission.run {
        if (request.name.isBlank() || request.command.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        settingsOutcome(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY) {
            hooks.save(user, request.kind, request.name, request.environmentId, request.command, request.enabled, request.hookId)
        }
    }
    override suspend fun deleteUserNotificationHook(hookId: String) = admission.run { hooks.delete(user, hookId) }

    override suspend fun runWebSearch(agentId: AgentId?, commands: SearchCommands) =
        globalOutcome {
            if (agentId == null) admission.run {
                search(commands, "global", BusinessErrorCode.UNAVAILABLE)
            } else sessions.withPersistedAgent(agentId, AgentAction.History) { record ->
                val settings = repository.getAgentStorage(agentId)?.getSettingsAtOrNull(Long.MAX_VALUE) ?: throw AgentNotFound()
                val id = settings.threadId.ifEmpty { settings.firstWindowId.ifEmpty { "agent:${record.rootAgentId}" } }
                search(commands, id, BusinessErrorCode.PROVIDER_UNAVAILABLE)
            }
        }

    private suspend fun search(commands: SearchCommands, sessionId: String, code: BusinessErrorCode): SearchResponse {
        val route = providers.execution(user).resolveWebSearchClient { rejectBusiness(code, it) }
            ?: rejectBusiness(code, "No usable Web Search provider was found. $ProviderPreferencesHint")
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
                val (target, model) = providers.execution(user).resolveImageClient() ?: throw globalRejection(
                    BusinessErrorCode.UNAVAILABLE,
                    "No usable Image Generation provider was found. $ProviderPreferencesHint",
                )
                client.generateImageForCli(arguments, imageModel = model, target = target)
            } else sessions.withPersistedAgent(agentId, AgentAction.Media) {
                val (target, model) = providers.execution(user).resolveImageClient()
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

    override suspend fun startOAuthAttempt(target: OAuthTarget, scope: ResourceScope) = oauthOutcome {
        val owner = user.requireWriteOwner(scope)
        oauthStore.startAttempt(user, owner, target)
    }
    override suspend fun validateOAuthResume(ref: AttemptRef, target: CliOAuthResumeTarget) {
        val expected = when (target) {
            is CliOAuthResumeTarget.ProviderLogin -> OAuthTarget.OpenAi(
                target.reloginProviderId?.let { OpenAiOAuthTarget.Relogin(it) } ?: OpenAiOAuthTarget.CreateNew(),
            )
            is CliOAuthResumeTarget.McpLogin -> OAuthTarget.Mcp(target.serverName)
            is CliOAuthResumeTarget.McpAdd -> OAuthTarget.Mcp(target.serverName)
        }
        oauthStore.readAttempt(user, oauthStore.attemptOwner(user, ref), ref, expectedTarget = expected)
    }
    override suspend fun getOAuthAttempt(ref: AttemptRef) = oauthStore.readAttempt(user, oauthStore.attemptOwner(user, ref), ref)
    override fun observeOAuthAttempt(ref: AttemptRef) = flow {
        emitAll(oauthStore.observeAttempt(user, oauthStore.attemptOwner(user, ref), ref))
    }
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) =
        oauthStore.releasePending(user, oauthStore.attemptOwner(user, ref), ref)
}
