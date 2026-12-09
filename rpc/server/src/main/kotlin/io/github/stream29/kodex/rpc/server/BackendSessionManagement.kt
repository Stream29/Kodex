package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentsession.contract.AgentForkCacheNonceMismatch
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.attachSessionTitleGeneration
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal class BackendSessionManagement(
    private val repository: KodexSessionRepository,
    private val newSessionDefaults: () -> KodexNewSessionSettings,
    private val titleSettings: () -> SessionTitleSettings,
    private val titleGenerator: SessionTitleGenerator,
    private val providerStore: BackendProviderStore? = null,
    private val acpClientConfigService: AcpClientConfigService? = null,
    private val checkAdmission: () -> Unit = {},
    private val validateEnvironmentDirectory: suspend (String, DirectoryQuery) -> DirectoryValidationResult? = { _, _ -> null },
) {
    private val operations: CoroutineScope = repository.supervisorChildScope()
    private val commands = Mutex()

    private suspend fun <T> inBackend(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        repository.ensureActive()
        checkAdmission()
        return operations.async {
            repository.ensureActive()
            checkAdmission()
            block()
        }.await()
    }

    suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> = inBackend {
        commands.withLock {
            repository.listEntries(includeArchived).map { it.toCatalogEntry() }
                .sortedWith(compareByDescending<SessionCatalogEntry> { it.updatedAt }.thenByDescending { it.rootAgentId })
        }
    }

    suspend fun createSession(
        cwd: String,
        environmentId: String,
        providerId: String? = null,
        acpClientConfigId: String? = null,
        acpConfigOverrides: Map<String, String> = emptyMap(),
    ): AgentId = inBackend {
        commands.withLock {
            val normalizedEnvId = environmentId.trim()
            if (normalizedEnvId.isEmpty()) throw globalRejection(
                BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                "Select an online kodex daemon before creating a session.",
            )
            val normalizedProviderId = providerId?.trim()?.takeIf(String::isNotEmpty)
            val normalizedAcpId = acpClientConfigId?.trim()?.takeIf(String::isNotEmpty)
            if (normalizedProviderId != null && normalizedAcpId != null) {
                throw globalRejection(
                    BusinessErrorCode.INVALID_REQUEST,
                    "Specify either providerId or acpClientConfigId, not both.",
                )
            }
            val resolvedCwd = requireValidatedDirectory(normalizedEnvId, cwd, invalid = {
                globalRejection(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, it)
            }) { query ->
                validateEnvironmentDirectory(normalizedEnvId, query)
            }
            val defaults = newSessionDefaults()
            val runner: AgentRunnerSettings = if (normalizedAcpId != null) {
                val config = acpClientConfigService?.getClientConfig(normalizedAcpId)
                    ?: throw globalRejection(
                        BusinessErrorCode.INVALID_REQUEST,
                        "ACP client profile '$normalizedAcpId' does not exist.",
                    )
                if (config.environmentId != normalizedEnvId) {
                    throw globalRejection(
                        BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                        "ACP client profile '${config.name}' is bound to environment '${config.environmentId}', not '$normalizedEnvId'.",
                    )
                }
                AgentRunnerSettings.Acp(
                    clientConfigId = config.id,
                    configOverrides = config.defaults + acpConfigOverrides,
                )
            } else {
                val resolvedProviderId = normalizedProviderId
                    ?: defaults.providerId
                    ?: providerStore?.defaultLlmProviderId()
                if (normalizedProviderId != null && providerStore != null) {
                    val record = providerStore.getProviderRecord(normalizedProviderId)
                    if (record == null || ProviderCapability.Llm !in record.capabilities) {
                        throw globalRejection(
                            BusinessErrorCode.INVALID_REQUEST,
                            "LLM provider '$normalizedProviderId' does not exist or does not support LLM execution.",
                        )
                    }
                }
                AgentRunnerSettings.Responses(
                    providerId = resolvedProviderId,
                    model = defaults.model,
                    reasoning = Reasoning(effort = defaults.reasoningEffort),
                    serviceTier = defaults.serviceTier,
                )
            }
            val initialSettings = KodexAgentSettings(
                environmentId = normalizedEnvId,
                cwd = resolvedCwd,
                requestUserInputMode = defaults.requestUserInputMode,
                runner = runner,
            )
            create(
                initialSettings = initialSettings,
                attachAutoTitle = true,
                environmentId = normalizedEnvId,
            ) { "Session $it" }.first
        }
    }

    suspend fun getSessionEnvironmentId(agentId: AgentId): String = inBackend {
        repository.getSessionEnvironmentId(agentId)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: throw SessionNotFound()
    }

    suspend fun spawnSession(
        request: SessionSpawnRequest,
        modelsForProvider: (providerId: String?) -> List<ModelInfo>,
    ): SessionSpawnResult = inBackend {
        commands.withLock {
            val requestedEnvironmentId = request.environmentId
            if (requestedEnvironmentId != null && requestedEnvironmentId.isBlank()) {
                return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
            val requestedProviderId = request.providerId?.trim()?.takeIf(String::isNotEmpty)
            val requestedAcpId = request.acpClientConfigId?.trim()?.takeIf(String::isNotEmpty)
            if (requestedProviderId != null && requestedAcpId != null) {
                return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
            val inherited = request.source?.let { source ->
                val owner = repository.openSessions.value[source.agentId]
                if (owner == null || !owner.coroutineContext.job.isActive || owner.runtime.invocationId != source.invocationId) {
                    return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
                }
                owner.storage.getSettingsAtOrNull(Int.MAX_VALUE)
                    ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
            }
            val sourceEnvId = request.source?.let { source ->
                repository.getSessionEnvironmentId(source.agentId)?.trim()?.takeIf(String::isNotEmpty)
                    ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
            }
            val effectiveEnvironmentId = requestedEnvironmentId?.trim()
                ?: sourceEnvId
                ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRequired)
            // Forbid inheriting or rebasing cwd across different execution environments.
            val inheritedCwd = inherited?.cwd?.takeIf { sourceEnvId == effectiveEnvironmentId }
            val target = request.workingDirectory ?: inheritedCwd ?: "~"
            val cwd = when (val result = validateEnvironmentDirectory(
                effectiveEnvironmentId,
                DirectoryQuery(target, inheritedCwd.orEmpty(), effectiveEnvironmentId),
            )) {
                is DirectoryValidationResult.Directory -> result.path
                is DirectoryValidationResult.Failure ->
                    return@withLock SessionSpawnResult.Rejected(result.reason.toSpawnRejection())
                null -> return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentOffline)
            }
            val defaults = newSessionDefaults()
            val inheritedResponses = inherited?.runner as? AgentRunnerSettings.Responses
            val inheritedAcp = inherited?.runner as? AgentRunnerSettings.Acp

            val runner: AgentRunnerSettings = when {
                requestedAcpId != null -> {
                    val config = acpClientConfigService?.getClientConfig(requestedAcpId)
                        ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    if (config.environmentId != effectiveEnvironmentId) {
                        return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    }
                    AgentRunnerSettings.Acp(
                        clientConfigId = config.id,
                        configOverrides = config.defaults + request.acpConfigOverrides,
                    )
                }

                requestedProviderId == null && request.model == null && request.reasoningEffort == null &&
                    request.serviceTier == null && inheritedAcp != null -> {
                    val config = acpClientConfigService?.getClientConfig(inheritedAcp.clientConfigId)
                        ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    if (config.environmentId != effectiveEnvironmentId) {
                        return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    }
                    AgentRunnerSettings.Acp(
                        clientConfigId = inheritedAcp.clientConfigId,
                        configOverrides = inheritedAcp.configOverrides + request.acpConfigOverrides,
                    )
                }

                else -> {
                    if (requestedProviderId != null && providerStore != null) {
                        val record = providerStore.getProviderRecord(requestedProviderId)
                        if (record == null || ProviderCapability.Llm !in record.capabilities) {
                            return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
                        }
                    }
                    val resolvedProviderId = requestedProviderId
                        ?: inheritedResponses?.providerId
                        ?: defaults.providerId
                        ?: providerStore?.defaultLlmProviderId()
                    val model = request.model ?: inheritedResponses?.model ?: defaults.model
                    val effort = request.reasoningEffort ?: inheritedResponses?.reasoning?.effort ?: defaults.reasoningEffort
                    val tier = request.serviceTier ?: inheritedResponses?.serviceTier ?: defaults.serviceTier
                    if (!supportsSpawnConfiguration(modelsForProvider(resolvedProviderId), model, request.model != null, effort, tier)) {
                        return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    }
                    AgentRunnerSettings.Responses(
                        providerId = resolvedProviderId,
                        model = model,
                        reasoning = Reasoning(effort = effort),
                        serviceTier = tier,
                    )
                }
            }

            val initial = KodexAgentSettings(
                environmentId = effectiveEnvironmentId,
                cwd = cwd,
                requestUserInputMode = request.requestUserInputMode ?: inherited?.requestUserInputMode ?: defaults.requestUserInputMode,
                runner = runner,
            )
            val (rootAgentId, created) = create(initial, attachAutoTitle = true, environmentId = effectiveEnvironmentId) { "Session $it" }
            SessionSpawnResult.Created(rootAgentId, created.runtime.invocationId)
        }
    }

    suspend fun isRootAgent(agentId: AgentId): Boolean = inBackend {
        repository.getAgentRecord(agentId)?.let { it.parentAgentId == null } == true
    }

    suspend fun archiveSession(rootAgentId: AgentId): Unit = inBackend {
        commands.withLock {
            requireRootSession(rootAgentId)
            repository.getEntry(rootAgentId).archive()
        }
    }

    suspend fun unarchiveSession(rootAgentId: AgentId): Unit = inBackend {
        commands.withLock {
            requireRootSession(rootAgentId)
            repository.getEntry(rootAgentId).unarchive()
        }
    }

    suspend fun deleteSession(rootAgentId: AgentId): Boolean = inBackend {
        commands.withLock {
            val record = repository.getAgentRecord(rootAgentId) ?: return@withLock false
            if (record.parentAgentId != null) throw SessionNotFound()
            try {
                repository.delete(rootAgentId)
            } catch (_: RunningSubagentsPreventDeletion) {
                throw SessionHasRunningSubagents()
            }
            true
        }
    }

    suspend fun forkAgent(agentId: AgentId): AgentId = fork(agentId, null, null)

    suspend fun forkAgentHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ): AgentId = fork(agentId, untilExclusive, expectedCacheNonce)

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun fork(agentId: AgentId, boundary: Int?, nonce: Long?): AgentId = inBackend {
        commands.withLock {
            if (repository.getAgentRecord(agentId) == null) throw AgentNotFound()
            val source = repository.openSessions.value[agentId]?.takeIf { it.coroutineContext.job.isActive }
            if (nonce != null && source == null) throw AgentNotActive()
            // Hard constraint: active ACP sessions do not support Fork.
            val currentSourceSettings = source?.storage?.getSettingsAtOrNull(Int.MAX_VALUE)
            if (currentSourceSettings?.runner is AgentRunnerSettings.Acp) {
                throw globalRejection(
                    BusinessErrorCode.FORK_NOT_ALLOWED,
                    "Forking is not supported for ACP sessions.",
                )
            }
            var copy: AgentForkCopy? = null
            suspend fun capture() {
                currentCoroutineContext().ensureActive()
                // Keep the allocation receipt even if backend cancellation arrives during the copy.
                withContext(NonCancellable) {
                    copy = repository.createAgentFork(
                        sourceAgentId = agentId,
                        expectedOwner = source,
                        untilExclusive = boundary,
                        expectedCacheNonce = nonce,
                    ) ?: throw AgentNotFound()
                }
            }
            try {
                if (source == null) {
                    capture()
                } else {
                    if (source.runtime.runningTurn.value != null) throw AgentForkRejected.Running()
                    source.runtime.modify {
                        if (nonce != null && source.storage.cacheNonce.value != nonce) throw CacheNonceMismatch()
                        capture()
                    }
                }
                val (targetRootAgentId, settings) = checkNotNull(copy)
                if (settings.runner is AgentRunnerSettings.Acp) {
                    withContext(NonCancellable) { runCatching { repository.delete(targetRootAgentId) } }
                    throw globalRejection(
                        BusinessErrorCode.FORK_NOT_ALLOWED,
                        "Forking is not supported for ACP sessions.",
                    )
                }
                val target = repository.open(targetRootAgentId)
                try {
                    val forkedRunner = when (val runner = settings.runner) {
                        is AgentRunnerSettings.Responses -> runner.copy(turnState = null)
                        is AgentRunnerSettings.Acp -> runner.copy(externalSessionId = null)
                    }
                    target.runtime.modify { storage ->
                        storage.commit(
                            settings.copy(
                                threadId = Uuid.generateV7().toString(),
                                turnId = Uuid.generateV7().toString(),
                                name = "[fork] ${settings.name.trim().ifEmpty { "Session $targetRootAgentId" }}",
                                runner = forkedRunner,
                            ),
                        )
                    }
                } finally {
                    withContext(NonCancellable) { repository.closeSession(targetRootAgentId) }
                }
                targetRootAgentId
            } catch (_: AgentForkSourceChanged) {
                throw AgentNotActive()
            } catch (_: AgentForkCacheNonceMismatch) {
                throw CacheNonceMismatch()
            } catch (failure: AgentForkRejected) {
                val code = when (failure) {
                    is AgentForkRejected.Running -> BusinessErrorCode.TURN_BUSY
                    is AgentForkRejected.Boundary -> BusinessErrorCode.INVALID_HISTORY_BOUNDARY
                    is AgentForkRejected.Uninitialized -> if (boundary == null) BusinessErrorCode.FORK_NOT_ALLOWED
                    else BusinessErrorCode.INVALID_HISTORY_BOUNDARY
                }
                throw globalRejection(code, checkNotNull(failure.message))
            } catch (failure: Throwable) {
                copy?.let { (targetRootAgentId, _) ->
                    withContext(NonCancellable) {
                        runCatching { repository.delete(targetRootAgentId) }.onFailure(failure::addSuppressed)
                    }
                }
                throw failure
            }
        }
    }

    internal suspend fun <T> withPersistedAgent(agentId: AgentId, action: suspend (StoredAgent) -> T): T = inBackend {
        commands.withLock {
            action(repository.getAgentRecord(agentId) ?: throw AgentNotFound())
        }
    }

    private suspend fun create(
        initialSettings: KodexAgentSettings,
        attachAutoTitle: Boolean,
        environmentId: String,
        name: (AgentId) -> String,
    ): Pair<AgentId, KodexAgentSession> {
        val rootAgentId = repository.create(environmentId)
        try {
            val session = repository.open(rootAgentId)
            session.runtime.modify { it.initialize(initialSettings.copy(name = name(rootAgentId))) }
            if (attachAutoTitle) {
                attachSessionTitleGeneration(
                    scope = session.runtime,
                    agentState = session.runtime,
                    settings = titleSettings,
                    generator = titleGenerator,
                    manuallyRenamed = { repository.isManuallyRenamed(rootAgentId) },
                )
            }
            return rootAgentId to session
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching { repository.delete(rootAgentId) }.onFailure(failure::addSuppressed)
            }
            throw failure
        }
    }

    private suspend fun requireRootSession(rootAgentId: AgentId) {
        val record = repository.getAgentRecord(rootAgentId) ?: throw SessionNotFound()
        if (record.parentAgentId != null) throw SessionNotFound()
    }
}
