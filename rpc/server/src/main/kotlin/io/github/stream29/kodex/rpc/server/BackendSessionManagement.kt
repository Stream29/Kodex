package io.github.stream29.kodex.rpc.server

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
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.attachSessionTitleGeneration
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ModelInfo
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
    private val titleSettings: () -> SessionTitleSettings,
    private val titleGenerator: SessionTitleGenerator,
    private val checkAdmission: () -> Unit = {},
    private val creation: AgentCreationResolver,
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

    suspend fun spawnSession(
        request: SessionSpawnRequest,
        modelsForProvider: (providerId: String?) -> List<ModelInfo>,
    ): SessionSpawnResult = inBackend {
        commands.withLock {
            val inherited = request.source?.let { source ->
                val owner = repository.openSessions.value[source.agentId]
                if (owner == null || !owner.coroutineContext.job.isActive || owner.runtime.invocationId != source.invocationId) {
                    return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
                }
                owner.storage.getSettingsAtOrNull(Int.MAX_VALUE)
                    ?: return@withLock SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
            }
            val initial = when (val resolved = creation.resolve(
                inherited, request.cwd, request.providerConfig, request.requestUserInputMode, modelsForProvider,
            )) {
                is AgentCreation.Ready -> resolved.settings
                is AgentCreation.Rejected -> return@withLock SessionSpawnResult.Rejected(resolved.reason)
            }
            val (rootAgentId, created) = create(initial)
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

    private suspend fun create(initialSettings: KodexAgentSettings): Pair<AgentId, KodexAgentSession> {
        val rootAgentId = repository.create(initialSettings.cwd, initialSettings.runner.providerConfig)
        try {
            val session = repository.open(rootAgentId)
            session.runtime.modify { it.initialize(initialSettings.copy(name = "Session $rootAgentId")) }
            attachSessionTitleGeneration(
                scope = session.runtime,
                agentState = session.runtime,
                settings = titleSettings,
                generator = titleGenerator,
                manuallyRenamed = { repository.isManuallyRenamed(rootAgentId) },
            )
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
