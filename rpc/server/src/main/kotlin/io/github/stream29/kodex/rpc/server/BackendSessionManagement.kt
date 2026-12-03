package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentsession.contract.AgentForkCacheNonceMismatch
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.attachSessionTitleGeneration
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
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
    private val checkAdmission: () -> Unit = {},
    private val validateEnvironmentDirectory: suspend (String, DirectoryQuery) -> DirectoryValidationResult? = { _, _ -> null },
    private val isEnvironmentRevoked: suspend (String) -> Boolean = { false },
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
        environmentId: String = BuiltInLocalEnvironmentIdValue,
    ): AgentId = inBackend {
        commands.withLock {
            val normalizedEnvId = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
            if (normalizedEnvId != BuiltInLocalEnvironmentIdValue && isEnvironmentRevoked(normalizedEnvId)) {
                throw IllegalArgumentException("Environment '$normalizedEnvId' is revoked.")
            }
            val resolvedCwd = if (normalizedEnvId == BuiltInLocalEnvironmentIdValue) {
                resolveSpawnDirectory(cwd, mustBeAbsolute = false)
                    ?: throw IllegalArgumentException("Invalid working directory '$cwd' on environment '$normalizedEnvId'.")
            } else {
                val remoteValidated = validateEnvironmentDirectory(
                    normalizedEnvId,
                    DirectoryQuery(
                        path = cwd,
                        launchBaseDirectory = "",
                        environmentId = normalizedEnvId,
                    ),
                )
                when (remoteValidated) {
                    is DirectoryValidationResult.Directory -> remoteValidated.path
                    is DirectoryValidationResult.Failure ->
                        throw IllegalArgumentException(
                            "Invalid working directory '$cwd' on environment '$normalizedEnvId': ${remoteValidated.reason}",
                        )
                    null ->
                        throw IllegalArgumentException(
                            "Environment '$normalizedEnvId' is unavailable or cannot validate working directory '$cwd'.",
                        )
                }
            }
            val defaults = newSessionDefaults()
            val initialSettings = KodexAgentSettings(
                model = defaults.model,
                reasoning = Reasoning(effort = defaults.reasoningEffort),
                serviceTier = defaults.serviceTier,
                requestUserInputMode = defaults.requestUserInputMode,
                cwd = resolvedCwd,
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

    suspend fun spawnSession(request: SessionSpawnRequest, models: () -> List<ModelInfo>): SessionSpawnResult = inBackend {
        commands.withLock {
            val requestedEnvironmentId = request.environmentId
            if (requestedEnvironmentId != null && requestedEnvironmentId.isBlank()) {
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
                repository.getSessionEnvironmentId(source.agentId)?.trim()?.ifEmpty { BuiltInLocalEnvironmentIdValue }
            }
            val effectiveEnvironmentId = requestedEnvironmentId?.trim()?.ifEmpty { BuiltInLocalEnvironmentIdValue }
                ?: sourceEnvId
                ?: BuiltInLocalEnvironmentIdValue
            if (effectiveEnvironmentId != BuiltInLocalEnvironmentIdValue && isEnvironmentRevoked(effectiveEnvironmentId)) {
                return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
            // Forbid inheriting or rebasing cwd across different execution environments.
            val canInheritCwd = inherited != null && (sourceEnvId == null || sourceEnvId == effectiveEnvironmentId)
            val cwd = if (effectiveEnvironmentId != BuiltInLocalEnvironmentIdValue) {
                val remoteTargetPath = request.workingDirectory
                    ?: (if (canInheritCwd) inherited.cwd else null)
                    ?: "~"
                val remoteLaunchBase = if (canInheritCwd) inherited.cwd else ""
                val remoteValidated = validateEnvironmentDirectory(
                    effectiveEnvironmentId,
                    DirectoryQuery(
                        path = remoteTargetPath,
                        launchBaseDirectory = remoteLaunchBase,
                        environmentId = effectiveEnvironmentId,
                    ),
                )
                when (remoteValidated) {
                    is DirectoryValidationResult.Directory -> remoteValidated.path
                    is DirectoryValidationResult.Failure, null ->
                        return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidDirectory)
                }
            } else {
                val localRawDirectory = request.workingDirectory
                    ?: (if (canInheritCwd) inherited.cwd else null)
                    ?: request.launchDirectory
                resolveSpawnDirectory(localRawDirectory, mustBeAbsolute = true)
                    ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidDirectory)
            }
            val defaults = newSessionDefaults()
            val model = request.model ?: inherited?.model ?: defaults.model
            val effort = request.reasoningEffort ?: inherited?.reasoning?.effort ?: defaults.reasoningEffort
            val tier = request.serviceTier ?: inherited?.serviceTier ?: defaults.serviceTier
            if (!supportsSpawnConfiguration(models(), model, request.model != null, effort, tier)) {
                return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
            val initial = KodexAgentSettings(
                model = model, reasoning = Reasoning(effort = effort), serviceTier = tier, cwd = cwd,
                requestUserInputMode = request.requestUserInputMode ?: inherited?.requestUserInputMode ?: defaults.requestUserInputMode,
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
                    require(source.runtime.runningTurn.value == null) { "Cannot fork a running Agent." }
                    source.runtime.modify {
                        if (nonce != null && source.storage.cacheNonce.value != nonce) throw CacheNonceMismatch()
                        capture()
                    }
                }
                val (targetRootAgentId, settings) = checkNotNull(copy)
                val target = repository.open(targetRootAgentId)
                try {
                    target.runtime.modify { storage ->
                        storage.commit(
                            settings.copy(
                                threadId = Uuid.generateV7().toString(),
                                turnId = Uuid.generateV7().toString(),
                                turnState = null,
                                name = "[fork] ${settings.name.trim().ifEmpty { "Session $targetRootAgentId" }}",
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

    internal suspend fun <T> withPersistedAgent(agentId: AgentId, action: suspend () -> T): T = inBackend {
        commands.withLock {
            repository.getAgentRecord(agentId) ?: throw AgentNotFound()
            action()
        }
    }

    private suspend fun create(
        initialSettings: KodexAgentSettings,
        attachAutoTitle: Boolean,
        environmentId: String? = null,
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
