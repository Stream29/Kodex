@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.ContextPathComparison
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.app.KodexApplication
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AgentControlLease
import io.github.stream29.kodex.rpc.models.AgentControlStopResult
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.ContextPathQuery
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.IssuedAccessDeviceToken
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.NoMatchException
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.RpcClient
import kotlinx.rpc.RpcServer
import kotlinx.rpc.registerService
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

public actual fun fakeDefaultBackendSettings(model: OpenAiModelId): BackendSettings = BackendSettings(
    shell = Shell(ShellType.Bash, Path("/bin/bash")),
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = model)),
    sessionTitle = SessionTitleSettings(enabled = false),
    mcpServers = emptyMap(),
)

public actual fun fakeTestSettings(name: String, cwd: String): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd(FakeDaemonId, cwd),
        name = name,
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "fixture-provider", model = OpenAiModelId("test-model"))),
    )

public actual suspend fun FlowCollector<ResponsesStreamEvent>.fakeTestAnswer() {
    emit(
        ResponsesStreamEvent.OutputItemDone(
            0,
            ResponseItem.Message(
                id = ResponseItemId("answer"),
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText("test answer")),
            ),
        ),
    )
    emit(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
}

public actual suspend fun fakeDeleteTestDirectory(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { fakeDeleteTestDirectory(it) }
    SystemCoroutineFileSystem.delete(path, mustExist = false)
}

private data class FakeSessionGroupKey(
    val environmentId: String,
    val cwd: String?,
)

private class FakeAgent(
    val agentId: AgentId,
    val rootAgentId: AgentId,
    val parentAgentId: AgentId?,
    val invocationId: String,
    val storage: InMemoryKodexAgentStorage,
    val createdAt: Instant,
    val environmentId: String,
) {
    val turnMutex = Mutex()
    var archived: Boolean = false
    var completed: Boolean = false
    var updatedAt: Instant = createdAt
    val state = MutableStateFlow<AgentStateValue>(AgentStateValue.Empty)
    val running = MutableStateFlow(false)
    val pendingSteer = MutableStateFlow<List<AgentCommit.Steerable>>(emptyList())
    var turnJob: Job? = null
    var responseJob: Job? = null
    var turnGeneration: Long = 0
    var turnLeaseId: TurnLeaseId? = null
    val controlResults = mutableMapOf<String, ControlResult>()
    var nextAskId: Int = 1
    val acpConfigOptions = MutableStateFlow<List<AcpConfigOption>>(emptyList())
}

public actual class FakeBackendServices internal constructor(
    private val scope: CoroutineScope,
    defaults: BackendSettings,
    models: List<ModelInfo>,
    private val response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    private val search: suspend (SearchCommands) -> SearchResponse,
    private val home: Path? = null,
) {
    private val mutex = Mutex()
    private var nextAgentId = 1
    private var nextScheduleId = 1L
    private var nextProviderSeq = 1
    private var nextAcpClientSeq = 1
    private val agents = linkedMapOf<AgentId, FakeAgent>()
    private val schedules = linkedMapOf<Long, ScheduleRecord>()
    private val schedulesNonce = MutableStateFlow(0L)

    private val backendSettings = MutableStateFlow(defaults)
    private val frontendSettings = MutableStateFlow(CliFrontendSettings())
    private val modelsFlow = MutableStateFlow(models)
    private val providersFlow = MutableStateFlow(
        listOf(
            ProviderSummary(
                id = "fixture-provider",
                label = "Fixture Provider",
                protocol = ProviderProtocol.CodexApi,
                capabilities = setOf(ProviderCapability.Llm),
                compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
                baseUrl = "https://fixture.invalid/v1",
                apiKeyMasked = "sk-...0000",
                updatedAt = Clock.System.now(),
            ),
        ),
    )
    private val acpClientsFlow = MutableStateFlow<List<AcpClientConfig>>(emptyList())
    private val credentialsFlow = MutableStateFlow<List<CloudOpenAiCredentialSummary>>(emptyList())
    private val authFlow = MutableStateFlow<SettingsAuthenticationState>(
        SettingsAuthenticationState.Unavailable(OpenAiAuthState.Unavailable.CredentialsNotFound),
    )
    private val usageFlow = MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
    private val mcpFlow = MutableStateFlow<List<McpManagedServerState>>(emptyList())
    private val environmentsFlow = MutableStateFlow(
        listOf(EnvironmentDescriptor(
            EnvironmentId(FakeDaemonId), "Fixture daemon", OsPlatform.Linux, "fixture",
            EnvironmentCapabilities(), EnvironmentStatus.Online, ConnectionGeneration(1),
        )),
    )
    private val groupsNonce = MutableStateFlow(1L)
    private val perGroupNonces = linkedMapOf<FakeSessionGroupKey, MutableStateFlow<Long>>()

    public actual val global: GlobalRpc = FakeGlobalRpc()
    public actual val runtime: AgentRuntimeRpc = FakeAgentRuntimeRpc()

    public actual fun register(server: RpcServer) {
        server.registerService(GlobalRpc::class) { global }
        server.registerService(AgentRuntimeRpc::class) { runtime }
    }

    public actual fun upsertEnvironment(descriptor: EnvironmentDescriptor) {
        environmentsFlow.update { current ->
            val withoutTarget = current.filterNot { it.environmentId == descriptor.environmentId }
            withoutTarget + descriptor
        }
    }

    private fun groupNonceStateLocked(key: FakeSessionGroupKey): MutableStateFlow<Long> =
        perGroupNonces.getOrPut(key) { MutableStateFlow(0L) }

    private fun bumpGroupLocked(environmentId: String, cwd: String?) {
        val normEnv = environmentId.trim()
        groupNonceStateLocked(FakeSessionGroupKey(normEnv, cwd)).update { it + 1L }
        groupsNonce.update { it + 1L }
    }

    public actual suspend fun seedHistory(
        cwd: Path,
        name: String,
        events: Map<Int, IndexCommit>,
        environmentId: String,
    ): AgentId = mutex.withLock {
        val normEnv = environmentId.trim()
        val id = AgentId(nextAgentId++)
        val storage = InMemoryKodexAgentStorage.empty(id)
        val now = Clock.System.now()
        storage.initialize(fakeTestSettings(name, cwd.toString()))
        events.entries.sortedBy { it.key }.forEach { (at, event) ->
            while (storage.latestIndex() + 1 < at) {
                storage.commit(listOf(UnstableSnapshot(emptyList())))
            }
            val committed = storage.commit(listOf(event))
            check(committed == at) { "Expected event to commit at $at, but committed at $committed." }
        }
        val agent = FakeAgent(id, id, null, "inv-${id.value}", storage, now, normEnv)
        agent.state.value = deriveState(storage)
        agents[id] = agent
        bumpGroupLocked(normEnv, cwd.toString())
        id
    }

    internal suspend fun shutdown() {
        val all = mutex.withLock { agents.values.toList() }
        all.forEach { it.turnJob?.cancelAndJoin() }
    }

    private suspend fun deriveState(storage: InMemoryKodexAgentStorage): AgentStateValue {
        val latest = storage.latestIndex()
        if (latest <= 0) return AgentStateValue.Empty
        val last = storage.getLastCommitsIn(1..latest, AgentCommitType.IndexTypes, 1).singleOrNull()?.commit
        return when (last) {
            is StableUserMessage -> AgentStateValue.UserMessage
            is StableAssistantMessage -> AgentStateValue.AssistantMessage
            else -> AgentStateValue.Empty
        }
    }

    private suspend fun requireAgent(agentId: AgentId): FakeAgent =
        mutex.withLock { agents[agentId] } ?: throw AgentNotFound()

    private suspend fun requireRootAgent(agentId: AgentId): FakeAgent =
        mutex.withLock { agents[agentId]?.takeIf { it.agentId == it.rootAgentId } } ?: throw SessionNotFound()

    private suspend fun createRootLocked(
        settings: KodexAgentSettings,
        environmentId: String,
    ): FakeAgent {
        val normEnv = environmentId.trim()
        val id = AgentId(nextAgentId++)
        val resolvedName = settings.name.ifBlank { "Session $id" }
        val storage = InMemoryKodexAgentStorage(settings.copy(name = resolvedName), id)
        val agent = FakeAgent(id, id, null, "inv-${id.value}", storage, Clock.System.now(), normEnv)
        agents[id] = agent
        bumpGroupLocked(normEnv, settings.cwd.path)
        return agent
    }

    private suspend fun startTurnIfIdle(agent: FakeAgent) {
        agent.turnMutex.withLock {
            if (agent.running.value) return
            agent.running.value = true
            agent.turnGeneration++
            agent.turnLeaseId = TurnLeaseId("fake-${agent.agentId.value}-${agent.turnGeneration}")
            groupsNonce.update { it + 1 }
            agent.turnJob = scope.launch {
                try {
                    runTurnLoop(agent)
                } finally {
                    agent.running.value = false
                    agent.turnLeaseId = null
                    groupsNonce.update { it + 1 }
                }
            }
        }
    }

    private suspend fun runTurnLoop(agent: FakeAgent) {
        while (true) {
            val drained = agent.turnMutex.withLock {
                val queued = agent.pendingSteer.value
                if (queued.isNotEmpty()) {
                    agent.pendingSteer.value = emptyList()
                }
                queued
            }
            for (commit in drained) {
                agent.storage.commit(listOf(commit))
                agent.updatedAt = Clock.System.now()
            }
            val currentResponse = scope.launch {
                flow { response() }.collect { event ->
                    if (event is ResponsesStreamEvent.OutputItemDone) {
                        val msg = event.item as? ResponseItem.Message
                        if (msg != null && msg.role == MessageRole.Assistant) {
                            agent.storage.commit(listOf(StableAssistantMessage(msg.content)))
                            agent.updatedAt = Clock.System.now()
                            agent.state.value = AgentStateValue.AssistantMessage
                        }
                    }
                }
            }
            agent.turnMutex.withLock { agent.responseJob = currentResponse }
            try {
                currentResponse.join()
            } finally {
                agent.turnMutex.withLock { if (agent.responseJob === currentResponse) agent.responseJob = null }
            }
            val moreSteer = agent.turnMutex.withLock { agent.pendingSteer.value.isNotEmpty() }
            if (!moreSteer) break
        }
    }

    private suspend fun catalogEntry(agent: FakeAgent): SessionCatalogEntry {
        val latest = agent.storage.latestIndex()
        val settings = if (latest >= 0) agent.storage.getSettingsAtOrNull(latest) else null
        val name = settings?.name?.takeIf(String::isNotBlank)
        return SessionCatalogEntry(
            rootAgentId = agent.rootAgentId,
            name = name,
            createdAt = agent.createdAt,
            updatedAt = agent.updatedAt,
            archived = agent.archived,
            running = agent.running.value,
            isActive = true,
            cwd = settings?.cwd ?: AgentCwd(agent.environmentId, "."),
            providerConfig = checkNotNull(settings).runner.providerConfig,
        )
    }

    private fun creationProvider(requested: AgentProviderSelection?, inherited: AgentProviderConfig?): AgentProviderConfig? {
        if (requested == null && inherited != null) return inherited
        val defaults = backendSettings.value.newSession.providerConfig
        return when (val selected = requested ?: defaults) {
            is AgentProviderConfig.Acp -> selected
            is AgentProviderSelection.Responses -> {
                val id = selected.providerId ?: (inherited as? AgentProviderConfig.Responses)?.providerId
                    ?: (defaults as? AgentProviderSelection.Responses)?.providerId
                    ?: providersFlow.value.firstOrNull { ProviderCapability.Llm in it.capabilities }?.id
                id?.takeIf(String::isNotBlank)?.let(selected::bind)
            }
        }
    }

    private fun providerMatchesEnvironment(provider: AgentProviderConfig, cwd: AgentCwd): Boolean =
        provider !is AgentProviderConfig.Acp || acpClientsFlow.value.any {
            it.id == provider.clientConfigId && it.environmentId == cwd.environmentId
        }

    private inner class FakeGlobalRpc : GlobalRpc {
        override suspend fun listDeviceTokens(): List<AccessDeviceToken> = emptyList()
        override suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken =
            error("No cloud token store in this fixture.")
        override suspend fun revokeDeviceToken(id: String): Boolean = false
        override suspend fun listPasskeys(): List<AccessPasskey> = emptyList()
        override suspend fun deletePasskey(id: String): Boolean = false
        override suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult =
            AccessPasswordChangeResult.Uninitialized
        override suspend fun logoutAllBrowserSessions() = Unit
        override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand =
            error("No cloud environment connect service in this fixture.")

        override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult {
            val envId = query.environmentId ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
            directoryFailure(envId)?.let { return DirectoryValidationResult.Failure(it) }
            val raw = query.path.trim()
            if (raw.isEmpty()) return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
            val resolved = resolvePath(raw, query.launchBaseDirectory)
                ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
            val meta = SystemCoroutineFileSystem.metadataOrNull(resolved)
            if (meta?.isDirectory == true) return DirectoryValidationResult.Directory(resolved.toString())
            val parent = resolved.parent?.takeIf { SystemCoroutineFileSystem.metadataOrNull(it)?.isDirectory == true }
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, parent?.toString())
        }

        override suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult {
            val envId = query.environmentId ?: return DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
            directoryFailure(envId)?.let { return DirectoryListResult.Failure(it) }
            val resolved = resolvePath(query.path.trim(), query.launchBaseDirectory)
                ?: return DirectoryListResult.Failure(DirectoryQueryFailure.InvalidPath)
            val meta = SystemCoroutineFileSystem.metadataOrNull(resolved)
            if (meta?.isDirectory != true) return DirectoryListResult.Failure(DirectoryQueryFailure.NotDirectory)
            val children = SystemCoroutineFileSystem.list(resolved)
                .filter { SystemCoroutineFileSystem.metadataOrNull(it)?.isDirectory == true }
                .sortedBy { it.name }
                .map { BackendChildDirectory(it.toString(), it.name) }
            return DirectoryListResult.Directories(
                directory = resolved.toString(),
                parentDirectory = resolved.parent?.toString(),
                children = children,
            )
        }

        override suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation =
            ContextPathEvaluation.Evaluated(
                candidate = ContextPathComparison(query.candidate.trim().takeIf(String::isNotEmpty), false),
                originalPaths = query.originalPaths.map { ContextPathComparison(it.trim().takeIf(String::isNotEmpty), false) },
            )

        override suspend fun getFrontendSettings(): CliFrontendSettings = frontendSettings.value
        override fun getFrontendSettingsFlow(): Flow<CliFrontendSettings> = frontendSettings.asStateFlow()
        override suspend fun compareAndSetFrontendSettings(
            expect: CliFrontendSettings,
            update: CliFrontendSettings,
        ): Boolean = frontendSettings.compareAndSet(expect, update)

        override suspend fun getSettings(): BackendSettings = backendSettings.value
        override fun getSettingsFlow(): Flow<BackendSettings> = backendSettings.asStateFlow()
        override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean =
            backendSettings.compareAndSet(expect, update)

        override suspend fun getModels(): List<ModelInfo> = modelsFlow.value
        override fun getModelsFlow(): Flow<List<ModelInfo>> = modelsFlow.asStateFlow()
        override suspend fun getModelCatalogStatus(): ModelCatalogStatus = ModelCatalogStatus(
            source = ModelCatalogSource.BuiltIn,
            modelCount = modelsFlow.value.size,
        )
        override suspend fun refreshModelCatalog(): ModelCatalogRefreshResult = ModelCatalogRefreshResult(
            outcome = ModelCatalogRefreshOutcome.Succeeded,
            status = getModelCatalogStatus(),
        )
        override suspend fun getAuthentication(): SettingsAuthenticationState = authFlow.value
        override fun getAuthenticationFlow(): Flow<SettingsAuthenticationState> = authFlow.asStateFlow()
        override suspend fun getAccountUsage(): SettingsAccountUsageState = usageFlow.value
        override fun getAccountUsageFlow(): Flow<SettingsAccountUsageState> = usageFlow.asStateFlow()
        override suspend fun refreshAccountUsage() = Unit
        override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome =
            error("FakeBackendServices does not support usage reset.")

        override fun startOAuthLogin(target: OAuthTarget): Flow<OAuthLoginEvent> = emptyFlow()
        override suspend fun reportFrontendError(message: String?): FrontendErrorAdmission =
            FrontendErrorAdmission.Admitted
        override suspend fun cancelOAuthLogin(attemptId: Long) = Unit
        override suspend fun removeAuthentication(credentialId: String) = Unit
        override suspend fun listOpenAiCredentials(): List<CloudOpenAiCredentialSummary> = credentialsFlow.value
        override fun getOpenAiCredentialsFlow(): Flow<List<CloudOpenAiCredentialSummary>> = credentialsFlow.asStateFlow()
        override suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary =
            error("FakeBackendServices does not support renaming credentials.")

        private fun buildProviderCatalogs(
            providers: List<ProviderSummary>,
            models: List<ModelInfo>,
        ): List<ProviderCatalogEntry> = providers.map { summary ->
            ProviderCatalogEntry(
                provider = summary,
                models = if (ProviderCapability.Llm in summary.capabilities) models else emptyList(),
                catalogStatus = ModelCatalogStatus(
                    source = ModelCatalogSource.BuiltIn,
                    modelCount = if (ProviderCapability.Llm in summary.capabilities) models.size else 0,
                ),
            )
        }

        override suspend fun listProviders(): List<ProviderSummary> = providersFlow.value
        override fun getProvidersFlow(): Flow<List<ProviderSummary>> = providersFlow.asStateFlow()
        override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary {
            val now = Clock.System.now()
            val id = request.id ?: "fixture-codex-${nextProviderSeq++}"
            val summary = ProviderSummary(
                id = id,
                label = request.label,
                protocol = ProviderProtocol.CodexApi,
                capabilities = request.capabilities,
                compactionStrategy = request.compactionStrategy,
                baseUrl = request.baseUrl,
                apiKeyMasked = request.apiKey?.let { "sk-...${it.takeLast(4)}" },
                imageModel = request.imageModel,
                customModels = request.customModels,
                updatedAt = now,
            )
            providersFlow.update { list -> list.filterNot { it.id == id } + summary }
            return summary
        }
        override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary {
            var updated: ProviderSummary? = null
            providersFlow.update { list ->
                list.map { existing ->
                    if (existing.id != request.id) existing
                    else existing.copy(
                        label = request.label ?: existing.label,
                        baseUrl = request.baseUrl ?: existing.baseUrl,
                        capabilities = request.capabilities ?: existing.capabilities,
                        compactionStrategy = request.compactionStrategy ?: existing.compactionStrategy,
                        imageModel = if (request.clearImageModel) null else (request.imageModel ?: existing.imageModel),
                        customModels = request.customModels ?: existing.customModels,
                        updatedAt = Clock.System.now(),
                    ).also { updated = it }
                }
            }
            return updated ?: error("Provider '${request.id}' not found.")
        }
        override suspend fun deleteProvider(providerId: String): Boolean {
            var removed = false
            providersFlow.update { list ->
                list.filterNot { (it.id == providerId).also { match -> if (match) removed = true } }
            }
            return removed
        }
        override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
            TestProviderConnectionResult(ok = true, modelCount = modelsFlow.value.size, latencyMs = 1L)
        override suspend fun getProviderCatalogs(): List<ProviderCatalogEntry> =
            buildProviderCatalogs(providersFlow.value, modelsFlow.value)
        override fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>> =
            combine(providersFlow, modelsFlow, ::buildProviderCatalogs)
        override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
            ModelCatalogRefreshResult(
                outcome = ModelCatalogRefreshOutcome.Succeeded,
                status = ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = modelsFlow.value.size),
            )
        override suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
            SettingsAccountUsageState.Unavailable
        override fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState> =
            flow { emit(SettingsAccountUsageState.Unavailable) }
        override suspend fun refreshProviderAccountUsage(providerId: String) = Unit
        override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
            error("FakeBackendServices does not support usage reset.")

        override suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary> =
            environmentsFlow.value.map {
                AcpEnvironmentSummary(
                    environmentName = it.displayName.ifBlank { it.environmentId.value },
                    online = it.status == EnvironmentStatus.Online,
                )
            }
        override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = acpClientsFlow.value
        override suspend fun upsertAcpClientConfig(
            id: String?,
            name: String,
            environmentId: String,
            command: String,
            args: List<String>,
            defaults: Map<String, String>,
        ): AcpClientConfig {
            val resolvedId = id ?: "fixture-acp-${nextAcpClientSeq++}"
            val env = environmentsFlow.value.firstOrNull { it.environmentId.value == environmentId }
            val config = AcpClientConfig(
                id = resolvedId,
                name = name,
                environmentId = environmentId,
                environmentName = env?.displayName ?: environmentId,
                command = command,
                args = args,
                defaults = defaults,
                online = env?.status == EnvironmentStatus.Online,
                updatedAt = Clock.System.now(),
            )
            acpClientsFlow.update { list -> list.filterNot { it.id == resolvedId } + config }
            return config
        }
        override suspend fun deleteAcpClientConfig(id: String): Boolean {
            var removed = false
            acpClientsFlow.update { list ->
                list.filterNot { (it.id == id).also { match -> if (match) removed = true } }
            }
            return removed
        }
        override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?): AcpClientConfig =
            acpClientsFlow.value.firstOrNull { it.id == id } ?: error("ACP client '$id' not found.")
        override suspend fun getMcpServers(): List<McpManagedServerState> = mcpFlow.value
        override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = mcpFlow.asStateFlow()
        override suspend fun reconnectMcpServer(serverName: String) = Unit
        override suspend fun logoutMcpServer(serverName: String) = Unit

        override suspend fun getEnvironments(): List<EnvironmentDescriptor> = environmentsFlow.value
        override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = environmentsFlow.asStateFlow()
        override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
            var changed = false
            environmentsFlow.update { current ->
                current.map { desc ->
                    if (desc.environmentId == environmentId && desc.status != EnvironmentStatus.Revoked) {
                        changed = true
                        desc.copy(status = EnvironmentStatus.Revoked, connectionGeneration = null)
                    } else {
                        desc
                    }
                }
            }
            return changed
        }

        override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
            val trimmed = displayName.trim()
            require(trimmed.isNotEmpty() && trimmed.length <= 128) { "Environment displayName must be 1..128 characters." }
            var updated: EnvironmentDescriptor? = null
            environmentsFlow.update { current ->
                current.map { desc ->
                    if (desc.environmentId == environmentId && desc.status != EnvironmentStatus.Revoked) {
                        desc.copy(displayName = trimmed).also { updated = it }
                    } else {
                        desc
                    }
                }
            }
            return updated ?: error("Environment '${environmentId.value}' does not exist or has been revoked.")
        }

        override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> {
            val roots = mutex.withLock {
                agents.values.filter { it.agentId == it.rootAgentId && (includeArchived || !it.archived) }
            }
            return roots.map { catalogEntry(it) }
                .sortedWith(compareByDescending<SessionCatalogEntry> { it.updatedAt }.thenByDescending { it.rootAgentId })
        }

        override fun getSessionGroupsNonceFlow(): Flow<Long> = groupsNonce.asStateFlow()
        override fun unifiedSessionCatalogNonce(): Flow<Long> = flow {
            var nonce = 0L
            combine(groupsNonce, schedulesNonce, environmentsFlow) { _, _, _ -> }.collect { emit(++nonce) }
        }

        override suspend fun listSubagents(agentId: AgentId): SubagentsSnapshot = mutex.withLock {
            val selected = agents[agentId] ?: throw AgentNotActive()
            suspend fun summary(agent: FakeAgent): SubagentSummary {
                val entry = catalogEntry(agent)
                val (ask, wait) = taskInputs(agent)
                return SubagentSummary(
                    agent.agentId, agent.parentAgentId, agent.rootAgentId, entry.name, entry.cwd,
                    entry.providerConfig, taskStatus(ask, entry.running, wait), entry.running, agent.completed,
                    entry.updatedAt, environmentsFlow.value.any {
                        it.environmentId.value == entry.cwd.environmentId && it.status == EnvironmentStatus.Online
                    },
                )
            }
            SubagentsSnapshot(
                agents.values.filter { it.parentAgentId == agentId }.map { summary(it) },
                selected.parentAgentId?.let(agents::get)?.let { summary(it) },
            )
        }

        private suspend fun taskInputs(agent: FakeAgent): Pair<Boolean, Boolean> {
            val latest = agent.storage.latestIndex()
            val ask = (agent.storage.getLastCommitsIn(0..latest, AgentCommitType.AskUserTypes, 1)
                .lastOrNull()?.commit as? AskUserSnapshot)?.entries?.any { it.answer == null } == true
            val wait = (agent.storage.getLastCommitsIn(0..latest, setOf(AgentCommitType.UnstableSnapshot), 1)
                .lastOrNull()?.commit as? UnstableSnapshot)?.events?.any { it is PendingAwait } == true
            return ask to wait
        }

        private fun taskStatus(ask: Boolean, running: Boolean, wait: Boolean): TaskSessionStatus = when {
            ask -> TaskSessionStatus.AwaitingReply
            running -> TaskSessionStatus.Running
            wait -> TaskSessionStatus.AwaitingEvent
            else -> TaskSessionStatus.Idle
        }

        private suspend fun unifiedEntries(): List<UnifiedSessionEntry> = mutex.withLock {
            val scheduled = schedules.values.mapTo(hashSetOf()) { it.agentId }
            agents.values.filter { it.agentId == it.rootAgentId }.map { root ->
                val entry = catalogEntry(root)
                val cwd = entry.cwd.path
                val runner = entry.providerConfig
                val runnerKind = when (runner) {
                    is AgentProviderConfig.Acp -> SessionRunnerKind.Acp
                    else -> SessionRunnerKind.Responses
                }
                val clientConfigId = (runner as? AgentProviderConfig.Acp)?.clientConfigId
                val (ask, wait) = taskInputs(root)
                UnifiedSessionEntry(
                    rootAgentId = root.agentId,
                    runnerKind = runnerKind,
                    name = entry.name,
                    cwd = cwd,
                    environmentId = entry.cwd.environmentId,
                    archived = entry.archived,
                    hasSchedule = root.agentId in scheduled,
                    running = entry.running,
                    hasPendingAsk = ask,
                    awaitingEvent = wait,
                    taskStatus = taskStatus(ask, entry.running, wait),
                    environmentOnline = environmentsFlow.value.any {
                        it.environmentId.value == entry.cwd.environmentId && it.status == EnvironmentStatus.Online
                    },
                    createdAt = entry.createdAt,
                    updatedAt = entry.updatedAt,
                    clientConfigId = clientConfigId,
                )
            }.sortedWith(compareByDescending<UnifiedSessionEntry> { it.updatedAt }
                .thenByDescending { it.rootAgentId })
        }

        override suspend fun listSessionGroupHeads() = unifiedEntries().groupBy { it.environmentId to it.cwd }.map { (key, rows) ->
            UnifiedSessionGroupSummary(
                key.first, key.second, rows.first().updatedAt, rows.any { it.running },
                rows.any { !it.archived && !it.hasSchedule }, rows.any { it.archived && !it.hasSchedule },
                rows.any { !it.archived && it.hasSchedule }, rows.any { it.archived && it.hasSchedule },
            )
        }

        override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
            val env = query.environmentId.trim()
            val matches = unifiedEntries().filter {
                it.environmentId == env && it.cwd == query.cwd &&
                    (query.includeArchived || !it.archived) && (query.includeScheduled || !it.hasSchedule)
            }
            val page = matches.take(query.limit ?: matches.size)
            return UnifiedSessionGroupPage(env, page, matches.size - page.size)
        }

        override suspend fun listTaskSessions(query: UnifiedTasksQuery) = UnifiedTasksSnapshot(unifiedEntries()
            .filter { (query.includeArchived || !it.archived) && (query.includeScheduled || !it.hasSchedule) }
            .sortedBy { it.taskStatus })

        override suspend fun listSessionGroups(): List<SessionGroupSummary> {
            val roots = mutex.withLock {
                agents.values.filter { it.agentId == it.rootAgentId }
            }
            val byGroup = linkedMapOf<AgentCwd, MutableList<FakeAgent>>()
            for (agent in roots) {
                byGroup.getOrPut(catalogEntry(agent).cwd) { mutableListOf() }.add(agent)
            }
            return byGroup.entries.map { (key, group) ->
                SessionGroupSummary(
                    cwd = key,
                    latestUpdatedAt = group.maxOfOrNull { it.updatedAt },
                    hasRunning = group.any { it.running.value },
                    hasUnarchived = group.any { !it.archived },
                )
            }
        }

        override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> = flow {
            val state = mutex.withLock { groupNonceStateLocked(FakeSessionGroupKey(environmentId.trim(), cwd)) }
            state.collect { emit(it) }
        }

        override suspend fun listSessionsInGroup(cwd: String?, includeArchived: Boolean, limit: Int?, environmentId: String): SessionGroupPage {
            val groupCwd = AgentCwd(environmentId.trim(), requireNotNull(cwd))
            val entries = getSessionCatalog(includeArchived).filter { it.cwd == groupCwd }
            val shown = if (limit != null && limit >= 0) entries.take(limit) else entries
            return SessionGroupPage(groupCwd, shown, entries.size - shown.size)
        }

        override suspend fun isRootAgent(agentId: AgentId): Boolean =
            mutex.withLock { agents[agentId]?.let { it.agentId == it.rootAgentId } == true }

        override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult = mutex.withLock {
            val source = request.source
            val owner = source?.let {
                val owner = agents[it.agentId]
                if (owner == null || owner.invocationId != source.invocationId) {
                    return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
                }
                owner
            }
            val defaults = backendSettings.value.newSession
            val sourceSettings = owner?.storage?.getSettingsAtOrNull(Int.MAX_VALUE)
            val cwd = request.cwd ?: sourceSettings?.cwd ?: AgentCwd(
                defaults.defaultEnvironmentId ?: environmentsFlow.value.singleOrNull { it.status == EnvironmentStatus.Online }?.environmentId?.value
                    ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRequired),
                home?.toString() ?: "~",
            )
            when (directoryFailure(cwd.environmentId)) {
                DirectoryQueryFailure.UnknownEnvironment -> return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.UnknownEnvironment)
                DirectoryQueryFailure.EnvironmentOffline -> return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentOffline)
                DirectoryQueryFailure.EnvironmentRevoked -> return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRevoked)
                else -> Unit
            }
            val provider = creationProvider(request.providerConfig, sourceSettings?.runner?.providerConfig)
                ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.ProviderUnavailable)
            if (!providerMatchesEnvironment(provider, cwd)) {
                return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
            val settings = KodexAgentSettings(
                cwd = cwd,
                runner = AgentRunnerSettings.fresh(provider),
                requestUserInputMode = request.requestUserInputMode ?: sourceSettings?.requestUserInputMode ?: defaults.requestUserInputMode,
            )
            val created = createRootLocked(settings, cwd.environmentId)
            SessionSpawnResult.Created(created.rootAgentId, created.invocationId)
        }

        override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult =
            AgentSqlQueryResult(
                elapsedMillis = 0L,
                error = AgentSqlDiagnostic(AgentSqlError.UNAVAILABLE, "Unavailable in fake backend"),
            )

        override suspend fun getAgentSqlSchema(): AgentSqlSchemaResult =
            AgentSqlSchemaResult(
                relations = emptyList(),
                functions = emptyList(),
                payloadPaths = emptyMap(),
                examples = emptyList(),
            )

        override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState {
            val current = mcpFlow.value.firstOrNull { it.serverName == serverName }
                ?: error("MCP server '$serverName' is not configured.")
            val updated = current.copy(enabled = enabled)
            mcpFlow.update { list -> list.map { if (it.serverName == serverName) updated else it } }
            return updated
        }

        override suspend fun createSchedule(
            agentId: AgentId,
            trigger: ScheduleTriggerSpec,
            description: String,
        ): ScheduleRecord = mutex.withLock {
            val agent = agents[agentId] ?: throw AgentNotFound()
            if (agent.parentAgentId != null) rejectChildSchedule()
            val now = Clock.System.now()
            val (triggerAt, cron) = resolveTrigger(trigger, now)
            val record = ScheduleRecord(
                scheduleId = nextScheduleId++,
                agentId = agentId,
                triggerAt = triggerAt,
                cron = cron,
                description = description,
                createdAt = now,
            )
            schedules[record.scheduleId] = record
            schedulesNonce.update { it + 1 }
            record
        }

        private fun resolveTrigger(trigger: ScheduleTriggerSpec, now: Instant): Pair<Instant, String?> =
            when (trigger) {
                is ScheduleTriggerSpec.At -> trigger.triggerAt to null
                is ScheduleTriggerSpec.DelaySeconds -> (now + trigger.seconds.seconds) to null
                is ScheduleTriggerSpec.Cron -> nextCronTriggerAt(trigger.expression, now) to trigger.expression
            }

        override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> = mutex.withLock {
            if (agents[agentId]?.parentAgentId != null) rejectChildSchedule()
            schedules.values.filter { it.agentId == agentId }.sortedBy { it.triggerAt }
        }

        private fun rejectChildSchedule(): Nothing =
            throw BusinessCallException(BusinessCallFailure.Reported(
                BusinessError(BusinessErrorCode.INVALID_SCHEDULE, "fixture", BusinessEffect.NotApplied),
            ))

        override suspend fun deleteSchedule(scheduleId: Long): Boolean = mutex.withLock {
            if (schedules.remove(scheduleId) == null) return@withLock false
            schedulesNonce.update { it + 1 }
            true
        }

        override suspend fun listAllSchedules(): List<ManagedScheduleEntry> {
            val sessions = unifiedEntries().associateBy { it.rootAgentId }
            return mutex.withLock {
                schedules.values.sortedWith(compareBy({ it.triggerAt }, { it.scheduleId })).mapNotNull { record ->
                    val entry = ManagedScheduleEntry(record)
                    val session = sessions[entry.rootAgentId] ?: return@mapNotNull null
                    entry.copy(
                        sessionName = session.name, cwd = session.cwd, environmentId = session.environmentId,
                        sessionArchived = session.archived, sessionRunning = session.running,
                        sessionHasPendingAsk = session.hasPendingAsk, environmentOnline = session.environmentOnline,
                    )
                }
            }
        }

        override fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>> =
            unifiedSessionCatalogNonce().map { listAllSchedules() }.distinctUntilChanged()

        override suspend fun updateSchedule(
            scheduleId: Long,
            trigger: ScheduleTriggerSpec?,
            description: String?,
        ): ScheduleRecord = mutex.withLock {
            require(trigger != null || description != null) { "Supply a trigger or description." }
            val existing = requireNotNull(schedules[scheduleId]) { "Schedule $scheduleId not found." }
            val (triggerAt, cron) = trigger?.let { resolveTrigger(it, Clock.System.now()) } ?: (existing.triggerAt to existing.cron)
            existing.copy(triggerAt = triggerAt, cron = cron, description = description ?: existing.description).also {
                schedules[scheduleId] = it
                schedulesNonce.update { nonce -> nonce + 1 }
            }
        }

        override suspend fun listMcpTools(): List<McpCatalogTool> = emptyList()
        override suspend fun callMcpTool(
            serverName: String,
            toolName: String,
            arguments: JsonObject,
        ): CallToolResult = error("No MCP server '$serverName' in fake backend.")

        override suspend fun archiveSession(rootAgentId: AgentId) {
            val root = requireRootAgent(rootAgentId)
            val latest = root.storage.latestIndex()
            val cwd = if (latest >= 0) root.storage.getSettingsAtOrNull(latest)?.cwd else null
            mutex.withLock {
                root.archived = true
                bumpGroupLocked(cwd?.environmentId ?: root.environmentId, cwd?.path)
            }
        }

        override suspend fun unarchiveSession(rootAgentId: AgentId) {
            val root = requireRootAgent(rootAgentId)
            val latest = root.storage.latestIndex()
            val cwd = if (latest >= 0) root.storage.getSettingsAtOrNull(latest)?.cwd else null
            mutex.withLock {
                root.archived = false
                bumpGroupLocked(cwd?.environmentId ?: root.environmentId, cwd?.path)
            }
        }

        override suspend fun forkAgent(agentId: AgentId): AgentId {
            val source = requireAgent(agentId)
            val sourceEnv = source.environmentId
            val latest = source.storage.latestIndex()
            val commits = if (latest >= 0) {
                source.storage.getFirstCommitsIn(0..latest, AgentCommitType.All, Int.MAX_VALUE)
            } else emptyList()
            return mutex.withLock {
                val id = AgentId(nextAgentId++)
                val forkedStorage = InMemoryKodexAgentStorage.importCommits(id, commits)
                val forkedLatest = forkedStorage.latestIndex()
                val cwd = if (forkedLatest >= 0) forkedStorage.getSettingsAtOrNull(forkedLatest)?.cwd else null
                val forked = FakeAgent(id, id, null, "inv-${id.value}", forkedStorage, Clock.System.now(), cwd?.environmentId ?: sourceEnv)
                forked.state.value = deriveState(forkedStorage)
                agents[id] = forked
                bumpGroupLocked(cwd?.environmentId ?: sourceEnv, cwd?.path)
                id
            }
        }

        override suspend fun forkAgentHistory(
            agentId: AgentId,
            untilExclusive: Int,
            expectedCacheNonce: Long,
        ): AgentId {
            val source = requireAgent(agentId)
            val sourceEnv = source.environmentId
            if (source.storage.cacheNonce() != expectedCacheNonce) throw CacheNonceMismatch()
            val upper = (untilExclusive - 1).coerceAtLeast(0)
            val commits = source.storage.getFirstCommitsIn(0..upper, AgentCommitType.All, Int.MAX_VALUE)
            return mutex.withLock {
                val id = AgentId(nextAgentId++)
                val forkedStorage = InMemoryKodexAgentStorage.importCommits(id, commits)
                val forkedLatest = forkedStorage.latestIndex()
                val cwd = if (forkedLatest >= 0) forkedStorage.getSettingsAtOrNull(forkedLatest)?.cwd else null
                val forked = FakeAgent(id, id, null, "inv-${id.value}", forkedStorage, Clock.System.now(), cwd?.environmentId ?: sourceEnv)
                forked.state.value = deriveState(forkedStorage)
                agents[id] = forked
                bumpGroupLocked(cwd?.environmentId ?: sourceEnv, cwd?.path)
                id
            }
        }

        override suspend fun deleteSession(rootAgentId: AgentId): Boolean {
            val existing = mutex.withLock {
                val agent = agents[rootAgentId] ?: return@withLock null
                if (agent.agentId != agent.rootAgentId) throw SessionNotFound()
                val targetIds = agents.values.filter { it.rootAgentId == rootAgentId }.mapTo(mutableSetOf()) { it.agentId }
                if (schedules.values.removeAll { it.agentId in targetIds }) schedulesNonce.update { it + 1 }
                agents.remove(rootAgentId)
            } ?: return false
            existing.turnJob?.cancelAndJoin()
            val latest = existing.storage.latestIndex()
            val cwd = if (latest >= 0) existing.storage.getSettingsAtOrNull(latest)?.cwd else null
            mutex.withLock { bumpGroupLocked(cwd?.environmentId ?: existing.environmentId, cwd?.path) }
            return true
        }
    }

    private inner class FakeAgentRuntimeRpc : AgentRuntimeRpc {
        override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
            if (request.message.isBlank()) return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidMessage)
            val child = mutex.withLock {
                val parent = agents[request.source.agentId]
                if (parent == null || parent.invocationId != request.source.invocationId) {
                    return@withLock null
                }
                val parentLatest = parent.storage.latestIndex()
                val parentSettings = if (parentLatest >= 0) parent.storage.getSettingsAtOrNull(parentLatest) else null
                val base = parentSettings ?: fakeTestSettings(request.name)
                val cwd = request.cwd ?: base.cwd
                val provider = creationProvider(request.providerConfig, base.runner.providerConfig)
                    ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.ProviderUnavailable)
                val childId = AgentId(nextAgentId++)
                val settings = base.copy(
                    name = request.name,
                    cwd = cwd,
                    runner = AgentRunnerSettings.fresh(provider),
                    requestUserInputMode = request.requestUserInputMode ?: base.requestUserInputMode,
                )
                val storage = InMemoryKodexAgentStorage(settings, childId)
                storage.commit(listOf(StableUserMessage(listOf(ContentItem.InputText(request.message)))))
                val created = FakeAgent(childId, parent.rootAgentId, parent.agentId, "inv-${childId.value}", storage, Clock.System.now(), cwd.environmentId)
                created.state.value = AgentStateValue.UserMessage
                agents[childId] = created
                groupsNonce.update { it + 1 }
                created
            } ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
            startTurnIfIdle(child)
            return SubagentSpawnResult.Created(child.rootAgentId, child.parentAgentId!!, child.agentId)
        }

        override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?) {
            val agent = requireAgent(agentId)
            if (expectedInvocationId != null && agent.invocationId != expectedInvocationId) {
                throw AgentNotActive()
            }
            if (agent.agentId == agent.rootAgentId) {
                agent.archived = true
            } else {
                agent.completed = true
            }
            groupsNonce.update { it + 1L }
        }

        override suspend fun keepAgentAlive(agentId: AgentId) {
            requireAgent(agentId)
        }

        override suspend fun getCacheNonce(agentId: AgentId): Long = requireAgent(agentId).storage.cacheNonce()
        override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> = flow {
            val agent = requireAgent(agentId)
            agent.storage.cacheNonce.collect { emit(it) }
        }

        override suspend fun getLatestIndex(agentId: AgentId): Int = requireAgent(agentId).storage.latestIndex()
        override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> = flow {
            val agent = requireAgent(agentId)
            agent.storage.latestIndexFlow.collect { emit(it) }
        }

        override suspend fun countCommitsIn(
            agentId: AgentId,
            cacheNonce: Long,
            fromInclusive: Int,
            toInclusive: Int,
            types: Set<AgentCommitType>,
        ): Int {
            val agent = requireAgent(agentId)
            if (agent.storage.cacheNonce() != cacheNonce) throw CacheNonceMismatch()
            return agent.storage.countCommitsIn(fromInclusive..toInclusive, types)
        }

        override suspend fun getFirstCommitsIn(
            agentId: AgentId,
            cacheNonce: Long,
            fromInclusive: Int,
            toInclusive: Int,
            types: Set<AgentCommitType>,
            limit: Int,
        ): List<IndexedAgentCommit> {
            val agent = requireAgent(agentId)
            if (agent.storage.cacheNonce() != cacheNonce) throw CacheNonceMismatch()
            return agent.storage.getFirstCommitsIn(fromInclusive..toInclusive, types, limit)
        }

        override suspend fun getLastCommitsIn(
            agentId: AgentId,
            cacheNonce: Long,
            fromInclusive: Int,
            toInclusive: Int,
            types: Set<AgentCommitType>,
            limit: Int,
        ): List<IndexedAgentCommit> {
            val agent = requireAgent(agentId)
            if (agent.storage.cacheNonce() != cacheNonce) throw CacheNonceMismatch()
            return agent.storage.getLastCommitsIn(fromInclusive..toInclusive, types, limit)
        }

        override suspend fun summarizeWorkIntervals(
            agentId: AgentId,
            cacheNonce: Long,
            ranges: List<WorkIntervalRange>,
        ): List<WorkIntervalSummary> {
            val agent = requireAgent(agentId)
            if (agent.storage.cacheNonce() != cacheNonce) throw CacheNonceMismatch()
            return agent.storage.summarizeWorkIntervals(ranges)
        }

        override suspend fun reconfigureAgentExecution(
            agentId: AgentId,
            request: ReconfigureAgentExecutionRequest,
        ): ReconfigureAgentExecutionResult {
            val agent = requireAgent(agentId)
            if (agent.running.value) {
                return ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy)
            }
            val expectedNonce = request.expectNonce?.toLongOrNull()
            if (expectedNonce != null && agent.storage.cacheNonce() != expectedNonce) {
                return ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.BaselineMismatch)
            }
            val latest = agent.storage.latestIndex()
            val current = if (latest >= 0) agent.storage.getSettingsAtOrNull(latest) else null
            if (current == null) {
                return ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.Unsupported)
            }
            if (!providerMatchesEnvironment(request.targetProviderConfig, request.targetCwd)) {
                return ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AcpEnvironmentMismatch)
            }
            val nextRunner = current.runner.takeIf { it.providerConfig == request.targetProviderConfig }
                ?: AgentRunnerSettings.fresh(request.targetProviderConfig)
            val updated = current.copy(
                cwd = request.targetCwd,
                runner = nextRunner,
            )
            val commitIndex = if (updated == current) latest else agent.storage.commit(listOf(updated))
            agent.updatedAt = Clock.System.now()
            if (agent.agentId == agent.rootAgentId && updated != current) mutex.withLock {
                bumpGroupLocked(current.cwd.environmentId, current.cwd.path)
                if (current.cwd != updated.cwd) bumpGroupLocked(updated.cwd.environmentId, updated.cwd.path)
            }
            return ReconfigureAgentExecutionResult.Updated(
                commitIndex = commitIndex,
                workspace = request.targetCwd,
                runner = nextRunner,
                compacted = false,
            )
        }

        override suspend fun renameSession(agentId: AgentId, name: String) {
            val trimmed = name.trim()
            require(trimmed.isNotBlank()) { "Session name must not be blank." }
            val agent = requireAgent(agentId)
            val latest = agent.storage.latestIndex()
            val current = if (latest >= 0) agent.storage.getSettingsAtOrNull(latest) else null
            if (current == null) throw AgentNotFound()
            if (current.name != trimmed) {
                agent.storage.commit(listOf(current.copy(name = trimmed)))
                agent.updatedAt = Clock.System.now()
                groupsNonce.update { it + 1L }
            }
        }

        override suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> =
            requireAgent(agentId).acpConfigOptions.value

        override fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>> = flow {
            val agent = requireAgent(agentId)
            agent.acpConfigOptions.collect { emit(it) }
        }

        override suspend fun setAcpConfigOption(
            agentId: AgentId,
            configId: String,
            value: String,
        ): List<AcpConfigOption> {
            val agent = requireAgent(agentId)
            val latest = agent.storage.latestIndex()
            val current = if (latest >= 0) agent.storage.getSettingsAtOrNull(latest) else null
            val runner = current?.runner as? AgentRunnerSettings.Acp
                ?: error("ACP config options are only available for ACP sessions.")
            agent.storage.commit(listOf(current.copy(runner = runner.copy(providerConfig = runner.providerConfig.copy(configOverrides = runner.providerConfig.configOverrides + (configId to value))))))
            agent.acpConfigOptions.update { options ->
                options.map { if (it.id == configId) it.copy(currentValue = value) else it }
            }
            return agent.acpConfigOptions.value
        }

        override suspend fun compareAndSetSettings(
            agentId: AgentId,
            expect: KodexAgentSettings,
            update: KodexAgentSettings,
        ): Boolean {
            val agent = requireAgent(agentId)
            val latest = agent.storage.latestIndex()
            val current = if (latest >= 0) agent.storage.getSettingsAtOrNull(latest) else null
            if (current != expect) return false
            if (current != update) {
                agent.storage.commit(listOf(update))
                agent.updatedAt = Clock.System.now()
                groupsNonce.update { it + 1L }
            }
            return true
        }

        override suspend fun getState(agentId: AgentId): AgentStateValue = requireAgent(agentId).state.value
        override fun getStateFlow(agentId: AgentId): Flow<AgentStateValue> = flow {
            val agent = requireAgent(agentId)
            agent.state.collect { emit(it) }
        }

        override fun currentFlow(agentId: AgentId, nonce: Long): Flow<AgentStreamEvent> = flow {
            throw NoMatchException()
        }

        override suspend fun submit(
            agentId: AgentId,
            content: List<ContentItem>,
            expectedInvocationId: String?,
        ) {
            val agent = requireAgent(agentId)
            if (agent.completed) throw AgentCompleted()
            if (expectedInvocationId != null && agent.invocationId != expectedInvocationId) {
                throw AgentNotActive()
            }
            val message = StableUserMessage(content)
            val shouldStart = agent.turnMutex.withLock {
                if (agent.running.value) {
                    agent.pendingSteer.update { it + message }
                    agent.responseJob?.cancel()
                    false
                } else {
                    agent.storage.commit(listOf(message))
                    agent.updatedAt = Clock.System.now()
                    agent.state.value = AgentStateValue.UserMessage
                    true
                }
            }
            if (shouldStart) startTurnIfIdle(agent)
        }

        override suspend fun submitAskUserAnswer(
            agentId: AgentId,
            askId: AskId,
            response: RequestUserInputResponse,
        ) {
            val agent = requireAgent(agentId)
            val latest = agent.storage.latestIndex()
            val snapshot = if (latest >= 0) {
                agent.storage.getLastCommitsIn(0..latest, setOf(AgentCommitType.AskUserSnapshot), 1)
                    .singleOrNull()?.commit as? AskUserSnapshot
            } else null
            val existing = snapshot?.entries?.firstOrNull { it.askId == askId }
                ?: throw AskAnswerRejected(alreadyAnswered = false)
            if (existing.answer != null) throw AskAnswerRejected(alreadyAnswered = true)
            val answeredAt = Clock.System.now()
            val updatedEntries = snapshot.entries.map {
                if (it.askId == askId) it.copy(answer = AskUserAnswer(response, answeredAt)) else it
            }
            agent.storage.commit(
                listOf(
                    AskUserSnapshot(updatedEntries),
                    StableAskUserEvent(askId, existing.questions, response),
                ),
            )
            agent.updatedAt = answeredAt
            groupsNonce.update { it + 1 }
        }

        override suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable> =
            requireAgent(agentId).pendingSteer.value

        override fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>> = flow {
            val agent = requireAgent(agentId)
            agent.pendingSteer.collect { emit(it) }
        }

        override suspend fun createAskUser(
            agentId: AgentId,
            arguments: RequestUserInputArgs,
            deliveryMode: AskUserDeliveryMode,
        ): AskUserEntry {
            val agent = requireAgent(agentId)
            val latest = agent.storage.latestIndex()
            val existing = if (latest >= 0) {
                (agent.storage.getLastCommitsIn(0..latest, setOf(AgentCommitType.AskUserSnapshot), 1)
                    .singleOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty()
            } else emptyList()
            val now = Clock.System.now()
            val entry = AskUserEntry(
                askId = AskId(agent.nextAskId++),
                questions = arguments,
                answer = null,
                createdAt = now,
            )
            agent.storage.commit(listOf(AskUserSnapshot(existing + entry)))
            agent.updatedAt = now
            groupsNonce.update { it + 1 }
            return entry
        }

        override suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse {
            requireAgent(agentId)
            return search(commands)
        }

        override suspend fun generateImage(
            agentId: AgentId,
            arguments: ImageGenToolArguments,
        ): GeneratedImagePayload = error("FakeBackendServices does not support image generation.")

        override suspend fun resume(agentId: AgentId) {
            val agent = requireAgent(agentId)
            if (agent.completed) throw AgentCompleted()
            startTurnIfIdle(agent)
            agent.turnJob?.join()
        }

        override suspend fun requestResume(agentId: AgentId): Boolean {
            val agent = requireAgent(agentId)
            if (agent.completed) throw AgentCompleted()
            if (agent.running.value) return false
            startTurnIfIdle(agent)
            return true
        }

        override suspend fun forcedCompact(agentId: AgentId): Int = requireAgent(agentId).storage.latestIndex()
        override suspend fun clearPending(agentId: AgentId): Int = requireAgent(agentId).storage.latestIndex()

        override suspend fun revertHistory(
            agentId: AgentId,
            untilExclusive: Int,
            expectedCacheNonce: Long,
        ) {
            val agent = requireAgent(agentId)
            if (agent.storage.cacheNonce() != expectedCacheNonce) throw CacheNonceMismatch()
            agent.storage.revert(untilExclusive)
            agent.pendingSteer.value = emptyList()
            agent.state.value = deriveState(agent.storage)
            agent.updatedAt = Clock.System.now()
        }

        override suspend fun getRunningTurn(agentId: AgentId): Boolean = requireAgent(agentId).running.value
        override fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean> = flow {
            val agent = requireAgent(agentId)
            agent.running.collect { emit(it) }
        }

        override suspend fun cancelRunningTurn(agentId: AgentId) {
            val agent = requireAgent(agentId)
            val job = agent.turnMutex.withLock { agent.turnJob }
            job?.cancelAndJoin()
        }

        override suspend fun submitControl(
            agentId: AgentId,
            command: TurnControl,
            expectedInvocationId: String?,
        ): ControlAdmission {
            val agent = requireAgent(agentId)
            if (agent.completed) throw AgentCompleted()
            if (expectedInvocationId != null &&
                (command !is TurnControl.Steer || agent.invocationId != expectedInvocationId)
            ) throw AgentNotActive()
            agent.controlResults[command.commandId]?.let { return ControlAdmission.AlreadySettled(it) }
            val epoch = agent.storage.cacheNonce()
            if (command.expectedEpoch != null && command.expectedEpoch != epoch) {
                val rejected = ControlResult.Rejected(ControlRejection.StaleEpoch)
                agent.controlResults[command.commandId] = rejected
                return ControlAdmission.AlreadySettled(rejected)
            }
            when (command) {
                is TurnControl.Steer -> {
                    val shouldStart = agent.turnMutex.withLock {
                        if (agent.running.value) {
                            agent.pendingSteer.update { it + command.events }
                            agent.responseJob?.cancel()
                            false
                        } else {
                            agent.storage.commit(command.events)
                            agent.updatedAt = Clock.System.now()
                            agent.state.value = deriveState(agent.storage)
                            true
                        }
                    }
                    if (shouldStart) startTurnIfIdle(agent)
                }
                is TurnControl.Resume -> {
                    requestResume(agentId)
                    agent.controlResults[command.commandId] = ControlResult.Applied(epoch, agent.storage.latestIndex())
                    return ControlAdmission.Accepted
                }
                is TurnControl.Compact -> {
                    val latest = forcedCompact(agentId)
                    agent.controlResults[command.commandId] = ControlResult.Applied(epoch, latest)
                    return ControlAdmission.AlreadySettled(agent.controlResults.getValue(command.commandId))
                }
                is TurnControl.ClearPending -> {
                    val latest = clearPending(agentId)
                    agent.controlResults[command.commandId] = ControlResult.Applied(epoch, latest)
                    return ControlAdmission.AlreadySettled(agent.controlResults.getValue(command.commandId))
                }
                is TurnControl.Revert -> {
                    revertHistory(agentId, command.untilExclusive, command.targetEpoch)
                    val latest = agent.storage.latestIndex()
                    agent.controlResults[command.commandId] = ControlResult.Applied(
                        agent.storage.cacheNonce(), latest,
                    )
                    return ControlAdmission.AlreadySettled(agent.controlResults.getValue(command.commandId))
                }
                is TurnControl.ReconfigureExecution -> {
                    val rejected = ControlResult.Rejected(ControlRejection.Unsupported, "Fake execution reconfiguration is unavailable.")
                    agent.controlResults[command.commandId] = rejected
                    return ControlAdmission.AlreadySettled(rejected)
                }
            }
            val applied = ControlResult.Applied(epoch, agent.storage.latestIndex())
            agent.controlResults[command.commandId] = applied
            return ControlAdmission.AlreadySettled(applied)
        }

        override fun observeControls(agentId: AgentId): Flow<ControlQueueSnapshot> = flow {
            val agent = requireAgent(agentId)
            agent.pendingSteer.collect { events ->
                emit(
                    ControlQueueSnapshot(
                        if (events.isEmpty()) emptyList() else listOf(
                            TurnControl.Steer(
                                commandId = "fake-pending-${agent.agentId.value}",
                                targetEpoch = agent.storage.cacheNonce(),
                                events = events,
                            ),
                        ),
                    ),
                )
            }
        }

        override suspend fun getControlResult(agentId: AgentId, commandId: String): ControlResult? =
            requireAgent(agentId).controlResults[commandId]

        override suspend fun getControlLease(agentId: AgentId): AgentControlLease? =
            requireAgent(agentId).turnLeaseId?.let(::AgentControlLease)

        override fun observeControlLease(agentId: AgentId): Flow<AgentControlLease?> = flow {
            val agent = requireAgent(agentId)
            agent.running.collect { emit(agent.turnLeaseId?.let(::AgentControlLease)) }
        }

        override suspend fun stopTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?): AgentControlStopResult {
            val agent = requireAgent(agentId)
            val current = agent.turnLeaseId
            if (current == null) return AgentControlStopResult.NoActiveLease
            if (expectedLeaseId == null || expectedLeaseId != current) return AgentControlStopResult.LeaseChanged
            cancelRunningTurn(agentId)
            return AgentControlStopResult.Requested
        }
    }

    private fun directoryFailure(environmentId: String): DirectoryQueryFailure? = when (
        environmentsFlow.value.firstOrNull { it.environmentId.value == environmentId }?.status
    ) {
        null -> DirectoryQueryFailure.UnknownEnvironment
        EnvironmentStatus.Online -> null
        EnvironmentStatus.Offline -> DirectoryQueryFailure.EnvironmentOffline
        EnvironmentStatus.Revoked -> DirectoryQueryFailure.EnvironmentRevoked
    }

    private suspend fun resolvePath(raw: String, launchBase: String): Path? {
        val candidate = when {
            raw == "~" -> home ?: return null
            raw.startsWith("~/") -> home?.let { Path(it, raw.removePrefix("~/")) } ?: return null
            raw.startsWith("/") -> Path(raw)
            launchBase.isNotBlank() -> Path(Path(launchBase), raw)
            else -> return null
        }
        return runCatching { SystemCoroutineFileSystem.resolve(candidate) }.getOrElse { candidate }
    }
}

public actual suspend fun <R> withFakeBackendServices(
    home: Path,
    defaults: BackendSettings,
    models: List<ModelInfo>,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    search: suspend (SearchCommands) -> SearchResponse,
    seed: suspend CoroutineScope.(FakeBackendServices) -> Unit,
    block: suspend CoroutineScope.(FakeBackendServices) -> R,
): R = coroutineScope {
    val backendJob = SupervisorJob(coroutineContext[Job])
    val backendScope = CoroutineScope(coroutineContext + backendJob)
    val backend = FakeBackendServices(backendScope, defaults, models, response, search, home)
    try {
        seed(backend)
        block(backend)
    } finally {
        withContext(NonCancellable) {
            backend.shutdown()
            backendJob.cancelAndJoin()
        }
    }
}

public actual class FakeRpcFrontendFixture internal constructor(
    actual override val coroutineContext: kotlin.coroutines.CoroutineContext,
    public actual val root: Path,
    public actual val services: RpcServices,
    public actual val views: RpcSessionViews,
    public actual val global: RpcGlobalSettings,
    public actual val sessions: PersistedSessionViewModelRegistry,
    public actual val drafts: DefaultNewSessionViewModelFactory,
    public actual val models: StateFlow<List<ModelInfo>>,
    public actual val failures: StateFlow<List<Throwable>>,
    private val finish: CompletableDeferred<Unit>,
) : CoroutineScope {
    internal lateinit var completion: Deferred<Unit>

    public actual suspend fun create(name: String): PersistedSessionViewModel {
        val session = sessions.open((services.global.spawnSession(SessionSpawnRequest(cwd = AgentCwd(FakeDaemonId, root.toString()))) as SessionSpawnResult.Created).rootAgentId)
        session.rename(name)
        session.settings.first { it.name == name }
        return session
    }

    public actual fun draft(): NewSessionViewModel =
        drafts.create(NewSessionViewModelArguments(root.toString()))

    public actual suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        finish.complete(Unit)
        completion.await()
    }
}

public actual suspend fun startFakeRpcFrontendFixture(
    scope: CoroutineScope,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    seed: suspend CoroutineScope.(FakeBackendServices, Path) -> Unit,
    frontendDispatcher: CoroutineDispatcher?,
): FakeRpcFrontendFixture {
    val ready = CompletableDeferred<FakeRpcFrontendFixture>()
    val finish = CompletableDeferred<Unit>()
    val job = scope.async(Dispatchers.Default) {
        val root = Path(SystemTemporaryDirectory, "kodex-fake-rpc-ui-test-${Random.nextLong()}")
        try {
            SystemCoroutineFileSystem.createDirectories(root)
            val resolvedRoot = SystemCoroutineFileSystem.resolve(root)
            withFakeBackendServices(
                home = resolvedRoot,
                response = response,
                seed = { backend -> seed(backend, resolvedRoot) },
            ) { backend ->
                withInMemoryRpc(backend::register) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw))
                    val frontendJob = SupervisorJob(coroutineContext[Job])
                    val frontendScope = CoroutineScope(
                        coroutineContext + frontendJob + (frontendDispatcher ?: Dispatchers.Default),
                    )
                    try {
                        val global = RpcGlobalSettings.open(services.global, frontendScope, 80)
                        try {
                            val models = global.models
                            val failures = MutableStateFlow<List<Throwable>>(emptyList())
                            val views = RpcSessionViews(
                                frontendScope,
                                services,
                                models,
                                reportUnhandledError = { error -> failures.update { it + error } },
                                environments = global.environments,
                                providerCatalogs = global.providerCatalogs,
                            )
                            val drafts = DefaultNewSessionViewModelFactory(views, views, global, frontendScope)
                            try {
                                ready.complete(
                                    FakeRpcFrontendFixture(
                                        frontendScope.coroutineContext,
                                        resolvedRoot,
                                        services,
                                        views,
                                        global,
                                        views,
                                        drafts,
                                        models,
                                        failures,
                                        finish,
                                    ),
                                )
                                finish.await()
                            } finally {
                                withContext(NonCancellable) { views.shutdown() }
                            }
                        } finally {
                            withContext(NonCancellable) { global.close() }
                        }
                    } finally {
                        withContext(NonCancellable) { frontendJob.cancelAndJoin() }
                    }
                }
            }
        } catch (error: Throwable) {
            ready.completeExceptionally(error)
            throw error
        } finally {
            withContext(NonCancellable) { fakeDeleteTestDirectory(root) }
        }
    }
    return try {
        ready.await().also { it.completion = job }
    } catch (error: Throwable) {
        job.cancel()
        withContext(NonCancellable) { job.join() }
        throw error
    }
}

private class FakeInMemoryFrontendConnection(private val client: RpcClient) :
    FrontendRpcConnection, RpcClient by client {
    override val state = MutableStateFlow(BackendConnectionState.Connected)
    override val failureReason = MutableStateFlow<String?>(null)
    override val available: Boolean get() = true
    override fun bindOperation(): RpcClient = client
    override fun onReconnection(handler: suspend (RpcClient, () -> Boolean) -> Unit) = Unit
}

public actual suspend fun <R> withFakeKodexApplication(
    home: Path,
    workingDirectory: String,
    applicationWidth: Int?,
    defaults: BackendSettings,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R {
    SystemCoroutineFileSystem.createDirectories(home)
    val resolvedHome = SystemCoroutineFileSystem.resolve(home)
    val cwd = SystemCoroutineFileSystem.resolve(Path(workingDirectory)).toString()
    return withFakeBackendServices(
        home = resolvedHome,
        defaults = defaults,
        response = response,
    ) { backend ->
        withInMemoryRpc(registerServices = { backend.register(this) }) { client ->
            withFrontendApplication(
                FakeInMemoryFrontendConnection(client),
                cwd,
                applicationWidth,
            ) { app ->
                render(app)
            }
        }
    }
}
