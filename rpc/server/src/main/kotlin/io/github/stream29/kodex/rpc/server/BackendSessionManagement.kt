package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.auth.AgentInvocationVerifier

import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** Synchronous lifecycle operations, independent of the Turn queue. */
public class BackendSessionManagement internal constructor(
    private val repository: SessionApplicationService,
    private val invocations: AgentInvocationVerifier,
    private val creation: AgentCreationResolver,
    private val modelsForProvider: (String?) -> List<ModelInfo>,
    private val catalogChanges: Flow<Long>,
    private val checkAdmission: () -> Unit,
) : StatelessSessionBusiness {
    override fun observeSessionCatalog(): Flow<Long> = flow {
        checkAdmission()
        emitAll(catalogChanges)
    }

    public suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> {
        checkAdmission()
        return repository.listEntries(includeArchived).map {
            SessionCatalogEntry(
                rootAgentId = it.rootAgentId,
                cwd = it.cwd,
                providerConfig = it.providerConfig,
                name = it.name,
                createdAt = it.createdAt,
                updatedAt = it.lastActivityAt,
                lifecycle = it.lifecycle,
                hasError = it.hasError,
                running = it.running,
            )
        }
    }

    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult {
        checkAdmission()
        val name = request.name?.let {
            if (it.isBlank() || it.any(Char::isISOControl)) {
                return SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
            it.trim()
        }
        val invalidSource = SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource)
        val inherited = request.source?.let {
            if (!invocations.isLive(it.agentId, it.invocationId)) return invalidSource
            readCreationSource(repository, it.agentId) ?: return invalidSource
        }
        val settings = when (val resolved = creation.resolve(
            inherited, request.cwd, request.providerConfig, modelsForProvider,
        )) {
            is AgentCreation.Ready -> resolved.settings
            is AgentCreation.Rejected -> return SessionSpawnResult.Rejected(resolved.reason)
        }
        request.source?.let {
            if (!invocations.isLive(it.agentId, it.invocationId) ||
                readCreationSource(repository, it.agentId)?.creationFacts() != inherited?.creationFacts()
            ) return invalidSource
        }
        checkAdmission()
        return withContext(NonCancellable) {
            val root = repository.create(settings.cwd, settings.runner.providerConfig, name)
            try {
                val storage = repository.getAgentStorage(root) as MutableKodexAgentStorage
                val initialRevertClock = storage.initialize(settings.copy(name = ""))
                // The wire retains this historical field. A newly created root has no live invocation.
                SessionSpawnResult.Created(root, invocationId = "", initialRevertClock = initialRevertClock)
            } catch (failure: Throwable) {
                runCatching { repository.delete(root) }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }

    public suspend fun isRootAgent(agentId: AgentId): Boolean {
        checkAdmission()
        return repository.getAgentRecord(agentId)?.let { it.parentAgentId == null } == true
    }

    public suspend fun deleteSession(rootAgentId: AgentId): Boolean {
        checkAdmission()
        val record = repository.getAgentRecord(rootAgentId) ?: return false
        if (record.parentAgentId != null) throw SessionNotFound()
        try {
            repository.delete(rootAgentId)
        } catch (_: RunningSubagentsPreventDeletion) {
            throw SessionHasRunningSubagents()
        }
        return true
    }

    override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        checkAdmission()
        val result = try {
            repository.archiveSession(rootAgentId) ?: throw SessionNotFound()
        } catch (_: SchedulesPreventArchiving) {
            throw SessionHasSchedules()
        }
        return SessionArchiveReceipt(rootAgentId = rootAgentId, lifecycle = result.lifecycle, changed = result.changed)
    }

    override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        checkAdmission()
        val result = repository.unarchiveSession(rootAgentId) ?: throw SessionNotFound()
        return SessionArchiveReceipt(rootAgentId = rootAgentId, lifecycle = result.lifecycle, changed = result.changed)
    }

    override suspend fun forkAgent(agentId: AgentId): AgentId = fork(agentId, null, null)

    override suspend fun forkAgentHistory(agentId: AgentId, boundary: BusinessRequests.HistoryBoundary): AgentId =
        forkAgentHistory(agentId, boundary.untilExclusive, boundary.expectedCacheNonce)

    internal suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): AgentId =
        fork(agentId, untilExclusive, RevertClock(expectedCacheNonce))

    private suspend fun fork(agentId: AgentId, boundary: Int?, epoch: RevertClock?): AgentId {
        checkAdmission()
        return mapRevertMismatch(BusinessErrorCode.CACHE_NONCE_MISMATCH) {
            withContext(NonCancellable) {
                val copy = try {
                    repository.createAgentFork(agentId, boundary, epoch) ?: throw AgentNotFound()
                } catch (failure: AgentForkRejected) {
                    val code = when (failure) {
                        is AgentForkRejected.Running -> BusinessErrorCode.TURN_BUSY
                        is AgentForkRejected.Boundary -> BusinessErrorCode.INVALID_HISTORY_BOUNDARY
                        is AgentForkRejected.Uninitialized -> if (boundary == null) BusinessErrorCode.FORK_NOT_ALLOWED
                        else BusinessErrorCode.INVALID_HISTORY_BOUNDARY
                    }
                    throw AgentOperationRejected(code, checkNotNull(failure.message))
                }
                val (root, settings) = copy
                try {
                    val storage = repository.getAgentStorage(root) as MutableKodexAgentStorage
                    val frontier = storage.currentMainTrackFrontier()
                    val forked = settings.copy(name = "").withFreshHistoryIdentity()
                    storage.commitIfAt(
                        frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(forked),
                    )
                    root
                } catch (failure: Throwable) {
                    runCatching { repository.delete(root) }.onFailure(failure::addSuppressed)
                    throw failure
                }
            }
        }
    }

    internal suspend fun <T> withPersistedAgent(agentId: AgentId, action: suspend (StoredAgent) -> T): T {
        checkAdmission()
        return action(repository.getAgentRecord(agentId) ?: throw AgentNotFound())
    }

    private suspend fun requireRoot(agentId: AgentId) {
        if (!isRootAgent(agentId)) throw SessionNotFound()
    }
}
